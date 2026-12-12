plugins {
    id("serverspulse.base")
}

dependencies {
    api(project(":agent-api"))
    implementation(libs.gson)
    implementation(libs.okhttp)
    implementation(libs.snakeyaml)
}

dependencies {
    testImplementation(kotlin("test-junit"))
}

val agentVersionResources = layout.buildDirectory.dir("generated/agent-version")
val generateAgentVersion by tasks.registering {
    inputs.property("version", project.version.toString())
    outputs.dir(agentVersionResources)
    doLast {
        agentVersionResources.get().file("serverspulse-agent-version.txt").asFile.apply {
            parentFile.mkdirs()
            writeText(project.version.toString())
        }
    }
}
sourceSets.main { resources.srcDir(agentVersionResources) }
tasks.processResources { dependsOn(generateAgentVersion) }
