package skwer

// Minimal RFC 6455 server side: text messages, fragmentation, ping/pong, close.
// No extensions (no compression). Everything else in the server only uses WsConn.

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

const val OP_CONT = 0x0
const val OP_TEXT = 0x1
const val OP_BINARY = 0x2
const val OP_CLOSE = 0x8
const val OP_PING = 0x9
const val OP_PONG = 0xA

/** The peer said goodbye with a close frame (tab closed, reload, leave()). */
class CleanClose : IOException("closed by peer")

/** Java sockets have no write deadline, so a write that takes too long closes the socket. */
private val watchdog = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "write-deadline").apply { isDaemon = true } }.apply {
    removeOnCancelPolicy = true
}

/**
 * Runs f, closing the socket if it takes longer than ms in total. A timeout on each read is not enough: a client that
 * sends one byte now and then would never reach it, and could keep a connection open for ever. Writes get 10 seconds.
 */
fun <T> withDeadline(sock: Socket, ms: Long = 10_000, f: () -> T): T {
    val t = watchdog.schedule({ runCatching { sock.close() } }, ms, TimeUnit.MILLISECONDS)
    try {
        return f()
    } finally {
        t.cancel(false)
    }
}

class WsConn(val sock: Socket, inp: InputStream, private val max: Int, @Volatile var idleMs: Int) {
    private val inp = DataInputStream(inp)
    private val out = sock.getOutputStream()
    private val wlock = ReentrantLock()
    private var closing = false

    fun write(op: Int, p: ByteArray) {
        wlock.withLock {
            if (closing) throw IOException("use of closed network connection")
            if (op == OP_CLOSE) closing = true
            val n = p.size
            val head = when {
                n < 126 -> 2
                n < 1 shl 16 -> 4
                else -> 10
            }
            val buf = ByteBuffer.allocate(head + n)
            buf.put((0x80 or op).toByte())
            when (head) {
                2 -> buf.put(n.toByte())
                4 -> buf.put(126.toByte()).putShort(n.toShort())
                else -> buf.put(127.toByte()).putLong(n.toLong())
            }
            buf.put(p)
            withDeadline(sock) {
                out.write(buf.array())
                out.flush()
            }
        }
    }

    fun writeText(p: ByteArray) = write(OP_TEXT, p)
    fun ping() = write(OP_PING, ByteArray(0))

    fun close(code: Int, reason: String) {
        val r = reason.toByteArray()
        runCatching { write(OP_CLOSE, ByteBuffer.allocate(2 + r.size).putShort(code.toShort()).put(r).array()) }
        runCatching { sock.close() }
    }

    private fun fail(code: Int, reason: String): Nothing {
        close(code, reason)
        throw IOException(reason)
    }

    /** Reads one frame and unmasks it. already is the size of the message so far, for the size limit. */
    private fun readFrame(already: Int): Triple<Int, Boolean, ByteArray> {
        val h0 = inp.readUnsignedByte()
        val h1 = inp.readUnsignedByte()
        val fin = h0 and 0x80 != 0
        val op = h0 and 0x0f
        var n = (h1 and 0x7f).toLong()
        if (h0 and 0x70 != 0 || h1 and 0x80 == 0) fail(1002, "protocol error")
        if (op >= OP_CLOSE && (!fin || n > 125)) fail(1002, "bad control frame")
        when (n) {
            126L -> n = inp.readUnsignedShort().toLong()
            127L -> n = inp.readLong()
        }
        // a length of 2^63 or more reads as negative
        if (n < 0 || n > max || already + n > max) fail(1009, "message too big")
        val mask = ByteArray(4).also { inp.readFully(it) }
        val p = ByteArray(n.toInt()).also { inp.readFully(it) }
        for (i in p.indices) p[i] = (p[i].toInt() xor mask[i and 3].toInt()).toByte()
        return Triple(op, fin, p)
    }

    /** Returns the next whole text message. Control frames are answered here. */
    fun read(): ByteArray {
        var msg = ByteArray(0)
        var started = false
        while (true) {
            // Each frame, including the wait for it, has to arrive within idleMs, as the first server's read deadline.
            val (op, fin, p) = withDeadline(sock, idleMs.toLong()) { readFrame(msg.size) }
            when (op) {
                OP_PING -> { write(OP_PONG, p); continue }
                OP_PONG -> continue
                OP_CLOSE -> {
                    runCatching { write(OP_CLOSE, if (p.size > 2) p.copyOf(2) else p) }
                    runCatching { sock.close() }
                    throw CleanClose()
                }
                OP_TEXT -> {
                    if (started) fail(1002, "unexpected new message")
                    started = true
                }
                OP_CONT -> if (!started) fail(1002, "unexpected continuation")
                OP_BINARY -> fail(1003, "text messages only")
                else -> fail(1002, "unknown opcode")
            }
            msg += p
            if (fin) {
                if (!validUtf8(msg)) fail(1007, "invalid utf-8")
                return msg
            }
        }
    }
}

fun validUtf8(b: ByteArray): Boolean = try {
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b))
    true
} catch (e: CharacterCodingException) {
    false
}

private fun headerHas(r: Request, name: String, token: String) =
    r.values(name).any { v -> v.split(',').any { it.trim().equals(token, ignoreCase = true) } }

/** Answers the upgrade, or writes an HTTP error and returns null. */
fun wsAccept(r: Request, maxMsg: Int, idleMs: Int): WsConn? {
    val key = r.header("Sec-WebSocket-Key") ?: ""
    val raw = runCatching { Base64.getDecoder().decode(key) }.getOrNull()
    if (r.method != "GET" || !headerHas(r, "Connection", "upgrade") || !headerHas(r, "Upgrade", "websocket") || raw == null || raw.size != 16) {
        r.error(426, "this endpoint speaks WebSocket, see /docs/PROTOCOL.md")
        return null
    }
    if (r.header("Sec-WebSocket-Version") != "13") {
        r.error(426, "unsupported websocket version", "Sec-WebSocket-Version" to "13")
        return null
    }
    val sock = r.hijack()
    // A small kernel buffer makes a slow client visible early, so it gets fewer, fresher ticks.
    runCatching { sock.sendBufferSize = 64 shl 10; sock.tcpNoDelay = true }
    val sum = MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
    try {
        withDeadline(sock) {
            sock.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " +
                Base64.getEncoder().encodeToString(sum) + "\r\n\r\n").toByteArray())
            sock.getOutputStream().flush()
        }
    } catch (e: IOException) {
        runCatching { sock.close() }
        return null
    }
    return WsConn(sock, r.input, maxMsg, idleMs)
}
