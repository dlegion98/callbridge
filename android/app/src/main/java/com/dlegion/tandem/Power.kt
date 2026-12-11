package com.dlegion.tandem

import android.content.Context
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * How hard Tandem works to stay connected, and so how much battery it uses.
 *
 * - AUTO (default): normal, but switches to saver whenever the phone's own Power saving is on.
 * - NORMAL: quickest to notice a dropped connection.
 * - SAVER: keep-alives every 4 minutes, slow retries, lowest Bluetooth power.
 *
 * Calls, texts and notifications still arrive straight away in every mode: they're pushed down a
 * connection that's already open. The modes only change how often the idle connection is checked
 * and how eagerly it reconnects when it's lost.
 */
object Power {
    enum class Mode(val label: String) { AUTO("Automatic"), NORMAL("Normal"), SAVER("Battery saver") }

    private lateinit var appCtx: Context
    private val _saving = MutableStateFlow(false)
    /** True when the lighter settings are in effect. */
    val saving: StateFlow<Boolean> = _saving

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        refresh()
    }

    private fun prefs() = appCtx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun mode(): Mode = try { Mode.valueOf(prefs().getString("power_mode", Mode.AUTO.name)!!) } catch (_: Exception) { Mode.AUTO }

    fun setMode(m: Mode) {
        prefs().edit().putString("power_mode", m.name).apply()
        refresh()
    }

    /** Pause the home server connection while the iPhone is connected directly (it's with you, not at home). */
    fun pauseServerWhenNearby(): Boolean = prefs().getBoolean("pause_server_nearby", true)
    fun setPauseServerWhenNearby(on: Boolean) = prefs().edit().putBoolean("pause_server_nearby", on).apply()

    fun phoneSaverOn(): Boolean = appCtx.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true

    /** Re-evaluate (call when the mode or the phone's Power saving changes). */
    fun refresh() {
        _saving.value = when (mode()) {
            Mode.SAVER -> true
            Mode.NORMAL -> false
            Mode.AUTO -> phoneSaverOn()
        }
    }

    // ---- the actual numbers ----
    /** How often the idle server connection is checked. */
    val keepAliveSeconds get() = if (_saving.value) 240L else 90L

    /** Longest wait between reconnect attempts when the server can't be reached. */
    val maxRetryMs get() = if (_saving.value) 10 * 60_000L else 2 * 60_000L

    /** How often to look for app updates. */
    val updateCheckMs get() = if (_saving.value) 24 * 60 * 60_000L else 6 * 60 * 60_000L
}
