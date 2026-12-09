package app.auloud.player.receive

import app.auloud.player.data.LibraryRepository
import app.auloud.player.storage.BundleStorage
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Slice 20 TR1: the tablet side of Wi-Fi transfer (tablet-hosts, NanoHTTPD).
 *
 * One route only: `POST /bundle` as `multipart/form-data` with the zipped
 * bundle in the file part named `bundle`, an `X-Pairing-Code` header
 * (compared in constant time against the code shown on the Receive
 * screen) and an `X-Sha256` header for the zip. Multipart is required
 * because NanoHTTPD percent-decodes plain POST bodies, which corrupts
 * (and kills the connection for) binary zips; a non-multipart POST gets
 * a clean 400 instead of a dropped connection. The part streams to a
 * NanoHTTPD temp file, never into memory; the [ReceivePipeline] consumes
 * it during `serve`, after which NanoHTTPD cleans its temp files.
 *
 * Status codes use only long-stable values: 200 imported (or a duplicate
 * resend), 400 malformed/unreadable/invalid, 403 wrong pairing code, 409
 * hash mismatch, 411 no Content-Length, 507 books folder under 2x the upload or app cache under 2x. Every error body is `{"ok":false,"error":"<file: rule:
 * detail>"}` in the codebase's file-and-rule shape.
 *
 * Lifetime: the Receive screen starts the server on open and stops it on
 * leave (plus an explicit Stop), so no socket listens in the background.
 * API 24 safe: NanoHTTPD is Java 6+ bytecode; this file adds plain
 * strings plus coroutines only.
 */
