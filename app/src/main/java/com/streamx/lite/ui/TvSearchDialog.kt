package com.streamx.lite.ui

import com.streamx.lite.R

import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.streamx.lite.data.ArtworkFallbackResolver
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fullscreen Netflix / YouTube TV-style search overlay for TV Box remotes (no mic needed):
 * - Left pane: query display, Space / Backspace / Clear actions, and a compact 6x6 (A-Z, 0-9) keyboard.
 * - Right pane: scope filter tabs (Tudo / TV / Filmes / Séries), recent search chips, and live results.
 */
class TvSearchDialog(
    private val activity: AppCompatActivity,
    private val db: IptvDatabase,
    private val prefs: PrefsManager,
    private val artworkResolver: ArtworkFallbackResolver,
    private val hideBlocked: Boolean,
    private val initialQuery: String = "",
    private val initialTypeFilter: String? = null,
    private val onPickItem: (StreamItem) -> Unit
) {
    private var dialog: Dialog? = null
    private var queryText: String = initialQuery.trim()
    private var selectedTypeFilter: String? = initialTypeFilter
    private var searchJob: Job? = null

    private lateinit var tvQueryDisplay: TextView
    private lateinit var tvStatusLabel: TextView
    private lateinit var recentScroll: HorizontalScrollView
    private lateinit var recentContainer: LinearLayout
    private lateinit var rvResults: RecyclerView
    private lateinit var resultsAdapter: SearchResultAdapter
    private val filterViews = LinkedHashMap<String?, TextView>()
    private var rightEdgeKeyId: Int = View.NO_ID

    private val keys = listOf(
        "A", "B", "C", "D", "E", "F",
        "G", "H", "I", "J", "K", "L",
        "M", "N", "O", "P", "Q", "R",
        "S", "T", "U", "V", "W", "X",
        "Y", "Z", "0", "1", "2", "3",
        "4", "5", "6", "7", "8", "9"
    )

    fun show() {
        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val bg = ThemeUtils.bgColor(activity)
        val header = ThemeUtils.headerColor(activity)
        val surface = ThemeUtils.surfaceColor(activity)
        val accent = ThemeUtils.accentColor(activity)
        val accentFill = ThemeUtils.accentFillColor(activity)
        val border = ThemeUtils.borderColor(activity)

        val dlg = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
        }
        dialog = dlg

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(px(22), px(16), px(22), px(12))
        }

        // Top bar
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(12))
        }
        val titleTv = TextView(activity).apply {
            text = "🔍  BUSCA RÁPIDA"
            setTextColor(accent)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            letterSpacing = 0.06f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = makeActionButton("✕ Fechar", surface, accentFill, accent, border, px(14), px(7)) {
            dlg.dismiss()
        }
        topBar.addView(titleTv)
        topBar.addView(closeBtn)
        root.addView(topBar)

        // Main 2-column split
        val split = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        // LEFT COLUMN: Query display + action keys + 6x6 keyboard
        val leftPane = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.39f).apply {
                marginEnd = px(18)
            }
            background = ThemeUtils.makePillDrawable(activity, header, border, 14f)
            setPadding(px(14), px(14), px(14), px(14))
        }

        tvQueryDisplay = TextView(activity).apply {
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            background = ThemeUtils.makePillDrawable(activity, surface, accent, 10f)
            setPadding(px(12), px(10), px(12), px(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(10)
            }
        }
        leftPane.addView(tvQueryDisplay)

        // Action row: Espaço | Apagar | Limpar
        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(10)
            }
        }
        val btnSpace = makeActionButton("␣ Espaço", surface, accentFill, accent, border, px(8), px(9)) {
            if (queryText.isNotEmpty() && !queryText.endsWith(" ")) {
                queryText += " "
                onQueryUpdated()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f).apply { marginEnd = px(6) }
            gravity = Gravity.CENTER
        }
        val btnBack = makeActionButton("⌫ Apagar", surface, accentFill, accent, border, px(8), px(9)) {
            if (queryText.isNotEmpty()) {
                queryText = queryText.dropLast(1)
                onQueryUpdated()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f).apply { marginEnd = px(6) }
            gravity = Gravity.CENTER
        }
        val btnClear = makeActionButton("✕ Limpar", surface, accentFill, accent, border, px(8), px(9)) {
            if (queryText.isNotEmpty()) {
                queryText = ""
                onQueryUpdated()
            }
        }.apply {
            id = View.generateViewId()
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.95f)
            gravity = Gravity.CENTER
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    val target = filterViews[selectedTypeFilter] ?: filterViews.values.firstOrNull()
                    target?.requestFocus()
                    return@setOnKeyListener target != null
                }
                false
            }
        }
        actionRow.addView(btnSpace)
        actionRow.addView(btnBack)
        actionRow.addView(btnClear)
        leftPane.addView(actionRow)

        // 6x6 Keyboard Grid
        val grid = GridLayout(activity).apply {
            columnCount = 6
            rowCount = 6
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        var firstKeyView: View? = null
        keys.forEachIndexed { index, ch ->
            val keyNormal = ThemeUtils.makePillDrawable(activity, surface, border, 8f)
            val keyFocused = ThemeUtils.makePillDrawable(activity, accentFill, accent, 8f).apply {
                setStroke(px(2), accent)
            }
            val btn = TextView(activity).apply {
                text = ch
                setTextColor(Color.WHITE)
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                background = keyNormal
                layoutParams = GridLayout.LayoutParams(
                    GridLayout.spec(index / 6, 1f),
                    GridLayout.spec(index % 6, 1f)
                ).apply {
                    width = 0
                    height = 0
                    setMargins(px(3), px(3), px(3), px(3))
                }
                setOnFocusChangeListener { v, hasFocus ->
                    v.background = if (hasFocus) keyFocused else keyNormal
                    v.animate().scaleX(if (hasFocus) 1.07f else 1f).scaleY(if (hasFocus) 1.07f else 1f).setDuration(90).start()
                }
                setOnClickListener {
                    if (queryText.length < 40) {
                        queryText += ch.lowercase()
                        onQueryUpdated()
                    }
                }
                if (index % 6 == 5) {
                    setOnKeyListener { _, keyCode, event ->
                        if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            if (index == 5) {
                                // Top-right key 'F' -> jump straight to Filter Tabs (Tudo / TV / Filmes / Séries)
                                val tab = filterViews[selectedTypeFilter] ?: filterViews.values.firstOrNull()
                                if (tab != null) {
                                    tab.requestFocus()
                                    return@setOnKeyListener true
                                }
                            } else {
                                // Rows 2..6 (L, R, X, 3, 9) -> jump to Results if available, else Recent Chips, else Filter Tabs
                                val firstResult = rvResults.findViewHolderForAdapterPosition(0)?.itemView
                                if (firstResult != null) {
                                    firstResult.requestFocus()
                                    return@setOnKeyListener true
                                }
                                if (recentScroll.visibility == View.VISIBLE && recentContainer.childCount > 0) {
                                    recentContainer.getChildAt(0).requestFocus()
                                    return@setOnKeyListener true
                                }
                                val tab = filterViews[selectedTypeFilter] ?: filterViews.values.firstOrNull()
                                if (tab != null) {
                                    tab.requestFocus()
                                    return@setOnKeyListener true
                                }
                            }
                        }
                        false
                    }
                }
            }
            btn.id = View.generateViewId()
            if (index == 5) rightEdgeKeyId = btn.id
            grid.addView(btn)
            if (firstKeyView == null) firstKeyView = btn
        }
        leftPane.addView(grid)
        split.addView(leftPane)

        // RIGHT COLUMN: Filter tabs + Recent chips + Live results RecyclerView
        val rightPane = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.61f)
        }

        val filterRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(10)
            }
        }
        val filterDefs = listOf(
            null to "Tudo",
            StreamType.LIVE to "TV ao Vivo",
            StreamType.VOD to "Filmes",
            StreamType.SERIES to "Séries"
        )
        filterViews.clear()
        for ((typeVal, label) in filterDefs) {
            val tab = TextView(activity).apply {
                id = View.generateViewId()
                text = label
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                setPadding(px(14), px(8), px(14), px(8))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = px(8)
                }
                setOnFocusChangeListener { _, _ -> refreshFilterTabStyles() }
                setOnClickListener {
                    selectedTypeFilter = typeVal
                    refreshFilterTabStyles()
                    triggerSearch(immediate = true)
                }
            }
            filterViews[typeVal] = tab
            filterRow.addView(tab)
        }
        val tabList = filterViews.values.toList()
        for (i in tabList.indices) {
            if (i == 0) tabList[i].nextFocusLeftId = btnClear.id
            else tabList[i].nextFocusLeftId = tabList[i - 1].id
            if (i + 1 < tabList.size) tabList[i].nextFocusRightId = tabList[i + 1].id
        }
        rightPane.addView(filterRow)

        // Recent searches chips bar
        recentScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        recentContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        recentScroll.addView(recentContainer)
        rightPane.addView(recentScroll)

        tvStatusLabel = TextView(activity).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12.5f
            setPadding(px(2), 0, 0, px(6))
        }
        rightPane.addView(tvStatusLabel)

        resultsAdapter = SearchResultAdapter(activity.lifecycleScope, artworkResolver, surface, accentFill, accent, border) { picked ->
            if (queryText.trim().length >= 2) {
                prefs.addRecentSearch(queryText.trim())
            }
            dlg.dismiss()
            onPickItem(picked)
        }
        rvResults = RecyclerView(activity).apply {
            id = View.generateViewId()
            layoutManager = LinearLayoutManager(activity)
            adapter = resultsAdapter
            itemAnimator = null
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        rightPane.addView(rvResults)
        split.addView(rightPane)
        root.addView(split)

        // Footer hint
        val footer = TextView(activity).apply {
            text = "▲▼◀▶ Navegar   •   OK Digitar ou Abrir   •   Direita ir para Resultados   •   Voltar Fechar"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            setPadding(px(2), px(8), 0, 0)
        }
        root.addView(footer)

        dlg.setContentView(root)
        dlg.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DEL -> {
                        if (queryText.isNotEmpty()) {
                            queryText = queryText.dropLast(1)
                            onQueryUpdated()
                            return@setOnKeyListener true
                        }
                    }
                    in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                        val digit = (keyCode - KeyEvent.KEYCODE_0).toString()
                        if (queryText.length < 40) {
                            queryText += digit
                            onQueryUpdated()
                            return@setOnKeyListener true
                        }
                    }
                }
            }
            false
        }
        dlg.setOnDismissListener { searchJob?.cancel() }
        dlg.show()

        refreshFilterTabStyles()
        renderRecentChips()
        onQueryUpdated(immediate = true)
        firstKeyView?.requestFocus()
    }

    private fun makeActionButton(
        label: String,
        surface: Int,
        accentFill: Int,
        accent: Int,
        border: Int,
        padH: Int,
        padV: Int,
        onClick: () -> Unit
    ): TextView {
        val normal = ThemeUtils.makePillDrawable(activity, surface, border, 8f)
        val focused = ThemeUtils.makePillDrawable(activity, accentFill, accent, 8f)
        return TextView(activity).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            isFocusable = true
            isClickable = true
            background = normal
            setPadding(padH, padV, padH, padV)
            setOnFocusChangeListener { v, hasFocus -> v.background = if (hasFocus) focused else normal }
            setOnClickListener { onClick() }
        }
    }

    private fun refreshFilterTabStyles() {
        val surface = ThemeUtils.surfaceColor(activity)
        val accent = ThemeUtils.accentColor(activity)
        val accentFill = ThemeUtils.accentFillColor(activity)
        val border = ThemeUtils.borderColor(activity)
        for ((typeVal, tv) in filterViews) {
            val active = (typeVal == selectedTypeFilter)
            val focused = tv.hasFocus()
            tv.background = when {
                focused -> ThemeUtils.makePillDrawable(activity, accentFill, accent, 8f)
                active -> ThemeUtils.makePillDrawable(activity, accentFill, border, 8f)
                else -> ThemeUtils.makePillDrawable(activity, surface, border, 8f)
            }
            tv.setTextColor(if (active || focused) Color.WHITE else Color.parseColor("#CBD5E1"))
        }
    }

    private fun renderRecentChips() {
        val recents = prefs.getRecentSearches()
        recentContainer.removeAllViews()
        val activeFilterId = filterViews[selectedTypeFilter]?.id ?: filterViews.values.firstOrNull()?.id ?: View.NO_ID
        if (recents.isEmpty() || queryText.trim().length >= 2) {
            recentScroll.visibility = View.GONE
            for (tab in filterViews.values) {
                tab.nextFocusDownId = rvResults.id
            }
            return
        }
        recentScroll.visibility = View.VISIBLE
        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val surface = ThemeUtils.surfaceColor(activity)
        val accent = ThemeUtils.accentColor(activity)
        val accentFill = ThemeUtils.accentFillColor(activity)
        val border = ThemeUtils.borderColor(activity)

        val chipViews = ArrayList<TextView>()
        for (term in recents) {
            val chip = makeActionButton("🕘 $term", surface, accentFill, accent, border, px(11), px(6)) {
                queryText = term
                onQueryUpdated(immediate = true)
                rvResults.postDelayed({
                    rvResults.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                }, 180L)
            }.apply {
                id = View.generateViewId()
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = px(8)
                }
            }
            recentContainer.addView(chip)
            chipViews.add(chip)
        }
        val clearChip = makeActionButton("Limpar histórico", surface, accentFill, accent, border, px(10), px(6)) {
            prefs.clearRecentSearches()
            renderRecentChips()
            filterViews[selectedTypeFilter]?.requestFocus()
        }.apply {
            id = View.generateViewId()
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        recentContainer.addView(clearChip)
        chipViews.add(clearChip)

        // Explicit D-pad focus wiring so Up/Down NEVER jumps wildly off recent search chips
        val firstChipId = chipViews.firstOrNull()?.id ?: rvResults.id
        for (tab in filterViews.values) {
            tab.nextFocusDownId = firstChipId
        }
        for (i in chipViews.indices) {
            val c = chipViews[i]
            c.nextFocusUpId = activeFilterId
            c.nextFocusDownId = if (resultsAdapter.itemCount > 0) rvResults.id else c.id
            if (i == 0 && rightEdgeKeyId != View.NO_ID) c.nextFocusLeftId = rightEdgeKeyId
            else if (i > 0) c.nextFocusLeftId = chipViews[i - 1].id
            if (i + 1 < chipViews.size) c.nextFocusRightId = chipViews[i + 1].id
        }
    }

    private fun onQueryUpdated(immediate: Boolean = false) {
        if (queryText.isEmpty()) {
            tvQueryDisplay.text = "Digite no teclado ao lado..."
            tvQueryDisplay.setTextColor(Color.parseColor("#64748B"))
        } else {
            tvQueryDisplay.text = "${queryText}_"
            tvQueryDisplay.setTextColor(Color.WHITE)
        }
        renderRecentChips()
        triggerSearch(immediate)
    }

    private fun triggerSearch(immediate: Boolean = false) {
        searchJob?.cancel()
        val q = queryText.trim()
        if (q.length < 2) {
            resultsAdapter.submit(emptyList())
            tvStatusLabel.text = if (q.isEmpty()) {
                "Digite pelo menos 2 letras para buscar (sem precisar de acentos)."
            } else {
                "Digite mais 1 letra..."
            }
            return
        }
        tvStatusLabel.text = "Buscando \"$q\"..."
        searchJob = activity.lifecycleScope.launch {
            if (!immediate) delay(140L)
            val results = withContext(Dispatchers.IO) {
                db.searchSmart(q, selectedTypeFilter, hideBlocked, limit = 60)
            }
            resultsAdapter.submit(results)
            tvStatusLabel.text = if (results.isEmpty()) {
                "Nenhum resultado encontrado para \"$q\"."
            } else {
                "${results.size} resultado(s) para \"$q\" — aperte Direita para escolher"
            }
        }
    }

    private class SearchResultAdapter(
        private val scope: kotlinx.coroutines.CoroutineScope,
        private val artworkResolver: ArtworkFallbackResolver,
        private val surface: Int,
        private val accentFill: Int,
        private val accent: Int,
        private val border: Int,
        private val onClick: (StreamItem) -> Unit
    ) : RecyclerView.Adapter<SearchResultAdapter.VH>() {

        private val items = ArrayList<StreamItem>()

        fun submit(list: List<StreamItem>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        class VH(
            val row: LinearLayout,
            val ivLogo: ImageView,
            val tvTitle: TextView,
            val tvBadge: TextView
        ) : RecyclerView.ViewHolder(row) {
            var artJob: Job? = null
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density
            fun px(v: Int) = (v * dp).toInt()

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isClickable = true
                setPadding(px(10), px(8), px(12), px(8))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = px(7)
                }
            }
            val ivLogo = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(px(50), px(74)).apply { marginEnd = px(12) }
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val tvTitle = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(10) }
            }
            val tvBadge = TextView(ctx).apply {
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setPadding(px(8), px(3), px(8), px(3))
            }
            row.addView(ivLogo)
            row.addView(tvTitle)
            row.addView(tvBadge)
            return VH(row, ivLogo, tvTitle, tvBadge)
        }

        override fun getItemCount(): Int = items.size

        override fun onViewRecycled(holder: VH) {
            holder.artJob?.cancel()
            holder.artJob = null
            super.onViewRecycled(holder)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val ctx = holder.row.context
            val dp = ctx.resources.displayMetrics.density
            fun px(v: Int) = (v * dp).toInt()

            val isPoster = (item.type != StreamType.LIVE)
            val lp = holder.ivLogo.layoutParams as LinearLayout.LayoutParams
            lp.width = px(50)
            lp.height = if (isPoster) px(74) else px(50)
            holder.ivLogo.layoutParams = lp
            holder.ivLogo.scaleType = if (isPoster) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER

            holder.tvTitle.text = item.name
            val (badgeLabel, badgeColor) = when (item.type) {
                StreamType.LIVE -> "TV AO VIVO" to Color.parseColor("#E50914")
                StreamType.VOD -> "FILME" to Color.parseColor("#0284C7")
                else -> "SÉRIE" to Color.parseColor("#7C3AED")
            }
            holder.tvBadge.text = badgeLabel
            holder.tvBadge.setTextColor(Color.WHITE)
            holder.tvBadge.background = ThemeUtils.makePillDrawable(ctx, badgeColor, Color.TRANSPARENT, 6f)

            holder.artJob?.cancel()
            val mono = ArtworkFallbackResolver.createMonogramDrawable(item.name, isPoster = isPoster)
            val targetW = if (isPoster) 150 else 100
            val targetH = if (isPoster) 222 else 100

            fun triggerArtFallback() {
                val cached = artworkResolver.getCachedFallback(item)
                if (!cached.isNullOrBlank()) {
                    if (position in items.indices) items[position] = items[position].copy(iconUrl = cached)
                    holder.ivLogo.load(cached) {
                        size(targetW, targetH)
                        crossfade(false)
                        placeholder(mono)
                        error(mono)
                    }
                    return
                }
                holder.artJob?.cancel()
                holder.artJob = scope.launch {
                    delay(120L)
                    if (holder.bindingAdapterPosition != position) return@launch
                    val fallback = artworkResolver.resolveFallback(item)
                    if (!fallback.isNullOrBlank() && holder.bindingAdapterPosition == position) {
                        if (position in items.indices) items[position] = items[position].copy(iconUrl = fallback)
                        holder.ivLogo.load(fallback) {
                            size(targetW, targetH)
                            crossfade(false)
                            placeholder(mono)
                            error(mono)
                        }
                    }
                }
            }

            if (item.iconUrl.isNotBlank()) {
                holder.ivLogo.load(item.iconUrl) {
                    size(targetW, targetH)
                    crossfade(false)
                    placeholder(mono)
                    error(mono)
                    listener(onError = { _, _ -> triggerArtFallback() })
                }
            } else {
                holder.ivLogo.setImageDrawable(mono)
                triggerArtFallback()
            }

            val rowNormal = ThemeUtils.makePillDrawable(ctx, surface, border, 10f)
            val rowFocused = ThemeUtils.makePillDrawable(ctx, accentFill, accent, 10f).apply {
                setStroke(px(2), accent)
            }
            holder.row.background = if (holder.row.hasFocus()) rowFocused else rowNormal
            holder.row.setOnFocusChangeListener { v, hasFocus ->
                v.background = if (hasFocus) rowFocused else rowNormal
                v.animate().scaleX(if (hasFocus) 1.015f else 1f).scaleY(if (hasFocus) 1.015f else 1f).setDuration(90).start()
            }
            holder.row.setOnClickListener { onClick(item) }
        }
    }
}
