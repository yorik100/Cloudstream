package com.afterdark.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AfterDarkArtworkTest {
    @Test fun tmdbPosterPathProducesPortraitImage() {
        assertEquals(
            "https://image.tmdb.org/t/p/w500/sample-poster.jpg",
            AfterDarkArtwork.imageUrl("/sample-poster.jpg"),
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w1280/sample-backdrop.jpg",
            AfterDarkArtwork.imageUrl("/sample-backdrop.jpg", "w1280"),
        )
    }

    @Test fun preservesAlreadyResolvedTmdbImage() {
        val existing = "https://image.tmdb.org/t/p/w500/real-poster.jpg"
        assertEquals(existing, AfterDarkArtwork.imageUrl(existing))
    }

    @Test fun rejectsBannerLinksAsPosterPaths() {
        for (invalid in listOf(
            "https://imdb.com/images/banner.jpg", "//imdb.com/poster.jpg",
            "backdrop.jpg", "/some.jpg?bad=1", "/a\\b.jpg", "",
        )) assertNull("Should not treat a banner or invalid path as TMDB poster: $invalid",
            AfterDarkArtwork.imageUrl(invalid))
    }

    @Test fun localPosterSelectionNeverNeedsNetwork() {
        fun select(portrait: String? = null, cached: String? = null,
                   original: String? = null, image: String? = null,
                   backdrop: String? = null) = AfterDarkArtwork.posterForItem(
            portrait, cached, original, image, backdrop,
        )
        assertEquals("https://image.tmdb.org/t/p/w500/portrait.jpg",
            select(portrait = "/portrait.jpg", original = "https://example.test/landscape.jpg"))
        assertEquals("https://image.tmdb.org/t/p/w500/cached.jpg",
            select(cached = "https://image.tmdb.org/t/p/w500/cached.jpg", original = "banner"))
        assertEquals("banner", select(original = "banner", image = "image", backdrop = "backdrop"))
        assertEquals("image", select(image = "image", backdrop = "backdrop"))
        assertEquals("backdrop", select(backdrop = "backdrop"))
        assertNull(select())
    }

}
