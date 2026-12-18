@file:Suppress("UnstableApiUsage")

plugins {
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.0"
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // compileOnly: provided by the CloudStream host app at runtime
    compileOnly("androidx.navigation:navigation-fragment-ktx:2.7.7")
    compileOnly("com.jaredrummler:colorpicker:1.1.0")
    compileOnly("androidx.media3:media3-ui:1.8.0")
    compileOnly("androidx.media3:media3-common:1.8.0")
    compileOnly("com.google.android.material:material:1.4.0")
    compileOnly("androidx.compose.material3:material3:1.2.1")
    compileOnly("androidx.compose.ui:ui:1.6.7")
    compileOnly("androidx.compose.runtime:runtime:1.6.7")
    testImplementation("androidx.compose.runtime:runtime:1.6.7")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("org.json:json:20240303")
}

version = 3

android {
    namespace = "com.purveshshinde.streamforge.moviesync"

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }
}

cloudstream {
    authors = listOf("PurveshShinde")
    status = 1
    tvTypes = listOf("Others")
    iconUrl = "https://raw.githubusercontent.com/PurveshShinde/StreamForge/main/extensions/MovieSync/moviesync_logo.png"
    description = "Watch movies and TV series together in real-time with live chat and Bring-Your-Own Firebase sync."
    requiresResources = true
}
