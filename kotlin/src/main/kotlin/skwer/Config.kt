package skwer

// Config holds every server option. Flags, environment variables and docs/CONFIG.md all come
// from the definitions in FLAGS, so they cannot disagree. Flags are read as Go's flag package
// reads them (-name value, --name=value, a bare boolean), because the documents promise that.

class Config {
    var addr = ":8080"
    var data = "./data"
    var host = ""
    var origins = "*"
    var closed = false
    var adminToken = ""
    var spacePeers = 20L
    var spaceBytes = 5L shl 20
    var playerPeers = 5L
    var playerBytes = 1L shl 20
    var ticketTtl = 15 * 60 * SEC
    var tick = 66 * MS
    var grace = 10 * SEC
    var save = 5 * SEC
    var maxPeers = 100L
    var maxTopics = 1000L
    var maxEntities = 10000L
    var maxValue = 16384L
    var rateMsgs = 200L
    var eventRate = 20L
    var worldEvents = 200L
    var ipConns = 50L
    var proxies = "127.0.0.0/8,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,fc00::/7"
    var proxyNets: List<Net> = emptyList() // proxies, read

    companion object {
        const val MS = 1_000_000L // durations are in nanoseconds, as in Go
        const val SEC = 1000 * MS
    }
}

class ConfigError(msg: String) : Exception(msg)
object HelpAsked : Exception("flag: help requested")

private enum class Kind(val type: String) { STRING("string"), BOOL(""), INT("int"), DURATION("duration") }

private class Flag(val name: String, val kind: Kind, val usage: String, val get: (Config) -> Any, val set: (Config, String) -> Unit)

private val FLAGS = listOf(
    Flag("addr", Kind.STRING, "Address to listen on.", { it.addr }) { c, v -> c.addr = v },
    Flag("data", Kind.STRING, "Directory for saved worlds, one file per topic. Empty string keeps everything in memory only.", { it.data }) { c, v -> c.data = v },
    Flag("host", Kind.STRING, "Public host name (with port if not 443/80) that clients connect to. Set it when a reverse proxy changes the Host header. Empty uses the Host header.", { it.host }) { c, v -> c.host = v },
    Flag("origins", Kind.STRING, "Comma-separated page origins allowed to connect, for example https://my.game. * allows any.", { it.origins }) { c, v -> c.origins = v },
    Flag("closed", Kind.BOOL, "Only open topics of a space made through the admin API, with a ticket or an open rule of the space. Needs --admin-token.", { it.closed }) { c, v -> c.closed = parseBool(v) },
    Flag("admin-token", Kind.STRING, "Secret for the admin API, at least 16 characters. Prefer the environment variable: flags are visible to other programs.", { it.adminToken }) { c, v -> c.adminToken = v },
    Flag("space-peers", Kind.INT, "Clients per space, over all its worlds, unless the space says otherwise.", { it.spacePeers }) { c, v -> c.spacePeers = parseInt(v) },
    Flag("space-bytes", Kind.INT, "Size of all worlds of a space together, in bytes, unless the space says otherwise.", { it.spaceBytes }) { c, v -> c.spaceBytes = parseInt(v) },
    Flag("player-peers", Kind.INT, "Connections of one player in a space, over all its worlds, unless the space says otherwise. A player is the account in the ticket, or else the browser's key.", { it.playerPeers }) { c, v -> c.playerPeers = parseInt(v) },
    Flag("player-bytes", Kind.INT, "What one player may store in a space, over all its worlds, in bytes, unless the space says otherwise.", { it.playerBytes }) { c, v -> c.playerBytes = parseInt(v) },
    Flag("ticket-ttl", Kind.DURATION, "How long a ticket made from an access code stays valid. It is checked when a client joins, not while it plays.", { it.ticketTtl }) { c, v -> c.ticketTtl = parseDuration(v) },
    Flag("tick", Kind.DURATION, "How often changes are sent to clients. It is also the default send interval of the client.", { it.tick }) { c, v -> c.tick = parseDuration(v) },
    Flag("grace", Kind.DURATION, "How long a dropped client keeps its id, claims and session entities. A clean leave has no grace.", { it.grace }) { c, v -> c.grace = parseDuration(v) },
    Flag("save", Kind.DURATION, "How often changed worlds are written to disk. A crash can lose up to this much.", { it.save }) { c, v -> c.save = parseDuration(v) },
    Flag("max-peers", Kind.INT, "Clients per topic.", { it.maxPeers }) { c, v -> c.maxPeers = parseInt(v) },
    Flag("max-topics", Kind.INT, "Topics in memory at once. A topic leaves memory when its last client does.", { it.maxTopics }) { c, v -> c.maxTopics = parseInt(v) },
    Flag("max-entities", Kind.INT, "Entities per topic.", { it.maxEntities }) { c, v -> c.maxEntities = parseInt(v) },
    Flag("max-value", Kind.INT, "Largest entity value or event payload, in bytes of JSON.", { it.maxValue }) { c, v -> c.maxValue = parseInt(v) },
    Flag("ip-conns", Kind.INT, "Connections from one address at once, over all topics. An IPv6 address counts with its whole /64 network. Players behind one router share it, so raise it for a school or an event.", { it.ipConns }) { c, v -> c.ipConns = parseInt(v) },
    Flag("proxies", Kind.STRING, "Comma-separated addresses or networks of your reverse proxies. For a connection from one of them, the client's address is read from X-Forwarded-For. Empty trusts nobody.", { it.proxies }) { c, v -> c.proxies = v },
    Flag("rate", Kind.INT, "Messages per second accepted from one client. Short bursts of twice as many are fine.", { it.rateMsgs }) { c, v -> c.rateMsgs = parseInt(v) },
    Flag("event-rate", Kind.INT, "Events (send) per second always accepted from one client, whatever others in the world are doing. Short bursts of twice as many are fine.", { it.eventRate }) { c, v -> c.eventRate = parseInt(v) },
    Flag("world-events", Kind.INT, "Events (send) per second a whole world broadcasts beyond each client's --event-rate, shared by everyone in it. Caps the cost of broadcasting to a crowded world. Short bursts of twice as many are fine.", { it.worldEvents }) { c, v -> c.worldEvents = parseInt(v) },
).sortedBy { it.name }

