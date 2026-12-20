version = 76

val publishedIconBase =
    "https://raw.githubusercontent.com/" +
        (System.getenv("GITHUB_REPOSITORY") ?: "yorik100/Cloudstream") +
        "/refs/heads/main/icons"

dependencies {
    // CloudStream already provides coroutines at runtime.
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    // Per-WebView audio mute, never the app-wide audio stream (WebView 1.11+).
    implementation("androidx.webkit:webkit:1.11.0")
}

cloudstream {
    description = "Frembed · Lecteurs gratuits et VIP en parallèle · réglage WebView VIP visible/masquée (alpha 0.00)"
    authors = listOf("yorik100")
    status = 3
    tvTypes = listOf("Movie", "TvSeries")
    language = "fr"
    iconUrl = "$publishedIconBase/KeepLinkFrembed.png"
    // CS3D exécute les extensions Android .cs3 via dex2jar et des shims Android.
    // Ne pas demander le JAR "cross-platform" du plugin Gradle : Frembed
    // utilise volontairement android.webkit.WebView pour le parcours VIP.
    isCrossPlatform = false
}
