package com.streamx.lite.ui.main

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.model.CategoryItem
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lifecycle-aware ViewModel holding the catalog navigation, filtering, pagination,
 * and parental-unlock state for MainActivity so UI state survives config changes cleanly.
 */
class MainCatalogViewModel(application: Application) : AndroidViewModel(application) {

    data class PageResult(
        val generation: Long,
        val items: List<StreamItem>,
        val progressMap: Map<String, Int>,
        val continueShelfItems: List<StreamItem>,
        val endReached: Boolean
    )

    private val app: StreamXApp
        get() = getApplication()

    val prefs: PrefsManager by lazy { PrefsManager(app) }

    val db: IptvDatabase
        get() = app.database

    fun createRepo(): XtreamRepository = XtreamRepository(app.okHttpClient, db)

    var currentType: String = StreamType.LIVE
    var favoritesMode: Boolean = false
    var continueMode: Boolean = false
    var guideMode: Boolean = false
    var selectedCategoryId: String = "ALL"
    var selectedCategoryName: String = "Todos"
    var currentCategories: List<CategoryItem> = emptyList()
    var parentalUnlocked: Boolean = false
    var searchQuery: String = ""
    var globalSearchMode: Boolean = false

    var currentOffset: Int = 0
    var isLoadingPage: Boolean = false
    var streamsLoadGen: Long = 0L
    var autoSyncedVodOnce: Boolean = false
    var endReached: Boolean = false
    val pageSize: Int = 100

    fun isPosterGridMode(): Boolean =
        continueMode || (!favoritesMode && (currentType == StreamType.VOD || currentType == StreamType.SERIES))

    fun shouldHideBlocked(): Boolean =
        prefs.hasParentalPin() && !parentalUnlocked

    fun resetStateForProfileSwitch() {
        parentalUnlocked = false
        selectedCategoryId = "ALL"
        currentCategories = emptyList()
        searchQuery = ""
        currentOffset = 0
        endReached = false
        isLoadingPage = false
        autoSyncedVodOnce = false
        streamsLoadGen++
    }

    suspend fun loadCategories(allLabel: String): List<CategoryItem> = withContext(Dispatchers.IO) {
        val all = CategoryItem("ALL", allLabel, currentType)
        listOf(all) + db.getCategories(currentType)
    }

    suspend fun loadInitialPage(focusStreamId: String? = null): PageResult {
        val myGen = ++streamsLoadGen
        currentOffset = 0
        endReached = false
        isLoadingPage = true

        val initialLimit = if (!focusStreamId.isNullOrBlank() && currentType == StreamType.LIVE) 500 else pageSize
        val hideBlocked = shouldHideBlocked()
        val posterGrid = isPosterGridMode()

        return withContext(Dispatchers.IO) {
            val items = when {
                globalSearchMode && searchQuery.isNotBlank() ->
                    db.searchGlobal(searchQuery, hideBlocked, 80)
                continueMode ->
                    db.getContinueWatchingStreams(limit = 30, hideBlocked = hideBlocked)
                else ->
                    db.getStreamsPaged(
                        type = currentType,
                        categoryId = selectedCategoryId,
                        query = searchQuery,
                        favoritesOnly = favoritesMode,
                        hideBlocked = hideBlocked,
                        limit = initialLimit,
                        offset = 0,
                        sortAlphabetical = (currentType != StreamType.LIVE && prefs.isSortAlphabetical()),
                        preferredAffiliates = prefs.getAllPreferredAffiliates(),
                        qualityFilter = prefs.getLiveQualityFilter()
                    )
            }
            val progressMap = if (posterGrid) db.getWatchProgressMap() else emptyMap()
            val showShelf = !favoritesMode && !continueMode && !guideMode &&
                searchQuery.isBlank() && selectedCategoryId == "ALL" &&
                (currentType == StreamType.VOD || currentType == StreamType.SERIES)
            val shelfItems = if (showShelf) {
                db.getContinueWatchingStreams(limit = 16, hideBlocked = hideBlocked, typeFilter = currentType)
            } else {
                emptyList()
            }
            val reached = continueMode || (globalSearchMode && searchQuery.isNotBlank()) || items.size < initialLimit
            PageResult(myGen, items, progressMap, shelfItems, reached)
        }
    }

    suspend fun loadMorePage(): Pair<Long, List<StreamItem>> {
        val myGen = streamsLoadGen
        isLoadingPage = true
        val hideBlocked = shouldHideBlocked()
        val offsetSnapshot = currentOffset
        val items = withContext(Dispatchers.IO) {
            db.getStreamsPaged(
                type = currentType,
                categoryId = selectedCategoryId,
                query = searchQuery,
                favoritesOnly = favoritesMode,
                hideBlocked = hideBlocked,
                limit = pageSize,
                offset = offsetSnapshot,
                sortAlphabetical = (currentType != StreamType.LIVE && prefs.isSortAlphabetical()),
                preferredAffiliates = prefs.getAllPreferredAffiliates(),
                qualityFilter = prefs.getLiveQualityFilter()
            )
        }
        return myGen to items
    }

    suspend fun syncCatalog(creds: Credentials, onProgress: (String) -> Unit): Result<Unit> =
        createRepo().syncAll(creds, onProgress)
}
