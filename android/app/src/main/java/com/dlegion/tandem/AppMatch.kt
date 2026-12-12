package com.dlegion.tandem

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.graphics.drawable.toBitmap
import java.util.concurrent.ConcurrentHashMap

/**
 * Works out which Android app on the Fold matches the iPhone app a notification came from,
 * so it can show that app's icon and open it when tapped.
 *
 * Order: Apple's own apps -> Tandem screens or the Fold's default app of that kind;
 * a table of popular apps; the same id on Android; an installed app with the same name.
 */
object AppMatch {
    sealed class Target {
        /** Open an installed Android app. */
        data class App(val pkg: String, val label: String) : Target()
        /** Open a Tandem tab (Messages -> Texts, Phone -> Calls). */
        data class Tab(val tab: Int) : Target()
        /** Open the Fold's default app of a kind (email, calendar, maps, music...). */
        data class Category(val category: String, val label: String) : Target()
    }

    /** iPhone app id -> Android package. Popular apps whose ids differ between the two stores. */
    private val KNOWN = mapOf(
        "net.whatsapp.WhatsApp" to "com.whatsapp",
        "net.whatsapp.WhatsAppSMB" to "com.whatsapp.w4b",
        "com.burbn.instagram" to "com.instagram.android",
        "com.facebook.Facebook" to "com.facebook.katana",
        "com.facebook.Messenger" to "com.facebook.orca",
        "ph.telegra.Telegraph" to "org.telegram.messenger",
        "org.whispersystems.signal" to "org.thoughtcrime.securesms",
        "com.atebits.Tweetie2" to "com.twitter.android",
        "com.toyopagroup.picaboo" to "com.snapchat.android",
        "com.zhiliaoapp.musically" to "com.zhiliaoapp.musically",
        "com.hammerandchisel.discord" to "com.discord",
        "com.tinyspeck.chatlyio" to "com.Slack",
        "com.microsoft.skype.teams" to "com.microsoft.teams",
        "com.microsoft.Office.Outlook" to "com.microsoft.office.outlook",
        "com.linkedin.LinkedIn" to "com.linkedin.android",
        "com.reddit.Reddit" to "com.reddit.frontpage",
        "com.google.Gmail" to "com.google.android.gm",
        "com.google.Maps" to "com.google.android.apps.maps",
        "com.google.calendar" to "com.google.android.calendar",
        "com.google.chrome.ios" to "com.android.chrome",
        "com.google.ios.youtube" to "com.google.android.youtube",
        "com.google.ios.youtubemusic" to "com.google.android.apps.youtube.music",
        "com.google.GoogleMobile" to "com.google.android.googlequicksearchbox",
        "com.google.Drive" to "com.google.android.apps.docs",
        "com.google.photos" to "com.google.android.apps.photos",
        "com.spotify.client" to "com.spotify.music",
        "com.netflix.Netflix" to "com.netflix.mediaclient",
        "com.amazon.Amazon" to "com.amazon.mShop.android.shopping",
        "com.ubercab.UberClient" to "com.ubercab",
        "com.ubercab.UberEats" to "com.ubercab.eats",
        "com.deliveroo.orderapp" to "com.deliveroo.orderapp",
        "us.zoom.videomeetings" to "us.zoom.videomeetings",
        "co.uk.getmondo" to "co.uk.getmondo",
        "com.revolut.revolut" to "com.revolut.revolut",
        "com.paypal.PPClient" to "com.paypal.android.p2pmobile",
        "com.duolingo.DuolingoMobile" to "com.duolingo",
        "com.strava.stravaride" to "com.strava",
        "io.robbie.HomeAssistant" to "io.homeassistant.companion.android",
        "com.samsung.smartthings" to "com.samsung.android.oneconnect",
        "com.tailscale.ipn.ios" to "com.tailscale.ipn",
    )

    /** A lookup result, so "no matching app" can be cached too (ConcurrentHashMap can't hold null). */
    private class Match(val target: Target?)
    private val cache = ConcurrentHashMap<String, Match>()
    private val icons = ConcurrentHashMap<String, Bitmap>()
    private var labels: Map<String, String>? = null // lower-case app label -> package

    fun resolve(ctx: Context, app: String, appName: String): Target? {
        if (app.isBlank()) return null
        cache[app]?.let { return it.target }
        val t = find(ctx, app, appName)
        cache[app] = Match(t)
        return t
    }

