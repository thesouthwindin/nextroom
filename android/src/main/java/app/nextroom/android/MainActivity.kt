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
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.offset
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
import android.graphics.ImageDecoder
import android.os.SystemClock
import android.text.format.DateFormat
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.produceState
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Date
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
        node.showing?.let { node.markRead(it) }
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
                Surface(Modifier.fillMaxSize(), color = Palette.chat, contentColor = Color.White) {
                    val conv = node.voice?.conv ?: node.ringing.firstOrNull()?.id
                    if (conv == null) LaunchedEffect(Unit) { finish() } // hung up, declined or gave up
                    else CallScreen(node, hideNames = !node.previews, minimize = { open(conv) }) { id -> node.joinVoice(id); open(id) }
                }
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

/** The Mac's profile colours (Models.swift Palette). */
object Palette {
    val profile = listOf(Color(0xFFA88FE8), Color(0xFFD999A6), Color(0xFFE3BD87), Color(0xFF87C4A8), Color(0xFF8FABDB))
    val chat = Color(0xFF1C1C21)
    val header = Color(0xFF24242B)
    val incoming = Color(0xFF2B2B33)
    val outgoing = Color(0xFF594A78)
    val online = Color(0xFF6BCC85)
    val danger = Color(0xFFE5484D)
    val readBlue = Color(0xFF5CBDFF)
    val line = Color.White.copy(alpha = 0.08f)
    val accent = profile[0]
    fun color(i: Int) = profile.getOrElse(i) { profile[0] }
}

