package com.espsmartapp

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class LocalMirrorProxyServer(
    private val context: Context,
    private val port: Int = 8766
) {
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()
    private val sources = ConcurrentHashMap<String, MirrorSource>()

    @Volatile
    private var isRunning = false

    fun start() {
        if (isRunning) return
        isRunning = true
        executor.execute {
            try {
                serverSocket = ServerSocket(port).apply { reuseAddress = true }
                while (isRunning) {
                    val client = serverSocket?.accept() ?: break
                    executor.execute { handleClient(client) }
                }
            } catch (_: Exception) {
                isRunning = false
            }
        }
    }

    fun stop() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        sources.clear()
    }

    fun registerSource(source: MirrorSource): String {
        if (!isRunning) start()
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        sources[token] = source
        val localIp = NetworkUtils.getLocalWifiIpv4()
        return "http://$localIp:$port/play/$token"
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            try {
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return

                val pathWithQuery = parts[1]
                val requestHeaders = mutableMapOf<String, String>()
                var line: String?
                while (reader.readLine().also { line = it } != null && line!!.isNotEmpty()) {
                    val idx = line!!.indexOf(':')
                    if (idx > 0) {
                        val key = line!!.substring(0, idx).trim().lowercase()
                        val value = line!!.substring(idx + 1).trim()
                        requestHeaders[key] = value
                    }
                }

                val out = BufferedOutputStream(client.getOutputStream())
                when {
                    pathWithQuery.startsWith("/play/") -> {
                        val token = pathWithQuery.removePrefix("/play/").substringBefore("?")
                        val source = sources[token]
                        if (source == null) {
                            sendError(out, 404, "Not Found")
                        } else {
                            serveRegisteredSource(token, source, requestHeaders["range"], out)
                        }
                    }
                    pathWithQuery.startsWith("/seg?") -> {
                        val query = pathWithQuery.substringAfter("?")
                        val params = parseQuery(query)
                        val token = params["token"].orEmpty()
                        val targetUrl = params["url"]?.let { URLDecoder.decode(it, "UTF-8") }
                        val source = sources[token] as? MirrorSource.RemoteUrl

                        if (targetUrl.isNullOrBlank()) {
                            sendError(out, 400, "Bad Request")
                        } else {
                            serveRemoteStream(targetUrl, source?.headers.orEmpty(), requestHeaders["range"], out)
                        }
                    }
                    else -> sendError(out, 404, "Not Found")
                }
                out.flush()
            } catch (_: Exception) {
            }
        }
    }

    private fun serveRegisteredSource(
        token: String,
        source: MirrorSource,
        rangeHeader: String?,
        out: OutputStream
    ) {
        when (source) {
            is MirrorSource.LocalUri -> serveLocalUri(source.uri, source.mimeType, rangeHeader, out)
            is MirrorSource.RemoteUrl -> {
                val format = NetworkUtils.detectStreamFormat(source.url, source.headers)
                if (format == StreamFormat.HLS) {
                    serveRewrittenHlsPlaylist(token, source.url, source.headers, out)
                } else {
                    serveRemoteStream(source.url, source.headers, rangeHeader, out)
                }
            }
        }
    }

    private fun serveRewrittenHlsPlaylist(
        token: String,
        playlistUrl: String,
        headers: Map<String, String>,
        out: OutputStream
    ) {
        val conn = (URL(playlistUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }

        if (conn.responseCode !in 200..299) {
            sendError(out, conn.responseCode, "Upstream Playlist Error")
            conn.disconnect()
            return
        }

        val baseUri = URI(conn.url.toString())
        val localIp = NetworkUtils.getLocalWifiIpv4()
        val rawLines = conn.inputStream.bufferedReader(Charsets.UTF_8).readLines()
        conn.disconnect()

        val rewritten = buildString {
            for (rawLine in rawLines) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    if (trimmed.contains("URI=\"")) {
                        val updatedTag = Regex("URI=\"([^\"]+)\"").replace(trimmed) { match ->
                            val resolved = baseUri.resolve(match.groupValues[1]).toString()
                            val encoded = URLEncoder.encode(resolved, "UTF-8")
                            "URI=\"http://$localIp:$port/seg?token=$token&url=$encoded\""
                        }
                        appendLine(updatedTag)
                    } else {
                        appendLine(rawLine)
                    }
                } else {
                    val resolvedSegmentUrl = baseUri.resolve(trimmed).toString()
                    val encoded = URLEncoder.encode(resolvedSegmentUrl, "UTF-8")
                    appendLine("http://$localIp:$port/seg?token=$token&url=$encoded")
                }
            }
        }.toByteArray(Charsets.UTF_8)

        val responseHeader = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/vnd.apple.mpegurl\r\n")
            append("Content-Length: ${rewritten.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(responseHeader.toByteArray(Charsets.UTF_8))
        out.write(rewritten)
    }

    private fun serveRemoteStream(
        targetUrl: String,
        headers: Map<String, String>,
        rangeHeader: String?,
        out: OutputStream
    ) {
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 15000
            if (!rangeHeader.isNullOrBlank()) {
                setRequestProperty("Range", rangeHeader)
            }
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }

        val statusCode = conn.responseCode
        val contentType = conn.contentType ?: "video/mp4"
        val contentLength = conn.contentLengthLong
        val contentRange = conn.getHeaderField("Content-Range")

        val responseHeader = buildString {
            append("HTTP/1.1 $statusCode ${if (statusCode == 206) "Partial Content" else "OK"}\r\n")
            append("Content-Type: $contentType\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (contentLength >= 0) append("Content-Length: $contentLength\r\n")
            if (!contentRange.isNullOrBlank()) append("Content-Range: $contentRange\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(responseHeader.toByteArray(Charsets.UTF_8))

        val input = if (statusCode in 200..299) conn.inputStream else conn.errorStream
        input?.use { copyStream(it, out) }
        conn.disconnect()
    }

    private fun serveLocalUri(uri: Uri, mimeType: String, rangeHeader: String?, out: OutputStream) {
        val totalSize = getUriSize(uri)
        if (totalSize <= 0L) {
            sendError(out, 404, "File Empty or Unreadable")
            return
        }

        var start = 0L
        var end = totalSize - 1
        var isPartial = false

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            isPartial = true
            val rangeSpec = rangeHeader.removePrefix("bytes=").split("-")
            start = rangeSpec[0].toLongOrNull() ?: 0L
            if (rangeSpec.size > 1 && rangeSpec[1].isNotEmpty()) {
                end = rangeSpec[1].toLongOrNull() ?: (totalSize - 1)
            }
        }

        val length = (end - start) + 1
        val header = buildString {
            if (isPartial) {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Range: bytes $start-$end/$totalSize\r\n")
            } else {
                append("HTTP/1.1 200 OK\r\n")
            }
            append("Content-Type: $mimeType\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: $length\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.UTF_8))

        context.contentResolver.openInputStream(uri)?.use { rawIn ->
            val buffered = BufferedInputStream(rawIn)
            var skipped = 0L
            while (skipped < start) {
                val s = buffered.skip(start - skipped)
                if (s <= 0) break
                skipped += s
            }
            copyStreamLimited(buffered, out, length)
        }
    }

    private fun getUriSize(uri: Uri): Long {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0) return cursor.getLong(idx)
            }
        }
        return context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        var read: Int
        while (input.read(buffer).also { read = it } != -1) {
            output.write(buffer, 0, read)
        }
    }

    private fun copyStreamLimited(input: InputStream, output: OutputStream, bytesToCopy: Long) {
        val buffer = ByteArray(16 * 1024)
        var remaining = bytesToCopy
        while (remaining > 0) {
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read == -1) break
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun parseQuery(query: String): Map<String, String> =
        query.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) pair.substring(0, idx) to pair.substring(idx + 1) else null
        }.toMap()

    private fun sendError(out: OutputStream, code: Int, message: String) {
        val body = message.toByteArray(Charsets.UTF_8)
        val resp = "HTTP/1.1 $code $message\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(resp.toByteArray(Charsets.UTF_8))
        out.write(body)
    }
}