fun envName(flag: String) = "SKWER_" + flag.replace('-', '_').uppercase()

private class ParseError(msg: String) : Exception(msg)

private fun parseBool(s: String) = when (s) {
    "1", "t", "T", "TRUE", "true", "True" -> true
    "0", "f", "F", "FALSE", "false", "False" -> false
    else -> throw ParseError("parse error")
}

/** An integer as Go's strconv.ParseInt with base 0 reads it: 0x, 0o, 0b and a leading 0 for octal. */
private fun parseInt(s: String): Long {
    var t = s
    val neg = t.startsWith("-")
    if (neg || t.startsWith("+")) t = t.substring(1)
    val (radix, digits) = when {
        t.startsWith("0x") || t.startsWith("0X") -> 16 to t.substring(2).replace("_", "")
        t.startsWith("0o") || t.startsWith("0O") -> 8 to t.substring(2).replace("_", "")
        t.startsWith("0b") || t.startsWith("0B") -> 2 to t.substring(2).replace("_", "")
        t.length > 1 && t.startsWith("0") -> 8 to t.substring(1).replace("_", "")
        else -> 10 to t
    }
    if (digits.isEmpty() || digits.any { Character.digit(it, radix) < 0 }) throw ParseError("parse error")
    val v = digits.toBigInteger(radix).let { if (neg) it.negate() else it }
    if (v.bitLength() > 63) throw ParseError("value out of range")
    return v.toLong()
}

private val units = mapOf("ns" to 1.0, "us" to 1e3, "µs" to 1e3, "μs" to 1e3, "ms" to 1e6, "s" to 1e9, "m" to 60e9, "h" to 3600e9)
private val durationPart = Regex("([0-9]*(?:\\.[0-9]*)?)([^0-9.]+)")

/** A duration as Go writes it, for example 66ms, 1.5s or 1h30m. */
fun parseDuration(s: String): Long {
    var t = s
    val neg = t.startsWith("-")
    if (neg || t.startsWith("+")) t = t.substring(1)
    if (t == "0") return 0
    if (t.isEmpty()) throw ParseError("parse error")
    var total = 0.0
    var i = 0
    while (i < t.length) {
        val m = durationPart.matchAt(t, i) ?: throw ParseError("parse error")
        val (num, unit) = m.destructured
        if (num.isEmpty() || num == ".") throw ParseError("parse error")
        total += num.toDouble() * (units[unit] ?: throw ParseError("parse error"))
        i = m.range.last + 1
    }
    if (total > Long.MAX_VALUE) throw ParseError("parse error")
    return (if (neg) -total else total).toLong()
}

private fun fraction(v: Long, unit: Long): String {
    val whole = v / unit
    val rest = v % unit
    if (rest == 0L) return whole.toString()
    val digits = unit.toString().length - 1
    return whole.toString() + "." + rest.toString().padStart(digits, '0').trimEnd('0')
}

