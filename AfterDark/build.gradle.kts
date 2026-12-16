import com.lagradost.cloudstream3.gradle.tasks.CompileDexTask
import org.gradle.api.attributes.Attribute
import org.gradle.api.tasks.Sync

version = 152
val publishedIconBase =
    "https://raw.githubusercontent.com/" +
        (System.getenv("GITHUB_REPOSITORY") ?: "yorik100/Cloudstream") +
        "/refs/heads/main/icons"

val embeddedWebkit by configurations.creating
val embeddedTor by configurations.creating
val androidClassesJar = Attribute.of("artifactType", String::class.java)
val embeddedWebkitClasses = embeddedWebkit.incoming.artifactView {
    attributes.attribute(androidClassesJar, "android-classes-jar")
}.files
val unpackedWebkitClasses = layout.buildDirectory.dir("embedded-webkit-classes")
val unpackedTorClasses = layout.buildDirectory.dir("embedded-orchid-classes")

dependencies {
    // CloudStream supplies coroutines at runtime; GoStrm uses native HTTP.
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    compileOnly("androidx.webkit:webkit:1.14.0")
    // Orchid is a pure-Java Tor network client. It builds Tor circuits itself,
    // and does not require Orbot, .so libraries, VPNs or remote SOCKS5 lists.
    compileOnly("org.mhatta:orchid:3.3.0")
    // Already present in the CloudStream host; use its TLS and DNS hooks.
    compileOnly("com.squareup.okhttp3:okhttp:4.12.0")
    embeddedTor("org.mhatta:orchid:3.3.0") { isTransitive = false }

    // v110 used document-start injection in every frame, including Cloudflare's
    // cross-origin Turnstile iframe. Embed WebKit classes so that capability is
    // available inside the .cs3 instead of depending on the host class loader.
    embeddedWebkit("androidx.webkit:webkit:1.14.0") {
        isTransitive = false
    }

    testImplementation("org.mhatta:orchid:3.3.0")
    testImplementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

val unpackEmbeddedWebkit by tasks.registering(Sync::class) {
    from({ embeddedWebkitClasses.files.map { zipTree(it) } })
    include("**/*.class")
    into(unpackedWebkitClasses)
}

val unpackEmbeddedTor by tasks.registering(Sync::class) {
    from({ embeddedTor.files.map { zipTree(it) } })
    include("**/*.class")
    into(unpackedTorClasses)
}

tasks.named<CompileDexTask>("compileDex") {
    dependsOn(unpackEmbeddedTor)
    input.from(unpackedTorClasses)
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
