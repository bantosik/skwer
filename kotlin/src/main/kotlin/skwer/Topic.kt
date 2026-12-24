package skwer

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

val keyRe = Regex("[A-Za-z0-9._:/-]{1,128}")

// ---- wire format, described in docs/PROTOCOL.md ----

class InMsg(
    val t: String = "", val n: ULong = 0u, val k: String = "", val p: ByteArray? = null, val value: ByteArray? = null,
    val ver: ULong = 0u, val life: String = "", val type: String = "", val data: ByteArray? = null, val to: String = "",
    val c: Double = 0.0, val v: Long = 0, val topic: String = "", val host: String = "", val pub: String = "",
    val sig: String = "", val guest: String = "", val resume: String = "", val since: ULong = 0u, val ticket: String = "",
) {
    companion object {
        private val names = listOf("t", "n", "k", "p", "val", "ver", "life", "type", "data", "to", "c", "v", "topic", "host", "pub", "sig", "guest", "resume", "since", "ticket")

        /** Reads one message as Go fills the struct; any field of the wrong type makes it invalid. */
        fun parse(raw: ByteArray): InMsg {
            if (!Json.valid(raw)) throw JsonError("invalid JSON")
            val f = Json.fields(raw, names)
            fun s(n: String) = Json.str(f[n], n) ?: ""
            return InMsg(
                t = s("t"), n = Json.ulong(f["n"], "n") ?: 0u, k = s("k"), p = f["p"], value = f["val"],
                ver = Json.ulong(f["ver"], "ver") ?: 0u, life = s("life"), type = s("type"), data = f["data"], to = s("to"),
                c = Json.double(f["c"], "c") ?: 0.0, v = Json.long(f["v"], "v") ?: 0, topic = s("topic"), host = s("host"),
                pub = s("pub"), sig = s("sig"), guest = s("guest"), resume = s("resume"), since = Json.ulong(f["since"], "since") ?: 0u, ticket = s("ticket"),
            )
        }
    }
}

class Change(val k: String, val v: ByteArray?, val o: String, val ver: ULong, val at: Long, val del: Boolean = false) {
    fun json(): ByteArray {
        val x = Obj().s("k", k)
        if (v != null && v.isNotEmpty()) x.raw("v", v)
        if (o.isNotEmpty()) x.s("o", o)
        x.u("ver", ver).n("at", at)
        if (del) x.b("del", true)
        return x.bytes()
    }
}

fun errMsg(code: String, msg: String) = Obj().s("t", "err").s("code", code).s("msg", msg).bytes()

fun peerMsg(t: String, id: String, player: String = ""): ByteArray {
    val x = Obj().s("t", t).s("id", id)
    if (player.isNotEmpty()) x.s("player", player)
    return x.bytes()
}

// ---- one connected socket ----

class Client(val ws: WsConn) {
    val out = ArrayBlockingQueue<ByteArray>(512)
    val queued = AtomicInteger() // messages not yet handed to the kernel
    val dead = AtomicBoolean()

    fun push(b: ByteArray) {
        if (dead.get()) return
        queued.incrementAndGet()
        if (!out.offer(b)) drop() // far behind on messages that cannot be merged: let it reconnect
    }

    fun drop() {
        if (!dead.getAndSet(true)) runCatching { ws.sock.close() }
    }

    /** Sends queued messages and a ping every 5 seconds, until interrupted. */
    fun writer() {
        val every = TimeUnit.SECONDS.toNanos(5)
        var nextPing = System.nanoTime() + every
        try {
            while (true) {
                val wait = nextPing - System.nanoTime()
                if (wait <= 0) {
                    ws.ping()
                    nextPing += every
                    continue
                }
                val b = out.poll(wait, TimeUnit.NANOSECONDS) ?: continue
                ws.writeText(b)
                queued.decrementAndGet()
            }
        } catch (e: InterruptedException) {
            return
        } catch (e: IOException) {
            drop()
        }
    }
}

// ---- world state ----