@Composable
private fun Screen(node: Node, openRequest: MutableState<String?>, shared: MutableState<List<Uri>?>) {
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    /** "profile" or "settings" while one of those pages is open over the list. */
    var page by rememberSaveable { mutableStateOf<String?>(null) }
    /** The 1:1 call screen was put away for the chat; a new call or ring brings it back. */
    var callHidden by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(openRequest.value) {
        openRequest.value?.let { open = it; page = null; openRequest.value = null }
    }
    LaunchedEffect(shared.value) { if (shared.value != null) { open = null; page = null } } // a share always asks who first
    val ring = node.ringing.firstOrNull()?.id
    val call = node.voice?.conv?.takeIf { it != "flat" }
    LaunchedEffect(ring, call) { if (ring != null || call == null) callHidden = false }
    Column(Modifier.safeDrawingPadding()) {
        if (ring != null || (call != null && !callHidden)) {
            BackHandler(enabled = ring == null) { callHidden = true; open = call }
            CallScreen(node, minimize = if (ring == null) ({ callHidden = true; open = call }) else null) { id ->
                node.joinVoice(id); open = id; page = null
            }
            return@Column
        }
        CallBars(node) { open = it; page = null; callHidden = false }
        UpdateBar()
        val conv = open
        when {
            !Node.validName(node.name) -> Setup(node) { node.start(); PresenceService.start(node.app) }
            page == "profile" -> {
                BackHandler { page = null }
                Profile(node) { page = null }
            }
            page == "settings" -> {
                BackHandler { page = null }
                Settings(node) { page = null }
            }
            conv == null && shared.value != null -> {
                val uris = shared.value!!
                BackHandler { shared.value = null }
                Roster(node, { page = it }, sharing = uris.size, stopSharing = { shared.value = null }) { id ->
                    shared.value = null
                    open = id
                    prepare(context, node, id, shared = uris)
                }
            }
            conv == null -> Roster(node, { page = it }) { open = it }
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

/** Photo, name and colour, shared by first-run setup and the profile page. */
@Composable
private fun ProfileFields(name: MutableState<String>, color: MutableState<Int>, photo: MutableState<ByteArray?>) {
    val context = LocalContext.current
    val node = (context.applicationContext as NextroomApp).node
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) thread(name = "nextroom-photo") {
            val made = Photo.make(context.contentResolver, uri)
            node.post { if (made != null) photo.value = made else Toast.makeText(context, "Couldn’t use that photo", Toast.LENGTH_SHORT).show() }
        }
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.clip(CircleShape).clickable(onClickLabel = "Choose photo") {
            pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }) { Avatar(name.value.ifBlank { "?" }, color.value, false, photo.value, 112.dp) }
        Row {
            TextButton({ pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                Text(if (photo.value == null) "Add photo" else "Change photo")
            }
            if (photo.value != null) TextButton({ photo.value = null }) { Text("Remove", color = Color.Gray) }
        }
        Spacer(Modifier.size(20.dp))
        OutlinedTextField(name.value, { name.value = it.take(32) }, label = { Text("Your name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.size(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Palette.profile.forEachIndexed { i, c ->
                Box(Modifier.size(32.dp).clip(CircleShape).background(c)
                    .then(if (i == color.value) Modifier.border(3.dp, Color.White, CircleShape) else Modifier)
                    .clickable(onClickLabel = "Colour ${i + 1}") { color.value = i })
            }
        }
    }
}

/** First run: pick a name, then go online. */
@Composable
private fun Setup(node: Node, done: () -> Unit) {
    val name = rememberSaveable { mutableStateOf(node.name) }
    val color = rememberSaveable { mutableIntStateOf(node.color) }
    val photo = rememberSaveable { mutableStateOf(node.photo) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("Nextroom", fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
        Text("Chat with the Macs on this Wi-Fi.", color = Color.Gray)
        Spacer(Modifier.size(32.dp))
        ProfileFields(name, color, photo)
        Spacer(Modifier.size(32.dp))
        Button({ node.setProfile(name.value, color.intValue); node.changePhoto(photo.value); done() },
            Modifier.fillMaxWidth(), enabled = Node.validName(name.value)) { Text("Go online") }
    }
}

/** The profile; a check in the top bar saves, and shows only once something changed. */
@Composable
private fun Profile(node: Node, close: () -> Unit) {
    val name = rememberSaveable { mutableStateOf(node.name) }
    val color = rememberSaveable { mutableIntStateOf(node.color) }
    val photo = rememberSaveable { mutableStateOf(node.photo) }
    val changed = name.value.trim() != node.name || color.intValue != node.color || !photo.value.contentEquals(node.photo)
    Column(Modifier.fillMaxSize()) {
        TopBar {
            Row(Modifier.padding(4.dp, 6.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Round(R.drawable.ic_back, "Back", onClick = close)
                Text("Profile", Modifier.weight(1f).padding(start = 8.dp), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                if (changed) Round(R.drawable.ic_check, "Save", tint = Palette.accent, enabled = Node.validName(name.value)) {
                    node.setProfile(name.value, color.intValue); node.changePhoto(photo.value); close()
                }
            }
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp, 32.dp)) {
            ProfileFields(name, color, photo)
        }
    }
}

/** A tappable settings row: title, a grey line under it, and something on the right. */
@Composable
private fun SettingRow(title: String, detail: String? = null, onClick: (() -> Unit)? = null, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(20.dp, 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp)
            if (detail != null) Text(detail, color = Color.Gray, fontSize = 13.sp)
        }
        trailing()
    }
}

/** Applied at once, unlike the profile. */
@Composable
private fun Settings(node: Node, close: () -> Unit) {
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
    var renaming by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        TopBar {
            Row(Modifier.padding(4.dp, 6.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Round(R.drawable.ic_back, "Back", onClick = close)
                Text("Settings", Modifier.padding(start = 8.dp), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        Column(Modifier.verticalScroll(rememberScrollState())) {
            SectionLabel("Chats")
            SettingRow("Space name", node.spaceTitle, { renaming = true }) {
                Icon(painterResource(R.drawable.ic_chevron), null, tint = Color.Gray)
            }
            SettingRow("Message previews", "Show names and text in notifications") {
                Switch(node.previews, { node.previews = it })
            }
            SectionLabel("Files")
            SettingRow("Save received files to", node.saveName, { app.picking = true; pickSave.launch(null) }) {
                Icon(painterResource(R.drawable.ic_chevron), null, tint = Color.Gray)
            }
            if (node.saveTree != null) SettingRow("Use Downloads/Nextroom", onClick = { node.setSaveFolder(null, null) })
            SectionLabel("Background")
            SettingRow("Stay connected", "Messages and calls with Nextroom closed. Uses some battery.") {
                Switch(node.stayOnline, { on ->
                    node.stayOnline = on
                    if (on) PresenceService.start(context) else PresenceService.stop(context)
                })
            }
            SectionLabel("About")
            val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "" }
            SettingRow("Version $version", "Checks once a day when you open Nextroom") {
                TextButton({ Updates.check(context, manual = true) }, enabled = !Updates.checking) {
                    Text(if (Updates.checking) "Checking…" else "Check now")
                }
            }
            Spacer(Modifier.size(24.dp))
        }
    }
    if (renaming) {
        var draft by remember { mutableStateOf(node.spaceName) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Space name") },
            text = {
                OutlinedTextField(draft, { draft = it.take(32) }, singleLine = true, placeholder = { Text("Everyone") },
                    supportingText = { Text("What this phone calls the chat with everyone. Only you see it.") })
            },
            confirmButton = { TextButton({ node.spaceName = draft; renaming = false }) { Text("Save") } },
            dismissButton = { TextButton({ renaming = false }) { Text("Cancel") } },
        )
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

/** A screen's top bar on its own background, with a line under it. */
@Composable
private fun TopBar(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().background(Palette.header)) {
        content()
        HorizontalDivider(color = Palette.line)
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text.uppercase(), Modifier.padding(20.dp, 16.dp, 20.dp, 4.dp), color = Color.Gray, fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp)
}

/** `sharing` > 0: the share sheet sent files and a tap picks who gets them (online people only, never the space). */
@Composable
private fun Roster(node: Node, page: (String) -> Unit, sharing: Int = 0, stopSharing: () -> Unit = {}, open: (String) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        val count = node.peers.size
        TopBar {
            Column(Modifier.padding(20.dp, 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Nextroom", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                        Text(node.problem ?: when {
                            !node.online -> "Offline"
                            count == 0 -> "Looking for people on this network…"
                            else -> "$count online"
                        }, color = Color.Gray, fontSize = 14.sp)
                    }
                    Round(R.drawable.ic_settings, "Settings", tint = Color.Gray) { page("settings") }
                    Box(Modifier.clip(CircleShape).clickable(onClickLabel = "Profile") { page("profile") }) { Avatar(node.name, node.color, false, node.photo) }
                }
                if (sharing > 0) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Choose who gets ${if (sharing == 1) "this file" else "$sharing files"}", Modifier.weight(1f), color = Palette.accent)
                    TextButton(stopSharing) { Text("Cancel") }
                }
            }
        }
        LazyColumn {
            if (sharing == 0) {
                item { SectionLabel("Space") }
                item { PersonRow(node, node.spaceTitle, null, "flat", online = node.peers.isNotEmpty(), open) }
            }
            item { SectionLabel("People") }
            items(node.peers.values.sortedBy { it.name.lowercase() }, key = { it.id }) { p ->
                PersonRow(node, p.name, p, p.id, online = true, open)
            }
            // People who left this run keep their conversation reachable.
            if (sharing == 0) items(node.known.values.filter { it.id !in node.peers && node.messages.any { m -> m.conv == it.id } }, key = { "k" + it.id }) { p ->
                PersonRow(node, p.name, p, p.id, online = false, open)
            }
            if (node.peers.isEmpty()) item { Text("Nobody here yet", Modifier.padding(20.dp, 8.dp), color = Color.Gray) }
        }
    }
}

