package app.nextroom.android

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.graphics.BitmapFactory
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.Image
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import android.provider.DocumentsContract
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.concurrent.thread

class NextroomApp : Application() {
    val node by lazy { Node(this) }
    /** Started activities: a share opens a second one, and the old one's onStop can come after the new one's onStart. */
    var visible = 0
    /** Our own folder picker is on screen: don't stop the node (that would cancel waiting offers). Links still drop meanwhile. */
    var picking = false
}

class MainActivity : ComponentActivity() {
    private val node get() = (application as NextroomApp).node
    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it[Manifest.permission.ACCESS_LOCAL_NETWORK] == true) { node.stop(); node.start() }
    }
    /** Conversation a tapped notification asked for. */
    private val openRequest = mutableStateOf<String?>(null)
    /** Files from the share sheet, waiting for the user to pick who gets them. */
    private val shared = mutableStateOf<List<Uri>?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) askPermissions.launch(wanted.toTypedArray())
        if (savedInstanceState == null) take(intent)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Palette.accent)) {
                Surface(Modifier.fillMaxSize(), color = Palette.chat, contentColor = Color.White) { Screen(node, openRequest, shared) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    private fun take(intent: Intent) {
        openRequest.value = intent.getStringExtra("conv")
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        // startActivity copies EXTRA_STREAM into ClipData (and grants it); the extras are the fallback.
        val uris = intent.clipData?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it).uri } }?.takeIf { it.isNotEmpty() }
            ?: @Suppress("DEPRECATION") (intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                ?: listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)))
        if (uris.isNotEmpty()) shared.value = uris
    }

    // Online only while the app is on screen (PLAN.md, background option a).
    override fun onStart() {
        super.onStart()
        (application as NextroomApp).visible++
        node.start()
        if (node.stayOnline) PresenceService.start(this) // from the screen: Android allows starting it here
        // Back in front with a chat open: it was "off screen" meanwhile (Node.onScreen), so catch up.
        node.showing?.let { node.unread.remove(it); node.clearNotice(it) }
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        Updates.check(this, intent.getStringExtra("updateFeed")?.takeIf { debuggable })
    }
    override fun onStop() {
        super.onStop()
        val app = application as NextroomApp
        // A call keeps the node online (CallService); leaving the call then stops it.
        if (--app.visible == 0 && !isChangingConfigurations && !app.picking && node.voice == null && !node.stayOnline) node.stop()
    }
}

/**
 * A ringing or live call over the lock screen (the call notice's full-screen intent and Answer). Shows only the caller;
 * the chat needs an unlock. Unlocked, Answer goes straight to the chat.
 */
class CallActivity : ComponentActivity() {
    private val node get() = (application as NextroomApp).node
    private val keyguard get() = getSystemService(KeyguardManager::class.java)
    private var answer: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        answer = intent.getStringExtra("answer")
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Palette.accent)) {
                Surface(Modifier.fillMaxSize(), color = Palette.chat, contentColor = Color.White) { CallScreen(node, ::finish, ::open) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        answer = intent.getStringExtra("answer")
    }

    // Answered here rather than in onCreate: the call service may only start once we're in front.
    override fun onResume() {
        super.onResume()
        val id = answer ?: return
        answer = null
        if (node.ringing.none { it.id == id }) return
        node.joinVoice(id)
        if (!keyguard.isKeyguardLocked) open(id)
    }

    /** To the chat. Locked, the call stays here (Answer and the title would otherwise ask for an unlock mid-ring). */
    private fun open(conv: String) {
        if (keyguard.isKeyguardLocked) return
        startActivity(Intent(this, MainActivity::class.java).putExtra("conv", conv)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }
}

@Composable
private fun CallScreen(node: Node, done: () -> Unit, open: (String) -> Unit) {
    val conv = node.voice?.conv ?: node.ringing.firstOrNull()?.id
    if (conv == null) { LaunchedEffect(Unit) { done() }; return } // hung up, declined or gave up
    val peer = node.known[conv]
    val name = when { conv == "flat" -> "Everyone"; !node.previews -> "Nextroom"; else -> peer?.name ?: "…" }
    Column(Modifier.fillMaxSize().safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.weight(1f))
        Avatar(name, peer?.color ?: 0, false, node.avatars[conv]?.takeIf { node.previews }, 120.dp)
        Text(name, Modifier.padding(top = 16.dp), fontSize = 28.sp)
        Spacer(Modifier.weight(2f))
        CallBars(node, open)
    }
}

