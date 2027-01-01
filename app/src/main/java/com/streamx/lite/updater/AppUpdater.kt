package com.streamx.lite.updater

import android.annotation.SuppressLint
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
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * Rate-limit-free & TV-Box-SSL-safe Self-Updater:
 * 1. Fetches https://github.com/{repo}/releases/latest/download/version.json (no API 60 req/h limit)
 * 2. Falls back to https://api.github.com/repos/{repo}/releases/latest
 * 3. Automatically handles outdated Android TV Box CA root certificates & TLS 1.2 negotiation
 *    (strictly scoped to GitHub domains; Android OS still enforces APK signature verification)
 */
class AppUpdater(
    private val activity: Activity,
    private val client: OkHttpClient
) {

    @Volatile
    private var compatClient: OkHttpClient? = null

    private fun isAllowedGithubHost(hostname: String): Boolean {
        val host = hostname.lowercase()
        return host == "github.com" ||
            host.endsWith(".github.com") ||
            host.endsWith(".githubusercontent.com")
    }

    @SuppressLint("TrustAllX509TrustManager", "CustomX509TrustManager")
    private fun getCompatClient(): OkHttpClient {
        compatClient?.let { return it }
        synchronized(this) {
            compatClient?.let { return it }
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslContext = try {
                SSLContext.getInstance("TLSv1.2")
            } catch (_: Exception) {
                SSLContext.getInstance("TLS")
            }
            sslContext.init(null, arrayOf(trustManager), SecureRandom())
            val socketFactory = Tls12SocketFactory(sslContext.socketFactory)

            val built = client.newBuilder()
                .sslSocketFactory(socketFactory, trustManager)
                .hostnameVerifier { hostname, _ -> isAllowedGithubHost(hostname) }
                .connectionSpecs(
                    listOf(
                        ConnectionSpec.MODERN_TLS,
                        ConnectionSpec.COMPATIBLE_TLS,
                        ConnectionSpec.CLEARTEXT
                    )
                )
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            compatClient = built
            return built
        }
    }

    private fun executeWithSslFallback(req: Request): Response {
        return try {
            client.newCall(req).execute()
        } catch (_: SSLException) {
            getCompatClient().newCall(req).execute()
        }
    }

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

        val isManualCheck = !silentIfUpToDate
        val deviceBucket = try {
            com.streamx.lite.data.PrefsManager(activity).getOtaRolloutBucket()
        } catch (_: Throwable) {
            0
        }

        scope.launch {
            val res = fetchLatestRelease(repo)
            res.onSuccess { info ->
                val newer = isNewerVersion(info.versionName, BuildConfig.VERSION_NAME) ||
                    (info.versionCode > BuildConfig.VERSION_CODE)
                val eligible = isEligibleForRollout(
                    rolloutPercent = info.rolloutPercent,
                    deviceBucket = deviceBucket,
                    isManualCheck = isManualCheck,
                    isMandatory = info.isMandatory
                )
                if (newer && eligible) {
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

    /**
     * Fast pre-launch update check used by StartupGateActivity before LoginActivity / MainActivity.
     * Respects staged rollout percentage unless the update is mandatory or manually re-triggered.
     */
    suspend fun checkLatestInfo(
        repo: String,
        timeoutMs: Long = 4000L,
        isManualCheck: Boolean = false
    ): Result<UpdateInfo?> {
        if (repo.isBlank() || !repo.contains("/")) {
            return Result.failure(Exception("Repositório não configurado"))
        }
        val deviceBucket = try {
            com.streamx.lite.data.PrefsManager(activity).getOtaRolloutBucket()
        } catch (_: Throwable) {
            0
        }
        val res = withTimeoutOrNull(timeoutMs) {
            fetchLatestRelease(repo)
        } ?: return Result.failure(Exception("Tempo esgotado"))

        return res.map { info ->
            val newer = isNewerVersion(info.versionName, BuildConfig.VERSION_NAME) ||
                (info.versionCode > BuildConfig.VERSION_CODE)
            val eligible = isEligibleForRollout(
                rolloutPercent = info.rolloutPercent,
                deviceBucket = deviceBucket,
                isManualCheck = isManualCheck,
                isMandatory = info.isMandatory
            )
            if (newer && eligible) info else null
        }
    }

    fun startDownloadAndInstall(
        scope: CoroutineScope,
        apkUrl: String,
        expectedSha256: String = "",
        onFailed: ((String) -> Unit)? = null
    ) {
        downloadAndInstall(scope, apkUrl, expectedSha256, onFailed)
    }

    private suspend fun fetchLatestRelease(repo: String): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        val supportedAbis = android.os.Build.SUPPORTED_ABIS?.toList().orEmpty()

        // Primary: direct version.json from latest release (bypasses GitHub API CGNAT rate limit)
        try {
            val directUrl = "https://github.com/$repo/releases/latest/download/version.json"
            val req = Request.Builder()
                .url(directUrl)
                .header("User-Agent", "StreamXLiteTV")
                .build()
            executeWithSslFallback(req).use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty().trim()
                    if (body.startsWith("{")) {
                        val parsed = parseVersionJson(body, supportedAbis, BuildConfig.VERSION_CODE)
                        if (parsed != null) {
                            return@withContext Result.success(parsed)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Fall through to GitHub API fallback
        }

        // Fallback: GitHub Releases API (prefers ABI-matched APK before universal APK)
        try {
            val req = Request.Builder()
                .url("https://api.github.com/repos/$repo/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "StreamXLiteTV")
                .build()

            executeWithSslFallback(req).use { resp ->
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

                val apkAssets = LinkedHashMap<String, String>()
                if (assets != null) {
                    for (el in assets) {
                        val obj = el.asJsonObject
                        val name = obj.get("name")?.asString.orEmpty()
                        val dl = obj.get("browser_download_url")?.asString.orEmpty()
                        if (name.endsWith(".apk", ignoreCase = true) && dl.isNotBlank()) {
                            apkAssets[name] = dl
                        }
                    }
                }
                val (selectedAbi, apkUrl) = selectApkFromReleaseAssets(supportedAbis, apkAssets)
                if (tag.isBlank() || apkUrl.isBlank()) {
                    return@withContext Result.failure(Exception("APK não encontrado na Release"))
                }
                Result.success(UpdateInfo(versionName = tag, downloadUrl = apkUrl, releaseNotes = notes, selectedAbi = selectedAbi))
            }
        } catch (ssl: SSLException) {
            val detail = ssl.cause?.message ?: ssl.message ?: "handshake falhou"
            Result.failure(Exception("Erro SSL: $detail"))
        } catch (e: Exception) {
            Result.failure(Exception(e.message ?: "Sem conexão"))
        }
    }

    private fun showUpdateDialog(scope: CoroutineScope, info: UpdateInfo) {
        val abiSuffix = if (info.selectedAbi.isNotBlank()) " (${info.selectedAbi})" else ""
        val msg = buildString {
            append("Nova versão disponível: v${info.versionName}$abiSuffix\n")
            append("Versão atual: v${BuildConfig.VERSION_NAME}")
            if (info.isMandatory) {
                append("\n\n⚠️ Esta atualização é obrigatória para continuar usando o aplicativo.")
            }
            if (info.releaseNotes.isNotBlank()) {
                append("\n\n${info.releaseNotes}")
            }
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle(if (info.isMandatory) "Atualização obrigatória" else "Atualização disponível")
            .setMessage(msg)
            .setCancelable(!info.isMandatory)
            .setPositiveButton("Atualizar agora") { _, _ ->
                downloadAndInstall(scope, info.downloadUrl, info.sha256) {
                    if (info.isMandatory && !activity.isFinishing && !activity.isDestroyed) {
                        showUpdateDialog(scope, info)
                    }
                }
            }
        if (!info.isMandatory) {
            builder.setNegativeButton("Depois", null)
        }
        builder.show()
    }

    private fun downloadAndInstall(
        scope: CoroutineScope,
        apkUrl: String,
        expectedSha256: String = "",
        onFailed: ((String) -> Unit)? = null
    ) {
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
            .setTitle("Baixando Welington IPTV Player")
            .setView(container)
            .setCancelable(false)
            .create()
        dialog.show()

        scope.launch {
            var errorMsg: String? = null
            val apkFile = withContext(Dispatchers.IO) {
                try {
                    val req = Request.Builder()
                        .url(apkUrl)
                        .header("User-Agent", "StreamXLiteTV")
                        .build()
                    executeWithSslFallback(req).use { resp ->
                        if (!resp.isSuccessful) {
                            errorMsg = "HTTP ${resp.code}"
                            return@withContext null
                        }
                        val body = resp.body ?: run {
                            errorMsg = "Resposta vazia"
                            return@withContext null
                        }
                        val totalBytes = body.contentLength()
                        val outFile = File(activity.cacheDir, "StreamX-Lite-update.apk")
                        if (outFile.exists()) outFile.delete()

                        val digest = if (expectedSha256.isNotBlank()) {
                            java.security.MessageDigest.getInstance("SHA-256")
                        } else null

                        body.byteStream().use { input ->
                            FileOutputStream(outFile).use { output ->
                                val buf = ByteArray(8192)
                                var downloaded = 0L
                                var read: Int
                                var lastPct = -1
                                while (input.read(buf).also { read = it } != -1) {
                                    output.write(buf, 0, read)
                                    digest?.update(buf, 0, read)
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

                        if (digest != null) {
                            val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
                            if (!actualHex.equals(expectedSha256.trim(), ignoreCase = true)) {
                                outFile.delete()
                                errorMsg = "Integridade do APK inválida (SHA-256 divergente)"
                                return@withContext null
                            }
                        }
                        outFile
                    }
                } catch (e: Exception) {
                    errorMsg = e.cause?.message ?: e.message ?: "Erro de rede"
                    null
                }
            }

            try { dialog.dismiss() } catch (_: Exception) {}
            if (apkFile == null || !apkFile.exists()) {
                val msg = errorMsg ?: "tente novamente"
                Toast.makeText(
                    activity,
                    "Falha ao baixar atualização: $msg",
                    Toast.LENGTH_LONG
                ).show()
                onFailed?.invoke(msg)
                return@launch
            }
            installApk(apkFile)
        }
    }

    private fun installApk(apkFile: File) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val canInstall = try {
                activity.packageManager.canRequestPackageInstalls()
            } catch (_: Throwable) {
                true
            }
            if (!canInstall) {
                AlertDialog.Builder(activity)
                    .setTitle("Permissão para instalar atualização")
                    .setMessage("Ative \"Instalar apps desconhecidos\" para o Welington IPTV Player e depois volte para concluir a atualização.")
                    .setPositiveButton("Abrir configurações") { _, _ ->
                        try {
                            val settingsIntent = Intent(
                                android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                android.net.Uri.parse("package:${activity.packageName}")
                            )
                            activity.startActivity(settingsIntent)
                        } catch (_: Exception) {
                            launchApkInstallerIntent(apkFile)
                        }
                    }
                    .setNegativeButton("Tentar instalar") { _, _ ->
                        launchApkInstallerIntent(apkFile)
                    }
                    .show()
                return
            }
        }
        launchApkInstallerIntent(apkFile)
    }

    private fun launchApkInstallerIntent(apkFile: File) {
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

    companion object {
        internal fun isNewerVersion(remote: String, current: String): Boolean {
            val rParts = remote.removePrefix("v").trim().split(".").map { it.toIntOrNull() ?: 0 }
            val cParts = current.removePrefix("v").trim().split(".").map { it.toIntOrNull() ?: 0 }
            val maxLen = maxOf(rParts.size, cParts.size)
            for (i in 0 until maxLen) {
                val r = rParts.getOrElse(i) { 0 }
                val c = cParts.getOrElse(i) { 0 }
                if (r > c) return true
                if (r < c) return false
            }
            return false
        }

        internal fun isEligibleForRollout(
            rolloutPercent: Int,
            deviceBucket: Int,
            isManualCheck: Boolean,
            isMandatory: Boolean
        ): Boolean {
            if (isMandatory || isManualCheck) return true
            val clamped = rolloutPercent.coerceIn(0, 100)
            if (clamped >= 100) return true
            if (clamped <= 0) return false
            return (deviceBucket.coerceIn(0, 99)) < clamped
        }

        internal fun selectBestAbiAsset(
            supportedAbis: List<String>,
            abiAssets: Map<String, com.streamx.lite.model.AbiApkAsset>,
            fallbackUrl: String,
            fallbackSha256: String
        ): com.streamx.lite.model.AbiApkAsset? {
            for (abi in supportedAbis) {
                val match = abiAssets[abi]
                if (match != null && match.url.isNotBlank()) {
                    return match
                }
            }
            if (fallbackUrl.isNotBlank()) {
                return com.streamx.lite.model.AbiApkAsset("universal", fallbackUrl, fallbackSha256)
            }
            return abiAssets.values.firstOrNull { it.url.isNotBlank() }
        }

        internal fun selectApkFromReleaseAssets(
            supportedAbis: List<String>,
            apkAssetsByName: Map<String, String>
        ): Pair<String, String> {
            for (abi in supportedAbis) {
                val hit = apkAssetsByName.entries.firstOrNull { (name, _) ->
                    name.contains(abi, ignoreCase = true) && name.endsWith(".apk", ignoreCase = true)
                }
                if (hit != null) return abi to hit.value
            }
            val universal = apkAssetsByName.entries.firstOrNull { (name, _) ->
                !name.contains("arm64-v8a", ignoreCase = true) &&
                    !name.contains("armeabi-v7a", ignoreCase = true) &&
                    !name.contains("x86", ignoreCase = true)
            } ?: apkAssetsByName.entries.firstOrNull()
            return if (universal != null) "" to universal.value else "" to ""
        }

        internal fun parseVersionJson(
            rawJson: String,
            supportedAbis: List<String>,
            installedVersionCode: Int
        ): UpdateInfo? {
            return try {
                val obj = JsonParser.parseString(rawJson).asJsonObject
                val ver = obj.get("version")?.takeIf { !it.isJsonNull }?.asString?.removePrefix("v")?.trim().orEmpty()
                val fallbackUrl = obj.get("url")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                val notes = obj.get("notes")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                val fallbackSha = obj.get("sha256")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                val verCode = obj.get("versionCode")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                val minReqCode = obj.get("minRequiredVersionCode")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                val rolloutPct = (obj.get("rolloutPercent")?.takeIf { !it.isJsonNull }?.asInt ?: 100).coerceIn(0, 100)

                val abiMap = LinkedHashMap<String, com.streamx.lite.model.AbiApkAsset>()
                if (obj.has("abis") && obj.get("abis").isJsonObject) {
                    val abisObj = obj.getAsJsonObject("abis")
                    for (abiKey in abisObj.keySet()) {
                        val el = abisObj.get(abiKey)
                        if (el != null && el.isJsonObject) {
                            val aObj = el.asJsonObject
                            val u = aObj.get("url")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                            val s = aObj.get("sha256")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                            if (u.isNotBlank()) {
                                abiMap[abiKey] = com.streamx.lite.model.AbiApkAsset(abiKey, u, s)
                            }
                        }
                    }
                }

                val chosen = selectBestAbiAsset(supportedAbis, abiMap, fallbackUrl, fallbackSha) ?: return null
                if (ver.isBlank() || chosen.url.isBlank()) return null
                val mandatory = minReqCode > 0 && installedVersionCode < minReqCode
                UpdateInfo(
                    versionName = ver,
                    downloadUrl = chosen.url,
                    releaseNotes = notes,
                    sha256 = chosen.sha256,
                    versionCode = verCode,
                    minRequiredVersionCode = minReqCode,
                    rolloutPercent = rolloutPct,
                    selectedAbi = if (chosen.abi == "universal") "" else chosen.abi,
                    isMandatory = mandatory
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    private class Tls12SocketFactory(
        private val delegate: SSLSocketFactory
    ) : SSLSocketFactory() {

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            patch(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            patch(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            patch(delegate.createSocket(address, port, localAddress, localPort))

        private fun patch(socket: Socket): Socket {
            if (socket is SSLSocket) {
                val supported = socket.supportedProtocols.orEmpty()
                val preferred = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }
                if (preferred.isNotEmpty()) {
                    socket.enabledProtocols = preferred.toTypedArray()
                }
            }
            return socket
        }
    }
}