    private fun installed(ctx: Context, pkg: String): Boolean =
        ctx.packageManager.getLaunchIntentForPackage(pkg) != null

    private fun label(ctx: Context, pkg: String): String = try {
        ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    private fun find(ctx: Context, app: String, appName: String): Target? {
        when (app) {
            "com.apple.MobileSMS" -> return Target.Tab(MainActivity.TAB_TEXTS)
            "com.apple.mobilephone", "com.apple.facetime" -> return Target.Tab(MainActivity.TAB_CALLS)
            "com.apple.mobilemail" -> return Target.Category(Intent.CATEGORY_APP_EMAIL, "Email")
            "com.apple.mobilecal" -> return Target.Category(Intent.CATEGORY_APP_CALENDAR, "Calendar")
            "com.apple.Maps" -> return Target.Category(Intent.CATEGORY_APP_MAPS, "Maps")
            "com.apple.Music", "com.apple.podcasts" -> return Target.Category(Intent.CATEGORY_APP_MUSIC, "Music")
            "com.apple.mobileslideshow" -> return Target.Category(Intent.CATEGORY_APP_GALLERY, "Gallery")
            "com.apple.MobileAddressBook" -> return Target.Category(Intent.CATEGORY_APP_CONTACTS, "Contacts")
            "com.apple.mobilesafari" -> return Target.Category(Intent.CATEGORY_APP_BROWSER, "Browser")
        }
        KNOWN[app]?.let { if (installed(ctx, it)) return Target.App(it, label(ctx, it)) }
        // Many apps use the same id on both stores (e.g. com.revolut.revolut).
        listOf(app, app.lowercase()).forEach { if (installed(ctx, it)) return Target.App(it, label(ctx, it)) }
        // Last resort: an installed app with the same name ("Monzo" on both phones).
        if (appName.isNotBlank()) {
            val byLabel = labels ?: loadLabels(ctx).also { labels = it }
            byLabel[appName.trim().lowercase()]?.let { return Target.App(it, label(ctx, it)) }
        }
        return null
    }

    private fun loadLabels(ctx: Context): Map<String, String> = try {
        val pm = ctx.packageManager
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .associate { it.loadLabel(pm).toString().trim().lowercase() to it.activityInfo.packageName }
    } catch (_: Exception) { emptyMap() }

    /** Forget cached matches, e.g. after apps were installed. */
    fun reset() {
        cache.clear()
        icons.clear()
        labels = null
    }

    /** Icon of the matching Android app, if there is one. */
    fun icon(ctx: Context, t: Target?): Bitmap? {
        val pkg = when (t) {
            is Target.App -> t.pkg
            is Target.Tab -> ctx.packageName
            is Target.Category -> defaultFor(ctx, t.category)
            null -> null
        } ?: return null
        icons[pkg]?.let { return it }
        return try {
            ctx.packageManager.getApplicationIcon(pkg).toBitmap(144, 144).also { icons[pkg] = it }
        } catch (_: Exception) { null }
    }

    private fun defaultFor(ctx: Context, category: String): String? =
        ctx.packageManager.resolveActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, category), 0)
            ?.activityInfo?.packageName?.takeIf { it != "android" }

    /** Intent that opens the matching app (or Tandem tab). Null if nothing matches. */
    fun intent(ctx: Context, t: Target?): Intent? = when (t) {
        is Target.App -> ctx.packageManager.getLaunchIntentForPackage(t.pkg)
        is Target.Tab -> Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_TAB, t.tab)
        is Target.Category -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, t.category)
        null -> null
    }?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun label(t: Target?): String? = when (t) {
        is Target.App -> t.label
        is Target.Tab -> if (t.tab == MainActivity.TAB_TEXTS) "Texts" else "Calls"
        is Target.Category -> t.label
        null -> null
    }

    /** Opens the matching app, or offers the Play Store search when nothing on the Fold matches. */
    fun open(ctx: Context, n: IosNotification) {
        val i = intent(ctx, resolve(ctx, n.app, n.appName))
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=" + Uri.encode(n.appName)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!ctx.startSafely(i) && i.action == Intent.ACTION_VIEW) {
            ctx.startSafely(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/search?q=" + Uri.encode(n.appName) + "&c=apps")))
        }
    }
}
