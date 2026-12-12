package com.serverspulse.agent.bukkit

import com.serverspulse.agent.core.AgentRuntime
import com.serverspulse.agent.core.collector.ServerFiles
import com.serverspulse.agent.core.collector.ServerSignals
import com.serverspulse.agent.core.collector.ServerSignals.Milestone
import org.bukkit.Chunk
import org.bukkit.block.Hopper
import org.bukkit.entity.Player
import org.bukkit.entity.Villager
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockRedstoneEvent
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.inventory.CraftItemEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerResourcePackStatusEvent
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

class BukkitSignals(
    private val plugin: JavaPlugin,
    private val runtime: AgentRuntime,
    private val scheduler: BukkitSchedulerAdapter
) : Listener {
    private val folia = try {
        Class.forName("io.papermc.paper.threadedregions.RegionizedServer")
        true
    } catch (_: ClassNotFoundException) {
        false
    }
    private val entitiesLoaded = Chunk::class.java.methods.firstOrNull {
        it.name == "isEntitiesLoaded" && it.parameterCount == 0
    }
    private val checkingFiles = AtomicBoolean()
    private var current: ServerSignals? = null
    private var files: ServerFiles? = null
    private var nextCheck = 0L
    private var nextSample = 0L
    private var worldIndex = 0
    private var sample: Sample? = null
    private val redstone = mutableMapOf<Cell, Int>()

    private data class Cell(val world: String, val x: Int, val z: Int)
    private class Sample(val anchor: Cell, val remaining: ArrayDeque<Chunk>, val counts: Map<Cell, Int>) {
        val rows = Array(8) { Array(8) { "-" } }
    }

    fun start() {
        scheduler.scheduleRepeating(20, Runnable { poll() })
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        if (!event.player.hasPlayedBefore()) runtime.signals?.firstJoin(event.player.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        runtime.signals?.quit(event.player.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPack(event: PlayerResourcePackStatusEvent) {
        runtime.signals?.resourcePack(event.status.name)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlace(event: BlockPlaceEvent) {
        runtime.signals?.progress(event.player.uniqueId, Milestone.BUILD)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBreak(event: BlockBreakEvent) {
        runtime.signals?.progress(event.player.uniqueId, Milestone.MINE)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCraft(event: CraftItemEvent) {
        runtime.signals?.progress(event.whoClicked.uniqueId, Milestone.CRAFT)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onTravel(event: PlayerChangedWorldEvent) {
        runtime.signals?.progress(event.player.uniqueId, Milestone.TRAVEL)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onRedstone(event: BlockRedstoneEvent) {
        if (folia || runtime.signals?.chunksEnabled != true || event.oldCurrent == event.newCurrent) return
        val block = event.block
        val cell = Cell(block.world.name, block.x shr 4, block.z shr 4)
        val count = redstone[cell]
        if (count != null || redstone.size < 4096) {
            redstone[cell] = ((count ?: 0) + 1).coerceAtMost(999_999)
        }
    }

    private fun poll() {
        val signals = runtime.signals ?: return
        if (current !== signals) {
            current = signals
            files = ServerFiles(signals)
            nextCheck = 0
            nextSample = 0
            sample = null
            redstone.clear()
            if (signals.chunksEnabled && folia) plugin.logger.warning("Chunk heatmaps are unavailable on Folia.")
        }
        val now = System.currentTimeMillis()
        if ((signals.changesEnabled || signals.backupHours > 0) && now >= nextCheck &&
            checkingFiles.compareAndSet(false, true)) {
            val monitor = files ?: return
            val versions = if (signals.changesEnabled) {
                plugin.server.pluginManager.plugins.associate { it.name to it.description.version }
            } else emptyMap()
            nextCheck = now + 60_000
            scheduler.runAsync(Runnable {
                try {
                    monitor.checkBackup()
                    monitor.checkChanges(File("."), versions)
                } catch (e: Exception) {
                    plugin.logger.warning("Could not read server change or backup metadata (${e.javaClass.simpleName}).")
                } finally {
                    checkingFiles.set(false)
                }
            })
        }
        if (signals.chunksEnabled && !folia && now >= nextSample && sample == null) {
            nextSample = now + 120_000
            beginSample(signals)
        }
    }

    private fun beginSample(signals: ServerSignals) {
        val worlds = plugin.server.worlds
        if (worlds.isEmpty()) return
        val world = worlds[worldIndex % worlds.size]
        worldIndex = (worldIndex + 1) % worlds.size
        val loaded = world.loadedChunks
        if (loaded.isEmpty() || world.name.toByteArray().size > 256) return
        val counts = redstone.filterKeys { it.world == world.name }
        redstone.keys.removeAll { it.world == world.name }
        // Sample a window containing active redstone, or rotate among loaded
        // chunks. Holding a Bukkit reference does not request a load or ticket.
        val center = loaded.maxByOrNull { counts[Cell(world.name, it.x, it.z)] ?: 0 }
            ?.takeIf { counts.containsKey(Cell(world.name, it.x, it.z)) } ?: loaded.random()
        val x = center.x - 4
        val z = center.z - 4
        val nearby = loaded.filter { it.x in x..x+7 && it.z in z..z+7 }
        val task = Sample(Cell(world.name, x, z), ArrayDeque(nearby), counts)
        sample = task
        sampleNext(signals, task)
    }

    private fun sampleNext(signals: ServerSignals, task: Sample) {
        if (task !== sample || runtime.signals !== signals) return
        val chunk = task.remaining.poll()
        if (chunk == null) {
            sample = null
            val fields = mutableMapOf<String, Any>(
                "world" to task.anchor.world, "x" to task.anchor.x, "z" to task.anchor.z
            )
            task.rows.forEachIndexed { index, row -> fields["row$index"] = row.joinToString("|") }
            signals.enqueue("chunks.sample", fields)
            return
        }
        try {
            if (chunk.isLoaded && entitiesLoaded?.invoke(chunk) != false) {
                val entities = chunk.entities
                val readings = listOf(
                    entities.count { it !is Player },
                    entities.count { it is Villager },
                    chunk.tileEntities.count { it is Hopper },
                    task.counts[Cell(task.anchor.world, chunk.x, chunk.z)] ?: 0
                )
                task.rows[chunk.z - task.anchor.z][chunk.x - task.anchor.x] =
                    readings.joinToString(",") { it.coerceAtMost(999_999).toString() }
            }
        } catch (e: Exception) {
            sample = null
            plugin.logger.warning("Skipping chunk sample (${e.javaClass.simpleName}).")
            return
        }
        scheduler.runLater(1, Runnable { sampleNext(signals, task) })
    }
}
