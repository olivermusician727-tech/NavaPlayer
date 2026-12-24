package com.example.player
import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Locale

/** The offline guide from assets, in the theme colors. JavaScript stays off. */
@Composable fun Help() {
  val c = LocalContext.current
  val back = MaterialTheme.colorScheme.surface.toArgb()
  val text = MaterialTheme.colorScheme.onSurface.toArgb()
  val html = remember(back, text) {
    val persian = Locale.getDefault().language == "fa" && c.assets.list("")?.contains("help_fa.html") == true
    val page = c.assets.open(if (persian) "help_fa.html" else "help.html").bufferedReader().use { it.readText() }
    fun css(color: Int) = "#%06X".format(color and 0xFFFFFF)
    page.replace("</head>", "<style>body{background:${css(back)};color:${css(text)}}</style></head>")
  }
  AndroidView(
    factory = { WebView(it).apply { settings.javaScriptEnabled = false; isFocusable = true; setBackgroundColor(back) } },
    modifier = Modifier.fillMaxSize().clipToBounds(),
    update = { it.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "utf-8", null) },
    onRelease = { it.destroy() })
}