/** The Mac's profile colours (Models.swift Palette). */
object Palette {
    val profile = listOf(Color(0xFFA88FE8), Color(0xFFD999A6), Color(0xFFE3BD87), Color(0xFF87C4A8), Color(0xFF8FABDB))
    val chat = Color(0xFF1C1C21)
    val incoming = Color(0xFF2B2B33)
    val outgoing = Color(0xFF594A78)
    val online = Color(0xFF6BCC85)
    val danger = Color(0xFFE5484D)
    val accent = profile[0]
    fun color(i: Int) = profile.getOrElse(i) { profile[0] }
}

@Composable
private fun Screen(node: Node, openRequest: MutableState<String?>, shared: MutableState<List<Uri>?>) {
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(openRequest.value) {
        openRequest.value?.let { open = it; editing = false; openRequest.value = null }
    }
    LaunchedEffect(shared.value) { if (shared.value != null) { open = null; editing = false } } // a share always asks who first
    Column(Modifier.safeDrawingPadding()) {
        CallBars(node) { open = it; editing = false }
        UpdateBar()
        val conv = open
        when {
            !Node.validName(node.name) -> Profile(node, "Go online") { node.start(); PresenceService.start(node.app) }
            editing -> {
                BackHandler { editing = false }
                Profile(node, "Save", settings = true) { editing = false }
            }
            conv == null && shared.value != null -> {
                val uris = shared.value!!
                BackHandler { shared.value = null }
                Roster(node, { editing = true }, sharing = uris.size, stopSharing = { shared.value = null }) { id ->
                    shared.value = null
                    open = id
                    prepare(context, node, id, shared = uris)
                }
            }
            conv == null -> Roster(node, { editing = true }) { open = it }
            else -> {
                BackHandler { open = null }
                Chat(node, conv) { open = null }
            }
        }
    }
    node.pinConflict?.let { c ->
        AlertDialog(
            onDismissRequest = { node.pinConflict = null },
            title = { Text("${c.name}'s key changed") },
            text = { Text("This happens after a reinstall, or when someone pretends to be ${c.name}. Trust the new key only if you know why it changed.") },
            confirmButton = { TextButton({ node.trustNewKey(c) }) { Text("Trust new key") } },
            dismissButton = { TextButton({ node.pinConflict = null }) { Text("Not now") } },
        )
    }
}

