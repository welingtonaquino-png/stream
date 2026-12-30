package com.streamx.lite.data

import android.content.Context
import android.util.Xml
import com.streamx.lite.model.EpgNowNext
import com.streamx.lite.model.EpgProgram
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * Lightweight, TV-Box-safe streaming XMLTV EPG fallback engine.
 * - Uses verified Brazilian XMLTV feeds (epgshare01 BR1 + EPG-Scrapper-BR) plus optional user XMLTV URL.
 * - Downloads to disk cache at most once every 6 hours.
 * - Streams via XmlPullParser, retaining only programs within [-2h, +26h] to keep RAM usage tiny.
 * - Matches IPTV channel names cleanly by stripping quality/provider tags and accents.
 */
object XmltvEpgFallback {

    private val BUILTIN_SOURCES = listOf(
        "https://epgshare01.online/epgshare01/epg_ripper_BR1.xml.gz",
        "https://raw.githubusercontent.com/marcoshimselfxd/EPG-Scrapper-BR/main/epg.xml"
    )

    private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L
    private const val WINDOW_PAST_MS = 2L * 60L * 60L * 1000L
    private const val WINDOW_FUTURE_MS = 26L * 60L * 60L * 1000L

    private var appContext: Context? = null
    private var httpClient: OkHttpClient? = null

    // xmltv channelId -> sorted list of today's programs
    private val programsByChannelId = ConcurrentHashMap<String, MutableList<EpgProgram>>()
    // normalized channel name -> xmltv channelId
    private val nameToChannelId = ConcurrentHashMap<String, String>()
    // cache of IPTV raw channel name -> resolved xmltv channelId ("" = miss)
    private val resolvedNameCache = ConcurrentHashMap<String, String>()

    private val isLoading = AtomicBoolean(false)
    @Volatile
    private var lastLoadedAtMs: Long = 0L
    @Volatile
    private var loadedSourceCount: Int = 0