class Entity(
    var value: ByteArray,
    var fields: Map<String, ByteArray>?, // set when value is an object
    var owner: String = "",
    var sess: String = "", // id of the creator if it dies with them
    var ver: ULong = 0u,
    var at: Long = 0,
    var by: String = "", // who it counts for in the space, see Admit.who
) {
    fun change(k: String) = Change(k, value, owner, ver, at)
}

class Session(val id: String, val player: String, val resume: String, var tokens: Double, var refill: Long, var role: String = "play", val who: String = player) {
    var cl: Client? = null // null while the connection is down
    var gone = 0L
    var ack: ULong = 0u
    val results = HashMap<ULong, ByteArray>()
    val dirty = HashSet<String>()

    fun allow(rate: Long): Boolean {
        val now = System.nanoTime()
        tokens = minOf(2.0 * rate, tokens + (now - refill) / 1e9 * rate)
        refill = now
        if (tokens < 1) return false
        tokens--
        return true
    }

    // Inbound ceiling, checked before a message is even parsed, so a flood cannot burn CPU on parsing
    // and JSON validation. A connection over it is left unread and TCP slows the sender. The ceiling is
    // twice --rate (the documented burst), so a client within its rate never waits.
    var readTokens = 0.0
    var readRefill = 0L

    fun overReadRate(rate: Long): Boolean {
        val now = System.nanoTime()
        val cap = 4.0 * rate
        readTokens = minOf(cap, readTokens + (if (readRefill == 0L) cap else (now - readRefill) / 1e9 * rate * 2))
        readRefill = now
        if (readTokens < 1) return true
        readTokens--
        return false
    }

    // A player's own share of events, always theirs however much others in the world send.
    var eventTokens = 0.0
    var eventRefill = 0L

    fun allowEvent(rate: Long): Boolean {
        val now = System.nanoTime()
        eventTokens = minOf(2.0 * rate, eventTokens + (if (eventRefill == 0L) 2.0 * rate else (now - eventRefill) / 1e9 * rate))
        eventRefill = now
        if (eventTokens < 1) return false
        eventTokens--
        return true
    }
}

fun nowMs() = System.currentTimeMillis()

fun topicHash(name: String): String = MessageDigest.getInstance("SHA-256").digest(name.toByteArray()).joinToString("") { "%02x".format(it) }

fun asObject(v: ByteArray): Map<String, ByteArray>? {
    val i = Json.skipSpace(v, 0)
    if (i >= v.size || v[i] != '{'.code.toByte() || !Json.valid(v)) return null
    val m = LinkedHashMap<String, ByteArray>()
    for ((k, x) in Json.members(v)) m[k] = x
    return m
}

/** A topic is an actor: everything below inbox is touched only by its own thread. */
class Topic(val hub: Hub, val hash: String, val dir: String, val budget: Budget?, private val bans: Set<String> = emptySet()) {
    val inbox = ArrayBlockingQueue<() -> Unit>(256)
    val done = CountDownLatch(1) // counted down when run() has ended
    var refs = 0 // open sockets, guarded by hub.mu

    private val cfg = hub.cfg
    var seq: ULong = 0u
    val ents = LinkedHashMap<String, Entity>()
    private val tomb = HashMap<String, Change>()
    val sessions = LinkedHashMap<String, Session>()
    private var unsaved = false // the world has changes that are not on disk
    private var failed = false // the last write failed, wait for nextSave before the next one
    private var nextSave = 0L
    private var saving: CompletableFuture<Throwable?>? = null // a write is running and will report here
    private var closing = false
    var discard = false // the space was removed, so do not save
    var size = 0L // what this world counts for its space
    private var charged = false // WORLD_COST is part of size
    private var madeBy = "" // who WORLD_COST counts for
    private var eventTokens = 2.0 * cfg.worldEvents // events this world may broadcast beyond each client's own share
    private var eventRefill = 0L

    /** A shared pool for events above a client's own --event-rate, so one busy world cannot flood the server. */
    private fun allowWorldEvent(): Boolean {
        val now = System.nanoTime()
        if (eventRefill != 0L) eventTokens = minOf(2.0 * cfg.worldEvents, eventTokens + (now - eventRefill) / 1e9 * cfg.worldEvents)
        eventRefill = now
        if (eventTokens < 1) return false
        eventTokens--
        return true
    }

