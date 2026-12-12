package suwayomi.tachidesk.akatsuki.vpn

/*
 * Akatsuki fork additions: the WireGuard configs the server can tunnel through, one wg-quick .conf file per VPN
 * server, in <data>/akatsuki-vpn/servers. A config holds a private key, so files are readable by the server's user
 * only, and nothing but a server's name and endpoint ever leaves this class.
 */

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

class VpnServers(
    val dir: File,
) {
    data class Server(
        val name: String,
        /** host:port of the VPN server, for showing; not secret. */
        val endpoint: String,
        val file: File,
    )

    fun list(): List<Server> =
        dir
            .listFiles { f -> f.isFile && f.name.endsWith(".conf") }
            .orEmpty()
            .mapNotNull { file ->
                val endpoint = runCatching { parse(file.readText()) }.getOrNull() ?: return@mapNotNull null
                Server(file.name.removeSuffix(".conf"), endpoint, file)
            }.sortedBy { it.name.lowercase() }

    fun get(name: String): Server? = list().firstOrNull { it.name == name }

    /** Stores [config] as server [name] (replacing one of the same name). Throws with a reason when it is not usable. */
    fun add(
        name: String,
        config: String,
    ): Server {
        val clean = name.trim()
        require(NAME.matches(clean)) { "Use 1-64 letters, digits, spaces, dots, dashes or underscores for the name" }
        val endpoint = parse(config)
        dir.mkdirs()
        restrict(dir, directory = true)
        val tmp = File(dir, ".$clean.conf.tmp")
        tmp.writeText(wireGuardOnly(config))
        restrict(tmp, directory = false)
        val target = File(dir, "$clean.conf")
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return Server(clean, endpoint, target)
    }

    fun remove(name: String): Boolean = get(name)?.file?.delete() == true

    companion object {
        private val NAME = Regex("""[A-Za-z0-9][A-Za-z0-9 ._-]{0,63}""")

        /**
         * Checks that [config] is a WireGuard client config and returns its endpoint. Error messages never quote the
         * config, as it holds a private key.
         */
        internal fun parse(config: String): String {
            val sections = HashMap<String, MutableMap<String, String>>()
            var current: MutableMap<String, String>? = null
            for (raw in config.lineSequence()) {
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) continue
                if (line.startsWith("[") && line.endsWith("]")) {
                    val section = line.removeSurrounding("[", "]").trim().lowercase()
                    // only the first [Peer] counts for the endpoint
                    current = if (section in sections) mutableMapOf() else sections.getOrPut(section) { mutableMapOf() }
                    continue
                }
                val key = line.substringBefore('=', "").trim().lowercase()
                if (key.isEmpty()) continue
                current?.putIfAbsent(key, line.substringAfter('=').trim())
            }
            val iface = sections["interface"] ?: throw IllegalArgumentException("This is not a WireGuard config: it has no [Interface]")
            val peer = sections["peer"] ?: throw IllegalArgumentException("This WireGuard config has no [Peer]")
            require(!iface["privatekey"].isNullOrBlank()) { "The [Interface] has no PrivateKey" }
            require(!iface["address"].isNullOrBlank()) { "The [Interface] has no Address" }
            require(!peer["publickey"].isNullOrBlank()) { "The [Peer] has no PublicKey" }
            val endpoint = peer["endpoint"]
            require(!endpoint.isNullOrBlank()) { "The [Peer] has no Endpoint" }
            return endpoint
        }

        /**
         * [config] without sections wireproxy would act on besides the tunnel itself, such as a [Socks5] BindAddress
         * left over from a standalone wireproxy setup: the server adds its own proxy section.
         */
        internal fun wireGuardOnly(config: String): String {
            var keep = true
            return config
                .replace("\r\n", "\n")
                .lineSequence()
                .filter { raw ->
                    val line = raw.substringBefore('#').trim()
                    if (line.startsWith("[") && line.endsWith("]")) {
                        keep = line.removeSurrounding("[", "]").trim().lowercase() in setOf("interface", "peer")
                    }
                    keep
                }.joinToString("\n")
                .trimEnd() + "\n"
        }

        internal fun restrict(
            file: File,
            directory: Boolean,
        ) {
            try {
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(if (directory) "rwx------" else "rw-------"))
            } catch (_: UnsupportedOperationException) {
                // Windows: the data folder is already private to the user
                file.setReadable(false, false)
                file.setReadable(true, true)
            }
        }
    }
}
