package com.serverspulse.agent.core

import com.serverspulse.agent.api.*
import com.serverspulse.agent.api.dto.PlayerEventPayload
import com.serverspulse.agent.api.dto.PlayerExtensionsPayload
import com.serverspulse.agent.api.dto.PlayerSessionMetricsPayload
import com.serverspulse.agent.api.dto.PlayerSwitchPayload
import com.serverspulse.agent.core.collector.NetworkSwitchBuffer
import com.serverspulse.agent.core.collector.ServerSignals
import com.serverspulse.agent.core.collector.SessionTracker
import com.serverspulse.agent.core.collector.SnapshotAssembler
import com.serverspulse.agent.core.command.CommandDispatcher
import com.serverspulse.agent.core.command.ConsoleCommandRunner
import com.serverspulse.agent.core.command.ServersPulseCommandHandler
import com.serverspulse.agent.core.command.SparkHandler
import com.serverspulse.agent.core.config.AgentConfig
import com.serverspulse.agent.core.config.ConfigLoader
import com.serverspulse.agent.core.geo.GeolocationService
import com.serverspulse.agent.core.transport.SnapshotPacer
import com.serverspulse.agent.core.transport.SnapshotThrottle
import com.serverspulse.agent.core.transport.TransportClient
import java.io.File
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong
import com.serverspulse.agent.core.transport.TransportClient.Companion.RedeemResult

/**
 * The platform-agnostic runtime that drives the entire agent lifecycle:
 * 1. Load config
 * 2. Build transport + collector pipeline
 * 3. Start the repeating collection loop
 * 4. Handle commands from backend responses
 * 5. Clean shutdown
 *
 * Platform modules create an [AgentRuntime] with their [PlatformAdapter] and call [start]/[stop].
 * The [commandHandler] is exposed so platforms can wire it into their native command system.
 */
