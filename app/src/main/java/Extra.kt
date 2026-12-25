package com.example.player
import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import kotlinx.coroutines.*
import org.json.*

fun json(key: String) = runCatching { JSONObject(Audio.prefs.getString(key, "{}")!!) }.getOrElse { JSONObject() }
fun store(key: String, o: JSONObject) = Audio.prefs.edit().putString(key, o.toString()).apply()
fun JSONObject.sortedNames() = keys().asSequence().toList().sorted()
fun playlist(name: String): List<Uri> = json("lists").optJSONArray(name)?.let { a -> List(a.length()) { Uri.parse(a.optString(it)) } } ?: emptyList()

private class Song(val uri: Uri, val path: String)
private fun natural(s: String) = s.lowercase().replace(Regex("\\d+")) { val t = it.value.trimStart('0'); t.length.toString().padStart(6, '0') + t }
private fun volume(path: String) = path.split('/').let { it.take(if (it.getOrNull(2) == "emulated") 4 else 3).joinToString("/") }
private fun query(c: Context): List<Song> {
  val base = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
  val list = mutableListOf<Song>()
  val new = Build.VERSION.SDK_INT >= 29
  val cols = if (new) arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.RELATIVE_PATH, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.VOLUME_NAME)
    else arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DATA)
  runCatching { c.contentResolver.query(base, cols, null, null, null)?.use {
    while (it.moveToNext()) {
      var volume = base
      val path = if (!new) it.getString(1) else it.getString(2)?.let { name ->
        val v = it.getString(3) ?: MediaStore.VOLUME_EXTERNAL_PRIMARY
        volume = MediaStore.Audio.Media.getContentUri(v)
        val rel = it.getString(1).orEmpty().let { r -> if (r.isEmpty() || r.endsWith('/')) r else "$r/" }
        (if (v == MediaStore.VOLUME_EXTERNAL_PRIMARY) "/storage/emulated/0/" else "/storage/${v.uppercase()}/") + rel + name
      }
      if (path != null) list += Song(ContentUris.withAppendedId(volume, it.getLong(0)), path)
    }
  } }
  return list.distinctBy { it.uri }
}

fun audioPermission() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE

class Folder(val path: String, val uris: List<Uri>, val index: Int)

/** The folder holding an outside Uri, or null when it cannot be identified for certain. */
fun folderOf(c: Context, uri: Uri): Folder? {
  if (c.checkSelfPermission(audioPermission()) != PackageManager.PERMISSION_GRANTED) return null
  val songs = query(c)
  val hit = find(c, songs, uri) ?: return null
  val dir = hit.path.substringBeforeLast('/')
  val files = songs.filter { it.path.substringBeforeLast('/') == dir }.sortedBy { natural(it.path) }
  return Folder(dir, files.map { it.uri }, files.indexOf(hit))
}

private fun find(c: Context, songs: List<Song>, uri: Uri): Song? {
  if (uri.authority == MediaStore.AUTHORITY) {
    val id = uri.lastPathSegment?.toLongOrNull()
    return songs.singleOrNull { it.uri.lastPathSegment?.toLongOrNull() == id }
  }
  // Some providers carry the real path inside the Uri.
  val last = uri.lastPathSegment.orEmpty()
  val path = uri.path.orEmpty()
  val real = when {
    uri.scheme == "file" -> File(path).canonicalPath
    uri.authority == "com.android.externalstorage.documents" && ':' in last ->
      last.substringBefore(':').let { if (it == "primary") "/storage/emulated/0" else "/storage/$it" } + "/" + last.substringAfter(':')
    "/storage/" in path -> path.substring(path.indexOf("/storage/"))
    else -> null
  }
  songs.firstOrNull { it.path == real }?.let { return it }
  if (uri.scheme == "file") return null
  // Otherwise match by file name, and by size so that a same-named file is not mistaken for it.
  var name = last.substringAfterLast('/')
  var size = -1L
  runCatching { c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
    if (it.moveToFirst()) {
      it.getString(0)?.let { n -> name = n }
      if (!it.isNull(1)) size = it.getLong(1)
    }
  } }
  val named = songs.filter { it.path.substringAfterLast('/') == name }
  if (size < 0) return named.singleOrNull()
  return named.singleOrNull { s -> runCatching { c.contentResolver.openAssetFileDescriptor(s.uri, "r")?.use { it.length } }.getOrNull() == size }
}

