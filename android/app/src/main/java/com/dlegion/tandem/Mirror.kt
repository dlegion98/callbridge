package com.dlegion.tandem

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap

/** Shows the iPhone's notifications and texts as normal notifications on the Fold. */
class Mirror(private val ctx: Context) : BridgeClient.Listener {
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    // ---------------- iPhone notifications ----------------
    override fun onNotification(n: IosNotification): Unit = CrashReporter.guard {
        if (n.direct && n.isCall && !n.preexisting) CallLog.directRinging(n.uid, n.title)
        if (n.direct && n.category == "missed_call" && !n.preexisting) CallLog.directMissed(n.title)
        if (!n.isCall) NotificationHistory.record(n)
        if (!shouldShow(n)) return
        post(n, quiet = n.silent || n.preexisting)
    }

    override fun onNotificationRemoved(uid: Long): Unit = CrashReporter.guard {
        CallLog.directEnded(uid)
        nm.cancel(TAG_IOS, idFor(uid))
    }

    override fun onNotificationsReset(all: List<IosNotification>): Unit = CrashReporter.guard {
        // Rebuild from whichever link is in charge (direct when the iPhone is with you, else the server).
        val keep = Hub.currentNotifications().filter(::shouldShow).associateBy { idFor(it.uid) }
        for (sbn in nm.activeNotifications) {
            if (sbn.tag == TAG_IOS && sbn.id !in keep) nm.cancel(TAG_IOS, sbn.id)
        }
        keep.values.forEach { post(it, quiet = true) }
    }

    private fun shouldShow(n: IosNotification): Boolean {
        // With the iPhone right here, use the direct link and ignore the server's copy.
        if (!n.direct && Hub.direct.connected) return false
        if (n.isCall) return n.direct && !serverHasCalls() // direct mode rings for it; via the server, HFP rings instead
        if (!Prefs.mirrorNotifications(ctx)) return false
        if (n.app == IMESSAGE_APP && !n.direct && Hub.client.state.value.messagesUp) return false // shown as a text instead
        if (n.app in Prefs.mutedApps(ctx)) return false
        if (alsoOnFold(ctx, n)) return false
        return n.title.isNotBlank() || n.message.isNotBlank()
    }

    private fun serverHasCalls() = Hub.client.state.value.phone != null

    private fun post(n: IosNotification, quiet: Boolean) {
        if (n.isCall) return postCall(n)
        val body = listOf(n.subtitle, n.message).filter { it.isNotBlank() }.joinToString("\n")
        val b = NotificationCompat.Builder(ctx, App.CH_IOS)
            .setSmallIcon(R.drawable.ic_bell)
            .setContentTitle(n.title.ifBlank { n.appName })
            .setContentText(body)
            .setSubText(n.appName)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setWhen(n.time)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(quiet || Prefs.inQuietHours(ctx))
            .setCategory(categoryFor(n.category))
            .setContentIntent(openIntent(n))
        // Show the matching Android app's icon (WhatsApp, Gmail…) when it's installed on the Fold.
        val target = AppMatch.resolve(ctx, n.app, n.appName)
        AppMatch.icon(ctx, target)?.let { b.setLargeIcon(it) }
        // Android shows at most three buttons: the iPhone's own actions first, then Mute, then Open.
        var buttons = 0
        if (n.positive.isNotBlank()) { b.addAction(0, n.positive, action(n.uid, true, n.direct)); buttons++ }
        if (n.negative.isNotBlank()) { b.addAction(0, n.negative, action(n.uid, false, n.direct)); buttons++ }
        if (n.app.isNotBlank() && n.app != IMESSAGE_APP) { b.addAction(0, "Mute ${n.appName.ifBlank { "app" }}", muteIntent(n)); buttons++ }
        AppMatch.label(target)?.let { if (target !is AppMatch.Target.Tab && buttons < 3) b.addAction(0, "Open $it", openIntent(n)) }
        // Swiping it away on the Fold clears it on the iPhone too, when the iPhone offers "Clear".
        if (n.negative.lowercase() in setOf("clear", "dismiss")) b.setDeleteIntent(action(n.uid, false, n.direct))
        nm.notify(TAG_IOS, idFor(n.uid), b.build())
    }

