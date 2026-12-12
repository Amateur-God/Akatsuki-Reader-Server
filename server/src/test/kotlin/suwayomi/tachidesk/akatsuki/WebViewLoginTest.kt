package suwayomi.tachidesk.akatsuki

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import suwayomi.tachidesk.global.controller.WEBVIEW_UNAUTHORIZED_CODE
import suwayomi.tachidesk.global.controller.WEBVIEW_UNAUTHORIZED_REASON
import java.io.File

class WebViewLoginTest {
    /** The page shows its login form only for the close the server sends a socket that isn't logged in. */
    @Test
    fun webViewPageShowsLoginForTheServersClose() {
        val page = listOf("src/main/jte/Webview.kte", "server/src/main/jte/Webview.kte").map(::File).first { it.exists() }.readText()
        val check = "e.code === $WEBVIEW_UNAUTHORIZED_CODE && e.reason === \"$WEBVIEW_UNAUTHORIZED_REASON\""
        assertTrue(page.contains(check), "Webview.kte no longer checks for: $check")
    }
}
