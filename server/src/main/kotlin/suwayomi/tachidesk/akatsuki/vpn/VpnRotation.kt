package suwayomi.tachidesk.akatsuki.vpn

/*
 * Akatsuki fork additions: when to switch VPN server, and to which. Pure (times are passed in), so it is unit-tested.
 *
 * A site that blocks or rate-limits the server is remembered against the VPN server it did it on, and the next server
 * is one that site has not refused lately. Switches are spaced out and capped per hour so a site that refuses every
 * server cannot make the tunnel flap; a dead tunnel switches straight away.
 */

class VpnRotation(
    private val minIntervalSeconds: Long = 5 * 60,
    private val maxPerHour: Int = 6,
    private val blockMemorySeconds: Long = 6 * 60 * 60,
    private val failureMemorySeconds: Long = 10 * 60,
) {
    sealed interface Decision {
        data class Switch(
            val to: String,
        ) : Decision

        data class Stay(
            val reason: String,
        ) : Decision
    }

    private val blocks = HashMap<Pair<String, String>, Long>()
    private val failures = HashMap<String, Long>()
    private val switches = ArrayDeque<Long>()

    @Synchronized
    fun recordBlock(
        server: String,
        host: String,
        now: Long,
    ) {
        blocks[server to host] = now
    }

    @Synchronized
    fun recordFailure(
        server: String,
        now: Long,
    ) {
        failures[server] = now
    }

    @Synchronized
    fun clearFailure(server: String) {
        failures.remove(server)
    }

    @Synchronized
    fun recordSwitch(now: Long) {
        switches.addLast(now)
        while (switches.size > maxPerHour * 4) switches.removeFirst()
    }

    @Synchronized
    fun isFailing(
        server: String,
        now: Long,
    ): Boolean = failures[server]?.let { now - it < failureMemorySeconds } == true

    /** Sites that refused [server] lately. */
    @Synchronized
    fun blockedBy(
        server: String,
        now: Long,
    ): List<String> =
        blocks.entries
            .filter { (key, at) -> key.first == server && now - at < blockMemorySeconds }
            .map { it.key.second }
            .sorted()

    /**
     * The server to switch to from [current], or why not. [host] is the site that refused the current server (null for
     * a dead tunnel or a manual switch); [urgent] skips the spacing and the hourly cap (the tunnel is dead).
     */
    @Synchronized
    fun next(
        current: String?,
        servers: List<String>,
        host: String?,
        now: Long,
        urgent: Boolean = false,
    ): Decision {
        if (servers.isEmpty()) return Decision.Stay("no VPN servers are set up")
        if (!urgent) {
            val last = switches.lastOrNull()
            if (last != null &&
                now - last < minIntervalSeconds
            ) {
                return Decision.Stay("switched less than ${minIntervalSeconds / 60} minutes ago")
            }
            if (switches.count { now - it < 3600 } >= maxPerHour) return Decision.Stay("already switched $maxPerHour times this hour")
        }
        val start = current?.let { servers.indexOf(it) } ?: -1
        val ordered = List(servers.size) { servers[(start + 1 + it) % servers.size] }.filter { it != current }
        if (ordered.isEmpty()) return Decision.Stay("there is no other VPN server to switch to")
        val usable = ordered.filter { !isFailing(it, now) }
        if (usable.isEmpty()) return Decision.Stay("every other VPN server failed in the last ${failureMemorySeconds / 60} minutes")
        if (host == null) return Decision.Switch(usable.first())
        val unrefused = usable.filter { blocks[it to host]?.let { at -> now - at < blockMemorySeconds } != true }
        return unrefused.firstOrNull()?.let { Decision.Switch(it) }
            ?: Decision.Stay("$host refused every other VPN server in the last ${blockMemorySeconds / 3600} hours")
    }
}
