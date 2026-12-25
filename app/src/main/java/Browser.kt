package com.example.player
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.coroutines.resume
import kotlinx.coroutines.*

/** Lives outside the composable, so it survives leaving the screen, and a running paste is not cancelled. */
object FileState {
  class Clip(val paths: List<String>, val move: Boolean)
  var selected by mutableStateOf(emptySet<String>())
  var clip by mutableStateOf<Clip?>(null)
  var busy by mutableStateOf(false)
  /** Raised after every change on disk, so the list reloads. */
  var version by mutableIntStateOf(0)
  val scope = MainScope()

  fun clearSelection(say: (String) -> Unit) { selected = emptySet(); say(tr(R.string.cleared)) }
}

private fun hasFileAccess(c: Context) =
  if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
  else c.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

private fun count(n: Int) = if (n == 1) tr(R.string.item_one) else tr(R.string.items_n, n)

/** Waits until MediaStore has seen the changed paths (at most 15 seconds). */
private suspend fun scan(c: Context, paths: List<String>) {
  if (paths.isEmpty()) return
  withTimeoutOrNull(15_000) {
    suspendCancellableCoroutine<Unit> { done ->
      var left = paths.size
      MediaScannerConnection.scanFile(c.applicationContext, paths.toTypedArray(), null) { _, _ ->
        synchronized(done) { if (--left == 0) done.resume(Unit) }
      }
    }
  }
}

/** Runs one file operation off the main thread, then rescans, reloads, and reports. */
private fun perform(c: Context, say: (String) -> Unit, work: () -> Pair<String, List<String>>) {
  if (FileState.busy) { say(tr(R.string.busy)); return }
  FileState.busy = true
  say(tr(R.string.working))
  FileState.scope.launch {
    val message = try {
      val (text, touched) = withContext(Dispatchers.IO) { work() }
      scan(c, touched)
      text
    } catch (e: Exception) { tr(R.string.op_failed) }
    FileState.busy = false; FileState.version++
    Audio.toast(message); say(message)
  }
}

private fun summary(r: FileOps.Result, done: Int): String = buildList {
  add(tr(done, count(r.done)))
  if (r.renamed > 0) add(tr(R.string.renamed_copies, r.renamed))
  if (r.intoItself > 0) add(tr(R.string.into_itself))
  if (r.failed > 0) add(tr(R.string.failed_items, count(r.failed)))
}.joinToString(". ")

