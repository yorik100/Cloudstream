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
}
