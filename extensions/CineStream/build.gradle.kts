@file:Suppress("UnstableApiUsage")

version = 1

android {
    namespace = "com.purveshshinde.streamforge.cinestream"
}

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/PurveshShinde/StreamForge/main/extensions/CineStream/cinestream_logo.png"
    language = "en"
    description = "Stream movies, TV series, and anime from CineStream, CineSimkl, and CineTmdb"
    authors = listOf("PurveshShinde")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime")
}
