package app.auloud.player.reader

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.ChapterText
import app.auloud.player.bundle.Manifest
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.EpubLayoutArchive
import app.auloud.player.storage.openEpubLayout
import app.auloud.player.ui.TextButton
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup

data class OriginalEpubSource(val storage: BundleStorage, val path: String)

internal fun originalEpubSource(storage: BundleStorage, bundleDir: String, manifest: Manifest?): OriginalEpubSource? {
    if (manifest?.type != "epub") return null
    val relative = manifest.source?.file ?: return null
    return BundleValidator.safeJoin(bundleDir, relative)?.let { OriginalEpubSource(storage, it) }
}

private const val EPUB_HOST = "auloud-epub.invalid"
private val anchorSeparators = Regex("[^\\p{L}\\p{N}]+")

internal fun epubLocalPath(url: String): String? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.rawAuthority != EPUB_HOST) return null
    val path = uri.path?.removePrefix("/") ?: return null
    return path.takeUnless { '\\' in it || '\u0000' in it || it.split('/').any { segment -> segment in listOf("", ".", "..") } }
}

internal fun epubLayoutHtml(raw: String): String = Jsoup.parse(raw).apply {
    select("script, iframe, frame, object, embed, applet, form, base, meta[http-equiv]").remove()
    head().prependElement("meta").attr("http-equiv", "Content-Security-Policy").attr(
        "content", "default-src 'none'; img-src https://$EPUB_HOST data:; " +
            "style-src https://$EPUB_HOST 'unsafe-inline'; font-src https://$EPUB_HOST data:; " +
            "form-action 'none'; base-uri 'none'"
    )
    if (head().selectFirst("meta[name=viewport]") == null) {
        head().appendElement("meta").attr("name", "viewport").attr("content", "width=device-width, initial-scale=1")
    }
    outputSettings().prettyPrint(false)
}.outerHtml()

internal fun uniqueEpubSection(anchors: List<String>, sections: Sequence<String>): Int? {
    val needles = anchors.map { normaliseAnchor(it).split(' ').take(12).joinToString(" ") }
        .filter { it.length >= 24 }
    if (needles.isEmpty()) return null
    var match: Int? = null
    for ((index, raw) in sections.withIndex()) {
        val body = " ${normaliseAnchor(Jsoup.parse(raw).body().text())} "
        if (needles.none { needle -> " $needle " in body }) continue
        if (match != null) return null
        match = index
    }
    return match
}

private fun normaliseAnchor(text: String): String = text.lowercase(Locale.ROOT).replace(anchorSeparators, " ").trim()

private fun assetMime(path: String): String? = when (path.substringAfterLast('.').lowercase(Locale.ROOT)) {
    "css" -> "text/css"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "svg" -> "image/svg+xml"
    "woff" -> "font/woff"
    "woff2" -> "font/woff2"
    "ttf" -> "font/ttf"
    "otf" -> "font/otf"
    else -> null
}

@Composable
internal fun OriginalEpubView(source: OriginalEpubSource, chapter: ChapterText?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var archive by remember(source) { mutableStateOf<EpubLayoutArchive?>(null) }
    var failed by remember(source) { mutableStateOf(false) }
    LaunchedEffect(source) {
        try {
            withContext(Dispatchers.IO) {
                openEpubLayout(context.applicationContext, source.storage, source.path).use { book ->
                    withContext(Dispatchers.Main) { archive = book }
                    awaitCancellation()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    val book = archive
    when {
        failed -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("This EPUB’s original layout could not be opened. Switch to Text view to keep reading.")
        }
        book == null -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        else -> EpubLayout(book, chapter, modifier)
    }
}

@Composable
private fun EpubLayout(book: EpubLayoutArchive, chapter: ChapterText?, modifier: Modifier) {
    val context = LocalContext.current
    var section by remember(book) { mutableIntStateOf(0) }
    var followsChapter by remember(book) { mutableStateOf(true) }
    var match by remember(book, chapter) { mutableStateOf<Int?>(null) }
    LaunchedEffect(book, chapter) {
        val anchors = chapter?.blocks.orEmpty().asSequence().filter { it.type == "para" }
            .map { block -> block.sentences.joinToString(" ") { it.text } }.take(3).toList()
        if (anchors.isNotEmpty()) match = withContext(Dispatchers.IO) {
            val operation = currentCoroutineContext()
            uniqueEpubSection(anchors, book.spine.indices.asSequence().map { index ->
                operation.ensureActive()
                runCatching { book.section(index) }.getOrDefault("")
            })
        }
    }
    LaunchedEffect(match, followsChapter) {
        val index = match
        if (followsChapter && index != null) section = index
    }
    val view = remember(book, context) {
        WebView(context).apply {
            settings.apply {
                javaScriptEnabled = false
                blockNetworkLoads = true
                allowFileAccess = false
                allowContentAccess = false
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val path = epubLocalPath(request.url.toString()) ?: return true
                    val target = book.spine.indexOfFirst { it.href == path }
                    if (target < 0) return true
                    if (target == section && request.url.fragment != null) return false
                    followsChapter = false
                    section = target
                    return true
                }

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    val path = epubLocalPath(request.url.toString())
                    val mime = path?.let(::assetMime)
                    if (request.method == "GET" && path != null && mime != null && !request.isForMainFrame) {
                        val stream = runCatching { book.asset(path) }.getOrNull()
                        if (stream != null) return WebResourceResponse(mime, if (mime == "text/css") "UTF-8" else null, stream)
                    }
                    return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }
            }
        }
    }
    DisposableEffect(view) { onDispose { view.destroy() } }
    LaunchedEffect(view, section) {
        val html = withContext(Dispatchers.IO) {
            runCatching { epubLayoutHtml(book.section(section)) }
                .getOrDefault("<p>This EPUB section could not be opened.</p>")
        }
        val entry = book.spine[section].href
        val url = Uri.Builder().scheme("https").authority(EPUB_HOST).path("/$entry").build().toString()
        view.loadDataWithBaseURL(url, html, "text/html", "UTF-8", url)
    }
    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
            TextButton(enabled = section > 0, onClick = { followsChapter = false; section-- }) { Text("Previous section") }
            Text("${section + 1} of ${book.spine.size}")
            TextButton(enabled = section < book.spine.lastIndex, onClick = { followsChapter = false; section++ }) { Text("Next section") }
        }
        if (!followsChapter && match != null) {
            TextButton(onClick = { followsChapter = true }) { Text("Go to current chapter") }
        }
        AndroidView(factory = { view }, modifier = Modifier.fillMaxWidth().weight(1f))
    }
}
