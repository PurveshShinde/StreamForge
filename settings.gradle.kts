rootProject.name = "StreamForge"

val disabled = listOf<String>()

File(rootDir, "extensions").listFiles()
    ?.filter { it.isDirectory && !disabled.contains(it.name) && File(it, "build.gradle.kts").exists() }
    ?.forEach { dir ->
        include(":${dir.name}")
        project(":${dir.name}").projectDir = dir
    }
