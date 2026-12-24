package skwer

// Spaces and tickets: a closed server keeps the topic, which is only a name, apart from the right to open it.
//
// A space owns every topic under its prefix, for example town/. It holds the limits that all its worlds share
// and says who may enter. Entering takes a ticket: a short-lived JWT signed with Ed25519 (alg EdDSA) that names
// the topic, the role and usually the player. A game's own backend signs tickets with a key registered on the
// space, or a player redeems an invite code at POST /tickets and this server signs one. A space can also leave
// some topics open to everyone. Neither tickets nor access codes ever go in a page address.

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

val ROLES = listOf("play", "watch")

/** A prefix of a topic: names joined by /, ending in /. */
private val prefixRe = Regex("([a-z0-9._-]+/){1,8}")

/** What a ticket or invite may open: one topic, or every topic that starts with the part before a final *. */
private val patternRe = Regex("[A-Za-z0-9._/-]{1,128}\\*?")

fun patternMatches(pattern: String, topic: String) =
    if (pattern.endsWith("*")) topic.startsWith(pattern.dropLast(1)) else topic == pattern

class OpenRule(val topic: String, val role: String) {
    fun json() = Obj().s("topic", topic).s("role", role).bytes()
}

class Invite(
    val id: String, val hash: String, val note: String, val topic: String, val role: String,
    val uses: Long, val expires: Instant?, val created: Instant,
) {
    /** Players who redeemed it, so that coming back does not use it up. Only kept when uses is limited. */
    val players = LinkedHashSet<String>()
    var used = 0L

    fun json(secret: String = ""): ByteArray {
        val x = Obj().s("id", id)
        if (secret != "") x.s("code", secret)
        x.s("note", note).s("topic", topic).s("role", role).n("uses", uses).n("used", used)
        if (expires != null) x.s("expires", formatTime(expires))
        return x.s("created", formatTime(created)).bytes()
    }

    fun stored() = Obj().s("id", id).s("hash", hash).s("note", note).s("topic", topic).s("role", role).n("uses", uses)
        .n("used", used).s("expires", expires?.let(::formatTime) ?: "").s("created", formatTime(created))
        .raw("players", strings(players)).bytes()
}

class Space(
    val id: String, var note: String, val prefix: String, val created: Instant,
    var keys: List<String>, var open: List<OpenRule>, var origins: List<String>,
    val budget: Budget, // its limits and what its worlds use
) {
    val bans: MutableSet<String> = ConcurrentHashMap.newKeySet() // changed under hub.mu, also read by the worlds' threads
    val invites = LinkedHashMap<String, Invite>() // by id

    /**
     * The accounts each player came with. Banning a player bans the account too, but only if it is the only one: people
     * who share a browser are one player, and one of them must not get the other banned. The newest players, in memory,
     * guarded by hub.mu.
     */
    val accounts = object : LinkedHashMap<String, Set<String>>() {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Set<String>>) = size > 10_000
    }

    // The newest AUDIT_KEEP of each, in memory; every one is also in the server log. Refusals are kept apart,
    // because anybody can cause them: they must not push out who redeemed which code.
    private val done = ArrayDeque<Pair<Long, ByteArray>>()
    private val refused = ArrayDeque<Pair<Long, ByteArray>>()
    private var count = 0L

    fun note(event: ByteArray, refusal: Boolean) = synchronized(done) {
        val q = if (refusal) refused else done
        q.addLast(count++ to event)
        while (q.size > AUDIT_KEEP) q.removeFirst()
    }

    /** Both kinds, oldest first. */
    fun events(): List<ByteArray> = synchronized(done) { (done + refused).sortedBy { it.first }.map { it.second } }

    /** The role an open rule gives this topic, or "". */
    fun openRole(topic: String) = open.firstOrNull { patternMatches(it.topic, topic) }?.role ?: ""

    fun originOK(o: String) = origins.isEmpty() || o == "" || origins.any { it.equals(o, ignoreCase = true) }
}

/** Events of each kind, refusals and others, kept per space for GET /admin/spaces/ID/events. */
const val AUDIT_KEEP = 1000

/**
 * Notes who did what in a space: redemptions, refused joins, bans, invites made and removed.
 * Never a code, a ticket or a key. Also written to the server log, which outlives a restart.
 */
fun audit(sp: Space, kind: String, vararg fields: Pair<String, String>) {
    val x = Obj().s("at", formatTime(Instant.now())).s("kind", kind)
    for ((k, v) in fields) if (v != "") x.s(k, v)
    sp.note(x.bytes(), kind.endsWith("_refused"))
    logf("audit %s %s %s", sp.id, kind, fields.filter { it.second != "" }.joinToString(" ") { "${it.first}=${goQuote(it.second)}" })
}

fun strings(items: Collection<String>): ByteArray = Obj.array(items.map { jsonString(it) })

fun jsonString(s: String): ByteArray = ByteArrayOutputStream().also { Json.writeString(it, s) }.toByteArray()

