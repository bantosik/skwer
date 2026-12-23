package skwer

// What all worlds of one space share: players and stored bytes. Also small helpers used by spaces
// and the admin API's token check.

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Charged once per world, so that many tiny worlds are not free. */
const val WORLD_COST = 4096L

/** Added to what an entity counts for the one who wrote it, so that one player cannot use up --max-entities with tiny ones. */
const val ENTITY_COST = 128L

/** The limits of a space and what its worlds use now. */
class Budget(val id: String, var maxPeers: Long, var maxBytes: Long, var playerPeers: Long, var playerBytes: Long) {
    val peers = AtomicLong()
    val bytes = AtomicLong() // of all worlds, in memory or only on disk
    val worlds = HashMap<String, Long>() // size of the worlds that are not in memory, by topic hash, guarded by hub.mu

    // What each player holds of the above, by who they are (Admit.who). Worlds that are only on disk count too.
    private val peersOf = ConcurrentHashMap<String, Long>()
    private val bytesOf = ConcurrentHashMap<String, Long>()

    /** Counts a connection of a player, unless they have playerPeers already. */
    fun takePeer(who: String): Boolean {
        var ok = false
        peersOf.compute(who) { _, n ->
            ok = (n ?: 0) < playerPeers
            if (ok) (n ?: 0) + 1 else n
        }
        return ok
    }

    fun freePeer(who: String) {
        peersOf.computeIfPresent(who) { _, n -> if (n <= 1) null else n - 1 }
    }

    /** Books stored bytes for the player who wrote them and reports whether they fit. Shrinking always does. "" is nobody: saved before this was kept. */
    fun book(who: String, delta: Long): Boolean {
        if (who == "" || delta == 0L) return true
        var ok = true
        bytesOf.compute(who) { _, n ->
            val x = (n ?: 0) + delta
            ok = delta < 0 || x <= playerBytes
            if (!ok) n else if (x <= 0) null else x
        }
        return ok
    }

    /** Books what is stored already, also past the limit. */
    fun count(who: String, n: Long) {
        if (who != "" && n > 0) bytesOf.merge(who, n, Long::plus)
    }
}

/** A time as Go writes it in JSON: RFC 3339 in UTC, with no trailing zeros in the fraction. */
fun formatTime(t: Instant): String {
    val s = t.truncatedTo(ChronoUnit.SECONDS).toString().removeSuffix("Z")
    val nanos = t.nano
    val frac = if (nanos == 0) "" else "." + nanos.toString().padStart(9, '0').trimEnd('0')
    return "$s${frac}Z"
}

private val random = SecureRandom()

fun randHex(n: Int): String = ByteArray(n).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }

/** An access code: about 99 random bits in lower-case characters that are hard to confuse. */
fun newCode(): String {
    val abc = "abcdefghjkmnpqrstuvwxyz23456789"
    val out = StringBuilder()
    val b = ByteArray(1)
    while (out.length < 20) {
        random.nextBytes(b)
        val x = b[0].toInt() and 0xff
        if (x < 256 / abc.length * abc.length) out.append(abc[x % abc.length]) // no remainder, so every character is equally likely
    }
    return out.toString()
}

/** Where the worlds of a space are saved. */
fun Hub.spaceDir(b: Budget): String = Path.of(cfg.data, "spaces", b.id).toString()

fun mkdirs(dir: String) {
    Files.createDirectories(Path.of(dir), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
}

/** What an entity counts. Players are not counted: in a full world people can still walk. */
fun cost(k: String, v: ByteArray): Long = if (k.startsWith("player/")) 0 else (k.length + v.size + 4).toLong()

/** What an entity counts for the player who wrote it. */
fun playerCost(k: String, v: ByteArray): Long = cost(k, v).let { if (it == 0L) 0 else it + ENTITY_COST }

/** The admin API: only with --closed, only with the admin token. */
fun Hub.adminRoutes(router: Router) {
    val want = MessageDigest.getInstance("SHA-256").digest(cfg.adminToken.toByteArray())
    fun admin(next: (Request) -> Unit): (Request) -> Unit = { r ->
        val h = r.header("Authorization") ?: ""
        val got = MessageDigest.getInstance("SHA-256").digest(h.removePrefix("Bearer ").toByteArray())
        if (!h.startsWith("Bearer ") || !MessageDigest.isEqual(got, want)) {
            r.respond(401, listOf("Content-Type" to "application/json", "Cache-Control" to "no-store", "WWW-Authenticate" to "Bearer"),
                Obj().s("error", "wrong or missing admin token").s("code", "unauthorized").bytes())
        } else next(r)
    }
    spaceRoutes(router, ::admin)
}
