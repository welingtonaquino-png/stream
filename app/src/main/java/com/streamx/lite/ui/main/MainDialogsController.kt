package com.streamx.lite.ui.main

import android.content.Intent
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanOptions
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.CrashLogManager
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XmltvEpgFallback
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.epg.EpgReminderManager
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.EpgProgram
import com.streamx.lite.model.ProfileEntry
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import com.streamx.lite.net.QrPairingServer
import com.streamx.lite.tv.TvLauncherChannelHelper
import com.streamx.lite.ui.AppToast
import com.streamx.lite.ui.DeviceUtils
import com.streamx.lite.ui.PlayerActivity
import com.streamx.lite.ui.QrTransferHelper
import com.streamx.lite.ui.SettingsPanelDialog
import com.streamx.lite.ui.ThemeUtils
import com.streamx.lite.updater.AppUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Encapsulates Settings, Multi-Profile manager (with isolated favorites/history/PIN),
 * Full-Day EPG + Catch-up Replay + Persistent Reminders, QR Transfer & Crash Log exporter,
 * Account Status, Sleep Timer, Subtitle Style, Preferred Affiliates, and Parental PIN dialogs.
 */
class MainDialogsController(
    private val activity: AppCompatActivity,
    private val prefs: PrefsManager,
    private val updater: AppUpdater,
    private val dbProvider: () -> IptvDatabase,
    private val repoProvider: () -> XtreamRepository,
    private val credsProvider: () -> Credentials,
    private val host: Host
) {
    interface Host {
        fun onReleaseMiniPlayer()
        fun onThemeChanged()
        fun onFontScaleChanged()
        fun onCredentialsUpdated(newCreds: Credentials, triggerSync: Boolean)
        fun onProfileSwitched(entry: ProfileEntry)
        fun onReloadCategoriesAndStreams(focusStreamId: String? = null)
        fun onResetStreamsOnly(focusStreamId: String? = null)
        fun onOpenChannelFullscreen(item: StreamItem)
        fun onParentalLockStateChanged(unlocked: Boolean)
        fun shouldHideBlocked(): Boolean
        fun getPreviewStreamId(): String?
        fun onLaunchQrScanner(opts: ScanOptions)
    }

    var pendingQrSendMode = "full"
    var pendingQrM3uUrl = ""
    private var tvReceiveServer: QrPairingServer? = null
    private var tvReceiveDialog: AlertDialog? = null

    fun dispose() {
        tvReceiveDialog?.dismiss()
        tvReceiveDialog = null
        tvReceiveServer?.stop()
        tvReceiveServer = null
    }

    fun showSettingsDialog() {
        SettingsPanelDialog(
            activity = activity,
            prefs = prefs,
            callbacks = object : SettingsPanelDialog.Callbacks {
                override fun onReleaseMiniPlayer() = host.onReleaseMiniPlayer()
                override fun onThemeChanged() = host.onThemeChanged()
                override fun onFontScaleChanged() = host.onFontScaleChanged()
                override fun onShowAccountStatus() = showAccountStatusDialog()
                override fun onShowQrTransfer() = showQrTransferMenu()
                override fun onShowSleepTimer(onUpdated: () -> Unit) = showSleepTimerDialog(onUpdated)
                override fun onShowSubtitleStyle(onUpdated: () -> Unit) = showSubtitleStyleDialog(onUpdated)
                override fun onShowServerProfiles() = showProfilesDialog()
                override fun onManagePreferredAffiliates(onUpdated: () -> Unit) = showPreferredAffiliatesDialog(onUpdated)
                override fun onManageReminders(onUpdated: () -> Unit) = showUpcomingRemindersDialog(onUpdated)
                override fun onShowCrashLogs(onUpdated: () -> Unit) = showCrashLogsDialog(onUpdated)
                override fun onToggleTvLauncher(enabled: Boolean) {
                    TvLauncherChannelHelper.syncAsync(activity.applicationContext)
                    AppToast.show(
                        activity,
                        if (enabled) "Integração com Tela Inicial Android TV ativada." else "Canais da Tela Inicial Android TV removidos.",
                        longDuration = false
                    )
                }

                override fun onRestoreHiddenCategories() {
                    activity.lifecycleScope.launch(Dispatchers.IO) {
                        val restored = dbProvider().unhideAllCategories()
                        withContext(Dispatchers.Main) {
                            AppToast.show(activity, "$restored categorias restauradas.", longDuration = false)
                            host.onReloadCategoriesAndStreams()
                        }
                    }
                }

                override fun onRestoreHiddenStreams() {
                    activity.lifecycleScope.launch(Dispatchers.IO) {
                        val restored = dbProvider().unhideAllStreams()
                        withContext(Dispatchers.Main) {
                            AppToast.show(activity, "$restored canal(is) restaurado(s).", longDuration = false)
                            host.onReloadCategoriesAndStreams()
                        }
                    }
                }

                override fun onConfigureParentalPin(onUpdated: () -> Unit) = configureParentalPin(onUpdated)

                override fun onAutoBlockAdultCategories() {
                    activity.lifecycleScope.launch {
                        val blocked = withContext(Dispatchers.IO) { dbProvider().autoBlockAdultCategories() }
                        if (!prefs.hasParentalPin()) {
                            prefs.setParentalPin("0000")
                            AppToast.show(activity, "$blocked categorias bloqueadas (PIN padrão: 0000).", longDuration = true)
                        } else {
                            AppToast.show(activity, "$blocked categorias bloqueadas.", longDuration = false)
                        }
                        host.onParentalLockStateChanged(false)
                        host.onReloadCategoriesAndStreams()
                    }
                }

                override fun onCheckUpdates() {
                    updater.checkForUpdate(activity.lifecycleScope, prefs.getUpdateRepo(), silentIfUpToDate = false)
                }
            }
        ).show()
    }

    // --- Full-Day EPG + Catch-up / Timeshift + Persistent Reminders ---
    fun showFullDayEpgDialog(ch: StreamItem) {
        val creds = credsProvider()
        val supportsArchive = ch.tvArchive && !creds.isM3u
        activity.lifecycleScope.launch {
            AppToast.show(activity, "Carregando guia de ${ch.name}...", longDuration = false)
            val list = repoProvider().getFullDayEpg(creds, ch.streamId, ch.name, includeArchive = supportsArchive)
            val nowMs = System.currentTimeMillis()
            val dayFmt = SimpleDateFormat("dd/MM", Locale.getDefault())
            val todayStr = dayFmt.format(Date(nowMs))

            val lines = if (list.isEmpty()) {
                arrayOf("Nenhuma programação disponível no servidor para este canal.")
            } else {
                list.map { p ->
                    val dayTag = if (p.startMs > 0L) {
                        val d = dayFmt.format(Date(p.startMs))
                        if (d != todayStr) "$d " else ""
                    } else ""
                    val time = if (p.startLabel.isNotEmpty()) "$dayTag${p.startLabel}-${p.endLabel}  |  " else ""
                    val prefix = when {
                        p.startMs in 1..nowMs && p.endMs > nowMs -> "● AGORA  "
                        p.endMs in 1..nowMs && (p.hasArchive || supportsArchive) -> "⏪ REPLAY  "
                        p.startMs > nowMs -> "🔔 "
                        else -> ""
                    }
                    "$prefix$time${p.title}"
                }.toTypedArray()
            }

            val titleSuffix = if (supportsArchive) " (Replay & Lembretes)" else " (clique para lembrar)"
            AlertDialog.Builder(activity)
                .setTitle("Programação: ${ch.name}$titleSuffix")
                .setItems(lines) { _, which ->
                    val prog = list.getOrNull(which) ?: return@setItems
                    handleEpgProgramTap(ch, prog, supportsArchive)
                }
                .setPositiveButton("Fechar", null)
                .show()
        }
    }

    private fun handleEpgProgramTap(ch: StreamItem, prog: EpgProgram, channelSupportsArchive: Boolean) {
        val nowMs = System.currentTimeMillis()
        when {
            prog.startMs > nowMs -> {
                val choices = arrayOf(
                    "🔔 Apenas notificar quando começar",
                    "📺 Mudar automaticamente para ${ch.name}"
                )
                AlertDialog.Builder(activity)
                    .setTitle("Agendar Lembrete • ${prog.startLabel}")
                    .setItems(choices) { _, idx ->
                        val autoSwitch = (idx == 1)
                        val ok = (activity.application as StreamXApp)
                            .scheduleProgramReminder(ch, prog, credsProvider(), autoSwitch = autoSwitch)
                        val suffix = if (autoSwitch) " (troca automática)" else ""
                        AppToast.show(
                            activity,
                            if (ok) "🔔 Lembrete agendado$suffix para ${prog.startLabel}: ${prog.title}" else "Programa já começou.",
                            longDuration = true
                        )
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
            prog.endMs in 1..nowMs && (prog.hasArchive || channelSupportsArchive) -> {
                launchCatchupProgram(ch, prog)
            }
            prog.startMs in 1..nowMs && prog.endMs > nowMs -> {
                if (prog.hasArchive || channelSupportsArchive) {
                    val opts = arrayOf(
                        "▶ Assistir ao vivo agora",
                        "⏪ Reiniciar do começo (${prog.startLabel})"
                    )
                    AlertDialog.Builder(activity)
                        .setTitle(prog.title)
                        .setItems(opts) { _, idx ->
                            if (idx == 1) launchCatchupProgram(ch, prog) else host.onOpenChannelFullscreen(ch)
                        }
                        .setNegativeButton("Fechar", null)
                        .show()
                } else {
                    host.onOpenChannelFullscreen(ch)
                }
            }
            else -> {
                AppToast.show(activity, "Este programa já terminou e o servidor não oferece Replay neste canal.", longDuration = false)
            }
        }
    }

    private fun launchCatchupProgram(ch: StreamItem, prog: EpgProgram) {
        val creds = credsProvider()
        if (creds.isM3u || prog.startMs <= 0L || prog.endMs <= prog.startMs) {
            AppToast.show(activity, "Replay indisponível para este programa.", longDuration = false)
            return
        }
        host.onReleaseMiniPlayer()
        val preferHls = prefs.isPreferHlsLive()
        val primary = creds.buildTimeshiftUrl(ch.streamId, prog.startMs, prog.endMs, preferHls = preferHls)
        val fallback = creds.buildTimeshiftFallbackUrl(ch.streamId, prog.startMs, prog.endMs)
        val i = Intent(activity, PlayerActivity::class.java).apply {
            putExtra("title", "${ch.name} • ${prog.title} (${prog.startLabel})")
            putExtra("url", primary)
            putExtra("fallback_url", fallback)
            putExtra("stream_id", ch.streamId)
            putExtra("stream_type", StreamType.VOD)
            putExtra("is_catchup", true)
            putExtra("plot", prog.description)
            putExtra("start_from_beginning", true)
            putExtra("hide_blocked", host.shouldHideBlocked())
        }
        activity.startActivity(i)
    }

    fun showUpcomingRemindersDialog(onUpdated: (() -> Unit)? = null) {
        activity.lifecycleScope.launch {
            val reminders = withContext(Dispatchers.IO) {
                dbProvider().pruneExpiredEpgReminders()
                dbProvider().getUpcomingEpgReminders()
            }
            if (reminders.isEmpty()) {
                AppToast.show(activity, "Nenhum lembrete agendado. Clique em um programa futuro no Guia 24h.", longDuration = true)
                return@launch
            }
            val labels = reminders.map { r ->
                val mode = if (r.autoSwitch) "📺 Auto" else "🔔 Aviso"
                "$mode • ${r.startLabel} — ${r.programTitle} (${r.channelName})"
            }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle("Lembretes Agendados (clique para cancelar)")
                .setItems(labels) { _, idx ->
                    val chosen = reminders.getOrNull(idx) ?: return@setItems
                    EpgReminderManager.cancel(activity, chosen.id)
                    AppToast.show(activity, "Lembrete cancelado: ${chosen.programTitle}", longDuration = false)
                    onUpdated?.invoke()
                }
                .setNegativeButton("Fechar", null)
                .show()
        }
    }

    // --- Isolated Multi-Profile Manager (Xtream, M3U, Kids) ---
    fun showProfilesDialog() {
        val profiles = prefs.getProfileEntries()
        val activeId = prefs.getActiveProfileId()
        val items = profiles.map { p ->
            val icon = if (p.isKids) "👶" else if (p.credentials.isM3u) "📄" else "👤"
            val active = if (p.id == activeId) "  ✓ (Ativo)" else ""
            val hostLabel = p.credentials.cleanServer.removePrefix("http://").removePrefix("https://").take(26)
            "$icon ${p.name}$active  •  $hostLabel"
        }.toMutableList()
        items.add("+ Novo perfil familiar (mesma lista)")
        items.add("+ Novo servidor Xtream")
        items.add("+ Nova lista M3U / M3U8")
        items.add("⚙ Renomear ou remover perfil")

        AlertDialog.Builder(activity)
            .setTitle("Perfis & Listas (Favoritos e PIN independentes)")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    profiles.size -> showCreateFamilyProfileDialog()
                    profiles.size + 1 -> showAddXtreamProfileDialog()
                    profiles.size + 2 -> showAddM3uProfileDialog()
                    profiles.size + 3 -> showManageProfilesDialog()
                    else -> {
                        val chosen = profiles.getOrNull(which) ?: return@setItems
                        if (chosen.id != activeId) {
                            switchToProfile(chosen)
                        }
                    }
                }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showCreateFamilyProfileDialog() {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etName = EditText(activity).apply { hint = "Nome do perfil (ex: Crianças, Sala, Quarto)" }
        val cbKids = CheckBox(activity).apply {
            text = "Modo Kids (bloqueia categorias +18 com PIN 0000)"
        }
        box.addView(etName)
        box.addView(cbKids)

        AlertDialog.Builder(activity)
            .setTitle("Novo Perfil Familiar")
            .setMessage("Usa a lista atual, mas com Favoritos, Continuar Assistindo e Controle Parental totalmente separados.")
            .setView(box)
            .setPositiveButton("Criar") { _, _ ->
                val name = etName.text.toString().trim().ifBlank { if (cbKids.isChecked) "Kids" else "Perfil" }
                val created = prefs.createProfile(name, credsProvider(), isKids = cbKids.isChecked)
                switchToProfile(created)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showAddXtreamProfileDialog() {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etName = EditText(activity).apply { hint = "Nome do perfil (ex: Servidor 2)" }
        val etSrv = EditText(activity).apply { hint = "Servidor (http://exemplo.com:8080)" }
        val etUsr = EditText(activity).apply { hint = "Usuário" }
        val etPwd = EditText(activity).apply {
            hint = "Senha"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val cbKids = CheckBox(activity).apply { text = "Perfil Kids (bloquear +18)" }
        box.addView(etName)
        box.addView(etSrv)
        box.addView(etUsr)
        box.addView(etPwd)
        box.addView(cbKids)

        AlertDialog.Builder(activity)
            .setTitle("Novo Perfil Xtream Codes")
            .setView(box)
            .setPositiveButton("Conectar") { _, _ ->
                val srvRaw = etSrv.text.toString().trim()
                val usr = etUsr.text.toString().trim()
                val pwd = etPwd.text.toString().trim()
                if (srvRaw.isBlank() || usr.isBlank() || pwd.isBlank()) {
                    AppToast.show(activity, "Preencha servidor, usuário e senha.", longDuration = false)
                    return@setPositiveButton
                }
                val srv = if (srvRaw.startsWith("http://") || srvRaw.startsWith("https://")) srvRaw else "http://$srvRaw"
                val created = prefs.createProfile(etName.text.toString().trim().ifBlank { usr }, Credentials(srv, usr, pwd), cbKids.isChecked)
                switchToProfile(created)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showAddM3uProfileDialog() {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etName = EditText(activity).apply { hint = "Nome do perfil (ex: Lista M3U)" }
        val etUrl = EditText(activity).apply {
            hint = "http://servidor.com/lista.m3u"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        val cbKids = CheckBox(activity).apply { text = "Perfil Kids (bloquear +18)" }
        box.addView(etName)
        box.addView(etUrl)
        box.addView(cbKids)

        AlertDialog.Builder(activity)
            .setTitle("Novo Perfil M3U / M3U8")
            .setView(box)
            .setPositiveButton("Conectar") { _, _ ->
                val raw = etUrl.text.toString().trim()
                if (raw.isBlank()) {
                    AppToast.show(activity, "Informe a URL da lista M3U.", longDuration = false)
                    return@setPositiveButton
                }
                val url = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
                val created = prefs.createProfile(etName.text.toString().trim().ifBlank { "Lista M3U" }, Credentials.forM3u(url), cbKids.isChecked)
                switchToProfile(created)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showManageProfilesDialog() {
        val profiles = prefs.getProfileEntries()
        if (profiles.isEmpty()) return
        val names = profiles.map { p ->
            val tag = if (p.isKids) " (Kids)" else ""
            "${p.name}$tag"
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("Editar ou Remover Perfil")
            .setItems(names) { _, idx ->
                val target = profiles.getOrNull(idx) ?: return@setItems
                val actions = mutableListOf("✏ Renomear perfil")
                if (profiles.size > 1 && target.id != PrefsManager.DEFAULT_PROFILE_ID) {
                    actions.add("🗑 Excluir perfil e seus dados")
                }
                AlertDialog.Builder(activity)
                    .setTitle(target.name)
                    .setItems(actions.toTypedArray()) { _, actIdx ->
                        if (actIdx == 0) {
                            val input = EditText(activity).apply {
                                setText(target.name)
                                setSingleLine(true)
                            }
                            AlertDialog.Builder(activity)
                                .setTitle("Renomear Perfil")
                                .setView(input)
                                .setPositiveButton("Salvar") { _, _ ->
                                    prefs.renameProfile(target.id, input.text.toString())
                                    AppToast.show(activity, "Perfil renomeado.", longDuration = false)
                                }
                                .setNegativeButton("Cancelar", null)
                                .show()
                        } else {
                            val nextActive = prefs.deleteProfile(target.id)
                            (activity.application as StreamXApp).deleteProfileDatabase(target.id)
                            AppToast.show(activity, "Perfil '${target.name}' removido.", longDuration = false)
                            if (nextActive != null) {
                                host.onProfileSwitched(nextActive)
                            }
                        }
                    }
                    .setNegativeButton("Voltar", null)
                    .show()
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun switchToProfile(entry: ProfileEntry) {
        val switched = prefs.switchActiveProfile(entry.id) ?: return
        host.onReleaseMiniPlayer()
        host.onProfileSwitched(switched)
        if (switched.isKids) {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                dbProvider().autoBlockAdultCategories()
            }
        }
        AppToast.show(activity, "Perfil ativo: ${switched.name}", longDuration = false)
    }

    // --- Local Crash Logs Viewer & QR/Share Exporter ---
    fun showCrashLogsDialog(onUpdated: (() -> Unit)? = null) {
        val logs = CrashLogManager.listLogs(activity)
        if (logs.isEmpty()) {
            AppToast.show(activity, "Nenhum erro registrado no aparelho. Tudo certo!", longDuration = false)
            return
        }
        val labels = logs.map { it.title }.toMutableList()
        labels.add("📤 Exportar todos os logs (QR Code / Compartilhar)")
        labels.add("🗑 Limpar todos os logs")

        AlertDialog.Builder(activity)
            .setTitle("Logs de Erros Locais (${logs.size})")
            .setItems(labels.toTypedArray()) { _, which ->
                when (which) {
                    logs.size -> exportCrashLogs(CrashLogManager.exportAllLogsText(activity))
                    logs.size + 1 -> {
                        CrashLogManager.clearAllLogs(activity)
                        AppToast.show(activity, "Logs de erro apagados.", longDuration = false)
                        onUpdated?.invoke()
                    }
                    else -> {
                        val entry = logs.getOrNull(which) ?: return@setItems
                        showSingleCrashLogDialog(entry)
                    }
                }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showSingleCrashLogDialog(entry: CrashLogManager.CrashEntry) {
        val scroll = ScrollView(activity).apply { setPadding(32, 20, 32, 16) }
        scroll.addView(TextView(activity).apply {
            text = entry.content
            textSize = 11.5f
            setTextIsSelectable(true)
        })
        AlertDialog.Builder(activity)
            .setTitle(entry.title)
            .setView(scroll)
            .setPositiveButton("Exportar / QR") { _, _ -> exportCrashLogs(entry.content) }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun exportCrashLogs(logText: String) {
        if (DeviceUtils.isCompactMobile(activity)) {
            try {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Welington IPTV Player — Log de Erro")
                    putExtra(Intent.EXTRA_TEXT, logText)
                }
                activity.startActivity(Intent.createChooser(share, "Compartilhar log de erro"))
                return
            } catch (_: Throwable) {
            }
        }
        // TV Box (or share fallback): serve crash log over local Wi-Fi QR Code
        tvReceiveServer?.stop()
        val server = QrPairingServer(
            crashLogProvider = { logText },
            onPayloadReceived = {}
        )
        if (server.start() == null) {
            AppToast.show(activity, "Conecte à rede Wi-Fi para exportar logs via QR Code.", longDuration = true)
            return
        }
        val logsUrl = server.logsUrl() ?: run {
            server.stop()
            return
        }
        tvReceiveServer = server
        val qrBitmap = try {
            QrPairingServer.generateQrBitmap(logsUrl, 440)
        } catch (e: Exception) {
            server.stop()
            tvReceiveServer = null
            AppToast.show(activity, "Erro ao gerar QR Code: ${e.message}", longDuration = false)
            return
        }
        val view = QrTransferHelper.buildQrDialogView(
            context = activity,
            qrBitmap = qrBitmap,
            helpText = "Escaneie com a câmera do celular no mesmo Wi-Fi para abrir e salvar o log de diagnóstico.\n\n$logsUrl"
        )
        tvReceiveDialog = AlertDialog.Builder(activity)
            .setTitle("Exportar Log de Erro (QR Code)")
            .setView(view)
            .setNegativeButton("Fechar") { _, _ ->
                tvReceiveServer?.stop()
                tvReceiveServer = null
            }
            .setOnDismissListener {
                tvReceiveServer?.stop()
                tvReceiveServer = null
            }
            .show()
    }

    // --- QR Transfer Menu & Local Wi-Fi Pairing ---
    fun showQrTransferMenu() {
        if (!DeviceUtils.hasCamera(activity)) {
            showTvReceiveQrDialog()
            return
        }
        val items = arrayOf(
            "TV → Celular: Puxar conta + Favoritos da TV (Ler QR)",
            "Celular → TV: Enviar conta atual + Favoritos e Histórico",
            "Celular → TV: Transferir lista M3U para a TV",
            "Celular → TV: Sincronizar apenas Favoritos e Histórico",
            "TV Box: Mostrar QR Code (Enviar ou Receber)"
        )
        AlertDialog.Builder(activity)
            .setTitle("Parear Celular ↔ TV (Wi-Fi Local)")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        pendingQrSendMode = "pull_from_tv"
                        pendingQrM3uUrl = ""
                        launchQrScannerForTv()
                    }
                    1 -> {
                        pendingQrSendMode = "full"
                        pendingQrM3uUrl = ""
                        launchQrScannerForTv()
                    }
                    2 -> promptM3uUrlAndScan()
                    3 -> {
                        pendingQrSendMode = "sync_only"
                        pendingQrM3uUrl = ""
                        launchQrScannerForTv()
                    }
                    4 -> showTvReceiveQrDialog()
                }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun promptM3uUrlAndScan() {
        val creds = credsProvider()
        val input = EditText(activity).apply {
            hint = "http://servidor.com/lista.m3u"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            if (creds.isM3u) setText(creds.cleanServer)
        }
        AlertDialog.Builder(activity)
            .setTitle("Transferir Lista M3U para a TV")
            .setMessage("Confirme ou cole a URL da lista M3U para enviar via QR Code:")
            .setView(input)
            .setPositiveButton("Ler QR Code da TV") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isBlank()) {
                    AppToast.show(activity, "Informe a URL da lista M3U.", longDuration = false)
                } else {
                    pendingQrSendMode = "m3u"
                    pendingQrM3uUrl = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
                    launchQrScannerForTv()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showTvReceiveQrDialog() {
        tvReceiveServer?.stop()
        val creds = credsProvider()
        val server = QrPairingServer(
            exportProvider = {
                JSONObject().apply {
                    put("ok", true)
                    put("mode", if (creds.isM3u) "m3u" else "xtream")
                    put("server", creds.serverUrl)
                    put("username", creds.username)
                    put("password", creds.password)
                    put("sync_data", dbProvider().exportUserStateJson())
                }
            },
            onExported = {
                tvReceiveDialog?.dismiss()
                tvReceiveServer?.stop()
                tvReceiveServer = null
                AppToast.show(activity, "✅ Conta e favoritos enviados para o celular!", longDuration = true)
            },
            crashLogProvider = { CrashLogManager.exportAllLogsText(activity) }
        ) { payload ->
            tvReceiveDialog?.dismiss()
            tvReceiveServer?.stop()
            tvReceiveServer = null

            activity.lifecycleScope.launch {
                val syncedCount = payload.syncData?.let { data ->
                    withContext(Dispatchers.IO) { dbProvider().importUserStateJson(data) }
                } ?: 0
                val newCreds = payload.credentials
                if (newCreds != null) {
                    val kind = if (newCreds.isM3u) "Lista M3U" else "Conta"
                    val extra = if (syncedCount > 0) " + $syncedCount itens" else ""
                    AppToast.show(activity, "$kind recebida$extra! Sincronizando...", longDuration = true)
                    host.onCredentialsUpdated(newCreds, triggerSync = true)
                } else if (syncedCount > 0) {
                    AppToast.show(activity, "$syncedCount favoritos/histórico sincronizados!", longDuration = true)
                    host.onReloadCategoriesAndStreams()
                }
            }
        }
        val pairUrl = server.start()
        if (pairUrl == null) {
            AppToast.show(activity, "Conecte a TV Box ao Wi-Fi para gerar o QR Code.", longDuration = true)
            return
        }
        tvReceiveServer = server
        val qrBitmap = try {
            QrPairingServer.generateQrBitmap(pairUrl, 440)
        } catch (e: Exception) {
            server.stop()
            tvReceiveServer = null
            AppToast.show(activity, "Erro ao gerar QR Code: ${e.message}", longDuration = false)
            return
        }
        val container = QrTransferHelper.buildQrDialogView(
            context = activity,
            qrBitmap = qrBitmap,
            helpText = "No celular, leia este QR Code para ENVIAR dados para a TV ou PUXAR a conta desta TV para o celular.\n\nRede local: http://${server.localIp}:${server.port}"
        )
        tvReceiveDialog = AlertDialog.Builder(activity)
            .setTitle("Parear Celular ↔ TV (QR Code)")
            .setView(container)
            .setNegativeButton("Cancelar") { _, _ ->
                tvReceiveServer?.stop()
                tvReceiveServer = null
            }
            .setOnDismissListener {
                tvReceiveServer?.stop()
                tvReceiveServer = null
            }
            .show()
    }

    private fun launchQrScannerForTv() {
        val opts = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Aponte a câmera para o QR Code na tela da TV")
            setBeepEnabled(true)
            setOrientationLocked(false)
        }
        host.onLaunchQrScanner(opts)
    }

    fun handleQrScanResult(scanned: String) {
        if (scanned.isBlank()) return
        if (pendingQrSendMode == "pull_from_tv") {
            pullPayloadFromTv(scanned)
        } else {
            sendPayloadToTv(scanned)
        }
    }

    private fun pullPayloadFromTv(scannedUrl: String) {
        val endpoint = QrTransferHelper.parseQrEndpoint(scannedUrl)
        if (endpoint == null) {
            AppToast.show(activity, "QR Code inválido. Gere o código na TV Box.", longDuration = true)
            return
        }
        AppToast.show(activity, "Buscando conta e favoritos da TV Box...", longDuration = false)
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val pulled = QrTransferHelper.pullFromTvSync((activity.application as StreamXApp).okHttpClient, dbProvider(), endpoint)
                withContext(Dispatchers.Main) {
                    val newCreds = pulled.credentials
                    val syncedCount = pulled.syncedCount
                    if (newCreds != null) {
                        val kind = if (newCreds.isM3u) "Lista M3U" else "Conta"
                        val extra = if (syncedCount > 0) " + $syncedCount itens" else ""
                        AppToast.show(activity, "✅ $kind recebida da TV$extra! Sincronizando...", longDuration = true)
                        host.onCredentialsUpdated(newCreds, triggerSync = true)
                    } else if (syncedCount > 0) {
                        AppToast.show(activity, "✅ $syncedCount favoritos/histórico recebidos da TV!", longDuration = true)
                        host.onReloadCategoriesAndStreams()
                    } else {
                        AppToast.show(activity, "Nenhum dado encontrado na TV Box.", longDuration = true)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    AppToast.show(activity, "Erro ao puxar da TV: ${e.message}", longDuration = true)
                }
            }
        }
    }

    private fun sendPayloadToTv(scannedUrl: String) {
        val endpoint = QrTransferHelper.parseQrEndpoint(scannedUrl)
        if (endpoint == null) {
            AppToast.show(activity, "QR Code inválido. Gere o código na TV Box.", longDuration = true)
            return
        }
        val postUrl = endpoint.pairPostUrl()
        val mode = pendingQrSendMode
        val m3uUrl = pendingQrM3uUrl
        val creds = credsProvider()
        AppToast.show(activity, "Enviando dados para a TV...", longDuration = false)

        activity.lifecycleScope.launch(Dispatchers.IO) {
            val resultMsg = try {
                val syncData = dbProvider().exportUserStateJson()
                val payload = JSONObject().apply {
                    put("token", endpoint.token)
                    when (mode) {
                        "m3u" -> {
                            put("mode", "m3u")
                            put("server", m3uUrl)
                            put("username", Credentials.M3U_USER_SENTINEL)
                            put("password", "")
                            put("sync_data", syncData)
                        }
                        "sync_only" -> {
                            put("mode", "sync_only")
                            put("sync_data", syncData)
                        }
                        else -> {
                            put("mode", if (creds.isM3u) "m3u" else "xtream")
                            put("server", creds.serverUrl)
                            put("username", creds.username)
                            put("password", creds.password)
                            put("sync_data", syncData)
                        }
                    }
                }.toString()

                val body = payload.toRequestBody("application/json; charset=utf-8".toMediaType())
                val req = Request.Builder().url(postUrl).post(body).build()
                (activity.application as StreamXApp).okHttpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        when (mode) {
                            "m3u" -> "Lista M3U enviada para a TV com sucesso!"
                            "sync_only" -> "Favoritos e histórico enviados para a TV!"
                            else -> "Conta + favoritos enviados para a TV com sucesso!"
                        }
                    } else {
                        "A TV recusou o código (HTTP ${resp.code}). Gere um novo QR Code na TV."
                    }
                }
            } catch (_: Exception) {
                "Não foi possível conectar à TV. Verifique se o celular e a TV estão no mesmo Wi-Fi."
            }
            withContext(Dispatchers.Main) {
                AppToast.show(activity, resultMsg, longDuration = true)
            }
        }
    }

    // --- Account, Recents, Subtitle Style, Sleep Timer, Affiliates, Parental PIN ---
    fun checkAccountExpirationSilently() {
        val creds = credsProvider()
        activity.lifecycleScope.launch {
            val info = repoProvider().getAccountInfo(creds) ?: return@launch
            val now = System.currentTimeMillis()
            val fmt = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
            val isExpired = !info.status.equals("Active", ignoreCase = true) ||
                (info.expDateMs > 0L && info.expDateMs <= now)
            if (isExpired) {
                val dateStr = if (info.expDateMs > 0L) " em ${fmt.format(Date(info.expDateMs))}" else ""
                AppToast.show(activity, "⚠ Sua lista IPTV expirou$dateStr!", longDuration = true)
            } else if (info.expDateMs > 0L) {
                val daysLeft = ((info.expDateMs - now) / 86_400_000L).toInt()
                if (daysLeft <= 3) {
                    val label = if (daysLeft <= 0) "hoje" else "em $daysLeft dia(s)"
                    AppToast.show(activity, "⚠ Sua lista IPTV vence $label (${fmt.format(Date(info.expDateMs))}).", longDuration = true)
                }
            }
        }
    }

    fun showAccountStatusDialog() {
        val creds = credsProvider()
        activity.lifecycleScope.launch {
            AppToast.show(activity, "Consultando servidor...", longDuration = false)
            val info = repoProvider().getAccountInfo(creds)
            if (info == null) {
                AppToast.show(activity, "Não foi possível consultar o status da conta.", longDuration = false)
                return@launch
            }
            val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
            val now = System.currentTimeMillis()
            val expText = when {
                info.expDateMs <= 0L -> "Sem data de vencimento (Ilimitada)"
                info.expDateMs <= now -> "EXPIRADA em ${fmt.format(Date(info.expDateMs))}"
                else -> {
                    val days = ((info.expDateMs - now) / 86_400_000L).toInt()
                    "${fmt.format(Date(info.expDateMs))} ($days dias restantes)"
                }
            }
            val statusPt = when {
                info.status.equals("Active", ignoreCase = true) && (info.expDateMs <= 0L || info.expDateMs > now) -> "Ativa"
                info.status.equals("Expired", ignoreCase = true) || (info.expDateMs in 1..now) -> "Expirada"
                else -> info.status
            }
            val tipo = if (info.isTrial) "Teste (Trial)" else "Assinatura"
            val activeProfile = prefs.getActiveProfile()?.name ?: "Principal"
            val msg = buildString {
                append("Perfil: $activeProfile\n")
                append("Usuário: ${creds.username}\n")
                append("Servidor: ${creds.cleanServer}\n")
                append("Status: $statusPt ($tipo)\n")
                append("Validade: $expText\n")
                append("Conexões: ${info.activeCons} / ${info.maxCons}")
            }
            AlertDialog.Builder(activity)
                .setTitle("Status da Conta IPTV")
                .setMessage(msg)
                .setPositiveButton("OK", null)
                .show()
        }
    }

    fun showRecentChannelsDialog() {
        activity.lifecycleScope.launch {
            val ids = prefs.getRecentLiveChannelIds()
            val channels = withContext(Dispatchers.IO) { dbProvider().getLiveStreamsByIds(ids) }
            if (channels.isEmpty()) {
                AppToast.show(activity, "Nenhum canal recente ainda.", longDuration = false)
                return@launch
            }
            val names = channels.mapIndexed { idx, c -> "${idx + 1}. ${c.name}" }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle("Últimos Canais Assistidos")
                .setItems(names) { _, which ->
                    channels.getOrNull(which)?.let { ch -> host.onOpenChannelFullscreen(ch) }
                }
                .setNegativeButton("Fechar", null)
                .show()
        }
    }

    private fun showSubtitleStyleDialog(onUpdated: (() -> Unit)? = null) {
        val options = arrayOf(
            "Tamanho: Pequena",
            "Tamanho: Média (Padrão)",
            "Tamanho: Grande",
            "Cor: Branca com contorno preto",
            "Cor: Amarela com contorno preto"
        )
        AlertDialog.Builder(activity)
            .setTitle("Estilo das Legendas")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> prefs.setSubtitleSize(0)
                    1 -> prefs.setSubtitleSize(1)
                    2 -> prefs.setSubtitleSize(2)
                    3 -> prefs.setSubtitleColor(0)
                    4 -> prefs.setSubtitleColor(1)
                }
                AppToast.show(activity, "Estilo de legenda atualizado.", longDuration = false)
                onUpdated?.invoke()
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showSleepTimerDialog(onUpdated: (() -> Unit)? = null) {
        val labels = arrayOf("Desativar", "15 minutos", "30 minutos", "60 minutos", "90 minutos")
        val mins = intArrayOf(0, 15, 30, 60, 90)
        AlertDialog.Builder(activity)
            .setTitle("Sleep Timer (Desligar automático)")
            .setItems(labels) { _, which ->
                val m = mins[which]
                val app = activity.application as StreamXApp
                if (m == 0) {
                    app.cancelSleepTimer()
                    AppToast.show(activity, "Sleep Timer desativado.", longDuration = false)
                } else {
                    app.scheduleSleepTimer(m)
                    AppToast.show(activity, "O app fechará automaticamente em $m minutos.", longDuration = false)
                }
                onUpdated?.invoke()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showPreferredAffiliatesDialog(onUpdated: (() -> Unit)? = null) {
        val families = XmltvEpgFallback.NETWORK_FAMILIES
        val labels = families.map { fam ->
            val net = XmltvEpgFallback.getNetworkDisplayName(fam)
            val savedName = prefs.getPreferredAffiliateName(fam)
            if (savedName.isNotBlank()) "📍 $net: só $savedName" else "👁️ $net: Todas visíveis"
        }.toTypedArray()

        AlertDialog.Builder(activity)
            .setTitle("Filiais Preferidas por Rede")
            .setItems(labels) { _, idx ->
                val fam = families[idx]
                val net = XmltvEpgFallback.getNetworkDisplayName(fam)
                activity.lifecycleScope.launch {
                    val matches = withContext(Dispatchers.IO) {
                        dbProvider().getAllLiveStreamsForFamily(fam, host.shouldHideBlocked())
                    }
                    if (matches.isEmpty()) {
                        AppToast.show(activity, "Nenhuma filial da $net encontrada na sua lista.", longDuration = false)
                        return@launch
                    }
                    val curId = prefs.getPreferredAffiliateId(fam)
                    val choices = ArrayList<String>(matches.size + 1)
                    choices.add(if (curId.isBlank()) "✓ Mostrar todas as filiais ($net)" else "👁️ Mostrar todas as filiais ($net)")
                    for (m in matches) {
                        val mark = if (m.streamId == curId) "✓ " else ""
                        choices.add("$mark${m.name}")
                    }
                    AlertDialog.Builder(activity)
                        .setTitle("Escolher filial única • $net")
                        .setItems(choices.toTypedArray()) { _, which ->
                            if (which == 0) {
                                prefs.clearPreferredAffiliate(fam)
                                AppToast.show(activity, "Todas as filiais da $net visíveis.", longDuration = false)
                                host.onResetStreamsOnly(host.getPreviewStreamId())
                                onUpdated?.invoke()
                            } else {
                                val chosen = matches.getOrNull(which - 1)
                                if (chosen != null) {
                                    prefs.setPreferredAffiliate(fam, chosen.streamId, chosen.name)
                                    AppToast.show(activity, "Exibindo apenas '${chosen.name}' para $net.", longDuration = true)
                                    host.onResetStreamsOnly(host.getPreviewStreamId())
                                    onUpdated?.invoke()
                                }
                            }
                        }
                        .setNegativeButton("Voltar", null)
                        .show()
                }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    fun configureParentalPin(onUpdated: (() -> Unit)? = null) {
        val input = EditText(activity).apply {
            hint = "PIN de 4 dígitos (deixe vazio para desativar)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        AlertDialog.Builder(activity)
            .setTitle("Controle Parental")
            .setView(input)
            .setPositiveButton("Salvar") { _, _ ->
                val pin = input.text.toString().trim()
                prefs.setParentalPin(pin)
                host.onParentalLockStateChanged(false)
                AppToast.show(activity, if (pin.isBlank()) "Controle parental desativado." else "PIN salvo com sucesso!", longDuration = false)
                onUpdated?.invoke()
                host.onReloadCategoriesAndStreams()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    fun promptPin(onSuccess: () -> Unit) {
        val input = EditText(activity).apply {
            hint = "Digite o PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        AlertDialog.Builder(activity)
            .setTitle("Categoria Protegida")
            .setView(input)
            .setPositiveButton("Desbloquear") { _, _ ->
                if (prefs.verifyParentalPin(input.text.toString())) {
                    onSuccess()
                } else {
                    AppToast.show(activity, "PIN incorreto.", longDuration = false)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