private fun b64url(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

/** Unpadded base64url, or null. */
fun unb64url(s: String): ByteArray? = if ('=' in s || '+' in s || '/' in s) null else runCatching { Base64.getUrlDecoder().decode(s) }.getOrNull()

/** The player id that a public key or a guest secret proves in hello. */
fun playerOf(pub: ByteArray) = "p_" + shortHash(pub)
fun guestOf(secret: String) = "g_" + shortHash(secret.toByteArray())

// ---- tickets ----

class Ticket(val sp: String, val top: String, val role: String, val sub: String, val aud: String, val exp: Long, val acc: String = "")

/** An account of a game backend, as a ticket names it in acc. */
private val accountRe = Regex("[A-Za-z0-9_-]{1,64}")

/** An account in bans and limits, next to player ids: the @ keeps an account named like a player apart from that player. */
fun whoOf(account: String) = "@$account"

class BadTicket(val code: String, msg: String) : Exception(msg)

/** Ed25519 key pair of this server, for the tickets it signs when an invite is redeemed. */
class ServerKey(val private: PrivateKey, val public: ByteArray) {
    companion object {
        fun make(): Pair<ServerKey, ByteArray> {
            val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            val pkcs8 = kp.private.encoded
            return ServerKey(kp.private, kp.public.encoded.takeLast(32).toByteArray()) to pkcs8
        }

        fun read(pkcs8: ByteArray, pub: ByteArray): ServerKey =
            ServerKey(KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(pkcs8)), pub)
    }
}

/** Signs a JWT with Ed25519. */
fun signJwt(key: PrivateKey, claims: ByteArray): String {
    val head = b64url("""{"alg":"EdDSA","typ":"JWT"}""".toByteArray())
    val input = head + "." + b64url(claims)
    val sig = Signature.getInstance("Ed25519").run {
        initSign(key)
        update(input.toByteArray())
        sign()
    }
    return input + "." + b64url(sig)
}

/** Reads a ticket and checks its signature against the given raw public keys. Does not check what it allows. */
fun readTicket(token: String, keys: List<ByteArray>): Ticket {
    if (token.length > 2048) throw BadTicket("bad_ticket", "the ticket is too long")
    val parts = token.split('.')
    if (parts.size != 3) throw BadTicket("bad_ticket", "the ticket is not a JWT")
    val head = unb64url(parts[0]) ?: throw BadTicket("bad_ticket", "the ticket header is not base64url")
    val body = unb64url(parts[1]) ?: throw BadTicket("bad_ticket", "the ticket claims are not base64url")
    val sig = unb64url(parts[2]) ?: throw BadTicket("bad_ticket", "the ticket signature is not base64url")
    try {
        if (!Json.valid(head) || Json.str(Json.fields(head, listOf("alg"))["alg"], "alg") != "EdDSA")
            throw BadTicket("bad_ticket", "the ticket must be signed with EdDSA (Ed25519)")
        val input = (parts[0] + "." + parts[1]).toByteArray()
        if (keys.none { ed25519Verify(it, input, sig) }) throw BadTicket("bad_ticket", "the ticket signature is not valid for this space")
        if (!Json.valid(body)) throw BadTicket("bad_ticket", "the ticket claims are not JSON")
        val f = Json.fields(body, listOf("sp", "top", "role", "sub", "aud", "exp", "acc"))
        val acc = Json.str(f["acc"], "acc") ?: ""
        if (acc != "" && !accountRe.matches(acc)) throw BadTicket("bad_ticket", "the account in the ticket must be 1-64 characters from A-Z a-z 0-9 _ -")
        return Ticket(
            Json.str(f["sp"], "sp") ?: "", Json.str(f["top"], "top") ?: "", Json.str(f["role"], "role") ?: "play",
            Json.str(f["sub"], "sub") ?: "", Json.str(f["aud"], "aud") ?: "", Json.long(f["exp"], "exp") ?: 0, acc,
        )
    } catch (e: JsonError) {
        throw BadTicket("bad_ticket", "the ticket claims are not valid: " + e.message)
    }
}

// ---- the hub's side ----

/** who: whom limits and bans count for. The account in the ticket if it names one, since a player can make new ids at will; else the player. */
class Admit(val budget: Budget, val dir: String, val role: String, val who: String)

fun Hub.spaceOf(topic: String): Space? = spaces.values.firstOrNull { topic.startsWith(it.prefix) }

/** What checkSignature found: the claims, or why there are none. Only good for this space with these keys. */
class Proof(val sp: Space, val keys: List<String>, val ticket: Ticket?, val bad: BadTicket?)

private fun Hub.prove(sp: Space, keys: List<String>, ticket: String): Proof = try {
    Proof(sp, keys, readTicket(ticket, keys.mapNotNull(::unb64url) + serverKey.public), null)
} catch (e: BadTicket) {
    Proof(sp, keys, null, e)
}

/** Reads a ticket for a topic. Takes hub.mu only to look up the space: anyone can send a ticket that is slow to refuse. */
fun Hub.checkSignature(topic: String, ticket: String): Proof? {
    val (sp, keys) = mu.withLock { spaceOf(topic)?.let { it to it.keys } } ?: return null
    return prove(sp, keys, ticket)
}