class AgentRuntime(
    private val platform: PlatformAdapter,
    private val consoleCommandRunner: ConsoleCommandRunner
) {
    private val logger: LoggerAdapter = platform.logger()

    private lateinit var config: AgentConfig
    private lateinit var transport: TransportClient
    private lateinit var backendCommandDispatcher: CommandDispatcher

    // Assembler only depends on `platform` (a constructor param), so it can be
    // initialized eagerly.  This avoids the lateinit gap when reload() starts
    // the collection loop after a failed start().
    private val assembler = SnapshotAssembler(platform)

    private var collectionTask: TaskHandle? = null
    private val ingestSequence = AtomicLong(0)
    private val lastAppliedCommandSequence = AtomicLong(0)

    // Session counters ride the existing collection tick rather than a second
    // scheduler; only the flush to the backend is on its own cadence.
    private var sessionTracker: SessionTracker? = null
    private var lastSessionFlushAt: Long = 0L
    private var lastExtensionFlushAt: Long = 0L

    // Proxy modules produce transitions on their own event threads, so the
    // buffer is the handoff point between those and the collection loop.
    private val switchBuffer = NetworkSwitchBuffer()

    private var identity: PlayerIdentity? = null

    private fun playerId(raw: String): String = identity?.uuid(raw) ?: raw

    private var geolocation: GeolocationService? = null

    @Volatile
    private var running = false

    @Volatile
    var signals: ServerSignals? = null
        private set

    /**
     * Shared command handler for the agent command.
     * Platforms should route their native command events to this handler.
     */
    val commandHandler: CommandHandler = ServersPulseCommandHandler(this, platform.commandLabel)

    /**
     * Initialize and start the agent.
     * Call this from the platform's onEnable/initialization hook.
     */
    fun start() {
        logger.info("ServersPulse agent starting on ${platform.platformId} (MC ${platform.mcVersion})")

        // Load config
        config = ConfigLoader.load(platform.dataFolder(), logger)
        logger.configureDebugLogging(config.debug)
        val errors = config.validate()
        if (config.apiKey.isBlank() && errors.size == 1) {
            val build = TransportClient.releasePlatformKey(platform.platformId, platform.mcVersion)
            val query = if (build == "bungeecord" || build == "waterfall") "" else "?platform=$build"
            val setup = if (config.backendUrl.trimEnd('/') == AgentConfig.DEFAULT_BACKEND_URL) {
                "https://serverspulse.com/dashboard/servers/new/$query"
            } else {
                "your configured backend's dashboard"
            }
            logger.info("Waiting for registration. Get a one-time code from $setup")
            if (build == "minestom") {
                logger.info("Pass register and the code to ServersPulseMinestom.executeConsoleCommand on your agent instance.")
            } else {
                logger.info("Run /${platform.commandLabel} register <code> to start monitoring.")
            }
            return
        }
        if (errors.isNotEmpty()) {
            errors.forEach { logger.error(it) }
            logger.error("ServersPulse agent disabled due to config errors.")
            return
        }

        if (config.debug) {
            logger.info("Debug logging enabled")
            logCapabilities()
        }

        // Build components
        transport = TransportClient(
            backendUrl = config.backendUrl,
            apiKey = config.apiKey,
            logger = logger
        )

        identity = if (config.hashPlayerIdentifiers) PlayerIdentity(ConfigLoader.resolveDataFolder(platform.dataFolder())) else null

        sendAgentInfoAsync()
        checkForUpdatesAsync()

        backendCommandDispatcher = CommandDispatcher(logger)
        registerBackendCommands()

        startSessionTracking()
        startGeolocation()

        // Start collection loop
        startCollectionLoop()

        logger.info("ServersPulse agent started. Collecting every ${config.intervalSeconds}s.")
    }

    /**
     * Stop the agent and release resources.
     * Call this from the platform's onDisable/shutdown hook.
     */
    fun stop() {
        val wasRunning = running
        ServersPulse.setRunning(false)
        signals = null
        running = false
        collectionTask?.cancel()
        collectionTask = null
        flushSessionMetrics(sessionTracker?.drain().orEmpty())
        sessionTracker?.clear()
        sessionTracker = null
        flushNetworkSwitches()
        geolocation = null

        if (::backendCommandDispatcher.isInitialized) {
            backendCommandDispatcher.shutdown()
        }
        if (::transport.isInitialized) {
            if (wasRunning) transport.sendCleanStop(PROCESS_BOOT_ID)
            transport.shutdown()
        }

        logger.info("ServersPulse agent stopped.")
    }

    /**
     * Reload configuration from disk and restart the collection loop.
     * Called by the shared [ServersPulseCommandHandler] on the `reload` subcommand.
     *
     * @return result indicating success or validation errors
     */
    fun reload(): ReloadResult {
        val newConfig = ConfigLoader.load(platform.dataFolder(), logger)
        val errors = newConfig.validate()
        if (errors.isNotEmpty()) {
            return ReloadResult(success = false, errors = errors)
        }

        // Stop current collection
        signals = null
        ServersPulse.setRunning(false)
        collectionTask?.cancel()
        collectionTask = null
        sessionTracker?.clear()
        sessionTracker = null
        flushNetworkSwitches()
        geolocation = null

        // Rebuild transport with potentially new API key / backend URL
        if (::backendCommandDispatcher.isInitialized) {
            backendCommandDispatcher.shutdown()
        }
        if (::transport.isInitialized) {
            transport.shutdown()
        }

        config = newConfig
        logger.configureDebugLogging(config.debug)
        transport = TransportClient(
            backendUrl = config.backendUrl,
            apiKey = config.apiKey,
            logger = logger
        )

        identity = if (config.hashPlayerIdentifiers) PlayerIdentity(ConfigLoader.resolveDataFolder(platform.dataFolder())) else null

        sendAgentInfoAsync()
        checkForUpdatesAsync()

        // Rebuild backend command dispatcher with new transport
        backendCommandDispatcher = CommandDispatcher(logger)
        registerBackendCommands()

        startSessionTracking()
        startGeolocation()

        // Restart collection
        startCollectionLoop()

        logger.info("Configuration reloaded. Collecting every ${config.intervalSeconds}s.")
        return ReloadResult(success = true, errors = emptyList())
    }

    /**
     * Registers this server with the ServersPulse backend using a one-time code.
     *
     * The HTTP exchange runs asynchronously. On success the API key is written
     * to config.yml and the agent is reloaded so monitoring starts immediately.
     * Progress and result messages are sent to [sender].
     *
     * @param code   the one-time registration code from the dashboard
     * @param sender the command sender to receive feedback messages
     */
    fun register(code: String, sender: CommandSender) {
        // Load config even if the agent isn't running (api-key may be blank)
        val currentConfig = ConfigLoader.load(platform.dataFolder(), logger)

        if (currentConfig.apiKey.isNotBlank()) {
            sender.sendMessage("[ServersPulse] Warning: An API key is already configured. This will overwrite it.")
        }

        sender.sendMessage("[ServersPulse] Contacting the ServersPulse backend...")

        platform.scheduler().runAsync(Runnable {
            try {
                val result: RedeemResult = TransportClient.redeemCode(
                    backendUrl = currentConfig.backendUrl,
                    code = code,
                    logger = logger
                )

                if (result.apiKey != null) {
                    ConfigLoader.saveApiKey(platform.dataFolder(), result.apiKey, logger)
                    sender.sendMessage("[ServersPulse] Registration successful! API key saved to config.yml.")

                    val reloadResult = reload()
                    if (reloadResult.success) {
                        sender.sendMessage("[ServersPulse] Monitoring started.")
                    } else {
                        reloadResult.errors.forEach {
                            sender.sendMessage("[ServersPulse] Error: $it")
                        }
                    }
                } else {
                    sender.sendMessage("[ServersPulse] Registration failed: ${result.error}")
                }
            } catch (e: Exception) {
                sender.sendMessage("[ServersPulse] Registration failed: ${e.message}")
                logger.error("Registration failed", e)
            }
        })
    }

    /**
     * Returns current agent status for the status command.
     */
    fun status(): AgentStatus {
        return AgentStatus(
            running = running,
            platform = platform.platformId,
            mcVersion = platform.mcVersion,
            intervalSeconds = if (::config.isInitialized) config.intervalSeconds else 0,
            backendUrl = if (::config.isInitialized) config.backendUrl else "not loaded"
        )
    }

    /**
     * Called by platform event listeners when a player joins the server.
     * Must be called from an async thread (not the main server thread).
     *
     * @param playerUuid Minecraft UUID string (with dashes)
     * @param username   Current in-game name
     * @param hostname   The server address the player connected to, or null
     *                   if unavailable on this platform.
     * @param clientBrand     `minecraft:brand` value, or null if unreadable.
     * @param clientVersion   Client version string, or null if unresolvable.
     * @param protocolVersion Handshake protocol number, or null if unreadable.
     * @param address    The player's network address, used only to derive a
     *                   country code on this machine. It is never transmitted,
     *                   stored or logged, and is ignored unless the owner has
     *                   turned geolocation on.
     */
    @JvmOverloads
    fun onPlayerJoin(
        playerUuid: String,
        username: String,
        hostname: String?,
        clientBrand: String? = null,
        clientVersion: String? = null,
        protocolVersion: Int? = null,
        address: InetAddress? = null
    ) {
        if (!running || !config.collectPlayerData || !::transport.isInitialized) return
        val payload = PlayerEventPayload(
            event = "join",
            playerUuid = playerId(playerUuid),
            username = identity?.username(playerUuid) ?: username,
            hostname = if (identity == null) hostname else null,
            clientBrand = clientBrand,
            clientVersion = clientVersion,
            protocolVersion = protocolVersion,
            countryCode = address?.let { geolocation?.countryCode(it) }
        )
        try {
            transport.sendPlayerEvent(payload)
        } catch (e: Exception) {
            logger.error("Failed to send player join event", e)
        }
    }

    /**
     * Called by platform event listeners when a player leaves the server.
     * Must be called from an async thread (not the main server thread).
     *
     * @param playerUuid Minecraft UUID string (with dashes)
     * @param username   Current in-game name
     */
    fun onPlayerLeave(playerUuid: String, username: String) {
        if (!running || !config.collectPlayerData || !::transport.isInitialized) return

        // The counters go first: once the leave event lands the backend closes
        // the session, and a flush arriving after that has nothing to attach to.
        sessionTracker?.finish(playerUuid)?.let { flushSessionMetrics(listOf(it)) }

        val payload = PlayerEventPayload(
            event = "leave",
            playerUuid = playerId(playerUuid),
            username = identity?.username(playerUuid) ?: username,
            hostname = null
        )
        try {
            transport.sendPlayerEvent(payload)
        } catch (e: Exception) {
            logger.error("Failed to send player leave event", e)
        }
    }

    /**
     * Called by proxy modules when a player arrives on, moves between, or
     * leaves the network.
     *
     * Safe to call from a proxy event thread: the transition is buffered and
     * sent by the collection loop, so no event handler waits on HTTP.
     *
     * @param reason one of [PlayerSwitchPayload.REASON_JOIN],
     *               [PlayerSwitchPayload.REASON_SWITCH] or
     *               [PlayerSwitchPayload.REASON_DISCONNECT]
     */
    fun onPlayerSwitch(playerUuid: String, fromServer: String?, toServer: String?, reason: String) {
        if (!running || !config.collectPlayerData) return
        switchBuffer.record(playerId(playerUuid), fromServer, toServer, reason)
    }

    private fun startCollectionLoop() {
        val pacer = SnapshotPacer(config.intervalSeconds)
        val source = ServerSignals(config, ConfigLoader.resolveDataFolder(platform.dataFolder()))
        val client = transport
        ServersPulse.setRunning(true)
        signals = source
        running = true
        // Wall-clock pacing works even if a server is catching up on ticks.
        // A callback left behind by a reload must never drain the new queue.
        collectionTask = platform.scheduler().scheduleRepeating(20L, Runnable {
            if (running && signals === source && pacer.tryBegin()) collectAndSend(source, client, pacer)
        })
    }

    /**
     * Collect a snapshot on the main thread, then send it async.
     */
    private fun collectAndSend(source: ServerSignals, client: TransportClient, pacer: SnapshotPacer) {
        try {
            // Assemble snapshot on main thread (safe world access)
            var snapshot = assembler.assemble().copy(
                bootId = PROCESS_BOOT_ID,
                processStartedAt = PROCESS_STARTED_AT,
                network = config.network.takeIf { it.isNotBlank() }
            )
            val requestSequence = ingestSequence.incrementAndGet()

            // Reading a player's world and latency is main-thread work, so it
            // happens here rather than in the async sender below.
            val tracker = sessionTracker
            var sessionFlush: List<PlayerSessionMetricsPayload> = emptyList()
            if (tracker != null) {
                snapshot = snapshot.copy(playerPings = tracker.sample().map { it.copy(playerUuid = playerId(it.playerUuid)) })
                val now = System.currentTimeMillis()
                if (now - lastSessionFlushAt >= config.sessionFlushSeconds * 1000L) {
                    lastSessionFlushAt = now
                    sessionFlush = tracker.drain()
                }
            }

            val extensionFlush = collectExtensions()
            val switchFlush = switchBuffer.drain(SWITCH_FLUSH_LIMIT)
            val currentIdentity = identity
            val dispatcher = backendCommandDispatcher
            val batch = pacer.batch {
                synchronized(ServersPulse) {
                    if (signals === source) source.appendTo(ServersPulse.drain()) else null
                }
            }
            snapshot = snapshot.copy(customTelemetry = batch)

            // Send on async thread to avoid blocking the server
            platform.scheduler().runAsync(Runnable {
                if (signals !== source) return@Runnable
                var throttle: SnapshotThrottle? = null
                try {
                    if (sessionFlush.isNotEmpty()) {
                        client.sendPlayerSessions(sessionFlush.map { it.copy(playerUuid = currentIdentity?.uuid(it.playerUuid) ?: it.playerUuid) })
                    }
                    if (switchFlush.isNotEmpty()) {
                        client.sendPlayerSwitches(switchFlush)
                    }
                    if (extensionFlush != null) {
                        client.sendPlayerExtensions(extensionFlush)
                    }
                    geolocation?.ensureCurrent()
                    if (signals !== source) return@Runnable
                    val result = client.submitSnapshot(snapshot)
                    throttle = result?.throttle
                    val response = result?.response
                    if (signals === source && response?.status == "accepted" && claimCommandSequence(requestSequence)) {
                        dispatcher.dispatch(response.commands ?: emptyList())
                    }
                    if (config.debug && response?.status == "accepted") {
                        logger.debug("Snapshot sent: tps=${snapshot.tps}, " +
                            "players=${snapshot.onlinePlayers}, " +
                            "memory=${snapshot.memoryUsedMB}/${snapshot.memoryMaxMB}MB")
                    }
                } catch (e: Exception) {
                    logger.error("Failed to send snapshot", e)
                } finally {
                    if (!pacer.finish(batch, throttle)) {
                        logger.warn("Ingest rate limit persisted after three retries. Dropping custom telemetry batch.")
                    }
                }
            })
        } catch (e: Exception) {
            pacer.finish(null, null)
            logger.error("Failed to collect snapshot", e)
        }
    }

    private fun claimCommandSequence(sequence: Long): Boolean {
        while (true) {
            val applied = lastAppliedCommandSequence.get()
            if (sequence <= applied) return false
            if (lastAppliedCommandSequence.compareAndSet(applied, sequence)) return true
        }
    }

    private fun registerBackendCommands() {
        if (!config.allowBackendSparkProfiling) {
            logger.info("Backend-requested Spark profiling is disabled.")
            return
        }

        logger.warn("Backend-requested Spark profiling is enabled.")
        backendCommandDispatcher.register("spark_profile", SparkHandler(
            scheduler = platform.scheduler(),
            transport = transport,
            logger = logger,
            consoleCommandRunner = consoleCommandRunner
        ))
    }

    private fun startSessionTracking() {
        if (!config.collectPlayerData || !config.collectPlayerMetrics) {
            sessionTracker = null
            logger.info("Per-player metrics are disabled by config.")
            return
        }

        sessionTracker = SessionTracker(
            platform = platform,
            afkThresholdMillis = config.afkThresholdSeconds * 1000L
        )
        lastSessionFlushAt = System.currentTimeMillis()
    }

    private fun startGeolocation() {
        if (!config.collectPlayerData || config.hashPlayerIdentifiers || !config.geolocationEnabled || !platform.capabilities.supportsPlayerAddress) {
            geolocation = null
            return
        }

        val service = GeolocationService(File(ConfigLoader.resolveDataFolder(platform.dataFolder()), GEOLOCATION_CACHE_DIR), logger)
        geolocation = service
        platform.scheduler().runAsync(Runnable {
            // The first announcement went out before the download could finish,
            // and the capability is only true once the database is usable.
            if (service.ensureCurrent()) {
                sendAgentInfoAsync()
            }
        })
    }

    /** Reads mirrored plugin state on the main thread, or null when nothing is due. */
    private fun collectExtensions(): PlayerExtensionsPayload? {
        if (!config.collectPlayerData || config.hashPlayerIdentifiers) return null
        val source = platform.extensions() ?: return null
        if (source.capabilities().isEmpty()) return null

        val now = System.currentTimeMillis()
        if (now - lastExtensionFlushAt < config.extensionFlushSeconds * 1000L) return null
        lastExtensionFlushAt = now

        return try {
            source.collect().takeIf { it.state.isNotEmpty() || it.punishments.isNotEmpty() }
        } catch (e: Exception) {
            logger.debug("Extension snapshot failed: " + e.message)
            null
        }
    }

    private fun flushNetworkSwitches() {
        if (!::transport.isInitialized) {
            switchBuffer.clear()
            return
        }

        while (true) {
            val batch = switchBuffer.drain(SWITCH_FLUSH_LIMIT)
            if (batch.isEmpty()) return
            try {
                transport.sendPlayerSwitches(batch)
            } catch (e: Exception) {
                logger.debug("Failed to flush network switches: " + e.message)
                switchBuffer.clear()
                return
            }
        }
    }

    private fun flushSessionMetrics(entries: List<PlayerSessionMetricsPayload>) {
        if (entries.isEmpty() || !::transport.isInitialized) return
        try {
            transport.sendPlayerSessions(entries.map { it.copy(playerUuid = playerId(it.playerUuid)) })
        } catch (e: Exception) {
            logger.debug("Failed to flush session metrics: ${e.message}")
        }
    }

    private fun logCapabilities() {
        val caps = platform.capabilities
        logger.debug("Capabilities: " +
            "mspt=${caps.supportsMspt}, " +
            "nativeTickTimes=${caps.supportsNativeTickTimes}, " +
            "asyncChunkStats=${caps.supportsAsyncChunkStats}, " +
            "tpsApi=${caps.supportsTpsApi}, " +
            "playerPing=${caps.supportsPlayerPing}, " +
            "clientBrand=${caps.supportsClientBrand}, " +
            "protocolVersion=${caps.supportsProtocolVersion}, " +
            "playerWorld=${caps.supportsPlayerWorld}, " +
            "activityTracking=${caps.supportsActivityTracking}, " +
            "playerAddress=${caps.supportsPlayerAddress}, " +
            "networkSwitches=${caps.supportsNetworkSwitches}")
    }

    private fun sendAgentInfoAsync() {
        if (!::transport.isInitialized) return

        val agentVersion = AgentVersion.resolve()
        val capabilities = AgentCapabilityReport.resolve(platform, config, geolocation?.isReady == true)
        platform.scheduler().runAsync(Runnable {
            try {
                val ok = transport.sendAgentInfo(agentVersion, capabilities, config.network)
                if (!ok && config.debug) {
                    logger.debug("Failed to update backend agent version metadata.")
                }
            } catch (e: Exception) {
                logger.debug("Agent metadata update failed: ${e.message}")
            }
        })
    }

    private fun checkForUpdatesAsync() {
        if (!::transport.isInitialized) return

        val currentVersion = AgentVersion.resolve()
        val platformId = platform.platformId
        val mcVersion = platform.mcVersion

        platform.scheduler().runAsync(Runnable {
            try {
                val result = transport.checkForUpdate(platformId, mcVersion, currentVersion)
                if (result.updateAvailable && !result.latestVersion.isNullOrBlank()) {
                    logger.warn(
                        "ServersPulse update available: $currentVersion -> ${result.latestVersion}. " +
                            "Download from https://serverspulse.com/downloads"
                    )
                } else if (result.error != null && config.debug) {
                    logger.debug("Update check skipped: ${result.error}")
                }
            } catch (e: Exception) {
                if (config.debug) {
                    logger.debug("Update check failed: ${e.message}")
                }
            }
        })
    }

    private companion object {
        val PROCESS_BOOT_ID = java.util.UUID.randomUUID().toString()
        val PROCESS_STARTED_AT = java.time.Instant.ofEpochMilli(java.lang.management.ManagementFactory.getRuntimeMXBean().startTime).toString()
        /** One batch per collection tick, matching the backend's per-request cap. */
        const val SWITCH_FLUSH_LIMIT = 200
        const val GEOLOCATION_CACHE_DIR = "geoip"
    }

    /** Result of a [reload] operation. */
    data class ReloadResult(val success: Boolean, val errors: List<String>)

    /** Snapshot of agent state for the status command. */
    data class AgentStatus(
        val running: Boolean,
        val platform: String,
        val mcVersion: String,
        val intervalSeconds: Int,
        val backendUrl: String
    )
}
