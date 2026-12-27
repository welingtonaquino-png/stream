package com.streamx.lite.net

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.streamx.lite.model.Credentials
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Collections

/**
 * Lightweight 100% local Wi-Fi HTTP server used by the TV Box on the Login screen
 * to receive Xtream Codes credentials from the mobile app (or a local phone browser)
 * via QR Code — no external cloud server needed.
 */
class QrPairingServer(
    private val onCredentialsReceived: (Credentials) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private var workerThread: Thread? = null
    @Volatile
    private var running = false

    val token: String = generateToken()
    var localIp: String = ""
        private set
    var port: Int = 0
        private set

    fun start(): String? {
        stop()
        val ip = getLocalIpv4Address() ?: return null
        val ss = try {
            ServerSocket(0)
        } catch (_: Exception) {
            return null
        }
        serverSocket = ss
        localIp = ip
        port = ss.localPort
        running = true

        workerThread = Thread({
            while (running) {
                val client = try {
                    ss.accept()
                } catch (_: Exception) {
                    break
                }
                handleClient(client)
            }
        }, "QrPairingServer").apply {
            isDaemon = true
            start()
        }

        return "http://$localIp:$port/pair?t=$token"
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        workerThread = null
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 5000
            val input = BufferedInputStream(socket.getInputStream())
            val headerBytes = ByteArrayOutputStream()
            var prev3 = 0
            var prev2 = 0
            var prev1 = 0
            var b: Int
            while (headerBytes.size() < 16384) {
                b = input.read()
                if (b == -1) break
                headerBytes.write(b)
                if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                    break
                }
                prev3 = prev2
                prev2 = prev1
                prev1 = b
            }

            val headerText = headerBytes.toString("UTF-8")
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty()
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0).orEmpty().uppercase()
            val path = parts.getOrNull(1).orEmpty()

            var contentLength = 0
            var contentType = ""
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim().lowercase()
                    val v = line.substring(idx + 1).trim()
                    if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                    if (k == "content-type") contentType = v.lowercase()
                }
            }

            if (method == "GET" && path.startsWith("/pair")) {
                writeResponse(socket, 200, "text/html; charset=utf-8", buildFallbackHtml())
                return
            }

            if (method == "POST" && path.startsWith("/pair")) {
                val bodyBuf = ByteArray(contentLength.coerceIn(0, 16384))
                var readTotal = 0
                while (readTotal < bodyBuf.size) {
                    val r = input.read(bodyBuf, readTotal, bodyBuf.size - readTotal)
                    if (r <= 0) break
                    readTotal += r
                }
                val body = String(bodyBuf, 0, readTotal, Charsets.UTF_8)

                val parsed = parseCredentials(body, contentType)
                if (parsed == null) {
                    writeResponse(socket, 400, "application/json", """{"ok":false,"error":"invalid_payload"}""")
                    return
                }
                val (reqToken, creds) = parsed
                if (reqToken != token) {
                    writeResponse(socket, 403, "application/json", """{"ok":false,"error":"invalid_token"}""")
                    return
                }

                val isBrowserForm = contentType.contains("application/x-www-form-urlencoded")
                if (isBrowserForm) {
                    writeResponse(
                        socket,
                        200,
                        "text/html; charset=utf-8",
                        "<html><body style='background:#0d1321;color:#fff;font-family:sans-serif;text-align:center;padding:40px'><h2>Dados enviados para a TV!</h2><p>Pode fechar esta página.</p></body></html>"
                    )
                } else {
                    writeResponse(socket, 200, "application/json", """{"ok":true}""")
                }

                Handler(Looper.getMainLooper()).post {
                    onCredentialsReceived(creds)
                }
                return
            }

            writeResponse(socket, 404, "text/plain", "Not Found")
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun parseCredentials(body: String, contentType: String): Pair<String, Credentials>? {
        return try {
            val reqToken: String
            var server: String
            val username: String
            val password: String

            if (contentType.contains("application/x-www-form-urlencoded") || !body.trim().startsWith("{")) {
                val map = mutableMapOf<String, String>()
                for (pair in body.split("&")) {
                    val eq = pair.indexOf('=')
                    if (eq > 0) {
                        val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                        val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                        map[k] = v
                    }
                }
                reqToken = map["token"].orEmpty().trim()
                server = map["server"].orEmpty().trim()
                username = map["username"].orEmpty().trim()
                password = map["password"].orEmpty().trim()
            } else {
                val obj = JSONObject(body)
                reqToken = obj.optString("token").trim()
                server = obj.optString("server").trim()
                username = obj.optString("username").trim()
                password = obj.optString("password").trim()
            }

            if (server.isEmpty() || username.isEmpty() || password.isEmpty()) return null
            if (!server.startsWith("http://") && !server.startsWith("https://")) {
                server = "http://$server"
            }
            reqToken to Credentials(server, username, password)
        } catch (_: Exception) {
            null
        }
    }

    private fun writeResponse(socket: Socket, code: Int, contentType: String, body: String) {
        val statusText = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            else -> "Not Found"
        }
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $code $statusText\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bodyBytes)
        out.flush()
    }

    private fun buildFallbackHtml(): String {
        return """
            <!DOCTYPE html>
            <html lang="pt-BR">
            <head>
              <meta charset="utf-8"/>
              <meta name="viewport" content="width=device-width,initial-scale=1"/>
              <title>Welington IPTV — Conectar TV</title>
              <style>
                body{background:#0d1321;color:#f1f5f9;font-family:sans-serif;padding:24px;max-width:420px;margin:auto}
                h2{color:#38bdf8;margin-bottom:6px}
                p{color:#94a3b8;font-size:14px}
                input,button{width:100%;box-sizing:border-box;padding:12px;margin-top:10px;border-radius:8px;border:1px solid #334155;font-size:15px}
                input{background:#1e293b;color:#fff}
                button{background:#0284c7;color:#fff;font-weight:bold;border:none;margin-top:16px}
              </style>
            </head>
            <body>
              <h2>Welington IPTV Player</h2>
              <p>Envie os dados Xtream Codes para preencher na TV automaticamente:</p>
              <form method="POST" action="/pair">
                <input type="hidden" name="token" value="$token"/>
                <input name="server" placeholder="URL do servidor (ex: http://servidor:8080)" required/>
                <input name="username" placeholder="Usuário" required/>
                <input name="password" type="password" placeholder="Senha" required/>
                <button type="submit">Enviar para a TV</button>
              </form>
            </body>
            </html>
        """.trimIndent()
    }

    companion object {
        private fun generateToken(): String {
            val chars = "abcdefghjkmnpqrstuvwxyz23456789"
            val rnd = SecureRandom()
            return buildString {
                repeat(10) { append(chars[rnd.nextInt(chars.length)]) }
            }
        }

        fun getLocalIpv4Address(): String? {
            try {
                val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
                var fallback: String? = null
                for (ni in interfaces) {
                    if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                    for (addr in Collections.list(ni.inetAddresses)) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                                return ip
                            }
                            if (fallback == null) fallback = ip
                        }
                    }
                }
                return fallback
            } catch (_: Exception) {
                return null
            }
        }

        fun generateQrBitmap(content: String, sizePx: Int = 440): Bitmap {
            val hints = mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.MARGIN to 2
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val pixels = IntArray(sizePx * sizePx)
            for (y in 0 until sizePx) {
                val offset = y * sizePx
                for (x in 0 until sizePx) {
                    pixels[offset + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
                }
            }
            return Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565).apply {
                setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
            }
        }
    }
}