/** Decides whether a hello may enter a topic of a space. Needs hub.mu. */
fun Hub.admit(sp: Space, topic: String, ticket: String, proof: Proof?, player: String, origin: String, host: String): Admit {
    if (!sp.originOK(origin)) throw BadTicket("origin", "this space does not allow pages from $origin")
    if (player in sp.bans) throw BadTicket("banned", "you were removed from this space")
    var who = player
    val role = if (ticket == "") {
        sp.openRole(topic).ifEmpty { throw BadTicket("no_ticket", "this world needs a ticket: enter an access code or sign in") }
    } else {
        // The space or its keys may have changed since the signature was checked; that is rare, so check again here.
        val p = proof?.takeIf { it.sp === sp && it.keys === sp.keys } ?: prove(sp, sp.keys, ticket)
        val t = p.ticket ?: throw p.bad!!
        if (t.sp != sp.id) throw BadTicket("bad_ticket", "the ticket is for another space")
        if (!t.aud.equals(host, ignoreCase = true)) throw BadTicket("bad_ticket", "the ticket is for ${goQuote(t.aud)}, not this server ${goQuote(host)}")
        if (t.exp + 60 < Instant.now().epochSecond) throw BadTicket("ticket_expired", "the ticket has expired, get a new one")
        if (!t.top.startsWith(sp.prefix) || !patternMatches(t.top, topic)) throw BadTicket("wrong_topic", "the ticket does not open this world")
        if (t.sub != "" && t.sub != player) throw BadTicket("bad_ticket", "the ticket belongs to another player")
        if (t.role !in ROLES) throw BadTicket("bad_ticket", "unknown role ${goQuote(t.role)}")
        if (t.acc != "") {
            // Without a player anyone holding the ticket could play, and be banned, as this account.
            if (t.sub == "") throw BadTicket("bad_ticket", "a ticket that names an account must name its player too")
            who = whoOf(t.acc)
            if (who in sp.bans) throw BadTicket("banned", "you were removed from this space")
            val known = sp.accounts.remove(player) ?: emptySet() // removed, so that it counts as the newest again
            sp.accounts[player] = if (known.size < 8) known + who else known
        }
        t.role
    }
    return Admit(sp.budget, spaceDir(sp.budget), role, who)
}

// ---- storage ----

fun Hub.spacesFile(): Path = Path.of(cfg.data, "spaces.json")

private fun Space.stored(): ByteArray = Obj().s("id", id).s("note", note).s("prefix", prefix).s("created", formatTime(created))
    .n("maxPeers", budget.maxPeers).n("maxBytes", budget.maxBytes)
    .n("playerPeers", budget.playerPeers).n("playerBytes", budget.playerBytes).raw("keys", strings(keys))
    .list("open", open.map { it.json() }).raw("origins", strings(origins)).raw("bans", strings(bans))
    .list("invites", invites.values.map { it.stored() }).bytes()

/** Writes spaces.json. Copies are made under hub.mu but may be written outside it; an older one never replaces a newer one. */
class SpacesStore(private val path: Path) {
    class Copy(val n: Long, val bytes: ByteArray)

    private val writing = ReentrantLock()
    private var made = 0L // guarded by hub.mu
    private var written = 0L // guarded by writing

    /** Needs hub.mu. */
    fun copy(bytes: ByteArray) = Copy(++made, bytes)

    /** Returns when this copy or a newer one, which holds the same changes, is on disk. */
    fun write(c: Copy) = writing.withLock {
        if (c.n > written) {
            writeFile(path, c.bytes)
            written = c.n
        }
    }
}

/** Needs hub.mu. */
private fun Hub.copySpaces() = spacesStore.copy(Obj.array(spaces.values.sortedBy { it.created }.map { it.stored() }))

/** For the operator's changes, which are rare. Needs hub.mu. */
fun Hub.saveSpaces() {
    if (cfg.data != "") spacesStore.write(copySpaces())
}

/** Saves within --save, for counts that may be a little old after a crash. Needs hub.mu. */
private fun Hub.saveSpacesSoon() {
    if (cfg.data == "" || spacesDue) return
    spacesDue = true
    Thread.ofVirtual().start {
        Thread.sleep(cfg.save / Config.MS)
        flushSpaces()
    }
}

/** Writes what saveSpacesSoon has not written yet. */
fun Hub.flushSpaces() {
    val c = mu.withLock {
        if (!spacesDue) return
        spacesDue = false
        copySpaces()
    }
    try {
        spacesStore.write(c)
    } catch (e: Exception) {
        logf("spaces: SAVE FAILED: %s", describe(e))
        mu.withLock { saveSpacesSoon() }
    }
}

private fun strList(raw: ByteArray?, field: String): List<String> {
    if (raw == null || Json.kind(raw) == 'n') return emptyList()
    if (Json.kind(raw) != '[') throw JsonError("$field must be a list of strings")
    return Json.elements(raw).map { Json.str(it, field) ?: throw JsonError("$field must be a list of strings") }
}

private fun time(s: String?): Instant? = if (s.isNullOrEmpty()) null else OffsetDateTime.parse(s).toInstant()

private fun openRules(raw: ByteArray?): List<OpenRule> {
    if (raw == null || Json.kind(raw) == 'n') return emptyList()
    if (Json.kind(raw) != '[') throw JsonError("open must be a list of {topic, role}")
    return Json.elements(raw).map {
        val f = Json.fields(it, listOf("topic", "role"), strict = true, what = "an open rule")
        OpenRule(Json.str(f["topic"], "topic") ?: "", Json.str(f["role"], "role") ?: "play")
    }
}