/** A computer or a phone, so you know where a message lands. Nothing for builds before 1.4.4 (they don't say). */
@Composable
private fun PlatformMark(peer: Peer?) {
    val platform = peer?.platform ?: return
    Icon(painterResource(if (peer.mobile) R.drawable.ic_smartphone else R.drawable.ic_computer),
        if (peer.mobile) "Phone" else "Computer", Modifier.padding(start = 6.dp).size(14.dp), tint = Color.Gray)
}

/** `peer` null: the space (everyone on this network). */
@Composable
private fun PersonRow(node: Node, title: String, peer: Peer?, conv: String, online: Boolean, open: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { open(conv) }.padding(20.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (peer == null) Box(Modifier.size(40.dp).clip(CircleShape).background(Palette.accent), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_group), null, Modifier.size(22.dp), tint = Color.Black)
        } else Avatar(title, peer.color, online, node.avatars[conv])
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 17.sp, maxLines = 1)
                PlatformMark(peer)
            }
            val typing = node.typingText(conv)
            val sub = typing ?: if (peer == null) (if (node.peers.isEmpty()) "Just you" else "${node.peers.size + 1} here") else null
            if (sub != null) Text(sub, color = if (typing != null) Palette.online else Color.Gray, fontSize = 13.sp, maxLines = 1)
        }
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
            Text(initials(name), color = Color.Black, fontWeight = FontWeight.SemiBold, fontSize = (size.value * 0.36f).sp)
        }
        if (online) Box(Modifier.size(12.dp).align(Alignment.BottomEnd).clip(CircleShape).background(Palette.online))
    }
}

private fun initials(name: String): String =
    name.trim().split(" ").filter { it.isNotEmpty() }.take(2).mapNotNull { it.firstOrNull() }.joinToString("").uppercase().ifEmpty { "?" }

