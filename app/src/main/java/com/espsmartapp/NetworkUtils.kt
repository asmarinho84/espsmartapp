package com.espsmartapp

import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL

enum class StreamFormat(val mimeType: String) {
    HLS("application/x-mpegURL"),
    MP4("video/mp4")
}

object NetworkUtils {

    fun getLocalWifiIpv4(): String {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
        for (intf in interfaces) {
            if (!intf.isUp || intf.isLoopback) continue
            for (addr in intf.inetAddresses) {
                if (!addr.isLoopbackAddress && addr is Inet4Address) {
                    val ip = addr.hostAddress ?: continue
                    if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                        return ip
                    }
                }
            }
        }
        return "127.0.0.1"
    }

    fun detectStreamFormat(urlString: String, headers: Map<String, String> = emptyMap()): StreamFormat {
        if (urlString.contains(".m3u8", ignoreCase = true)) return StreamFormat.HLS

        return try {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Range", "bytes=0-1023")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }

            val contentType = conn.contentType?.lowercase().orEmpty()
            if (contentType.contains("mpegurl") || contentType.contains("m3u8")) {
                conn.disconnect()
                return StreamFormat.HLS
            }

            val buffer = ByteArray(512)
            val bytesRead = conn.inputStream.use { it.read(buffer) }
            conn.disconnect()

            if (bytesRead > 0) {
                val headText = String(buffer, 0, bytesRead, Charsets.UTF_8)
                if (headText.trimStart().startsWith("#EXTM3U")) {
                    return StreamFormat.HLS
                }
            }
            StreamFormat.MP4
        } catch (_: Exception) {
            StreamFormat.MP4
        }
    }
}
