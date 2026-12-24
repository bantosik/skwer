// Skwer: shared worlds for browser games. One process, one WebSocket per client.
package skwer

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.withLock
import kotlin.system.exitProcess

const val VERSION = "0.2.0"

val topicRe = Regex("[A-Za-z0-9._/-]{1,128}")

fun shortHash(b: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(b).copyOf(12))

/** Unpadded base64url, as strict as Go's RawURLEncoding: no padding characters. */
private fun rawUrl(s: String): ByteArray? = if ('=' in s) null else runCatching { Base64.getUrlDecoder().decode(s) }.getOrNull()

// The fixed start of an X.509 Ed25519 public key; the raw 32 bytes follow.
private val ed25519Prefix = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

fun ed25519Verify(pub: ByteArray, msg: ByteArray, sig: ByteArray): Boolean = try {
    val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(ed25519Prefix + pub))
    Signature.getInstance("Ed25519").run {
        initVerify(key)
        update(msg)
        verify(sig)
    }
} catch (e: Exception) {
    false
}

/** Checks the proof in hello and returns the durable player id, or an empty id and the reason. */
fun identify(m: InMsg, nonce: String, host: String): Pair<String, String> {
    if (m.pub == "") {
        val n = m.guest.toByteArray().size
        if (n < 16 || n > 128) return "" to "hello needs pub+sig, or guest with at least 16 characters"
        return "g_" + shortHash(m.guest.toByteArray()) to ""
    }
    if (!m.host.equals(host, ignoreCase = true)) return "" to "client signed host ${goQuote(m.host)} but this server is ${goQuote(host)}; behind a proxy set --host"
    val pub = rawUrl(m.pub)
    val sig = rawUrl(m.sig)
    val msg = "skwer-v1\n" + nonce + "\n" + m.host + "\n" + m.topic
    if (pub == null || sig == null || pub.size != 32 || !ed25519Verify(pub, msg.toByteArray(), sig)) return "" to "bad signature"
    return "p_" + shortHash(pub) to ""
}

/** A string in double quotes, as Go's %q writes it. */
fun goQuote(s: String) = String(java.io.ByteArrayOutputStream().also { Json.writeString(it, s) }.toByteArray())
    .replace("\\u003c", "<").replace("\\u003e", ">").replace("\\u0026", "&")

fun Hub.originOK(o: String): Boolean {
    if (cfg.origins == "*" || o == "") return true
    return cfg.origins.split(',').any { it.trim().equals(o, ignoreCase = true) }
}

fun Hub.serveWS(r: Request) {
    if (!originOK(r.header("Origin") ?: "")) return r.error(403, "origin not allowed, see --origins")
    val from = addressKey(clientAddress(r.peer, r.values("X-Forwarded-For"), cfg.proxyNets))
    val counted = takeSlot(from)
    try {
        val ws = wsAccept(r, (4 * cfg.maxValue + 4096).toInt(), 15_000) ?: return
        conns.incrementAndGet()
        try {
            if (!counted) { // told over the protocol, so the client knows why and when to try again
                ws.writeText(errMsg("address_full", "too many connections from your address"))
                ws.close(1008, "address_full")
            } else session(r, ws)
        } catch (e: IOException) {
            // the connection ended
        } finally {
            runCatching { ws.sock.close() }
            conns.decrementAndGet()
        }
    } finally {
        if (counted) freeSlot(from)
    }
}

private fun Hub.session(r: Request, ws: WsConn) {
    fun refuse(code: String, msg: String) {
        runCatching { ws.writeText(errMsg(code, msg)) }
        ws.close(1008, code)
    }
    val nonce = randHex(16)
    ws.writeText(Obj().s("nonce", nonce).s("t", "challenge").bytes())
    ws.idleMs = 10_000
    val raw = ws.read()
    ws.idleMs = 15_000
    val hello = runCatching { InMsg.parse(raw) }.getOrNull()
    if (hello == null || hello.t != "hello") return refuse("bad_message", "expected hello")
    if (hello.v != 1L) return refuse("version", "this server speaks protocol version 1")
    if (!topicRe.matches(hello.topic)) return refuse("bad_topic", "topic must be 1-128 characters from A-Z a-z 0-9 . _ / -")
    val host = cfg.host.ifEmpty { r.host }
    val (player, why) = identify(hello, nonce, host)
    if (why != "") return refuse("auth", why)
    val from = addressKey(clientAddress(r.peer, r.values("X-Forwarded-For"), cfg.proxyNets))
    val got = get(hello.topic, hello.ticket, player, r.header("Origin") ?: "", host, from)
    val t = got.topic ?: return refuse(got.code, got.msg)
    try {
        val cl = Client(ws)
        val writer = Thread.ofVirtual().start(cl::writer)
        try {
            joined(t, cl, player, got.who, got.role, hello, ws, ::refuse)
        } finally {
            writer.interrupt()
        }
    } finally {
        release(t)
    }
}

