package com.serverspulse.agent.core

import com.serverspulse.agent.api.LoggerAdapter
import com.serverspulse.agent.api.dto.ServerSnapshot
import com.serverspulse.agent.core.collector.ServerSignals
import com.serverspulse.agent.core.config.AgentConfig
import com.serverspulse.agent.core.transport.SnapshotPacer
import com.serverspulse.agent.core.transport.SnapshotThrottle
import com.serverspulse.agent.core.transport.TransportClient
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class TransportClientTest {
    private val warnings = mutableListOf<String>()
    private val logger = object : LoggerAdapter {
        override fun info(message: String) {}
        override fun warn(message: String) { warnings.add(message) }
        override fun error(message: String) {}
        override fun error(message: String, throwable: Throwable) {}
        override fun debug(message: String) {}
    }

    @Test fun quotaDefersOriginalBatchAndLearnsPlanWithoutDrainingNewSignals() {
        val requests = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/ingest") { exchange ->
            requests.add(exchange.requestBody.bufferedReader().use { it.readText() })
            val limited = requests.size == 1
            val body = if (limited) {
                exchange.responseHeaders.add("Retry-After", "24")
                """{"error":"one submission every 30s, retry in 24s","extra":"private"}"""
            } else """{"status":"accepted"}"""
            exchange.sendResponseHeaders(if (limited) 429 else 202, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        val transport = TransportClient("http://127.0.0.1:${server.address.port}", "test", logger)
        try {
            var seconds = 0L
            val pacer = SnapshotPacer(5) { seconds * 1_000_000_000L }
            val signals = ServerSignals(AgentConfig(), File("."))
            val player = UUID.randomUUID()
            signals.firstJoin(player)
            signals.reportLag(player)
            signals.resourcePack("DECLINED")
            assertFalse(pacer.tryBegin())
            seconds = 5
            assertTrue(pacer.tryBegin())
            assertFalse(pacer.tryBegin())
            val batch = assertNotNull(pacer.batch { signals.appendTo(null) })
            val snapshot = ServerSnapshot("2026-11-05T00:00:00Z", null, 2.5, 1, 2, null, 0, 0, "paper", "1.21", emptyList(), customTelemetry = batch)
            val rejected = assertNotNull(transport.submitSnapshot(snapshot))
            assertEquals(1, requests.size)
            assertEquals(SnapshotThrottle(24, 30), rejected.throttle)
            assertTrue(pacer.finish(batch, rejected.throttle))
            assertFalse(warnings.any { "private" in it })
            repeat(3) { signals.reportLag(UUID.randomUUID()) }
            seconds = 28
            assertFalse(pacer.tryBegin())
            seconds = 29
            assertTrue(pacer.tryBegin())
            val retry = pacer.batch { fail("Retry drained new events") }
            assertSame(batch, retry)
            val accepted = assertNotNull(transport.submitSnapshot(snapshot.copy(onlinePlayers = 4, customTelemetry = retry)))
            assertEquals("accepted", accepted.response.status)
            assertTrue(pacer.finish(retry, accepted.throttle))
            assertEquals(2, requests.size)
            for (request in requests) {
                assertTrue(batch.batchId in request)
                assertFalse(player.toString() in request)
                assertTrue(batch.events.all { it.timestamp in request && it.type in request })
            }
            assertEquals(listOf("lag.report", "resourcepack.results", "journey.milestones"), batch.events.map { it.type })
            seconds = 58
            assertFalse(pacer.tryBegin())
            seconds = 59
            assertTrue(pacer.tryBegin())
            val next = assertNotNull(pacer.batch { signals.appendTo(null) })
            assertNotEquals(batch.batchId, next.batchId)
            assertEquals(List(3) { "lag.report" }, next.events.map { it.type })
            assertTrue(pacer.finish(next, null))
            assertNull(pacer.batch { signals.appendTo(null) })
        } finally {
            transport.shutdown()
            server.stop(0)
        }
    }

    @Test fun repeatedThrottleWithoutHeadersBoundsRetriesAndKeepsSlowerLocalSetting() {
        var seconds = 0L
        val pacer = SnapshotPacer(31) { seconds * 1_000_000_000L }
        val signals = ServerSignals(AgentConfig(), File("."))
        signals.reportLag(UUID.randomUUID())
        val batch = assertNotNull(signals.appendTo(null))
        repeat(4) { attempt ->
            seconds += 30
            assertFalse(pacer.tryBegin())
            seconds++
            assertTrue(pacer.tryBegin())
            assertSame(batch, pacer.batch { if (attempt == 0) batch else fail("Lost pending batch") })
            assertEquals(attempt < 3, pacer.finish(batch, SnapshotThrottle(null, null)))
        }
        assertNull(pacer.batch { null })
    }

    @Test fun rejectedSnapshotWaitsForNextScheduledSubmission() {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/ingest") { exchange ->
            val status = if (requests.incrementAndGet() == 1) 500 else 429
            val body = "database unavailable".toByteArray()
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val transport = TransportClient("http://127.0.0.1:${server.address.port}", "test", logger)
        try {
            val snapshot = ServerSnapshot("2026-11-05T00:00:00Z", null, 2.5, 1, 2, null, 0, 0, "minestom", "26.2", emptyList())
            assertEquals("error", transport.sendSnapshot(snapshot)?.status)
            assertEquals(1, requests.get())
            assertTrue(warnings.any { "500" in it && "database unavailable" in it })
            assertFalse(warnings.any { "429" in it })
        } finally {
            transport.shutdown()
            server.stop(0)
        }
    }

    @Test fun versionIsAvailableWithoutAJarManifest() {
        assertNotEquals("unknown", AgentVersion.resolve())
    }
}
