package app.nextroom.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.SoundPool
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/** The Mac's own sounds (Resources/Sounds): sent and received in the open chat. Notices play notification.wav through their channel. */
object Sounds {
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build() // follows the notification volume, silent mode and Do Not Disturb
    private var pool: SoundPool? = null
    private val ids = HashMap<Int, Int>()

    fun play(context: Context, res: Int) {
        val p = pool ?: SoundPool.Builder().setMaxStreams(2).setAudioAttributes(attributes).build().also { pool = it }
        val id = ids[res]
        if (id != null) p.play(id, 1f, 1f, 1, 0, 1f)
        else {
            ids[res] = p.load(context, res, 1)
            p.setOnLoadCompleteListener { pp, loaded, status -> if (status == 0 && loaded == ids[res]) pp.play(loaded, 1f, 1f, 1, 0, 1f) }
        }
    }
}

/** A line in a conversation's notice; sender null = this phone (a reply). */
class NoticeLine(val sender: String?, val text: String, val time: Long = System.currentTimeMillis(), val photo: ByteArray? = null)

private fun Node.channel(id: String, name: String, usage: Int): String {
    val manager = app.getSystemService(NotificationManager::class.java)
    listOf("messages", "calls").forEach(manager::deleteNotificationChannel) // older builds' channels, with the default sound
    manager.createNotificationChannel(NotificationChannel(id, name, NotificationManager.IMPORTANCE_HIGH).apply {
        setSound(Uri.parse("android.resource://${app.packageName}/${R.raw.notification}"),
            AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
    })
    return id
}

private fun Node.opener(conv: String): PendingIntent {
    val open = Intent(app, MainActivity::class.java).putExtra("conv", conv.removePrefix("call:"))
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    return PendingIntent.getActivity(app, conv.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

/**
 * A message or offer in `conv` from `sender`. With previews on: who and what (MessagingStyle); off: a generic notice like
 * the Mac's. The lock screen gets the generic one when Android hides sensitive content. Reply works either way.
 * `quiet`: an update after a reply, no sound.
 */
internal fun Node.notifyMessage(conv: String, sender: String, text: String, generic: String = "New message in Nextroom", quiet: Boolean = false,
                                senderId: String? = null) {
    if (!quiet) noticeLines.getOrPut(conv) { ArrayList() }.apply {
        add(NoticeLine(sender, text, photo = senderId?.let { avatars[it] })); while (size > 8) removeAt(0)
    }
    fun base() = Notification.Builder(app, channel("chat", "Messages", AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT))
        .setSmallIcon(R.drawable.ic_stat).setContentIntent(opener(conv)).setAutoCancel(true)
        .setCategory(Notification.CATEGORY_MESSAGE).setOnlyAlertOnce(quiet)
    val public = base().setContentTitle("Nextroom").setContentText(generic).build()
    val reply = PendingIntent.getBroadcast(app, conv.hashCode(), Intent(app, ReplyReceiver::class.java).putExtra("conv", conv),
        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) // mutable: the system adds the typed text
    val b = base().setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public)
        .addAction(Notification.Action.Builder(Icon.createWithResource(app, R.drawable.ic_send), "Reply", reply)
            .addRemoteInput(RemoteInput.Builder(ReplyReceiver.KEY).setLabel("Reply").build())
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY).build())
    if (previews) {
        val style = Notification.MessagingStyle(Person.Builder().setName("You").setIcon(photo?.let { Icon.createWithData(it, 0, it.size) }).build())
        if (conv == "flat") style.setConversationTitle(spaceTitle).setGroupConversation(true)
        val people = HashMap<String, Person>()
        for (l in noticeLines[conv].orEmpty()) style.addMessage(l.text, l.time, l.sender?.let {
            people.getOrPut(it) { Person.Builder().setName(it).setIcon(l.photo?.let { p -> Icon.createWithData(p, 0, p.size) }).build() }
        })
        b.setStyle(style)
    } else b.setContentTitle("Nextroom").setContentText(generic)
    runCatching { app.getSystemService(NotificationManager::class.java).notify(conv.hashCode(), b.build()) } // no POST_NOTIFICATIONS grant: unread badge only
}

/**
 * Rings until answered, declined or the caller gives up (clearNotice), at most 30 s. Answer and Decline on the notice;
 * on a locked phone the full-screen intent wakes it into CallActivity, like a phone call.
 */
internal fun Node.notifyCall(key: String, caller: String) {
    val peerId = key.removePrefix("call:")
    val manager = app.getSystemService(NotificationManager::class.java)
    fun screen(code: Int, answer: Boolean) = PendingIntent.getActivity(app, key.hashCode() + code,
        Intent(app, CallActivity::class.java).putExtra(if (answer) "answer" else "peer", peerId), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val answer = screen(1, true)
    val decline = PendingIntent.getBroadcast(app, key.hashCode() + 2, Intent(app, ReplyReceiver::class.java)
        .setAction(ReplyReceiver.DECLINE).putExtra("conv", peerId), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val name = if (previews) caller else "Nextroom"
    val b = Notification.Builder(app, channel("ring", "Calls", AudioAttributes.USAGE_NOTIFICATION_RINGTONE))
        .setSmallIcon(R.drawable.ic_stat).setContentIntent(opener(key)).setAutoCancel(true)
        .setCategory(Notification.CATEGORY_CALL).setTimeoutAfter(30_000)
        .setContentTitle(name).setContentText(if (previews) "$caller is calling" else "Incoming call in Nextroom")
    // Android 14+ lets the user take full-screen intents away; CallStyle is refused without one (or a call service).
    val fullScreen = Build.VERSION.SDK_INT < 34 || manager.canUseFullScreenIntent()
    if (fullScreen) b.setFullScreenIntent(screen(0, false), true)
    if (fullScreen && Build.VERSION.SDK_INT >= 31) {
        val photo = avatars[peerId]?.takeIf { previews }?.let { Icon.createWithData(it, 0, it.size) }
        b.setStyle(Notification.CallStyle.forIncomingCall(Person.Builder().setName(name).setIcon(photo).setImportant(true).build(), decline, answer))
    } else b.addAction(Notification.Action.Builder(null, "Decline", decline).build()).addAction(Notification.Action.Builder(null, "Answer", answer).build())
    val n = b.build().apply { flags = flags or Notification.FLAG_INSISTENT }
    runCatching { manager.notify(key.hashCode(), n) }
}

/**
 * Reply from a notice (and Decline from a call notice). The node may be offline with the app off screen (Stay connected
 * off), so it comes online just long enough to send.
 */
class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == DECLINE) { intent.getStringExtra("conv")?.let { (context.applicationContext as NextroomApp).node.declineCall(it) }; return }
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY)?.toString()?.trim()
        val conv = intent.getStringExtra("conv") ?: return
        val app = context.applicationContext as NextroomApp
        val node = app.node
        if (text.isNullOrEmpty()) return
        val wasOnline = node.online
        val result = goAsync() // ~10 s, so give up after 8
        node.start()
        val started = SystemClock.elapsedRealtime()
        val main = Handler(Looper.getMainLooper())
        fun done(sent: Boolean) {
            if (sent) {
                node.noticeLines.getOrPut(conv) { ArrayList() }.add(NoticeLine(null, text))
                if (node.previews) node.notifyMessage(conv, "", text, quiet = true) else node.clearNotice(conv)
            } else {
                val who = if (conv == "flat") "Nobody" else node.known[conv]?.name ?: "They"
                node.notifyMessage(conv, "Nextroom", "Not sent: $who isn’t online. Open Nextroom to try again.")
            }
            // Wait for the write (and usually the ACK) before going offline again.
            main.postDelayed({
                if (!wasOnline && app.visible == 0 && node.voice == null) node.stop()
                result.finish()
            }, if (sent) 1500 else 0)
        }
        main.post(object : Runnable {
            override fun run() = when {
                node.canSend(conv) -> { node.send(text, conv); done(true) }
                !node.online || SystemClock.elapsedRealtime() - started > 8000 -> done(false)
                else -> { main.postDelayed(this, 250); Unit }
            }
        })
    }

    companion object { const val KEY = "reply"; const val DECLINE = "decline" }
}