    /** Tapping opens the same app on the Fold (or the right Tandem tab); otherwise Tandem's Alerts. */
    private fun openIntent(n: IosNotification): PendingIntent {
        val t = AppMatch.resolve(ctx, n.app, n.appName)
        if (t is AppMatch.Target.Tab) return MainActivity.open(ctx, t.tab)
        val i = AppMatch.intent(ctx, t) ?: return MainActivity.open(ctx, MainActivity.TAB_ALERTS)
        return PendingIntent.getActivity(ctx, n.app.hashCode(), i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** An iPhone call seen directly over Bluetooth: rings here; Answer/Decline act on the iPhone. */
    private fun postCall(n: IosNotification) {
        val caller = Person.Builder().setName(n.title.ifBlank { "iPhone call" }).setImportant(true).build()
        val note = NotificationCompat.Builder(ctx, App.CH_RING)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(n.title.ifBlank { "iPhone call" })
            .setContentText("Call on your iPhone – the call audio stays on the iPhone or its earbuds")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setFullScreenIntent(MainActivity.open(ctx, MainActivity.TAB_ALERTS), true)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, action(n.uid, false, n.direct), action(n.uid, true, n.direct)))
            .build()
        note.flags = note.flags or android.app.Notification.FLAG_INSISTENT
        nm.notify(TAG_IOS, idFor(n.uid), note)
    }

