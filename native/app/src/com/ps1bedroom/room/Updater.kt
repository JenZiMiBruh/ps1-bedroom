package com.ps1bedroom.room

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app updates from GitHub Releases. Looks at the newest releases that carry a
 * `PS1-Bedroom-native-vX.apk` asset (the old web builds' v1.x tags are ignored), and when one is newer than
 * this build: a notification + a dialog → DownloadManager → the system installer.
 * Same signing key on every build, so it installs over the top and keeps the room.
 */
object Updater {
    private const val API = "https://api.github.com/repos/JenZiMiBruh/ps1-bedroom/releases?per_page=15"
    private const val CHANNEL = "updates"
    private const val NOTIF_ID = 7701
    private const val CHECK_EVERY_MS = 6L * 3600_000L
    const val EXTRA_SHOW = "ps1.showUpdate"
    private val APK = Regex("""^PS1-Bedroom-native-v([0-9][0-9.]*)\.apk$""")

    class Release(val version: String, val title: String, val notes: String, val apkUrl: String)

    @Volatile private var found: Release? = null
    private var downloadId = -1L
    private var receiver: BroadcastReceiver? = null

    private fun prefs(c: Context) = c.getSharedPreferences("updater", Context.MODE_PRIVATE)

    fun currentVersion(c: Context): String =
        try { c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "0" } catch (e: Exception) { "0" }

    /** "0.60.10" > "0.60.9" */
    fun newer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrElse(i) { 0 }; val q = y.getOrElse(i) { 0 }
            if (p != q) return p > q
        }
        return false
    }

    /** Called on launch (throttled) and from Menu → About (manual = always checks, and says when you're up to date). */
    fun check(act: Activity, manual: Boolean = false) {
        val p = prefs(act)
        val now = System.currentTimeMillis()
        if (!manual && now - p.getLong("lastCheck", 0L) < CHECK_EVERY_MS) {
            found?.let { if (!isSkipped(act, it)) offer(act, it) }
            return
        }
        p.edit().putLong("lastCheck", now).apply()
        Thread({
            val r = try { fetchLatest() } catch (e: Exception) { null }
            act.runOnUiThread {
                if (act.isFinishing) return@runOnUiThread
                val cur = currentVersion(act)
                if (r != null && newer(r.version, cur)) {
                    found = r
                    if (manual || !isSkipped(act, r)) { notify(act, r); offer(act, r) }
                } else if (manual) {
                    toast(act, if (r == null) "📡 Couldn't reach GitHub. Check your connection." else "✅ You're on the newest version (v$cur)")
                }
            }
        }, "PS1Updater").apply { isDaemon = true }.start()
    }

    private fun fetchLatest(): Release? {
        val con = URL(API).openConnection() as HttpURLConnection
        con.connectTimeout = 8000; con.readTimeout = 8000
        con.setRequestProperty("Accept", "application/vnd.github+json")
        con.setRequestProperty("User-Agent", "PS1Bedroom-Updater")
        try {
            if (con.responseCode != 200) return null
            val arr = JSONArray(con.inputStream.bufferedReader().use { it.readText() })
            var best: Release? = null
            for (i in 0 until arr.length()) {
                val rel = arr.getJSONObject(i)
                if (rel.optBoolean("draft") || rel.optBoolean("prerelease")) continue
                val assets = rel.optJSONArray("assets") ?: continue
                for (j in 0 until assets.length()) {
                    val a = assets.getJSONObject(j)
                    val m = APK.find(a.optString("name")) ?: continue
                    val v = m.groupValues[1].trimEnd('.')
                    if (best == null || newer(v, best.version))
                        best = Release(v, rel.optString("name").ifBlank { "v$v" }, cleanNotes(rel.optString("body"), rel.optString("name")).take(900), a.optString("browser_download_url"))
                }
            }
            return best
        } finally { con.disconnect() }
    }

    /** GitHub release markdown → plain text for the dialog: no headings that repeat the title, no ** or ##, bullets as •. */
    private fun cleanNotes(md: String, title: String): String = md.lines().mapNotNull { raw ->
        var l = raw.trim()
        val heading = l.startsWith("#")
        l = l.trimStart('#').trim().replace("**", "").replace("__", "").replace("`", "")
        if (l.startsWith("* ") || l.startsWith("- ")) l = "• " + l.substring(2)
        if (heading && (l == title.trim() || l.isEmpty())) null else l
    }.joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim()

    private fun isSkipped(c: Context, r: Release) = prefs(c).getString("skip", null) == r.version

    private fun notify(c: Context, r: Release) {
        try {
            val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
            val open = Intent(c, MainActivity::class.java).putExtra(EXTRA_SHOW, true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pi = PendingIntent.getActivity(c, NOTIF_ID, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            @Suppress("DEPRECATION")
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, CHANNEL) else Notification.Builder(c)
            b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("PS1 Bedroom v${r.version} is out")
                .setContentText("Tap to update. Your room and settings stay put.")
                .setContentIntent(pi).setAutoCancel(true)
            nm.notify(NOTIF_ID, b.build())
        } catch (e: Exception) { }
    }

    /** From the notification tap. */
    fun showIfFound(act: Activity) { found?.let { offer(act, it) } ?: check(act, manual = true) }

    private var dialogUp = false
    private fun offer(act: Activity, r: Release) {
        if (dialogUp || act.isFinishing) return
        dialogUp = true
        val cur = currentVersion(act)
        AlertDialog.Builder(act, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("⬆ Update available: v${r.version}")
            .setMessage("You have v$cur.\n\n${r.title}\n\n${r.notes.ifBlank { "Bug fixes and improvements." }}\n\nYour room, settings and progress are kept.")
            .setPositiveButton("Update now") { _, _ -> download(act, r) }
            .setNeutralButton("Skip this version") { _, _ -> prefs(act).edit().putString("skip", r.version).apply() }
            .setNegativeButton("Later", null)
            .setOnDismissListener { dialogUp = false }
            .show()
    }

    private fun download(act: Activity, r: Release) {
        val app = act.applicationContext
        try {
            val dm = app.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val name = "PS1-Bedroom-native-v${r.version}.apk"
            app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let { java.io.File(it, name).delete() }
            val req = DownloadManager.Request(Uri.parse(r.apkUrl))
                .setTitle("PS1 Bedroom v${r.version}")
                .setDescription("Downloading the update…")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationInExternalFilesDir(app, Environment.DIRECTORY_DOWNLOADS, name)
            downloadId = dm.enqueue(req)
            listen(app)
            toast(act, "⬇ Downloading v${r.version}… the installer opens when it's done")
        } catch (e: Exception) {
            // No DownloadManager (rare): hand the link to the browser
            try { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(r.apkUrl))) } catch (_: Exception) { toast(act, "Couldn't start the download") }
        }
    }

    private fun listen(app: Context) {
        if (receiver != null) return
        val rcv = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) != downloadId) return
                try { app.unregisterReceiver(this) } catch (_: Exception) { }
                receiver = null
                install(app)
            }
        }
        receiver = rcv
        val f = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        // RECEIVER_EXPORTED (0x2): the broadcast comes from the system's download provider
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(rcv, f, 0x2) else app.registerReceiver(rcv, f)
    }

    private fun install(app: Context) {
        val dm = app.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val uri = dm.getUriForDownloadedFile(downloadId) ?: return
        if (Build.VERSION.SDK_INT >= 26 && !app.packageManager.canRequestPackageInstalls()) {
            // First update ever: Android asks once to allow installs from this app
            pendingInstall = uri
            val s = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { app.startActivity(s) } catch (_: Exception) { }
            return
        }
        launchInstaller(app, uri)
    }

    private var pendingInstall: Uri? = null
    /** onResume: back from the "allow installs" screen. */
    fun resumePending(c: Context) {
        val u = pendingInstall ?: return
        if (Build.VERSION.SDK_INT >= 26 && !c.packageManager.canRequestPackageInstalls()) return
        pendingInstall = null
        launchInstaller(c.applicationContext, u)
    }

    private fun launchInstaller(app: Context, uri: Uri) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try { app.startActivity(i) } catch (_: Exception) { }
    }

    private fun toast(act: Activity, s: String) = android.widget.Toast.makeText(act, s, android.widget.Toast.LENGTH_LONG).show()
}
