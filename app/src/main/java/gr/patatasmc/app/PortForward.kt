package gr.patatasmc.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL

/**
 * Port-forwarding mode (no tunnel): friends join through the home
 * router's public IP once the router forwards
 *   Java    25565 TCP  -> this phone
 *   Bedrock 19132 UDP+TCP -> this phone (Geyser: UDP gameplay,
 *   TCP NetherNet signaling/discovery on current Geyser)
 * This object shows the phone's LAN IP, can ask the router to open
 * those ports automatically via UPnP IGD (SSDP discovery + SOAP
 * AddPortMapping, only ever on an explicit user tap), and can look
 * up the public IP friends would join with (only on tap -- it is
 * the one outbound request here, to a plain IP-echo service).
 * Manual router steps are shown in the UI for routers with UPnP
 * off; CGNAT (no real public IPv4) is called out there too.
 */
object PortForward {

    const val JAVA_PORT = 25565
    const val BEDROCK_PORT = 19132

    data class Mapping(val port: Int, val protocol: String, val label: String)

    val mappings = listOf(
        Mapping(JAVA_PORT, "TCP", "PatatasMC Java"),
        Mapping(BEDROCK_PORT, "UDP", "PatatasMC Bedrock UDP"),
        // Current Geyser (NetherNet) also uses 19132 TCP for
        // signaling/discovery; UDP-only forwarding half-connects
        // outside Bedrock joins (audit Bug A). Harmless on older
        // RakNet-only Geyser: nothing listens, router just forwards.
        Mapping(BEDROCK_PORT, "TCP", "PatatasMC Bedrock TCP")
    )

