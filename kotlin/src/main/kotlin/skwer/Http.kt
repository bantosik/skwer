package skwer

// A small HTTP/1.1 server: keep-alive, Content-Length and chunked bodies, and a socket that the
// WebSocket endpoint can take over. Routing and file serving behave like the Go standard library
// that the first server used: unclean paths redirect, a wrong method gets 405, folders list.

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import java.net.URLDecoder
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val MAX_HEADER_BYTES = (1 shl 20) + 4096
private const val MAX_DRAIN = 256L shl 10

class BadRequest(val status: Int, msg: String) : IOException(msg)

class Request(
    val method: String,
    val path: String,
    val query: String?,
    val headers: List<Pair<String, String>>,
    val host: String,
    private val conn: Conn,
    private val chunked: Boolean,
    private var remaining: Long, // body bytes not read yet; -1 means read chunks until the last
    val closeAfter: Boolean,
) {
    var params: Map<String, String> = emptyMap()
    var responded = false
        private set
    val input: BufferedInputStream get() = conn.inp
    private var continued = false

    /** The address at the other end of the socket: a proxy, if there is one. */
    val peer: java.net.InetAddress get() = conn.sock.inetAddress

    fun header(name: String) = headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
    fun values(name: String) = headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }

    fun hijack(): Socket {
        conn.hijacked = true
        responded = true
        return conn.sock
    }

    /** The body, or null if it is longer than limit. */
    fun body(limit: Int): ByteArray? {
        if (!continued && header("Expect")?.equals("100-continue", ignoreCase = true) == true && !(remaining == 0L && !chunked)) {
            conn.out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
            conn.out.flush()
        }
        continued = true
        return withDeadline(conn.sock) {
            val o = ByteArrayOutputStream()
            while (true) {
                val b = readSome(limit + 1 - o.size()) ?: break
                o.write(b)
                if (o.size() > limit) return@withDeadline null
            }
            o.toByteArray()
        }
    }

    private var chunkLeft = 0L
    private var lastChunk = false

    private fun readSome(max: Int): ByteArray? {
        if (max <= 0) return null
        if (!chunked) {
            if (remaining <= 0) return null
            val b = ByteArray(minOf(remaining, max.toLong(), 8192).toInt())
            val n = conn.inp.read(b)
            if (n < 0) throw EOFException("unexpected EOF in body")
            remaining -= n
            return b.copyOf(n)
        }
        if (lastChunk) return null
        if (chunkLeft == 0L) {
            val line = conn.readLine(4096) ?: throw EOFException("unexpected EOF in body")
            chunkLeft = line.substringBefore(';').trim().toLongOrNull(16)?.takeIf { it >= 0 } ?: throw BadRequest(400, "bad chunk size")
            if (chunkLeft == 0L) {
                while ((conn.readLine(4096) ?: "").isNotEmpty()) Unit // trailers
                lastChunk = true
                return null
            }
        }
        val b = ByteArray(minOf(chunkLeft, max.toLong(), 8192).toInt())
        val n = conn.inp.read(b)
        if (n < 0) throw EOFException("unexpected EOF in body")
        chunkLeft -= n
        if (chunkLeft == 0L && conn.readLine(16) != "") throw BadRequest(400, "bad chunk end")
        return b.copyOf(n)
    }

    /** Reads what the handler left of the body, so the next request can follow. False if too much is left. */
    fun finishBody(): Boolean = withDeadline(conn.sock) { drain() }

    private fun drain(): Boolean {
        if (!chunked && remaining > MAX_DRAIN) return false
        var n = 0L
        while (true) {
            val b = readSome(8192) ?: return true
            n += b.size
            if (n > MAX_DRAIN) return false
        }
    }

    fun respond(status: Int, headers: List<Pair<String, String>>, body: ByteArray) {
        check(!responded)
        responded = true
        val sb = StringBuilder("HTTP/1.1 ").append(status).append(' ').append(reasons[status] ?: "Status").append("\r\n")
        val all = headers.toMutableList()
        all.add("Date" to httpDate.format(ZonedDateTime.now(ZoneOffset.UTC)))
        if (status != 204 && status != 304 && status >= 200) all.add("Content-Length" to body.size.toString())
        if (closeAfter) all.add("Connection" to "close")
        for ((k, v) in all.sortedBy { it.first }) {
            // A line break in a value would end the header and let whoever chose the value write the rest of the answer.
            require(k.none { it < ' ' || it == '\u007f' } && v.none { it < ' ' && it != '\t' || it == '\u007f' }) { "control character in header $k" }
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        conn.out.write(sb.toString().toByteArray())
        if (method != "HEAD" && status != 204 && status != 304) conn.out.write(body)
        conn.out.flush()
    }

    fun send(status: Int, contentType: String, body: ByteArray, vararg extra: Pair<String, String>) =
        respond(status, listOf("Content-Type" to contentType) + extra, body)

    /** A plain text error, as Go's http.Error writes it. */
    fun error(status: Int, msg: String, vararg extra: Pair<String, String>) =
        send(status, "text/plain; charset=utf-8", (msg + "\n").toByteArray(), "X-Content-Type-Options" to "nosniff", *extra)

    /** The router's redirect to the clean path or to a folder: temporary, as in Go's ServeMux. */
    fun redirect(to: String) {
        val loc = location(to)
        if (method == "GET" || method == "HEAD")
            send(307, "text/html; charset=utf-8", "<a href=\"${htmlEscape(loc)}\">Temporary Redirect</a>.\n\n".toByteArray(), "Location" to loc)
        else respond(307, listOf("Location" to loc), ByteArray(0))
    }

    /** A Location for a path as decoded from the request: encoded again, so it is a URL and holds no control characters. */
    fun location(path: String) = escapePath(path) + if (query != null) "?$query" else ""

    companion object {
        val httpDate: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        val reasons = mapOf(
            101 to "Switching Protocols", 200 to "OK", 201 to "Created", 204 to "No Content", 301 to "Moved Permanently",
            304 to "Not Modified", 307 to "Temporary Redirect", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found",
            405 to "Method Not Allowed", 413 to "Request Entity Too Large", 426 to "Upgrade Required",
            431 to "Request Header Fields Too Large", 500 to "Internal Server Error", 501 to "Not Implemented",
            505 to "HTTP Version Not Supported",
        )
    }
}

