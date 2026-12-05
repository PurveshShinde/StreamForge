import org.jetbrains.kotlin.konan.properties.Properties

version = 17

android {
    namespace = "com.AniVortex"

    defaultConfig {
        val properties = Properties()
        val localPropsFile = project.rootProject.file("local.properties")
        if (localPropsFile.exists()) {
            localPropsFile.inputStream().use { properties.load(it) }
        }
        fun secretOrEmpty(key: String): String =
            properties.getProperty(key) ?: System.getenv(key) ?: ""

        android.buildFeatures.buildConfig = true
        buildConfigField("String", "TMDB_KEY", "\"${secretOrEmpty("TMDB_KEY")}\"")
    }
}

cloudstream {
    language = "hi"
    description = "AniVortex — Anime, movies & TV series streaming (reconstructed from GPLv3+ v17 binary)"
    authors = listOf("Phisher98")

    /**
     * Status int:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     */
    status = 1
    tvTypes = listOf(
        "Anime",
        "AnimeMovie",
        "OVA",
        "TvSeries",
        "Movie"
    )

    iconUrl = "https://anivortex.in/images/anivortex_logo_transparent.webp"
}
