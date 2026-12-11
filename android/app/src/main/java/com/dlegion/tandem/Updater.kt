package com.dlegion.tandem

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Updates the app from the APK that GitHub Actions commits to the repo (apk/Tandem.apk).
 * Installs silently with root (KernelSU) when Tandem is allowed superuser, otherwise
 * through Android's normal "Update this app?" prompt.
 */
object Updater {
    private const val TAG = "Updater"
    private const val REPO = "https://github.com/dlegion98/callbridge/raw" // GitHub redirects here after the rename
    private val BRANCHES = listOf("main", "tandem")
    private const val CHECK_EVERY_MS = 6 * 60 * 60 * 1000L
    const val ACTION_STATUS = "com.dlegion.tandem.UPDATE_STATUS"

    data class Release(val code: Long, val name: String, val branch: String) {
        val apkUrl get() = "$REPO/$branch/apk/Tandem.apk"
    }

    sealed class State {
        data object Idle : State()
        data object Checking : State()
        data object UpToDate : State()
        data class Available(val release: Release) : State()
        data class Downloading(val release: Release, val percent: Int) : State()
        data class Installing(val release: Release, val withRoot: Boolean) : State()
        data class Failed(val message: String) : State()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    }

    fun currentCode(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    fun currentName(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"

    // ---------------------------------------------------------------- checking
    /** Looks for a newer build. `quiet` = background check (no "up to date" state, notifies instead). */
    fun check(ctx: Context, quiet: Boolean = false) = scope.launch {
        if (_state.value is State.Downloading || _state.value is State.Installing) return@launch
        if (!quiet) _state.value = State.Checking
        val latest = try { fetchLatest() } catch (e: Exception) {
            Log.w(TAG, "check failed: $e")
            if (!quiet) _state.value = State.Failed("Couldn't check for updates (${e.message ?: "no connection"})")
            return@launch
        }
        prefs(ctx).edit().putLong("last_check", System.currentTimeMillis()).apply()
        if (latest != null && latest.code > currentCode(ctx)) {
            _state.value = State.Available(latest)
            if (quiet) notifyAvailable(ctx, latest)
        } else if (!quiet) {
            _state.value = State.UpToDate
        }
    }

    /** Background check, at most every few hours. */
    fun checkIfDue(ctx: Context) {
        if (System.currentTimeMillis() - prefs(ctx).getLong("last_check", 0) > CHECK_EVERY_MS) check(ctx, quiet = true)
    }

    private fun fetchLatest(): Release? {
        var best: Release? = null
        for (branch in BRANCHES) {
            val r = http.newCall(Request.Builder().url("$REPO/$branch/apk/version.json").build()).execute()
            r.use {
                if (!it.isSuccessful) return@use
                val j = JSONObject(it.body!!.string())
                val rel = Release(j.getLong("code"), j.optString("name"), branch)
                if (best == null || rel.code > best!!.code) best = rel
            }
        }
        return best
    }

    private fun notifyAvailable(ctx: Context, r: Release) {
        val p = prefs(ctx)
        if (p.getLong("notified", 0) >= r.code) return
        p.edit().putLong("notified", r.code).apply()
        val n = NotificationCompat.Builder(ctx, App.CH_STATUS_UPDATES)
            .setSmallIcon(R.drawable.ic_tandem)
            .setContentTitle("Tandem ${r.name} is available")
            .setContentText("Tap to update")
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    ctx, 77,
                    Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_UPDATE, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            )
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(UPDATE_NOTIFICATION, n)
    }

    // ---------------------------------------------------------------- installing
    /** Downloads the newest build and installs it. Checks first if needed. */
    fun update(ctx: Context) = scope.launch {
        val release = (_state.value as? State.Available)?.release ?: run {
            _state.value = State.Checking
            val latest = try { fetchLatest() } catch (e: Exception) { null }
            if (latest == null || latest.code <= currentCode(ctx)) {
                _state.value = if (latest == null) State.Failed("Couldn't check for updates") else State.UpToDate
                return@launch
            }
            latest
        }
        ctx.getSystemService(NotificationManager::class.java).cancel(UPDATE_NOTIFICATION)
        val apk = try { download(ctx, release) } catch (e: Exception) {
            _state.value = State.Failed("Download failed (${e.message})")
            return@launch
        }
        if (rootInstall(apk)) {
            // On success Android replaces the app and restarts it; we rarely get here.
            _state.value = State.Installing(release, withRoot = true)
            return@launch
        }
        _state.value = State.Installing(release, withRoot = false)
        try {
            systemInstall(ctx, apk)
        } catch (e: Exception) {
            _state.value = State.Failed("Couldn't start the installer (${e.message})")
        }
    }

    private suspend fun download(ctx: Context, r: Release): File = withContext(Dispatchers.IO) {
        val out = File(ctx.cacheDir, "update.apk")
        http.newCall(Request.Builder().url(r.apkUrl).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val body = resp.body!!
            val total = body.contentLength()
            var done = 0L
            var lastPct = -1
            body.byteStream().use { input ->
                out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else 0
                        if (pct != lastPct) {
                            lastPct = pct
                            _state.value = State.Downloading(r, pct)
                        }
                    }
                }
            }
        }
        out
    }

    /** Silent install with KernelSU/Magisk. Returns false if root isn't available or allowed. */
    private fun rootInstall(apk: File): Boolean = try {
        val tmp = "/data/local/tmp/tandem-update.apk"
        val cmd = "cat '${apk.absolutePath}' > $tmp && chmod 644 $tmp && pm install -r $tmp; r=\$?; rm -f $tmp; exit \$r"
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val output = p.inputStream.bufferedReader().readText()
        val ok = p.waitFor(90, TimeUnit.SECONDS) && p.exitValue() == 0 && output.contains("Success")
        Log.i(TAG, "root install: ok=$ok $output")
        ok
    } catch (e: Exception) {
        Log.i(TAG, "no root install: $e")
        false
    }

    /** Android's own installer. Shows the "Do you want to update this app?" prompt. */
    private fun systemInstall(ctx: Context, apk: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            apk.inputStream().use { input ->
                session.openWrite("tandem.apk", 0, apk.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val status = PendingIntent.getBroadcast(
                ctx, id,
                Intent(ctx, UpdateReceiver::class.java).setAction(ACTION_STATUS),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            session.commit(status.intentSender)
        }
    }

    internal fun onInstallStatus(ctx: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { ctx.startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> _state.value = State.Idle
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status"
                _state.value = if (status == PackageInstaller.STATUS_FAILURE_ABORTED) State.Idle
                else State.Failed("Update not installed: $msg")
            }
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private const val UPDATE_NOTIFICATION = 9
}

/** Receives results from Android's installer. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Updater.ACTION_STATUS) Updater.onInstallStatus(ctx, intent)
    }
}