private val pathSafe = BooleanArray(128).also { ok ->
    for (c in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~/!$&'()*+,;=:@") ok[c.code] = true
}

/** Percent-encodes a decoded path, as Go's URL.EscapedPath does: every byte but the plain ones. */
fun escapePath(p: String): String {
    val sb = StringBuilder()
    for (b in p.toByteArray()) {
        val c = b.toInt() and 0xff
        if (c < 128 && pathSafe[c]) sb.append(c.toChar()) else sb.append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 15])
    }
    return sb.toString()
}

fun htmlEscape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&#34;").replace("'", "&#39;")

class Conn(val sock: Socket) {
    val inp = BufferedInputStream(sock.getInputStream(), 8192)
    val out = BufferedOutputStream(sock.getOutputStream(), 8192)
    var hijacked = false
    var headerBytes = 0

    /** One line without its CRLF, or null at the end of the stream before anything was read. */
    fun readLine(max: Int): String? {
        val o = ByteArrayOutputStream()
        while (true) {
            val c = inp.read()
            if (c < 0) {
                if (o.size() == 0) return null
                throw EOFException("unexpected EOF")
            }
            if (c == '\n'.code) break
            o.write(c)
            if (o.size() > max) throw BadRequest(431, "Request Header Fields Too Large")
        }
        val b = o.toByteArray()
        val n = if (b.isNotEmpty() && b.last() == '\r'.code.toByte()) b.size - 1 else b.size
        return String(b, 0, n, Charsets.ISO_8859_1)
    }

    fun readHeaderLine(): String? {
        val l = readLine(MAX_HEADER_BYTES - headerBytes) ?: return null
        headerBytes += l.length + 2
        return l
    }
}

private val tokenRe = Regex("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+")

