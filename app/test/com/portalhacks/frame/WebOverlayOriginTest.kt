package com.portalhacks.frame

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebOverlayOriginTest {

    @Test
    fun sameOriginPreservesMusicAssistantAndSonosSpaSubroutesAcrossReopens() {
        assertTrue(
            SlideshowComposeActivity.isSameWebAppOrigin(
                "http://192.168.50.10:8095/#/playlists",
                "http://192.168.50.10:8095"
            )
        )
        assertTrue(
            SlideshowComposeActivity.isSameWebAppOrigin(
                "https://play.sonos.com:443/en-us/web-app/browse/favorites",
                "https://play.sonos.com/en-us/web-app"
            )
        )
        assertTrue(
            SlideshowComposeActivity.isSameWebAppOrigin(
                "http://homeassistant.local:8123/lovelace/0",
                "http://HOMEASSISTANT.LOCAL:8123"
            )
        )
    }

    @Test
    fun differentPortsHostsOrSchemesReloadTargetAppCleanly() {
        assertFalse(
            SlideshowComposeActivity.isSameWebAppOrigin(
                "http://192.168.50.10:8123/lovelace/0",
                "http://192.168.50.10:8095"
            )
        )
        assertFalse(
            SlideshowComposeActivity.isSameWebAppOrigin(
                "https://play.sonos.com/en-us/web-app",
                "http://192.168.50.10:8095"
            )
        )
        assertFalse(
            SlideshowComposeActivity.isSameWebAppOrigin(
                null,
                "http://192.168.50.10:8095"
            )
        )
    }
}
