import com.lagradost.cloudstream3.gradle.tasks.CompileDexTask

version = 164
val publishedIconBase =
    "https://raw.githubusercontent.com/" +
        (System.getenv("GITHUB_REPOSITORY") ?: "yorik100/Cloudstream") +
        "/refs/heads/main/icons"

// CloudStream dexes only the Kotlin output by default. Include WebKit for hosts
// without the mute and document-start adapters. The rendering engine is Android's.
val webkitModule = "androidx.webkit:webkit:1.11.0"
val webkitArchive = configurations.create("webkitArchive") {
    isCanBeConsumed = false
    isTransitive = false
}
dependencies {
    compileOnly(webkitModule)
    add(webkitArchive.name, "$webkitModule@aar")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    // CloudStream host supplies these classes at runtime.
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

val webkitClasses = tasks.register<Sync>("unpackAfterDarkWebKit") {
    from(provider {
        val aar = zipTree(webkitArchive.singleFile)
        zipTree(aar.matching { include("classes.jar") }.singleFile)
    })
    include("**/*.class")
    into(layout.buildDirectory.dir("intermediates/afterdark-webkit"))
}

tasks.withType<CompileDexTask>().configureEach {
    input.from(webkitClasses)
}

tasks.withType<Zip>().configureEach {
    if (name == "make") {
        from("LICENSE-AndroidX-WebKit.txt") { into("META-INF") }
    }
}

cloudstream {
    description = "AfterDark / GoStrm - validation et lecture en WebView, catalogue TMDB"
    authors = listOf("yorik100")
    status = 3
    tvTypes = listOf("Movie", "TvSeries")
    language = "fr"
    iconUrl = "$publishedIconBase/KeepLinkAfterDark.png"
    isCrossPlatform = false
}
