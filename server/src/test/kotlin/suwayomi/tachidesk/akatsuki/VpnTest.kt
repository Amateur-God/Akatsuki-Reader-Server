package suwayomi.tachidesk.akatsuki

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import suwayomi.tachidesk.akatsuki.vpn.VpnManager
import suwayomi.tachidesk.akatsuki.vpn.VpnRotation
import suwayomi.tachidesk.akatsuki.vpn.VpnRotation.Decision
import suwayomi.tachidesk.akatsuki.vpn.VpnServers
import suwayomi.tachidesk.akatsuki.vpn.WireproxyBinary
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

class VpnTest {
    private val servers = listOf("de", "nl", "se")

    @Test
    fun aBlockedSiteMovesToTheNextServerItHasNotRefused() {
        val r = VpnRotation()
        r.recordBlock("nl", "site.example", 0)
        r.recordBlock("de", "site.example", 100)
        assertEquals(Decision.Switch("se"), r.next("de", servers, "site.example", 100))
    }

    @Test
    fun noSwitchWhenTheSiteRefusedEveryServer() {
        val r = VpnRotation()
        servers.forEach { r.recordBlock(it, "site.example", 0) }
        assertTrue(r.next("de", servers, "site.example", 10) is Decision.Stay)
        // other sites still move on, and the memory fades
        assertEquals(Decision.Switch("nl"), r.next("de", servers, "other.example", 10))
        assertEquals(Decision.Switch("nl"), r.next("de", servers, "site.example", 7 * 3600))
    }

    @Test
    fun switchesAreSpacedAndCappedUnlessTheTunnelIsDead() {
        val r = VpnRotation(minIntervalSeconds = 300, maxPerHour = 2)
        r.recordSwitch(1000)
        assertTrue(r.next("de", servers, "a.example", 1100) is Decision.Stay)
        assertEquals(Decision.Switch("nl"), r.next("de", servers, null, 1100, urgent = true))
        r.recordSwitch(1400)
        assertTrue(r.next("de", servers, "a.example", 1800) is Decision.Stay)
        assertEquals(Decision.Switch("nl"), r.next("de", servers, "a.example", 1000 + 3601))
    }

    @Test
    fun failingServersAreSkippedForAWhile() {
        val r = VpnRotation()
        r.recordFailure("nl", 0)
        assertEquals(Decision.Switch("se"), r.next("de", servers, null, 60, urgent = true))
        assertTrue(r.isFailing("nl", 60))
        assertFalse(r.isFailing("nl", 3600))
        assertTrue(r.next("de", listOf("de"), null, 60, urgent = true) is Decision.Stay)
    }

    private val config =
        """
        [Interface]
        PrivateKey = aBcDeFgHiJkLmNoPqRsTuVwXyZ0123456789abcdEFG=
        Address = 10.64.1.2/32, fc00::2/128
        DNS = 10.64.0.1
        PostUp = iptables -A OUTPUT -j ACCEPT

        [Peer]
        PublicKey = ZYXWVUTSRQPONMLKJIHGFEDCBA9876543210zyxwvuA=
        AllowedIPs = 0.0.0.0/0, ::0/0
        Endpoint = de1.vpn.example:51820 # Frankfurt
        """.trimIndent()

