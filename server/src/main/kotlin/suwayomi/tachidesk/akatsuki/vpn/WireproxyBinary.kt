package suwayomi.tachidesk.akatsuki.vpn

/*
 * Akatsuki fork additions: the wireproxy binary (https://github.com/windtf/wireproxy, ISC licence).
 *
 * wireproxy is a userspace WireGuard client that offers the tunnel as a local SOCKS5 proxy, so no root, kernel
 * module or network interface is needed. The version is pinned and every download is checked against its SHA-256:
 * this process carries all of the server's source traffic and holds the VPN keys.
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

object WireproxyBinary {
    private val logger = KotlinLogging.logger {}

    const val VERSION = "v1.1.3"
    private const val DOWNLOAD = "https://github.com/windtf/wireproxy/releases/download/$VERSION/wireproxy_%s.tar.gz"

    enum class Asset(
        val suffix: String,
        val sha256: String,
        val executable: String,
    ) {
        LINUX_X64("linux_amd64", "e88c1d090740373fc606c1bafd81d9a5eadc642cce5667616e20e9d7a444f51c", "wireproxy"),
        LINUX_ARM64("linux_arm64", "370e00bd2167960d1ecd1c3c1439715bbaa94a0a110a2040468670c9af6021b6", "wireproxy"),
        LINUX_ARM("linux_arm", "19bbc5571f8f7a00e35f6f0d653201f25de2ce1a25659e4a45fb9e00929c954c", "wireproxy"),
        WINDOWS_X64("windows_amd64", "bce041ea9fe0f8a3351301dcbe29cdf6a523bb25cf9c62f17ebb5699a8051d0f", "wireproxy.exe"),
        MAC_X64("darwin_amd64", "5d89742a0f381d9508d3ad828a0d300dceee24fa49015427eaff42a23f7a50bd", "wireproxy"),
        MAC_ARM64("darwin_arm64", "28d34342c48c309b628d9c06ab4efc05b82fba49821f360605c02139c02547a5", "wireproxy"),
    }

    /** The release file for this OS and architecture, or null when wireproxy ships none. */
    internal fun assetFor(
        osName: String,
        osArch: String,
    ): Asset? {
        val os = osName.lowercase()
        val arch = osArch.lowercase()
        val x64 = arch == "amd64" || arch == "x86_64"
        val arm64 = arch == "aarch64" || arch == "arm64"
        val arm = arch.startsWith("arm") && !arm64
        return when {
            os.contains("linux") && x64 -> Asset.LINUX_X64
            os.contains("linux") && arm64 -> Asset.LINUX_ARM64
            os.contains("linux") && arm -> Asset.LINUX_ARM
            os.contains("windows") && x64 -> Asset.WINDOWS_X64
            os.contains("mac") && x64 -> Asset.MAC_X64
            os.contains("mac") && arm64 -> Asset.MAC_ARM64
            else -> null
        }
    }

    val asset: Asset? by lazy { assetFor(System.getProperty("os.name"), System.getProperty("os.arch")) }

    /**
     * Downloads go straight out: the configured proxy may be the very tunnel that is not running yet. Proxy.NO_PROXY
     * alone is not enough: OkHttp then makes plain Sockets, which still follow the socksProxyHost system property the
     * server sets.
     */
    internal val directClient by lazy {
        OkHttpClient
            .Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .socketFactory(DirectSocketFactory)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    fun executable(dir: File): File? {
        val asset = asset ?: return null
        return File(File(dir, VERSION), asset.executable).takeIf { it.canExecute() }
    }

    /** The executable, downloaded and checked first when it is not there yet. */
    fun ensureInstalled(dir: File): File {
        executable(dir)?.let { return it }
        val asset = asset ?: error("wireproxy has no build for ${System.getProperty("os.name")}/${System.getProperty("os.arch")}")
        val url = DOWNLOAD.format(asset.suffix)
        logger.info { "Downloading wireproxy $VERSION (${asset.suffix})" }
        val archive =
            directClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) error("Could not download wireproxy: HTTP ${response.code}")
                response.body.bytes()
            }
        val digest = sha256(archive)
        if (!digest.equals(asset.sha256, ignoreCase = true)) {
            error("The wireproxy download does not match its pinned checksum (got $digest); not installing it")
        }
        val bytes =
            extractFromTarGz(archive.inputStream(), asset.executable)
                ?: error("The wireproxy download has no ${asset.executable}")
        val versionDir = File(dir, VERSION).apply { mkdirs() }
        val tmp = File(versionDir, asset.executable + ".tmp")
        tmp.writeBytes(bytes)
        tmp.setExecutable(true, true)
        val target = File(versionDir, asset.executable)
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
        // older versions are not needed once this one is in place
        dir.listFiles { f -> f.isDirectory && f.name != VERSION }?.forEach { it.deleteRecursively() }
        logger.info { "Installed wireproxy $VERSION" }
        return target
    }

    internal fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** The bytes of the regular file [name] (at any depth) in a gzip'd tar, or null. Enough for release archives. */
    internal fun extractFromTarGz(
        input: InputStream,
        name: String,
    ): ByteArray? {
        GZIPInputStream(input).use { tar ->
            val header = ByteArray(512)
            while (true) {
                if (tar.readNBytes(header, 0, 512) < 512) return null
                if (header.all { it == 0.toByte() }) return null
                val entryName = String(header, 0, 100, Charsets.US_ASCII).substringBefore('\u0000')
                val prefix = String(header, 345, 155, Charsets.US_ASCII).substringBefore('\u0000')
                val fullName = if (prefix.isNotEmpty()) "$prefix/$entryName" else entryName
                val size =
                    String(header, 124, 12, Charsets.US_ASCII)
                        .trim { it == ' ' || it == '\u0000' }
                        .ifEmpty { "0" }
                        .toLong(8)
                val type = header[156].toInt().toChar()
                val isFile = type == '0' || type == '\u0000'
                if (isFile && fullName.removePrefix("./").substringAfterLast('/') == name) {
                    return tar.readNBytes(size.toInt())
                }
                var skip = (size + 511) / 512 * 512
                while (skip > 0) {
                    val skipped = tar.skip(skip)
                    if (skipped <= 0) return null
                    skip -= skipped
                }
            }
        }
    }
}

/** Sockets that ignore the JVM-wide SOCKS proxy. */
private object DirectSocketFactory : javax.net.SocketFactory() {
    override fun createSocket(): java.net.Socket = java.net.Socket(java.net.Proxy.NO_PROXY)

    override fun createSocket(
        host: String,
        port: Int,
    ): java.net.Socket = createSocket().apply { connect(java.net.InetSocketAddress(host, port)) }

    override fun createSocket(
        host: String,
        port: Int,
        localHost: java.net.InetAddress,
        localPort: Int,
    ): java.net.Socket =
        createSocket().apply {
            bind(java.net.InetSocketAddress(localHost, localPort))
            connect(java.net.InetSocketAddress(host, port))
        }

    override fun createSocket(
        host: java.net.InetAddress,
        port: Int,
    ): java.net.Socket = createSocket().apply { connect(java.net.InetSocketAddress(host, port)) }

    override fun createSocket(
        address: java.net.InetAddress,
        port: Int,
        localAddress: java.net.InetAddress,
        localPort: Int,
    ): java.net.Socket =
        createSocket().apply {
            bind(java.net.InetSocketAddress(localAddress, localPort))
            connect(java.net.InetSocketAddress(address, port))
        }
}
