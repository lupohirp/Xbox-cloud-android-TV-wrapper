package com.example.xboxtv.api

import com.example.xboxtv.settings.AppSettings
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

data class Product(
    val productId: String,
    val title: String,
    val publisher: String?,
    val developer: String?,
    val xcloudTitleId: String?,
    val tile: String?,
    val poster: String?,
    val hero: String?,
    val titledHero: String?,
    val screenshots: List<String>,
    val description: String?,
    val shortDescription: String?,
    val categories: List<String>,
    val rating: String?,
    val releaseYear: String?,
    val rich: Boolean,
) {
    /** Best wide image for backgrounds. */
    val background: String? get() = hero ?: titledHero ?: screenshots.firstOrNull() ?: poster
}

data class Collection(val id: String, val title: String, val description: String?, val productIds: List<String>)

/** Public Game Pass catalog (no auth). */
class CatalogApi(private val client: OkHttpClient, private val settings: AppSettings) {

    private val cache = ConcurrentHashMap<String, Product>()

    fun cached(productId: String): Product? = cache[productId]

    suspend fun products(ids: List<String>, rich: Boolean = false): List<Product> {
        val wanted = ids.distinct().filter { it.isNotBlank() }
        val missing = wanted.filter { id -> cache[id]?.let { rich && !it.rich } ?: true }
        missing.chunked(80).forEach { chunk ->
            val hydration = if (rich) "RemoteHighSapphire0" else "RemoteLowJade0"
            val url = "https://catalog.gamepass.com/v3/products?market=${settings.market}" +
                "&language=${settings.locale}&hydration=$hydration"
            val body = JSONObject().put("Products", JSONArray(chunk)).toString()
            val text = runCatching {
                Http.request(
                    client, url, "POST", body,
                    headers = mapOf(
                        "calling-app-name" to "Xbox Cloud Gaming Web",
                        "calling-app-version" to "24.17.63",
                        "ms-cv" to "0",
                    ),
                )
            }.getOrNull() ?: return@forEach
            val products = Http.parseObject(text).optJSONObject("Products") ?: return@forEach
            products.keys().forEach { key ->
                val p = products.optJSONObject(key) ?: return@forEach
                cache[key] = parse(key, p, rich)
            }
        }
        return wanted.mapNotNull { cache[it] }
    }

    suspend fun product(id: String, rich: Boolean = true): Product? = products(listOf(id), rich).firstOrNull()

    suspend fun collection(siglId: String): Collection? = runCatching {
        val url = "https://catalog.gamepass.com/sigls/v2?id=$siglId&market=${settings.market}&language=${settings.locale}"
        val arr = Http.parseArray(Http.request(client, url))
        val head = arr.optJSONObject(0) ?: JSONObject()
        val ids = ArrayList<String>()
        for (i in 1 until arr.length()) arr.optJSONObject(i)?.optStringOrNull("id")?.let(ids::add)
        Collection(siglId, head.optString("title"), head.optStringOrNull("description"), ids)
    }.getOrNull()

    private fun img(o: JSONObject, key: String, width: Int): String? =
        o.optJSONObject(key)?.optStringOrNull("URL")?.let { normalize(it, width) }

    private fun normalize(url: String, width: Int): String {
        val abs = if (url.startsWith("//")) "https:$url" else url
        return if (abs.contains("store-images.s-microsoft.com") && !abs.contains("?")) "$abs?w=$width" else abs
    }

    private fun parse(id: String, o: JSONObject, rich: Boolean): Product {
        val shots = ArrayList<String>()
        o.optJSONArray("Screenshots")?.forEachObject { s -> s.optStringOrNull("URL")?.let { shots += normalize(it, 1280) } }
        val cats = ArrayList<String>()
        (o.optJSONArray("LocalizedCategories") ?: o.optJSONArray("Categories"))?.let { a ->
            for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotBlank() }?.let(cats::add)
        }
        return Product(
            productId = id,
            title = o.optString("ProductTitle", id),
            publisher = o.optStringOrNull("PublisherName"),
            developer = o.optStringOrNull("DeveloperName"),
            xcloudTitleId = o.optStringOrNull("XCloudTitleId"),
            tile = img(o, "Image_Tile", 360),
            poster = img(o, "Image_Poster", 360),
            hero = img(o, "Image_Hero", 1280),
            titledHero = img(o, "Image_TitledHero", 1280),
            screenshots = shots,
            description = o.optStringOrNull("ProductDescription"),
            shortDescription = o.optStringOrNull("ProductDescriptionShort"),
            categories = cats,
            rating = o.optJSONObject("ContentRating")?.optStringOrNull("LongName"),
            releaseYear = o.optStringOrNull("OriginalReleaseDate")?.take(4),
            rich = rich,
        )
    }

    companion object {
        const val SIGL_FREE_WITH_ADS = "51f14e5d-bdcb-4e04-b9cb-76e5057702df"
        const val SIGL_STREAM_YOUR_OWN = "e4c1d680-2c70-45e4-a38d-8a292c68c700"
        const val SIGL_RECENTLY_ADDED = "06323672-b8c8-43cc-b0de-32d5a9834749"
        const val SIGL_GAME_PASS = "af206485-e87d-4624-9007-cb7f6d0cc42e"
        const val SIGL_LEAVING_SOON = "31ff2361-2772-4622-849b-f4f1abb4ad1b"
    }
}