/** Reads the next request head, or returns null when the client closed between requests. */
fun readRequest(conn: Conn): Request? {
    conn.headerBytes = 0
    val first = conn.readHeaderLine() ?: return null
    val parts = first.split(' ')
    if (parts.size != 3) throw BadRequest(400, "malformed HTTP request")
    val (method, target, proto) = parts
    if (!tokenRe.matches(method)) throw BadRequest(400, "invalid method")
    if (target.any { it <= ' ' || it == '\u007f' }) throw BadRequest(400, "invalid request URI")
    if (proto != "HTTP/1.1" && proto != "HTTP/1.0") throw BadRequest(505, "unsupported protocol version")
    val headers = ArrayList<Pair<String, String>>()
    while (true) {
        val l = conn.readHeaderLine() ?: throw EOFException("unexpected EOF")
        if (l.isEmpty()) break
        val i = l.indexOf(':')
        if (i <= 0 || !tokenRe.matches(l.substring(0, i))) throw BadRequest(400, "malformed MIME header line")
        headers.add(l.substring(0, i) to l.substring(i + 1).trim())
    }
    fun get(n: String) = headers.filter { it.first.equals(n, ignoreCase = true) }.map { it.second }
    var rawPath = target
    var host = get("Host").firstOrNull()
    if (target.startsWith("http://") || target.startsWith("https://")) {
        val rest = target.substringAfter("://")
        host = rest.substringBefore('/')
        rawPath = "/" + rest.substringAfter('/', "")
    }
    if (!rawPath.startsWith("/")) throw BadRequest(400, "invalid request URI")
    if (proto == "HTTP/1.1" && host == null) throw BadRequest(400, "missing required Host header")
    val query = if ('?' in rawPath) rawPath.substringAfter('?') else null
    rawPath = rawPath.substringBefore('?')
    val path = try {
        URLDecoder.decode(rawPath.replace("+", "%2B"), Charsets.UTF_8)
    } catch (e: IllegalArgumentException) {
        throw BadRequest(400, "invalid URL escape")
    }
    val te = get("Transfer-Encoding")
    val chunked = te.isNotEmpty()
    if (chunked && !(te.size == 1 && te[0].equals("chunked", ignoreCase = true))) throw BadRequest(501, "unsupported transfer encoding")
    val lengths = get("Content-Length").distinct()
    if (lengths.size > 1) throw BadRequest(400, "conflicting Content-Length")
    val length = if (chunked || lengths.isEmpty()) 0L else lengths[0].takeIf { s -> s.isNotEmpty() && s.all { it in '0'..'9' } }?.toLongOrNull()
        ?: throw BadRequest(400, "bad Content-Length")
    val conn1 = get("Connection").flatMap { it.split(',') }.map { it.trim().lowercase() }
    val close = if (proto == "HTTP/1.0") "keep-alive" !in conn1 else "close" in conn1
    return Request(method, path, query, headers, host ?: "", conn, chunked, length, close)
}

/** Serves one connection until it closes, is hijacked, or a request goes wrong. */
fun serveConn(sock: Socket, handler: (Request) -> Unit) {
    val conn = Conn(sock)
    try {
        while (true) {
            // The wait for a request and its whole head take at most 10 s together, however slowly the bytes come.
            val r = try {
                withDeadline(sock) { readRequest(conn) } ?: return
            } catch (e: BadRequest) {
                val msg = (e.message ?: "Bad Request")
                conn.out.write("HTTP/1.1 ${e.status} ${Request.reasons[e.status] ?: "Bad Request"}\r\nContent-Type: text/plain; charset=utf-8\r\nConnection: close\r\n\r\n${e.status} $msg".toByteArray())
                conn.out.flush()
                return
            }
            handler(r)
            if (conn.hijacked) return
            if (!r.responded) r.respond(200, emptyList(), ByteArray(0))
            if (r.closeAfter || !r.finishBody()) return
        }
    } catch (e: IOException) {
        // the client went away or sent something broken
    } finally {
        runCatching { sock.close() }
    }
}

// ---- routing, like Go's ServeMux with method patterns ----

class Route(val method: String?, val pattern: String, val handler: (Request) -> Unit) {
    val prefix = pattern.endsWith("/") && pattern != "/"
    val segments = pattern.trim('/').split('/').filter { it.isNotEmpty() }

    /** Wildcard values if the path matches, else null. */
    fun match(path: String): Map<String, String>? {
        if (pattern == "/") return if (path == "/") emptyMap() else null
        if (prefix) return if (path.startsWith(pattern)) emptyMap() else null
        val got = path.removePrefix("/").split('/')
        if (got.size != segments.size) return null
        val params = HashMap<String, String>()
        for ((p, g) in segments.zip(got)) {
            if (p.startsWith("{")) {
                if (g.isEmpty()) return null
                params[p.trim('{', '}')] = g
            } else if (p != g) return null
        }
        return params
    }

    fun allows(m: String) = method == null || method == m || method == "GET" && m == "HEAD"
    val rank get() = if (prefix) 2 else if (segments.any { it.startsWith("{") }) 1 else 0
}

class Router {
    private val routes = ArrayList<Route>()

    fun handle(spec: String, h: (Request) -> Unit) {
        val parts = spec.split(' ', limit = 2)
        if (parts.size == 2) routes.add(Route(parts[0], parts[1], h)) else routes.add(Route(null, parts[0], h))
    }

    fun serve(r: Request) {
        val clean = cleanPath(r.path)
        if (clean != r.path) return r.redirect(clean)
        val matching = routes.mapNotNull { rt -> rt.match(r.path)?.let { rt to it } }.sortedBy { it.first.rank }
        if (matching.isEmpty()) {
            if (!r.path.endsWith("/") && routes.any { it.prefix && it.pattern == r.path + "/" }) return r.redirect(r.path + "/")
            return r.error(404, "404 page not found")
        }
        val best = matching.firstOrNull { it.first.allows(r.method) }
        if (best == null) {
            val allow = matching.flatMap { listOfNotNull(it.first.method, if (it.first.method == "GET") "HEAD" else null) }.distinct().sorted()
            return r.error(405, "Method Not Allowed", "Allow" to allow.joinToString(", "))
        }
        r.params = best.second
        best.first.handler(r)
    }
}

