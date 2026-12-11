@file:Suppress("UnstableApiUsage")

dependencies {
    compileOnly("com.google.android.material:material:1.4.0")
}

version = 2

android {
    namespace = "com.purveshshinde.streamforge.vegamovies"
}

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/PurveshShinde/StreamForge/main/extensions/VegaMovies/vegamovies_logo.png"
    language = "hi"
    description = "Stream and download movies and web series from VegaMovies"
    authors = listOf("PurveshShinde")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime")
}
