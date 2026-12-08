package com.yandex2sonora.app

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class SonoraWifiServer(
    private val pkg: BuiltSonoraPackage,
    private val onClientEvent: (String) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()

    var port: Int = 8765
        private set

    fun start(): String {
        if (running.get()) return buildUrl()
        var bound: ServerSocket? = null
        for (p in 8765..8775) {
            try {
                bound = ServerSocket(p)
                port = p
                break
            } catch (_: Exception) {
                // try next port
            }
        }
        val sock = bound ?: throw IllegalStateException("Не удалось открыть локальный порт Wi-Fi сервера")
        serverSocket = sock
        running.set(true)

        executor.execute {
            while (running.get()) {
                try {
                    val client = sock.accept()
                    executor.execute { handleClient(client) }
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    // keep accepting
                }
            }
        }
        return buildUrl()
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { executor.shutdownNow() }
    }

    fun buildUrl(): String {
        val ip = detectLocalIpv4() ?: "127.0.0.1"
        return "http://$ip:$port"
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 30_000
            val reader = BufferedReader(InputStreamReader(BufferedInputStream(client.getInputStream()), Charsets.UTF_8))
            val out = client.getOutputStream()

            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawPath = parts[1].substringBefore('?')

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            if (method == "OPTIONS") {
                writeSimpleResponse(out, 204, "No Content", "text/plain", ByteArray(0))
                return
            }

            when (rawPath) {
                "/", "/index.html" -> {
                    onClientEvent("iPhone открыл страницу передачи (${client.inetAddress.hostAddress})")
                    val html = buildPortalHtml().toByteArray(Charsets.UTF_8)
                    writeSimpleResponse(out, 200, "OK", "text/html; charset=utf-8", html)
                }
                "/api/status" -> {
                    val status = JSONObject().apply {
                        put("ok", true)
                        put("app", "Yandex2Sonora")
                        put("playlistsCount", pkg.playlistsCount)
                        put("totalTracksCount", pkg.totalTracksCount)
                        put("matchedTracksCount", pkg.matchedTracksCount)
                        put("includedAudioCount", pkg.includedAudioCount)
                        put("hasBundleZip", pkg.zipFile?.exists() == true)
                        put("bundleZipBytes", pkg.totalZipBytes)
                    }
                    writeSimpleResponse(out, 200, "OK", "application/json; charset=utf-8", status.toString().toByteArray(Charsets.UTF_8))
                }
                "/download/bundle.zip" -> {
                    val zf = pkg.zipFile
                    if (zf != null && zf.exists()) {
                        onClientEvent("Отправка sonora-bundle.zip (${formatMb(zf.length())}) на iPhone...")
                        streamFile(out, zf, "application/zip", "sonora-bundle.zip", headers["range"], method == "HEAD")
                    } else {
                        writeSimpleResponse(out, 404, "Not Found", "text/plain; charset=utf-8", "Пакет ZIP не сформирован".toByteArray())
                    }
                }
                "/download/export.json" -> {
                    onClientEvent("Отправка sonora-export.json на iPhone...")
                    streamFile(out, pkg.jsonFile, "application/json; charset=utf-8", "sonora-export.json", headers["range"], method == "HEAD")
                }
                "/download/export.csv" -> {
                    onClientEvent("Отправка yandex_music_sonora.csv на iPhone...")
                    streamFile(out, pkg.csvFile, "text/csv; charset=utf-8", "yandex_music_sonora.csv", headers["range"], method == "HEAD")
                }
                else -> {
                    writeSimpleResponse(out, 404, "Not Found", "text/plain; charset=utf-8", "Not found".toByteArray())
                }
            }
        }
    }

    private fun writeSimpleResponse(
        out: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray
    ) {
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun streamFile(
        out: OutputStream,
        file: File,
        contentType: String,
        downloadName: String,
        rangeHeader: String?,
        headOnly: Boolean
    ) {
        val totalLen = file.length()
        var start = 0L
        var end = totalLen - 1
        var isPartial = false

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val s = spec.substring(0, dash).toLongOrNull()
                val e = spec.substring(dash + 1).toLongOrNull()
                if (s != null) {
                    start = s.coerceIn(0L, (totalLen - 1).coerceAtLeast(0L))
                    end = (e ?: (totalLen - 1)).coerceIn(start, (totalLen - 1).coerceAtLeast(0L))
                    isPartial = true
                }
            }
        }

        val contentLen = if (totalLen == 0L) 0L else (end - start + 1)
        val header = buildString {
            if (isPartial) {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Range: bytes $start-$end/$totalLen\r\n")
            } else {
                append("HTTP/1.1 200 OK\r\n")
            }
            append("Content-Type: $contentType\r\n")
            append("Content-Length: $contentLen\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Disposition: attachment; filename=\"$downloadName\"\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (headOnly || contentLen <= 0L) {
            out.flush()
            return
        }

        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(65536)
            var remaining = contentLen
            while (remaining > 0) {
                val read = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (read <= 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
        }
        out.flush()
    }

    private fun buildPortalHtml(): String {
        val hasZip = pkg.zipFile?.exists() == true
        val zipSize = formatMb(pkg.totalZipBytes)
        val jsonSize = formatKb(pkg.jsonFile.length())
        return """
            <!DOCTYPE html>
            <html lang="ru">
            <head>
              <meta charset="UTF-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>Sonora Wi-Fi Перенос</title>
              <style>
                * { box-sizing: border-box; }
                body {
                  margin: 0; padding: 20px 16px 40px;
                  font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", sans-serif;
                  background: #09090d; color: #f5f5f7;
                }
                .wrap { max-width: 480px; margin: 0 auto; }
                .logo {
                  display: inline-flex; align-items: center; gap: 10px;
                  font-weight: 700; font-size: 22px; margin-bottom: 6px;
                }
                .dot {
                  width: 14px; height: 14px; border-radius: 50%;
                  background: linear-gradient(135deg, #ff375f, #ff9f0a);
                  box-shadow: 0 0 18px rgba(255,55,95,0.65);
                }
                .sub { color: #9a9aa8; font-size: 14px; margin: 0 0 18px; }
                .card {
                  background: #16161f; border: 1px solid rgba(255,255,255,0.08);
                  border-radius: 18px; padding: 16px; margin-bottom: 14px;
                }
                .stats { display: grid; grid-template-columns: repeat(3, 1fr); gap: 8px; text-align: center; }
                .stat-v { font-size: 22px; font-weight: 700; color: #fff; }
                .stat-l { font-size: 12px; color: #9a9aa8; margin-top: 2px; }
                .btn {
                  display: block; width: 100%; text-align: center; text-decoration: none;
                  padding: 15px 16px; border-radius: 14px; font-weight: 600; font-size: 16px;
                  margin-bottom: 10px;
                }
                .btn-primary {
                  background: linear-gradient(135deg, #ff375f, #ff6b4a); color: #fff;
                }
                .btn-secondary {
                  background: #242433; color: #f5f5f7; border: 1px solid rgba(255,255,255,0.08);
                }
                .btn-sonora {
                  background: rgba(48,209,88,0.16); color: #30d158; border: 1px solid rgba(48,209,88,0.35);
                }
                .steps { font-size: 14px; line-height: 1.55; color: #d0d0dc; margin: 0; padding-left: 18px; }
                .steps li { margin-bottom: 6px; }
                code { background: rgba(255,255,255,0.08); padding: 2px 6px; border-radius: 6px; font-size: 13px; }
              </style>
            </head>
            <body>
              <div class="wrap">
                <div class="logo"><span class="dot"></span>Sonora Wi-Fi Bridge</div>
                <p class="sub">Прямой перенос из Android на iPhone по локальному Wi-Fi</p>

                <div class="card">
                  <div class="stats">
                    <div><div class="stat-v">${pkg.playlistsCount}</div><div class="stat-l">Плейлистов</div></div>
                    <div><div class="stat-v">${pkg.totalTracksCount}</div><div class="stat-l">Треков ЯМ</div></div>
                    <div><div class="stat-v">${pkg.includedAudioCount}</div><div class="stat-l">Аудиофайлов</div></div>
                  </div>
                </div>

                <div class="card">
                  ${if (hasZip) """
                    <a class="btn btn-primary" href="/download/bundle.zip">
                      Скачать полный пакет (.zip • $zipSize)
                    </a>
                  """ else ""}
                  <a class="btn btn-secondary" href="/download/export.json">
                    Скачать только плейлисты и лайки (.json • $jsonSize)
                  </a>
                  <a class="btn btn-secondary" href="/download/export.csv">
                    Скачать таблицу треков (.csv)
                  </a>
                  <a class="btn btn-sonora" href="https://daraknoid.github.io/sonora/">
                    Открыть плеер Sonora →
                  </a>
                </div>

                <div class="card">
                  <ol class="steps">
                    <li>Нажми <b>«Скачать полный пакет»</b> — файл <code>sonora-bundle.zip</code> сохранится в «Файлы → Загрузки» на iPhone.</li>
                    <li>Открой <b>Sonora</b> (на экране «Домой» или по кнопке выше) → вкладка <b>«Перенос»</b>.</li>
                    <li>Нажми <b>«Загрузить пакет ZIP / JSON / CSV»</b> и выбери скачанный <code>sonora-bundle.zip</code>.</li>
                    <li>Sonora сама распакует все аудиофайлы, свяжет их с плейлистами, поставит ❤️ «Мне нравится» и настроит «Мою волну».</li>
                  </ol>
                </div>
              </div>
            </body>
            </html>
        """.trimIndent()
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) String.format(java.util.Locale.US, "%.2f ГБ", mb / 1024.0)
        else String.format(java.util.Locale.US, "%.1f МБ", mb)
    }

    private fun formatKb(bytes: Long): String {
        return String.format(java.util.Locale.US, "%.1f КБ", bytes / 1024.0)
    }

    companion object {
        fun detectLocalIpv4(): String? {
            return runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                val candidates = mutableListOf<Pair<Int, String>>()
                for (ni in ifaces) {
                    if (!ni.isUp || ni.isLoopback) continue
                    val name = ni.name.lowercase()
                    val priority = when {
                        name.startsWith("wlan") -> 1
                        name.startsWith("ap") || name.startsWith("swlan") -> 2
                        name.startsWith("eth") -> 3
                        else -> 5
                    }
                    for (addr in ni.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                                candidates.add(priority to ip)
                            }
                        }
                    }
                }
                candidates.minByOrNull { it.first }?.second
            }.getOrNull()
        }
    }
}