/** First-run setup, and editing the profile later. */
@Composable
private fun Profile(node: Node, action: String, settings: Boolean = false, done: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(node.name) }
    var color by rememberSaveable { mutableStateOf(node.color) }
    var photo by rememberSaveable { mutableStateOf(node.photo) }
    val context = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) thread(name = "nextroom-photo") {
            val made = Photo.make(context.contentResolver, uri)
            node.post { if (made != null) photo = made else Toast.makeText(context, "Couldn’t use that photo", Toast.LENGTH_SHORT).show() }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("Nextroom", fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
        Text("Chat with the Macs on this Wi-Fi.", color = Color.Gray)
        Spacer(Modifier.size(24.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(name.ifBlank { "?" }, color, false, photo, 56.dp)
            TextButton({ pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                Text(if (photo == null) "Add photo" else "Change photo")
            }
            if (photo != null) TextButton({ photo = null }) { Text("Remove") }
        }
        Spacer(Modifier.size(16.dp))
        OutlinedTextField(name, { name = it.take(32) }, label = { Text("Your name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.size(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Palette.profile.forEachIndexed { i, c ->
                Box(Modifier.size(if (i == color) 40.dp else 32.dp).clip(CircleShape).background(c).clickable { color = i })
            }
        }
        Spacer(Modifier.size(24.dp))
        Button({ node.setProfile(name, color); node.changePhoto(photo); done() }, enabled = Node.validName(name)) { Text(action) }
        if (settings) Settings(node)
    }
}

/** Applied at once, unlike the profile above. */
@Composable
private fun Settings(node: Node) {
    val context = LocalContext.current
    val app = context.applicationContext as NextroomApp
    val pickSave = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        app.picking = false
        if (tree == null) return@rememberLauncherForActivityResult
        val ok = runCatching {
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }.isSuccess
        if (!ok) return@rememberLauncherForActivityResult Toast.makeText(context, "Couldn’t use that folder", Toast.LENGTH_SHORT).show()
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val label = runCatching {
            context.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        node.setSaveFolder(tree, label)
    }
    Spacer(Modifier.size(32.dp))
    Text("Settings", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Save received files to")
            Text(node.saveName, color = Color.Gray, fontSize = 13.sp)
        }
        TextButton({ app.picking = true; pickSave.launch(null) }) { Text("Change") }
    }
    if (node.saveTree != null) TextButton({ node.setSaveFolder(null, null) }) { Text("Use Downloads/Nextroom") }
    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Message previews")
            Text("Names and text in notifications. Off: “New message in Nextroom”.", color = Color.Gray, fontSize = 13.sp)
        }
        Switch(node.previews, { node.previews = it })
    }
    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Stay connected")
            Text("Get messages and calls with Nextroom closed. Uses some battery.", color = Color.Gray, fontSize = 13.sp)
        }
        Switch(node.stayOnline, { on ->
            node.stayOnline = on
            if (on) PresenceService.start(context) else PresenceService.stop(context)
        })
    }
}

/** An icon in a circle: plain, or filled with `fill` (call controls, send). */
@Composable
private fun Round(icon: Int, label: String, fill: Color = Color.Transparent, enabled: Boolean = true, tint: Color = Color.White, onClick: () -> Unit) {
    IconButton(onClick, enabled = enabled, colors = IconButtonDefaults.iconButtonColors(containerColor = fill, contentColor = tint,
        disabledContainerColor = Color.Transparent, disabledContentColor = Color.Gray)) {
        Icon(painterResource(icon), label, Modifier.size(22.dp))
    }
}

/** Builds the entries off the main thread (SAF and size queries are slow), then offers them. */
private fun prepare(context: android.content.Context, node: Node, peerId: String, tree: Uri? = null, shared: List<Uri> = emptyList()) {
    thread(name = "nextroom-prepare") {
        val entries = try { Sources.of(context.contentResolver, tree, shared) } catch (e: Exception) {
            Log.i(TAG, "prepare failed: $e")
            emptyList()
        }
        node.post {
            val problem = when {
                entries.isEmpty() -> "Couldn’t read those files"
                !node.sendFiles(peerId, entries, tree, shared) -> "They’re not on this network"
                else -> null
            }
            problem?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
        }
    }
}

