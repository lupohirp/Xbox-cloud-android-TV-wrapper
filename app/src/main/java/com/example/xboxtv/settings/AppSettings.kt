package com.example.xboxtv.settings

import android.content.Context

/** User-facing stream/app settings. */
class AppSettings(context: Context) {
    private val prefs = context.getSharedPreferences("xbox_settings", Context.MODE_PRIVATE)

    enum class Resolution(val label: String) {
        R720("720p"),
        R1080("1080p"),
        R1080HQ("1080p alta qualità"),
    }

    /** [prefixes]: H.264 profile-level-id prefixes to prefer, best first (64 High, 4d Main, 42e Baseline). */
    enum class CodecProfile(val label: String, val prefixes: List<String>) {
        HIGH("H.264 High (meno blocchi)", listOf("64", "4d")),
        DEFAULT("Automatico", emptyList()),
        BASELINE("H.264 Baseline (più leggero)", listOf("42e")),
    }

    var resolution: Resolution
        get() = runCatching { Resolution.valueOf(prefs.getString("resolution", Resolution.R1080.name)!!) }
            .getOrDefault(Resolution.R1080)
        set(v) = prefs.edit().putString("resolution", v.name).apply()

    var codecProfile: CodecProfile
        get() = runCatching { CodecProfile.valueOf(prefs.getString("codec", CodecProfile.HIGH.name)!!) }
            .getOrDefault(CodecProfile.HIGH)
        set(v) = prefs.edit().putString("codec", v.name).apply()

    var showStats: Boolean
        get() = prefs.getBoolean("showStats", false)
        set(v) = prefs.edit().putBoolean("showStats", v).apply()

    /** Video sharpening 0 (off) .. 10 (max), applied live by the GL drawer. */
    var sharpness: Int
        get() = prefs.getInt("sharpness", 0).coerceIn(0, 10)
        set(v) = prefs.edit().putInt("sharpness", v.coerceIn(0, 10)).apply()

    /** Deband filter: 0 off, 1 light, 2 strong. */
    var deband: Int
        get() = prefs.getInt("deband", 0).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("deband", v.coerceIn(0, 2)).apply()

    /** Picture adjustments in percent (100 = unchanged). */
    var brightness: Int
        get() = prefs.getInt("brightness", 100)
        set(v) = prefs.edit().putInt("brightness", v).apply()

    var contrast: Int
        get() = prefs.getInt("contrast", 100)
        set(v) = prefs.edit().putInt("contrast", v).apply()

    var saturation: Int
        get() = prefs.getInt("saturation", 100)
        set(v) = prefs.edit().putInt("saturation", v).apply()

    /** true = crop to fill the screen, false = fit the whole frame. */
    var fillScreen: Boolean
        get() = prefs.getBoolean("fillScreen", false)
        set(v) = prefs.edit().putBoolean("fillScreen", v).apply()

    var vibration: Boolean
        get() = prefs.getBoolean("vibration", true)
        set(v) = prefs.edit().putBoolean("vibration", v).apply()

    /** Max bitrate in kbps advertised in the SDP (0 = automatic). */
    var maxBitrateKbps: Int
        get() = prefs.getInt("maxBitrate", 0)
        set(v) = prefs.edit().putInt("maxBitrate", v).apply()

    val locale: String get() = "it-IT"
    val market: String get() = prefs.getString("market", "IT") ?: "IT"
}
