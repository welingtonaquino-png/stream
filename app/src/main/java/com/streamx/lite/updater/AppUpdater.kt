package com.streamx.lite.updater

import android.app.Activity
import android.content.Intent
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import com.google.gson.JsonParser
import com.streamx.lite.BuildConfig
import com.streamx.lite.model.UpdateInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import javax.net.ssl.SSLException

/**
 * Rate-limit-free Self-Updater:
 * 1. Fetches https://github.com/{repo}/releases/latest/download/version.json (no API 60 req/h limit!)
 * 2. Falls back to https://api.github.com/repos/{repo}/releases/latest
 * 3. Shows exact diagnostic error if offline, wrong TV Box clock (SSL), or no release yet
 */
class AppUpdater(
    private val activity: Activity,
    private val client: OkHttpClient
) {

    fun checkForUpdate(
        scope: CoroutineScope,
        repo: String,
        silentIfUpToDate: Boolean
    ) {
        if (repo.isBlank() || !repo.contains("/")) {
            if (!silentIfUpToDate) {
                Toast.makeText(activity, "Repositório de atualização não configurado.", Toast.LENGTH_SHORT).show()
            }
            return
        }

        scope.launch {
            val res = fetchLatestRelease(repo)
            res.onSuccess { info ->
                if (isNewerVersion(info.versionName, BuildConfig.VERSION_NAME)) {
                    showUpdateDialog(scope, info)
                } else if (!silentIfUpToDate) {
                    Toast.makeText(
                        activity,
                        "Você já está na versão mais recente (v${BuildConfig.VERSION_NAME}).",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                if (!silentIfUpToDate) {
                    Toast.makeText(
                        activity,
                        "Erro ao checar update: ${err.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private suspend fun fetchLatestRelease(repo: String): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        // Primary: direct version.json from latest release (bypasses GitHub API CGNAT rate limit)
        try {
            val directUrl = "https://github.com/$repo/releases/latest/download/version.json"
            val req = Request.Builder()
                .url(directUrl)
                .header("User-Agent", "StreamXLiteTV")
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    val obj = JsonParser.parseString(body).asJsonObject
                    val ver = obj.get("version")?.asString?.removePrefix("v")?.trim().orEmpty()
                    val apkUrl = obj.get("url")?.asString.orEmpty()
                    val notes = obj.get("notes")?.asString.orEmpty()
                    if (ver.isNotBlank() && apkUrl.isNotBlank()) {
                        return@withContext Result.success(UpdateInfo(ver, apkUrl, notes))
                    }
                }
            }
        } catch (ssl: SSLException) {
            return@withContext Result.failure(Exception("Erro SSL (verifique a data/hora da TV Box)"))
        } catch (_: Exception) {
            // Fall through to GitHub API fallback
        }

        // Fallback: GitHub Releases API
        try {
            val req = Request.Builder()
                .url("https://api.github.com/repos/$repo/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "StreamXLiteTV")
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val hint = when (resp.code) {
                        404 -> "Nenhuma Release publicada (HTTP 404)"
                        403 -> "Limite do GitHub atingido (HTTP 403)"
                        else -> "HTTP ${resp.code}"
                    }
                    return@withContext Result.failure(Exception(hint))
                }
                val body = resp.body?.string().orEmpty()
                val root = JsonParser.parseString(body).asJsonObject
                val tag = root.get("tag_name")?.asString?.removePrefix("v")?.trim().orEmpty()
                val notes = root.get("body")?.asString.orEmpty().trim()
                val assets = root.getAsJsonArray("assets")

                var apkUrl = ""
                if (assets != null) {
                    for (el in assets) {
                        val obj = el.asJsonObject
                        val name = obj.get("name")?.asString.orEmpty()
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = obj.get("browser_download_url")?.asString.orEmpty()
                            break
                        }
                    }
                }
                if (tag.isBlank() || apkUrl.isBlank()) {
                    return@withContext Result.failure(Exception("APK não encontrado na Release"))
                }
                Result.success(UpdateInfo(tag, apkUrl, notes))
            }
        } catch (ssl: SSLException) {
            Result.failure(Exception("Erro SSL (verifique a data/hora da TV Box)"))
        } catch (e: Exception) {
            Result.failure(Exception(e.message ?: "Sem conexão"))
        }
    }

    private fun showUpdateDialog(scope: CoroutineScope, info: UpdateInfo) {
        val msg = buildString {
            append("Nova versão disponível: v${info.versionName}\n")
            append("Versão atual: v${BuildConfig.VERSION_NAME}")
            if (info.releaseNotes.isNotBlank()) {
                append("\n\n${info.releaseNotes}")
            }
        }

        AlertDialog.Builder(activity)
            .setTitle("Atualização disponível")
            .setMessage(msg)
            .setPositiveButton("Atualizar agora") { _, _ ->
                downloadAndInstall(scope, info.downloadUrl)
            }
            .setNegativeButton("Depois", null)
            .show()
    }

    private fun downloadAndInstall(scope: CoroutineScope, apkUrl: String) {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 24)
        }
        val tvProgress = TextView(activity).apply {
            text = "Baixando atualização... 0%"
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        container.addView(tvProgress)
        container.addView(progressBar)

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Baixando StreamX TV")
            .setView(container)
            .setCancelable(false)
            .create()
        dialog.show()

        scope.launch {
            val apkFile = withContext(Dispatchers.IO) {
                try {
                    val req = Request.Builder()
                        .url(apkUrl)
                        .header("User-Agent", "StreamXLiteTV")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@withContext null
                        val body = resp.body ?: return@withContext null
                        val totalBytes = body.contentLength()
                        val outFile = File(activity.cacheDir, "StreamX-Lite-update.apk")
                        if (outFile.exists()) outFile.delete()

                        body.byteStream().use { input ->
                            FileOutputStream(outFile).use { output ->
                                val buf = ByteArray(8192)
                                var downloaded = 0L
                                var read: Int
                                var lastPct = -1
                                while (input.read(buf).also { read = it } != -1) {
                                    output.write(buf, 0, read)
                                    downloaded += read
                                    if (totalBytes > 0) {
                                        val pct = ((downloaded * 100) / totalBytes).toInt()
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            withContext(Dispatchers.Main) {
                                                progressBar.progress = pct
                                                tvProgress.text = "Baixando atualização... $pct%"
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        outFile
                    }
                } catch (_: Exception) {
                    null
                }
            }

            dialog.dismiss()
            if (apkFile == null || !apkFile.exists()) {
                Toast.makeText(activity, "Falha ao baixar atualização.", Toast.LENGTH_LONG).show()
                return@launch
            }
            installApk(apkFile)
        }
    }

    private fun installApk(apkFile: File) {
        try {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(activity, "Erro ao abrir instalador: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun isNewerVersion(remote: String, current: String): Boolean {
        val rParts = remote.split(".").map { it.toIntOrNull() ?: 0 }
        val cParts = current.split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (r > c) return true
            if (r < c) return false
        }
        return false
    }
}