/** Like Go's path.Clean, keeping a trailing slash. */
fun cleanPath(p: String): String {
    if (p.isEmpty()) return "/"
    val out = ArrayList<String>()
    for (s in p.split('/')) when (s) {
        "", "." -> {}
        ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
        else -> out.add(s)
    }
    var c = "/" + out.joinToString("/")
    if (p.endsWith("/") && c != "/") c += "/"
    return c
}

// ---- files built into the jar, like the first server's embedded files ----

object Static {
    private val files: Map<String, ByteArray> by lazy { load() }
    private val dirs: Set<String> by lazy {
        files.keys.flatMap { f -> f.split('/').dropLast(1).runningReduce { a, b -> "$a/$b" } }.toSet()
    }

    fun read(path: String): ByteArray? = files[path]
    fun isDir(path: String) = path in dirs

    fun list(dir: String): List<String> {
        val pre = "$dir/"
        return (files.keys + dirs).filter { it.startsWith(pre) && '/' !in it.removePrefix(pre) }
            .map { it.removePrefix(pre) + if (it in dirs) "/" else "" }.sorted()
    }

    private fun load(): Map<String, ByteArray> {
        val out = HashMap<String, ByteArray>()
        val src = java.io.File(Static::class.java.protectionDomain.codeSource.location.toURI())
        if (src.isDirectory) {
            val base = src.resolve("static")
            base.walkTopDown().filter { it.isFile }.forEach { out[it.relativeTo(base).invariantSeparatorsPath] = it.readBytes() }
        } else java.util.zip.ZipFile(src).use { z ->
            for (e in z.entries()) if (!e.isDirectory && e.name.startsWith("static/")) out[e.name.removePrefix("static/")] = z.getInputStream(e).readBytes()
        }
        return out
    }

    private val types = mapOf(
        "css" to "text/css; charset=utf-8", "gif" to "image/gif", "htm" to "text/html; charset=utf-8", "html" to "text/html; charset=utf-8",
        "jpeg" to "image/jpeg", "jpg" to "image/jpeg", "js" to "text/javascript; charset=utf-8", "json" to "application/json",
        "mjs" to "text/javascript; charset=utf-8", "pdf" to "application/pdf", "png" to "image/png", "svg" to "image/svg+xml",
        "wasm" to "application/wasm", "webp" to "image/webp", "xml" to "text/xml; charset=utf-8", "txt" to "text/plain; charset=utf-8",
        "md" to "text/markdown; charset=utf-8", "ts" to "text/plain; charset=utf-8", "glb" to "model/gltf-binary", "gltf" to "model/gltf+json",
    )

    fun type(name: String, body: ByteArray): String = types[name.substringAfterLast('.', "").lowercase()]
        ?: if (validUtf8(body.copyOf(minOf(body.size, 512))) && body.none { it < 9 }) "text/plain; charset=utf-8" else "application/octet-stream"

    /** Serves dir/rest like Go's http.FileServer: folders redirect to a slash and list, index.html is shown for a folder. */
    fun serveTree(r: Request, dir: String, rest: String) {
        val name = cleanPath("/$rest").trimEnd('/').let { if (it.isEmpty()) dir else dir + it }
        val asDir = isDir(name) || name == dir
        if (!asDir && read(name) == null) return r.error(404, "404 page not found")
        val base = rest.trimEnd('/').substringAfterLast('/')
        if (asDir && rest.isNotEmpty() && !rest.endsWith("/")) return localRedirect(r, "$base/")
        if (!asDir && rest.endsWith("/")) return localRedirect(r, "../$base")
        if (asDir) {
            read("$name/index.html")?.let { return r.send(200, "text/html; charset=utf-8", it, "Cache-Control" to "no-cache") }
            val sb = StringBuilder("<!doctype html>\n<meta name=\"viewport\" content=\"width=device-width\">\n<pre>\n")
            for (f in list(name)) sb.append("<a href=\"").append(htmlEscape(f)).append("\">").append(htmlEscape(f)).append("</a>\n")
            sb.append("</pre>\n")
            return r.send(200, "text/html; charset=utf-8", sb.toString().toByteArray(), "Cache-Control" to "no-cache")
        }
        val b = read(name)!!
        r.send(200, type(name, b), b, "Cache-Control" to "no-cache")
    }

    private fun localRedirect(r: Request, to: String) {
        r.respond(301, listOf("Location" to r.location(to), "Cache-Control" to "no-cache"), ByteArray(0))
    }
}