/** "1:05" or "1:02:05". */
private fun clock(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/**
 * The 1:1 call, full screen: Answer and Decline while it rings, then mute, speaker, headset and hang up.
 * `minimize` goes back to the chat (null while ringing); `hideNames` is the lock screen with previews off.
 */
@Composable
private fun CallScreen(node: Node, hideNames: Boolean = false, minimize: (() -> Unit)?, answer: (String) -> Unit) {
    val context = LocalContext.current
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) CallService.start(context) // adds the microphone type while we're on screen
        node.setMuted(false) // refused: the screen says so
    }
    val v = node.voice
    val ring = node.ringing.firstOrNull()
    // A ring takes the screen even mid-call: answering it leaves the current call (joinVoice).
    val conv = ring?.id ?: v?.conv ?: return
    val ringing = ring != null
    val peer = node.known[conv]
    val name = when { hideNames -> "Nextroom"; conv == "flat" -> node.spaceTitle; else -> peer?.name ?: "…" }
    val members = if (v != null) node.voiceMembers(v.conv) else emptyList()
    val duration = callClock(v)
    val status = when {
        ringing -> "Incoming call"
        members.isEmpty() -> if (conv == "flat") "Nobody else yet" else "Calling…"
        else -> duration ?: "Connected"
    }
    Column(Modifier.fillMaxSize().background(Palette.chat).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth()) {
            if (minimize != null) Round(R.drawable.ic_expand_more, "Back to chat", onClick = minimize)
        }
        Spacer(Modifier.weight(1f))
        Avatar(name, peer?.color ?: 0, false, node.avatars[conv]?.takeIf { !hideNames }, 120.dp)
        Text(name, Modifier.padding(top = 20.dp), fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
        Text(status, Modifier.padding(top = 6.dp), color = Color.Gray, fontSize = 16.sp)
        Spacer(Modifier.weight(2f))
        if (ringing) Row(Modifier.fillMaxWidth().padding(bottom = 24.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            BigButton(R.drawable.ic_call_end, "Decline", Palette.danger) { node.declineCall(conv) }
            BigButton(R.drawable.ic_call, "Answer", Palette.online, tint = Color.Black) { answer(conv) }
        } else if (v != null) {
            if (v.micBlocked) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Microphone access is off.", color = Color.Gray, fontSize = 13.sp)
                TextButton({
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                }) { Text("Open Settings") }
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 28.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                // Filled = on, like the Mac's call bar.
                BigButton(if (v.muted) R.drawable.ic_mic_off else R.drawable.ic_mic, if (v.muted) "Unmute" else "Mute",
                    if (v.muted) Color.White else Palette.incoming, tint = if (v.muted) Color.Black else Color.White, small = true) {
                    if (!v.muted) node.setMuted(true)
                    else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) node.setMuted(false)
                    else askMic.launch(Manifest.permission.RECORD_AUDIO)
                }
                AudioRoute(node, v, big = true)
            }
            BigButton(R.drawable.ic_call_end, "End", Palette.danger) { node.leaveVoice() }
        }
    }
}

/** Time since the other side picked up, ticking; null until then. */
@Composable
private fun callClock(v: VoiceState?): String? {
    val start = v?.connectedAt ?: return null
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(start) { while (true) { now = SystemClock.elapsedRealtime(); kotlinx.coroutines.delay(500) } }
    return clock(now - start)
}

/** Where call audio plays, as one button with a menu (phone earpiece, speaker, a headset when one is connected). */
@Composable
private fun AudioRoute(node: Node, v: VoiceState, big: Boolean) {
    val current = when {
        v.output == "speaker" -> "speaker"
        v.output == "earpiece" || v.headset == null -> "earpiece"
        else -> "headset"
    }
    val icon = when (current) { "speaker" -> R.drawable.ic_speaker; "headset" -> R.drawable.ic_bluetooth; else -> R.drawable.ic_call }
    val label = when (current) { "speaker" -> "Speaker"; "headset" -> v.headset ?: "Headset"; else -> "Phone" }
    var menu by remember { mutableStateOf(false) }
    Box {
        if (big) BigButton(icon, label, if (current == "earpiece") Palette.incoming else Color.White,
            tint = if (current == "earpiece") Color.White else Color.Black, small = true) { menu = true }
        else Round(icon, "Audio: $label", if (current == "earpiece") Color.Transparent else Color.White,
            tint = if (current == "earpiece") Color.White else Color.Black) { menu = true }
        DropdownMenu(menu, { menu = false }) {
            fun pick(output: String) { node.setOutput(output); menu = false }
            @Composable fun option(id: String, text: String, res: Int) = DropdownMenuItem(
                text = { Text(text) }, onClick = { pick(id) },
                leadingIcon = { Icon(painterResource(res), null, Modifier.size(20.dp)) },
                trailingIcon = { if (current == id) Icon(painterResource(R.drawable.ic_check), "Selected", Modifier.size(18.dp), tint = Palette.accent) })
            option("earpiece", "Phone", R.drawable.ic_call)
            option("speaker", "Speaker", R.drawable.ic_speaker)
            v.headset?.let { option("headset", it, R.drawable.ic_bluetooth) }
        }
    }
}

