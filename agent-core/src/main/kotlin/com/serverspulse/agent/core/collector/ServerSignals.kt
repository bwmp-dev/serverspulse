package com.serverspulse.agent.core.collector

import com.serverspulse.agent.api.dto.CustomEvent
import com.serverspulse.agent.api.dto.CustomTelemetry
import com.serverspulse.agent.core.config.AgentConfig
import java.io.File
import java.time.Instant
import java.util.ArrayDeque
import java.util.UUID

class ServerSignals(config: AgentConfig, val dataFolder: File) {
    val chunksEnabled = config.chunkHeatmap
    val changesEnabled = config.trackServerChanges
    val backupHours = config.backupMaxAgeHours
    private val playerData = config.collectPlayerData
    private val milestones = config.firstSessionMinutes.sorted()
    private class FirstSession(val start: Long, val progress: MutableSet<Milestone> = mutableSetOf())
    private val sessions = mutableMapOf<UUID, FirstSession>()
    private val reached = linkedMapOf<String, Int>()
    private val packs = linkedMapOf<String, Int>()
    private val cooldown = mutableMapOf<UUID, Long>()
    private val reports = ArrayDeque<CustomEvent>()
    private val events = ArrayDeque<CustomEvent>()

    enum class Result { QUEUED, COOLDOWN, BUSY }
    enum class Milestone(val field: String) { BUILD("built"), MINE("mined"), CRAFT("crafted"), TRAVEL("travelled") }

    @Synchronized
    fun reportLag(uuid: UUID, now: Long = System.currentTimeMillis()): Result {
        cooldown.entries.removeIf { now - it.value >= 60_000 }
        if (uuid in cooldown) return Result.COOLDOWN
        if (cooldown.size >= 60 || reports.size >= 20) return Result.BUSY
        cooldown[uuid] = now
        reports.add(CustomEvent(Instant.ofEpochMilli(now).toString(), "lag.report", emptyMap()))
        return Result.QUEUED
    }

    @Synchronized
    fun firstJoin(uuid: UUID, now: Long = System.currentTimeMillis()) {
        if (!playerData || milestones.isEmpty() || uuid in sessions) return
        sessions[uuid] = FirstSession(now)
        increment(reached, "started")
    }

    @Synchronized
    fun progress(uuid: UUID, milestone: Milestone) {
        sessions[uuid]?.progress?.add(milestone)
    }

    @Synchronized
    fun quit(uuid: UUID, now: Long = System.currentTimeMillis()) {
        val session = sessions.remove(uuid) ?: return
        val minutes = (now - session.start) / 60_000
        session.progress.forEach { increment(reached, it.field) }
        milestones.filter { it <= minutes }.forEach { increment(reached, "minute$it") }
        increment(reached, "ended")
    }

    @Synchronized
    fun resourcePack(status: String) {
        if (!playerData) return
        val key = when (status) {
            "ACCEPTED" -> "accepted"
            "DECLINED" -> "declined"
            "SUCCESSFULLY_LOADED" -> "loaded"
            "FAILED_DOWNLOAD", "FAILED_RELOAD", "INVALID_URL", "DISCARDED" -> "failed"
            else -> return
        }
        increment(packs, key)
    }

    private fun increment(counts: MutableMap<String, Int>, key: String) {
        counts[key] = (counts[key] ?: 0) + 1
    }

    @Synchronized
    fun enqueue(type: String, fields: Map<String, Any?>): Boolean {
        if (events.size >= 128) return false
        events.add(CustomEvent(Instant.now().toString(), type, fields))
        return true
    }

    @Synchronized
    fun appendTo(custom: CustomTelemetry?, now: Long = System.currentTimeMillis()): CustomTelemetry? {
        val merged = custom?.events?.toMutableList() ?: mutableListOf()
        // The Free ingestion limit is 20 events. Never crowd out the caller's
        // existing custom telemetry or turn a valid custom batch into a 422.
        fun drain(queue: ArrayDeque<CustomEvent>) {
            while (merged.size < 20 && queue.isNotEmpty()) {
                val event = queue.removeFirst()
                if (Instant.parse(event.timestamp).toEpochMilli() > now - 86_340_000) merged.add(event)
            }
        }
        drain(reports)
        if (packs.isNotEmpty() && merged.size < 20) {
            merged.add(CustomEvent(Instant.ofEpochMilli(now).toString(), "resourcepack.results", packs.toMap()))
            packs.clear()
        }
        if (reached.isNotEmpty() && merged.size < 20) {
            val counts = reached.toMutableMap()
            milestones.forEach { counts.putIfAbsent("minute$it", 0) }
            merged.add(CustomEvent(Instant.ofEpochMilli(now).toString(), "journey.milestones", counts))
            reached.clear()
        }
        drain(events)
        if (merged.size == (custom?.events?.size ?: 0)) return custom
        return custom?.copy(events = merged) ?: CustomTelemetry(UUID.randomUUID().toString(), emptyList(), merged)
    }
}
