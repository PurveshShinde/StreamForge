rootProject.name = "PersonalCloudstreamRepo"

// Plugins listed here are excluded from the build.
val disabled = listOf<String>(
    // "WatchParty" // Postponed until final stage
)

val extensionsRoot = File(rootDir, "extensions")
extensionsRoot.listFiles()?.filter { it.isDirectory }?.forEach { groupDir ->
    groupDir.listFiles()?.filter { it.isDirectory }?.forEach { pluginDir ->
        if (!disabled.contains(pluginDir.name) && File(pluginDir, "build.gradle.kts").exists()) {
            include(":extensions:${groupDir.name}:${pluginDir.name}")
        }
    }
}
