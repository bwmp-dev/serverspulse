package com.serverspulse.agent.core.transport

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.serverspulse.agent.api.LoggerAdapter
import com.serverspulse.agent.api.dto.IngestResponse
import com.serverspulse.agent.api.dto.PlayerEventPayload
import com.serverspulse.agent.api.dto.PlayerExtensionsPayload
import com.serverspulse.agent.api.dto.PlayerSessionMetricsPayload
import com.serverspulse.agent.api.dto.PlayerSwitchPayload
import com.serverspulse.agent.api.dto.ServerSnapshot
import com.serverspulse.agent.api.dto.SparkResultPayload
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class SnapshotResult(val response: IngestResponse, val throttle: SnapshotThrottle? = null)

/**
 * HTTP transport for communicating with the ServersPulse backend.
 * Handles JSON serialization, API key auth, and retry with exponential backoff.
 */
class TransportClient(
    private val backendUrl: String,
    private val apiKey: String,
    private val logger: LoggerAdapter,
    private val retryPolicy: RetryPolicy = RetryPolicy()
) {
    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val INGEST_PATH = "/api/v1/ingest"
        private val PLAN_INTERVAL = Regex("""one submission every ([0-9]{1,4})s""")
        private const val AGENT_INFO_PATH = "/api/v1/ingest/agent-info"
        private const val SPARK_RESULT_PATH = "/api/v1/ingest/spark-result"
        private const val PLAYER_EVENT_PATH = "/api/v1/ingest/player-event"
        private const val PLAYER_SESSIONS_PATH = "/api/v1/ingest/player-sessions"
        private const val PLAYER_SWITCHES_PATH = "/api/v1/ingest/player-switches"
        private const val PLAYER_EXTENSIONS_PATH = "/api/v1/ingest/player-extensions"

        /** The backend rejects larger batches; splitting is cheaper than a 413. */
        private const val PLAYER_SESSION_BATCH_SIZE = 200
        private const val PLAYER_SWITCH_BATCH_SIZE = 200
        private const val PLAYER_EXTENSION_BATCH_SIZE = 500
        private const val LATEST_RELEASE_PATH = "/api/v1/releases/latest?channel=stable"
        private const val REGISTER_PATH = "/api/v1/auth/claim"

        private val SEMVER =
            Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+.*)?$""")

        /**
         * Result of a one-time registration code redemption.
         * Exactly one of [apiKey] or [error] will be non-null.
         */
        data class RedeemResult(val apiKey: String?, val error: String?)

        data class UpdateCheckResult(val updateAvailable: Boolean, val latestVersion: String?, val error: String?)

        private data class ReleaseResponse(val version: String?, val artifacts: List<ReleaseArtifact>?)

        private data class ReleaseArtifact(val platform: String?, val mcVersion: String?)

        internal fun releasePlatformKey(platformId: String, mcVersion: String): String {
            val raw = platformId.trim().lowercase()
            return when {
                raw.contains("minestom") -> "minestom"
                raw == "velocity-v4" || (raw == "velocity" && mcVersion.startsWith("4.")) -> "velocity-v4"
                raw.contains("velocity") -> "velocity"
                raw.contains("waterfall") -> "waterfall"
                raw.contains("bungee") -> "bungeecord"
                raw.contains("neoforge") -> "neoforge"
                raw.contains("forge") -> "forge"
                raw.contains("fabric") -> "fabric"
                else -> "bukkit"
            }
        }

        /**
         * Exchanges a one-time registration code for a permanent API key.
         * This is a standalone call that does not require an existing API key.
         *
         * @param backendUrl the base backend URL (e.g. "https://api.serverspulse.com")
         * @param code       the one-time code generated from the dashboard
         * @param logger     adapter for logging
         * @return [RedeemResult] with either the API key or an error message
         */
        fun redeemCode(backendUrl: String, code: String, logger: LoggerAdapter): RedeemResult {
            val client = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build()

            val url = backendUrl.trimEnd('/') + REGISTER_PATH
            val gson = Gson()
            val json = gson.toJson(mapOf("code" to code))
            val body = json.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "ServersPulse-Agent/1.0")
                .post(body)
                .build()

            return try {
                client.newCall(request).execute().use { response ->
                    val responseBody = response.body.string()
                    if (response.isSuccessful) {
                        @Suppress("UNCHECKED_CAST")
                        val data = gson.fromJson(responseBody, Map::class.java) as? Map<String, Any?>
                        val apiKey = data?.get("apiKey") as? String
                        if (apiKey != null) {
                            RedeemResult(apiKey = apiKey, error = null)
                        } else {
                            RedeemResult(apiKey = null, error = "No API key in response.")
                        }
                    } else {
                        val errorMsg = when (response.code) {
                            400 -> "Invalid or expired registration code."
                            404 -> "Registration code not found."
                            409 -> "This code has already been used."
                            429 -> "Too many attempts. Please try again later."
                            else -> "Server error (${response.code}). Please try again."
                        }
                        RedeemResult(apiKey = null, error = errorMsg)
                    }
                }
            } catch (e: IOException) {
                logger.debug("Registration request failed: ${e.message}")
                RedeemResult(
                    apiKey = null,
                    error = "Could not connect to the ServersPulse backend. Check your connection and backend-url."
                )
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    private val gson: Gson = GsonBuilder()
        .serializeNulls()
        .create()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    fun sendCleanStop(bootId: String) {
        val request = Request.Builder()
            .url(backendUrl.trimEnd('/') + "/api/v1/ingest/stop")
            .header("X-API-Key", apiKey)
            .post(gson.toJson(mapOf("bootId" to bootId)).toRequestBody(JSON_MEDIA))
            .build()
        try {
            httpClient.newBuilder().callTimeout(2, java.util.concurrent.TimeUnit.SECONDS).build()
                .newCall(request).execute().use { response ->
                    if (!response.isSuccessful) logger.debug("Clean stop rejected: ${response.code}")
                }
        } catch (e: IOException) {
            logger.debug("Clean stop signal failed: ${e.message}")
        }
    }

    /**
     * Sends a snapshot to the ingest endpoint with retry.
     * This is called from an async thread - never from the main server thread.
     *
     * @return the parsed [IngestResponse], or null if all retries failed
     */
    fun sendSnapshot(snapshot: ServerSnapshot): IngestResponse? = submitSnapshot(snapshot)?.response

    internal fun submitSnapshot(snapshot: ServerSnapshot): SnapshotResult? {
        val json = gson.toJson(snapshot)
        val url = backendUrl.trimEnd('/') + INGEST_PATH
        return postWithRetry(url, json)
    }

    /**
     * Sends plugin/mod metadata to the backend.
     * Intended to be called once on startup/reload.
     */
    fun sendAgentInfo(agentVersion: String, capabilities: List<String> = emptyList(), network: String = ""): Boolean {
        val url = backendUrl.trimEnd('/') + AGENT_INFO_PATH
        val json = gson.toJson(
            mapOf(
                "agentVersion" to agentVersion,
                "network" to network,
                "capabilities" to capabilities
            )
        )
        val body = json.toRequestBody(JSON_MEDIA)
        val request = Request.Builder()
            .url(url)
            .header("X-API-Key", apiKey)
            .header("User-Agent", "ServersPulse-Agent/1.0")
            .post(body)
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val errorBody = response.body.string().ifBlank { "no body" }
                    logger.warn("Agent info update rejected (${response.code}): $errorBody")
                    false
                } else {
                    true
                }
            }
        } catch (e: IOException) {
            logger.debug("Agent info update failed: ${e.message}")
            false
        }
    }

    /**
     * Sends a batch of cumulative session counters.
     *
     * Called from an async thread. Failures are logged rather than retried: the
     * counters are cumulative, so the next flush carries the same totals and a
     * dropped batch costs nothing beyond one interval of freshness.
     *
     * @return true when every batch was accepted
     */
    fun sendPlayerSessions(entries: List<PlayerSessionMetricsPayload>): Boolean {
        if (entries.isEmpty()) return true

        val url = backendUrl.trimEnd('/') + PLAYER_SESSIONS_PATH
        var allAccepted = true

        for (chunk in entries.chunked(PLAYER_SESSION_BATCH_SIZE)) {
            if (!postBatch(url, gson.toJson(chunk), "Player session flush")) {
                allAccepted = false
            }
        }

        return allAccepted
    }

    /**
     * Sends a batch of backend-switch transitions from a proxy.
     *
     * Called from an async thread. A rejected batch is dropped rather than
     * retried: the entries are already buffered behind a hard cap, and holding
     * a failed batch to retry it would push newer transitions out of that cap.
     *
     * @return true when every batch was accepted
     */
    fun sendPlayerSwitches(entries: List<PlayerSwitchPayload>): Boolean {
        if (entries.isEmpty()) return true

        val url = backendUrl.trimEnd('/') + PLAYER_SWITCHES_PATH
        var allAccepted = true

        for (chunk in entries.chunked(PLAYER_SWITCH_BATCH_SIZE)) {
            if (!postBatch(url, gson.toJson(chunk), "Player switch flush")) {
                allAccepted = false
            }
        }

        return allAccepted
    }

    /**
     * Sends a snapshot of state mirrored from other plugins.
     *
     * Called from an async thread. The two lists are chunked independently
     * because the backend caps each of them separately.
     *
     * @return true when every batch was accepted
     */
    fun sendPlayerExtensions(payload: PlayerExtensionsPayload): Boolean {
        if (payload.state.isEmpty() && payload.punishments.isEmpty()) return true

        val url = backendUrl.trimEnd('/') + PLAYER_EXTENSIONS_PATH
        val stateChunks = payload.state.chunked(PLAYER_EXTENSION_BATCH_SIZE).ifEmpty { listOf(emptyList()) }
        val punishmentChunks =
            payload.punishments.chunked(PLAYER_EXTENSION_BATCH_SIZE).ifEmpty { listOf(emptyList()) }
        var allAccepted = true

        for (index in 0 until maxOf(stateChunks.size, punishmentChunks.size)) {
            val body = PlayerExtensionsPayload(
                state = stateChunks.getOrElse(index) { emptyList() },
                punishments = punishmentChunks.getOrElse(index) { emptyList() }
            )
            if (!postBatch(url, gson.toJson(body), "Player extension snapshot")) {
                allAccepted = false
            }
        }

        return allAccepted
    }

    private fun postBatch(url: String, json: String, description: String): Boolean {
        val request = Request.Builder()
            .url(url)
            .header("X-API-Key", apiKey)
            .header("User-Agent", "ServersPulse-Agent/1.0")
            .post(json.toRequestBody(JSON_MEDIA))
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    true
                } else {
                    val errorBody = response.body.string().ifBlank { "no body" }
                    logger.debug("$description rejected (${response.code}): $errorBody")
                    false
                }
            }
        } catch (e: IOException) {
            logger.debug("$description failed: ${e.message}")
            false
        }
    }

    /**
     * Checks whether a newer compatible stable release exists for this platform.
     */
    fun checkForUpdate(platformId: String, mcVersion: String, currentVersion: String): UpdateCheckResult {
        val url = backendUrl.trimEnd('/') + LATEST_RELEASE_PATH
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "ServersPulse-Agent/1.0")
            .get()
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return UpdateCheckResult(false, null, null)
                }
                if (!response.isSuccessful) {
                    return UpdateCheckResult(
                        updateAvailable = false,
                        latestVersion = null,
                        error = "release check failed with HTTP ${response.code}"
                    )
                }

                val responseBody = response.body.string()
                val release = gson.fromJson(responseBody, ReleaseResponse::class.java)
                val latestVersion = release.version?.trim().orEmpty()
                if (latestVersion.isBlank()) {
                    return UpdateCheckResult(false, null, "release payload missing version")
                }

                val targetPlatform = releasePlatformKey(platformId, mcVersion)
                val hasCompatibleArtifact = release.artifacts.orEmpty().any { artifact ->
                    val artifactPlatform = artifact.platform?.trim()?.lowercase().orEmpty()
                    if (artifactPlatform != targetPlatform) {
                        return@any false
                    }
                    val artifactMcVersion = artifact.mcVersion?.trim().orEmpty()
                    artifactMcVersion.isBlank() || artifactMcVersion.equals(mcVersion.trim(), ignoreCase = true)
                }

                if (!hasCompatibleArtifact) {
                    return UpdateCheckResult(false, latestVersion, null)
                }

                val isNewer = isVersionNewer(currentVersion, latestVersion)
                UpdateCheckResult(isNewer, latestVersion, null)
            }
        } catch (e: Exception) {
            UpdateCheckResult(false, null, "release check failed: ${e.message}")
        }
    }

    private fun isVersionNewer(current: String, latest: String): Boolean {
        val currentSemver = parseSemver(current)
        val latestSemver = parseSemver(latest)

        if (currentSemver != null && latestSemver != null) {
            return compareSemver(currentSemver, latestSemver) < 0
        }

        val normalizedCurrent = current.trim().lowercase().removePrefix("v")
        val normalizedLatest = latest.trim().lowercase().removePrefix("v")
        if (normalizedCurrent.isBlank() || normalizedCurrent == "unknown") {
            return normalizedLatest.isNotBlank() && normalizedLatest != "unknown"
        }
        return normalizedLatest != normalizedCurrent
    }

    private data class Semver(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val preRelease: String?
    )

    private fun parseSemver(raw: String): Semver? {
        val match = SEMVER.matchEntire(raw.trim()) ?: return null

        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues[3].toIntOrNull() ?: return null
        val preRelease = match.groupValues.getOrNull(4)?.takeIf { it.isNotBlank() }
        return Semver(major, minor, patch, preRelease)
    }

    private fun compareSemver(a: Semver, b: Semver): Int {
        if (a.major != b.major) return a.major.compareTo(b.major)
        if (a.minor != b.minor) return a.minor.compareTo(b.minor)
        if (a.patch != b.patch) return a.patch.compareTo(b.patch)

        if (a.preRelease == null && b.preRelease == null) return 0
        if (a.preRelease == null) return 1
        if (b.preRelease == null) return -1
        return a.preRelease.compareTo(b.preRelease)
    }

    /**
     * Sends a Spark profile result to the backend.
     *
     * @return true if the request succeeded
     */
    fun sendSparkResult(payload: SparkResultPayload): Boolean {
        val json = gson.toJson(payload)
        val url = backendUrl.trimEnd('/') + SPARK_RESULT_PATH

        var attempt = 0
        while (true) {
            val body = json.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url(url)
                .header("X-API-Key", apiKey)
                .header("User-Agent", "ServersPulse-Agent/1.0")
                .post(body)
                .build()

            try {
                httpClient.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        return true
                    }

                    val errorBody = response.body.string().ifBlank { "no body" }
                    logger.warn("Spark result upload rejected (${response.code}): $errorBody")

                    if (response.code in 400..499 && response.code != 429) {
                        if (response.code == 401 || response.code == 403) {
                            logger.error("Authentication failed (${response.code}). Check your API key in config.yml.")
                        }
                        return false
                    }
                }
            } catch (e: IOException) {
                logger.debug("Spark upload attempt $attempt failed: ${e.message}")
            }

            val delay = retryPolicy.delayForAttempt(attempt)
            if (delay == null) {
                logger.warn("All spark result retries exhausted. Dropping result for incident ${payload.incidentId}.")
                return false
            }

            attempt++
            try {
                Thread.sleep(delay)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    /**
     * Sends a player join or leave event to the backend.
     * Fire-and-forget: failures are logged but not retried to avoid blocking
     * the server thread that dispatched the event.
     *
     * @return true if the backend accepted the event
     */
    fun sendPlayerEvent(payload: PlayerEventPayload): Boolean {
        val json = gson.toJson(payload)
        val url = backendUrl.trimEnd('/') + PLAYER_EVENT_PATH
        val body = json.toRequestBody(JSON_MEDIA)
        val request = Request.Builder()
            .url(url)
            .header("X-API-Key", apiKey)
            .header("User-Agent", "ServersPulse-Agent/1.0")
            .post(body)
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val errorBody = response.body.string().ifBlank { "no body" }
                    logger.warn("Player event rejected (${response.code}): $errorBody")
                    false
                } else {
                    true
                }
            }
        } catch (e: IOException) {
            logger.debug("Player event send failed: ${e.message}")
            false
        }
    }

    @Volatile private var closed = false

    private fun postWithRetry(url: String, json: String): SnapshotResult? {
        var attempt = 0
        while (!closed) {
            try {
                return doPost(url, json)
            } catch (e: IOException) {
                if (closed) return null
                logger.debug("Ingest attempt $attempt failed: ${e.message}")
            }

            val delay = retryPolicy.delayForAttempt(attempt)
            if (delay == null) {
                logger.warn("All ingest retries exhausted. Dropping snapshot.")
                return null
            }

            attempt++
            try {
                Thread.sleep(delay)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    private fun doPost(url: String, json: String): SnapshotResult {
        val body = json.toRequestBody(JSON_MEDIA)
        val request = Request.Builder()
            .url(url)
            .header("X-API-Key", apiKey)
            .header("User-Agent", "ServersPulse-Agent/1.0")
            .post(body)
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (response.code == 429) {
                // Retry-After is the remaining cooldown. The hosted service also tells
                // us the full plan interval in its error message.
                val retry = response.header("Retry-After")?.trim()?.toIntOrNull()?.coerceIn(1, 3600)
                val message = try {
                    response.peekBody(1024).string()
                } catch (e: IOException) {
                    logger.debug("Could not read ingest rate limit details")
                    ""
                }
                val minimum = PLAN_INTERVAL.find(message)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 3600)
                logger.warn("Snapshot rate limited (429). Deferring ingestion.")
                return SnapshotResult(IngestResponse("error", null), SnapshotThrottle(retry, minimum))
            }
            if (!response.isSuccessful) {
                val errorBody = response.body.string().ifBlank { "no body" }
                if (response.code >= 500) logger.warn("Ingest returned ${response.code}: $errorBody")
                // Don't retry on 4xx client errors (bad key, validation failures)
                if (response.code in 400..499) {
                    if (response.code == 401 || response.code == 403) {
                        logger.error("Authentication failed (${response.code}). Check your API key in config.yml.")
                    } else {
                        logger.warn("Ingest rejected (${response.code}): $errorBody")
                    }
                    return SnapshotResult(IngestResponse(status = "error", commands = null))
                }
                // The next scheduled snapshot respects the plan quota; an immediate retry does not.
                return SnapshotResult(IngestResponse(status = "error", commands = null))
            }

            val responseBody = response.body.string()
            if (responseBody.isBlank()) {
                return SnapshotResult(IngestResponse(status = "accepted", commands = null))
            }
            val result = try {
                gson.fromJson(responseBody, IngestResponse::class.java) ?: IngestResponse("accepted", null)
            } catch (e: Exception) {
                logger.debug("Failed to parse ingest response: ${e.message}")
                IngestResponse(status = "accepted", commands = null)
            }
            return SnapshotResult(result)
        }
    }

    /**
     * Cleanly shuts down the HTTP client, releasing resources.
     */
    fun shutdown() {
        closed = true
        httpClient.dispatcher.cancelAll()
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
    }
}