    @Test
    fun configsAreCheckedAndStoredPrivately() {
        assertEquals("de1.vpn.example:51820", VpnServers.parse(config))
        val noPeer = assertThrows(IllegalArgumentException::class.java) { VpnServers.parse(config.substringBefore("[Peer]")) }
        assertFalse(noPeer.message!!.contains("aBcDeF"))
        assertThrows(IllegalArgumentException::class.java) { VpnServers.parse(config.replace("PrivateKey", "# PrivateKey")) }
        assertThrows(IllegalArgumentException::class.java) { VpnServers.parse("not a config") }

        val dir = Files.createTempDirectory("vpn-test").toFile()
        try {
            val store = VpnServers(dir)
            val server = store.add("Frankfurt 1", config)
            assertEquals("de1.vpn.example:51820", server.endpoint)
            assertEquals(listOf("Frankfurt 1"), store.list().map { it.name })
            assertEquals(
                "rw-------",
                java.nio.file.attribute.PosixFilePermissions
                    .toString(Files.getPosixFilePermissions(server.file.toPath())),
            )
            assertThrows(IllegalArgumentException::class.java) { store.add("../escape", config) }
            assertTrue(store.remove("Frankfurt 1"))
            assertTrue(store.list().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aStandaloneWireproxyConfigLosesItsOwnProxySection() {
        val standalone = "# Mullvad relay: gb-lon-wg-001\n" + config + "\n\n[Socks5]\nBindAddress = 127.0.0.1:1080\n"
        val kept = VpnServers.wireGuardOnly(standalone)
        assertFalse(kept.contains("Socks5") || kept.contains("1080"))
        assertTrue(kept.startsWith("# Mullvad relay"))
        assertEquals("de1.vpn.example:51820", VpnServers.parse(kept))
    }

    @Test
    fun keysAreRedacted() {
        val line = "bad key aBcDeFgHiJkLmNoPqRsTuVwXyZ0123456789abcdEFG= here"
        assertEquals("bad key [key] here", VpnManager.redact(line))
    }

    @Test
    fun theExecutableComesOutOfTheReleaseArchive() {
        val exe = ByteArray(3000) { (it % 251).toByte() }
        val tar = ByteArrayOutputStream()

        fun entry(
            name: String,
            data: ByteArray,
        ) {
            val header = ByteArray(512)
            name.toByteArray().copyInto(header)
            "%011o".format(data.size).toByteArray().copyInto(header, 124)
            header[156] = '0'.code.toByte()
            tar.write(header)
            tar.write(data)
            tar.write(ByteArray((512 - data.size % 512) % 512))
        }
        entry("README.md", "readme".toByteArray())
        entry("wireproxy", exe)
        tar.write(ByteArray(1024))
        val gz = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(tar.toByteArray()) } }.toByteArray()
        assertArrayEquals(exe, WireproxyBinary.extractFromTarGz(gz.inputStream(), "wireproxy"))
        assertNull(WireproxyBinary.extractFromTarGz(gz.inputStream(), "wireproxy.exe"))
    }

    @Test
    fun platformsMapToReleaseFiles() {
        assertEquals("linux_amd64", WireproxyBinary.assetFor("Linux", "amd64")?.suffix)
        assertEquals("linux_arm64", WireproxyBinary.assetFor("Linux", "aarch64")?.suffix)
        assertEquals("linux_arm", WireproxyBinary.assetFor("Linux", "arm")?.suffix)
        assertEquals("windows_amd64", WireproxyBinary.assetFor("Windows 11", "amd64")?.suffix)
        assertEquals("darwin_arm64", WireproxyBinary.assetFor("Mac OS X", "aarch64")?.suffix)
        assertNull(WireproxyBinary.assetFor("Windows 11", "aarch64"))
    }

    @Test
    fun threeRateLimitsInTwoMinutesTrigger() {
        val w = VpnManager.RateLimitWatch
        assertFalse(w.record("rl.example", 0))
        assertFalse(w.record("rl.example", 10))
        assertTrue(w.record("rl.example", 20))
        assertFalse(w.record("rl.example", 30))
        assertFalse(w.record("rl2.example", 0))
        assertFalse(w.record("rl2.example", 200))
        assertFalse(w.record("rl2.example", 400))
    }

    @Test
    fun theTunnelPrefersIpv4() {
        val text = VpnManager.wrapperText(java.io.File("/data/servers/de.conf"), 40180)
        assertTrue(text.startsWith("WGConfig = /data/servers/de.conf\n"))
        assertTrue(text.contains("[Socks5]\nBindAddress = 127.0.0.1:40180\n"))
        assertTrue(text.contains("[Resolve]\nResolveStrategy = ipv4\n"))
    }

    @Test
    fun theWireproxyDownloadIgnoresTheServersProxy() {
        val http =
            com.sun.net.httpserver.HttpServer
                .create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/") { ex ->
            val body = "ok".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        http.start()
        val deadPort = java.net.ServerSocket(0).use { it.localPort }
        // what the server's SOCKS setting amounts to while the VPN is on: every plain socket goes through the (not yet
        // running) tunnel
        val previous = java.net.ProxySelector.getDefault()
        java.net.ProxySelector.setDefault(
            object : java.net.ProxySelector() {
                override fun select(uri: java.net.URI) =
                    listOf(java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", deadPort)))

                override fun connectFailed(
                    uri: java.net.URI,
                    sa: java.net.SocketAddress,
                    ioe: java.io.IOException,
                ) {}
            },
        )
        try {
            val url = "http://127.0.0.1:${http.address.port}/"
            val plain =
                okhttp3.OkHttpClient
                    .Builder()
                    .proxy(java.net.Proxy.NO_PROXY)
                    .build()
            assertThrows(java.io.IOException::class.java) {
                plain
                    .newCall(
                        okhttp3.Request
                            .Builder()
                            .url(url)
                            .build(),
                    ).execute()
                    .close()
            }
            WireproxyBinary.directClient
                .newCall(
                    okhttp3.Request
                        .Builder()
                        .url(url)
                        .build(),
                ).execute()
                .use {
                    assertEquals("ok", it.body.string())
                }
        } finally {
            java.net.ProxySelector.setDefault(previous)
            http.stop(0)
        }
    }
}
