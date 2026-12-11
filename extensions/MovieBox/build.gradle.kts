@file:Suppress("UnstableApiUsage")

version = 2

android {
    namespace = "com.purveshshinde.streamforge.moviebox"
}

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/PurveshShinde/StreamForge/main/extensions/MovieBox/moviebox_logo.png"
    language = "en"
    description = "Stream movies and TV shows from MovieBox"
    authors = listOf("PurveshShinde")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
}