private fun joined(t: Topic, cl: Client, player: String, who: String, role: String, hello: InMsg, ws: WsConn, refuse: (String, String) -> Unit) {
    val joined = java.util.concurrent.CompletableFuture<Pair<Session?, String>>()
    t.inbox.put { joined.complete(t.attach(cl, player, hello.resume, hello.since, role, who)) }
    val (s, e) = joined.get()
    if (s == null) return refuse(e, when (e) {
        "banned" -> "you were removed from this space"
        "player_full" -> "you have too many connections open here, close another tab"
        else -> "cannot join this topic now"
    })
    var clean = false
    val rate = t.hub.cfg.rateMsgs
    try {
        while (true) {
            // Over the inbound ceiling: park this (virtual) thread briefly instead of reading, so the flood
            // backs up in the kernel and TCP slows the sender, rather than being read and parsed at full speed.
            var naps = 0
            while (s.overReadRate(rate)) {
                Thread.sleep(2)
                if (++naps > 8000) break // ~16 s; if they stop sending, the read deadline then applies as usual
            }
            val raw = ws.read()
            val m = try {
                InMsg.parse(raw)
            } catch (x: JsonError) {
                refuse("bad_message", "not valid JSON")
                break
            }
            t.inbox.put { t.handle(s, cl, m) }
        }
    } catch (x: CleanClose) {
        clean = true
    } catch (x: IOException) {
        // dropped
    }
    cl.drop()
    val done = CountDownLatch(1)
    t.inbox.put { t.detach(s, cl, clean); done.countDown() }
    done.await()
}

private fun static(path: String, ctype: String): (Request) -> Unit = { r ->
    val b = Static.read(path)
    if (b == null) r.error(404, "404 page not found")
    else r.send(200, ctype, b, "Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-cache")
}

fun Hub.router(): Router {
    val mux = Router()
    mux.handle("/ws") { serveWS(it) }
    mux.handle("GET /", static("docs/index.html", "text/html; charset=utf-8"))
    mux.handle("GET /skwer.js", static("client/dist/skwer.js", "text/javascript; charset=utf-8"))
    mux.handle("GET /skwer.d.ts", static("client/dist/skwer.d.ts", "text/plain; charset=utf-8"))
    mux.handle("GET /llms.txt", static("docs/llms.txt", "text/plain; charset=utf-8"))
    mux.handle("GET /docs/{name}") { r -> static("docs/" + r.params.getValue("name"), "text/plain; charset=utf-8")(r) }
    mux.handle("GET /examples/") { r ->
        val p = r.path.removePrefix("/")
        if (p.endsWith("/index.html")) static(p, "text/html; charset=utf-8")(r) // the file server would redirect
        else Static.serveTree(r, "examples", r.path.removePrefix("/examples/"))
    }
    mux.handle("GET /health") { r ->
        val n = mu.withLock { topics.size }
        // sorted keys, as the first server wrote this map; a start screen asks whether the server is closed
        r.send(200, "application/json", Obj().n("clients", conns.get()).b("closed", cfg.closed).b("ok", true)
            .b("saves", cfg.data != "").n("topics", n.toLong()).s("version", VERSION).bytes(), "Access-Control-Allow-Origin" to "*")
    }
    if (cfg.closed) {
        adminRoutes(mux)
        ticketRoutes(mux)
    } else noTicketRoutes(mux)
    return mux
}

private fun listen(addr: String): ServerSocket {
    val i = addr.lastIndexOf(':')
    if (i < 0) throw IOException("listen tcp $addr: address $addr: missing port in address")
    val host = addr.substring(0, i).removePrefix("[").removeSuffix("]")
    val port = addr.substring(i + 1).toIntOrNull()?.takeIf { it in 0..65535 } ?: throw IOException("listen tcp $addr: invalid port")
    val s = ServerSocket()
    s.reuseAddress = true
    s.bind(if (host == "") InetSocketAddress(port) else InetSocketAddress(InetAddress.getByName(host), port), 1024)
    return s
}

private fun shown(s: ServerSocket): String {
    val a = s.inetAddress
    val h = when {
        a.isAnyLocalAddress -> "[::]"
        a is java.net.Inet6Address -> "[" + a.hostAddress.substringBefore('%') + "]"
        else -> a.hostAddress
    }
    return "$h:${s.localPort}"
}

fun serve(args: List<String>): Int {
    val cfg = try {
        loadConfig(args)
    } catch (e: HelpAsked) {
        return 0
    }
    if (cfg.data != "") mkdirs(cfg.data)
    val h = Hub(cfg)
    try {
        h.loadSpaces()
        h.serverKey = h.loadServerKey()
    } catch (e: ConfigError) {
        throw e
    } catch (e: Exception) {
        throw ConfigError("cannot load spaces: " + describe(e))
    }
    val ln = listen(cfg.addr)
    val mux = h.router()
    logf("skwer %s listening on %s", VERSION, shown(ln))
    val stopped = CountDownLatch(1)
    val stop = {
        Thread.ofPlatform().start {
            h.shutdown()
            runCatching { ln.close() }
            stopped.countDown()
        }
        Unit
    }
    var stopping = false
    for (sig in listOf("INT", "TERM")) sun.misc.Signal.handle(sun.misc.Signal(sig)) {
        synchronized(stopped) {
            if (!stopping) {
                stopping = true
                stop()
            }
        }
    }
    try {
        while (true) {
            val sock = ln.accept()
            Thread.ofVirtual().start { serveConn(sock) { mux.serve(it) } }
        }
    } catch (e: SocketException) {
        if (stopped.count > 0 && !ln.isClosed) throw e
    }
    stopped.await()
    val n = h.lost.get()
    if (n > 0) throw ConfigError("stopped, but the last changes of $n worlds could not be saved")
    logf("all worlds saved, bye")
    return 0
}

fun main(args: Array<String>) {
    when (args.firstOrNull() ?: "") {
        "serve" -> {
            val code = try {
                serve(args.drop(1))
            } catch (e: Exception) {
                logf("%s", if (e is ConfigError) e.message else describe(e))
                1
            }
            System.out.flush()
            exitProcess(code)
        }
        "config-docs" -> print(configTable())
        "version" -> println(VERSION)
        "keys" -> printKeys()
        else -> {
            System.err.println("usage: skwer serve [flags]   (skwer serve -h lists them)\n       skwer version\n       skwer keys    (a key pair for signing tickets)")
            exitProcess(2)
        }
    }
}
