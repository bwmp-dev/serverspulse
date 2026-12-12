package com.serverspulse.agent.core

import com.serverspulse.agent.api.*
import com.serverspulse.agent.core.command.ConsoleCommandRunner
import com.serverspulse.agent.core.config.AgentConfig
import com.serverspulse.agent.core.config.ConfigLoader
import java.nio.file.Files
import kotlin.test.*

class AgentOnboardingTest {
    private val folder = Files.createTempDirectory("sp-onboarding").toFile()
    private val messages = mutableListOf<String>()
    private val errors = mutableListOf<String>()
    private val log = object : LoggerAdapter {
        override fun info(message: String) { messages.add(message) }
        override fun warn(message: String) { messages.add(message) }
        override fun error(message: String) { errors.add(message) }
        override fun error(message: String, throwable: Throwable) = throw throwable
        override fun debug(message: String) = Unit
    }

    private fun platform(id: String, version: String, label: String = "serverspulse") = object : PlatformAdapter {
        override val platformId = id
        override val mcVersion = version
        override val commandLabel = label
        override fun dataFolder() = folder
        override fun logger() = log
        override fun server() = error("No server reads before registration")
        override fun scheduler() = error("No tasks before registration")
        override fun worlds() = emptyList<WorldIntrospection>()
        override fun registerCommands(registry: CommandRegistry) = error("Commands belong to the platform")
        override val capabilities = object : VersionCapabilities {
            override val supportsMspt = false
            override val supportsNativeTickTimes = false
            override val supportsAsyncChunkStats = false
            override val supportsTpsApi = false
        }
    }

    private fun startUnregistered(adapter: PlatformAdapter) {
        check(ConfigLoader.resolveDataFolder(folder) == folder)
        val runtime = AgentRuntime(adapter, object : ConsoleCommandRunner {
            override fun run(command: String) = error("No commands before registration")
        })
        runtime.start()
        assertFalse(runtime.status().running)
    }

    @AfterTest fun cleanup() { folder.deleteRecursively() }

    @Test fun firstRunGivesSetupLinkAndPlatformCommand() {
        startUnregistered(platform("Paper", "1.21"))
        assertTrue(messages.any { it.endsWith("https://serverspulse.com/dashboard/servers/new/?platform=bukkit") })
        assertTrue(messages.any { "/serverspulse register <code>" in it })
        messages.clear()
        startUnregistered(platform("velocity", "4.3.1", "serverspulseproxy"))
        assertTrue(messages.any { it.endsWith("?platform=velocity-v4") })
        assertTrue(messages.any { "/serverspulseproxy register <code>" in it })
        assertTrue(errors.isEmpty())
    }

    @Test fun invalidIntervalStillReportsConfigErrors() {
        folder.resolve("config.yml").writeText("interval-seconds: 1")
        startUnregistered(platform("Fabric", "1.21"))
        assertTrue(errors.any { "interval-seconds" in it })
        assertFalse(messages.any { "dashboard/servers/new" in it })
    }

    @Test fun customBackendDoesNotSendOperatorsToHostedRegistration() {
        folder.resolve("config.yml").writeText("backend-url: https://private.example")
        startUnregistered(platform("minestom", "26.2"))
        assertTrue(messages.any { "executeConsoleCommand" in it })
        assertFalse(messages.any { "serverspulse.com" in it || "private.example" in it })
        assertTrue(errors.isEmpty())
    }

    @Test fun capabilityReportReflectsLocalOptInAndIntervalEvenWithoutPlayerData() {
        val paper = platform("Paper", "1.21")
        val defaults = AgentCapabilityReport.resolve(paper, AgentConfig())
        assertContains(defaults, "spark_profile_opt_out")
        assertContains(defaults, "snapshot_interval_seconds=30")
        assertFalse("spark_profile_opt_in" in defaults)
        val enabled = AgentCapabilityReport.resolve(paper, AgentConfig(
            allowBackendSparkProfiling = true, intervalSeconds = 10, collectPlayerData = false
        ))
        assertContains(enabled, "spark_profile_opt_in")
        assertContains(enabled, "snapshot_interval_seconds=10")
        assertFalse("spark_profile_opt_out" in enabled)
    }
}
