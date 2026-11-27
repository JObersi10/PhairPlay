package com.phairplay.dial

import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import com.phairplay.service.ProtocolState
import com.phairplay.util.Logger
import com.phairplay.util.NetworkUtils
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.ServerSocket
import java.net.Socket
import java.util.Timer
import java.util.TimerTask

/**
 * DialServer — a cert-free DIAL (Discovery And Launch) receiver.
 *
 * WHY THIS EXISTS, AND WHAT IT IS NOT. Google Cast *screen-receiving* cannot be
 * implemented in a sideloaded app: the sender demands a Google-CA-signed device
 * certificate over the `com.google.cast.tp.deviceauth` namespace, verified offline
 * on the sender, and no amount of work on our side can produce one. That is proven
 * first-hand in `docs/CAST.md`. DIAL is the one Cast-adjacent door that needs NO
 * certificate: it is the "cast button launches a registered app" layer (the YouTube
 * / Netflix launch flow), plain HTTP + SSDP, no crypto. It does **not** stream media
 * and **cannot** mirror a screen — DIAL never had either. It only *discovers and
 * launches* native apps already installed on this device.
 *
 * THE GATE. Per product decision, PhairPlay offers DIAL only where the OS has no
 * native Cast/DIAL responder of its own — running a second one where Chromecast
 * built-in (`com.google.android.apps.mediashell`) or Fire TV's `com.amazon.cast.sink`
 * already answers would just collide (that sink is exactly what holds port 8009 and
 * blocks us on Fire TV). [nativeCastPresent] is that check; [com.phairplay.service.PhairPlayService]
 * only starts this server when it returns false.
 *
 * HOW. Mirrors [com.phairplay.dlna.DlnaServer]'s socket model exactly: one SSDP
 * MulticastSocket on 1900 (SO_REUSEADDR lets it coexist with DLNA's), answering
 * M-SEARCH for the DIAL service type, plus an HTTP server on [DIAL_HTTP_PORT] serving
 * the device description (with the mandatory `Application-URL` header) and the
 * `/apps/<name>` REST surface.
 */