fun formatDuration(d: Long): String {
    if (d == 0L) return "0s"
    val sign = if (d < 0) "-" else ""
    var u = Math.abs(d)
    if (u < Config.SEC) return sign + when {
        u < 1000 -> "${u}ns"
        u < Config.MS -> fraction(u, 1000) + "µs"
        else -> fraction(u, Config.MS) + "ms"
    }
    val h = u / (3600 * Config.SEC)
    u %= 3600 * Config.SEC
    val m = u / (60 * Config.SEC)
    u %= 60 * Config.SEC
    return sign + (if (h > 0) "${h}h" else "") + (if (h > 0 || m > 0) "${m}m" else "") + fraction(u, Config.SEC) + "s"
}

private fun display(f: Flag, c: Config) = when (val v = f.get(c)) {
    is Long -> if (f.kind == Kind.DURATION) formatDuration(v) else v.toString()
    else -> v.toString()
}

/** What `skwer serve -h` prints, in the layout of Go's flag package. */
fun usage(): String {
    val c = Config()
    val sb = StringBuilder("Usage of skwer serve:\n")
    for (f in FLAGS) {
        sb.append("  -").append(f.name)
        if (f.kind.type.isNotEmpty()) sb.append(' ').append(f.kind.type)
        sb.append("\n    \t").append(f.usage)
        val d = display(f, c)
        val zero = d == "" || d == "false" || d == "0" || d == "0s"
        if (!zero) sb.append(if (f.kind == Kind.STRING) " (default \"$d\")" else " (default $d)")
        sb.append('\n')
    }
    return sb.toString()
}

fun loadConfig(args: List<String>, env: Map<String, String> = System.getenv()): Config {
    val c = Config()
    for (f in FLAGS) {
        val v = env[envName(f.name)] ?: continue
        try {
            f.set(c, v)
        } catch (e: ParseError) {
            throw ConfigError("${envName(f.name)}: ${e.message}")
        }
    }
    fun fail(msg: String): Nothing {
        System.err.print(msg + "\n" + usage())
        throw ConfigError(msg)
    }
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (a.length < 2 || a[0] != '-') break
        var name = a.substring(1)
        if (name.startsWith("-")) {
            name = name.substring(1)
            if (name.isEmpty()) { i++; break } // "--" ends the flags
        }
        if (name.isEmpty() || name[0] == '-' || name[0] == '=') fail("bad flag syntax: $a")
        i++
        var value: String? = null
        if ('=' in name) {
            value = name.substringAfter('=')
            name = name.substringBefore('=')
        }
        val f = FLAGS.firstOrNull { it.name == name }
        if (f == null) {
            if (name == "help" || name == "h") {
                System.err.print(usage())
                throw HelpAsked
            }
            fail("flag provided but not defined: -$name")
        }
        if (f.kind == Kind.BOOL) {
            try {
                f.set(c, value ?: "true")
            } catch (e: ParseError) {
                fail("invalid boolean value \"$value\" for -$name: ${e.message}")
            }
            continue
        }
        if (value == null) {
            if (i >= args.size) fail("flag needs an argument: -$name")
            value = args[i++]
        }
        try {
            f.set(c, value)
        } catch (e: ParseError) {
            fail("invalid value \"$value\" for flag -$name: ${e.message}")
        }
    }
    if (i < args.size) throw ConfigError("unexpected argument \"${args[i]}\"")
    if (c.tick < 5 * Config.MS || c.save <= 0 || c.grace < 0 ||
        c.maxPeers < 1 || c.maxTopics < 1 || c.maxEntities < 1 || c.maxValue < 2 || c.rateMsgs < 1 || c.ipConns < 1 ||
        c.eventRate < 1 || c.worldEvents < 1
    ) throw ConfigError("tick must be at least 5ms, save must be positive, and all limits at least 1")
    if (c.spacePeers < 1 || c.spaceBytes < 1) throw ConfigError("space-peers and space-bytes must be at least 1")
    if (c.closed && c.adminToken.toByteArray().size < 16) throw ConfigError("closed needs an admin-token of at least 16 characters, set ${envName("admin-token")}")
    if (!c.closed && c.adminToken.isNotEmpty()) throw ConfigError("admin-token is set but the server is open to everyone; add --closed")
    c.proxyNets = parseNets(c.proxies)
    // Larger than any message or file can be, so the numbers can be Ints from here on.
    if (c.playerPeers < 1 || c.playerBytes < 1) throw ConfigError("player-peers and player-bytes must be at least 1")
    if (c.maxValue > 64L shl 20) throw ConfigError("max-value must be at most ${64 shl 20}")
    return c
}

/** The option table of docs/CONFIG.md. */
fun configTable(): String {
    val c = Config()
    val sb = StringBuilder("| Flag | Environment | Default | Meaning |\n|---|---|---|---|\n")
    for (f in FLAGS) {
        val d = display(f, c).ifEmpty { "\"\"" }
        sb.append("| `--${f.name}` | `${envName(f.name)}` | `$d` | ${f.usage} |\n")
    }
    return sb.toString()
}