/** `sharing` > 0: the share sheet sent files and a tap picks who gets them (online people only, never Everyone). */
@Composable
private fun Roster(node: Node, edit: () -> Unit, sharing: Int = 0, stopSharing: () -> Unit = {}, open: (String) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(20.dp, 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Nextroom", Modifier.weight(1f), fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                Box(Modifier.clip(CircleShape).clickable(onClickLabel = "Edit profile", onClick = edit)) { Avatar(node.name, node.color, false, node.photo) }
            }
            val count = node.peers.size
            if (sharing > 0) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Choose who gets ${if (sharing == 1) "this file" else "$sharing files"}", Modifier.weight(1f), color = Palette.accent)
                TextButton(stopSharing) { Text("Cancel") }
            }
            Text(node.problem ?: when {
                !node.online -> "Offline"
                count == 0 -> "Looking for people on this network…"
                else -> "$count online"
            }, color = Color.Gray, fontSize = 14.sp)
        }
        LazyColumn {
            if (sharing == 0) item { PersonRow(node, "Everyone", 0, "flat", online = node.peers.isNotEmpty(), open) }
            items(node.peers.values.sortedBy { it.name.lowercase() }, key = { it.id }) { p ->
                PersonRow(node, p.name, p.color, p.id, online = true, open)
            }
            // People who left this run keep their conversation reachable.
            if (sharing == 0) items(node.known.values.filter { it.id !in node.peers && node.messages.any { m -> m.conv == it.id } }, key = { "k" + it.id }) { p ->
                PersonRow(node, p.name, p.color, p.id, online = false, open)
            }
        }
    }
}

@Composable
private fun PersonRow(node: Node, title: String, color: Int, conv: String, online: Boolean, open: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { open(conv) }.padding(20.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Avatar(title, color, online, node.avatars[conv])
        Text(title, Modifier.weight(1f).padding(start = 14.dp), fontSize = 17.sp)
        val unread = node.unread[conv] ?: 0
        if (unread > 0) {
            Text("$unread", Modifier.clip(CircleShape).background(Palette.accent).padding(8.dp, 2.dp), color = Color.Black, fontSize = 13.sp)
        }
    }
}

@Composable
private fun Avatar(name: String, color: Int, online: Boolean, photo: ByteArray? = null, size: Dp = 40.dp) {
    val image = remember(photo) { photo?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
    Box {
        if (image != null) Image(image, null, Modifier.size(size).clip(CircleShape), contentScale = ContentScale.Crop)
        else Box(Modifier.size(size).clip(CircleShape).background(Palette.color(color)), contentAlignment = Alignment.Center) {
            Text(initials(name), color = Color.Black, fontWeight = FontWeight.SemiBold)
        }
        if (online) Box(Modifier.size(12.dp).align(Alignment.BottomEnd).clip(CircleShape).background(Palette.online))
    }
}

private fun initials(name: String): String =
    name.trim().split(" ").filter { it.isNotEmpty() }.take(2).mapNotNull { it.firstOrNull() }.joinToString("").uppercase().ifEmpty { "?" }

/** Incoming calls and the call this phone is in, above every screen (Mac: CallBars). */
@Composable
private fun CallBars(node: Node, open: (String) -> Unit) {
    val context = LocalContext.current
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) CallService.start(context) // adds the microphone type while we're on screen
        node.setMuted(false) // refused: the bar says so
    }
    for (p in node.ringing) Row(Modifier.fillMaxWidth().background(Palette.incoming).padding(16.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("${p.name} is calling", Modifier.weight(1f))
        Round(R.drawable.ic_call_end, "Decline", Palette.danger) { node.declineCall(p.id) }
        Spacer(Modifier.size(8.dp))
        Round(R.drawable.ic_call, "Answer", Palette.online, tint = Color.Black) { node.joinVoice(p.id); open(p.id) }
    }
    val v = node.voice ?: return
    val members = node.voiceMembers(v.conv)
    val title = when {
        v.conv == "flat" -> if (members.isEmpty()) "Voice · nobody else yet" else "Voice · " + members.joinToString(", ") { it.name }
        members.isEmpty() -> "Calling ${node.known[v.conv]?.name ?: "…"}…"
        else -> "In a call with ${members[0].name}"
    }
    Column(Modifier.fillMaxWidth().background(Palette.outgoing).padding(16.dp, 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f).clickable { open(v.conv) }, maxLines = 1)
            // Filled = on, like the Mac's call bar: mic live, speaker on.
            Round(if (v.muted) R.drawable.ic_mic_off else R.drawable.ic_mic, if (v.muted) "Unmute" else "Mute",
                if (v.muted) Color.Transparent else Color.White, tint = if (v.muted) Color.White else Color.Black) {
                if (!v.muted) node.setMuted(true)
                else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) node.setMuted(false)
                else askMic.launch(Manifest.permission.RECORD_AUDIO)
            }
            Round(R.drawable.ic_speaker, if (v.speaker) "Use earpiece" else "Use speaker",
                if (v.speaker) Color.White else Color.Transparent, tint = if (v.speaker) Color.Black else Color.White) { node.setSpeaker(!v.speaker) }
            Round(R.drawable.ic_call_end, "Leave", Palette.danger) { node.leaveVoice() }
        }
        if (v.micBlocked) Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Microphone access is off.", Modifier.weight(1f), color = Color.Gray, fontSize = 13.sp)
            TextButton({
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
            }) { Text("Open Settings") }
        }
    }
}

