package com.espsmartapp

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

enum class CastProtocol {
    CHROMECAST,
    DLNA
}

data class DiscoveredTvDevice(
    val id: String,
    val friendlyName: String,
    val manufacturer: String,
    val ipAddress: String,
    val port: Int = 8009,
    val protocol: CastProtocol = CastProtocol.DLNA,
    val avTransportControlUrl: String = ""
)

class TvCastManager(private val context: Context) {

    fun discoverSmartTvs(timeoutMs: Int = 4000): List<DiscoveredTvDevice> {
        val devices = mutableListOf<DiscoveredTvDevice>()
        devices.addAll(discoverChromecastsViaMdns(timeoutMs))
        devices.addAll(discoverDlnaDevices(timeoutMs))
        return devices.distinctBy { "${it.protocol}:${it.ipAddress}:${it.friendlyName}" }
    }

    private fun discoverChromecastsViaMdns(timeoutMs: Int): List<DiscoveredTvDevice> {
        val found = mutableListOf<DiscoveredTvDevice>()
        val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
            ?: return found

        val latch = CountDownLatch(1)
        val resolveLock = Object()

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val host = resolved.host?.hostAddress ?: return
                        val port = if (resolved.port > 0) resolved.port else 8009
                        val rawName = resolved.serviceName.orEmpty()
                        val friendlyName = queryChromecastFriendlyName(host)
                            ?: rawName.replace(Regex("-([0-9a-fA-F]{8,})$"), "").ifBlank { "Chromecast ($host)" }

                        synchronized(resolveLock) {
                            found.add(
                                DiscoveredTvDevice(
                                    id = "cast://$host:$port/$friendlyName",
                                    friendlyName = friendlyName,
                                    manufacturer = "Google Cast",
                                    ipAddress = host,
                                    port = port,
                                    protocol = CastProtocol.CHROMECAST
                                )
                            )
                        }
                    }
                })
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {
                latch.countDown()
            }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                latch.countDown()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                latch.countDown()
            }
        }

        try {
            nsdManager.discoverServices("_googlecast._tcp.", NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            latch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        } finally {
            runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
        }

        return found
    }

    private fun queryChromecastFriendlyName(hostIp: String): String? {
        return try {
            val conn = (URL("http://$hostIp:8008/setup/eureka_info?options=detail").openConnection() as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 1500
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            conn.disconnect()
            Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun discoverDlnaDevices(timeoutMs: Int): List<DiscoveredTvDevice> {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = wifiManager?.createMulticastLock("espsmartapp_ssdp")?.apply {
            setReferenceCounted(true)
            acquire()
        }

        val foundLocations = LinkedHashSet<String>()
        val devices = mutableListOf<DiscoveredTvDevice>()

        try {
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = 1000
                bind(InetSocketAddress(0))
            }

            val searchTargets = listOf(
                "urn:schemas-upnp-org:service:AVTransport:1",
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:dial-multiscreen-org:service:dial:1"
            )

            val multicastAddr = InetAddress.getByName("239.255.255.250")
            for (st in searchTargets) {
                val msg = buildString {
                    append("M-SEARCH * HTTP/1.1\r\n")
                    append("HOST: 239.255.255.250:1900\r\n")
                    append("MAN: \"ssdp:discover\"\r\n")
                    append("MX: 2\r\n")
                    append("ST: $st\r\n\r\n")
                }.toByteArray(Charsets.UTF_8)

                socket.send(DatagramPacket(msg, msg.size, multicastAddr, 1900))
            }

            val endTime = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(4096)

            while (System.currentTimeMillis() < endTime) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val response = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val location = response.lines()
                        .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
                        ?.substringAfter(":")?.trim()

                    if (!location.isNullOrBlank()) {
                        foundLocations.add(location)
                    }
                } catch (_: Exception) {
                }
            }
            socket.close()

            for (loc in foundLocations) {
                parseDeviceDescription(loc)?.let { devices.add(it) }
            }
        } catch (_: Exception) {
        } finally {
            if (multicastLock?.isHeld == true) {
                multicastLock.release()
            }
        }

        return devices.distinctBy { it.avTransportControlUrl.ifBlank { it.ipAddress } }
    }

    private fun parseDeviceDescription(locationUrl: String): DiscoveredTvDevice? {
        return try {
            val conn = (URL(locationUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 2500
            }
            val xml = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            conn.disconnect()

            val factory = XmlPullParserFactory.newInstance()
            val parser = factory.newPullParser().apply {
                setInput(StringReader(xml))
            }

            var friendlyName = ""
            var manufacturer = ""
            var currentTag = ""
            var inAvTransport = false
            var controlUrl = ""

            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> currentTag = parser.name
                    XmlPullParser.TEXT -> {
                        val text = parser.text.trim()
                        if (text.isNotEmpty()) {
                            when (currentTag) {
                                "friendlyName" -> if (friendlyName.isEmpty()) friendlyName = text
                                "manufacturer" -> if (manufacturer.isEmpty()) manufacturer = text
                                "serviceType" -> if (text.contains("AVTransport")) inAvTransport = true
                                "controlURL" -> if (inAvTransport && controlUrl.isEmpty()) {
                                    controlUrl = text
                                    inAvTransport = false
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> currentTag = ""
                }
                eventType = parser.next()
            }

            val baseUri = URI(locationUrl)
            val hostIp = baseUri.host ?: locationUrl
            val isCast = friendlyName.contains("chromecast", true) ||
                friendlyName.contains("google cast", true) ||
                manufacturer.contains("google", true)

            if (!isCast && controlUrl.isBlank()) return null

            val resolvedControl = if (controlUrl.isNotBlank()) baseUri.resolve(controlUrl).toString() else ""
            DiscoveredTvDevice(
                id = if (isCast) "cast://$hostIp:8009/$friendlyName" else resolvedControl,
                friendlyName = friendlyName.ifBlank { "Dispositivo ($hostIp)" },
                manufacturer = manufacturer.ifBlank { if (isCast) "Chromecast" else "DLNA / UPnP" },
                ipAddress = hostIp,
                port = if (isCast) 8009 else baseUri.port.takeIf { it > 0 } ?: 80,
                protocol = if (isCast) CastProtocol.CHROMECAST else CastProtocol.DLNA,
                avTransportControlUrl = resolvedControl
            )
        } catch (_: Exception) {
            null
        }
    }

    fun castMedia(
        device: DiscoveredTvDevice,
        proxyStreamUrl: String,
        title: String,
        mimeType: String = "video/mp4"
    ): Result<Unit> {
        return if (device.protocol == CastProtocol.CHROMECAST) {
            castToChromecastDial(device, proxyStreamUrl, title)
        } else {
            castToDlna(device, proxyStreamUrl, title, mimeType)
        }
    }

    private fun castToChromecastDial(
        device: DiscoveredTvDevice,
        proxyStreamUrl: String,
        title: String
    ): Result<Unit> {
        return try {
            // Aciona receptor web/DIAL na porta 8008 do Chromecast/Google TV caso esteja em standby
            val dialAppUrl = "http://${device.ipAddress}:8008/apps/ChromeCast"
            val conn = (URL(dialAppUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            }
            val payload = "v=2&url=${java.net.URLEncoder.encode(proxyStreamUrl, "UTF-8")}&title=${java.net.URLEncoder.encode(title, "UTF-8")}"
                .toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299 || code == 201) {
                Result.success(Unit)
            } else {
                Result.failure(IllegalStateException("Chromecast respondeu HTTP $code"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun castToDlna(
        device: DiscoveredTvDevice,
        proxyStreamUrl: String,
        title: String,
        mimeType: String
    ): Result<Unit> {
        return try {
            val escapedUrl = escapeXml(proxyStreamUrl)
            val escapedTitle = escapeXml(title)
            val didl = escapeXml(
                """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="0" parentID="-1" restricted="1"><dc:title>$escapedTitle</dc:title><res protocolInfo="http-get:*:$mimeType:*">$escapedUrl</res><upnp:class>object.item.videoItem</upnp:class></item></DIDL-Lite>"""
            )

            val setUriSoap = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <InstanceID>0</InstanceID>
      <CurrentURI>$escapedUrl</CurrentURI>
      <CurrentURIMetaData>$didl</CurrentURIMetaData>
    </u:SetAVTransportURI>
  </s:Body>
</s:Envelope>"""

            sendSoapAction(device.avTransportControlUrl, "SetAVTransportURI", setUriSoap)
            play(device)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun play(device: DiscoveredTvDevice): Result<Unit> {
        if (device.protocol == CastProtocol.CHROMECAST) return Result.success(Unit)
        return runCatching {
            val soap = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <InstanceID>0</InstanceID>
      <Speed>1</Speed>
    </u:Play>
  </s:Body>
</s:Envelope>"""
            sendSoapAction(device.avTransportControlUrl, "Play", soap)
        }
    }

    fun pause(device: DiscoveredTvDevice): Result<Unit> {
        if (device.protocol == CastProtocol.CHROMECAST) return Result.success(Unit)
        return runCatching {
            val soap = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:Pause xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <InstanceID>0</InstanceID>
    </u:Pause>
  </s:Body>
</s:Envelope>"""
            sendSoapAction(device.avTransportControlUrl, "Pause", soap)
        }
    }

    fun stop(device: DiscoveredTvDevice): Result<Unit> {
        if (device.protocol == CastProtocol.CHROMECAST) return Result.success(Unit)
        return runCatching {
            val soap = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:Stop xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <InstanceID>0</InstanceID>
    </u:Stop>
  </s:Body>
</s:Envelope>"""
            sendSoapAction(device.avTransportControlUrl, "Stop", soap)
        }
    }

    private fun sendSoapAction(controlUrl: String, action: String, bodyXml: String) {
        val payload = bodyXml.toByteArray(Charsets.UTF_8)
        val conn = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            setRequestProperty("SOAPACTION", "\"urn:schemas-upnp-org:service:AVTransport:1#$action\"")
            setFixedLengthStreamingMode(payload.size)
        }
        conn.outputStream.use { it.write(payload) }
        val code = conn.responseCode
        conn.disconnect()
        if (code !in 200..299) {
            throw IllegalStateException("TV respondeu HTTP $code em $action")
        }
    }

    private fun escapeXml(input: String): String = input
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
