package com.dsh.keyboardcontroller.data

import android.content.Context
import android.content.SharedPreferences
import com.dsh.keyboardcontroller.engine.AuthTokenHelper
import com.dsh.keyboardcontroller.engine.SpeedMode
import com.dsh.keyboardcontroller.engine.SpeedProfile

class ControllerPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var port: Int
        get() = prefs.getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_PORT, value.coerceIn(1024, 65535)).apply()

    var lanMode: Boolean
        get() = prefs.getBoolean(KEY_LAN_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_LAN_MODE, value).apply()

    var defaultSpeedMode: SpeedMode
        get() = runCatching {
            SpeedMode.parse(prefs.getString(KEY_DEFAULT_SPEED, SpeedMode.NORMAL.name), SpeedMode.NORMAL)
        }.getOrDefault(SpeedMode.NORMAL)
        set(value) = prefs.edit().putString(KEY_DEFAULT_SPEED, value.name).apply()

    var normalCharDelayMs: Long
        get() = prefs.getLong(KEY_NORM_CHAR_DELAY, SpeedProfile.DEFAULT_NORMAL.charDelayMs).coerceIn(0, 2000)
        set(value) = prefs.edit().putLong(KEY_NORM_CHAR_DELAY, value.coerceIn(0, 2000)).apply()

    var normalPunctuationPauseMs: Long
        get() = prefs.getLong(KEY_NORM_PUNCT_PAUSE, SpeedProfile.DEFAULT_NORMAL.punctuationPauseMs).coerceIn(0, 5000)
        set(value) = prefs.edit().putLong(KEY_NORM_PUNCT_PAUSE, value.coerceIn(0, 5000)).apply()

    var normalNewlinePauseMs: Long
        get() = prefs.getLong(KEY_NORM_NEWLINE_PAUSE, SpeedProfile.DEFAULT_NORMAL.newlinePauseMs).coerceIn(0, 5000)
        set(value) = prefs.edit().putLong(KEY_NORM_NEWLINE_PAUSE, value.coerceIn(0, 5000)).apply()

    var naturalCharDelayMs: Long
        get() = prefs.getLong(KEY_NAT_CHAR_DELAY, SpeedProfile.DEFAULT_NATURAL.charDelayMs).coerceIn(0, 2000)
        set(value) = prefs.edit().putLong(KEY_NAT_CHAR_DELAY, value.coerceIn(0, 2000)).apply()

    var naturalJitterMs: Long
        get() = prefs.getLong(KEY_NAT_JITTER, SpeedProfile.DEFAULT_NATURAL.jitterMs).coerceIn(0, 1000)
        set(value) = prefs.edit().putLong(KEY_NAT_JITTER, value.coerceIn(0, 1000)).apply()

    var naturalPunctuationPauseMs: Long
        get() = prefs.getLong(KEY_NAT_PUNCT_PAUSE, SpeedProfile.DEFAULT_NATURAL.punctuationPauseMs).coerceIn(0, 5000)
        set(value) = prefs.edit().putLong(KEY_NAT_PUNCT_PAUSE, value.coerceIn(0, 5000)).apply()

    var naturalNewlinePauseMs: Long
        get() = prefs.getLong(KEY_NAT_NEWLINE_PAUSE, SpeedProfile.DEFAULT_NATURAL.newlinePauseMs).coerceIn(0, 5000)
        set(value) = prefs.edit().putLong(KEY_NAT_NEWLINE_PAUSE, value.coerceIn(0, 5000)).apply()

    var allowClipboardFallback: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_CLIPBOARD_FALLBACK, true)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_CLIPBOARD_FALLBACK, value).apply()

    var preferInputConnection: Boolean
        get() = prefs.getBoolean(KEY_PREFER_INPUT_CONNECTION, true)
        set(value) = prefs.edit().putBoolean(KEY_PREFER_INPUT_CONNECTION, value).apply()

    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean(KEY_AUTO_START, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_START, value).apply()

    var serviceDesiredRunning: Boolean
        get() = prefs.getBoolean(KEY_SERVICE_DESIRED, false)
        set(value) = prefs.edit().putBoolean(KEY_SERVICE_DESIRED, value).apply()

    fun getOrCreateToken(): String {
        val existing = prefs.getString(KEY_AUTH_TOKEN, null)?.trim()
        if (!existing.isNullOrEmpty()) return existing
        val fresh = AuthTokenHelper.generateToken()
        prefs.edit().putString(KEY_AUTH_TOKEN, fresh).commit()
        return fresh
    }

    fun regenerateToken(): String {
        val fresh = AuthTokenHelper.generateToken()
        prefs.edit().putString(KEY_AUTH_TOKEN, fresh).commit()
        return fresh
    }

    fun speedProfileForMode(mode: SpeedMode): SpeedProfile = when (mode) {
        SpeedMode.FAST -> SpeedProfile.DEFAULT_FAST
        SpeedMode.NORMAL -> SpeedProfile(
            mode = SpeedMode.NORMAL,
            chunkSize = 1,
            charDelayMs = normalCharDelayMs,
            chunkDelayMs = normalCharDelayMs,
            jitterMs = 0,
            punctuationPauseMs = normalPunctuationPauseMs,
            newlinePauseMs = normalNewlinePauseMs
        )
        SpeedMode.NATURAL -> SpeedProfile(
            mode = SpeedMode.NATURAL,
            chunkSize = 1,
            charDelayMs = naturalCharDelayMs,
            chunkDelayMs = naturalCharDelayMs,
            jitterMs = naturalJitterMs,
            punctuationPauseMs = naturalPunctuationPauseMs,
            newlinePauseMs = naturalNewlinePauseMs
        )
    }

    fun defaultSpeedProfile(): SpeedProfile = speedProfileForMode(defaultSpeedMode)

    companion object {
        const val DEFAULT_PORT = 18765
        private const val PREFS_NAME = "dsh_keyboard_controller_prefs"
        private const val KEY_PORT = "port"
        private const val KEY_LAN_MODE = "lan_mode"
        private const val KEY_DEFAULT_SPEED = "default_speed"
        private const val KEY_NORM_CHAR_DELAY = "norm_char_delay_ms"
        private const val KEY_NORM_PUNCT_PAUSE = "norm_punct_pause_ms"
        private const val KEY_NORM_NEWLINE_PAUSE = "norm_newline_pause_ms"
        private const val KEY_NAT_CHAR_DELAY = "nat_char_delay_ms"
        private const val KEY_NAT_JITTER = "nat_jitter_ms"
        private const val KEY_NAT_PUNCT_PAUSE = "nat_punct_pause_ms"
        private const val KEY_NAT_NEWLINE_PAUSE = "nat_newline_pause_ms"
        private const val KEY_ALLOW_CLIPBOARD_FALLBACK = "allow_clipboard_fallback"
        private const val KEY_PREFER_INPUT_CONNECTION = "prefer_input_connection"
        private const val KEY_AUTO_START = "auto_start"
        private const val KEY_SERVICE_DESIRED = "service_desired"
        private const val KEY_AUTH_TOKEN = "auth_token"
    }
}
