@file:Suppress("UnstableApiUsage")

dependencies {
    compileOnly("com.google.android.material:material:1.4.0")
}

version = 1

android {
    namespace = "com.purveshshinde.streamforge.cinestream"
}

cloudstream {
    language = "en"
    description = "One stop solution for Movies, Series, Anime, AsianDrama and Torrents"
    authors = listOf("PurveshShinde")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "AsianDrama", "Anime", "Torrent")
    iconUrl = "https://raw.githubusercontent.com/PurveshShinde/StreamForge/main/extensions/CineStream/cinestream_logo.png"
}