fun Hub.loadSpaces() {
    if (!cfg.closed || cfg.data == "") return
    val f = spacesFile()
    if (!Files.exists(f)) return
    val b = Files.readAllBytes(f)
    if (!Json.valid(b)) throw JsonError("invalid JSON in $f")
    val list = if (Json.kind(b) == 'n') emptyList() else Json.elements(b)
    for (raw in list) {
        val x = Json.fields(raw, listOf("id", "note", "prefix", "created", "maxPeers", "maxBytes", "playerPeers", "playerBytes", "keys", "open", "origins", "bans", "invites"))
        val id = Json.str(x["id"], "id") ?: ""
        val created = time(Json.str(x["created"], "created")) ?: Instant.EPOCH
        val budget = Budget(id, Json.long(x["maxPeers"], "maxPeers") ?: cfg.spacePeers, Json.long(x["maxBytes"], "maxBytes") ?: cfg.spaceBytes,
            Json.long(x["playerPeers"], "playerPeers") ?: cfg.playerPeers, Json.long(x["playerBytes"], "playerBytes") ?: cfg.playerBytes)
        val sp = Space(id, Json.str(x["note"], "note") ?: "", Json.str(x["prefix"], "prefix") ?: "", created,
            strList(x["keys"], "keys"), openRules(x["open"]), strList(x["origins"], "origins"), budget)
        sp.bans.addAll(strList(x["bans"], "bans"))
        val inv = x["invites"]
        if (inv != null && Json.kind(inv) == '[') for (r in Json.elements(inv)) {
            val g = Json.fields(r, listOf("id", "hash", "note", "topic", "role", "uses", "used", "expires", "created", "players"))
            val i = Invite(
                Json.str(g["id"], "id") ?: "", Json.str(g["hash"], "hash") ?: "", Json.str(g["note"], "note") ?: "",
                Json.str(g["topic"], "topic") ?: "", Json.str(g["role"], "role") ?: "play", Json.long(g["uses"], "uses") ?: 0,
                time(Json.str(g["expires"], "expires")), time(Json.str(g["created"], "created")) ?: Instant.EPOCH,
            )
            i.used = Json.long(g["used"], "used") ?: 0
            i.players.addAll(strList(g["players"], "players"))
            sp.invites[i.id] = i
        }
        countWorlds(budget)
        spaces[id] = sp
    }
}

/** Counts the saved worlds of a budget, which are on disk but not in memory. */
fun Hub.countWorlds(c: Budget) {
    val files = File(spaceDir(c)).listFiles() ?: emptyArray()
    for (file in files) {
        if (!file.name.endsWith(".json")) continue // left over from an interrupted write
        val size = try {
            countWorld(c, file.readBytes())
        } catch (e: Exception) { // joining it will say what is wrong
            file.length() + WORLD_COST
        }
        c.worlds[file.name.removeSuffix(".json")] = size
        c.bytes.addAndGet(size)
    }
}

/** The size of a saved world. Also books it for the players who wrote it. */
private fun countWorld(c: Budget, b: ByteArray): Long {
    if (!Json.valid(b)) throw JsonError("invalid JSON")
    val f = Json.fields(b, listOf("ents", "by", "madeBy"), what = "a saved world")
    val ents = f["ents"]?.takeIf { Json.kind(it) == '{' }?.let { Json.members(it) } ?: emptyList()
    val by = writers(f["by"])
    val madeBy = Json.str(f["madeBy"], "madeBy") ?: ""
    val costs = ents.associate { (k, v) -> k to playerCost(k, v) }
    // Past the limit too: what is stored counts, and the player cannot add to it.
    for ((who, keys) in by) c.count(who, keys.sumOf { costs[it] ?: 0L })
    c.count(madeBy, WORLD_COST)
    return ents.sumOf { (k, v) -> cost(k, v) } + WORLD_COST
}

/** This server's key for tickets of invites. Kept in --data, so tickets survive a restart. */
fun Hub.loadServerKey(): ServerKey {
    if (cfg.data == "" || !cfg.closed) return ServerKey.make().first // an open server makes no tickets
    val f = Path.of(cfg.data, "ticket-key")
    if (Files.exists(f)) {
        val parts = String(Files.readAllBytes(f)).trim().split('\n').map { unb64url(it.trim()) }
        if (parts.size != 2 || parts[0] == null || parts[1]?.size != 32) throw ConfigError("$f is not a ticket key")
        return ServerKey.read(parts[0]!!, parts[1]!!)
    }
    val (k, pkcs8) = ServerKey.make()
    writeFile(f, (b64url(pkcs8) + "\n" + b64url(k.public) + "\n").toByteArray())
    return k
}

// ---- HTTP: redeeming an invite ----

private fun reply(r: Request, status: Int, body: ByteArray, vararg extra: Pair<String, String>) =
    r.send(status, "application/json", body, "Cache-Control" to "no-store", *extra)

private fun fail(r: Request, status: Int, code: String, msg: String, vararg extra: Pair<String, String>) =
    reply(r, status, Obj().s("error", msg).s("code", code).bytes(), *extra)

private val cors = arrayOf("Access-Control-Allow-Origin" to "*")

/** Redemptions per address and minute. */
private const val REDEEM_RATE = 30

private val redeemed = ConcurrentHashMap<String, LongArray>() // address -> [minute, count]

private fun tooOften(from: String): Boolean {
    val minute = System.nanoTime() / TimeUnit.MINUTES.toNanos(1)
    var over = false
    redeemed.compute(from) { _, v ->
        val x = if (v == null || v[0] != minute) longArrayOf(minute, 0) else v
        x[1]++
        over = x[1] > REDEEM_RATE
        x
    }
    if (redeemed.size > 100_000) redeemed.entries.removeIf { it.value[0] != minute }
    return over
}

/** What redeem decided. copy has to be on disk before the ticket is given out. */
private class Redemption(val sp: Space?, val inv: Invite?, val refusal: Pair<String, String>?, val known: Boolean = false, val copy: SpacesStore.Copy? = null)

