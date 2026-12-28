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
import java.util.concurrent.atomic.AtomicReference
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

internal fun epubDocument(raw: String) = Jsoup.parse(raw).apply {
    select("script, iframe, frame, object, embed, applet, form, base, meta[http-equiv]").remove()
}

internal fun epubLayoutHtml(raw: String, ranges: List<EpubRange> = emptyList()): String = epubDocument(raw).apply {
    head().prependElement("meta").attr("http-equiv", "Content-Security-Policy").attr(
        "content", "default-src 'none'; img-src https://$EPUB_HOST data:; " +
            "style-src https://$EPUB_HOST 'unsafe-inline'; font-src https://$EPUB_HOST data:; " +
            "form-action 'none'; base-uri 'none'"
    )
    if (head().selectFirst("meta[name=viewport]") == null) {
        head().appendElement("meta").attr("name", "viewport").attr("content", "width=device-width, initial-scale=1")
    }
    markSentences(ranges)
    outputSettings().prettyPrint(false)
}.outerHtml()

internal fun uniqueEpubSection(anchors: List<String>, sections: Sequence<String>): Int? {
    // Prefer the longest opening shared with a section. A short first line may recur
    // elsewhere, and a chapter can continue in another spine file.
    val opening = normaliseAnchor(anchors.joinToString(" ")).split(' ').take(24)
    val prefixes = opening.indices.reversed().map { opening.take(it + 1).joinToString(" ") }
        .filter { it.length >= 24 || it.length >= 5 && it == opening.joinToString(" ") }
    if (prefixes.isEmpty()) return null
    var match: Int? = null
    var best = 0
    for ((index, raw) in sections.withIndex()) {
        val body = " ${normaliseAnchor(epubDocument(raw).body().text())} "
        if (" ${prefixes.last()} " !in body) continue
        val score = prefixes.firstOrNull { " $it " in body }?.length ?: continue
        if (score > best) {
            match = index
            best = score
        } else if (score == best) match = null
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
internal fun OriginalEpubView(source: OriginalEpubSource, chapter: ChapterText?, modifier: Modifier = Modifier, currentSid: Int? = null) {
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
        else -> EpubLayout(book, chapter, modifier, currentSid)
    }
}

@Composable
private fun EpubLayout(book: EpubLayoutArchive, chapter: ChapterText?, modifier: Modifier, currentSid: Int?) {
    val context = LocalContext.current
    var section by remember(book) { mutableIntStateOf(0) }
    var followsChapter by remember(book) { mutableStateOf(true) }
    var mapping by remember(book, chapter) { mutableStateOf<Map<Int, List<EpubRange>>>(emptyMap()) }
    LaunchedEffect(book, chapter) {
        val sentences = chapter?.sentencesInOrder().orEmpty()
        if (sentences.isEmpty()) return@LaunchedEffect
        mapping = withContext(Dispatchers.IO) {
            val operation = currentCoroutineContext()
            fun sections(start: Int) = (start until book.spine.size).asSequence().map { index ->
                operation.ensureActive()
                runCatching { book.section(index) }.getOrDefault("")
            }
            val opening = sentences.take(6).map { it.text }
            val first = uniqueEpubSection(opening, sections(0)) ?: return@withContext emptyMap()
            epubRanges(sentences, sections(first)).mapKeys { first + it.key }
        }
    }
    val match = mapping.entries.firstOrNull { entry -> entry.value.any { it.sid == currentSid } }?.key
        ?: section.takeIf { followsChapter && it in mapping } ?: mapping.keys.firstOrNull()
    LaunchedEffect(match, followsChapter) {
        if (followsChapter && match != null) section = match
    }
    val page = remember(book) { AtomicReference<Pair<String, ByteArray>>() }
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
                    followsChapter = false
                    if (target == section && request.url.fragment != null) return false
                    section = target
                    return true
                }

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    val path = epubLocalPath(request.url.toString())
                    if (request.isForMainFrame && request.method == "GET") {
                        val document = page.get()
                        if (document != null && path == document.first) {
                            return WebResourceResponse("text/html", "UTF-8", ByteArrayInputStream(document.second))
                        }
                    }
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
    val ranges = mapping[section].orEmpty()
    var loaded by remember(view, section, ranges) { mutableStateOf<String?>(null) }
    LaunchedEffect(view, section, ranges) {
        val entry = book.spine[section].href
        val bytes = withContext(Dispatchers.IO) {
            runCatching { epubLayoutHtml(book.section(section), ranges) }
                .getOrDefault("<p>This EPUB section could not be opened.</p>").toByteArray()
        }
        page.set(entry to bytes)
        loaded = Uri.Builder().scheme("https").authority(EPUB_HOST).path("/$entry")
            .appendQueryParameter("page", System.nanoTime().toString()).build().toString()
    }
    val target = currentSid?.takeIf { sid -> followsChapter && ranges.any { it.sid == sid } }
    LaunchedEffect(loaded, target, followsChapter) {
        val url = loaded ?: return@LaunchedEffect
        if (target != null) view.loadUrl("$url#auloud-$target")
        else if (view.url?.substringBefore('#') != url) view.loadUrl(url)
        else if (followsChapter && view.url?.contains("#auloud-") == true) view.loadUrl("$url#auloud-idle")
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
