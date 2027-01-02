package com.streamx.lite.ui

import android.app.Dialog
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import coil.imageLoader
import com.streamx.lite.BuildConfig
import com.streamx.lite.R
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.databinding.DialogSettingsBinding
import com.streamx.lite.databinding.ItemSettingCardBinding

class SettingsPanelDialog(
    private val activity: AppCompatActivity,
    private val prefs: PrefsManager,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onReleaseMiniPlayer()
        fun onThemeChanged()
        fun onFontScaleChanged()
        fun onShowAccountStatus()
        fun onShowQrTransfer()
        fun onShowSleepTimer(onUpdated: () -> Unit)
        fun onShowSubtitleStyle(onUpdated: () -> Unit)
        fun onShowServerProfiles()
        fun onRestoreHiddenCategories()
        fun onRestoreHiddenStreams()
        fun onManagePreferredAffiliates(onUpdated: () -> Unit)
        fun onManageReminders(onUpdated: () -> Unit)
        fun onShowCrashLogs(onUpdated: () -> Unit)
        fun onToggleTvLauncher(enabled: Boolean)
        fun onConfigureParentalPin(onUpdated: () -> Unit)
        fun onAutoBlockAdultCategories()
        fun onCheckUpdates()
    }

    private data class SettingRow(
        val icon: String,
        val title: String,
        val desc: String,
        val value: String,
        val highlightValue: Boolean = false,
        val onClick: () -> Unit
    )

    private var currentSection = 0
    private lateinit var binding: DialogSettingsBinding
    private lateinit var dialog: Dialog

    fun show() {
        dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        binding = DialogSettingsBinding.inflate(LayoutInflater.from(activity))
        dialog.setContentView(binding.root)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        binding.tvSettingsVersion.text = "v${BuildConfig.VERSION_NAME}"
        binding.btnSettingsBack.setOnClickListener { dialog.dismiss() }

        val compactMobile = DeviceUtils.isCompactMobile(activity)
        binding.settingsSidebar.visibility = if (compactMobile) View.GONE else View.VISIBLE
        binding.mobileSectionBar.visibility = if (compactMobile) View.VISIBLE else View.GONE

        val tvTabs = listOf(
            binding.secPlayer, binding.secAppearance, binding.secTvBox, binding.secAccount, binding.secSecurity
        )
        val mobileTabs = listOf(
            binding.mSecPlayer, binding.mSecAppearance, binding.mSecTvBox, binding.mSecAccount, binding.mSecSecurity
        )

        tvTabs.forEachIndexed { idx, view ->
            view.setOnClickListener { selectSection(idx) }
        }
        mobileTabs.forEachIndexed { idx, view ->
            view.setOnClickListener { selectSection(idx) }
        }

        applyThemeColors()
        selectSection(0)
        dialog.show()

        if (!compactMobile) {
            binding.secPlayer.post { binding.secPlayer.requestFocus() }
        }
    }

    private fun applyThemeColors() {
        binding.settingsRoot.setBackgroundColor(ThemeUtils.bgColor(activity))
        binding.settingsHeader.setBackgroundColor(ThemeUtils.headerColor(activity))
        binding.settingsSidebar.setBackgroundColor(ThemeUtils.sidebarColor(activity))
        binding.mobileSectionBar.setBackgroundColor(ThemeUtils.sidebarColor(activity))
        binding.tvSectionHeading.setTextColor(ThemeUtils.accentColor(activity))
    }

    private fun selectSection(index: Int) {
        currentSection = index
        val tvTabs = listOf(
            binding.secPlayer, binding.secAppearance, binding.secTvBox, binding.secAccount, binding.secSecurity
        )
        val mobileTabs = listOf(
            binding.mSecPlayer, binding.mSecAppearance, binding.mSecTvBox, binding.mSecAccount, binding.mSecSecurity
        )
        val primary = ContextCompat.getColor(activity, R.color.text_primary)
        tvTabs.forEachIndexed { i, v ->
            v.isSelected = (i == index)
            v.setTextColor(if (i == index) Color.WHITE else primary)
        }
        mobileTabs.forEachIndexed { i, v ->
            v.isSelected = (i == index)
            v.setTextColor(if (i == index) Color.WHITE else primary)
        }

        binding.tvSectionHeading.text = when (index) {
            0 -> "Player & Áudio"
            1 -> "Aparência & Leitura"
            2 -> "TV Box & Automação"
            3 -> "Conta & Sincronização"
            else -> "Segurança & Sistema"
        }
        renderCards()
    }

    private fun renderCards() {
        val rows = when (currentSection) {
            0 -> buildPlayerRows()
            1 -> buildAppearanceRows()
            2 -> buildTvBoxRows()
            3 -> buildAccountRows()
            else -> buildSecurityRows()
        }

        val container = binding.settingsCardsContainer
        container.removeAllViews()
        val inflater = LayoutInflater.from(activity)
        val accent = ThemeUtils.accentColor(activity)
        val mutedText = ContextCompat.getColor(activity, R.color.text_secondary)

        rows.forEach { row ->
            val card = ItemSettingCardBinding.inflate(inflater, container, false)
            card.tvSettingIcon.text = row.icon
            card.tvSettingTitle.text = row.title
            card.tvSettingDesc.text = row.desc
            card.tvSettingValue.text = row.value
            card.tvSettingValue.setTextColor(if (row.highlightValue) accent else mutedText)
            card.root.setOnClickListener { row.onClick() }
            container.addView(card.root)
        }
    }

    private fun buildPlayerRows(): List<SettingRow> {
        val isHls = prefs.isPreferHlsLive()
        val isSw = prefs.isSoftwareVideoDecoder()
        val levelerMode = prefs.getAudioLevelerMode()
        val levelerText = when (levelerMode) {
            3 -> "Modo Noturno (Voz)"
            2 -> "Forte (Anti-Pico)"
            1 -> "Suave"
            else -> "Desativado"
        }
        val vodAudioMode = prefs.getVodAudioOutputMode()
        val vodAudioText = when (vodAudioMode) {
            1 -> "Estéreo 2.0 • Auto VLC"
            2 -> "Estéreo 2.0 • OpenSL ES"
            3 -> "HDMI Passthrough 5.1"
            else -> "Estéreo 2.0 • AudioTrack"
        }
        val bufMode = prefs.getBufferProfile()
        val bufText = when (bufMode) {
            0 -> "Rápido (1.5s)"
            1 -> "Normal (2.5s)"
            2 -> "Estável (5s)"
            else -> "Anti-Travamento (10s)"
        }
        val audioLangs = listOf(PrefsManager.LANG_PT, PrefsManager.LANG_EN, PrefsManager.LANG_ES, PrefsManager.LANG_ORIG)
        val curAudioLang = prefs.getPreferredAudioLang()
        val subLangs = listOf(PrefsManager.SUB_AUTO_PT, PrefsManager.SUB_PT, PrefsManager.SUB_EN, PrefsManager.SUB_ES, PrefsManager.SUB_OFF)
        val curSubLang = prefs.getPreferredSubtitleLang()
        val autoNext = prefs.isAutoPlayNextEpisode()
        val subSize = when (prefs.getSubtitleSize()) { 0 -> "Pequena"; 2 -> "Grande"; else -> "Média" }
        val subColor = if (prefs.getSubtitleColor() == 1) "Amarela" else "Branca"
        val clockOn = prefs.isPlayerClockEnabled()

        return listOf(
            SettingRow(
                icon = "📡",
                title = "Protocolo de TV Ao Vivo",
                desc = "Alterne entre MPEG-TS (mais rápido) e HLS (.m3u8, mais estável em Wi-Fi).",
                value = if (isHls) "HLS (.m3u8)" else "MPEG-TS (.ts)",
                highlightValue = true
            ) {
                prefs.setPreferHlsLive(!isHls)
                callbacks.onReleaseMiniPlayer()
                renderCards()
            },
            SettingRow(
                icon = "🎞",
                title = "Decodificador de Vídeo",
                desc = "Hardware (HW) é mais leve; use Software (SW) se algum canal ficar sem imagem.",
                value = if (isSw) "Software (SW)" else "Hardware (HW)",
                highlightValue = true
            ) {
                prefs.setSoftwareVideoDecoder(!isSw)
                callbacks.onReleaseMiniPlayer()
                renderCards()
            },
            SettingRow(
                icon = "🗣️",
                title = "Idioma Preferido de Áudio",
                desc = "Seleciona automaticamente a faixa de áudio preferida em filmes, séries e canais.",
                value = com.streamx.lite.player.TrackLanguageMatcher.audioLangLabel(curAudioLang),
                highlightValue = true
            ) {
                val idx = audioLangs.indexOf(curAudioLang).coerceAtLeast(0)
                prefs.setPreferredAudioLang(audioLangs[(idx + 1) % audioLangs.size])
                callbacks.onReleaseMiniPlayer()
                renderCards()
            },
            SettingRow(
                icon = "📝",
                title = "Idioma Preferido de Legendas",
                desc = "Ativa legenda automaticamente no idioma escolhido (ou apenas quando o áudio for estrangeiro).",
                value = com.streamx.lite.player.TrackLanguageMatcher.subLangLabel(curSubLang),
                highlightValue = curSubLang != PrefsManager.SUB_OFF
            ) {
                val idx = subLangs.indexOf(curSubLang).coerceAtLeast(0)
                prefs.setPreferredSubtitleLang(subLangs[(idx + 1) % subLangs.size])
                renderCards()
            },
            SettingRow(
                icon = "⏭",
                title = "Próximo Episódio Automático",
                desc = "Exibe contagem regressiva ao fim do episódio e inicia o próximo automaticamente.",
                value = if (autoNext) "ATIVADO" else "DESATIVADO",
                highlightValue = autoNext
            ) {
                prefs.setAutoPlayNextEpisode(!autoNext)
                renderCards()
            },
            SettingRow(
                icon = "🔊",
                title = "Nivelador de Volume / Modo Noturno",
                desc = "Evita sustos com comerciais altos ou equilibra voz e explosões à noite.",
                value = levelerText,
                highlightValue = levelerMode > 0
            ) {
                prefs.setAudioLevelerMode((levelerMode + 1) % 4)
                callbacks.onReleaseMiniPlayer()
                renderCards()
            },
            SettingRow(
                icon = "🎧",
                title = "Saída de Áudio (Filmes e Séries)",
                desc = "Troque o motor de saída se algum filme 5.1 AC3/EAC3 ficar sem som na TV Box.",
                value = vodAudioText,
                highlightValue = true
            ) {
                prefs.setVodAudioOutputMode((vodAudioMode + 1) % 4)
                renderCards()
            },
            SettingRow(
                icon = "⏱",
                title = "Perfil de Buffer de Rede",
                desc = "Normal (2.5s) é o padrão equilibrado; use Estável (5s) ou Anti-Travamento (10s) se a lista oscilar.",
                value = bufText,
                highlightValue = true
            ) {
                prefs.setBufferProfile((bufMode + 1) % 4)
                callbacks.onReleaseMiniPlayer()
                renderCards()
            },
            SettingRow(
                icon = "💬",
                title = "Estilo das Legendas",
                desc = "Defina o tamanho e a cor das legendas em filmes e séries.",
                value = "$subSize • $subColor",
                highlightValue = true
            ) {
                callbacks.onShowSubtitleStyle { renderCards() }
            },
            SettingRow(
                icon = "🌐",
                title = "Fonte Extra de Legendas (Wyzie)",
                desc = "OpenSubtitles já funciona grátis. Opcionalmente, cole uma chave gratuita do Wyzie Subs.",
                value = if (prefs.getWyzieApiKey().isNotBlank()) "Chave ativa" else "OpenSubtitles",
                highlightValue = prefs.getWyzieApiKey().isNotBlank()
            ) {
                val input = android.widget.EditText(activity).apply {
                    hint = "Chave API do Wyzie Subs (opcional)"
                    setText(prefs.getWyzieApiKey())
                    setSingleLine(true)
                }
                androidx.appcompat.app.AlertDialog.Builder(activity)
                    .setTitle("Chave API Wyzie Subs (Opcional)")
                    .setMessage("O OpenSubtitles v3 já vem ativo sem conta. Se quiser mais fontes (SubDL, Podnapisi), cole sua chave gratuita de sub.wyzie.io:")
                    .setView(input)
                    .setPositiveButton("Salvar") { _, _ ->
                        prefs.setWyzieApiKey(input.text?.toString().orEmpty())
                        renderCards()
                    }
                    .setNeutralButton("Limpar") { _, _ ->
                        prefs.setWyzieApiKey("")
                        renderCards()
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            },
            SettingRow(
                icon = "📱",
                title = "Tela Dividida no Celular",
                desc = "Reproduz canais e filmes na metade superior da tela mantendo o menu de escolha embaixo (toque em ⛶ para tela cheia).",
                value = if (prefs.isMobileSplitPlayerEnabled()) "ATIVADO" else "Tela Cheia Direta",
                highlightValue = prefs.isMobileSplitPlayerEnabled()
            ) {
                prefs.setMobileSplitPlayerEnabled(!prefs.isMobileSplitPlayerEnabled())
                renderCards()
            },
            SettingRow(
                icon = "🕒",
                title = "Relógio Fixo no Player",
                desc = "Exibe discretamente a hora atual no canto superior durante a tela cheia.",
                value = if (clockOn) "ATIVADO" else "DESATIVADO",
                highlightValue = clockOn
            ) {
                prefs.setPlayerClockEnabled(!clockOn)
                renderCards()
            }
        )
    }

    private fun buildAppearanceRows(): List<SettingRow> {
        val layoutMode = prefs.getUiLayoutMode()
        val themeMode = prefs.getAppTheme()
        val fontMode = prefs.getFontScaleMode()
        return listOf(
            SettingRow(
                icon = "📺",
                title = "Estilo de Interface",
                desc = "Alterne entre o visual Clássico (3 colunas SKY) e o modo UniTV (lista vermelha à esquerda + vídeo grande à direita).",
                value = if (layoutMode == 1) "UniTV (Oficial)" else "Clássico (SKY)",
                highlightValue = true
            ) {
                val nextLayout = if (layoutMode == 1) 0 else 1
                prefs.setUiLayoutMode(nextLayout)
                if (nextLayout == 1) {
                    prefs.setAppTheme(ThemeUtils.THEME_UNITV)
                }
                applyThemeColors()
                callbacks.onThemeChanged()
                renderCards()
            },
            SettingRow(
                icon = "🎨",
                title = "Tema Visual",
                desc = "Troque entre Azul Sky, AMOLED, Cinema Vermelho, Cinema Dark ou UniTV Oficial.",
                value = ThemeUtils.themeName(themeMode),
                highlightValue = true
            ) {
                val next = (themeMode + 1) % 5
                prefs.setAppTheme(next)
                applyThemeColors()
                callbacks.onThemeChanged()
                renderCards()
            },
            SettingRow(
                icon = "🔤",
                title = "Tamanho da Fonte na Grade",
                desc = "Aumenta os textos de canais e categorias para leitura à distância na TV.",
                value = ThemeUtils.fontScaleName(fontMode),
                highlightValue = fontMode > 0
            ) {
                val next = (fontMode + 1) % 3
                prefs.setFontScaleMode(next)
                dialog.dismiss()
                callbacks.onFontScaleChanged()
            }
        )
    }

    private fun buildTvBoxRows(): List<SettingRow> {
        val autoStart = prefs.isAutoStartTv()
        val launchBoot = prefs.isLaunchOnBoot()
        val bgEpg = prefs.isBackgroundEpgSyncEnabled()
        val tvLauncher = prefs.isTvLauncherIntegrationEnabled()
        val app = activity.application as StreamXApp
        val sleepMin = app.getSleepRemainingMinutes()
        val remindersCount = try { app.database.getUpcomingEpgReminders().size } catch (_: Throwable) { 0 }

        val rows = mutableListOf(
            SettingRow(
                icon = "▶",
                title = "Abrir Direto no Último Canal",
                desc = "Ao abrir o app, inicia imediatamente em tela cheia no último canal assistido.",
                value = if (autoStart) "ATIVADO" else "DESATIVADO",
                highlightValue = autoStart
            ) {
                prefs.setAutoStartTv(!autoStart)
                renderCards()
            },
            SettingRow(
                icon = "⚡",
                title = "Iniciar ao Ligar a TV Box",
                desc = "Abre o Welington IPTV Player automaticamente quando a TV Box liga.",
                value = if (launchBoot) "ATIVADO" else "DESATIVADO",
                highlightValue = launchBoot
            ) {
                prefs.setLaunchOnBoot(!launchBoot)
                renderCards()
            },
            SettingRow(
                icon = "🌙",
                title = "Sleep Timer (Desligamento)",
                desc = "Fecha o player automaticamente após 15, 30, 60 ou 90 minutos.",
                value = if (sleepMin > 0) "${sleepMin} min" else "Desativado",
                highlightValue = sleepMin > 0
            ) {
                callbacks.onShowSleepTimer { renderCards() }
            },
            SettingRow(
                icon = "🔔",
                title = "Lembretes de Programação (EPG)",
                desc = "Gerencie seus alertas agendados (notificação ou troca automática de canal).",
                value = if (remindersCount > 0) "$remindersCount agendado(s)" else "Nenhum",
                highlightValue = remindersCount > 0
            ) {
                callbacks.onManageReminders { renderCards() }
            },
            SettingRow(
                icon = "📍",
                title = "Filiais Preferidas (Ocultar Repetidas)",
                desc = "Escolha apenas 1 filial por emissora (Globo, SBT, Record, Band...) para limpar o scroll de canais.",
                value = run {
                    val cnt = prefs.getAllPreferredAffiliates().size
                    if (cnt == 0) "Todas visíveis" else "$cnt rede(s) filtrada(s)"
                },
                highlightValue = prefs.getAllPreferredAffiliates().isNotEmpty()
            ) {
                callbacks.onManagePreferredAffiliates { renderCards() }
            },
            SettingRow(
                icon = "📅",
                title = "EPG Externo Automático (Brasil)",
                desc = "Usa guias brasileiros (epgshare01 + EPG-Scrapper-BR) quando o servidor não tem programação.",
                value = if (prefs.isExternalEpgEnabled()) com.streamx.lite.data.XmltvEpgFallback.getStatusSummary() else "DESATIVADO",
                highlightValue = prefs.isExternalEpgEnabled()
            ) {
                val next = !prefs.isExternalEpgEnabled()
                prefs.setExternalEpgEnabled(next)
                if (next) {
                    com.streamx.lite.data.XmltvEpgFallback.warmUpAsync(force = false) {
                        activity.runOnUiThread {
                            if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                                renderCards()
                            }
                        }
                    }
                }
                renderCards()
            },
            SettingRow(
                icon = "🔄",
                title = "Atualizar EPG em Segundo Plano (Wi-Fi)",
                desc = "Usa WorkManager para manter o guia atualizado a cada 12h apenas em Wi-Fi/cabo.",
                value = if (bgEpg) "ATIVADO (12h)" else "DESATIVADO",
                highlightValue = bgEpg
            ) {
                val next = !bgEpg
                prefs.setBackgroundEpgSyncEnabled(next)
                com.streamx.lite.work.EpgSyncWorker.syncSchedule(activity)
                renderCards()
            },
            SettingRow(
                icon = "🔗",
                title = "Link XMLTV Extra e Atualizar EPG",
                desc = "Cole um link XMLTV (.xml ou .xml.gz) opcional ou force a atualização agora.",
                value = if (prefs.getCustomEpgUrl().isNotBlank()) "Link ativo" else "Fontes padrão",
                highlightValue = prefs.getCustomEpgUrl().isNotBlank()
            ) {
                val input = android.widget.EditText(activity).apply {
                    hint = "https://exemplo.com/epg.xml.gz (opcional)"
                    setText(prefs.getCustomEpgUrl())
                    setSingleLine(true)
                }
                androidx.appcompat.app.AlertDialog.Builder(activity)
                    .setTitle("Fonte XMLTV Extra (EPG)")
                    .setMessage("Deixe vazio para usar apenas as fontes brasileiras embutidas (epgshare01 + EPG-Scrapper-BR).")
                    .setView(input)
                    .setPositiveButton("Salvar e Atualizar") { _, _ ->
                        prefs.setCustomEpgUrl(input.text?.toString().orEmpty())
                        prefs.setExternalEpgEnabled(true)
                        Toast.makeText(activity, "Atualizando EPG externo em segundo plano...", Toast.LENGTH_SHORT).show()
                        com.streamx.lite.data.XmltvEpgFallback.warmUpAsync(force = true) { status ->
                            activity.runOnUiThread {
                                if (!activity.isFinishing && !activity.isDestroyed) {
                                    Toast.makeText(activity, "EPG externo: $status", Toast.LENGTH_SHORT).show()
                                    if (dialog.isShowing) renderCards()
                                }
                            }
                        }
                        renderCards()
                    }
                    .setNeutralButton("Limpar Link") { _, _ ->
                        prefs.setCustomEpgUrl("")
                        renderCards()
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
        )

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && DeviceUtils.isTv(activity)) {
            rows.add(
                SettingRow(
                    icon = "📺",
                    title = "Tela Inicial do Android TV (Watch Next)",
                    desc = "Exibe 'Continuar Assistindo' e favoritos diretamente na Home do Android TV.",
                    value = if (tvLauncher) "ATIVADO" else "DESATIVADO",
                    highlightValue = tvLauncher
                ) {
                    val next = !tvLauncher
                    prefs.setTvLauncherIntegrationEnabled(next)
                    callbacks.onToggleTvLauncher(next)
                    renderCards()
                }
            )
        }
        return rows
    }

    private fun buildAccountRows(): List<SettingRow> {
        val activeProfile = prefs.getActiveProfile()
        val profileBadge = if (activeProfile != null) {
            if (activeProfile.isKids) "👶 ${activeProfile.name}" else activeProfile.name
        } else "Gerenciar"
        return listOf(
            SettingRow(
                icon = "👥",
                title = "Perfis & Listas (Multi-Perfil)",
                desc = "Troque entre familiares ou servidores com favoritos, histórico e PIN independentes.",
                value = profileBadge,
                highlightValue = true
            ) {
                dialog.dismiss()
                callbacks.onShowServerProfiles()
            },
            SettingRow(
                icon = "📋",
                title = "Status da Conta e Validade",
                desc = "Consulte data de vencimento, conexões ativas e status da sua lista.",
                value = "Ver status",
                highlightValue = true
            ) {
                callbacks.onShowAccountStatus()
            },
            SettingRow(
                icon = "📱",
                title = "Parear Celular ↔ TV (QR Code)",
                desc = "Envie lista M3U, conta Xtream, favoritos e histórico pela rede Wi-Fi local.",
                value = "Abrir QR",
                highlightValue = true
            ) {
                dialog.dismiss()
                callbacks.onShowQrTransfer()
            },
            SettingRow(
                icon = "👁",
                title = "Reexibir Categorias Ocultas",
                desc = "Restaura todas as categorias removidas no modo UniTV, barra lateral ou menu rápido.",
                value = "Restaurar",
                highlightValue = false
            ) {
                callbacks.onRestoreHiddenCategories()
            },
            SettingRow(
                icon = "📺",
                title = "Reexibir Canais Ocultos",
                desc = "Restaura todos os canais individuais que você removeu manualmente da lista.",
                value = "Restaurar",
                highlightValue = false
            ) {
                callbacks.onRestoreHiddenStreams()
            }
        )
    }

    private fun buildSecurityRows(): List<SettingRow> {
        val pinActive = prefs.hasParentalPin()
        val crashCount = com.streamx.lite.data.CrashLogManager.getLogCount(activity)
        return listOf(
            SettingRow(
                icon = "🔒",
                title = "Controle Parental (PIN)",
                desc = "Proteja categorias bloqueadas neste perfil com uma senha numérica de 4 dígitos.",
                value = if (pinActive) "ATIVADO" else "DESATIVADO",
                highlightValue = pinActive
            ) {
                callbacks.onConfigureParentalPin {
                    if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) renderCards()
                }
            },
            SettingRow(
                icon = "🔞",
                title = "Bloquear Categorias +18 Automaticamente",
                desc = "Detecta e bloqueia pastas adultas na lista atual (PIN padrão: 0000).",
                value = "Aplicar",
                highlightValue = false
            ) {
                callbacks.onAutoBlockAdultCategories()
            },
            SettingRow(
                icon = "🐞",
                title = "Logs de Erros Locais (Diagnóstico)",
                desc = "Visualize erros gravados no aparelho e exporte pelo celular ou QR Code (sem telemetria).",
                value = if (crashCount > 0) "$crashCount registro(s)" else "Limpo",
                highlightValue = crashCount > 0
            ) {
                callbacks.onShowCrashLogs {
                    if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) renderCards()
                }
            },
            SettingRow(
                icon = "🧹",
                title = "Limpar Cache de Capas, Logos e Legendas",
                desc = "Libera memória e remove capas, logos e legendas temporárias em cache.",
                value = "Limpar",
                highlightValue = false
            ) {
                try {
                    activity.imageLoader.memoryCache?.clear()
                    activity.imageLoader.diskCache?.clear()
                    (activity.application as StreamXApp).clearSubtitleCache()
                    Toast.makeText(activity, "Cache de capas, logos e legendas limpo com sucesso.", Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {
                    Toast.makeText(activity, "Cache limpo.", Toast.LENGTH_SHORT).show()
                }
            },
            SettingRow(
                icon = "🚀",
                title = "Verificar Atualizações (OTA)",
                desc = "Procura novas versões do Welington IPTV Player no GitHub.",
                value = "v${BuildConfig.VERSION_NAME}",
                highlightValue = true
            ) {
                dialog.dismiss()
                callbacks.onCheckUpdates()
            }
        )
    }
}