@Composable fun Browser(play: (List<Uri>, Int) -> Unit) {
  val c = LocalContext.current
  val perm = audioPermission()
  var ok by remember { mutableStateOf(c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) }
  val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok = it }
  LaunchedEffect(Unit) { if (!ok) ask.launch(perm) }
  if (!ok) {
    Btn(tr(R.string.allow_audio)) { ask.launch(perm) }
    // Android 11 stops showing the prompt after two refusals.
    Btn(tr(R.string.app_settings)) { c.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${c.packageName}"))) }
    return
  }
  var refresh by remember { mutableIntStateOf(0) }
  var path by remember { mutableStateOf<String?>(null) }
  var restored by remember { mutableStateOf(false) }
  val songs by produceState<List<Song>?>(null, refresh) {
    val found = withContext(Dispatchers.IO) { query(c) }
    // Set the folder before publishing the list, so the storage root never flashes first.
    if (!restored) {
      path = Audio.prefs.getString("lastFolder", null)?.takeIf { dir -> found.any { it.path.startsWith("$dir/") } }
      restored = true
    }
    value = found
  }
  val all = songs ?: run { Text(tr(R.string.loading)); return }
  val here = path
  val roots = remember(all) { all.map { volume(it.path) }.distinct().sorted() }
  fun up() { path = here?.takeIf { it !in roots }?.substringBeforeLast('/') }
  BackHandler(here != null) { up() }
  val under = remember(all, here) { if (here == null) emptyList() else all.filter { it.path.startsWith("$here/") } }
  val folders = remember(all, here) {
    if (here == null) roots else under.map { it.path.removePrefix("$here/") }.filter { '/' in it }.map { "$here/" + it.substringBefore('/') }.distinct().sortedBy(::natural)
  }
  val files = remember(all, here) { under.filter { '/' !in it.path.removePrefix("$here/") }.sortedBy { natural(it.path) } }
  fun title(p: String) = if (p == "/storage/emulated/0") tr(R.string.internal) else p.substringAfterLast('/')
  Text(here?.let(::title) ?: tr(R.string.storage), Modifier.semantics { heading() })
  if (here != null) Btn(tr(R.string.parent), Modifier.fillMaxWidth()) { up() }
  Btn(tr(R.string.refresh)) { refresh++ }
  if (all.isEmpty()) Text(tr(R.string.no_audio))
  key(here) {
    LazyColumn {
      items(folders, key = { it }) { f -> Btn(title(f), Modifier.fillMaxWidth(), shown = "📁 ${title(f)}") { path = f } }
      itemsIndexed(files, key = { _, s -> s.uri.toString() }) { i, s -> Btn(title(s.path), Modifier.fillMaxWidth()) { Audio.prefs.edit().putString("lastFolder", here).apply(); play(files.map { it.uri }, i) } }
    }
  }
}