    fun closeAll() {
        closing = true
        for ((id, s) in sessions.entries.toList()) {
            s.cl?.let {
                it.dead.set(true)
                it.ws.close(1012, "server restart")
            }
            leave(id)
        }
    }

    fun run() {
        try {
            val every = cfg.tick
            var next = System.nanoTime() + every
            while (true) {
                val now = System.nanoTime()
                if (now >= next) {
                    next = maxOf(next + every, now + 1) // like Go's ticker, a late tick is not made up twice
                    tick()
                    if (sessions.isEmpty() && tryClose()) return
                    continue
                }
                (inbox.poll(next - now, TimeUnit.NANOSECONDS) ?: continue)()
            }
        } catch (e: Throwable) {
            // A bug here would leave every client of the topic waiting forever: stop loudly instead.
            logf("panic: topic %.8s: %s", hash, e.stackTraceToString())
            Runtime.getRuntime().halt(2)
        } finally {
            done.countDown()
        }
    }

    /** Forgets the topic once it is empty and on disk. While the disk refuses, the world stays in
     *  memory and is tried again every --save, unless the server is stopping. */
    private fun tryClose(): Boolean {
        if (failed && !closing && System.nanoTime() < nextSave) return false
        saveNow()
        if (unsaved && !closing) return false
        hub.mu.withLock {
            if (refs > 0 || inbox.isNotEmpty()) return false
            if (unsaved) hub.lost.incrementAndGet()
            hub.topics.remove(hash)
            // Nothing is on disk without --data. Otherwise what is saved keeps counting for its players.
            if (budget != null && (cfg.data == "" || discard)) {
                for ((k, e) in ents) budget.book(e.by, -playerCost(k, e.value))
                budget.book(madeBy, -WORLD_COST)
            }
            if (budget != null && size > 0) budget.worlds[hash] = size
            return true
        }
    }

    private fun touch(k: String, e: Entity) {
        seq++
        e.ver = seq
        e.at = nowMs()
        tomb.remove(k)
        mark(k, e.sess == "")
    }

    private fun mark(k: String, persistent: Boolean) {
        for (s in sessions.values) s.dirty.add(k)
        if (persistent && !unsaved) {
            unsaved = true
            nextSave = System.nanoTime() + cfg.save
        }
    }

    private fun remove(k: String) {
        val e = ents.remove(k) ?: return
        charge(-cost(k, e.value), false)
        budget?.book(e.by, -playerCost(k, e.value))
        seq++
        tomb[k] = Change(k, null, "", seq, nowMs(), del = true)
        mark(k, e.sess == "")
    }

    private fun tick() {
        val now = System.nanoTime()
        for ((id, s) in sessions.entries.toList()) {
            if (s.cl == null && now - s.gone >= cfg.grace) leave(id)
        }
        for (s in sessions.values) {
            // A busy socket gets nothing now. Its dirty set keeps growing, and the next
            // tick it can take carries only the newest value of every changed key.
            val cl = s.cl
            if (cl == null || cl.queued.get() > 0 || s.dirty.isEmpty()) continue
            val ch = ArrayList<ByteArray>(s.dirty.size)
            for (k in s.dirty) {
                val e = ents[k]
                if (e != null) ch.add(e.change(k).json()) else tomb[k]?.let { ch.add(it.json()) }
            }
            s.dirty.clear()
            cl.push(Obj().s("t", "tick").u("seq", seq).u("ack", s.ack).n("now", nowMs()).list("ch", ch).bytes())
        }
        // Tombstones are needed by clients that are down but may still resume.
        val cut = nowMs() - cfg.grace / Config.MS - 60_000
        tomb.entries.removeIf { (k, d) -> d.at < cut && !pendingAnywhere(k) }
        saving?.let { if (it.isDone) saved(it.get()) }
        if (unsaved && !discard && now > nextSave) saveAsync()
    }

    private fun pendingAnywhere(k: String) = sessions.values.any { k in it.dirty }

    private fun broadcast(b: ByteArray, except: String) {
        for ((id, s) in sessions) if (id != except) s.cl?.push(b)
    }