@Composable
private fun UpdateBar() {
    val release = Updates.available ?: return
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth().background(Palette.incoming).padding(16.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Nextroom ${release.version} is available", Modifier.weight(1f))
        if (Updates.downloading) Text("Downloading…", color = Color.Gray)
        else {
            TextButton({ Updates.install(context) }) { Text("Install") }
            TextButton({ Updates.available = null }) { Text("Later") }
        }
    }
}

@Composable
private fun Chat(node: Node, conv: String, back: () -> Unit) {
    var draft by rememberSaveable(conv) { mutableStateOf("") }
    val messages = node.messages.filter { it.conv == conv }
    val list = rememberLazyListState()
    val context = LocalContext.current
    val app = context.applicationContext as NextroomApp
    var attaching by remember { mutableStateOf(false) }
    val picked = { uris: List<Uri> -> app.picking = false; if (uris.isNotEmpty()) prepare(context, node, conv, shared = uris) }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(), picked)
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), picked)
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        app.picking = false
        if (tree != null) {
            // Kept past this process so a paused send can resume; released when the job ends (Node.finish).
            runCatching { context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            prepare(context, node, conv, tree = tree)
        }
    }
    DisposableEffect(conv) {
        node.showing = conv
        node.unread.remove(conv)
        node.clearNotice(conv)
        onDispose { node.showing = null }
    }
    LaunchedEffect(messages.size) { if (messages.isNotEmpty()) list.animateScrollToItem(messages.size - 1) }
    Column(Modifier.fillMaxSize().imePadding()) {
        val title = if (conv == "flat") "Everyone" else node.known[conv]?.name ?: "Chat"
        Row(Modifier.fillMaxWidth().padding(4.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Round(R.drawable.ic_back, "Back", onClick = back)
            Text(title, Modifier.weight(1f).padding(start = 4.dp), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            if (node.voice?.conv != conv && node.canVoice(conv)) {
                val inRoom = node.voiceMembers(conv).size
                if (inRoom > 0) Text("$inRoom in voice", color = Palette.online, fontSize = 13.sp)
                Round(R.drawable.ic_call, if (conv == "flat") "Join voice" else "Call $title") { node.joinVoice(conv) }
            }
        }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp), state = list, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(messages, key = { it.id }) { m -> Bubble(node, m, showSender = conv == "flat") }
        }
        // The Mac's Composer: one rounded field with attach and send inside.
        val pill = RoundedCornerShape(26.dp)
        val online = node.canSend(conv)
        Row(Modifier.fillMaxWidth().padding(12.dp, 8.dp).clip(pill).background(Palette.incoming)
            .border(1.dp, Color.White.copy(alpha = 0.08f), pill).padding(2.dp), verticalAlignment = Alignment.Bottom) {
            if (conv != "flat") Box {
                Round(R.drawable.ic_attach, "Send files to $title", enabled = online, tint = Color.LightGray) { attaching = true }
                DropdownMenu(attaching, { attaching = false }) {
                    fun pick(launch: () -> Unit) { attaching = false; app.picking = true; launch() }
                    DropdownMenuItem({ Text("Photos & videos") }, { pick { pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) } },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_photo), null) })
                    DropdownMenuItem({ Text("Files") }, { pick { pickFiles.launch(arrayOf("*/*")) } }, leadingIcon = { Icon(painterResource(R.drawable.ic_file), null) })
                    DropdownMenuItem({ Text("Folder") }, { pick { pickFolder.launch(null) } }, leadingIcon = { Icon(painterResource(R.drawable.ic_folder), null) })
                }
            } else Spacer(Modifier.size(14.dp))
            val hint = when {
                conv == "flat" -> if (online) "Message Everyone" else "Waiting for someone to join"
                else -> if (online) "Message $title" else "$title is offline"
            }
            BasicTextField(draft, { draft = it }, Modifier.weight(1f).padding(vertical = 12.dp), maxLines = 5,
                textStyle = TextStyle(color = Color.White, fontSize = 16.sp), cursorBrush = SolidColor(Palette.accent),
                decorationBox = { field -> Box { if (draft.isEmpty()) Text(hint, color = Color.Gray, fontSize = 16.sp, maxLines = 1); field() } })
            Round(R.drawable.ic_send, "Send", Palette.accent, enabled = online && draft.isNotBlank(), tint = Color.Black) { node.send(draft, conv); draft = "" }
        }
    }
}

