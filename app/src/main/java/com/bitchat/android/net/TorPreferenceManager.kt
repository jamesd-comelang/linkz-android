package com.bitchat.android.net

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object TorPreferenceManager {
    private const val PREFS_NAME = "bitchat_settings"
    private const val KEY_TOR_MODE = "tor_mode"
    private const val KEY_TOR_AUTO_DISABLED = "tor_auto_disabled"
    private const val KEY_TOR_AUTO_DISABLED_AT_MS = "tor_auto_disabled_at_ms"

    private val _modeFlow = MutableStateFlow(TorMode.ON)
    val modeFlow: StateFlow<TorMode> = _modeFlow

    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_TOR_MODE, TorMode.ON.name)
        val mode = runCatching { TorMode.valueOf(saved ?: TorMode.ON.name) }.getOrDefault(TorMode.ON)
        _modeFlow.value = mode
    }

    fun set(context: Context, mode: TorMode) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit().putString(KEY_TOR_MODE, mode.name)
        // A manual re-enable clears the fail-safe mark: the user has seen
        // it and chosen to retry Tor, so the old failure is no longer news.
        if (mode == TorMode.ON) {
            editor.remove(KEY_TOR_AUTO_DISABLED)
            editor.remove(KEY_TOR_AUTO_DISABLED_AT_MS)
        }
        editor.apply()
        _modeFlow.value = mode
    }

    /**
     * True when the Tor fail-safe turned Tor off after sustained failure.
     * Survives restarts so the settings page can show why Tor is off, until
     * the user turns Tor back on (see [set]).
     */
    fun isAutoDisabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_TOR_AUTO_DISABLED, false)
    }

    /** Records (or clears) a fail-safe auto-disable. Called only by the fail-safe itself. */
    fun setAutoDisabled(context: Context, autoDisabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit().putBoolean(KEY_TOR_AUTO_DISABLED, autoDisabled)
        if (autoDisabled) {
            editor.putLong(KEY_TOR_AUTO_DISABLED_AT_MS, System.currentTimeMillis())
        } else {
            editor.remove(KEY_TOR_AUTO_DISABLED_AT_MS)
        }
        editor.apply()
    }

    fun get(context: Context): TorMode {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_TOR_MODE, TorMode.ON.name)
        return runCatching { TorMode.valueOf(saved ?: TorMode.ON.name) }.getOrDefault(TorMode.ON)
    }
}

