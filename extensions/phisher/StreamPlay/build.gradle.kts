@file:Suppress("UnstableApiUsage")

import org.jetbrains.kotlin.konan.properties.Properties

version = 653

android {
    buildFeatures {
        buildConfig = true
        viewBinding = true
    }
    defaultConfig {
        val properties = Properties()
        val localPropsFile = project.rootProject.file("local.properties")
        if (localPropsFile.exists()) {
            localPropsFile.inputStream().use { properties.load(it) }
        }
        fun secretOrEmpty(key: String): String =
            properties.getProperty(key) ?: System.getenv(key) ?: ""

        android.buildFeatures.buildConfig=true
        val buildConfigKeys = listOf(
            "TMDB_API",
            "ZSHOW_API",
            "ANICHI_API",
            "KissKh",
            "KisskhSub",
            "SUPERSTREAM_THIRD_API",
            "SUPERSTREAM_FOURTH_API",
            "SUPERSTREAM_FIRST_API",
            "PROXYAPI",
            "KAISVA",
            "MOVIEBOX_SECRET_KEY_ALT",
            "MOVIEBOX_SECRET_KEY_DEFAULT",
            "KAIMEG",
            "KAIDEC",
            "KAIENC",
            "VideasyDEC",
            "YFXENC",
            "YFXDEC",
            "NuvFeb",
            "ANICHI_APP"
        )
        buildConfigKeys.forEach { key ->
            buildConfigField("String", key, "\"${secretOrEmpty(key)}\"")
        }
    }
}

dependencies {
    implementation("com.google.android.material:material:1.14.0")
}

cloudstream {
    language = "en"
    // All of these properties are optional, you can safely remove them

     description = "#1 best extention based on MultiAPI"
     authors = listOf("Phisher98", "Hexated")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 1 // will be 3 if unspecified
    tvTypes = listOf(
        "AsianDrama",
        "TvSeries",
        "Anime",
        "Movie",
        "Cartoon",
        "AnimeMovie"
    )

    iconUrl = "https://i3.wp.com/yt3.googleusercontent.com/ytc/AIdro_nCBArSmvOc6o-k2hTYpLtQMPrKqGtAw_nC20rxm70akA=s900-c-k-c0x00ffffff-no-rj?ssl=1"

    requiresResources = true
    isCrossPlatform = false

}

dependencies {
    // FIXME remove this when crossplatform is fully supported
    val cloudstream by configurations
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.browser:browser:1.10.0")
    cloudstream("com.lagradost:cloudstream3:pre-release")
}
