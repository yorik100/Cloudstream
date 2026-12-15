version = 2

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
    iconUrl = "https://animes-sama.fr/favicon.ico"
    isCrossPlatform = false
}
