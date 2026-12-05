package app.nextroom.android

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.URL
import kotlin.concurrent.thread

/** In-app updates (PLAN.md issue 16): the latest GitHub release's APK, handed to Android's installer. The app's only internet traffic. */
object Updates {
    private const val FEED = "https://api.github.com/repos/thesouthwindin/nextroom/releases/latest"
    private const val DAY = 24 * 60 * 60 * 1000L
    data class Release(val version: String, val apk: String)

    /** A newer release: the bar shows until it's installed or put off. */
    var available by mutableStateOf<Release?>(null)
    var downloading by mutableStateOf(false)
    private val main by lazy { Handler(Looper.getMainLooper()) } // lazy: JVM tests have no main looper

    var checking by mutableStateOf(false)

    /**
     * On open, at most once a day (like Sparkle); `manual` (Settings › Check for updates) checks now and says the outcome.
     * `feed` replaces GitHub: test seam, debuggable builds only.
     */
    fun check(context: Context, feed: String? = null, manual: Boolean = false) {
        val prefs = context.getSharedPreferences("nextroom", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (checking || (!manual && feed == null && now - prefs.getLong("updateChecked", 0) < DAY)) return
        val mine = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: return
        val app = context.applicationContext
        checking = true
        thread(name = "nextroom-update") {
            val outcome = try {
                val release = parse(get(feed ?: FEED).bufferedReader().use { it.readText() })
                prefs.edit().putLong("updateChecked", now).apply()
                Log.i(TAG, "update check: latest ${release?.version ?: "has no APK"}, mine $mine")
                if (release != null && newer(release.version, mine)) { main.post { available = release }; null }
                else "Nextroom $mine is the latest version"
            } catch (e: Exception) {
                Log.i(TAG, "update check failed: $e") // offline: try again next open
                "Couldn’t check for updates"
            }
            main.post {
                checking = false
                if (manual && outcome != null) Toast.makeText(app, outcome, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** GitHub's release JSON → its version (tag without "v") and the APK asset, or null without one. */
    fun parse(json: String): Release? {
        val o = JSONObject(json)
        val assets = o.getJSONArray("assets")
        val apk = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.getString("name").endsWith(".apk") } ?: return null
        return Release(o.getString("tag_name").removePrefix("v"), apk.getString("browser_download_url"))
    }

    /** Dotted versions compared number by number: 1.10.0 > 1.9.2. */
    fun newer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** Downloads the APK and opens an install session; Android asks the user (and for "install unknown apps" the first time). */
    fun install(context: Context) {
        val release = available ?: return
        val app = context.applicationContext
        downloading = true
        thread(name = "nextroom-update") {
            val file = File(app.cacheDir, "update.apk")
            val ok = try {
                get(release.apk).use { input -> file.outputStream().use { input.copyTo(it) } }
                // Android checks the signature on an update; this stops a release asset that's some other app.
                val pkg = app.packageManager.getPackageArchiveInfo(file.path, 0)?.packageName
                check(pkg == app.packageName) { "the APK is $pkg" }
                val installer = app.packageManager.packageInstaller
                val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
                installer.openSession(id).use { s ->
                    s.openWrite("nextroom.apk", 0, file.length()).use { out -> file.inputStream().use { it.copyTo(out) }; s.fsync(out) }
                    val done = PendingIntent.getBroadcast(app, 0, Intent(app, UpdateReceiver::class.java),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE) // the installer adds the status
                    s.commit(done.intentSender)
                }
                true
            } catch (e: Exception) {
                Log.i(TAG, "update download failed: $e")
                false
            } finally {
                file.delete()
            }
            main.post {
                downloading = false
                if (!ok) Toast.makeText(app, "Couldn’t download the update", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun get(url: String): InputStream =
        URL(url).openConnection().apply { connectTimeout = 15_000; readTimeout = 30_000 }.getInputStream()
}

/** The install session's answers. Not exported, so no other app can hand us an intent to start. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION ->
                @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    ?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            PackageInstaller.STATUS_SUCCESS -> Unit // Android replaces this process
            else -> {
                Log.i(TAG, "update install failed: $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                if (status != PackageInstaller.STATUS_FAILURE_ABORTED) Toast.makeText(context, "Couldn’t install the update", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