/** Checks an access code for a player and counts its use. */
private fun Hub.redeem(secret: String, topic: String, sub: String, origin: String, now: Instant): Redemption = mu.withLock {
    val hash = topicHash(secret).toByteArray()
    var inv: Invite? = null
    val sp = spaces.values.firstOrNull { s ->
        inv = s.invites.values.firstOrNull { MessageDigest.isEqual(it.hash.toByteArray(), hash) }
        inv != null
    }
    val i = inv
    if (sp == null || i == null || secret == "") return Redemption(null, null, "bad_invite" to "this access code is wrong or was removed")
    val known = sub in i.players
    val refusal = when {
        !sp.originOK(origin) -> "origin" to "this space does not allow pages from this site"
        i.expires != null && now.isAfter(i.expires) -> "invite_expired" to "this access code has expired"
        !patternMatches(i.topic, topic) -> "wrong_topic" to "this access code does not open this world"
        sub in sp.bans -> "banned" to "you were removed from this space"
        !known && i.uses > 0 && i.used >= i.uses -> "invite_used_up" to "this access code has been used up"
        else -> null
    }
    if (refusal != null || known) return Redemption(sp, i, refusal, known)
    i.used++
    if (i.uses == 0L) { // only a statistic
        saveSpacesSoon()
        return Redemption(sp, i, null)
    }
    i.players.add(sub)
    Redemption(sp, i, null, copy = if (cfg.data == "") null else copySpaces())
}

/** An open server has no access codes. It says so, instead of a plain 404 that looks like a server out of reach. */
fun noTicketRoutes(router: Router) {
    router.handle("POST /tickets") { r -> fail(r, 404, "open_server", "this server is open: it has no access codes, join without one", *cors) }
}

fun Hub.ticketRoutes(router: Router) {
    router.handle("OPTIONS /tickets") { r ->
        r.respond(204, listOf("Access-Control-Allow-Origin" to "*", "Access-Control-Allow-Methods" to "POST",
            "Access-Control-Allow-Headers" to "Content-Type", "Access-Control-Max-Age" to "600"), ByteArray(0))
    }
    router.handle("POST /tickets") { r ->
        val from = addressKey(clientAddress(r.peer, r.values("X-Forwarded-For"), cfg.proxyNets))
        if (tooOften(from)) return@handle fail(r, 429, "rate", "too many tries, wait a minute", *cors, "Retry-After" to "60")
        if (!originOK(r.header("Origin") ?: "")) return@handle fail(r, 403, "origin", "origin not allowed, see --origins", *cors)
        val body = r.body(4096) ?: return@handle fail(r, 400, "bad_request", "body too large", *cors)
        val f = try {
            if (!Json.valid(body)) throw JsonError("invalid JSON")
            Json.fields(body, listOf("invite", "topic", "pub", "sig", "ts", "guest"), strict = true, what = "the request")
        } catch (e: JsonError) {
            return@handle fail(r, 400, "bad_request", "body must be JSON with invite, topic, and pub+sig+ts or guest: " + e.message, *cors)
        }
        val (secret, topic, pub, sig, ts, guest) = try {
            Redeem((Json.str(f["invite"], "invite") ?: "").trim().lowercase(), Json.str(f["topic"], "topic") ?: "", Json.str(f["pub"], "pub") ?: "",
                Json.str(f["sig"], "sig") ?: "", Json.long(f["ts"], "ts") ?: 0L, Json.str(f["guest"], "guest") ?: "")
        } catch (e: JsonError) {
            return@handle fail(r, 400, "bad_request", e.message!!, *cors)
        }
        if (!topicRe.matches(topic)) return@handle fail(r, 400, "bad_topic", "topic must be 1-128 characters from A-Z a-z 0-9 . _ / -", *cors)
        val host = cfg.host.ifEmpty { r.host }.lowercase() // as browsers write it, and so as the client signs it
        val now = Instant.now()
        // The ticket is made out to a player, so the caller has to prove it is that player: with a signature by the key,
        // as in hello, or with the guest secret itself. Otherwise anyone could spend an invite in someone else's name.
        val sub = when {
            pub != "" -> {
                val raw = unb64url(pub)?.takeIf { it.size == 32 }
                    ?: return@handle fail(r, 400, "bad_request", "pub must be a raw Ed25519 public key in base64url", *cors)
                if (kotlin.math.abs(now.epochSecond - ts) > 120) {
                    // Many computers have a wrong clock: tell ours, so that the client can sign again with it.
                    return@handle reply(r, 400, Obj().s("error", "ts must be the current time in seconds, see now").s("code", "clock").n("now", now.epochSecond).bytes(), *cors)
                }
                val text = "skwer-ticket-v1\n$host\n$topic\n$ts\n" + topicHash(secret)
                val s = unb64url(sig)
                if (s == null || !ed25519Verify(raw, text.toByteArray(), s)) return@handle fail(r, 403, "auth", "bad signature", *cors)
                playerOf(raw)
            }
            guest.toByteArray().size in 16..128 -> guestOf(guest)
            else -> return@handle fail(r, 400, "bad_request", "needs pub, sig and ts, or guest with 16 to 128 characters", *cors)
        }
        // Disk, signature and answer come after the lock, so that a crowd with one code does not hold up other worlds.
        val done = redeem(secret, topic, sub, r.header("Origin") ?: "", now)
        val sp = done.sp
        val inv = done.inv
        if (sp == null || inv == null) {
            logf("audit - redeem_refused code=\"bad_invite\" from=%s", goQuote(from))
            return@handle fail(r, 404, "bad_invite", "this access code is wrong or was removed", *cors)
        }
        done.refusal?.let { (code, msg) ->
            audit(sp, "redeem_refused", "code" to code, "invite" to inv.id, "topic" to topic, "player" to sub, "from" to from)
            return@handle fail(r, 403, code, msg, *cors)
        }
        try {
            done.copy?.let { spacesStore.write(it) }
        } catch (e: Exception) {
            mu.withLock { if (inv.players.remove(sub)) inv.used-- }
            return@handle fail(r, 500, "storage", "cannot save the use of the access code: " + describe(e), *cors)
        }
        audit(sp, "redeem", "invite" to inv.id, "topic" to topic, "player" to sub, "from" to from, "again" to if (done.known) "yes" else "")
        val exp = now.epochSecond + cfg.ticketTtl / Config.SEC
        val claims = Obj().s("sp", sp.id).s("top", topic).s("role", inv.role).s("sub", sub)
        claims.s("aud", host).n("iat", now.epochSecond).n("exp", exp).s("jti", randHex(8))
        reply(r, 200, Obj().s("ticket", signJwt(serverKey.private, claims.bytes())).n("exp", exp).s("role", inv.role).s("topic", topic).bytes(), *cors)
    }
}