    /**
     * This phone's Wi-Fi/Ethernet LAN IPv4, e.g. 192.168.1.42.
     *
     * Phone bug: the old code took the first site-local address from
     * any interface, so mobile data (10.238.x.x on rmnet) won over
     * Wi-Fi and the port-forward card told the user to forward ports
     * to an address no home router can reach. Now only networks with
     * TRANSPORT_WIFI / TRANSPORT_ETHERNET count (never cellular, never
     * a VPN tunnel); with no Wi-Fi this returns null and the UI says
     * to join Wi-Fi instead of showing a mobile-data IP.
     */
    fun lanIp(context: Context? = null): String? {
        wifiNetwork(context)?.let { (cm, network) ->
            val addresses = cm.getLinkProperties(network)?.linkAddresses
                ?.mapNotNull { it.address as? Inet4Address }
                ?.filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?: emptyList()
            pickLanAddress(addresses)?.let { return it }
        }
        // Fallback without a context / ConnectivityManager answer:
        // wlan/eth interfaces only -- rmnet/ccmni (mobile) never counts.
        return try {
            val candidates = NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback &&
                    (it.name.startsWith("wlan") || it.name.startsWith("eth")) }
                .flatMap { iface ->
                    iface.inetAddresses.toList()
                        .filterIsInstance<Inet4Address>()
                        .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
                }
            pickLanAddress(candidates)
        } catch (_: Exception) {
            null
        }
    }

    /** Prefer the usual home-router ranges when several exist. */
    private fun pickLanAddress(addresses: List<Inet4Address>): String? {
        fun rank(ip: String): Int = when {
            ip.startsWith("192.168.") -> 0
            Regex("172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(ip) -> 1
            ip.startsWith("10.") -> 2
            else -> 3
        }
        return addresses.mapNotNull { it.hostAddress }
            .sortedBy { rank(it) }.firstOrNull()
    }

    /** The Wi-Fi (preferred) or Ethernet network, never cellular/VPN. */
    private fun wifiNetwork(context: Context?): Pair<ConnectivityManager, Network>? {
        if (context == null) return null
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
            val networks = cm.allNetworks.filter { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@filter false
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            }
            val chosen = networks.firstOrNull { network ->
                cm.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            } ?: networks.firstOrNull() ?: return null
            cm to chosen
        } catch (_: Exception) {
            null
        }
    }

    /** Router/gateway IPv4 of the Wi-Fi network (not mobile data),
     *  for the "open your router page" hint. Null when unknown. */
    fun gatewayIp(context: Context): String? {
        return try {
            val (cm, network) = wifiNetwork(context) ?: return null
            cm.getLinkProperties(network)?.routes
                ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
                ?.gateway?.hostAddress
                ?.takeIf { it != "0.0.0.0" }
        } catch (_: Exception) { null }
    }

    /** Public IPv4 as the internet sees this connection. Blocking;
     *  call from a background thread, only on explicit user tap. */
    fun publicIp(): String? {
        for (url in listOf("https://api.ipify.org", "https://ifconfig.me/ip")) {
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 6_000
                conn.readTimeout = 6_000
                conn.setRequestProperty(
                    "User-Agent", "Mozilla/5.0 (compatible; PatatasMC; Android)")
                // Bounded read: the answer is one IPv4 (<=15 chars).
                // A hostile/broken endpoint must not stream an
                // unbounded body into the phone heap (same rule as
                // the UPnP bounded reads below), and each octet must
                // be 0-255 -- the old regex accepted 999.999.999.999
                // and showed it as the public IP / CGNAT verdict.
                val buf = ByteArray(64)
                var n = 0
                conn.inputStream.use { input ->
                    // Loop: one read() may return a partial body.
                    // A 65th byte means it is not an IPv4 answer.
                    while (n < buf.size) {
                        val r = input.read(buf, n, buf.size - n)
                        if (r < 0) break
                        n += r
                    }
                    if (n == buf.size && input.read() >= 0) n = 0
                }
                conn.disconnect()
                val text = if (n > 0) String(buf, 0, n).trim() else ""
                val octets = text.split(".")
                if (octets.size == 4 && octets.all {
                        it.isNotEmpty() && it.all(Char::isDigit) &&
                            (it.toIntOrNull() ?: 256) in 0..255
                    }) return text
            } catch (_: Exception) {}
        }
        return null
    }

    /** True for RFC1918 / CGNAT 100.64/10 -- a "public" IP in these
     *  ranges means the ISP puts the home behind NAT and manual
     *  port forwarding from the internet cannot work. */
    fun isPrivateOrCgnat(ip: String): Boolean {
        val parts = ip.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        val (a, b) = parts[0] to parts[1]
        return a == 10 || a == 127 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 100 && b in 64..127)
    }

    // ---- UPnP IGD -------------------------------------------------

    private data class Igd(
        val controlUrl: String,
        val serviceType: String
    )

    /** SSDP M-SEARCH for an InternetGatewayDevice, then fetch its
     *  description XML and locate the WANIPConnection (or PPP)
     *  control URL. Blocking; background thread only. */
    private fun discoverIgd(context: Context): Igd? {
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = try {
            wifi?.createMulticastLock("patatasmc-upnp")?.apply {
                setReferenceCounted(false); acquire()
            }
        } catch (_: Exception) { null }
        try {
            val locations = linkedSetOf<String>()
            for (target in listOf(
                "urn:schemas-upnp-org:device:InternetGatewayDevice:1",
                "urn:schemas-upnp-org:service:WANIPConnection:1",
                "ssdp:all"
            )) {
                locations += ssdpSearch(target)
                if (locations.isNotEmpty()) break
            }
            for (location in locations) {
                val igd = try { parseIgdDescription(location) } catch (_: Exception) { null }
                if (igd != null) return igd
            }
            return null
        } finally {
            try { multicastLock?.release() } catch (_: Exception) {}
        }
    }

    private fun ssdpSearch(target: String): List<String> {
        val locations = mutableListOf<String>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.soTimeout = 2_500
            socket.broadcast = true
            val request = (
                "M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\n" +
                    "MX: 2\r\n" +
                    "ST: $target\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)
            val group = InetAddress.getByName("239.255.255.250")
            socket.send(DatagramPacket(request, request.size, group, 1900))
            val buffer = ByteArray(4096)
            val deadline = System.currentTimeMillis() + 2_500
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: Exception) { break }
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                Regex("(?im)^LOCATION:\\s*(\\S+)").find(text)?.let {
                    locations += it.groupValues[1].trim()
                }
            }
        } catch (_: Exception) {
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
        return locations.distinct()
    }

    private fun readCapped(input: java.io.InputStream, maxChars: Int): String {
        val sb = StringBuilder()
        input.bufferedReader().use { reader ->
            val buf = CharArray(8192)
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                if (sb.length + n > maxChars) {
                    throw IllegalStateException("UPnP response too large")
                }
                sb.append(buf, 0, n)
            }
        }
        return sb.toString()
    }

    private fun parseIgdDescription(location: String): Igd? {
        val conn = URL(location).openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        // Bounded: a hostile/broken LAN device answering SSDP could
        // otherwise stream unbounded XML into RAM next to the server.
        val xml = readCapped(conn.inputStream, 256 * 1024)
        conn.disconnect()
        // Prefer WANIPConnection, accept WANPPPConnection.
        for (service in listOf("WANIPConnection", "WANPPPConnection")) {
            val serviceBlock = Regex(
                "(?is)<service>.*?</service>"
            ).findAll(xml).map { it.value }
                .firstOrNull { it.contains(service) } ?: continue
            val type = Regex("(?is)<serviceType>\\s*([^<]+)\\s*</serviceType>")
                .find(serviceBlock)?.groupValues?.get(1)?.trim() ?: continue
            val control = Regex("(?is)<controlURL>\\s*([^<]+)\\s*</controlURL>")
                .find(serviceBlock)?.groupValues?.get(1)?.trim() ?: continue
            val urlBase = Regex("(?is)<URLBase>\\s*([^<]+)\\s*</URLBase>")
                .find(xml)?.groupValues?.get(1)?.trim()
            val absolute = when {
                control.startsWith("http://") || control.startsWith("https://") -> control
                urlBase != null -> URL(URL(urlBase), control).toString()
                else -> URL(URL(location), control).toString()
            }
            // Control URL must stay on the discovered device: a
            // spoofed description pointing SOAP at another LAN host
            // would make the phone POST port mappings to it.
            val controlHost = try { URL(absolute).host } catch (_: Exception) { null }
            val deviceHost = try { URL(location).host } catch (_: Exception) { null }
            if (controlHost.isNullOrBlank() || deviceHost.isNullOrBlank() ||
                !controlHost.equals(deviceHost, ignoreCase = true)
            ) continue
            return Igd(absolute, type)
        }
        return null
    }

    private fun soap(igd: Igd, action: String, args: Map<String, String>): Pair<Int, String> {
        val bodyArgs = args.entries.joinToString("") {
            "<${it.key}>${it.value}</${it.key}>"
        }
        val envelope = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
<s:Body><u:$action xmlns:u="${igd.serviceType}">$bodyArgs</u:$action></s:Body></s:Envelope>"""
        val conn = URL(igd.controlUrl).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 6_000
        conn.readTimeout = 6_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        conn.setRequestProperty("SOAPAction", "\"${igd.serviceType}#$action\"")
        conn.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = try {
            stream?.let { readCapped(it, 64 * 1024) } ?: ""
        } catch (_: Exception) { "" }
        conn.disconnect()
        return code to text
    }

    /**
     * Ask the router (UPnP) to forward Java 25565 TCP + Bedrock
     * 19132 UDP and TCP to this phone. Blocking; background thread, user tap
     * only. Returns plain-language result lines for UI + console.
     * Lease 0 = until removed / router reboot on most IGDs; some
     * routers reject 0, so retry once with a 1-day lease.
     */
    fun upnpAdd(context: Context): List<String> {
        val lan = lanIp(context) ?: return listOf(
            "UPnP: no Wi-Fi/LAN IP found. Join your home Wi-Fi first " +
                "(port forwarding does not work on mobile data).")
        val igd = discoverIgd(context) ?: return listOf(
            "UPnP: no router answered. UPnP may be off in the router " +
                "settings, or this is not your home Wi-Fi. Use the " +
                "manual steps below instead.")
        val results = mutableListOf<String>()
        for (mapping in mappings) {
            var done = false
            var lastError = ""
            for (lease in listOf("0", "86400")) {
                try {
                    val (code, text) = soap(igd, "AddPortMapping", linkedMapOf(
                        "NewRemoteHost" to "",
                        "NewExternalPort" to mapping.port.toString(),
                        "NewProtocol" to mapping.protocol,
                        "NewInternalPort" to mapping.port.toString(),
                        "NewInternalClient" to lan,
                        "NewEnabled" to "1",
                        "NewPortMappingDescription" to mapping.label,
                        "NewLeaseDuration" to lease
                    ))
                    if (code in 200..299) { done = true; break }
                    lastError = upnpErrorText(text) ?: "HTTP $code"
                } catch (e: Exception) {
                    lastError = e.message ?: "network error"
                }
            }
            results += if (done)
                "✓ UPnP: ${mapping.port} ${mapping.protocol} → $lan " +
                    "(${mapping.label}) opened on the router."
            else
                "✗ UPnP: ${mapping.port} ${mapping.protocol} refused " +
                    "($lastError). Forward it manually in the router."
        }
        externalIpViaUpnp(igd)?.let { ext ->
            results += if (isPrivateOrCgnat(ext))
                "Router's outside IP is $ext (private/CGNAT): your ISP " +
                    "blocks incoming connections, so port forwarding " +
                    "from the internet will not work. Use the free " +
                    "Playit tunnel instead."
            else
                "Friends join with your public IP: $ext " +
                    "(Java $ext:$JAVA_PORT, Bedrock $ext port $BEDROCK_PORT)."
        }
        return results
    }

    /** Remove the UPnP mappings again (user tap). */
    fun upnpRemove(context: Context): List<String> {
        val igd = discoverIgd(context) ?: return listOf(
            "UPnP: no router answered, nothing removed.")
        return mappings.map { mapping ->
            try {
                val (code, text) = soap(igd, "DeletePortMapping", linkedMapOf(
                    "NewRemoteHost" to "",
                    "NewExternalPort" to mapping.port.toString(),
                    "NewProtocol" to mapping.protocol
                ))
                if (code in 200..299)
                    "✓ UPnP: ${mapping.port} ${mapping.protocol} mapping removed."
                else
                    "✗ UPnP: could not remove ${mapping.port} " +
                        "${mapping.protocol} (${upnpErrorText(text) ?: "HTTP $code"})."
            } catch (e: Exception) {
                "✗ UPnP: could not remove ${mapping.port} " +
                    "${mapping.protocol} (${e.message})."
            }
        }
    }

    private fun externalIpViaUpnp(igd: Igd): String? {
        return try {
            val (code, text) = soap(igd, "GetExternalIPAddress", emptyMap())
            if (code !in 200..299) null
            else Regex("<NewExternalIPAddress>\\s*([0-9.]+)\\s*</NewExternalIPAddress>")
                .find(text)?.groupValues?.get(1)
        } catch (_: Exception) { null }
    }

    private fun upnpErrorText(soapFault: String): String? {
        val code = Regex("<errorCode>\\s*(\\d+)\\s*</errorCode>")
            .find(soapFault)?.groupValues?.get(1) ?: return null
        val desc = Regex("<errorDescription>\\s*([^<]+)\\s*</errorDescription>")
            .find(soapFault)?.groupValues?.get(1)?.trim()
        return "UPnP error $code" + if (desc.isNullOrBlank()) "" else " $desc"
    }

    /** Marker so docs/tests can find the manual steps in one place. */
    fun manualSteps(lan: String?, gateway: String?): String {
        val phone = lan ?: "<phone LAN IP>"
        val router = gateway ?: "192.168.1.1"
        return "Manual router steps:\n" +
            "1. Open http://$router in a browser, log in to the router.\n" +
            "2. Find Port Forwarding / NAT / Virtual Server.\n" +
            "3. Add: external $JAVA_PORT, protocol TCP, " +
            "internal IP $phone, internal port $JAVA_PORT (Java).\n" +
            "4. Add: external $BEDROCK_PORT, protocol UDP, " +
            "internal IP $phone, internal port $BEDROCK_PORT (Bedrock).\n" +
            "5. Add the same $BEDROCK_PORT again with protocol TCP " +
            "(Bedrock signaling; some routers let you pick TCP+UDP " +
            "in one rule instead).\n" +
            "6. Reserve $phone for this phone in DHCP settings, so " +
            "the IP never changes.\n" +
            "7. Friends join your public IP (shown above / search " +
            "\"what is my IP\"); same Wi-Fi friends use $phone.\n" +
            "If your public IP starts with 100.64-127, 10., 172.16-31 " +
            "or 192.168., your ISP uses CGNAT and forwarding cannot " +
            "work from the internet -- use the free Playit tunnel."
    }
}
