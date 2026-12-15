version = 10

val publishedIconBase =
    "https://raw.githubusercontent.com/" +
        (System.getenv("GITHUB_REPOSITORY") ?: "yorik100/Cloudstream") +
        "/refs/heads/main/icons"

dependencies {
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    compileOnly("org.jspecify:jspecify:1.0.0")
}

cloudstream {
    description = "Anime-Sama · saisons, VO/VOSTFR, VF et lecteurs de secours"
    authors = listOf("yorik100")
    status = 3
    tvTypes = listOf("Anime", "AnimeMovie")
    language = "fr"
    iconUrl = "$publishedIconBase/KeepLinkAnimeSama.png"
    isCrossPlatform = false
}