// ---- HTTP: the admin side ----

class NoSpace : Exception("no space with this id")

/** The body of POST /tickets. */
data class Redeem(val invite: String, val topic: String, val pub: String, val sig: String, val ts: Long, val guest: String)

private class Bad(msg: String) : Exception(msg)

private fun checkPattern(p: String, sp: Space, what: String) {
    if (!patternRe.matches(p) || '*' in p.dropLast(1)) throw Bad("$what must be a topic, or a topic start ending in *")
    if (!p.startsWith(sp.prefix)) throw Bad("$what must start with the space's prefix ${sp.prefix}")
}

private fun checkKeys(keys: List<String>) {
    if (keys.size > 8) throw Bad("at most 8 keys")
    for (k in keys) if (unb64url(k)?.size != 32) throw Bad("keys must be raw Ed25519 public keys in base64url (43 characters)")
}

private fun checkOrigins(o: List<String>) {
    if (o.size > 32) throw Bad("at most 32 origins")
    for (x in o) if (!Regex("https?://[A-Za-z0-9.-]+(:[0-9]{1,5})?").matches(x)) throw Bad("origins look like https://my.game, got ${goQuote(x)}")
}

private fun checkRules(rules: List<OpenRule>, sp: Space) {
    for (x in rules) {
        checkPattern(x.topic, sp, "open topic")
        if (x.role !in ROLES) throw Bad("role must be one of " + ROLES.joinToString(", "))
    }
}

/** Needs hub.mu. */
fun Hub.spaceInfo(sp: Space): ByteArray {
    val c = sp.budget
    val n = c.worlds.size + topics.values.count { it.budget === c }
    return Obj().s("id", sp.id).s("note", sp.note).s("prefix", sp.prefix).s("created", formatTime(sp.created))
        .n("peers", c.peers.get()).n("maxPeers", c.maxPeers).n("bytes", c.bytes.get()).n("maxBytes", c.maxBytes)
        .n("playerPeers", c.playerPeers).n("playerBytes", c.playerBytes).n("worlds", n.toLong())
        .raw("keys", strings(sp.keys)).list("open", sp.open.map { it.json() }).raw("origins", strings(sp.origins))
        .raw("bans", strings(sp.bans)).n("invites", sp.invites.size.toLong()).bytes()
}

/** Sends the players away from every world of a space, or only one player. */
fun Hub.kick(sp: Space, player: String?, discard: Boolean) {
    val open = mu.withLock { topics.values.filter { it.budget === sp.budget } }
    for (t in open) {
        val f = { if (player == null) { t.discard = discard; t.closeAll() } else t.kick(player) }
        while (!t.inbox.offer(f, 10, TimeUnit.MILLISECONDS) && t.done.count > 0) Unit
    }
    if (player == null) for (t in open) t.done.await()
}

