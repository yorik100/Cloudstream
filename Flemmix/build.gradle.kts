import com.lagradost.cloudstream3.gradle.tasks.GenerateManifestTask

version = 69

val publishedIconBase =
    "https://raw.githubusercontent.com/" +
        (System.getenv("GITHUB_REPOSITORY") ?: "yorik100/Cloudstream") +
        "/refs/heads/main/icons"

dependencies {
    // Jsoup exposes JSpecify type-use annotations (for example @Nullable).
    // Kotlin needs the annotation classes on the compile classpath even
    // though they are not required at runtime.
    compileOnly("org.jspecify:jspecify:1.0.0")

    // CloudStream already provides coroutines at runtime.
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
}

cloudstream {
    description = "Flemmix/Wiflix · CS3D WebView distante compatible, diagnostic partagé, WebView : appui Android neutre avant dézoom automatique, repli par scroll, masquée/non interactive au choix, épisodes VF/VOSTFR, sources VF et VOSTFR séparées, priorité VF, WebView fiche uniquement pour découvrir les adresses, extraction HTTP native parallèle et unique, aucune source WebView, lecture native"
    authors = listOf("yorik100")
    status = 3
    tvTypes = listOf("Movie", "TvSeries")
    language = "fr"
    isCrossPlatform = false
    iconUrl = "$publishedIconBase/KeepLinkFlemmix.png"
}

// Le nom technique du projet reste "Flemmix" afin de produire un fichier
// Flemmix.cs3 valide. Le nom embarqué et affiché par CloudStream garde le slash.
tasks.withType<GenerateManifestTask>().configureEach {
    pluginName.set("Flemmix/Wiflix")
}