    /** Joins a socket to the world, as a new session or as a returning one. Returns the session or an error code. */
    fun attach(cl: Client, player: String, resume: String, since: ULong, role: String = "play", who: String = player): Pair<Session?, String> {
        if (closing) return null to "shutting_down"
        // Checked again here: the ban may have come after the ticket was checked, and its kick may have run before this.
        if (player in bans || who in bans) return null to "banned"
        val back = if (resume == "") null else sessions.values.lastOrNull { it.resume == resume && it.player == player && it.who == who }
        val full = back == null
        val s: Session
        if (back != null) {
            back.cl?.drop()
            s = back
        } else {
            if (sessions.size >= cfg.maxPeers) return null to "topic_full"
            if (budget != null) {
                if (!budget.takePeer(who)) return null to "player_full"
                if (budget.peers.incrementAndGet() > budget.maxPeers) {
                    budget.peers.decrementAndGet()
                    budget.freePeer(who)
                    return null to "topic_full"
                }
            }
            s = Session(randHex(6), player, randHex(16), 2.0 * cfg.rateMsgs, System.nanoTime(), who = who)
            broadcast(peerMsg("join", s.id, player), "")
            sessions[s.id] = s
        }
        s.cl = cl
        s.role = role
        s.dirty.clear()
        val state = ArrayList<ByteArray>()
        for ((k, e) in ents) if (full || e.ver > since) state.add(e.change(k).json())
        if (!full) for (d in tomb.values) if (d.ver > since) state.add(d.json())
        val peers = sessions.filterKeys { it != s.id }.map { (id, x) -> Obj().s("id", id).s("player", x.player).bytes() }
        cl.push(
            Obj().s("t", "welcome").s("you", s.id).s("player", player).s("role", s.role).s("resume", s.resume).b("resumed", !full).b("full", full)
                .u("seq", seq).u("ack", s.ack).n("now", nowMs()).n("tick", cfg.tick / Config.MS).list("peers", peers).list("state", state).bytes(),
        )
        return s to ""
    }

    /** Sends a removed player or account away. Their next hello is refused. */
    fun kick(player: String) {
        for ((id, s) in sessions.entries.toList()) {
            if (s.player != player && s.who != player) continue
            s.cl?.let {
                it.dead.set(true)
                // Closing waits for a write that is stuck on a client that stopped reading: the world must not wait with it.
                Thread.ofVirtual().start { it.ws.close(1008, "banned") }
            }
            s.cl = null // whatever it still sends is ignored
            leave(id)
        }
    }

    /** Called when the socket is gone. clean means the client said goodbye. */
    fun detach(s: Session, cl: Client, clean: Boolean) {
        if (s.cl !== cl) return // already replaced by a newer connection
        s.cl = null
        s.gone = System.nanoTime()
        if (clean) leave(s.id)
    }

    private fun leave(id: String) {
        val gone = sessions.remove(id) ?: return
        budget?.peers?.decrementAndGet()
        budget?.freePeer(gone.who)
        for ((k, e) in ents.entries.toList()) {
            if (e.sess == id) remove(k)
            else if (e.owner == id) {
                e.owner = ""
                touch(k, e)
            }
        }
        broadcast(peerMsg("leave", id), "")
    }

    fun handle(s: Session, cl: Client, m: InMsg) {
        if (s.cl !== cl) return
        when (m.t) {
            "ping" -> {
                cl.push(Obj().s("t", "pong").f("c", m.c).n("now", nowMs()).bytes())
                return
            }
            "send" -> {
                if (s.role == "watch") return
                if ((m.data?.size ?: 0) > cfg.maxValue || m.type == "" || m.type.toByteArray().size > 64) return
                // Each client's own share first; only events beyond it draw on the world's shared pool.
                if (!s.allowEvent(cfg.eventRate) && !allowWorldEvent()) return
                val x = Obj().s("t", "ev").s("type", m.type)
                if (m.data != null && m.data.isNotEmpty()) x.raw("data", m.data)
                val b = x.s("from", s.id).bytes()
                if (m.to == "") broadcast(b, s.id) else sessions[m.to]?.cl?.push(b)
                return
            }
        }
        if (m.n <= s.ack) { // repeated after a reconnect: never apply twice
            s.results[m.n]?.let { cl.push(it) }
            return
        }
        s.ack = m.n
        s.dirty.add("") // empty key carries only the ack, see tick()
        var errCode: String
        if (!s.allow(cfg.rateMsgs)) errCode = "rate" else errCode = apply(s, m)
        if (errCode != "" || m.t == "claim" || m.t == "cas") {
            val r = Obj().s("t", "res").u("n", m.n).b("ok", errCode == "")
            if (errCode != "") r.s("err", errCode)
            ents[m.k]?.let { r.raw("cur", it.change(m.k).json()) }
            val b = r.bytes()
            s.results[m.n] = b
            s.results.keys.removeIf { it + 64u < m.n }
            cl.push(b)
        }
    }

