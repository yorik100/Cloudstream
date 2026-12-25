package com.flemmix.cloudstream

fun main() {
    var checks = 0
    fun checkCase(name: String, condition: Boolean) {
        check(condition) { "ÉCHEC: $name" }
        checks++
    }
    val rotating = listOf(
        "https://brittanytotalunder.com/e/8jyuxbmpnqvh",
        "https://allisonargueworker.com/e/09xdp4huzyef",
        "https://megankiddifference.com/e/abcDEF12345",
        "https://fresh-domain.example/e/ABCDEFGH9876?token=redacted",
        "https://voe-future.example:443/e/ZXCVBN765432/"
    )
    rotating.forEach { url ->
        checkCase("candidate $url", FlemmixHostFamilies.isVoeEmbedCandidate(url))
        checkCase("discovery accepts $url", FlemmixHostFamilies.isSupportedEmbed(url))
        checkCase("native family $url", FlemmixHostFamilies.identify("Lecteur", url)=="voe")
        checkCase("explicit voe $url", FlemmixHostFamilies.identify("VOE", url)=="voe")
        val generic = FlemmixSourceNaming.SourceLabel("Flemmix", "Flemmix · Lecteur")
        checkCase("source name $url", FlemmixSourceNaming.withResolvedHost(generic,url).name=="Flemmix · Voe")
        checkCase("VF suffix $url", FlemmixSourceNaming.withResolvedHost(
            FlemmixSourceNaming.SourceLabel("VF", "VF · Flemmix/Wiflix · Lecteur HD"), url
        ).name == "VF · Flemmix/Wiflix · Voe")
    }
    val invalid = listOf(
        "http://brittanytotalunder.com/e/8jyuxbmpnqvh",
        "https://user:pass@brittanytotalunder.com/e/8jyuxbmpnqvh",
        "https://brittanytotalunder.com:8080/e/8jyuxbmpnqvh",
        "https://fake.example/advert/click",
        "https://fake.example/e/short",
        "https://fake.example/e/validtoken/another",
        "https://fake.example/e/not-a-video.mp4",
        "javascript:alert(1)",
        "https://fake.example/",
    )
    invalid.forEach { url ->
        checkCase("reject candidate $url", !FlemmixHostFamilies.isVoeEmbedCandidate(url))
        checkCase("reject unsupported $url", !FlemmixHostFamilies.isSupportedEmbed(url))
    }
    checkCase("known Uqload remains", FlemmixHostFamilies.isSupportedEmbed("https://uqload.vc/e/ABCDEFGH") &&
        FlemmixHostFamilies.identify("Lecteur", "https://uqload.vc/e/ABCDEFGH")=="uqload")
    checkCase("known MixDrop wins over /e/", FlemmixHostFamilies.identify("Lecteur", "https://miixdrop.st/e/ABCDEFGH")=="mixdrop")
    checkCase("explicit DdStream wins over /e/", FlemmixHostFamilies.identify("DdStream", "https://unknown.example/e/ABCDEFGH")=="dood")
    checkCase("explicit reader label is preserved", FlemmixSourceNaming.withResolvedHost(
        FlemmixSourceNaming.SourceLabel("Flemmix", "Flemmix · DdStream"), rotating[0]
    ).name=="Flemmix · DdStream")
    println("PASS $checks Flemmix VOE host, label and safety scenarios")
}
