package com.example.xboxtv.ui

import android.content.Context
import android.util.Log
import com.example.xboxtv.api.Product
import com.example.xboxtv.api.Profile
import com.example.xboxtv.api.optStringOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Last successful home content, so the home renders instantly and refreshes in background. */
class HomeCache(context: Context) {
    private val file = File(context.filesDir, "home_cache.json")

    data class Snapshot(val rows: List<HomeRow>, val allGames: List<GameItem>, val profile: Profile?)

    fun save(rows: List<HomeRow>, allGames: List<GameItem>, profile: Profile?) {
        runCatching {
            val products = JSONObject()
            fun ref(g: GameItem): JSONObject {
                products.put(g.product.productId, productToJson(g.product))
                return JSONObject().put("p", g.product.productId).put("t", g.titleId)
            }
            val root = JSONObject()
                .put("version", VERSION)
                .put("rows", JSONArray(rows.map { r -> JSONObject().put("title", r.title).put("items", JSONArray(r.items.map(::ref))) }))
                .put("all", JSONArray(allGames.map(::ref)))
                .put("products", products)
            profile?.let { root.put("profile", JSONObject().put("tag", it.gamertag).put("avatar", it.avatarUrl ?: "").put("score", it.gamerscore ?: "")) }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(root.toString())
            tmp.renameTo(file)
        }.onFailure { Log.w(TAG, "cache save failed: ${it.message}") }
    }

    fun load(): Snapshot? = runCatching {
        if (!file.exists()) return null
        val root = JSONObject(file.readText())
        if (root.optInt("version") != VERSION) return null
        val products = root.getJSONObject("products")
        val cache = HashMap<String, Product>()
        fun item(o: JSONObject): GameItem? {
            val id = o.getString("p")
            val p = cache.getOrPut(id) { productFromJson(id, products.optJSONObject(id) ?: return null) }
            return GameItem(p, o.getString("t"))
        }
        fun items(a: JSONArray) = (0 until a.length()).mapNotNull { item(a.getJSONObject(it)) }
        val rows = root.getJSONArray("rows").let { a ->
            (0 until a.length()).map { i -> a.getJSONObject(i).let { HomeRow(it.getString("title"), items(it.getJSONArray("items"))) } }
        }
        val profile = root.optJSONObject("profile")?.let {
            Profile(it.optString("tag"), it.optStringOrNull("avatar"), it.optStringOrNull("score"))
        }
        Snapshot(rows, items(root.getJSONArray("all")), profile)
    }.onFailure { Log.w(TAG, "cache load failed: ${it.message}") }.getOrNull()

    private fun productToJson(p: Product) = JSONObject()
        .put("title", p.title).put("publisher", p.publisher ?: "").put("developer", p.developer ?: "")
        .put("xcloud", p.xcloudTitleId ?: "").put("tile", p.tile ?: "").put("poster", p.poster ?: "")
        .put("hero", p.hero ?: "").put("titledHero", p.titledHero ?: "")
        .put("shots", JSONArray(p.screenshots)).put("desc", p.description ?: "").put("short", p.shortDescription ?: "")
        .put("cats", JSONArray(p.categories)).put("rating", p.rating ?: "").put("year", p.releaseYear ?: "")

    private fun productFromJson(id: String, o: JSONObject): Product {
        fun list(key: String) = o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
        return Product(
            productId = id,
            title = o.optString("title", id),
            publisher = o.optStringOrNull("publisher"),
            developer = o.optStringOrNull("developer"),
            xcloudTitleId = o.optStringOrNull("xcloud"),
            tile = o.optStringOrNull("tile"),
            poster = o.optStringOrNull("poster"),
            hero = o.optStringOrNull("hero"),
            titledHero = o.optStringOrNull("titledHero"),
            screenshots = list("shots"),
            description = o.optStringOrNull("desc"),
            shortDescription = o.optStringOrNull("short"),
            categories = list("cats"),
            rating = o.optStringOrNull("rating"),
            releaseYear = o.optStringOrNull("year"),
            rich = false,
        )
    }

    companion object {
        private const val TAG = "XboxTvHome"
        private const val VERSION = 1
    }
}