    private fun apply(s: Session, m: InMsg): String {
        if (s.role == "watch") return "role"
        if (!keyRe.matches(m.k)) return "bad_key"
        val mine = "player/" + s.id
        if (m.k.startsWith("player/") && m.k != mine) return "reserved"
        var e = ents[m.k]
        if (m.t == "release") {
            if (e != null && e.owner == s.id && m.k != mine) {
                e.owner = ""
                touch(m.k, e)
            }
            return ""
        }
        // Checked before ownership: the client retries with the fresh value, and its function
        // often finds nothing left to do, for example when the thing exists already.
        if (m.t == "cas" && (e == null && m.ver != 0uL || e != null && m.ver != e.ver)) return "conflict"
        if (e != null && e.owner != "" && e.owner != s.id) return "owned"
        if (m.t == "del") {
            remove(m.k)
            return ""
        }
        val isNew = e == null
        if (isNew && ents.size >= cfg.maxEntities) return "full"
        if (e == null) {
            e = Entity("{}".toByteArray(), HashMap())
            if (m.k == mine) {
                e.owner = s.id
                e.sess = s.id
            }
        }
        when (m.t) {
            "claim" -> {
                if (!isNew && e.owner == s.id) return ""
                if (isNew && !store(m.k, e, null, e.value, s.who, e.sess == "")) return "quota"
                e.owner = s.id
            }
            "set", "cas" -> {
                var v = (if (m.t == "cas") m.value else m.p) ?: ByteArray(0)
                if (v.isEmpty()) return "bad_value"
                var obj = asObject(v)
                val old = e.fields
                if (m.t == "set" && obj != null && old != null) {
                    val merged = HashMap(old)
                    merged.putAll(obj)
                    obj = merged
                    v = Obj.sorted(merged)
                }
                if (v.size > cfg.maxValue) return "too_big"
                if (!store(m.k, e, if (isNew) null else e.value, v, s.who, e.sess == "" && m.life != "session")) return "quota"
                e.value = v
                e.fields = obj
                if (m.life == "session" && e.sess == "") {
                    e.sess = s.id
                    if (!isNew) unsaved = true // it has to disappear from disk
                }
            }
            else -> return "bad_message"
        }
        ents[m.k] = e
        touch(m.k, e)
        return ""
    }

    // ---- budget of a space ----

    /**
     * Books a new value for the space and for a player, and reports whether it fits both. An entity counts for whoever
     * made it or last made it bigger: what others only shrink or replace stays with its writer.
     */
    private fun store(k: String, e: Entity, old: ByteArray?, new: ByteArray, who: String, persistent: Boolean): Boolean {
        if (budget == null) return true
        val was = if (old == null) 0 else playerCost(k, old)
        val now = playerCost(k, new)
        val payer = if (old == null || now > was) who else e.by
        val world = if (persistent && !charged) WORLD_COST else 0
        val more = now - (if (payer == e.by) was else 0)
        if (!budget.book(payer, more)) return false
        if (!budget.book(who, world)) {
            budget.book(payer, -more)
            return false
        }
        if (!charge(cost(k, new) - (if (old == null) 0 else cost(k, old)), persistent)) {
            budget.book(payer, -more)
            budget.book(who, -world)
            return false
        }
        if (payer != e.by) budget.book(e.by, -was)
        e.by = payer
        if (world > 0) madeBy = who
        return true
    }