/** A large round call button with its label underneath. */
@Composable
private fun BigButton(icon: Int, label: String, fill: Color, tint: Color = Color.White, small: Boolean = false, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(if (small) 60.dp else 72.dp).clip(CircleShape).background(fill).clickable(onClickLabel = label, onClick = onClick),
            contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), label, Modifier.size(if (small) 26.dp else 32.dp), tint = tint)
        }
        Text(label, Modifier.padding(top = 6.dp).widthIn(max = 90.dp), color = Color.LightGray, fontSize = 13.sp, maxLines = 1)
    }
}

/** The call this phone is in, above every other screen (Mac: CallBars). 1:1 calls and rings have the full call screen. */
@Composable
private fun CallBars(node: Node, open: (String) -> Unit) {
    val context = LocalContext.current
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) CallService.start(context) // adds the microphone type while we're on screen
        node.setMuted(false) // refused: the bar says so
    }
    val v = node.voice ?: return
    val members = node.voiceMembers(v.conv)
    val title = when {
        v.conv == "flat" -> if (members.isEmpty()) "Voice · nobody else yet" else "Voice · " + members.joinToString(", ") { it.name }
        members.isEmpty() -> "Calling ${node.known[v.conv]?.name ?: "…"}…"
        else -> members[0].name
    } + (callClock(v)?.let { " · $it" } ?: "")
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
            AudioRoute(node, v, big = false)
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
    var viewing by remember { mutableStateOf<FileTransfer?>(null) }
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
        node.markRead(conv)
        onDispose { node.showing = null }
    }
    val typing = node.typingText(conv)
    LaunchedEffect(messages.size, typing != null) { if (messages.isNotEmpty()) list.animateScrollToItem(messages.size - 1 + if (typing != null) 1 else 0) }
    Column(Modifier.fillMaxSize().imePadding()) {
        val peer = node.known[conv]
        val title = if (conv == "flat") node.spaceTitle else peer?.name ?: "Chat"
        TopBar {
            Row(Modifier.fillMaxWidth().padding(4.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Round(R.drawable.ic_back, "Back", onClick = back)
                if (conv == "flat") Box(Modifier.size(36.dp).clip(CircleShape).background(Palette.accent), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_group), null, Modifier.size(20.dp), tint = Color.Black)
                } else Avatar(title, peer?.color ?: 0, false, node.avatars[conv], 36.dp)
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        if (conv != "flat") PlatformMark(peer)
                    }
                    val sub = typing ?: when {
                        conv == "flat" -> if (node.peers.isEmpty()) "Just you" else "${node.peers.size + 1} here"
                        conv in node.peers -> "Online"
                        else -> "Offline"
                    }
                    Text(sub, color = if (typing != null) Palette.online else Color.Gray, fontSize = 13.sp, maxLines = 1)
                }
                if (node.voice?.conv != conv && node.canVoice(conv)) {
                    val inRoom = node.voiceMembers(conv).size
                    if (inRoom > 0) Text("$inRoom in voice", color = Palette.online, fontSize = 13.sp)
                    Round(R.drawable.ic_call, if (conv == "flat") "Join voice" else "Call $title") { node.joinVoice(conv) }
                }
            }
        }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 8.dp), state = list, contentPadding = PaddingValues(vertical = 8.dp)) {
            itemsIndexed(messages, key = { _, m -> m.id }) { i, m ->
                val prev = messages.getOrNull(i - 1)
                // A run of messages from one sender: only the first gets the tail (and, in the space, the name).
                val first = prev == null || prev.transfer != null || m.transfer != null || prev.outgoing != m.outgoing || prev.sender != m.sender
                Box(Modifier.padding(top = if (first && i > 0) 8.dp else 2.dp)) {
                    m.transfer?.let { TransferCard(node, it) { viewing = it } } ?: Bubble(node, m, first, showSender = first && conv == "flat")
                }
            }
            if (typing != null) item(key = "typing") { TypingLine(typing) }
        }
        // The Mac's Composer: one rounded field with attach and send inside.
        val pill = RoundedCornerShape(26.dp)
        val online = node.canSend(conv)
        Row(Modifier.fillMaxWidth().padding(12.dp, 8.dp).clip(pill).background(Palette.incoming)
            .border(1.dp, Palette.line, pill).padding(2.dp), verticalAlignment = Alignment.Bottom) {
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
                conv == "flat" -> if (online) "Message $title" else "Waiting for someone to join"
                else -> if (online) "Message $title" else "$title is offline"
            }
            BasicTextField(draft, { draft = it; node.userTyped(conv, it) }, Modifier.weight(1f).padding(vertical = 12.dp), maxLines = 5,
                textStyle = TextStyle(color = Color.White, fontSize = 16.sp), cursorBrush = SolidColor(Palette.accent),
                decorationBox = { field -> Box { if (draft.isEmpty()) Text(hint, color = Color.Gray, fontSize = 16.sp, maxLines = 1); field() } })
            Round(R.drawable.ic_send, "Send", Palette.accent, enabled = online && draft.isNotBlank(), tint = Color.Black) { node.send(draft, conv); draft = "" }
        }
    }
    viewing?.let { t -> t.image?.let { ImageViewer(it, t.offer.names[0]) { viewing = null } } }
}