    private fun muteIntent(n: IosNotification): PendingIntent = PendingIntent.getBroadcast(
        ctx, ("mute" + n.app).hashCode(),
        Intent(ctx, MirrorReceiver::class.java).setAction(MUTE).putExtra(EXTRA_APP, n.app),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(uid: Long, positive: Boolean, direct: Boolean = false): PendingIntent = PendingIntent.getBroadcast(
        ctx, (uid * 2 + if (positive) 1 else 0).toInt(),
        Intent(ctx, MirrorReceiver::class.java).setAction(IOS_ACTION)
            .putExtra(EXTRA_UID, uid).putExtra(EXTRA_POSITIVE, positive).putExtra(EXTRA_DIRECT, direct),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun categoryFor(c: String) = when (c) {
        "social" -> NotificationCompat.CATEGORY_SOCIAL
        "email" -> NotificationCompat.CATEGORY_EMAIL
        "schedule" -> NotificationCompat.CATEGORY_EVENT
        "missed_call", "voicemail" -> NotificationCompat.CATEGORY_MISSED_CALL
        "news" -> NotificationCompat.CATEGORY_RECOMMENDATION
        else -> NotificationCompat.CATEGORY_STATUS
    }

    // ---------------- texts ----------------
    override fun onMessage(m: TextMessage, alert: Boolean): Unit = CrashReporter.guard {
        if (m.incoming && alert && !m.read) showThread(m.thread, quiet = false)
        else if (!m.incoming && isShowing(m.thread)) showThread(m.thread, quiet = true)
    }

    private fun isShowing(thread: String) =
        nm.activeNotifications.any { it.tag == TAG_TEXT && it.id == thread.hashCode() }

    /** Posts (or refreshes) the conversation notification for one thread. */
    fun showThread(thread: String, quiet: Boolean): Unit = CrashReporter.guard {
        if (MainActivity.openThread == thread) return // already looking at it
        val all = Hub.client.messages.value.filter { it.thread == thread }.sortedBy { it.time }
        val firstUnread = all.indexOfFirst { it.incoming && !it.read }
        if (firstUnread < 0) {
            nm.cancel(TAG_TEXT, thread.hashCode())
            return
        }
        val shown = all.drop(firstUnread).takeLast(8)
        val last = shown.lastOrNull { it.incoming } ?: all.lastOrNull { it.incoming } ?: return
        val sender = Person.Builder().setName(Contacts.name(ctx, last.number) ?: last.name.ifBlank { last.number })
            .setKey(thread).build()
        val me = Person.Builder().setName("You").build()
        val style = NotificationCompat.MessagingStyle(me)
        shown.forEach { style.addMessage(it.text, it.time, if (it.incoming) sender else null) }

        val reply = NotificationCompat.Action.Builder(
            0, "Reply",
            PendingIntent.getBroadcast(
                ctx, thread.hashCode(),
                Intent(ctx, MirrorReceiver::class.java).setAction(TEXT_REPLY)
                    .putExtra(EXTRA_THREAD, thread).putExtra(EXTRA_NUMBER, last.number),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).addRemoteInput(RemoteInput.Builder(KEY_REPLY).setLabel("Reply from your iPhone").build())
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setAllowGeneratedReplies(true)
            .build()
        val markRead = NotificationCompat.Action.Builder(
            0, "Mark as read",
            PendingIntent.getBroadcast(
                ctx, thread.hashCode() + 1,
                Intent(ctx, MirrorReceiver::class.java).setAction(TEXT_READ).putExtra(EXTRA_THREAD, thread),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ).build()

        val n = NotificationCompat.Builder(ctx, App.CH_TEXTS)
            .setSmallIcon(R.drawable.ic_bubble)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setSilent(quiet || Prefs.inQuietHours(ctx))
            .setOnlyAlertOnce(quiet)
            .setAutoCancel(true)
            .setWhen(last.time)
            .addAction(reply)
            .addAction(markRead)
            .setContentIntent(MainActivity.open(ctx, MainActivity.TAB_TEXTS, thread))
            .build()
        nm.notify(TAG_TEXT, thread.hashCode(), n)
    }

    fun clearThread(thread: String) = nm.cancel(TAG_TEXT, thread.hashCode())

    companion object {
        const val TAG_IOS = "ios"
        const val TAG_TEXT = "text"
        const val IMESSAGE_APP = "com.apple.MobileSMS"
        const val IOS_ACTION = "ios_action"
        const val TEXT_REPLY = "text_reply"
        const val TEXT_READ = "text_read"
        const val EXTRA_UID = "uid"
        const val EXTRA_POSITIVE = "positive"
        const val EXTRA_DIRECT = "direct"
        const val MEDIA = "media"
        const val EXTRA_COMMAND = "command"
        const val EXTRA_THREAD = "thread"
        const val MUTE = "mute_app"
        const val EXTRA_APP = "app"

        /**
         * True when the same app is installed on the Fold, so it already notifies here by itself and the iPhone's
         * copy would be a duplicate. Off with the setting, or per app with "Show anyway".
         */
        fun alsoOnFold(ctx: Context, n: IosNotification): Boolean =
            Prefs.skipAppsOnFold(ctx) && n.app.isNotBlank() && n.app !in Prefs.alwaysShow(ctx) &&
                AppMatch.resolve(ctx, n.app, n.appName) is AppMatch.Target.App
        const val EXTRA_NUMBER = "number"
        const val KEY_REPLY = "reply"

        fun idFor(uid: Long) = (uid and 0x7fffffff).toInt()
    }
}

/** Buttons on mirrored notifications: iPhone actions, text replies and mark-as-read. */
class MirrorReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent): Unit = CrashReporter.guard {
        when (intent.action) {
            Mirror.MUTE -> {
                val app = intent.getStringExtra(Mirror.EXTRA_APP) ?: return@guard
                Prefs.setMuted(ctx, app, true)
                Hub.mirror.onNotificationsReset(emptyList()) // clears that app's notifications here
            }
            Mirror.IOS_ACTION -> {
                val uid = intent.getLongExtra(Mirror.EXTRA_UID, -1)
                if (uid >= 0 && intent.getBooleanExtra(Mirror.EXTRA_DIRECT, false)) {
                    CallLog.directAction(uid, intent.getBooleanExtra(Mirror.EXTRA_POSITIVE, false))
                }
                if (uid >= 0) Hub.act(uid, intent.getBooleanExtra(Mirror.EXTRA_POSITIVE, false), intent.getBooleanExtra(Mirror.EXTRA_DIRECT, false))
                ctx.getSystemService(NotificationManager::class.java).cancel(Mirror.TAG_IOS, Mirror.idFor(uid))
            }
            Mirror.MEDIA -> Hub.direct.media(intent.getIntExtra(Mirror.EXTRA_COMMAND, Ams.TOGGLE))
            Mirror.TEXT_REPLY -> {
                val thread = intent.getStringExtra(Mirror.EXTRA_THREAD) ?: return
                val number = intent.getStringExtra(Mirror.EXTRA_NUMBER) ?: return
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(Mirror.KEY_REPLY)?.toString()
                if (text.isNullOrBlank()) return
                markThreadRead(thread)
                Hub.client.sendText(number, text)
                Hub.mirror.clearThread(thread)
            }
            Mirror.TEXT_READ -> {
                val thread = intent.getStringExtra(Mirror.EXTRA_THREAD) ?: return
                markThreadRead(thread)
                Hub.mirror.clearThread(thread)
            }
        }
    }

    private fun markThreadRead(thread: String) {
        Hub.client.messages.value.filter { it.thread == thread && it.incoming && !it.read }
            .forEach { Hub.client.markRead(it.id) }
    }
}

/** Looks numbers up in the Fold's contacts, with a small cache. */
object Contacts {
    private val cache = ConcurrentHashMap<String, String>()
    private const val NONE = "\u0000"

    fun name(ctx: Context, number: String): String? {
        if (number.isBlank()) return null
        cache[number]?.let { return it.takeIf { n -> n != NONE } }
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val found = try {
            val uri = ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon().appendPath(number).build()
            ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: Exception) {
            null
        }
        cache[number] = found ?: NONE
        return found
    }
}

/** Small settings the app keeps. */
object Prefs {
    private fun p(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun mirrorNotifications(ctx: Context) = p(ctx).getBoolean("mirror", true)
    fun setMirrorNotifications(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("mirror", on).apply()

    fun dynamicColour(ctx: Context) = p(ctx).getBoolean("dynamic_colour", false)
    fun setDynamicColour(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("dynamic_colour", on).apply()

    // Quiet hours: iPhone notifications and texts arrive silently (calls still ring).
    fun quietHours(ctx: Context) = p(ctx).getBoolean("quiet", false)
    fun setQuietHours(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("quiet", on).apply()
    fun quietStart(ctx: Context) = p(ctx).getInt("quiet_start", 22 * 60) // minutes after midnight
    fun quietEnd(ctx: Context) = p(ctx).getInt("quiet_end", 7 * 60)
    fun setQuietTimes(ctx: Context, start: Int, end: Int) = p(ctx).edit().putInt("quiet_start", start).putInt("quiet_end", end).apply()

    fun inQuietHours(ctx: Context): Boolean {
        if (!quietHours(ctx)) return false
        val c = java.util.Calendar.getInstance()
        val now = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)
        val s = quietStart(ctx)
        val e = quietEnd(ctx)
        return if (s <= e) now in s until e else now >= s || now < e
    }

    fun directMode(ctx: Context) = p(ctx).getBoolean("direct", false)
    fun setDirectMode(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("direct", on).apply()

    /** Skip iPhone notifications from apps that are also installed on the Fold (they notify here themselves). */
    fun skipAppsOnFold(ctx: Context) = p(ctx).getBoolean("skip_on_fold", true)
    fun setSkipAppsOnFold(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("skip_on_fold", on).apply()

    /** iPhone apps to mirror even though they're also on the Fold. */
    fun alwaysShow(ctx: Context): Set<String> = p(ctx).getStringSet("always_show", emptySet()) ?: emptySet()
    fun setAlwaysShow(ctx: Context, app: String, on: Boolean) {
        val now = alwaysShow(ctx).toMutableSet().apply { if (on) add(app) else remove(app) }
        p(ctx).edit().putStringSet("always_show", now).apply()
    }

    fun mutedApps(ctx: Context): Set<String> = p(ctx).getStringSet("muted", emptySet()) ?: emptySet()
    fun setMuted(ctx: Context, app: String, muted: Boolean) {
        val now = mutedApps(ctx).toMutableSet().apply { if (muted) add(app) else remove(app) }
        p(ctx).edit().putStringSet("muted", now).apply()
    }
}
