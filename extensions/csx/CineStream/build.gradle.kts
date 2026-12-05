import org.jetbrains.kotlin.konan.properties.Properties

version = 487
android {
    defaultConfig {
        val properties = Properties()
        val localPropsFile = project.rootProject.file("local.properties")
        if (localPropsFile.exists()) {
            localPropsFile.inputStream().use { properties.load(it) }
        }
        fun secretOrEmpty(key: String): String =
            properties.getProperty(key) ?: System.getenv(key) ?: ""

        android.buildFeatures.buildConfig=true
        buildConfigField("String", "SIMKL_API", "\"${secretOrEmpty("SIMKL_API")}\"")
        buildConfigField("String", "TMDB_KEY", "\"${secretOrEmpty("TMDB_KEY")}\"")
        buildConfigField("String", "CASTLE_KEY", "\"${secretOrEmpty("CASTLE_KEY")}\"")
        buildConfigField("String", "MOVIEBLAST_TOKEN", "\"${secretOrEmpty("MOVIEBLAST_TOKEN")}\"")
        buildConfigField("String", "MOVIEBLAST_API", "\"${secretOrEmpty("MOVIEBLAST_API")}\"")
        buildConfigField("String", "MOVIEBLAST_KEY", "\"${secretOrEmpty("MOVIEBLAST_KEY")}\"")
    }
}

cloudstream {
    language = "en"
    description = "One stop solution for Movies, Series, Anime, AsianDrama and Torrents"
    authors = listOf("megix")
    status = 1
    tvTypes = listOf(
        "TvSeries",
        "Movie",
        "AsianDrama",
        "Anime",
        "Torrent"
    )

    iconUrl = "https://github.com/SaurabhKaperwan/CSX/raw/refs/heads/master/CineStream/icon.png"
}