/** Three pulsing dots and "Mira is typing…". */
@Composable
private fun TypingLine(text: String) {
    // Each dot rises and brightens in turn on a smooth wave, like most messengers.
    val clock = rememberInfiniteTransition(label = "typing")
    val phase by clock.animateFloat(0f, (2 * Math.PI).toFloat(),
        infiniteRepeatable(tween(1200, easing = LinearEasing)),
        label = "phase")
    Row(Modifier.padding(start = 6.dp, top = 8.dp).clip(CircleShape).background(Palette.incoming).padding(14.dp, 12.dp)
        .semantics { contentDescription = text }, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        repeat(3) { i ->
            val wave = maxOf(0f, kotlin.math.sin(phase - i * 0.9f))
            Box(Modifier.offset(y = (-3 * wave).dp).size(7.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.35f + 0.55f * wave)))
        }
    }
}

/** Rounded bubble; the first of a run gets a tail at its top corner on the sender's side. The tail's room is always kept. */
private class BubbleShape(private val outgoing: Boolean, private val tail: Boolean) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val t = with(density) { TAIL.toPx() }
        val r = minOf(with(density) { 16.dp.toPx() }, size.height / 2)
        val left = if (outgoing) 0f else t
        val right = if (outgoing) size.width - t else size.width
        val body = Path().apply { addRoundRect(RoundRect(left, 0f, right, size.height, CornerRadius(r))) }
        if (!tail) return Outline.Generic(body)
        val edge = if (outgoing) right else left
        val dir = if (outgoing) 1f else -1f
        val drop = with(density) { 10.dp.toPx() }
        val point = Path().apply {
            moveTo(edge - dir * r, 0f)
            lineTo(edge + dir * t, 0f)
            quadraticTo(edge + dir * t * 0.2f, drop * 0.2f, edge, drop)
            lineTo(edge, r)
            close()
        }
        return Outline.Generic(Path().apply { op(body, point, PathOperation.Union) })
    }

    companion object { val TAIL = 6.dp }
}

/** Sent (one tick), delivered (two), read (two, blue); a warning when unconfirmed. */
@Composable
private fun Ticks(m: ChatMessage) {
    when {
        m.settled && !m.delivered -> Icon(painterResource(R.drawable.ic_error), "Unconfirmed", Modifier.size(14.dp), tint = Color(0xFFFFA94D))
        else -> Icon(painterResource(if (m.delivered) R.drawable.ic_done_all else R.drawable.ic_check), m.status,
            Modifier.size(15.dp), tint = if (m.allRead) Palette.readBlue else Color.White.copy(alpha = 0.55f))
    }
}