@Composable
private fun Bubble(node: Node, m: ChatMessage, showSender: Boolean) {
    m.transfer?.let { return TransferCard(node, it) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (m.outgoing) Alignment.End else Alignment.Start) {
        if (showSender && !m.outgoing) Text(m.senderName, color = Palette.color(m.senderColor), fontSize = 12.sp)
        Text(m.body, Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp))
            .background(if (m.outgoing) Palette.outgoing else Palette.incoming).padding(12.dp, 8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            m.status?.let { Text(it, color = Color.Gray, fontSize = 11.sp) }
            if (m.settled && m.acked.size < m.recipients.size && node.retryTargets(m).isNotEmpty()) {
                TextButton({ node.retry(m) }) { Text("Retry", fontSize = 12.sp) }
            }
        }
    }
}

/** An offer in the chat, like the Mac's compact transfer card: names, size, then Accept/Decline, progress or the outcome. */
@Composable
private fun TransferCard(node: Node, t: FileTransfer) {
    val context = LocalContext.current
    val names = t.offer.names
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (t.outgoing) Alignment.End else Alignment.Start) {
    Column(Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp))
        .background(if (t.outgoing) Palette.outgoing else Palette.incoming).padding(12.dp, 8.dp)) {
        Text(names.take(2).joinToString(", ") + if (names.size > 2) " and ${names.size - 2} more" else "", fontWeight = FontWeight.SemiBold)
        val size = Formatter.formatShortFileSize(context, t.offer.totalBytes)
        Text(if (t.active) "${Formatter.formatShortFileSize(context, t.done)} of $size" else size, color = Color.Gray, fontSize = 13.sp)
        val status = t.status
        when {
            status == null -> Row {
                TextButton({ node.accept(t) }) { Text("Accept") }
                TextButton({ node.decline(t) }) { Text("Decline") }
            }
            t.active || t.paused -> {
                LinearProgressIndicator({ if (t.offer.totalBytes > 0) t.done.toFloat() / t.offer.totalBytes else 0f },
                    Modifier.fillMaxWidth().padding(vertical = 6.dp))
                Text(status, color = Color.Gray, fontSize = 13.sp)
                Row(Modifier.align(Alignment.End)) {
                    // Like the Mac's paused card: Discard and Resume (only while they're online).
                    if (t.paused) TextButton({ node.resume(t) }, enabled = t.peerId in node.peers) { Text("Resume") }
                    TextButton({ node.cancel(t) }) { Text(if (t.paused) "Discard" else "Cancel") }
                }
            }
            else -> Text(status, color = Color.Gray, fontSize = 13.sp)
        }
    }
    }
}
