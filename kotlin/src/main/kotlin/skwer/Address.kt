package skwer

// Who is connecting: the address that counts for --ip-conns. Behind a reverse proxy every connection comes from the
// proxy, so a proxy that the operator trusts (--proxies) is asked: its X-Forwarded-For names the client.

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** A network such as 10.0.0.0/8 or fc00::/7. */
class Net(private val base: ByteArray, private val bits: Int) {
    fun has(a: InetAddress): Boolean {
        val b = plain(a).address
        if (b.size != base.size) return false
        for (i in 0 until bits) {
            val m = 0x80 shr (i % 8)
            if (b[i / 8].toInt() and m != base[i / 8].toInt() and m) return false
        }
        return true
    }
}

private val ipv4 = Regex("\\d{1,3}(\\.\\d{1,3}){3}")
private val ipv6 = Regex("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*")

/** Reads an address literal, never a name: looking up a name here would ask DNS for whatever a client sent. */
fun literal(s: String): InetAddress? {
    val t = s.trim().removePrefix("[").substringBefore("]").substringBefore('%')
    if (!ipv4.matches(t) && !ipv6.matches(t)) return null
    if (ipv4.matches(t) && t.split('.').any { it.toInt() > 255 }) return null
    return runCatching { InetAddress.getByName(t) }.getOrNull()
}

/** An IPv4 address written as IPv6 (::ffff:1.2.3.4) is the IPv4 address. */
fun plain(a: InetAddress): InetAddress {
    val b = a.address
    if (b.size == 16 && (0 until 10).all { b[it].toInt() == 0 } && b[10].toInt() == -1 && b[11].toInt() == -1)
        return InetAddress.getByAddress(b.copyOfRange(12, 16))
    return a
}

/** Parses "10.0.0.0/8,::1" into networks; a bare address is a network of one. */
fun parseNets(s: String): List<Net> = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { part ->
    val a = literal(part.substringBefore('/')) ?: throw ConfigError("proxies: \"$part\" is not an address or network")
    val max = if (plain(a) is Inet4Address) 32 else 128
    val bits = if ('/' in part) part.substringAfter('/').toIntOrNull()?.takeIf { it in 0..max }
        ?: throw ConfigError("proxies: bad prefix length in \"$part\"") else max
    Net(plain(a).address, bits)
}

/**
 * The client's address. X-Forwarded-For is read from the right, because each proxy appends the address it saw:
 * the first address that is not a trusted proxy is the client. Anything else in it could have been sent by the client.
 */
fun clientAddress(peer: InetAddress, forwarded: List<String>, proxies: List<Net>): InetAddress {
    var a = plain(peer)
    if (proxies.none { it.has(a) }) return a
    for (part in forwarded.flatMap { it.split(',') }.asReversed()) {
        a = literal(part)?.let(::plain) ?: return a // a value we cannot read: stop at the last good one
        if (proxies.none { it.has(a) }) return a
    }
    return a
}

/** What counts as one address: an IPv4 address, or the /64 network of an IPv6 address, which one household usually gets. */
fun addressKey(a: InetAddress): String = when (val p = plain(a)) {
    is Inet6Address -> p.address.copyOf(8).joinToString("") { "%02x".format(it) } + "/64"
    else -> p.hostAddress
}
