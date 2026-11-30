package com.example.xboxtv

import android.app.Application
import com.example.xboxtv.api.CatalogApi
import com.example.xboxtv.api.Http
import com.example.xboxtv.api.XblApi
import com.example.xboxtv.auth.AuthManager
import com.example.xboxtv.auth.TokenStore
import com.example.xboxtv.settings.AppSettings

/**
 * Native Xbox Cloud Gaming client for Android TV.
 *
 * Login reuses play.xbox.com inside a WebView (see [com.example.xboxtv.auth.LoginActivity]);
 * everything else (home, catalog, streaming) is native.
 *
 * Protocol knowledge ported from XStreaming (https://github.com/Geocld/XStreaming, AGPL-3.0).
 */
class XboxTvApp : Application() {

    lateinit var tokenStore: TokenStore
        private set
    lateinit var auth: AuthManager
        private set
    lateinit var settings: AppSettings
        private set
    lateinit var catalog: CatalogApi
        private set
    lateinit var xbl: XblApi
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        tokenStore = TokenStore(this)
        settings = AppSettings(this)
        auth = AuthManager(tokenStore, Http.client)
        catalog = CatalogApi(Http.client, settings)
        xbl = XblApi(Http.client, auth)
    }

    companion object {
        lateinit var instance: XboxTvApp
            private set
    }
}