    private val TAG_STRIP_REGEX = Regex(
        """(?i)(?:^\s*(?:BR|BRA|PT|TV|CANAL)\s*[|:\-]\s*|\b(?:FHD|UHD|4K|8K|HD|SD|H265|H\.265|HEVC|60FPS|30FPS|LEG|DUB|DUAL|BACKUP|ALT|OPC|OPCAO|OPÇÃO|24H|BRASIL|BR)\b|\[[^\]]*\]|\([^)]*\)|[|_•·/]+)"""
    )
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9 ]+")
    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val ACCENT_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")

    fun init(context: Context, client: OkHttpClient) {
        appContext = context.applicationContext
        httpClient = client
        warmUpAsync(force = false)
    }

    fun warmUpAsync(force: Boolean = false, onDone: ((String) -> Unit)? = null) {
        val ctx = appContext ?: return
        val prefs = PrefsManager(ctx)
        if (!prefs.isExternalEpgEnabled()) {
            onDone?.invoke("EPG externo desativado")
            return
        }
        if (!force && lastLoadedAtMs > 0L && (System.currentTimeMillis() - lastLoadedAtMs) < CACHE_TTL_MS && programsByChannelId.isNotEmpty()) {
            onDone?.invoke(getStatusSummary())
            return
        }
        if (!isLoading.compareAndSet(false, true)) {
            onDone?.invoke("Atualização de EPG já em andamento...")
            return
        }
        Thread {
            try {
                loadAllSourcesSync(ctx, force)
            } catch (_: Throwable) {
            } finally {
                isLoading.set(false)
                onDone?.invoke(getStatusSummary())
            }
        }.start()
    }

    fun getStatusSummary(): String {
        val ctx = appContext ?: return "Inativo"
        if (!PrefsManager(ctx).isExternalEpgEnabled()) return "Desativado"
        if (isLoading.get()) return "Atualizando..."
        val chCount = programsByChannelId.size
        if (chCount == 0) return "Aguardando carga"
        var progCount = 0
        for (v in programsByChannelId.values) progCount += v.size
        return "$chCount canais • $progCount prog."
    }

    fun getNowNext(channelName: String): EpgNowNext? {
        val ctx = appContext ?: return null
        if (!PrefsManager(ctx).isExternalEpgEnabled()) return null
        if (channelName.isBlank()) return null

        if (programsByChannelId.isEmpty() && !isLoading.get()) {
            warmUpAsync(force = false)
            return null
        }

        val chId = resolveChannelId(channelName) ?: return null
        val list = programsByChannelId[chId] ?: return null
        if (list.isEmpty()) return null

        val nowMs = System.currentTimeMillis()
        var nowProg: EpgProgram? = null
        var nextProg: EpgProgram? = null
        for (i in list.indices) {
            val p = list[i]
            if (p.startMs <= nowMs && p.endMs > nowMs) {
                nowProg = p
                nextProg = list.getOrNull(i + 1)
                break
            } else if (p.startMs > nowMs) {
                nextProg = p
                break
            }
        }
        if (nowProg == null && nextProg == null) return null
        return EpgNowNext(nowProg, nextProg)
    }

    fun refreshSync(context: Context, client: OkHttpClient): String {
        appContext = context.applicationContext
        httpClient = client
        if (!PrefsManager(context).isExternalEpgEnabled()) return "Desativado"
        if (!isLoading.compareAndSet(false, true)) return getStatusSummary()
        return try {
            loadAllSourcesSync(context.applicationContext, force = true)
            getStatusSummary()
        } catch (_: Throwable) {
            getStatusSummary()
        } finally {
            isLoading.set(false)
        }
    }

    fun getFullDay(channelName: String, includeArchive: Boolean = false): List<EpgProgram> {
        val ctx = appContext ?: return emptyList()
        if (!PrefsManager(ctx).isExternalEpgEnabled()) return emptyList()
        if (channelName.isBlank()) return emptyList()

        if (programsByChannelId.isEmpty() && !isLoading.get()) {
            warmUpAsync(force = false)
            return emptyList()
        }

        val chId = resolveChannelId(channelName) ?: return emptyList()
        val list = programsByChannelId[chId] ?: return emptyList()
        val nowMs = System.currentTimeMillis()
        val minEndMs = if (includeArchive) nowMs - WINDOW_PAST_MS else nowMs - 30 * 60_000L
        val cap = if (includeArchive) 40 else 24
        return list.filter { it.endMs >= minEndMs }.take(cap)
    }

    private fun loadAllSourcesSync(ctx: Context, force: Boolean) {
        val client = httpClient ?: return
        val prefs = PrefsManager(ctx)
        val urls = ArrayList<String>()
        val custom = prefs.getCustomEpgUrl()
        if (custom.startsWith("http://") || custom.startsWith("https://")) {
            urls.add(custom)
        }
        urls.addAll(BUILTIN_SOURCES)

        val cacheDir = File(ctx.cacheDir, "xmltv_epg")
        if (!cacheDir.exists()) cacheDir.mkdirs()

        val tempPrograms = HashMap<String, MutableList<EpgProgram>>()
        val tempNames = HashMap<String, String>()
        var okSources = 0

        urls.forEachIndexed { idx, url ->
            try {
                val file = File(cacheDir, "epg_src_$idx.dat")
                val stale = force || !file.exists() || file.length() < 512L ||
                    (System.currentTimeMillis() - file.lastModified()) > CACHE_TTL_MS
                if (stale) {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "WelingtonIPTV/4.9")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body
                            if (body != null) {
                                val tmp = File(cacheDir, "epg_src_${idx}.tmp")
                                body.byteStream().use { input ->
                                    FileOutputStream(tmp).use { output ->
                                        input.copyTo(output, bufferSize = 32 * 1024)
                                    }
                                }
                                if (tmp.length() > 512L) {
                                    if (file.exists()) file.delete()
                                    tmp.renameTo(file)
                                } else {
                                    tmp.delete()
                                }
                            }
                        }
                    }
                }
                if (file.exists() && file.length() > 512L) {
                    parseXmltvFile(file, "s${idx}_", tempNames, tempPrograms)
                    okSources++
                }
            } catch (_: Throwable) {
            }
        }

        if (tempPrograms.isNotEmpty()) {
            for (list in tempPrograms.values) {
                list.sortBy { it.startMs }
            }
            programsByChannelId.clear()
            programsByChannelId.putAll(tempPrograms)
            nameToChannelId.clear()
            nameToChannelId.putAll(tempNames)
            resolvedNameCache.clear()
            loadedSourceCount = okSources
            lastLoadedAtMs = System.currentTimeMillis()
        }
    }

    private fun openAutoDecompress(file: File): InputStream {
        val bis = BufferedInputStream(FileInputStream(file), 32 * 1024)
        bis.mark(4)
        val b1 = bis.read()
        val b2 = bis.read()
        bis.reset()
        return if (b1 == 0x1F && b2 == 0x8B) {
            GZIPInputStream(bis, 32 * 1024)
        } else {
            bis
        }
    }

    private fun parseXmltvFile(
        file: File,
        prefix: String,
        namesOut: MutableMap<String, String>,
        progsOut: MutableMap<String, MutableList<EpgProgram>>
    ) {
        val nowMs = System.currentTimeMillis()
        val minMs = nowMs - WINDOW_PAST_MS
        val maxMs = nowMs + WINDOW_FUTURE_MS
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

        openAutoDecompress(file).use { stream ->
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(stream, "UTF-8")

            var eventType = parser.eventType
            var curChannelId: String? = null
            var inProgramme = false
            var progChId: String? = null
            var progStartMs = 0L
            var progEndMs = 0L
            var progTitle = ""
            var progDesc = ""

            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "channel" -> {
                                val rawId = parser.getAttributeValue(null, "id")?.trim().orEmpty()
                                if (rawId.isNotEmpty()) {
                                    curChannelId = prefix + rawId
                                    val normId = normalizeName(rawId.substringBefore("."))
                                    if (normId.length >= 2 && !namesOut.containsKey(normId)) {
                                        namesOut[normId] = curChannelId!!
                                    }
                                }
                            }
                            "display-name" -> {
                                val cid = curChannelId
                                if (cid != null) {
                                    val dn = safeNextText(parser).trim()
                                    val norm = normalizeName(dn)
                                    if (norm.length >= 2 && !namesOut.containsKey(norm)) {
                                        namesOut[norm] = cid
                                    }
                                    val compact = norm.replace(" ", "")
                                    if (compact.length >= 2 && !namesOut.containsKey(compact)) {
                                        namesOut[compact] = cid
                                    }
                                }
                            }
                            "programme" -> {
                                val rawCh = parser.getAttributeValue(null, "channel")?.trim().orEmpty()
                                val startStr = parser.getAttributeValue(null, "start").orEmpty()
                                val stopStr = parser.getAttributeValue(null, "stop").orEmpty()
                                val sMs = parseXmltvTime(startStr)
                                val eMs = parseXmltvTime(stopStr)
                                if (rawCh.isNotEmpty() && sMs > 0L && eMs > sMs && eMs >= minMs && sMs <= maxMs) {
                                    inProgramme = true
                                    progChId = prefix + rawCh
                                    progStartMs = sMs
                                    progEndMs = eMs
                                    progTitle = ""
                                    progDesc = ""
                                } else {
                                    inProgramme = false
                                }
                            }
                            "title" -> {
                                if (inProgramme && progTitle.isEmpty()) {
                                    progTitle = safeNextText(parser).trim()
                                }
                            }
                            "desc" -> {
                                if (inProgramme && progDesc.isEmpty()) {
                                    progDesc = safeNextText(parser).trim()
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        when (parser.name) {
                            "channel" -> curChannelId = null
                            "programme" -> {
                                if (inProgramme && progTitle.isNotEmpty() && progChId != null) {
                                    val cid = progChId!!
                                    val list = progsOut.getOrPut(cid) { ArrayList(16) }
                                    if (list.size < 40) {
                                        list.add(
                                            EpgProgram(
                                                title = progTitle,
                                                description = progDesc,
                                                startMs = progStartMs,
                                                endMs = progEndMs,
                                                startLabel = timeFmt.format(Date(progStartMs)),
                                                endLabel = timeFmt.format(Date(progEndMs))
                                            )
                                        )
                                    }
                                }
                                inProgramme = false
                                progChId = null
                            }
                        }
                    }
                }
                eventType = parser.next()
            }
        }
    }

    private fun safeNextText(parser: XmlPullParser): String {
        return try {
            parser.nextText()
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Parses XMLTV timestamps like "20261227143000 -0300" or "20261227173000 +0000"
     * using fast allocation-free digit math (no SimpleDateFormat/Regex/TimeZone per programme).
     */
    internal fun parseXmltvTime(raw: String): Long {
        val s = raw.trim()
        if (s.length < 14) return 0L
        val year = parseDigits(s, 0, 4) ?: return 0L
        val month = parseDigits(s, 4, 2) ?: return 0L
        val day = parseDigits(s, 6, 2) ?: return 0L
        val hour = parseDigits(s, 8, 2) ?: return 0L
        val minute = parseDigits(s, 10, 2) ?: return 0L
        val second = parseDigits(s, 12, 2) ?: return 0L
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
            return 0L
        }

        var offsetSec = 0L
        var idx = 14
        while (idx < s.length && s[idx] == ' ') idx++
        if (idx + 5 <= s.length) {
            val sign = when (s[idx]) {
                '+' -> 1
                '-' -> -1
                else -> 0
            }
            if (sign != 0) {
                val tzH = parseDigits(s, idx + 1, 2)
                val tzM = parseDigits(s, idx + 3, 2)
                if (tzH != null && tzM != null && tzH <= 23 && tzM <= 59) {
                    offsetSec = sign * (tzH * 3600L + tzM * 60L)
                }
            }
        }

        val days = daysFromCivil(year, month, day)
        val utcSec = days * 86_400L + hour * 3600L + minute * 60L + second - offsetSec
        return utcSec * 1000L
    }

    private fun parseDigits(s: String, start: Int, count: Int): Int? {
        var acc = 0
        for (i in start until start + count) {
            val d = s[i] - '0'
            if (d !in 0..9) return null
            acc = acc * 10 + d
        }
        return acc
    }

    // Howard Hinnant's civil-from-days inverse: days since 1970-01-01 (proleptic Gregorian calendar)
    private fun daysFromCivil(y: Int, m: Int, d: Int): Long {
        val yr = (if (m <= 2) y - 1 else y).toLong()
        val era = (if (yr >= 0) yr else yr - 399) / 400
        val yoe = yr - era * 400
        val mp = m + (if (m > 2) -3 else 9)
        val doy = (153 * mp + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    private fun resolveChannelId(rawChannelName: String): String? {
        resolvedNameCache[rawChannelName]?.let { cached ->
            return cached.ifEmpty { null }
        }
        val norm = normalizeName(rawChannelName)
        if (norm.length < 2) {
            resolvedNameCache[rawChannelName] = ""
            return null
        }

        val candidates = ArrayList<String>(4)
        candidates.add(norm)
        candidates.add(norm.replace(" ", ""))

        // Common Brazilian affiliate/brand aliases
        val alias = applyBrazilianAlias(norm)
        if (alias != norm) {
            candidates.add(alias)
            candidates.add(alias.replace(" ", ""))
        }

        // 1. Exact lookup
        for (c in candidates) {
            val hit = nameToChannelId[c]
            if (hit != null && programsByChannelId.containsKey(hit)) {
                resolvedNameCache[rawChannelName] = hit
                return hit
            }
        }

        // 2. Prefix/contains fuzzy fallback (prefer shortest matching key)
        var bestId: String? = null
        var bestScore = Int.MAX_VALUE
        val target = alias
        for ((k, v) in nameToChannelId) {
            if (!programsByChannelId.containsKey(v)) continue
            if (k.length < 3) continue
            val match = k == target ||
                (target.length >= 4 && (k.startsWith("$target ") || target.startsWith("$k "))) ||
                (target.length >= 5 && (k.contains(target) || target.contains(k)))
            if (match) {
                val diff = kotlin.math.abs(k.length - target.length)
                if (diff < bestScore) {
                    bestScore = diff
                    bestId = v
                }
            }
        }

        resolvedNameCache[rawChannelName] = bestId.orEmpty()
        return bestId
    }

    /**
     * Returns a shared network family key for Brazilian broadcast affiliates
     * (e.g. "NSC TV Chapeco", "RBS TV Porto Alegre", "Globo SP" -> "globo"),
     * excluding distinct sister channels like GloboNews, Record News, BandSports, etc.
     * Returns null when the channel does not belong to a known affiliate family.
     */
    val NETWORK_FAMILIES = listOf("globo", "sbt", "record", "band", "redetv", "cultura")

    fun getNetworkDisplayName(familyKey: String): String = when (familyKey) {
        "globo" -> "Globo"
        "sbt" -> "SBT"
        "record" -> "Record"
        "band" -> "Band"
        "redetv" -> "RedeTV!"
        "cultura" -> "TV Cultura"
        else -> familyKey.replaceFirstChar { it.uppercase() }
    }

    fun getNetworkFamilyKey(rawChannelName: String): String? {
        val norm = normalizeName(rawChannelName)
        if (norm.length < 3) return null
        val alias = applyBrazilianAlias(norm)
        return when (alias) {
            "globo", "sbt", "record", "band", "redetv", "cultura" -> alias
            else -> null
        }
    }

    private fun applyBrazilianAlias(norm: String): String {
        val isGloboAffiliate =
            (norm == "globo" || norm.startsWith("globo ") || norm.startsWith("rede globo") || norm.startsWith("tv globo")) &&
                !norm.contains("news") && !norm.contains("play") && !norm.contains("internacional")
        val isGloboRegional =
            norm.startsWith("nsc ") || norm.startsWith("rbs ") || norm.startsWith("rpc") ||
                norm.startsWith("eptv") || norm.startsWith("tv anhanguera") || norm.startsWith("tv bahia") ||
                norm.startsWith("tv liberal") || norm.startsWith("tv verdes mares") || norm.startsWith("tv centro america") ||
                norm.startsWith("tv morena") || norm.startsWith("tv tem") || norm.startsWith("tv vanguarda") ||
                norm.startsWith("inter tv") || norm.startsWith("intertv") || norm.startsWith("tv cabo branco") ||
                norm.startsWith("tv paraiba") || norm.startsWith("tv mirante") || norm.startsWith("rede amazonica") ||
                norm.startsWith("tv clube") || norm.startsWith("tv sergipe") || norm.startsWith("tv asa branca") ||
                norm.startsWith("tv rio sul") || norm.startsWith("tv integracao") || norm.startsWith("tv grande rio") ||
                norm.startsWith("tv tapajos") || norm.startsWith("tv santa cruz") || norm.startsWith("tv sudoeste") ||
                norm.startsWith("tv subae") || norm.startsWith("tv oeste") || norm.startsWith("tv diante") ||
                norm.startsWith("tv gazeta sul") || norm.startsWith("tv gazeta norte") || norm.startsWith("tv gazeta noroeste") ||
                norm.startsWith("tv gazeta vitoria") || norm.startsWith("tv gazeta es") ||
                norm.startsWith("tv tribuna santos") || norm.startsWith("tv fronteira") || norm.startsWith("tv diário") ||
                norm.startsWith("tv diario ") || norm.startsWith("tv nordeste")
        val isSbt = (norm == "sbt" || norm.startsWith("sbt ")) && !norm.contains("news") ||
            norm.startsWith("scc sbt") || norm.startsWith("tv aratu") || norm.startsWith("tv jangadeiro") ||
            norm.startsWith("tv tambau") || norm.startsWith("tv difusora") || norm.startsWith("tv ponta negra") ||
            norm.startsWith("tv alterosa") || norm.startsWith("tv massa") || norm.startsWith("tv jornal") ||
            norm.startsWith("tv allamanda") || norm.startsWith("tv norte") || norm.startsWith("tv serra dourada") ||
            norm.startsWith("tv vitoriosa")
        val isRecord = (norm == "record" || norm.startsWith("record ") || norm.startsWith("recordtv")) && !norm.contains("news") ||
            norm.startsWith("ric tv") || norm.startsWith("rictv") || norm.startsWith("nd tv") || norm.startsWith("ndtv") ||
            norm.startsWith("tv itapoan") || norm.startsWith("tv vila real") || norm.startsWith("tv paranaiba") ||
            norm.startsWith("tv guararapes") || norm.startsWith("tv tropical") || norm.startsWith("tv cidade")
        val isBand = (norm == "band" || norm.startsWith("band ") || norm.startsWith("tv band")) &&
            !norm.contains("news") && !norm.contains("sport")
        val isRedeTv = norm == "redetv" || norm.startsWith("redetv ") || norm.startsWith("rede tv") ||
            norm.startsWith("tv pampa")
        val isCultura = norm == "cultura" || norm.startsWith("tv cultura") || norm.startsWith("cultura ")

        return when {
            isGloboAffiliate || isGloboRegional -> "globo"
            isSbt -> "sbt"
            isRecord -> "record"
            isBand -> "band"
            isRedeTv -> "redetv"
            isCultura -> "cultura"
            norm.startsWith("spor tv") -> norm.replace("spor tv", "sportv")
            norm.startsWith("caze tv") -> "cazetv"
            else -> norm
        }
    }

    private fun normalizeName(input: String): String {
        if (input.isBlank()) return ""
        val noAccents = ACCENT_REGEX.replace(Normalizer.normalize(input, Normalizer.Form.NFD), "")
        val stripped = TAG_STRIP_REGEX.replace(noAccents, " ")
        val alnum = NON_ALNUM_REGEX.replace(stripped.lowercase(Locale.ROOT), " ")
        return MULTI_SPACE_REGEX.replace(alnum, " ").trim()
    }
}