fun Hub.spaceRoutes(router: Router, admin: ((Request) -> Unit) -> (Request) -> Unit) {
    fun jsonBody(r: Request, names: List<String>): Map<String, ByteArray>? {
        val body = r.body(65536) ?: run { fail(r, 400, "bad_request", "body too large"); return null }
        val start = Json.skipSpace(body, 0)
        if (start >= body.size) return emptyMap()
        return try {
            if (!Json.valid(body)) throw JsonError("invalid JSON")
            Json.fields(body, names, strict = true, what = "the request")
        } catch (e: JsonError) {
            fail(r, 400, "bad_request", "body must be JSON with " + names.joinToString(", ") + ", all optional: " + e.message)
            null
        }
    }

    fun withSpace(r: Request, run: (Space) -> Unit) {
        val sp = mu.withLock { spaces[r.params.getValue("id")] } ?: return fail(r, 404, "not_found", "no space with this id")
        run(sp)
    }

    fun change(r: Request, undo: () -> Unit, ok: () -> Unit) {
        try {
            saveSpaces()
        } catch (e: Exception) {
            undo()
            return fail(r, 500, "storage", "cannot save: " + describe(e))
        }
        ok()
    }

    router.handle("POST /admin/spaces", admin { r ->
        val f = jsonBody(r, listOf("note", "prefix", "maxPeers", "maxBytes", "playerPeers", "playerBytes", "keys", "open", "origins")) ?: return@admin
        try {
            val prefix = Json.str(f["prefix"], "prefix") ?: ""
            if (!prefixRe.matches(prefix)) throw Bad("prefix must be lower-case names ending in /, for example town/")
            val note = Json.str(f["note"], "note") ?: ""
            if (note.toByteArray().size > 200) throw Bad("note at most 200 bytes")
            val maxPeers = Json.long(f["maxPeers"], "maxPeers") ?: cfg.spacePeers
            val maxBytes = Json.long(f["maxBytes"], "maxBytes") ?: cfg.spaceBytes
            val playerPeers = Json.long(f["playerPeers"], "playerPeers") ?: cfg.playerPeers
            val playerBytes = Json.long(f["playerBytes"], "playerBytes") ?: cfg.playerBytes
            if (minOf(maxPeers, maxBytes, playerPeers, playerBytes) < 1) throw Bad("maxPeers, maxBytes, playerPeers and playerBytes must be at least 1")
            val keys = strList(f["keys"], "keys").also(::checkKeys)
            val origins = strList(f["origins"], "origins").also(::checkOrigins)
            val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
            val id = "sp_" + randHex(6)
            val sp = Space(id, note, prefix, now, keys, emptyList(), origins, Budget(id, maxPeers, maxBytes, playerPeers, playerBytes))
            sp.open = openRules(f["open"]).also { checkRules(it, sp) }
            mu.withLock {
                spaces.values.firstOrNull { it.prefix.startsWith(prefix) || prefix.startsWith(it.prefix) }?.let {
                    throw Bad("prefix overlaps ${it.prefix} of space ${it.id}")
                }
                if (cfg.data != "") mkdirs(spaceDir(sp.budget))
                spaces[id] = sp
                change(r, { spaces.remove(id); File(spaceDir(sp.budget)).delete() }) { reply(r, 201, spaceInfo(sp)) }
            }
        } catch (e: Bad) {
            fail(r, 400, "bad_request", e.message!!)
        } catch (e: JsonError) {
            fail(r, 400, "bad_request", e.message!!)
        }
    })
    router.handle("GET /admin/spaces", admin { r ->
        val list = mu.withLock { spaces.values.sortedBy { it.created }.map { spaceInfo(it) } }
        reply(r, 200, Obj().list("spaces", list).bytes())
    })
    router.handle("PATCH /admin/spaces/{id}", admin { r ->
        withSpace(r) { sp ->
            val f = jsonBody(r, listOf("note", "maxPeers", "maxBytes", "playerPeers", "playerBytes", "keys", "open", "origins")) ?: return@withSpace
            try {
                val note = Json.str(f["note"], "note")
                if (note != null && note.toByteArray().size > 200) throw Bad("note at most 200 bytes")
                val maxPeers = Json.long(f["maxPeers"], "maxPeers")
                val maxBytes = Json.long(f["maxBytes"], "maxBytes")
                val playerPeers = Json.long(f["playerPeers"], "playerPeers")
                val playerBytes = Json.long(f["playerBytes"], "playerBytes")
                if (listOfNotNull(maxPeers, maxBytes, playerPeers, playerBytes).any { it < 1 }) throw Bad("maxPeers, maxBytes, playerPeers and playerBytes must be at least 1")
                val keys = f["keys"]?.let { strList(it, "keys") }?.also(::checkKeys)
                val origins = f["origins"]?.let { strList(it, "origins") }?.also(::checkOrigins)
                val open = f["open"]?.let { openRules(it) }?.also { checkRules(it, sp) }
                mu.withLock {
                    val old = listOf(sp.note, sp.budget.maxPeers, sp.budget.maxBytes, sp.keys, sp.origins, sp.open, sp.budget.playerPeers, sp.budget.playerBytes)
                    note?.let { sp.note = it }
                    maxPeers?.let { sp.budget.maxPeers = it }
                    maxBytes?.let { sp.budget.maxBytes = it }
                    playerPeers?.let { sp.budget.playerPeers = it }
                    playerBytes?.let { sp.budget.playerBytes = it }
                    keys?.let { sp.keys = it }
                    origins?.let { sp.origins = it }
                    open?.let { sp.open = it }
                    @Suppress("UNCHECKED_CAST")
                    change(r, {
                        sp.note = old[0] as String; sp.budget.maxPeers = old[1] as Long; sp.budget.maxBytes = old[2] as Long
                        sp.keys = old[3] as List<String>; sp.origins = old[4] as List<String>; sp.open = old[5] as List<OpenRule>
                        sp.budget.playerPeers = old[6] as Long; sp.budget.playerBytes = old[7] as Long
                    }) { reply(r, 200, spaceInfo(sp)) }
                }
            } catch (e: Bad) {
                fail(r, 400, "bad_request", e.message!!)
            } catch (e: JsonError) {
                fail(r, 400, "bad_request", e.message!!)
            }
        }
    })
    router.handle("DELETE /admin/spaces/{id}", admin { r ->
        withSpace(r) { sp ->
            mu.withLock {
                spaces.remove(sp.id)
                try {
                    saveSpaces()
                } catch (e: Exception) {
                    spaces[sp.id] = sp
                    return@withSpace fail(r, 500, "storage", "cannot remove the space: " + describe(e))
                }
            }
            kick(sp, null, discard = true)
            if (cfg.data != "") {
                val dir = File(spaceDir(sp.budget))
                if (dir.exists() && !dir.deleteRecursively()) return@withSpace fail(r, 500, "storage", "cannot delete ${dir.path}")
            }
            r.respond(204, emptyList(), ByteArray(0))
        }
    })

    router.handle("POST /admin/spaces/{id}/invites", admin { r ->
        withSpace(r) { sp ->
            val f = jsonBody(r, listOf("note", "topic", "role", "uses", "expires")) ?: return@withSpace
            try {
                val note = Json.str(f["note"], "note") ?: ""
                if (note.toByteArray().size > 200) throw Bad("note at most 200 bytes")
                // No default: an invite opens what the operator names, never the whole space by accident.
                val topic = Json.str(f["topic"], "topic") ?: throw Bad("topic is required: a topic, or a start ending in * such as ${sp.prefix}*")
                checkPattern(topic, sp, "topic")
                val role = Json.str(f["role"], "role") ?: "play"
                if (role !in ROLES) throw Bad("role must be one of " + ROLES.joinToString(", "))
                val uses = Json.long(f["uses"], "uses") ?: 0
                if (uses < 0 || uses > 100_000) throw Bad("uses must be 0 (no limit) to 100000")
                val expires = try {
                    time(Json.str(f["expires"], "expires"))
                } catch (e: java.time.format.DateTimeParseException) {
                    throw Bad("expires must be a time like 2027-01-31T12:00:00Z")
                }
                val secret = newCode()
                val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
                val inv = Invite("in_" + randHex(6), topicHash(secret), note, topic, role, uses, expires, now)
                mu.withLock {
                    if (sp.invites.size >= 10_000) throw Bad("a space has at most 10000 invites")
                    sp.invites[inv.id] = inv
                    change(r, { sp.invites.remove(inv.id) }) {
                        audit(sp, "invite_made", "invite" to inv.id, "topic" to topic, "role" to role, "note" to note)
                        reply(r, 201, inv.json(secret))
                    }
                }
            } catch (e: Bad) {
                fail(r, 400, "bad_request", e.message!!)
            } catch (e: JsonError) {
                fail(r, 400, "bad_request", e.message!!)
            }
        }
    })
    router.handle("GET /admin/spaces/{id}/invites", admin { r ->
        withSpace(r) { sp ->
            val list = mu.withLock { sp.invites.values.map { it.json() } }
            reply(r, 200, Obj().list("invites", list).bytes())
        }
    })
    router.handle("DELETE /admin/spaces/{id}/invites/{invite}", admin { r ->
        withSpace(r) { sp ->
            mu.withLock {
                val inv = sp.invites.remove(r.params.getValue("invite")) ?: return@withSpace fail(r, 404, "not_found", "no invite with this id")
                change(r, { sp.invites[inv.id] = inv }) {
                    audit(sp, "invite_removed", "invite" to inv.id)
                    r.respond(204, emptyList(), ByteArray(0))
                }
            }
        }
    })

    router.handle("GET /admin/spaces/{id}/events", admin { r ->
        withSpace(r) { sp ->
            reply(r, 200, Obj().list("events", sp.events()).bytes())
        }
    })
    router.handle("POST /admin/spaces/{id}/bans", admin { r ->
        withSpace(r) { sp ->
            val f = jsonBody(r, listOf("player", "account")) ?: return@withSpace
            val (player, account) = try {
                (Json.str(f["player"], "player") ?: "") to (Json.str(f["account"], "account") ?: "")
            } catch (e: JsonError) {
                return@withSpace fail(r, 400, "bad_request", e.message!!)
            }
            if ((player == "") == (account == "")) return@withSpace fail(r, 400, "bad_request", "needs player or account, one of them")
            if (player != "" && !Regex("[pg]_[A-Za-z0-9_-]{16}").matches(player)) return@withSpace fail(r, 400, "bad_request", "player must be an id like p_... or g_...")
            if (account != "" && !accountRe.matches(account)) return@withSpace fail(r, 400, "bad_request", "account must be 1-64 characters from A-Z a-z 0-9 _ -")
            val (who, added) = mu.withLock {
                if (sp.bans.size >= 100_000) return@withSpace fail(r, 400, "bad_request", "too many bans")
                // The account too: a new browser makes a new player, but the account stays. See Space.accounts.
                val who = if (account != "") listOf(whoOf(account)) else listOfNotNull(player, sp.accounts[player]?.singleOrNull())
                val added = who.filter { sp.bans.add(it) }
                try {
                    saveSpaces()
                } catch (e: Exception) {
                    sp.bans.removeAll(added.toSet())
                    return@withSpace fail(r, 500, "storage", "cannot save: " + describe(e))
                }
                who to added.isNotEmpty()
            }
            for (w in who) {
                audit(sp, "ban", "player" to w)
                kick(sp, w, discard = false)
            }
            val info = mu.withLock { spaceInfo(sp) }
            reply(r, if (added) 201 else 200, info)
        }
    })
    router.handle("DELETE /admin/spaces/{id}/bans/{player}", admin { r ->
        withSpace(r) { sp ->
            mu.withLock {
                val p = r.params.getValue("player")
                if (!sp.bans.remove(p)) return@withSpace fail(r, 404, "not_found", "this player is not banned")
                change(r, { sp.bans.add(p) }) {
                    audit(sp, "unban", "player" to p)
                    r.respond(204, emptyList(), ByteArray(0))
                }
            }
        }
    })
}

/** skwer keys: a key pair for a game backend that signs its own tickets. */
fun printKeys() {
    val (k, pkcs8) = ServerKey.make()
    println(Obj().s("private", b64url(pkcs8)).s("public", b64url(k.public)).bytes().toString(Charsets.UTF_8))
}
