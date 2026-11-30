package com.example.xboxtv.api

import com.example.xboxtv.auth.AuthManager
import okhttp3.OkHttpClient

data class Profile(val gamertag: String, val avatarUrl: String?, val gamerscore: String?)

/** Xbox Live web APIs (XBL3.0 auth with the `http://xboxlive.com` XSTS token). */
class XblApi(private val client: OkHttpClient, private val auth: AuthManager) {

    suspend fun profile(): Profile? = runCatching {
        val xsts = auth.xblWeb()
        val text = Http.request(
            client,
            "https://profile.xboxlive.com/users/me/profile/settings?settings=Gamertag,GameDisplayPicRaw,Gamerscore",
            headers = mapOf(
                "Authorization" to xsts.authHeader(),
                "x-xbl-contract-version" to "3",
                "Accept-Language" to "it-IT",
            ),
        )
        val settings = Http.parseObject(text).getJSONArray("profileUsers").getJSONObject(0).getJSONArray("settings")
        var tag = xsts.gamertag ?: ""
        var pic: String? = null
        var score: String? = null
        settings.forEachObject {
            when (it.optString("id")) {
                "Gamertag" -> tag = it.optString("value", tag)
                "GameDisplayPicRaw" -> pic = it.optStringOrNull("value")?.let { u -> "$u&w=128&h=128" }
                "Gamerscore" -> score = it.optStringOrNull("value")
            }
        }
        Profile(tag, pic, score)
    }.getOrNull()
}
