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

    enum class CodecProfile(val label: String, val prefix: String?) {
        HIGH("H.264 High (meno blocchi)", "4d"),
        DEFAULT("Automatico", null),
        BASELINE("H.264 Baseline (più leggero)", "42e"),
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