    /** Books a change of size and reports whether it fits. Shrinking always does. */
    private fun charge(delta0: Long, persistent: Boolean): Boolean {
        if (budget == null) return true
        var delta = delta0
        val first = persistent && !charged
        if (first) delta += WORLD_COST
        val n = budget.bytes.addAndGet(delta)
        if (delta > 0 && n > budget.maxBytes) {
            budget.bytes.addAndGet(-delta)
            return false
        }
        size += delta
        charged = charged || first
        return true
    }

    // ---- persistence: one JSON file per topic, replaced atomically ----

    private fun path(): Path = Path.of(dir, "$hash.json")

    fun load() {
        if (cfg.data == "") return
        val b = try {
            Files.readAllBytes(path())
        } catch (e: NoSuchFileException) {
            return
        }
        if (!Json.valid(b)) throw IOException("invalid JSON in ${path()}")
        val f = Json.fields(b, listOf("v", "seq", "ents", "by", "madeBy"), what = "a saved world")
        Json.long(f["v"], "v")
        seq = Json.ulong(f["seq"], "seq") ?: 0u
        val list = f["ents"]?.takeIf { Json.kind(it) != 'n' }?.let {
            if (Json.kind(it) != '{') throw JsonError("json: cannot unmarshal ${Json.kind(it)} into ents")
            Json.members(it)
        } ?: emptyList()
        for ((k, v) in list) {
            ents[k] = Entity(v, asObject(v), ver = seq, at = nowMs())
            size += cost(k, v)
        }
        for ((who, keys) in writers(f["by"])) for (k in keys) ents[k]?.by = who
        madeBy = Json.str(f["madeBy"], "madeBy") ?: ""
        size += WORLD_COST
        charged = true
    }

    private fun snapshot(): ByteArray {
        val saved = HashMap<String, ByteArray>()
        for ((k, e) in ents) if (e.sess == "") saved[k] = e.value
        val x = Obj().n("v", 1).u("seq", seq).raw("ents", Obj.sorted(saved))
        if (budget != null) {
            val by = saved.keys.groupBy { ents.getValue(it).by }.filterKeys { it != "" }
            x.raw("by", Obj.sorted(by.mapValues { strings(it.value) })).s("madeBy", madeBy)
        }
        return x.bytes()
    }

    /** Takes the result of a finished write. Only a write that worked counts as saved. */
    private fun saved(err: Throwable?) {
        saving = null
        if (err == null) {
            if (failed) logf("topic %.8s: saved again", hash)
            failed = false
            return
        }
        logf("topic %.8s: SAVE FAILED, world is only in memory: %s", hash, describe(err))
        unsaved = true
        failed = true
        nextSave = System.nanoTime() + cfg.save
    }

    private fun saveAsync() {
        if (saving != null) return // previous write still running, try next tick
        unsaved = false
        if (cfg.data == "") return
        val b = snapshot()
        val p = path()
        val f = CompletableFuture<Throwable?>()
        saving = f
        Thread.ofVirtual().start { f.complete(runCatching { writeFile(p, b) }.exceptionOrNull()) }
    }

    /** Returns when everything is written, or with unsaved still set if that failed. */
    private fun saveNow() {
        saving?.let { saved(it.get()) }
        if (discard) unsaved = false
        if (!unsaved) return
        unsaved = false
        if (cfg.data != "") saved(runCatching { writeFile(path(), snapshot()) }.exceptionOrNull())
    }
}

/** Who wrote which entities, as a saved world of a space holds it: {"who": ["key", ...]}. */
fun writers(raw: ByteArray?): List<Pair<String, List<String>>> =
    if (raw == null || Json.kind(raw) != '{') emptyList()
    else Json.members(raw).map { (who, keys) -> who to Json.elements(keys).map { Json.str(it, "by") ?: "" } }

/** An error as one line, like Go prints its errors. */
fun describe(e: Throwable): String = when (e) {
    is java.nio.file.AccessDeniedException -> "open ${e.file}: permission denied"
    is NoSuchFileException -> "open ${e.file}: no such file or directory"
    else -> e.message ?: e.toString()
}