@Composable fun Browser(resumes: Int, say: (String) -> Unit, play: (List<Uri>, Int) -> Unit) {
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
  val songs by produceState<List<Song>?>(null, refresh, FileState.version) {
    val found = withContext(Dispatchers.IO) { query(c) }
    // Set the folder before publishing the list, so the storage root never flashes first.
    if (!restored) {
      path = Audio.prefs.getString("lastFolder", null)?.takeIf { dir -> found.any { it.path.startsWith("$dir/") } }
      restored = true
    }
    value = found
  }

  // First use of a file action asks for access. The user taps the action again afterwards.
  var explain by remember { mutableStateOf(false) }
  var asked by remember { mutableStateOf(false) }
  val askWrite = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
    say(tr(if (it) R.string.access_allowed else R.string.access_denied))
  }
  val access = remember(resumes, refresh, FileState.version) { hasFileAccess(c) }
  LaunchedEffect(resumes) { if (asked && hasFileAccess(c)) { asked = false; say(tr(R.string.access_allowed)) } }
  fun allowed(action: () -> Unit) { if (hasFileAccess(c)) action() else explain = true }

  val all = songs ?: run { Text(tr(R.string.loading)); return }
  val here = path
  val roots = remember(all) { all.map { volume(it.path) }.distinct().sorted().ifEmpty { listOf("/storage/emulated/0") } }
  // With file access, folders that hold no audio are listed too.
  val disk by produceState(emptyList<String>(), here, access, refresh, FileState.version) {
    value = if (here == null || !access) emptyList() else withContext(Dispatchers.IO) {
      File(here).listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.map { it.path }.orEmpty()
    }
  }
  val under = remember(all, here) { if (here == null) emptyList() else all.filter { it.path.startsWith("$here/") } }
  val folders = remember(all, here, disk) {
    if (here == null) roots else (under.map { it.path.removePrefix("$here/") }.filter { '/' in it }.map { "$here/" + it.substringBefore('/') } +
      disk.filter { it.substringBeforeLast('/') == here }).distinct().sortedBy(::natural)
  }
  val files = remember(all, here) { under.filter { '/' !in it.path.removePrefix("$here/") }.sortedBy { natural(it.path) } }
  val entries = folders + files.map { it.path }

  val selected = FileState.selected
  val selecting = selected.isNotEmpty()
  val clip = FileState.clip
  // Forget selected items that no longer exist.
  LaunchedEffect(entries) { if (FileState.selected.any { it !in entries }) FileState.selected = FileState.selected.filter { it in entries }.toSet() }

  fun up() { path = here?.takeIf { it !in roots }?.substringBeforeLast('/') }
  BackHandler(selecting || here != null) { if (selecting) FileState.clearSelection(say) else up() }
  fun title(p: String) = if (p == "/storage/emulated/0") tr(R.string.internal) else p.substringAfterLast('/')
  fun toggle(p: String) {
    if (here == null || FileState.clip != null) return
    val next = if (p in FileState.selected) FileState.selected - p else FileState.selected + p
    FileState.selected = next
    say(if (next.isEmpty()) tr(R.string.cleared) else tr(R.string.selected_count, count(next.size)))
  }

  var grid by remember { mutableStateOf(Audio.prefs.getString("browserView", "list") == "grid") }
  var more by remember { mutableStateOf(false) }
  var deleting by remember { mutableStateOf(false) }
  var renaming by remember { mutableStateOf<String?>(null) }
  var creating by remember { mutableStateOf(false) }
  var properties by remember { mutableStateOf<List<String>?>(null) }
  var error by remember { mutableStateOf("") }

  Text(here?.let(::title) ?: tr(R.string.storage), Modifier.semantics { heading() })
  when {
    // Same visual order in every language: More options is rightmost.
    selecting -> CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
      Row(Modifier.fillMaxWidth()) {
        val every = selected.size == entries.size
        Btn(tr(if (every) R.string.deselect_all else R.string.select_all), Modifier.weight(1f), shown = tr(if (every) R.string.none_short else R.string.all_items)) {
          FileState.selected = if (every) emptySet() else entries.toSet()
          say(if (every) tr(R.string.cleared) else tr(R.string.selected_count, count(entries.size)))
        }
        val chosen = tr(R.string.selected_count, count(selected.size))
        Btn(chosen, Modifier.weight(1f), shown = "${selected.size}") { say(chosen) }
        Btn(tr(R.string.delete), Modifier.weight(1f)) { allowed { deleting = true } }
        Btn(tr(R.string.more), Modifier.weight(1f), shown = tr(R.string.more_short)) { more = true }
      }
    }
    clip != null -> Row(Modifier.fillMaxWidth()) {
      Btn(tr(R.string.paste), Modifier.weight(1f)) {
        allowed {
          if (here == null) say(tr(R.string.open_folder_first))
          else perform(c, say) {
            val r = FileOps.paste(clip.paths.map(::File), File(here), clip.move)
            FileState.clip = null
            summary(r, if (clip.move) R.string.moved else R.string.copied) to r.touched
          }
        }
      }
      Btn(tr(R.string.create_folder), Modifier.weight(1f)) {
        allowed { if (here == null) say(tr(R.string.open_folder_first)) else { error = ""; creating = true } }
      }
      Btn(tr(R.string.cancel), Modifier.weight(1f)) { FileState.clip = null; say(tr(R.string.clipboard_cleared)) }
    }
    else -> Row(Modifier.fillMaxWidth()) {
      val current = tr(if (grid) R.string.grid_view else R.string.list_view)
      Btn(tr(R.string.view_button, current), Modifier.weight(1f), shown = tr(R.string.view_short)) {
        grid = !grid
        Audio.prefs.edit().putString("browserView", if (grid) "grid" else "list").apply()
        say(tr(if (grid) R.string.grid_view else R.string.list_view))
      }
      Btn(tr(R.string.refresh), Modifier.weight(1f)) { refresh++ }
    }
  }
  if (here != null && !selecting) Btn(tr(R.string.parent), Modifier.fillMaxWidth()) { up() }
  if (all.isEmpty() && here == null) Text(tr(R.string.no_audio))

  @Composable fun entry(p: String, folder: Boolean, open: () -> Unit) {
    val name = title(p)
    val marked = p in selected
    val label = if (selecting) tr(if (marked) R.string.is_selected else R.string.not_selected, name) else name
    val shown = (if (marked) "✓ " else "") + (if (folder) "📁 " else "") + name
    Btn(label, Modifier.fillMaxWidth(), shown = shown, once = true, hold = if (here == null) null else ({ toggle(p) })) {
      if (FileState.selected.isNotEmpty()) toggle(p) else open()
    }
  }
  @Composable fun folder(f: String) = entry(f, true) { path = f }
  @Composable fun song(i: Int, s: Song) = entry(s.path, false) {
    Audio.prefs.edit().putString("lastFolder", here).apply(); play(files.map { it.uri }, i)
  }
  key(here, grid) {
    if (grid) LazyVerticalGrid(GridCells.Adaptive(120.dp)) {
      gridItems(folders, key = { it }) { folder(it) }
      gridItems(files.indices.toList(), key = { files[it].path }) { song(it, files[it]) }
    } else LazyColumn {
      items(folders, key = { it }) { folder(it) }
      itemsIndexed(files, key = { _, s -> s.path }) { i, s -> song(i, s) }
    }
  }

  if (explain) AlertDialog(onDismissRequest = { explain = false }, title = { Text(tr(R.string.access_title)) },
    text = { Text(tr(R.string.access_text)) },
    confirmButton = { Btn(tr(R.string.allow)) {
      explain = false
      if (Build.VERSION.SDK_INT >= 30) {
        asked = true
        runCatching { c.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${c.packageName}"))) }
          .onFailure { runCatching { c.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } }
      } else askWrite.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    } },
    dismissButton = { Btn(tr(R.string.cancel)) { explain = false } })

  if (more) Choices(tr(R.string.more), { more = false }) {
    fun toClipboard(move: Boolean) = allowed {
      FileState.clip = FileState.Clip(FileState.selected.toList(), move)
      FileState.selected = emptySet()
      say(tr(if (move) R.string.cut_done else R.string.copy_done))
    }
    Btn(tr(R.string.copy), Modifier.fillMaxWidth()) { more = false; toClipboard(false) }
    Btn(tr(R.string.cut), Modifier.fillMaxWidth()) { more = false; toClipboard(true) }
    val one = selected.size == 1
    Btn(tr(if (one) R.string.rename else R.string.rename_unavailable), Modifier.fillMaxWidth()) {
      if (one) { more = false; allowed { error = ""; renaming = selected.first() } } else say(tr(R.string.rename_unavailable))
    }
    Btn(tr(R.string.properties), Modifier.fillMaxWidth()) { more = false; properties = selected.toList() }
  }

  if (deleting) AlertDialog(onDismissRequest = { deleting = false }, title = { Text(tr(R.string.delete)) },
    text = { Text(tr(R.string.delete_confirm, count(selected.size)) + if (selected.any { it in folders }) " " + tr(R.string.delete_folders) else "") },
    confirmButton = { Btn(tr(R.string.delete)) {
      deleting = false
      val items = FileState.selected.map(::File)
      FileState.selected = emptySet()
      perform(c, say) { val r = FileOps.delete(items); summary(r, R.string.deleted_items) to r.touched }
    } },
    dismissButton = { Btn(tr(R.string.cancel)) { deleting = false } })

  renaming?.let { old ->
    NameDialog(tr(R.string.rename), File(old).name, { renaming = null }, error, onValueChange = { error = "" }) { name ->
      if (!FileOps.validName(name)) error = tr(R.string.bad_name)
      else FileState.scope.launch {
        val r = withContext(Dispatchers.IO) { FileOps.rename(File(old), name) }
        if (r == null) { error = tr(R.string.rename_failed); say(error) }
        else {
          renaming = null; FileState.selected = emptySet()
          perform(c, say) { tr(R.string.renamed, name) to r.touched }
        }
      }
    }
  }

  if (creating && here != null) NameDialog(tr(R.string.create_folder), "", { creating = false }, error, onValueChange = { error = "" }) { name ->
    val target = File(here, name)
    if (!FileOps.validName(name)) error = tr(R.string.bad_name)
    else if (target.exists()) { error = tr(R.string.exists, name); say(error) }
    else if (target.mkdir()) { creating = false; perform(c, say) { tr(R.string.folder_created) to listOf(target.path) } }
    else { error = tr(R.string.op_failed); say(error) }
  }

  properties?.let { chosen -> Properties(chosen) { properties = null } }
}

@Composable private fun Properties(paths: List<String>, close: () -> Unit) {
  val lines by produceState(listOf(tr(R.string.loading)), paths) {
    value = withContext(Dispatchers.IO) {
      val items = paths.map(::File)
      val first = items.first()
      if (items.size == 1 && first.isFile) listOf(
        tr(R.string.prop_name, first.name),
        tr(R.string.prop_path, first.path),
        tr(R.string.prop_size, FileOps.size(first.length())),
        tr(R.string.prop_format, first.extension.uppercase().ifEmpty { tr(R.string.unknown) }),
        tr(R.string.prop_modified, DateFormat.getDateTimeInstance().format(Date(first.lastModified()))))
      else {
        val t = FileOps.totals(items)
        listOf(
          tr(R.string.prop_contents, t.files, t.folders),
          tr(R.string.prop_size, FileOps.size(t.bytes)),
          tr(R.string.prop_path, first.parent.orEmpty()))
      }
    }
  }
  Choices(tr(R.string.properties), close) { lines.forEach { Text(it, Modifier.padding(vertical = 4.dp)) } }
}