/**
 * Keeps the node online with the app closed (Settings › Stay connected, on by default), like a push service would.
 * Android requires a notice: a minimized one (Silent section, no status-bar icon). A hidden channel made Samsung post
 * its own "Nextroom is active" instead. Started from the app on screen, after a reboot and after an update;
 * the system restarts it if killed.
 */
class PresenceService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val node = (application as NextroomApp).node
        val manager = getSystemService(NotificationManager::class.java)
        manager.deleteNotificationChannel("presence") // older builds' hidden channel: Samsung shows its own "is active" notice for it
        manager.createNotificationChannel(NotificationChannel("online", "Stay connected", NotificationManager.IMPORTANCE_MIN))
        val open = PendingIntent.getActivity(this, 8, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notice = Notification.Builder(this, "online").setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Nextroom").setContentText("Online for messages and calls")
            .setContentIntent(open).setOngoing(true).build()
        // Always first: a startForegroundService() that doesn't reach startForeground() kills the app (1.4.0 on a new phone).
        startForeground(ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (!wanted(node)) { stopSelf(); return START_NOT_STICKY }
        running = true
        node.start()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        val app = application as NextroomApp
        if (app.visible == 0 && app.node.voice == null) app.node.stop()
    }

    companion object {
        private const val ID = 8
        /** Started already: starting again would post the notice again after the user swiped it away (Android 14+ allows that). */
        private var running = false
        // Refused when Android doesn't allow a start from where we are; the app starts it again next time it's opened.
        /** Stay connected is on and there's a profile to be online with. */
        private fun wanted(node: Node) = node.stayOnline && Node.validName(node.name)
        fun start(context: Context) { if (!running && wanted((context.applicationContext as NextroomApp).node)) runCatching { context.startForegroundService(Intent(context, PresenceService::class.java)) }
            .onFailure { Log.i(TAG, "presence not started: $it") } }
        fun stop(context: Context) { context.stopService(Intent(context, PresenceService::class.java)) }
    }
}

/** Back online after a reboot or an update (both may start a foreground service). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) PresenceService.start(context)
    }
}