@Composable
private fun Bubble(node: Node, m: ChatMessage, first: Boolean, showSender: Boolean) {
    val context = LocalContext.current
    val time = remember(m.time) { DateFormat.getTimeFormat(context).format(Date(m.time)) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (m.outgoing) Alignment.End else Alignment.Start) {
        if (showSender && !m.outgoing) Text(m.senderName, Modifier.padding(start = BubbleShape.TAIL + 10.dp, bottom = 2.dp),
            color = Palette.color(m.senderColor), fontSize = 12.sp, fontWeight = FontWeight.Medium)
        Box(Modifier.widthIn(max = 300.dp).clip(BubbleShape(m.outgoing, first)).background(if (m.outgoing) Palette.outgoing else Palette.incoming)
            .padding(start = 10.dp + if (m.outgoing) 0.dp else BubbleShape.TAIL, end = 10.dp + if (m.outgoing) BubbleShape.TAIL else 0.dp,
                top = 7.dp, bottom = 7.dp)) {
            // An invisible copy of the time (and ticks) at the end keeps room for the real one at the bottom right.
            Text(buildAnnotatedString {
                append(m.body)
                withStyle(SpanStyle(color = Color.Transparent, fontSize = 11.sp)) { append("  $time" + if (m.outgoing) "  ✓✓" else "") }
            }, fontSize = 16.sp)
            Row(Modifier.align(Alignment.BottomEnd).padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(time, color = Color.White.copy(alpha = 0.55f), fontSize = 11.sp)
                if (m.outgoing) { Spacer(Modifier.size(3.dp)); Ticks(m) }
            }
        }
        if (m.outgoing && m.settled && !m.delivered) Row(verticalAlignment = Alignment.CenterVertically) {
            m.status?.let { Text(it, color = Color.Gray, fontSize = 11.sp) }
            if (node.retryTargets(m).isNotEmpty()) TextButton({ node.retry(m) }) { Text("Retry", fontSize = 12.sp) }
        }
    }
}

/** An image from a content URI, decoded off the main thread at most `maxPx` on its long side (ImageDecoder: HEIC, rotation). */
@Composable
private fun UriImage(uri: Uri, maxPx: Int, modifier: Modifier = Modifier, contentScale: ContentScale = ContentScale.Fit) {
    val context = LocalContext.current
    val image by produceState<ImageBitmap?>(null, uri, maxPx) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                    val long = maxOf(info.size.width, info.size.height)
                    if (long > maxPx) decoder.setTargetSize(info.size.width * maxPx / long, info.size.height * maxPx / long)
                }.asImageBitmap()
            }.onFailure { Log.i(TAG, "preview failed: $it") }.getOrNull()
        }
    }
    image?.let { Image(it, null, modifier, contentScale = contentScale) }
}

/** Full-screen image, pinch to zoom, drag to pan. */
@Composable
private fun ImageViewer(uri: Uri, name: String, close: () -> Unit) {
    val context = LocalContext.current
    Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
        var scale by remember { mutableFloatStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }
        Box(Modifier.fillMaxSize().background(Color.Black)
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 6f)
                    offset = if (scale == 1f) Offset.Zero else offset + pan
                }
            }) {
            UriImage(uri, 2560, Modifier.fillMaxSize().graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y))
            Row(Modifier.safeDrawingPadding().padding(8.dp).align(Alignment.TopEnd), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Round(R.drawable.ic_open, "Open with", Color.Black.copy(alpha = 0.5f)) { FileActions.open(context, uri, name, choose = true) }
                Round(R.drawable.ic_share, "Share", Color.Black.copy(alpha = 0.5f)) { FileActions.share(context, uri, name) }
                Round(R.drawable.ic_close, "Close", Color.Black.copy(alpha = 0.5f), onClick = close)
            }
        }
    }
}

/** "1m 05s"-style time left from a smoothed speed, like the Mac's card. */
private fun left(ms: Double): String {
    val s = (ms / 1000).toLong()
    return when {
        s >= 3600 -> "${s / 3600}h ${s / 60 % 60}m"
        s >= 60 -> "${s / 60}m ${s % 60}s"
        else -> "${s}s"
    }
}

