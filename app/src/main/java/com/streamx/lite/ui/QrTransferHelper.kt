package com.streamx.lite.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.model.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Shared local Wi-Fi QR Code pairing helper used by both LoginActivity and MainActivity.
 */
object QrTransferHelper {

    data class QrEndpoint(
        val host: String,
        val port: Int,
        val token: String
    ) {
        fun exportUrl(): String = "http://$host:$port/export?t=$token"
        fun pairPostUrl(): String = "http://$host:$port/pair"
    }

    data class PullResult(
        val credentials: Credentials?,
        val syncedCount: Int
    )

    fun parseQrEndpoint(scannedUrl: String): QrEndpoint? {
        if (!scannedUrl.startsWith("http://")) return null
        val uri = try {
            Uri.parse(scannedUrl)
        } catch (_: Exception) {
            return null
        }
        val host = uri.host.orEmpty()
        val port = uri.port
        val token = uri.getQueryParameter("t").orEmpty()
        if (host.isBlank() || port <= 0 || token.isBlank()) return null
        return QrEndpoint(host, port, token)
    }

    fun pullFromTvSync(client: OkHttpClient, db: IptvDatabase, endpoint: QrEndpoint): PullResult {
        val req = Request.Builder().url(endpoint.exportUrl()).get().build()
        val body = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("A TV Box não possui conta ativa ou recusou a conexão (${resp.code}).")
            }
            resp.body?.string().orEmpty()
        }
        val obj = JSONObject(body)
        val mode = obj.optString("mode", "xtream")
        val server = obj.optString("server").trim()
        val user = obj.optString("username").trim()
        val pass = obj.optString("password").trim()
        val syncData = obj.optJSONObject("sync_data")

        val newCreds = when {
            mode == "m3u" || user == Credentials.M3U_USER_SENTINEL -> {
                if (server.isBlank()) null else Credentials.forM3u(server)
            }
            server.isNotBlank() && user.isNotBlank() && pass.isNotBlank() -> {
                Credentials(server, user, pass)
            }
            else -> null
        }

        val syncedCount = syncData?.let { db.importUserStateJson(it) } ?: 0
        return PullResult(newCreds, syncedCount)
    }

    fun buildQrDialogView(context: Context, qrBitmap: Bitmap, helpText: String): View {
        val dp = context.resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val qrSize = (220 * dp).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
        }

        val ivQr = ImageView(context).apply {
            setImageBitmap(qrBitmap)
            setBackgroundColor(Color.WHITE)
            val qrPad = (8 * dp).toInt()
            setPadding(qrPad, qrPad, qrPad, qrPad)
            layoutParams = LinearLayout.LayoutParams(qrSize, qrSize)
        }

        val tvHelp = TextView(context).apply {
            text = helpText
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, (14 * dp).toInt(), 0, 0)
        }

        container.addView(ivQr)
        container.addView(tvHelp)
        return container
    }
}
