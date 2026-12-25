package com.example.player
import java.io.File
import java.io.IOException

/** Plain java.io file operations. No Android code, so they can be tested alone. Call off the main thread. */
object FileOps {
  /** done: items completed. touched: every file path that appeared or vanished, for the media scanner. */
  class Result(var done: Int = 0, var renamed: Int = 0, var failed: Int = 0, var intoItself: Int = 0, val touched: MutableList<String> = mutableListOf())
  class Totals(var files: Int = 0, var folders: Int = 0, var bytes: Long = 0)

  fun validName(n: String) = n.isNotBlank() && n != "." && n != ".." && n.none { it in "/\\:*?\"<>|" || it < ' ' }

  private fun filesUnder(f: File): List<String> = if (f.isDirectory) f.listFiles().orEmpty().flatMap { filesUnder(it) } else listOf(f.path)

  fun isInside(child: File, parent: File): Boolean {
    val c = child.canonicalPath; val p = parent.canonicalPath
    return c.equals(p, true) || c.startsWith("$p/", true) // shared storage ignores case
  }

  /** "Song.mp3", "Song (2).mp3", ... */
  fun freeName(dir: File, name: String, folder: Boolean): File {
    var target = File(dir, name)
    val dot = if (folder) -1 else name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var i = 2
    while (target.exists()) target = File(dir, "$stem (${i++})$ext")
    return target
  }

  private fun copyTree(from: File, to: File) {
    if (from.isDirectory) {
      // An unreadable folder must fail the copy, or a move would delete what was never copied.
      val children = from.listFiles() ?: throw IOException("Cannot read ${from.path}")
      if (!to.mkdir()) throw IOException("Cannot create ${to.path}")
      children.forEach { copyTree(it, File(to, it.name)) }
    } else {
      from.copyTo(to, overwrite = false)
      if (to.length() != from.length()) throw IOException("Incomplete copy of ${from.path}")
    }
    to.setLastModified(from.lastModified())
  }

  /** Copies or moves into dir. Never overwrites: a name that is taken gets a number. */
  fun paste(sources: List<File>, dir: File, move: Boolean): Result {
    val r = Result()
    for (source in sources) {
      if (!source.exists() || !dir.isDirectory) { r.failed++; continue }
      if (source.isDirectory && isInside(dir, source)) { r.intoItself++; continue }
      if (move && source.parentFile?.canonicalPath == dir.canonicalPath) continue // already here
      val target = freeName(dir, source.name, source.isDirectory)
      val old = filesUnder(source)
      try {
        if (!(move && source.renameTo(target))) {
          try { copyTree(source, target) }
          catch (e: Exception) { target.deleteRecursively(); throw e } // only what this call created
          if (move && !source.deleteRecursively()) r.failed++
        }
        r.done++
        if (target.name != source.name) r.renamed++
        if (move) r.touched += old
        r.touched += filesUnder(target)
      } catch (e: Exception) { r.failed++ }
    }
    return r
  }

  fun delete(items: List<File>): Result {
    val r = Result()
    for (f in items) {
      val old = filesUnder(f)
      if (f.exists() && f.deleteRecursively()) r.done++ else r.failed++
      r.touched += old
    }
    return r
  }

  /** Null when the name is taken or the rename fails. The name must already be valid. */
  fun rename(f: File, name: String): Result? {
    val parent = f.parentFile ?: return null
    val target = File(parent, name)
    if (name == f.name) return Result(done = 1)
    val caseOnly = name.equals(f.name, true)
    if (!caseOnly && target.exists()) return null
    val old = filesUnder(f)
    val ok = if (caseOnly) {
      // Case-insensitive storage needs a step through another name.
      val step = freeName(parent, "${f.name}.renaming", f.isDirectory)
      f.renameTo(step) && (step.renameTo(target) || run { step.renameTo(f); false })
    } else f.renameTo(target)
    if (!ok) return null
    return Result(done = 1).also { it.touched += old; it.touched += filesUnder(target) }
  }

  fun totals(items: List<File>): Totals {
    val t = Totals()
    fun add(f: File) {
      if (f.isDirectory) { t.folders++; f.listFiles()?.forEach { add(it) } }
      else { t.files++; t.bytes += f.length() }
    }
    items.forEach { add(it) }
    return t
  }

  fun size(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024L * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
  }
}
