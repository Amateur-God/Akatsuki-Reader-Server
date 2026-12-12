package suwayomi.tachidesk.akatsuki

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import xyz.nulldev.androidcompat.webkit.KcefWebSettings

class UserAgentMetadataTest {
    @Test
    fun androidUserAgentGetsMatchingHints() {
        val ua = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Mobile Safari/537.36"
        val metadata = KcefWebSettings.userAgentMetadataFor(ua)!!
        assertEquals("Android", metadata.platform)
        assertEquals("10.0.0", metadata.platformVersion)
        assertEquals(true, metadata.mobile)
        assertEquals("149", metadata.brands!!.first { it.brand == "Google Chrome" }.version)
        assertEquals("149.0.0.0", metadata.fullVersion)
        assertEquals("Linux armv81", KcefWebSettings.navigatorPlatformFor(ua))
    }

    @Test
    fun desktopLinuxUserAgentGetsMatchingHints() {
        val ua = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/153.0.7151.68 Safari/537.36"
        val metadata = KcefWebSettings.userAgentMetadataFor(ua)!!
        assertEquals("Linux", metadata.platform)
        assertEquals(false, metadata.mobile)
        assertEquals("x86", metadata.architecture)
        assertEquals("153.0.7151.68", metadata.fullVersionList!!.first { it.brand == "Chromium" }.version)
        assertEquals("Linux x86_64", KcefWebSettings.navigatorPlatformFor(ua))
    }

    @Test
    fun nonChromeUserAgentKeepsTheEnginesHints() {
        assertNull(KcefWebSettings.userAgentMetadataFor("Mozilla/5.0 (X11; Linux x86_64; rv:140.0) Gecko/20100101 Firefox/140.0"))
    }
}
