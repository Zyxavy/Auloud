package app.auloud.player.playback

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.ProgressRepository
import app.auloud.player.render.ChapterMediaMap
import app.auloud.player.render.buildChapterMediaMap
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.SafPaths

internal data class PreparedBook(
    val mediaItems: List<MediaItem>,
    val start: StartPosition,
    val durations: List<Long>,
    val map: ChapterMediaMap,
    val manifest: Manifest,
    val bundlePath: String,
    val savedChapter: Int?,
    val savedSid: Int?
)

/**
 * The blocking half of a book load, moved out of [PlaybackService]
 * unchanged. Runs on IO; touches no player state.
 */
internal class BookPreparer(
    private val storage: BundleStorage,
    private val libraryRepository: LibraryRepository,
    private val progressRepository: ProgressRepository,
) {
    /**
     * Blocking half of [loadBook]: book lookup, manifest read/parse,
     * progress read and MediaItem mapping. Runs on IO; touches no player
     * state. Returns null only via thrown exceptions (handled by the
     * caller); an empty playlist is a failure too.
     */
    suspend fun prepare(bookId: String): PreparedBook {
        val book = libraryRepository.book(bookId)
            ?: throw IllegalStateException("unknown bookId=$bookId")
        val manifest = BundleParser.parseFrom(storage, joinPath(book.bundlePath, MANIFEST_FILE)).getOrThrow()
        // RN8 (D-099 service partial path): the IN9 refusal stays for books
        // with no playable audio at all, but a partially rendered book now
        // loads its rendered subset. `buildPlayable` carries the manifest
        // chapter position (not the filtered position) and `startFromMap`
        // converts the saved chapter through the explicit mapping, so saved
        // progress can never land on the wrong chapter. Fully rendered
        // books keep the identical-to-before identity path.
        val map = buildChapterMediaMap(manifest)
        if (map.entries.isEmpty() && manifest.chapters.isEmpty()) {
            PlaybackQueue.requirePlayable(manifest).getOrThrow()
        }
        val saved = progressRepository.load(bookId).getOrThrow()
        val items = PlaybackQueue.buildPlayable(
            manifest = manifest,
            bundleDir = book.bundlePath,
            audioUriOf = { dir, rel -> storage.audioUri(dir, rel).toString() },
            // EXPLICIT cover policy for SAF books: their `coverPath` is an
            // opaque `<tree>|<rel>` token no art loader can resolve, so
            // artwork is intentionally null (system placeholder) rather than
            // a bogus file:// URI. Documented limitation, not a silent
            // failure - follow-up: resolve SAF covers to document URIs
            // (needs a `BundleStorage.coverUri` seam plus storing the
            // resolved URI at import time; deliberately out of this slice).
            artworkUri = book.coverPath
                ?.takeIf { !SafPaths.isSafPath(it) }
                ?.let { coverToUri(it).toString() }
        )
        if (items.isEmpty() && manifest.chapters.isEmpty()) {
            throw IllegalStateException("no chapters listed for $bookId")
        }
        val mediaItems = items.map { item ->
            MediaItem.Builder()
                .setUri(Uri.parse(item.audioUri))
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(item.title)
                        .setArtist(item.artist)
                        .setArtworkUri(item.artworkUri?.let(Uri::parse))
                        .build()
                )
                .build()
        }
        val durations = items.map { it.durationMs }
        // RN8: identity books keep the exact pre-partial start mapping;
        // sparse books convert the saved chapter through the map, so an
        // unrendered saved chapter falls back to the first rendered item.
        val start = if (map.isIdentity) {
            PlaybackQueue.startFrom(saved, items.size, durations)
        } else {
            val durationsByPos = items.associate { it.chapterIndex to it.durationMs }
            PlaybackQueue.startFromMap(saved, map, durationsByPos)
        }
        return PreparedBook(
            mediaItems, start, durations, map,
            manifest, book.bundlePath,
            saved?.chapterIndex, saved?.sentenceSid
        )
    }

    // -- ST4 live-stream path ------------------------------------------------

    /**
     * `file://` URI for an absolute cover path, built from the string so
     * `java.io.File` never leaves the storage layer ([Uri.Builder] encodes
     * the path).
     */
    private fun coverToUri(coverPath: String): Uri =
        Uri.Builder().scheme("file").path(coverPath).build()

    private fun joinPath(dir: String, rel: String): String =
        dir.trimEnd('/') + '/' + rel.trimStart('/')

    private companion object {
        private const val MANIFEST_FILE = "manifest.json"
    }
}
