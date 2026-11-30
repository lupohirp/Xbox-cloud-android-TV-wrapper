package com.example.xboxtv.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class HttpException(val code: Int, val body: String, url: String) :
    IOException("HTTP $code for $url: ${body.take(300)}")

object Http {
    val JSON = "application/json".toMediaType()
    val FORM = "application/x-www-form-urlencoded".toMediaType()

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun request(
        client: OkHttpClient,
        url: String,
        method: String = "GET",
        body: String? = null,
        contentType: okhttp3.MediaType = JSON,
        headers: Map<String, String> = emptyMap(),
    ): String = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        val reqBody = body?.toRequestBody(contentType)
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> if (reqBody != null) builder.delete(reqBody) else builder.delete()
            else -> builder.method(method, reqBody ?: "".toRequestBody(contentType))
        }
        client.newCall(builder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw HttpException(resp.code, text, url)
            text
        }
    }

    fun parseObject(text: String): JSONObject =
        if (text.isBlank()) JSONObject() else JSONObject(text)

    fun parseArray(text: String): JSONArray =
        if (text.isBlank()) JSONArray() else JSONArray(text)
}

inline fun JSONArray.forEachObject(action: (JSONObject) -> Unit) {
    for (i in 0 until length()) {
        val o = optJSONObject(i) ?: continue
        action(o)
    }
}

fun JSONObject.optStringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotEmpty() } else null
