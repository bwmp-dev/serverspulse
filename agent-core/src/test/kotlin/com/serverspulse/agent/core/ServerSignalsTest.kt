package com.serverspulse.agent.core

import com.serverspulse.agent.api.dto.CustomEvent
import com.serverspulse.agent.api.dto.CustomTelemetry
import com.serverspulse.agent.core.collector.ServerFiles
import com.serverspulse.agent.core.collector.ServerSignals
import com.serverspulse.agent.core.config.AgentConfig
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.util.UUID
import kotlin.test.*

class ServerSignalsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun lagReportsAreAnonymousAndBoundedEvenWhenCustomTelemetryIsFull() {
        val signals = ServerSignals(AgentConfig(collectPlayerData = false), temp.root)
        val id = UUID.randomUUID()
        assertEquals(ServerSignals.Result.QUEUED, signals.reportLag(id, 0))
        assertEquals(ServerSignals.Result.COOLDOWN, signals.reportLag(id, 59_999))
        repeat(19) { assertEquals(ServerSignals.Result.QUEUED, signals.reportLag(UUID.randomUUID(), 1)) }
        assertEquals(ServerSignals.Result.BUSY, signals.reportLag(UUID.randomUUID(), 1))
        val custom = CustomTelemetry(UUID.randomUUID().toString(), emptyList(), List(18) {
            CustomEvent(Instant.EPOCH.toString(), "match", emptyMap())
        })
        val full = custom.copy(events = custom.events + custom.events.take(2))
        assertSame(full, signals.appendTo(full, 2))
        val first = assertNotNull(signals.appendTo(custom, 2))
        assertEquals(custom.batchId, first.batchId)
        assertEquals(20, first.events.size)
        assertEquals(18, first.events.count { it.type == "match" })
        val event = first.events[18]
        assertEquals("lag.report", event.type)
        assertEquals(emptyMap(), event.fields)
        assertEquals(Instant.EPOCH.toString(), event.timestamp)
        assertEquals(18, signals.appendTo(null, 3)?.events?.size)
        assertNull(signals.appendTo(null, 4))
        assertEquals(ServerSignals.Result.QUEUED, signals.reportLag(id, 60_000))
        assertNull(signals.appendTo(null, 90_000_000))
    }

    @Test fun paidBatchOverFreeLimitIsPreservedAndSignalsStayQueued() {
        val signals = ServerSignals(AgentConfig(), temp.root)
        val custom = CustomTelemetry(UUID.randomUUID().toString(), emptyList(), List(100) {
            CustomEvent(Instant.now().toString(), "match", mapOf("number" to it))
        })
        signals.reportLag(UUID.randomUUID())
        signals.resourcePack("ACCEPTED")
        signals.firstJoin(UUID.randomUUID())
        signals.enqueue("backup.status", mapOf("state" to "missing"))
        assertSame(custom, signals.appendTo(custom))
        assertEquals(100, custom.events.size)
        val queued = assertNotNull(signals.appendTo(null)).events.map { it.type }
        assertEquals(listOf("lag.report", "resourcepack.results", "journey.milestones", "backup.status"), queued)
    }

    @Test fun onlyCompletedFirstSessionsCountTowardsMilestones() {
        val signals = ServerSignals(AgentConfig(firstSessionMinutes = listOf(1, 5, 15)), temp.root)
        val id = UUID.randomUUID()
        signals.firstJoin(id, 0)
        signals.firstJoin(id, 1000)
        signals.progress(id, ServerSignals.Milestone.CRAFT)
        signals.progress(id, ServerSignals.Milestone.CRAFT)
        signals.progress(id, ServerSignals.Milestone.MINE)
        signals.quit(UUID.randomUUID(), 8000)
        signals.quit(id, 300_000)
        signals.quit(id, 920_000)
        signals.resourcePack("ACCEPTED")
        signals.resourcePack("SUCCESSFULLY_LOADED")
        signals.resourcePack("FAILED_DOWNLOAD")
        signals.resourcePack("FAILED_RELOAD")
        signals.resourcePack("DECLINED")
        signals.resourcePack("DOWNLOADED")
        val events = assertNotNull(signals.appendTo(null)).events.associateBy { it.type }
        val journey = events.getValue("journey.milestones").fields
        assertEquals(1, journey["started"])
        assertEquals(1, journey["ended"])
        assertEquals(1, journey["minute5"])
        assertEquals(0, journey["minute15"])
        assertEquals(1, journey["crafted"])
        assertEquals(1, journey["mined"])
        assertFalse(events.toString().contains(id.toString()))
        val packs = events.getValue("resourcepack.results").fields
        assertEquals(2, packs["failed"])
        assertEquals(1, packs["loaded"])
        assertEquals(1, packs["declined"])
        assertEquals(1, packs["accepted"])
        assertNull(signals.appendTo(null))
    }

    @Test fun disabledCollectionAndOptInsProduceNoSignals() {
        val signals = ServerSignals(AgentConfig(collectPlayerData = false), temp.root)
        val id = UUID.randomUUID()
        signals.firstJoin(id)
        signals.progress(id, ServerSignals.Milestone.TRAVEL)
        signals.quit(id)
        signals.resourcePack("FAILED_RELOAD")
        val files = ServerFiles(signals)
        files.checkChanges(temp.root, mapOf("Test" to "1"))
        files.checkBackup()
        assertNull(signals.appendTo(null))
        assertTrue(temp.root.list().isNullOrEmpty())
    }

    @Test fun changeHistorySurvivesRestartWithoutFileContentsOrHashes() {
        val config = AgentConfig(trackServerChanges = true)
        val signals = ServerSignals(config, temp.root)
        val files = ServerFiles(signals)
        val server = temp.newFile("server.properties")
        server.writeText("motd=first")
        val versions = (1..16).associate { "Plugin$it" to "1.0" }
        files.checkChanges(temp.root, versions, 0)
        val inventory = assertNotNull(signals.appendTo(null)).events
        assertEquals(2, inventory.size)
        assertTrue(inventory.all { it.type == "plugin.inventory" && it.fields.size <= 16 })
        files.checkChanges(temp.root, versions, 60_000)
        assertNull(signals.appendTo(null))
        val restart = ServerFiles(signals)
        server.writeText("motd=server-config-private")
        restart.checkChanges(temp.root, versions + ("Plugin1" to "2.0"), 120_000)
        val events = assertNotNull(signals.appendTo(null)).events
        assertFalse(events.toString().contains("server-config-private"))
        val change = events.single { it.type == "config.change" }
        assertEquals(mapOf<String, Any?>("file" to "server.properties", "action" to "modified"), change.fields)
        val plugin = events.single { it.type == "plugin.change" }
        assertEquals("1.0", plugin.fields["before"])
        assertEquals("2.0", plugin.fields["after"])
    }

    @Test fun backupMonitorDetectsMissingLateAndSuccessfulJobs() {
        val signals = ServerSignals(AgentConfig(backupMaxAgeHours = 1), temp.root)
        val files = ServerFiles(signals)
        fun check(now: Long, expected: String) {
            files.checkBackup(now)
            val event = assertNotNull(signals.appendTo(null)).events.single()
            assertEquals("backup.status", event.type)
            assertEquals(expected, event.fields["state"])
        }
        check(10_000_000, "missing")
        val marker = temp.newFile("backup.complete")
        assertTrue(marker.setLastModified(1_000_000))
        check(10_000_001, "stale")
        assertTrue(marker.setLastModified(10_000_000))
        check(10_000_002, "recent")
        files.checkBackup(10_010_000)
        assertNull(signals.appendTo(null))
        check(1_000_000, "clock")
    }
}