/** An offer in the chat, like the Mac's compact transfer card: picture or names, size, then Accept/Decline, progress or the outcome. */
@Composable
private fun TransferCard(node: Node, t: FileTransfer, view: (FileTransfer) -> Unit) {
    val context = LocalContext.current
    val names = t.offer.names
    // Smoothed bytes per second while it runs, for speed and time left.
    var rate by remember { mutableDoubleStateOf(0.0) }
    LaunchedEffect(t.active) {
        var last = t.done
        var at = SystemClock.elapsedRealtime()
        rate = 0.0
        while (t.active) {
            kotlinx.coroutines.delay(1000)
            val nowAt = SystemClock.elapsedRealtime()
            val sample = (t.done - last) * 1000.0 / maxOf(1, nowAt - at)
            rate = if (rate == 0.0) sample else rate * 0.7 + sample * 0.3
            last = t.done; at = nowAt
        }
    }
    var menu by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val file = t.file
    val name = names.singleOrNull() ?: "${names.size} items"
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (t.outgoing) Alignment.End else Alignment.Start) {
    Box {
    Column(Modifier.padding(horizontal = BubbleShape.TAIL).widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp))
        .combinedClickable(onClickLabel = "Open", onLongClickLabel = "More", onLongClick = { menu = true }) {
            when { t.image != null -> view(t); file != null -> FileActions.open(context, file, name); else -> menu = true }
        }
        .background(if (t.outgoing) Palette.outgoing else Palette.incoming).padding(10.dp, 8.dp)) {
        t.image?.let { uri ->
            UriImage(uri, 720, Modifier.padding(bottom = 6.dp).widthIn(max = 280.dp).heightIn(max = 240.dp).clip(RoundedCornerShape(10.dp)))
        }
        Text(names.take(2).joinToString(", ") + if (names.size > 2) " and ${names.size - 2} more" else "", fontWeight = FontWeight.SemiBold, maxLines = 2)
        val size = Formatter.formatShortFileSize(context, t.offer.totalBytes)
        val status = t.status
        when {
            status == null -> {
                Text(size, color = Color.Gray, fontSize = 13.sp)
                Row(Modifier.align(Alignment.End)) {
                    TextButton({ node.decline(t) }) { Text("Decline") }
                    TextButton({ node.accept(t) }) { Text("Accept") }
                }
            }
            t.active || t.paused -> {
                LinearProgressIndicator({ if (t.offer.totalBytes > 0) t.done.toFloat() / t.offer.totalBytes else 0f },
                    Modifier.fillMaxWidth().padding(vertical = 6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${Formatter.formatShortFileSize(context, t.done)} of $size", Modifier.weight(1f), color = Color.Gray, fontSize = 12.sp)
                    if (t.active && rate > 0) {
                        Text("%.0f Mbps".format(rate * 8 / 1_000_000), color = Color.Gray, fontSize = 12.sp)
                        Icon(painterResource(R.drawable.ic_schedule), "Time left", Modifier.padding(start = 8.dp, end = 3.dp).size(13.dp), tint = Color.Gray)
                        Text(left((t.offer.totalBytes - t.done) / rate * 1000), color = Color.Gray, fontSize = 12.sp)
                    }
                }
                if (t.paused) Text(status, color = Color.Gray, fontSize = 12.sp)
                Row(Modifier.align(Alignment.End)) {
                    // Like the Mac's paused card: Discard and Resume (only while they're online).
                    if (t.paused) TextButton({ node.resume(t) }, enabled = t.peerId in node.peers) { Text("Resume") }
                    TextButton({ node.cancel(t) }) { Text(if (t.paused) "Discard" else "Cancel") }
                }
            }
            else -> Text("$size · $status", color = Color.Gray, fontSize = 13.sp)
        }
    }
    DropdownMenu(menu, { menu = false }) {
        @Composable fun item(text: String, icon: Int, action: () -> Unit) = DropdownMenuItem(text = { Text(text) },
            leadingIcon = { Icon(painterResource(icon), null, Modifier.size(20.dp)) }, onClick = { menu = false; action() })
        if (file != null) {
            item("Open with…", R.drawable.ic_open) { FileActions.open(context, file, name, choose = true) }
            item("Share", R.drawable.ic_share) { FileActions.share(context, file, name) }
            if (!t.outgoing) item("Delete", R.drawable.ic_delete) { deleting = true }
        }
        item("Details", R.drawable.ic_info) { details = true }
    }
    }
    }
    if (details) AlertDialog(
        onDismissRequest = { details = false },
        title = { Text(name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                @Composable fun line(label: String, value: String) = Row {
                    Text(label, Modifier.widthIn(min = 72.dp), color = Color.Gray); Text(value)
                }
                line("Size", Formatter.formatFileSize(context, t.offer.totalBytes))
                if (file != null) line("Type", FileActions.mime(context, file, name))
                else line("Items", "${t.offer.itemCount}")
                line(if (t.outgoing) "To" else "From", t.peerName)
                line(if (t.outgoing) "Sent" else "Received", android.text.format.DateFormat.getMediumDateFormat(context).format(t.time) +
                    " " + android.text.format.DateFormat.getTimeFormat(context).format(t.time))
                t.status?.let { line("Status", it) }
            }
        },
        confirmButton = { TextButton({ details = false }) { Text("Done") } },
    )
    if (deleting && file != null) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Delete $name?") },
        text = { Text("It’s removed from this phone. ${t.peerName} keeps their copy.") },
        confirmButton = {
            TextButton({
                deleting = false
                if (FileActions.delete(context, file)) { t.file = null; t.status = "Deleted" }
                else Toast.makeText(context, "Couldn’t delete $name", Toast.LENGTH_SHORT).show()
            }) { Text("Delete", color = Palette.danger) }
        },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
    )
}
