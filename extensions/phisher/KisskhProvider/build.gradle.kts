
import org.jetbrains.kotlin.konan.properties.Properties
// use an integer for version numbers
version = 19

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
        buildConfigField("String", "KissKh", "\"${secretOrEmpty("KissKh")}\"")
        buildConfigField("String", "KisskhSub", "\"${secretOrEmpty("KisskhSub")}\"")

    }
}


cloudstream {
    language = "en"
    // All of these properties are optional, you can safely remove them

    // description = "Lorem Ipsum"
     authors = listOf("Phisher98,Hexated,Peerless")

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
    )

    iconUrl = "https://www.google.com/s2/favicons?domain=kisskh.co&sz=%size%"

    isCrossPlatform = true
}
