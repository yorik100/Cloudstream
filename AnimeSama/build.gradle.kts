version = 28

val publishedIconBase =
    "https://raw.githubusercontent.com/" +
        (System.getenv("GITHUB_REPOSITORY") ?: "yorik100/Cloudstream") +
        "/refs/heads/main/icons"

dependencies {
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    compileOnly("org.jspecify:jspecify:1.0.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20251224")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
}

cloudstream {
    description = "Anime-Sama · séries, films, OAV et séries dérivées en VF et VOSTFR"
    authors = listOf("yorik100")
    status = 3
    tvTypes = listOf("Anime", "AnimeMovie")
    language = "fr"
    iconUrl = "$publishedIconBase/KeepLinkAnimeSama.png"
    isCrossPlatform = false
}