@Composable fun Choices(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
  AlertDialog(onDismissRequest = close, title = { Text(title) }, confirmButton = { Btn(tr(R.string.close), onClick = close) },
    text = { Column(Modifier.verticalScroll(rememberScrollState()), content = content) })

@Composable fun NewName(button: String, onNameChange: () -> Unit = {}, done: (String) -> Unit) {
  var name by remember { mutableStateOf("") }
  OutlinedTextField(name, { if (it != name) onNameChange(); name = it }, label = { Text(tr(R.string.new_name)) }, singleLine = true)
  Btn(button) { if (name.isNotBlank()) done(name.trim()) }
}

/** A text field with OK and Cancel. A blank name is not accepted. */
@Composable fun NameDialog(title: String, initial: String, cancel: () -> Unit, error: String = "", onValueChange: () -> Unit = {}, done: (String) -> Unit) {
  var name by remember { mutableStateOf(initial) }
  AlertDialog(onDismissRequest = cancel, title = { Text(title) },
    text = { Column {
      OutlinedTextField(name, { name = it; onValueChange() }, label = { Text(tr(R.string.name)) }, singleLine = true)
      if (error.isNotEmpty()) Text(error, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    } },
    confirmButton = { Btn(tr(R.string.ok)) { if (name.isNotBlank()) done(name.trim()) } },
    dismissButton = { Btn(tr(R.string.cancel)) { cancel() } })
}

/** Playlist rows. A long press marks one and shows Rename and Delete above the list. */
@Composable fun ColumnScope.PlaylistManager(marked: String?, mark: (String?) -> Unit, say: (String) -> Unit, play: (List<Uri>) -> Unit) {
  var version by remember { mutableIntStateOf(0) }
  var renaming by remember { mutableStateOf<String?>(null) }
  var error by remember { mutableStateOf("") }
  val names = remember(version) { json("lists").sortedNames() }
  if (marked != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
    Btn(tr(R.string.rename)) { error = ""; renaming = marked }
    Btn(tr(R.string.delete)) {
      store("lists", json("lists").apply { remove(marked) })
      if (Audio.prefs.getString("list", null) == marked) Audio.prefs.edit().remove("list").apply()
      version++; mark(null); say(tr(R.string.deleted, marked))
    }
  }
  if (names.isEmpty()) Text(tr(R.string.no_playlists), Modifier.fillMaxWidth().padding(24.dp))
  else LazyColumn(Modifier.weight(1f)) {
    items(names, key = { it }) { n ->
      Btn(if (n == marked) tr(R.string.item_selected, n) else n, Modifier.fillMaxWidth(), once = true,
        hold = { mark(if (n == marked) null else n); say(if (n == marked) tr(R.string.cleared) else tr(R.string.marked, n)) }) {
        val u = playlist(n)
        if (u.isEmpty()) say(tr(R.string.empty)) else play(u)
      }
    }
  }
  renaming?.let { old ->
    NameDialog(tr(R.string.rename_title), old, { renaming = null }, error, onValueChange = { error = "" }) { new ->
      val o = json("lists")
      if (new != old && o.has(new)) error = tr(R.string.exists, new)
      else {
        if (new != old) { o.put(new, o.remove(old)); store("lists", o) }
        if (Audio.prefs.getString("list", null) == old) Audio.prefs.edit().putString("list", new).apply()
        renaming = null; version++; mark(null); say(tr(R.string.renamed, new))
      }
    }
  }
}

/** Adds the current track, makes this the target playlist, and returns what to announce. */
fun addCurrent(name: String): String {
  val uri = Audio.player.currentMediaItem?.localConfiguration?.uri?.toString() ?: return tr(R.string.no_track)
  val o = json("lists"); val a = o.optJSONArray(name) ?: JSONArray()
  val there = (0 until a.length()).any { a.optString(it) == uri }
  if (!there) a.put(uri)
  store("lists", o.put(name, a)); Audio.prefs.edit().putString("list", name).apply()
  val message = if (there) tr(R.string.already_in, name) else tr(R.string.added_to, name)
  Audio.toast(message)
  return message
}

@Composable fun PlaylistControl(say: (String) -> Unit) {
  var auto by remember { mutableStateOf(Audio.prefs.getBoolean("autoAddPlaylist", false)) }
  val names = listOf(tr(R.string.auto_add), tr(R.string.ask_add))
  Column {
    Text(tr(R.string.playlist_control), Modifier.semantics { heading() })
    names.forEachIndexed { i, name ->
      Btn(if (auto == (i == 0)) tr(R.string.item_selected, name) else name, Modifier.fillMaxWidth()) {
        auto = i == 0; Audio.prefs.edit().putBoolean("autoAddPlaylist", auto).apply(); say(tr(R.string.selected_say, name))
      }
    }
  }
}

@Composable fun PlaylistDialog(adding: Boolean, say: (String) -> Unit, close: () -> Unit) {
  val target = Audio.prefs.getString("list", null)
  var creating by remember { mutableStateOf(false) }
  fun pick(n: String) {
    if (adding) say(addCurrent(n))
    else {
      val o = json("lists"); val existed = o.has(n)
      if (!existed) store("lists", o.put(n, JSONArray()))
      Audio.prefs.edit().putString("list", n).apply()
      say(if (existed) tr(R.string.selected_say, n) else tr(R.string.created, n))
    }
    close()
  }
  if (creating) NameDialog(tr(R.string.create_new), "", { creating = false }) { pick(it) }
  else Choices(if (adding) tr(R.string.add_to_playlist) else tr(R.string.choose_playlist), close) {
    if (json("lists").sortedNames().isEmpty()) Text(tr(R.string.no_playlists_short), Modifier.fillMaxWidth().padding(16.dp))
    json("lists").sortedNames().sortedBy { it != target }.forEach { n -> Btn(if (n == target) tr(R.string.item_selected, n) else n, Modifier.fillMaxWidth()) { pick(n) } }
    Btn(tr(R.string.create_new), Modifier.fillMaxWidth()) { creating = true }
  }
}

@Composable fun PresetDialog(saving: Boolean, apply: (FloatArray) -> Unit, say: (String) -> Unit, close: () -> Unit) {
  var version by remember { mutableIntStateOf(0) }
  var replace by remember { mutableStateOf("") }
  val saved = remember(version) { json("presets") }
  Choices(if (saving) tr(R.string.save_preset) else tr(R.string.presets), close) {
    if (saving) NewName(tr(R.string.save_preset), onNameChange = { replace = "" }) { n ->
      if (json("presets").has(n) && replace != n) replace = n
      else { store("presets", json("presets").put(n, JSONArray(Audio.dsp.gains.map { it.toDouble() }))); say(tr(R.string.saved, n)); close() }
    }
    if (saving && replace.isNotEmpty()) Text(tr(R.string.replace_hint, replace), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (!saving) {
      val built = listOf(tr(R.string.flat) to FloatArray(12),
        tr(R.string.bass_boost) to floatArrayOf(6f,5f,4f,2f,0f,0f,0f,0f,0f,0f,0f,0f),
        tr(R.string.treble_boost) to floatArrayOf(0f,0f,0f,0f,0f,0f,0f,2f,3f,4f,5f,5f),
        tr(R.string.vocal) to floatArrayOf(-3f,-2f,-1f,0f,2f,3f,4f,3f,1f,0f,-1f,-2f))
      built.forEach { (n, g) -> Btn(n) { apply(g); say(tr(R.string.loaded, n)); close() } }
      saved.sortedNames().forEach { n ->
        Btn(n) { val a = saved.optJSONArray(n)
          if (a?.length() == 12) { apply(FloatArray(12) { a.optDouble(it, 0.0).toFloat() }); say(tr(R.string.loaded, n)) } else say(tr(R.string.damaged, n))
          close() }
        Btn(tr(R.string.delete_named, n)) { store("presets", json("presets").apply { remove(n) }); version++; say(tr(R.string.deleted, n)) }
      }
    }
  }
}

@Composable fun CallSettings(resumes: Int, say: (String) -> Unit) {
  val c = LocalContext.current
  fun granted(p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
  var chosen by remember { mutableIntStateOf(Audio.prefs.getInt("callAction", Calls.PAUSE_RESUME)) }
  var pending by remember { mutableStateOf<Int?>(null) }
  var allowed by remember { mutableStateOf(granted(Manifest.permission.READ_PHONE_STATE)) }
  LaunchedEffect(resumes) { allowed = granted(Manifest.permission.READ_PHONE_STATE) }
  val names = listOf(tr(R.string.call_pause_resume), tr(R.string.call_pause), tr(R.string.call_duck), tr(R.string.call_reject))
  fun choose(i: Int) { chosen = i; Audio.prefs.edit().putInt("callAction", i).apply(); say(tr(R.string.selected_say, names[i])) }
  val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
    allowed = granted(Manifest.permission.READ_PHONE_STATE)
    if (allowed) Calls.register(c)
    val i = pending; pending = null
    if (i == Calls.REJECT && !(allowed && granted(Manifest.permission.ANSWER_PHONE_CALLS)))
      say(tr(R.string.reject_denied))
    else {
      if (i != null) choose(i)
      if (!allowed) say(tr(R.string.phone_denied)) else if (i == null) say(tr(R.string.phone_allowed))
    }
  }
  LaunchedEffect(Unit) { if (!allowed) ask.launch(arrayOf(Manifest.permission.READ_PHONE_STATE)) }
  Column(Modifier.verticalScroll(rememberScrollState())) {
    Text(tr(R.string.call_heading), Modifier.semantics { heading() })
    names.forEachIndexed { i, name ->
      Btn(if (i == chosen) tr(R.string.item_selected, name) else name, Modifier.fillMaxWidth()) {
        if (i == Calls.REJECT && Build.VERSION.SDK_INT < 28) say(tr(R.string.reject_android))
        else {
          val needed = listOfNotNull(Manifest.permission.READ_PHONE_STATE, Manifest.permission.ANSWER_PHONE_CALLS.takeIf { i == Calls.REJECT })
          if (needed.all(::granted)) { Calls.register(c); choose(i) } else { pending = i; ask.launch(needed.toTypedArray()) }
        }
      }
    }
    Text(tr(R.string.reject_note))
    if (!allowed) {
      Text(tr(R.string.phone_missing))
      Btn(tr(R.string.allow_phone), Modifier.fillMaxWidth()) { ask.launch(arrayOf(Manifest.permission.READ_PHONE_STATE)) }
      Btn(tr(R.string.app_settings), Modifier.fillMaxWidth()) { c.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${c.packageName}"))) }
    }
  }
}

@Composable fun SleepTimer(say: (String) -> Unit) {
  var custom by remember { mutableIntStateOf(Audio.prefs.getInt("sleepCustom", 20)) }
  var action by remember { mutableIntStateOf(Audio.prefs.getInt("sleepAction", Sleep.PAUSE)) }
  val actions = listOf(tr(R.string.sleep_pause), tr(R.string.sleep_after), tr(R.string.sleep_close))
  fun minutes(n: Int) = if (n == 1) tr(R.string.minute_one) else tr(R.string.minutes_n, n)
  fun start(n: Int) { Sleep.start(n); say(tr(R.string.sleep_set, minutes(n))) }
  fun change(by: Int) { custom = (custom + by).coerceIn(5, 720); Audio.prefs.edit().putInt("sleepCustom", custom).apply(); say(minutes(custom)) }
  Column(Modifier.verticalScroll(rememberScrollState())) {
    Text(tr(R.string.sleep_title), Modifier.semantics { heading() })
    if (Sleep.active) {
      // No live region. Whole minutes, so a focused node does not change every second.
      Text(if (Sleep.waiting) tr(R.string.stopping) else tr(R.string.left, minutes(Sleep.left)))
      Btn(tr(R.string.cancel_timer), Modifier.fillMaxWidth()) { Sleep.cancel(); say(tr(R.string.cancelled)) }
    }
    Text(tr(R.string.duration), Modifier.semantics { heading() })
    listOf(0, 15, 30, 45, 60, 90).forEach { n ->
      val name = if (n == 0) tr(R.string.off) else tr(R.string.min_n, n)
      Btn(if (Sleep.chosen == n) tr(R.string.item_selected, name) else name, Modifier.fillMaxWidth()) {
        if (n == 0) { Sleep.cancel(); say(tr(R.string.sleep_off)) } else start(n)
      }
    }
    Row {
      Btn(tr(R.string.minus5), Modifier.weight(1f), shown = tr(R.string.minus5_short)) { change(-5) }
      Btn(tr(R.string.plus5), Modifier.weight(1f), shown = tr(R.string.plus5_short)) { change(5) }
    }
    Btn(tr(R.string.start_custom, minutes(custom)), Modifier.fillMaxWidth(), shown = tr(R.string.start_short, custom)) { start(custom) }
    Text(tr(R.string.timer_action), Modifier.semantics { heading() })
    actions.forEachIndexed { i, name ->
      Btn(if (i == action) tr(R.string.item_selected, name) else name, Modifier.fillMaxWidth()) {
        action = i; Audio.prefs.edit().putInt("sleepAction", i).apply(); Sleep.actionChanged(); say(tr(R.string.selected_say, name))
      }
    }
  }
}
