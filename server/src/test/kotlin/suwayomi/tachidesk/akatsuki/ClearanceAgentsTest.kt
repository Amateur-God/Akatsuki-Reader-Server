package suwayomi.tachidesk.akatsuki

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import suwayomi.tachidesk.akatsuki.cloudflare.ClearanceAgents

class ClearanceAgentsTest {
    private val pins = mapOf("kagane.moe" to "browser", "api.example.com" to "flaresolverr")

    @Test
    fun aPinCoversTheDomainAndItsSubdomains() {
        assertEquals("browser", ClearanceAgents.lookup(pins, "kagane.moe"))
        assertEquals("browser", ClearanceAgents.lookup(pins, "api.kagane.moe"))
        assertEquals("browser", ClearanceAgents.lookup(pins, "KAGANE.moe"))
        assertEquals("flaresolverr", ClearanceAgents.lookup(pins, "api.example.com"))
    }

    @Test
    fun otherSitesAreNotPinned() {
        assertNull(ClearanceAgents.lookup(pins, "example.com"))
        assertNull(ClearanceAgents.lookup(pins, "notkagane.moe"))
        assertNull(ClearanceAgents.lookup(pins, "moe"))
    }

    @Test
    fun cookieDomainsAreNormalized() {
        assertEquals("kagane.moe", ClearanceAgents.normalize(".Kagane.moe"))
    }
}
