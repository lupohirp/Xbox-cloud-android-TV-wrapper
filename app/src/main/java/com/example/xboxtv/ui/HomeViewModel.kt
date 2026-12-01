package com.example.xboxtv.ui

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.xboxtv.XboxTvApp
import com.example.xboxtv.api.CatalogApi
import com.example.xboxtv.api.CloudTitle
import com.example.xboxtv.api.GssvApi
import com.example.xboxtv.api.Http
import com.example.xboxtv.api.Product
import com.example.xboxtv.api.Profile
import com.example.xboxtv.auth.LoginExpiredException
import com.example.xboxtv.auth.NotLoggedInException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

data class GameItem(val product: Product, val titleId: String)

data class HomeRow(val title: String, val items: List<GameItem>)

class HomeViewModel : ViewModel() {
    private val app = XboxTvApp.instance

    var loading by mutableStateOf(true)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var needsLogin by mutableStateOf(false)
        private set
    /** True when the sign-in exists but expired (silent renewal instead of a full login). */
    var loginExpired by mutableStateOf(false)
        private set
    var rows by mutableStateOf<List<HomeRow>>(emptyList())
        private set
    var allGames by mutableStateOf<List<GameItem>>(emptyList())
        private set
    var profile by mutableStateOf<Profile?>(null)
        private set
    /** True while fresh data is fetched behind cached content. */
    var refreshing by mutableStateOf(false)
        private set

    private val cache = HomeCache(app)

    init {
        cache.load()?.let { snap ->
            rows = snap.rows
            allGames = snap.allGames
            profile = snap.profile
            loading = false
        }
        load()
    }

    fun load() {
        val hasCache = rows.isNotEmpty()
        loading = !hasCache
        refreshing = hasCache
        error = null
        viewModelScope.launch {
            // coroutineScope: a failing child must surface here as an exception (caught below),
            // not cancel viewModelScope's job and crash the app.
            try { coroutineScope {
                val gssv = GssvApi(Http.client, app.auth, app.settings)
                val profileJob = async { runCatching { app.xbl.profile() }.onFailure { if (it is NotLoggedInException) throw it }.getOrNull() }
                val titlesJob = async { gssv.titles() }
                val mruJob = async { gssv.recentTitles() }
                val sigls = listOf(
                    CatalogApi.SIGL_FREE_WITH_ADS,
                    CatalogApi.SIGL_STREAM_YOUR_OWN,
                    CatalogApi.SIGL_RECENTLY_ADDED,
                    CatalogApi.SIGL_GAME_PASS,
                ).map { id -> async { runCatching { app.catalog.collection(id) }.getOrNull() } }

                val titles = titlesJob.await()
                val mru = mruJob.await()
                val byProduct = HashMap<String, CloudTitle>()
                titles.forEach { t -> t.productId?.let { byProduct[it.uppercase()] = t } }
                mru.forEach { t -> t.productId?.let { byProduct.putIfAbsent(it.uppercase(), t) } }

                val products = app.catalog.products(byProduct.keys.toList())
                val playable = products.mapNotNull { p ->
                    val t = byProduct[p.productId.uppercase()] ?: return@mapNotNull null
                    GameItem(p, t.titleId.ifBlank { p.xcloudTitleId ?: return@mapNotNull null })
                }.sortedBy { it.product.title.lowercase() }
                val byId = playable.associateBy { it.product.productId.uppercase() }

                val out = ArrayList<HomeRow>()
                val recent = mru.mapNotNull { it.productId?.uppercase()?.let(byId::get) }
                if (recent.isNotEmpty()) out += HomeRow("Continua a giocare", recent)

                sigls.mapNotNull { it.await() }.forEach { c ->
                    val items = c.productIds.mapNotNull { byId[it.uppercase()] }
                    if (items.isNotEmpty()) out += HomeRow(c.title, items)
                }

                playable.flatMap { g -> g.product.categories.take(1).map { it to g } }
                    .groupBy({ it.first }, { it.second })
                    .filterValues { it.size >= 3 }
                    .toSortedMap()
                    .forEach { (genre, items) -> out += HomeRow(genre, items) }

                if (playable.isNotEmpty()) out += HomeRow("Tutti i giochi (A-Z)", playable)

                val freshProfile = profileJob.await() ?: profile
                if (out.isEmpty() && !hasCache) error = "Nessun gioco disponibile per il tuo account."
                if (out.isNotEmpty()) {
                    // Only swap the content if it changed, to avoid disturbing navigation.
                    if (signature(out) != signature(rows)) rows = out
                    allGames = playable
                    cache.save(out, playable, freshProfile)
                }
                profile = freshProfile
            } } catch (e: LoginExpiredException) {
                loginExpired = true
                needsLogin = true
            } catch (e: NotLoggedInException) {
                needsLogin = true
            } catch (e: Exception) {
                Log.e("XboxTvHome", "load failed", e)
                if (e.message?.contains("invalid_grant") == true) { loginExpired = true; needsLogin = true }
                else if (!hasCache) error = "Errore di caricamento: ${e.message}"
            } finally {
                loading = false
                refreshing = false
            }
        }
    }

    private fun signature(r: List<HomeRow>) = r.joinToString("|") { row -> row.title + ":" + row.items.joinToString(",") { it.product.productId } }

    fun search(query: String): List<GameItem> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return allGames.filter { it.product.title.lowercase().contains(q) }
    }

    suspend fun details(productId: String): Product? = app.catalog.product(productId, rich = true)
}
