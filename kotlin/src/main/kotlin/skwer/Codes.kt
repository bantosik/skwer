package skwer

// Closed mode: a topic has to end in a code that was made here, for example town/k3v9... .
// The operator makes and removes codes over HTTP. A code has a budget that all its worlds share.

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.withLock

/** Charged once per world, so that many tiny worlds are not free. */
const val WORLD_COST = 4096L

/** One invitation. The code itself is told once and never stored, only its hash is. */
class Code(val id: String, val hash: String, val note: String, val created: Instant, var maxPeers: Long, var maxBytes: Long) {
    val peers = AtomicLong()
    val bytes = AtomicLong() // of all worlds, in memory or only on disk
    val worlds = HashMap<String, Long>() // size of the worlds that are not in memory, by topic hash, guarded by hub.mu

    fun json() = Obj().s("id", id).s("hash", hash).s("note", note).s("created", formatTime(created))
        .n("maxPeers", maxPeers).n("maxBytes", maxBytes).bytes()

    companion object {
        fun parse(raw: ByteArray): Code {
            val f = Json.fields(raw, listOf("id", "hash", "note", "created", "maxPeers", "maxBytes"))
            val created = Json.str(f["created"], "created")?.let { OffsetDateTime.parse(it).toInstant() } ?: Instant.EPOCH
            return Code(
                Json.str(f["id"], "id") ?: "", Json.str(f["hash"], "hash") ?: "", Json.str(f["note"], "note") ?: "", created,
                Json.long(f["maxPeers"], "maxPeers") ?: 0, Json.long(f["maxBytes"], "maxBytes") ?: 0,
            )
        }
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

/** About 99 random bits in characters that are hard to confuse. They are lower case,
 *  because the client's gameTopic makes names lower case. */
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

class NoCode : Exception("no code with this id")

fun Hub.codeInfo(c: Code, secret: String = ""): ByteArray {
    val n = c.worlds.size + topics.values.count { it.code === c }
    val x = Obj().s("id", c.id)
    if (secret.isNotEmpty()) x.s("code", secret)
    return x.s("note", c.note).s("created", formatTime(c.created)).n("peers", c.peers.get()).n("maxPeers", c.maxPeers)
        .n("bytes", c.bytes.get()).n("maxBytes", c.maxBytes).n("worlds", n.toLong()).bytes()
}

/** The code a topic ends in. Needs hub.mu. */
fun Hub.codeOf(topic: String): Code? = codes[topicHash(topic.substringAfterLast('/'))]

fun Hub.codesFile(): Path = Path.of(cfg.data, "codes.json")
fun Hub.codeDir(c: Code): String = Path.of(cfg.data, "codes", c.id).toString()

fun Hub.loadCodes() {
    if (!cfg.closed || cfg.data == "") return
    val f = codesFile()
    if (!Files.exists(f)) return
    val b = Files.readAllBytes(f)
    if (!Json.valid(b)) throw JsonError("invalid JSON in $f")
    val list = if (Json.kind(b) == 'n') emptyList() else Json.elements(b)
    for (raw in list) {
        val c = Code.parse(raw)
        val files = File(codeDir(c)).listFiles() ?: emptyArray()
        for (file in files) {
            if (!file.name.endsWith(".json")) continue // left over from an interrupted write
            val size = file.length() + WORLD_COST
            c.worlds[file.name.removeSuffix(".json")] = size
            c.bytes.addAndGet(size)
        }
        codes[c.hash] = c
    }
}

/** Needs hub.mu. */
fun Hub.saveCodes() {
    if (cfg.data == "") return
    writeFile(codesFile(), Obj.array(codes.values.sortedBy { it.created }.map { it.json() }))
}

fun mkdirs(dir: String) {
    Files.createDirectories(Path.of(dir), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
}

fun Hub.addCode(note: String, peers: Long, bytes: Long): ByteArray {
    val secret = newCode()
    val c = Code(randHex(6), topicHash(secret), note, Instant.now().truncatedTo(ChronoUnit.MILLIS), peers, bytes)
    mu.withLock {
        if (cfg.data != "") mkdirs(codeDir(c))
        codes[c.hash] = c
        try {
            saveCodes()
        } catch (e: Exception) {
            codes.remove(c.hash)
            File(codeDir(c)).delete()
            throw e
        }
        return codeInfo(c, secret)
    }
}

/** Sends everyone away and deletes all worlds of the code. */
fun Hub.removeCode(id: String) {
    val c: Code
    val open: List<Topic>
    mu.withLock {
        c = codes.values.firstOrNull { it.id == id } ?: throw NoCode()
        codes.remove(c.hash) // from here on nobody can open a world of this code
        try {
            saveCodes()
        } catch (e: Exception) {
            codes[c.hash] = c
            throw e
        }
        open = topics.values.filter { it.code === c }
    }
    for (t in open) {
        val f = { t.discard = true; t.closeAll() }
        while (!t.inbox.offer(f, 10, TimeUnit.MILLISECONDS) && t.done.count > 0) Unit
    }
    for (t in open) t.done.await()
    if (cfg.data == "") return
    val dir = File(codeDir(c))
    if (dir.exists() && !dir.deleteRecursively()) throw java.io.IOException("cannot delete ${dir.path}")
}

/** What an entity counts. Players are not counted: in a full world people can still walk. */
fun cost(k: String, v: ByteArray): Long = if (k.startsWith("player/")) 0 else (k.length + v.size + 4).toLong()

// ---- HTTP ----

private fun reply(r: Request, status: Int, body: ByteArray) =
    r.send(status, "application/json", body, "Cache-Control" to "no-store")

private fun fail(r: Request, status: Int, msg: String) = reply(r, status, Obj().s("error", msg).bytes())

fun Hub.adminRoutes(router: Router) {
    val want = MessageDigest.getInstance("SHA-256").digest(cfg.adminToken.toByteArray())
    fun admin(next: (Request) -> Unit): (Request) -> Unit = { r ->
        val h = r.header("Authorization") ?: ""
        val got = MessageDigest.getInstance("SHA-256").digest(h.removePrefix("Bearer ").toByteArray())
        if (!h.startsWith("Bearer ") || !MessageDigest.isEqual(got, want)) {
            r.respond(401, listOf("Content-Type" to "application/json", "Cache-Control" to "no-store", "WWW-Authenticate" to "Bearer"),
                Obj().s("error", "wrong or missing admin token").bytes())
        } else next(r)
    }
    router.handle("POST /admin/codes", admin { r ->
        var note = ""
        var maxPeers = cfg.codePeers
        var maxBytes = cfg.codeBytes
        val bad = "body must be JSON with note, maxPeers and maxBytes, all optional: "
        val body = r.body(4096) ?: return@admin fail(r, 400, bad + "http: request body too large")
        val start = Json.skipSpace(body, 0)
        if (start < body.size) { // an empty body keeps every default
            val end = Json.valueEnd(body, start)
            if (end < 0) return@admin fail(r, 400, bad + "invalid JSON")
            try {
                // a misspelt limit must not become the default
                val f = Json.fields(body.copyOfRange(start, end), listOf("note", "maxPeers", "maxBytes"), strict = true, what = "the request")
                Json.str(f["note"], "note")?.let { note = it }
                Json.long(f["maxPeers"], "maxPeers")?.let { maxPeers = it }
                Json.long(f["maxBytes"], "maxBytes")?.let { maxBytes = it }
            } catch (e: JsonError) {
                return@admin fail(r, 400, bad + e.message)
            }
        }
        if (maxPeers < 1 || maxBytes < 1 || note.toByteArray().size > 200)
            return@admin fail(r, 400, "maxPeers and maxBytes must be at least 1, note at most 200 bytes")
        val info = try {
            addCode(note, maxPeers, maxBytes)
        } catch (e: Exception) {
            return@admin fail(r, 500, "cannot save the code: " + describe(e))
        }
        reply(r, 201, info)
    })
    router.handle("GET /admin/codes", admin { r ->
        val list = mu.withLock { codes.values.sortedBy { it.created }.map { codeInfo(it) } }
        reply(r, 200, Obj().list("codes", list).bytes())
    })
    spaceRoutes(router, ::admin)
    router.handle("DELETE /admin/codes/{id}", admin { r ->
        try {
            removeCode(r.params.getValue("id"))
            r.respond(204, emptyList(), ByteArray(0))
        } catch (e: NoCode) {
            fail(r, 404, e.message!!)
        } catch (e: Exception) {
            fail(r, 500, "cannot remove the code completely: " + describe(e))
        }
    })
}
