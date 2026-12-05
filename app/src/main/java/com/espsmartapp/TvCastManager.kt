package com.espsmartapp

import android.content.Context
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

data class DiscoveredTvDevice(
    val id: String,
    val friendlyName: String,
    val manufacturer: String,
    val ipAddress: String,
    val avTransportControlUrl: String
)

class TvCastManager(private val context: Context) {

    fun discoverSmartTvs(timeoutMs: Int = 3500): List<DiscoveredTvDevice> {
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
                "urn:schemas-upnp-org:device:MediaRenderer:1"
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

        return devices.distinctBy { it.avTransportControlUrl }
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

            if (controlUrl.isBlank()) return null

            val baseUri = URI(locationUrl)
            val resolvedControl = baseUri.resolve(controlUrl).toString()
            val hostIp = baseUri.host ?: locationUrl

            DiscoveredTvDevice(
                id = resolvedControl,
                friendlyName = friendlyName.ifBlank { "Smart TV ($hostIp)" },
                manufacturer = manufacturer.ifBlank { "DLNA / UPnP" },
                ipAddress = hostIp,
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

    fun play(device: DiscoveredTvDevice): Result<Unit> = runCatching {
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

    fun pause(device: DiscoveredTvDevice): Result<Unit> = runCatching {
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

    fun stop(device: DiscoveredTvDevice): Result<Unit> = runCatching {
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