class DialServer(
    private val context: Context,
    private val onStateChanged: (ProtocolState) -> Unit,
) {
    @Volatile private var running = false
    private var httpSocket: ServerSocket? = null
    private var ssdpSocket: MulticastSocket? = null
    private var announceTimer: Timer? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private var cachedUdn = ""
    private var cachedName = ""
    private var cachedIp = ""
    private var cachedLocation = ""

    /** The app we last launched, so GET /apps/<name> can report "running". Best-effort only. */
    @Volatile private var runningApp: String? = null

    fun start(): Boolean {
        running = true
        cachedUdn = "uuid:" + NetworkUtils.getPersistentUuid(context)
        cachedName = NetworkUtils.getDeviceName(context)
        cachedIp = getWifiIp() ?: "127.0.0.1"
        cachedLocation = "http://$cachedIp:$DIAL_HTTP_PORT/dial/dd.xml"
        Logger.i("DIAL identity name=$cachedName udn=$cachedUdn ip=$cachedIp")
        acquireMulticastLock()
        if (!startHttpServer()) {
            Logger.w("DIAL not started — HTTP port $DIAL_HTTP_PORT unavailable, skipping SSDP")
            return false
        }
        startSsdp()
        onStateChanged(ProtocolState.ADVERTISING)
        Logger.i("DIAL receiver started — HTTP :$DIAL_HTTP_PORT  SSDP multicast")
        return true
    }

    fun stop() {
        running = false
        runCatching { sendSsdpByebye() }
        announceTimer?.cancel(); announceTimer = null
        runCatching { ssdpSocket?.leaveGroup(InetAddress.getByName(SSDP_ADDR)) }
        runCatching { ssdpSocket?.close() }; ssdpSocket = null
        runCatching { httpSocket?.close() }; httpSocket = null
        multicastLock?.let { runCatching { it.release() } }; multicastLock = null
        onStateChanged(ProtocolState.DISABLED)
        Logger.i("DIAL receiver stopped")
    }

    // ── HTTP ─────────────────────────────────────────────────────────────────

    private fun startHttpServer(): Boolean {
        val ss = try {
            ServerSocket().also {
                it.reuseAddress = true
                it.bind(java.net.InetSocketAddress(DIAL_HTTP_PORT))
                httpSocket = it
            }
        } catch (e: java.net.BindException) {
            // Port already held almost always means a native Cast/DIAL responder is here — the very
            // thing the gate is meant to defer to. Disable quietly rather than fight for the port.
            Logger.w("DIAL port $DIAL_HTTP_PORT already in use — DIAL disabled")
            running = false
            onStateChanged(ProtocolState.DISABLED)
            return false
        }
        Thread {
            while (running) {
                runCatching {
                    val client = ss.accept()
                    Thread { handleHttp(client) }.also { it.isDaemon = true; it.start() }
                }.onFailure { if (running) Logger.e("DIAL HTTP accept error", it) }
            }
        }.also { it.isDaemon = true; it.name = "dial-http"; it.start() }
        return true
    }

    private fun handleHttp(client: Socket) {
        client.soTimeout = 15_000
        runCatching {
            val input = client.getInputStream().bufferedReader()
            val output = client.getOutputStream()

            val requestLine = input.readLine() ?: return@runCatching
            var line = input.readLine()
            while (!line.isNullOrBlank()) line = input.readLine() // drain headers; DIAL launch body is ignored

            val parts = requestLine.split(" ")
            val method = parts.getOrElse(0) { "GET" }
            val path = parts.getOrElse(1) { "/" }.substringBefore('?')
            Logger.d("DIAL $method $path")

            // Routes:
            //   GET    /dial/dd.xml            -> device description (+ Application-URL header)
            //   GET    /apps/<name>            -> app status
            //   POST   /apps/<name>            -> launch app  (201 + LOCATION)
            //   DELETE /apps/<name>/run        -> stop app (best-effort)
            var status = 404
            var ct = "text/plain"
            var body = "Not Found"
            var extraHeaders = ""

            when {
                method == "GET" && path == "/dial/dd.xml" -> {
                    status = 200; ct = "text/xml"; body = deviceDescription()
                    extraHeaders = "Application-URL: http://$cachedIp:$DIAL_HTTP_PORT/apps/\r\n"
                }
                path.startsWith("/apps/") -> {
                    val rest = path.removePrefix("/apps/")
                    val name = rest.substringBefore('/')
                    val pkg = resolvePackage(name)
                    when {
                        pkg == null -> { status = 404; body = "App not installed" }
                        method == "GET" -> { status = 200; ct = "text/xml"; body = appStatusXml(name) }
                        method == "POST" -> {
                            if (launch(pkg)) {
                                runningApp = name
                                status = 201
                                extraHeaders = "LOCATION: http://$cachedIp:$DIAL_HTTP_PORT/apps/$name/run\r\n"
                                body = ""
                            } else { status = 503; body = "Launch failed" }
                        }
                        method == "DELETE" -> {
                            // We cannot force-stop another app without privileged permissions, so
                            // "stop" just drops our running marker and returns success. The sender
                            // only needs a 200 to consider the app stopped.
                            if (runningApp == name) runningApp = null
                            status = 200; body = ""
                        }
                    }
                }
            }

            val bytes = body.toByteArray()
            val head = buildString {
                append("HTTP/1.1 $status ${statusText(status)}\r\n")
                append("Content-Type: $ct; charset=utf-8\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append(extraHeaders)
                append("Connection: close\r\n\r\n")
            }
            output.write(head.toByteArray())
            if (bytes.isNotEmpty()) output.write(bytes)
            output.flush()
            Logger.i("DIAL -> $status $method $path")
        }.onFailure { Logger.e("DIAL HTTP error: ${it.message}") }
        runCatching { client.close() }
    }

    private fun statusText(code: Int) = when (code) {
        200 -> "OK"; 201 -> "Created"; 404 -> "Not Found"; 503 -> "Service Unavailable"; else -> "Error"
    }

    // ── DIAL app mapping ───────────────────────────────────────────────────

    /** Returns the installed package backing a DIAL app name, or null if none is installed. */
    private fun resolvePackage(name: String): String? {
        val candidates = APP_PACKAGES[name] ?: return null
        val pm = context.packageManager
        return candidates.firstOrNull { pkg ->
            runCatching { pm.getPackageInfo(pkg, 0); true }.getOrDefault(false)
        }
    }

    private fun launch(pkg: String): Boolean {
        val pm = context.packageManager
        val intent = (pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg))
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) } ?: return false
        return runCatching { context.startActivity(intent); true }
            .onFailure { Logger.w("DIAL launch of $pkg failed: ${it.message}") }
            .getOrDefault(false)
    }

    private fun appStatusXml(name: String): String {
        val state = if (runningApp == name) "running" else "stopped"
        return """<?xml version="1.0" encoding="UTF-8"?>
<service xmlns="urn:dial-multiscreen-org:schemas:dial" dialVer="2.1">
  <name>$name</name>
  <options allowStop="true"/>
  <state>$state</state>
</service>"""
    }

    private fun deviceDescription() = """<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <device>
    <deviceType>urn:dial-multiscreen-org:device:dial:1</deviceType>
    <friendlyName>$cachedName</friendlyName>
    <manufacturer>PhairPlay</manufacturer>
    <modelName>PhairPlay DIAL Receiver</modelName>
    <UDN>$cachedUdn</UDN>
    <serviceList>
      <service>
        <serviceType>urn:dial-multiscreen-org:service:dial:1</serviceType>
        <serviceId>urn:dial-multiscreen-org:serviceId:dial</serviceId>
        <controlURL>/apps/</controlURL>
        <eventSubURL></eventSubURL>
        <SCPDURL></SCPDURL>
      </service>
    </serviceList>
  </device>
</root>"""

    // ── SSDP ───────────────────────────────────────────────────────────────

    private fun startSsdp() {
        val group = InetAddress.getByName(SSDP_ADDR)
        val ms = MulticastSocket(SSDP_PORT).also {
            it.soTimeout = 10_000
            it.joinGroup(group)
            it.timeToLive = 4
            ssdpSocket = it
        }
        Thread {
            val buf = ByteArray(2048)
            while (running) {
                runCatching {
                    val pkt = DatagramPacket(buf, buf.size)
                    ms.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length)
                    if (msg.startsWith("M-SEARCH") &&
                        (msg.contains("dial-multiscreen") || msg.contains("ssdp:all"))
                    ) {
                        val mx = Regex("MX:\\s*(\\d+)").find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                        Thread.sleep((Math.random() * mx * 1000).toLong().coerceIn(0, 3000))
                        sendSsdpResponse(pkt.address, pkt.port)
                    }
                }.onFailure { if (running && it !is java.net.SocketTimeoutException) Logger.d("DIAL SSDP recv: ${it.message}") }
            }
        }.also { it.isDaemon = true; it.name = "dial-ssdp"; it.start() }

        sendNotify("ssdp:alive")
        announceTimer = Timer(true).also {
            it.schedule(object : TimerTask() { override fun run() { if (running) sendNotify("ssdp:alive") } }, 30_000L, 60_000L)
        }
    }

    private val usn get() = "$cachedUdn::$DIAL_ST"

    private fun sendSsdpResponse(addr: InetAddress, port: Int) {
        val msg = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nEXT:\r\nLOCATION: $cachedLocation\r\n" +
            "SERVER: Android/1.0 UPnP/1.1 PhairPlay/1.0\r\nST: $DIAL_ST\r\nUSN: $usn\r\n\r\n"
        runCatching {
            val b = msg.toByteArray()
            ssdpSocket?.send(DatagramPacket(b, b.size, addr, port))
        }
    }

    private fun sendNotify(nts: String) {
        val msg = "NOTIFY * HTTP/1.1\r\nHOST: $SSDP_ADDR:$SSDP_PORT\r\nCACHE-CONTROL: max-age=1800\r\n" +
            "LOCATION: $cachedLocation\r\nNT: $DIAL_ST\r\nNTS: $nts\r\n" +
            "SERVER: Android/1.0 UPnP/1.1 PhairPlay/1.0\r\nUSN: $usn\r\n\r\n"
        runCatching {
            val b = msg.toByteArray()
            ssdpSocket?.send(DatagramPacket(b, b.size, InetAddress.getByName(SSDP_ADDR), SSDP_PORT))
        }
    }

    private fun sendSsdpByebye() = sendNotify("ssdp:byebye")

    private fun acquireMulticastLock() {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        multicastLock = wm.createMulticastLock("phairplay-dial").also {
            it.setReferenceCounted(true)
            runCatching { it.acquire() }
        }
    }

    private fun getWifiIp(): String? {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        @Suppress("DEPRECATION") val ip = wm.connectionInfo.ipAddress
        if (ip == 0) return null
        return "%d.%d.%d.%d".format(ip and 0xff, ip shr 8 and 0xff, ip shr 16 and 0xff, ip shr 24 and 0xff)
    }

    companion object {
        /**
         * DIAL has no fixed port — the LOCATION header carries it — but 8008 is the de-facto
         * convention (and the port Chromecast itself uses). A bind failure is treated as "native
         * Cast is already here" and disables us, which is the correct outcome for the gate.
         */
        const val DIAL_HTTP_PORT = 8008
        private const val SSDP_ADDR = "239.255.255.250"
        private const val SSDP_PORT = 1900
        private const val DIAL_ST = "urn:dial-multiscreen-org:service:dial:1"

        /**
         * DIAL app name → candidate Android packages, tried in order; first installed one wins.
         * DIAL app names are the registered names senders use (YouTube, Netflix, …); the packages
         * are the native apps that back them on TV devices.
         */
        private val APP_PACKAGES: Map<String, List<String>> = mapOf(
            "YouTube" to listOf("com.google.android.youtube.tv", "com.amazon.firetv.youtube", "com.google.android.youtube"),
            "Netflix" to listOf("com.netflix.ninja", "com.netflix.mediaclient"),
            "PrimeVideo" to listOf("com.amazon.avod", "com.amazon.amazonvideo.livingroom"),
            "Spotify" to listOf("com.spotify.tv.android", "com.spotify.music"),
        )

        /**
         * True when the OS already provides a Cast/DIAL responder, so PhairPlay's own DIAL receiver
         * should stay off. Two independent signals: a known Cast-receiver package is installed
         * (Chromecast built-in on Android/Google TV, Amazon's sink on Fire TV), OR something is
         * already listening on the Cast/DIAL ports. The port probe catches OEM variants whose
         * package name we do not know.
         */
        fun nativeCastPresent(context: Context): Boolean {
            val pm = context.packageManager
            val castPackages = listOf(
                "com.google.android.apps.mediashell", // Chromecast built-in (cast_shell)
                "com.amazon.cast.sink",               // Fire TV Cast sink (holds 8009)
            )
            val pkgHit = castPackages.any { pkg ->
                runCatching { pm.getPackageInfo(pkg, 0); true }.getOrDefault(false)
            }
            if (pkgHit) return true
            // Port probe: 8009 (CastV2 TLS) or 8008 (DIAL/eureka) already answering on localhost.
            return listOf(8009, 8008).any { port ->
                runCatching {
                    Socket().use { s ->
                        s.connect(java.net.InetSocketAddress("127.0.0.1", port), 250)
                        true
                    }
                }.getOrDefault(false)
            }
        }
    }
}