class ReceiveServer(
    port: Int,
    private val pairingCode: String,
    private val booksRoot: String,
    private val storage: BundleStorage,
    private val library: LibraryRepository,
    private val onReceiveStarted: () -> Unit = {},
    private val onReceiveFinished: (ReceiveOutcome) -> Unit = {},
    /** Wrong-code brake; tests pass 0 to exercise the cap without waiting. */
    private val badCodeDelayMs: Long = 1000L,
    /** Usable bytes on the books root; tests fake it. */
    private val freeSpace: (String) -> Long = { File(it).usableSpace },
    /** App cache dir, the volume uploads spool to; defaults to the books root in tests. */
    private val cacheDir: String = booksRoot,
    /** Usable bytes on [cacheDir]; tests fake it. */
    private val tempFreeSpace: (String) -> Long = { File(it).usableSpace },
    /** Connections served at once; extra sockets are closed (default runner spawns without bound). */
    maxConcurrent: Int = MAX_CONCURRENT
) : NanoHTTPD(port) {

    init {
        setAsyncRunner(BoundedAsyncRunner(maxConcurrent))
    }

    /** TR1 hardening: wrong pairing codes seen this server lifetime. */
    private val badGuesses = AtomicInteger(0)

    override fun serve(session: IHTTPSession): Response {
        if (session.method != Method.POST || session.uri != "/bundle") {
            return json(
                Response.Status.NOT_FOUND,
                ok = false,
                error = "bundle.zip: not-found: POST /bundle only"
            )
        }
        // Hard cap so a neighbor cannot guess forever: once MAX_BAD_GUESSES
        // wrong codes were seen, every request is refused, even the right
        // code. The cap lasts this server's lifetime; reopening Receive
        // starts a new server with a new code.
        if (badGuesses.get() >= MAX_BAD_GUESSES) return tooManyAttempts()
        if (!constantTimeEquals(session.headers["x-pairing-code"], pairingCode)) {
            // Atomic count: a parallel burst cannot slip past the cap.
            if (badGuesses.incrementAndGet() > MAX_BAD_GUESSES) return tooManyAttempts()
            // One-second brake on wrong guesses (each connection has its own thread).
            try {
                Thread.sleep(badCodeDelayMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return json(
                Response.Status.FORBIDDEN,
                ok = false,
                error = "bundle.zip: bad-code: wrong pairing code"
            )
        }
        // Chunked uploads carry no length, so they would skip the size and
        // free-space checks below; refuse them before any body is read.
        val declared = session.headers["content-length"]?.trim()?.toLongOrNull()
            ?: return json(
                Response.Status.LENGTH_REQUIRED,
                ok = false,
                error = "bundle.zip: length-required: send a Content-Length header"
            )
        if (declared < 0) {
            return json(
                Response.Status.BAD_REQUEST,
                ok = false,
                error = "bundle.zip: bad-length: Content-Length must not be negative"
            )
        }
        if (oversizeDeclaredLength(session.headers["content-length"])) {
            // Refuse a declared oversize upload before NanoHTTPD streams it
            // to a temp file; the pipeline's unpacked cap stays the second
            // line of defense.
            return json(
                Response.Status.PAYLOAD_TOO_LARGE,
                ok = false,
                error = "bundle.zip: too-large: upload exceeds $MAX_UPLOAD_BYTES bytes"
            )
        }
        // Unpacking needs room on the books root; 2x the upload is the rule
        // (the zip is compressed, so the unpacked size is unknown up front).
        if (freeSpace(booksRoot) < 2L * declared) {
            return json(
                insufficientStorage,
                ok = false,
                error = "bundle.zip: insufficient-storage: books folder needs 2x the upload free"
            )
        }
        // NanoHTTPD 2.3.1 parseBody keeps the whole body in a temp file, then copies
        // the file part to a second temp file, so the cache needs 2x the upload.
        if (tempFreeSpace(cacheDir) < 2L * declared) {
            return json(
                insufficientStorage,
                ok = false,
                error = "bundle.zip: insufficient-storage: app cache needs 2x the upload free"
            )
        }
        val sha = session.headers["x-sha256"]
        val files = mutableMapOf<String, String>()
        try {
            session.parseBody(files)
        } catch (e: IOException) {
            return json(
                Response.Status.BAD_REQUEST,
                ok = false,
                error = "bundle.zip: unreadable-body: ${e.message ?: "cannot read upload"}"
            )
        } catch (e: ResponseException) {
            return json(
                Response.Status.BAD_REQUEST,
                ok = false,
                error = "bundle.zip: unreadable-body: ${e.message ?: "cannot read upload"}"
            )
        } catch (e: RuntimeException) {
            // NanoHTTPD percent-decodes non-multipart POST bodies, which
            // throws on binary zips before serve logic runs. Answer 400
            // instead of dropping the connection.
            return json(
                Response.Status.BAD_REQUEST,
                ok = false,
                error = "bundle.zip: bad-body: send multipart/form-data with the bundle file part"
            )
        }
        val body = files["bundle"]?.let(::File)?.takeIf { it.isFile }
            ?: return json(
                Response.Status.BAD_REQUEST,
                ok = false,
                error = "bundle.zip: empty-body: no bundle file part received"
            )
        onReceiveStarted()
        val outcome = runBlocking {
            ReceivePipeline.receive(body, sha, booksRoot, storage, library)
        }
        onReceiveFinished(outcome)
        return when (outcome) {
            is ReceiveOutcome.Imported ->
                json(Response.Status.OK, ok = true, bookId = outcome.bookId, title = outcome.title, updated = outcome.updated)
            is ReceiveOutcome.Duplicate ->
                json(
                    Response.Status.OK,
                    ok = true,
                    bookId = outcome.bookId,
                    title = outcome.title,
                    duplicate = true
                )
            is ReceiveOutcome.Failed -> {
                val status = if (outcome.problems.any { it.contains("hash-mismatch") }) {
                    Response.Status.CONFLICT
                } else {
                    Response.Status.BAD_REQUEST
                }
                json(status, ok = false, error = outcome.problems.joinToString("; "))
            }
        }
    }

    companion object {
        /** Fixed LAN port shown on the Receive screen as `IP:PORT`. */
        const val RECEIVE_PORT = 8089

        /** Wrong pairing codes allowed before the server refuses (429). */
        const val MAX_BAD_GUESSES = 10

        /**
         * Declared-upload ceiling (1 GiB; the pipeline caps unpacked bytes).
         * NanoHTTPD memory-maps the whole body, which fails on a 32-bit tablet well below 4 GiB.
         */
        const val MAX_UPLOAD_BYTES = 1L * 1024L * 1024L * 1024L

        /** Simultaneous connections served; the rest are closed unanswered. */
        const val MAX_CONCURRENT = 4

        /** Six-digit code, regenerated every time the server starts. */
        fun newPairingCode(random: SecureRandom = SecureRandom()): String =
            String.format(Locale.US, "%06d", random.nextInt(1_000_000))

        /** True when a declared `Content-Length` is past [MAX_UPLOAD_BYTES]. */
        internal fun oversizeDeclaredLength(header: String?): Boolean =
            (header?.trim()?.toLongOrNull() ?: 0L) > MAX_UPLOAD_BYTES

        internal fun constantTimeEquals(candidate: String?, expected: String): Boolean =
            MessageDigest.isEqual(
                candidate?.toByteArray(Charsets.UTF_8) ?: ByteArray(0),
                expected.toByteArray(Charsets.UTF_8)
            )

        internal fun body(
            ok: Boolean,
            error: String? = null,
            bookId: String? = null,
            title: String? = null,
            duplicate: Boolean = false,
            updated: Boolean = false
        ): String = buildJsonObject {
            put("ok", ok)
            if (error != null) put("error", error)
            if (bookId != null) put("bookId", bookId)
            if (title != null) put("title", title)
            if (duplicate) put("duplicate", true)
            if (updated) put("updated", true)
        }.toString()
    }

    /** NanoHTTPD 2.3.1 has no 507 constant, so the status is spelled out. */
    private val insufficientStorage: Response.IStatus = object : Response.IStatus {
        override fun getDescription(): String = "507 Insufficient Storage"
        override fun getRequestStatus(): Int = 507
    }

    private fun tooManyAttempts(): Response = json(
        Response.Status.TOO_MANY_REQUESTS,
        ok = false,
        error = "bundle.zip: too-many-attempts: too many wrong pairing codes"
    )

    private fun json(
        status: Response.IStatus,
        ok: Boolean,
        error: String? = null,
        bookId: String? = null,
        title: String? = null,
        duplicate: Boolean = false,
        updated: Boolean = false
    ): Response = newFixedLengthResponse(
        status,
        "application/json",
        body(ok, error, bookId, title, duplicate, updated)
    )
}

/** Bounded replacement for NanoHTTPD's thread-per-connection runner: past [max], the socket is closed. */
internal class BoundedAsyncRunner(private val max: Int) : NanoHTTPD.AsyncRunner {
    private val running = HashSet<NanoHTTPD.ClientHandler>()

    override fun exec(clientHandler: NanoHTTPD.ClientHandler) {
        synchronized(running) {
            if (running.size >= max) {
                clientHandler.close()
                return
            }
            running.add(clientHandler)
        }
        Thread(clientHandler, "auloud-receive").apply { isDaemon = true }.start()
    }

    override fun closed(clientHandler: NanoHTTPD.ClientHandler) {
        synchronized(running) { running.remove(clientHandler) }
    }

    override fun closeAll() {
        val copy = synchronized(running) { running.toList() }
        copy.forEach { it.close() }
    }
}
