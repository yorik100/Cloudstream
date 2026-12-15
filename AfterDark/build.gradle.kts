import com.lagradost.cloudstream3.gradle.tasks.CompileDexTask
import org.gradle.api.attributes.Attribute
import org.gradle.api.tasks.Sync

version = 127

val publishedIconBase =
    "https://raw.githubusercontent.com/" +
        (System.getenv("GITHUB_REPOSITORY") ?: "yorik100/Cloudstream") +
        "/refs/heads/main/icons"

val embeddedWebkit by configurations.creating
val androidClassesJar = Attribute.of("artifactType", String::class.java)
val embeddedWebkitClasses = embeddedWebkit.incoming.artifactView {
    attributes.attribute(androidClassesJar, "android-classes-jar")
}.files
val unpackedWebkitClasses = layout.buildDirectory.dir("embedded-webkit-classes")

dependencies {
    // CloudStream supplies coroutines at runtime; GoStrm uses native HTTP.
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    compileOnly("androidx.webkit:webkit:1.14.0")

    // v110 used document-start injection in every frame, including Cloudflare's
    // cross-origin Turnstile iframe. Embed WebKit classes so that capability is
    // available inside the .cs3 instead of depending on the host class loader.
    embeddedWebkit("androidx.webkit:webkit:1.14.0") {
        isTransitive = false
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

val unpackEmbeddedWebkit by tasks.registering(Sync::class) {
    from({ embeddedWebkitClasses.files.map { zipTree(it) } })
    include("**/*.class")
    into(unpackedWebkitClasses)
}

tasks.named<CompileDexTask>("compileDex") {
    dependsOn(unpackEmbeddedWebkit)
    input.from(unpackedWebkitClasses)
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
