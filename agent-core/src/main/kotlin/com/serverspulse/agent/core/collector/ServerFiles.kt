package com.serverspulse.agent.core.collector

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID

class ServerFiles(private val signals: ServerSignals) {
    private var lastInventory: Long? = null
    private var lastBackupState: String? = null
    private var lastBackupReport: Long? = null

    fun checkBackup(now: Long = System.currentTimeMillis()) {
        if (signals.backupHours <= 0) return
        val marker = signals.dataFolder.resolve("backup.complete").toPath()
        val age = if (Files.isRegularFile(marker, NOFOLLOW_LINKS)) {
            (now - Files.getLastModifiedTime(marker, NOFOLLOW_LINKS).toMillis()) / 1000
        } else null
        val state = when {
            age == null -> "missing"
            age < 0 -> "clock"
            age > signals.backupHours * 3600L -> "stale"
            else -> "recent"
        }
        if (state == lastBackupState && now - (lastBackupReport ?: 0) < 3_600_000) return
        val fields = mutableMapOf<String, Any>("state" to state, "limitHours" to signals.backupHours)
        if (age != null) fields["ageSeconds"] = age
        if (signals.enqueue("backup.status", fields)) {
            lastBackupState = state
            lastBackupReport = now
        }
    }

    fun checkChanges(root: File, versions: Map<String, String>, now: Long = System.currentTimeMillis()) {
        if (!signals.changesEnabled) return
        val baseline = signals.dataFolder.resolve("server-changes.properties")
        val old = Properties()
        val initialized = Files.isRegularFile(baseline.toPath(), NOFOLLOW_LINKS)
        if (initialized) Files.newInputStream(baseline.toPath(), NOFOLLOW_LINKS).use { old.load(it) }
        val next = Properties()
        val plugins = versions.filter { (name, version) ->
            name.matches(PLUGIN_NAME) && version.matches(VERSION)
        }.toSortedMap()
        plugins.forEach { (name, version) -> next.setProperty("plugin.$name", version) }

        val files = listOf("server.properties", "bukkit.yml", "spigot.yml", "paper.yml",
            "config/paper-global.yml", "config/paper-world-defaults.yml") +
            plugins.keys.filter { !it.equals("serverspulse", ignoreCase = true) }.take(128)
                .map { "plugins/$it/config.yml" }
        val rootPath = root.toPath().toRealPath()
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        for (name in files) {
            val file = rootPath.resolve(name)
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || !file.toRealPath().startsWith(rootPath)) continue
            if (Files.size(file) > 1_048_576L) continue
            sha.reset()
            Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    sha.update(buffer, 0, count)
                }
            }
            next.setProperty("file.$name", java.util.Base64.getEncoder().encodeToString(sha.digest()))
        }
        val changes = (old.stringPropertyNames() + next.stringPropertyNames()).filter { old[it] != next[it] }
        val refreshInventory = lastInventory?.let { now - it >= 6 * 3_600_000L } ?: true
        if (refreshInventory || changes.any { it.startsWith("plugin.") }) {
            val batch = UUID.randomUUID().toString()
            val parts = plugins.entries.chunked(13).ifEmpty { listOf(emptyList()) }
            for ((i, entries) in parts.withIndex()) {
                val fields = mutableMapOf<String, Any>("batch" to batch, "part" to i, "total" to parts.size)
                entries.forEachIndexed { index, entry -> fields["p$index"] = entry.key + ":" + entry.value }
                if (!signals.enqueue("plugin.inventory", fields)) return
            }
            lastInventory = now
        }
        if (changes.isEmpty() && initialized) return
        if (initialized) {
            for (key in changes.take(64)) {
                val plugin = key.startsWith("plugin.")
                val name = key.substringAfter('.')
                val accepted = if (plugin && name.matches(PLUGIN_NAME)) {
                    signals.enqueue("plugin.change", mapOf(
                        "plugin" to name, "before" to old.getProperty(key, "").takeIf { it.matches(VERSION) }.orEmpty(),
                        "after" to next.getProperty(key, "")
                    ))
                } else if (key.startsWith("file.") && name in files) {
                    val action = when {
                        !next.containsKey(key) -> "removed"
                        !old.containsKey(key) -> "added"
                        else -> "modified"
                    }
                    signals.enqueue("config.change", mapOf("file" to name, "action" to action))
                } else true
                if (!accepted) return
            }
            if (changes.size > 64) signals.enqueue("changes.truncated", mapOf("omitted" to changes.size - 64))
        }
        val temp = Files.createTempFile(signals.dataFolder.toPath(), "server-changes-", ".tmp")
        try {
            Files.newOutputStream(temp).use { next.store(it, "Local version and configuration baseline") }
            Files.move(temp, baseline.toPath(), REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private companion object {
        val PLUGIN_NAME = Regex("[a-zA-Z][a-zA-Z0-9_.-]{0,63}")
        val VERSION = Regex("[a-zA-Z0-9_.+~ ()-]{1,64}")
    }
}