/** Replaces a file atomically. */
fun writeFile(path: Path, b: ByteArray) {
    val tmp = Files.createTempFile(path.parent, ".tmp-", "")
    try {
        java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE).use { ch ->
            val buf = java.nio.ByteBuffer.wrap(b)
            while (buf.hasRemaining()) ch.write(buf)
            ch.force(true)
        }
        try {
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(tmp)
    }
}

// ---- the hub: all topics and spaces ----

class Hub(val cfg: Config) {
    val mu = ReentrantLock()
    val topics = HashMap<String, Topic>()
    val spaces = LinkedHashMap<String, Space>() // by id
    lateinit var serverKey: ServerKey
    val spacesStore = SpacesStore(spacesFile())
    var spacesDue = false // a save by saveSpacesSoon is waiting, guarded by mu
    private var closed = false // stopping
    val conns = AtomicLong()
    val lost = AtomicLong() // worlds that could not be written before the server stopped
    private val perAddress = java.util.concurrent.ConcurrentHashMap<String, Int>() // open connections by addressKey

    /** Counts a connection from an address, unless it has --ip-conns already. */
    fun takeSlot(from: String): Boolean {
        var ok = false
        perAddress.compute(from) { _, n ->
            ok = (n ?: 0) < cfg.ipConns
            if (ok) (n ?: 0) + 1 else n
        }
        return ok
    }

    fun freeSlot(from: String) {
        perAddress.computeIfPresent(from) { _, n -> if (n <= 1) null else n - 1 }
    }

    class Got(val topic: Topic?, val code: String = "", val msg: String = "", val role: String = "play", val who: String = "")

    private fun refusal(code: String, msg: String) = Got(null, code, msg)

    /** Returns the running topic and holds a reference until release. */
    fun get(name: String, ticket: String = "", player: String = "", origin: String = "", host: String = "", from: String = ""): Got {
        val hash = topicHash(name)
        val proof = if (cfg.closed && ticket != "") checkSignature(name, ticket) else null // slow, so not under mu
        mu.withLock {
            if (closed) return refusal("shutting_down", "the server is stopping")
            var c: Budget? = null
            var dir = cfg.data
            var role = "play"
            var who = player
            var bans: Set<String> = emptySet()
            if (cfg.closed) {
                val sp = spaceOf(name)
                if (sp != null) {
                    val a = try {
                        admit(sp, name, ticket, proof, player, origin, host)
                    } catch (e: BadTicket) {
                        if (e.code != "no_ticket") audit(sp, "join_refused", "code" to e.code, "topic" to name, "player" to player, "from" to from)
                        return refusal(e.code, e.message!!)
                    }
                    c = a.budget
                    dir = a.dir
                    role = a.role
                    who = a.who
                    bans = sp.bans
                } else return refusal("unknown_topic", "no space owns this topic")
            }
            var t = topics[hash]
            if (t == null) {
                if (topics.size >= cfg.maxTopics) return refusal("server_full", "too many worlds are open now")
                t = Topic(this, hash, dir, c, bans)
                try {
                    t.load()
                } catch (e: Exception) {
                    logf("topic %.8s: cannot load saved world: %s", hash, describe(e))
                    return refusal("storage", "the saved world cannot be read")
                }
                if (c != null) { // from now on the topic counts for itself
                    c.bytes.addAndGet(t.size - (c.worlds[hash] ?: 0L))
                    c.worlds.remove(hash)
                }
                topics[hash] = t
                Thread.ofVirtual().name("topic-" + hash.take(8)).start(t::run)
            }
            t.refs++
            return Got(t, role = role, who = who)
        }
    }

    fun release(t: Topic) = mu.withLock { t.refs-- }

    fun shutdown() {
        val open = mu.withLock {
            closed = true
            topics.values.toList()
        }
        for (t in open) {
            val f = { t.closeAll() }
            if (!t.inbox.offer(f)) Thread.ofVirtual().start { t.inbox.put(f) }
        }
        for (t in open) t.done.await()
        flushSpaces()
    }
}

fun logf(format: String, vararg args: Any?) {
    val line = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss")) + " " + format.format(*args)
    synchronized(System.err) {
        System.err.println(line)
        System.err.flush()
    }
}
