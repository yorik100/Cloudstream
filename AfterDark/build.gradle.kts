version = 124

val publishedIconBase =
    "https://raw.githubusercontent.com/" +
        (System.getenv("GITHUB_REPOSITORY") ?: "yorik100/Cloudstream") +
        "/refs/heads/main/icons"

dependencies {
    // CloudStream supplies coroutines at runtime; GoStrm uses native HTTP.
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    // AndroidX WebKit is accessed optionally via reflection when the host supplies it.
    // CloudStream plugins cannot assume Gradle implementation libraries exist at runtime.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

cloudstream {
    description = "AfterDark / GoStrm - catalogue et lecture natifs"
    authors = listOf("yorik100")
    status = 3
    tvTypes = listOf("Movie", "TvSeries")
    language = "fr"
    iconUrl = "$publishedIconBase/KeepLinkAfterDark.png"
    isCrossPlatform = false
}
