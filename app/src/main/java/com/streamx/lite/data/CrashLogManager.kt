package com.streamx.lite.data

import android.content.Context
import android.os.Build
import com.streamx.lite.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Privacy-safe, zero-Firebase local crash log recorder.
 * Stores up to [MAX_LOGS] stacktraces (capped at [MAX_LOG_BYTES] each) under `filesDir/crash_logs`
 * so users on TV Boxes or phones can inspect, share, or download crash reports via QR Code.
 */
object CrashLogManager {
    private const val DIR_NAME = "crash_logs"
    private const val MAX_LOGS = 10
    private const val MAX_LOG_BYTES = 32 * 1024

    data class CrashEntry(
        val fileName: String,
        val timestampMs: Long,
        val title: String,
        val content: String
    )

    private fun logsDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    fun recordCrash(context: Context, threadName: String, throwable: Throwable, nowMs: Long = System.currentTimeMillis()) {
        try {
            val dir = logsDir(context)
            val report = formatCrashReport(
                timestampMs = nowMs,
                versionName = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE,
                deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
                sdkInt = Build.VERSION.SDK_INT,
                abis = Build.SUPPORTED_ABIS?.joinToString(",").orEmpty(),
                threadName = threadName,
                throwable = throwable
            )
            val out = File(dir, "crash_${nowMs}.log")
            out.writeText(report, Charsets.UTF_8)
            pruneOldLogs(dir)
        } catch (_: Throwable) {
        }
    }

    internal fun formatCrashReport(
        timestampMs: Long,
        versionName: String,
        versionCode: Int,
        deviceModel: String,
        sdkInt: Int,
        abis: String,
        threadName: String,
        throwable: Throwable
    ): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        // Redact any accidental query password=... or /live/user/pass/ URLs from stacktrace messages
        val sanitizedStack = redactSensitiveUrls(sw.toString())
        val raw = buildString {
            appendLine("=== Welington IPTV Player Crash Report ===")
            appendLine("Date: ${fmt.format(Date(timestampMs))}")
            appendLine("Version: v$versionName ($versionCode)")
            appendLine("Device: $deviceModel (SDK $sdkInt | ABI: $abis)")
            appendLine("Thread: $threadName")
            appendLine("Summary: ${throwable.javaClass.name}: ${redactSensitiveUrls(throwable.message.orEmpty())}")
            appendLine("------------------------------------------")
            append(sanitizedStack)
        }
        return if (raw.length > MAX_LOG_BYTES) raw.take(MAX_LOG_BYTES) + "\n...[truncado]" else raw
    }

    internal fun redactSensitiveUrls(text: String): String {
        if (text.isEmpty()) return text
        return text
            .replace(Regex("""(password=)[^&\s]+""", RegexOption.IGNORE_CASE), "$1***")
            .replace(Regex("""(/(?:live|movie|series|timeshift)/[^/\s]+/)[^/\s]+(/)""", RegexOption.IGNORE_CASE), "$1***$2")
    }

    private fun pruneOldLogs(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        if (files.size > MAX_LOGS) {
            files.drop(MAX_LOGS).forEach { try { it.delete() } catch (_: Throwable) {} }
        }
    }

    fun getLogCount(context: Context): Int {
        return try {
            logsDir(context).listFiles { f -> f.isFile && f.name.endsWith(".log") }?.size ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    fun listLogs(context: Context): List<CrashEntry> {
        return try {
            val fmt = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())
            val files = logsDir(context).listFiles { f -> f.isFile && f.name.endsWith(".log") }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            files.map { f ->
                val text = try { f.readText(Charsets.UTF_8) } catch (_: Throwable) { "" }
                val summaryLine = text.lineSequence()
                    .firstOrNull { it.startsWith("Summary: ") }
                    ?.removePrefix("Summary: ")
                    ?.substringAfterLast('.')
                    ?.take(70)
                    .orEmpty()
                    .ifBlank { f.name }
                val ts = f.lastModified()
                CrashEntry(
                    fileName = f.name,
                    timestampMs = ts,
                    title = "${fmt.format(Date(ts))} • $summaryLine",
                    content = text
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun exportAllLogsText(context: Context): String {
        val logs = listLogs(context)
        if (logs.isEmpty()) return "Nenhum erro registrado no dispositivo."
        return logs.joinToString("\n\n==========================================\n\n") { it.content }
    }

    fun clearAllLogs(context: Context) {
        try {
            logsDir(context).listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }
}
