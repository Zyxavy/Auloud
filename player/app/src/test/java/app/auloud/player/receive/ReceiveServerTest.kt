package app.auloud.player.receive

import app.auloud.player.bundle.Manifest
import app.auloud.player.data.BookEntity
import app.auloud.player.data.LibraryRepository
import app.auloud.player.ingest.ImportLocks
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.FileBundleStorage
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Slice 20 TR1: the Wi-Fi receiver over loopback (JVM has no permission
 * model, so binding 127.0.0.1 here proves protocol plus pipeline, never
 * device networking). The tablet proof stays owner-run.
 */
class ReceiveServerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class FakeLibrary : LibraryRepository {
        val imported = mutableListOf<Pair<String, Manifest>>()
        var failImport = false
        override fun books(): Flow<List<BookEntity>> = emptyFlow()
        override suspend fun importBundle(bundleDir: String, manifest: Manifest): Result<BookEntity> {
            if (failImport) return Result.failure(IllegalStateException("library upsert failed"))
            return Result.success(
                BookEntity(
                    id = manifest.id,
                    title = manifest.title,
                    author = null,
                    bundlePath = bundleDir,
                    coverPath = null,
                    durationMs = 0L,
                    addedAt = 0L
                )
            ).also { imported.add(bundleDir to manifest) }
        }
        override suspend fun refreshMissing(presentBundleDirs: Collection<String>) =
            Result.success(Unit)
        override suspend fun deleteBook(bookId: String) = Result.success(Unit)
    }

    private val storage: BundleStorage = FileBundleStorage()
    private val library = FakeLibrary()
    private val code = "123456"

    private fun booksRoot(): String = temp.newFolder("books").absolutePath

    private fun zipBytes(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun multipartBody(
        boundary: String,
        field: String,
        filename: String,
        bytes: ByteArray
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val head = "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"$field\"; filename=\"$filename\"\r\n" +
            "Content-Type: application/zip\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }

    private fun post(
        port: Int,
        code: String?,
        sha: String?,
        body: ByteArray,
        method: String = "POST",
        multipart: Boolean = true,
        chunked: Boolean = false
    ): Pair<Int, String> {
        val connection = URL("http://127.0.0.1:$port/bundle").openConnection()
            as HttpURLConnection
        try {
            connection.requestMethod = method
            if (code != null) connection.setRequestProperty("X-Pairing-Code", code)
            if (sha != null) connection.setRequestProperty("X-Sha256", sha)
            if (method == "POST") {
                connection.doOutput = true
                if (chunked) connection.setChunkedStreamingMode(0)
                val payload = if (multipart) {
                    val boundary = "auloud-test-boundary"
                    connection.setRequestProperty(
                        "Content-Type",
                        "multipart/form-data; boundary=$boundary"
                    )
                    multipartBody(boundary, "bundle", "bundle.zip", body)
                } else {
                    body
                }
                connection.outputStream.use { it.write(payload) }
            }
            val status = connection.responseCode
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.readText() ?: ""
            return status to text
        } finally {
            connection.disconnect()
        }
    }

    private fun validEntries(id: String = "wifi-book-1"): Map<String, ByteArray> {
        val manifest = """
            {"spec_version":"1.0","id":"$id","title":"Wi-Fi Book","type":"epub",
             "audio":{"format":"mp3","channels":1,"sample_rate":24000,"bitrate_kbps":64,"cbr":true},
             "voices":{"narrator":{"engine":"kokoro","voice":"af_heart","speed":1.0,"pitch":1.0}},
             "chapters":[{"index":1,"title":"Chapter One","audio":"audio/ch001.mp3",
                          "text":"text/ch001.json","duration_ms":2000}]}
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val text = """
            {"spec_version":"1.0","chapter":1,"title":"Chapter One","duration_ms":2000,
             "blocks":[{"id":1,"type":"para","sentences":[
               {"sid":1,"speaker":"narrator","start_ms":0,"end_ms":1000,"text":"First."},
               {"sid":2,"speaker":"narrator","start_ms":1000,"end_ms":2000,"text":"Second."}]}]}
        """.trimIndent().toByteArray(Charsets.UTF_8)
        return mapOf(
            "manifest.json" to manifest,
            "text/ch001.json" to text,
            "audio/ch001.mp3" to byteArrayOf(0x49, 0x44, 0x33, 0x21)
        )
    }

    private fun strayTemps(root: String): List<String> =
        java.io.File(root).listFiles()
            ?.filter { it.isDirectory && it.name.startsWith(".tmp-") }
            ?.map { it.name } ?: emptyList()

    @Test
    fun wrongCodeIs403() {
        val root = booksRoot()
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, body) = post(server.listeningPort, "000000", null, ByteArray(0), multipart = false)
            assertEquals(403, status)
            assertTrue(body.contains("bad-code"))
        } finally {
            server.stop()
        }
    }

    /** Raw socket POST: HttpURLConnection will not send a negative Content-Length. */
    private fun rawPost(port: Int, extraHeaders: String): Pair<Int, String> =
        java.net.Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            val head = "POST /bundle HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pairing-Code: $code\r\n" +
                "X-Sha256: ${sha256Hex(ByteArray(0))}\r\n$extraHeaders" +
                "Connection: close\r\n\r\n"
            socket.getOutputStream().write(head.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            val raw = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            raw.lineSequence().first().split(" ")[1].toInt() to raw.substringAfter("\r\n\r\n")
        }

    @Test
    fun negativeContentLengthIs400() {
        val root = booksRoot()
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = rawPost(server.listeningPort, "Content-Length: -5\r\n")
            assertEquals(400, status)
            assertTrue(text.contains("bad-length"))
            assertTrue(library.imported.isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun getIs404() {
        val root = booksRoot()
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, _) = post(server.listeningPort, code, null, ByteArray(0), method = "GET")
            assertEquals(404, status)
        } finally {
            server.stop()
        }
    }

    @Test
    fun missingShaIs400() {
        val root = booksRoot()
        val body = zipBytes(validEntries())
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = post(server.listeningPort, code, null, body)
            assertEquals(400, status)
            assertTrue(text.contains("missing-sha256"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun hashMismatchIs409() {
        val root = booksRoot()
        val body = zipBytes(validEntries())
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = post(server.listeningPort, code, "00".repeat(32), body)
            assertEquals(409, status)
            assertTrue(text.contains("hash-mismatch"))
            assertTrue(strayTemps(root).isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun emptyZipIs400() {
        // An empty file part carries no bundle at all (NanoHTTPD drops it
        // before the pipeline runs); a well-formed zip with zero entries
        // reaches the pipeline instead (see entrylessZipIs400).
        val root = booksRoot()
        val body = ByteArray(0)
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(400, status)
            assertTrue(text.contains("empty-body"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun entrylessZipIs400() {
        val root = booksRoot()
        val body = zipBytes(emptyMap())
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(400, status)
            assertTrue(text.contains("empty-zip"))
            assertTrue(strayTemps(root).isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun zipSlipIsRejected() {
        val root = booksRoot()
        val body = zipBytes(mapOf("../evil.txt" to "x".toByteArray()))
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(400, status)
            assertTrue(text.contains("path-escape"))
            assertTrue(strayTemps(root).isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun invalidManifestIsSkippedWithCleanup() {
        val root = booksRoot()
        val body = zipBytes(mapOf("manifest.json" to "{oops".toByteArray()))
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(400, status)
            assertTrue(text.contains("manifest.json"))
            assertTrue(strayTemps(root).isEmpty())
            assertTrue(library.imported.isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun missingAudioIsSkippedWithCleanup() {
        val root = booksRoot()
        val entries = validEntries().filterKeys { it != "audio/ch001.mp3" }
        val body = zipBytes(entries)
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(400, status)
            assertTrue(text.contains("audio file missing"))
            assertTrue(strayTemps(root).isEmpty())
            assertTrue(library.imported.isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun nativeSenderImportsAndRecognizesDuplicate() {
        val binary = System.getenv("AULOUD_TEST_SCRIBE_RS")
        org.junit.Assume.assumeNotNull(binary)
        val bundle = temp.newFolder("export")
        for ((name, bytes) in validEntries()) {
            bundle.resolve(name).apply {
                parentFile?.mkdirs()
                writeBytes(bytes)
            }
        }
        val server = ReceiveServer(0, code, booksRoot(), storage, library)
        server.start()
        try {
            for (status in listOf("received", "duplicate")) {
                val sender = ProcessBuilder(
                    binary, "send", "--bundle", bundle.absolutePath,
                    "--address", "127.0.0.1:${server.listeningPort}", "--pairing-code-stdin", "--json"
                ).redirectErrorStream(true).start()
                sender.outputStream.use { it.write(code.toByteArray()) }
                try {
                    assertTrue(sender.waitFor(20, TimeUnit.SECONDS))
                    val reply = sender.inputStream.bufferedReader().readText()
                    assertTrue(!reply.contains(code))
                    assertEquals(0, sender.exitValue())
                    assertTrue(reply.contains("\"status\":\"$status\""))
                } finally {
                    sender.destroy()
                }
            }
            assertEquals("wifi-book-1", library.imported.single().second.id)
        } finally {
            server.stop()
        }
    }

    @Test
    fun validBundleImportsAndResendIsDuplicate() {
        val root = booksRoot()
        val body = zipBytes(validEntries())
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (first, firstBody) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(200, first)
            assertTrue(firstBody.contains("\"ok\":true"))
            assertTrue(!firstBody.contains("\"updated\":true"))
            assertEquals(1, library.imported.size)
            assertEquals("wifi-book-1", library.imported.single().second.id)
            assertTrue(java.io.File(root, "wifi-book-1/manifest.json").isFile)
            assertTrue(strayTemps(root).isEmpty())

            val localJob = java.io.File(root, "wifi-book-1/render-job.json")
            localJob.writeText("local render state")
            val (second, secondBody) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(200, second)
            assertTrue(secondBody.contains("\"duplicate\":true"))
            assertTrue(!secondBody.contains("\"updated\":true"))
            assertEquals(1, library.imported.size)
            assertEquals("local render state", localJob.readText())
        } finally {
            server.stop()
        }
    }

    @Test
    fun badBundleIdIsRejected() {
        val root = booksRoot()
        val body = zipBytes(validEntries(id = "../evil"))
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(400, status)
            assertTrue(text.contains("bad-id"))
            assertTrue(strayTemps(root).isEmpty())
            assertTrue(library.imported.isEmpty())
            assertTrue(!java.io.File(root, "../evil").canonicalFile.exists())
        } finally {
            server.stop()
        }
    }

    @Test
    fun interruptedUploadsCanRetryWithoutLosingTheInstalledBook() {
        val root = booksRoot()
        val server = ReceiveServer(0, code, root, storage, library)
        val installed = java.io.File(root, "wifi-book-1/manifest.json")
        server.start()
        try {
            for (version in 1..2) {
                val entries = validEntries().toMutableMap()
                val title = "Wi-Fi Book v$version"
                entries["manifest.json"] = entries.getValue("manifest.json").decodeToString()
                    .replace("Wi-Fi Book", title).encodeToByteArray()
                val zip = zipBytes(entries)
                val digest = sha256Hex(zip)
                val body = multipartBody("test-cut", "bundle", "book.zip", zip)
                java.net.Socket("127.0.0.1", server.listeningPort).use { socket ->
                    socket.soTimeout = 10_000
                    val head = "POST /bundle HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n" +
                        "X-Pairing-Code: $code\r\nX-Sha256: $digest\r\n" +
                        "Content-Type: multipart/form-data; boundary=test-cut\r\n" +
                        "Content-Length: ${body.size}\r\n\r\n"
                    socket.getOutputStream().apply {
                        write(head.encodeToByteArray())
                        write(body, 0, body.size / 2)
                        flush()
                    }
                    socket.shutdownOutput()
                    val status = socket.getInputStream().bufferedReader().readLine()
                    assertTrue(status == null || " 400 " in status || " 409 " in status)
                }
                assertEquals(version - 1, library.imported.size)
                if (version == 1) assertTrue(!installed.exists())
                else assertTrue("Wi-Fi Book v1" in installed.readText())
                assertTrue(strayTemps(root).isEmpty())

                val (status, response) = post(server.listeningPort, code, digest, zip)
                assertEquals(200, status)
                assertEquals(version == 2, "\"updated\":true" in response)
                assertEquals(version, library.imported.size)
                assertTrue(title in installed.readText())
                assertTrue(strayTemps(root).isEmpty())
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun allReceiptBuffersPreserveContentAndReportCompletedStages() = runBlocking {
        val zip = zipBytes(validEntries())
        val archive = temp.newFile("book.zip").apply { writeBytes(zip) }
        for (kib in listOf(8, 32, 64, 128)) {
            val root = temp.newFolder("books-$kib")
            var result: ReceiveTimings? = null
            val outcome = ReceivePipeline.receiveMeasured(
                archive, sha256Hex(zip), root.path, storage, library, kib * 1024
            ) { result = it }
            assertTrue(outcome is ReceiveOutcome.Imported && !outcome.updated)
            val timings = requireNotNull(result)
            assertTrue(listOf(timings.hashNs, timings.unpackNs, timings.validateNs, timings.registerNs).all { it >= 0 })
            for ((name, bytes) in validEntries()) {
                assertArrayEquals(bytes, root.resolve("wifi-book-1/$name").readBytes())
            }
        }
    }

    @Test
    fun updatedBundleReplacesInsteadOfDuplicating() {
        val root = booksRoot()
        val first = zipBytes(validEntries())
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (one, _) = post(server.listeningPort, code, sha256Hex(first), first)
            assertEquals(200, one)
            assertEquals(1, library.imported.size)
            // Same id, new bytes (retitled re-render): second send
            // replaces instead of reporting a duplicate.
            val entries = validEntries().toMutableMap()
            entries["manifest.json"] = String(entries.getValue("manifest.json"), Charsets.UTF_8)
                .replace("Wi-Fi Book", "Wi-Fi Book v2")
                .toByteArray(Charsets.UTF_8)
            val second = zipBytes(entries)
            val (two, twoBody) = post(server.listeningPort, code, sha256Hex(second), second)
            assertEquals(200, two)
            assertTrue(!twoBody.contains("\"duplicate\":true"))
            assertTrue(twoBody.contains("\"updated\":true"))
            assertEquals(2, library.imported.size)
            val installed = java.io.File(root, "wifi-book-1/manifest.json").readText()
            assertTrue(installed.contains("Wi-Fi Book v2"))
            assertTrue(strayTemps(root).isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun changedAudioWithSameManifestReplacesInstalledBundle() {
        val root = booksRoot()
        val entries = validEntries()
        val first = zipBytes(entries)
        val renderedAudio = entries.getValue("audio/ch001.mp3").clone()
        renderedAudio[0] = (renderedAudio[0].toInt() xor 1).toByte()
        val second = zipBytes(entries + ("audio/ch001.mp3" to renderedAudio))
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            assertEquals(200, post(server.listeningPort, code, sha256Hex(first), first).first)
            val (status, body) = post(server.listeningPort, code, sha256Hex(second), second)
            assertEquals(200, status)
            assertTrue(body.contains("\"updated\":true"))
            val installed = java.io.File(root, "wifi-book-1/audio/ch001.mp3").readBytes()
            assertArrayEquals(renderedAudio, installed)
            assertEquals(listOf("wifi-book-1", "wifi-book-1"), library.imported.map { it.second.id })
        } finally {
            server.stop()
        }
    }

    @Test
    fun folderWrappedZipImports() {
        val root = booksRoot()
        val wrapped = validEntries().mapKeys { "SomeBook/${it.key}" }
        val body = zipBytes(wrapped)
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(200, status)
            assertTrue(text.contains("\"ok\":true"))
            assertEquals(1, library.imported.size)
        } finally {
            server.stop()
        }
    }

    @Test
    fun plainBinaryPostIs400NotDropped() {
        // NanoHTTPD percent-decodes non-multipart POST bodies, which dies
        // on binary zips; the server must answer 400, never drop the
        // connection (the real sender always uses multipart).
        val root = booksRoot()
        val body = zipBytes(validEntries())
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = post(
                server.listeningPort, code, sha256Hex(body), body, multipart = false
            )
            assertEquals(400, status)
            assertTrue(text.contains("bad-body"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun failedReplacementRestoresPreviousBundle() {
        val root = booksRoot()
        val first = zipBytes(validEntries())
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (one, _) = post(server.listeningPort, code, sha256Hex(first), first)
            assertEquals(200, one)
            val v1 = java.io.File(root, "wifi-book-1/manifest.json").readText()

            // New bytes, then the library write fails: the old bundle must
            // come back instead of the book disappearing.
            val entries = validEntries().toMutableMap()
            entries["manifest.json"] = String(entries.getValue("manifest.json"), Charsets.UTF_8)
                .replace("Wi-Fi Book", "Wi-Fi Book v2")
                .toByteArray(Charsets.UTF_8)
            val second = zipBytes(entries)
            library.failImport = true
            val (two, text) = post(server.listeningPort, code, sha256Hex(second), second)
            assertEquals(400, two)
            assertTrue(text.contains("library upsert failed"))
            assertEquals(v1, java.io.File(root, "wifi-book-1/manifest.json").readText())
            assertTrue(strayTemps(root).isEmpty())
            val backups = java.io.File(root).listFiles()
                ?.filter { it.name.startsWith(ReceivePipeline.BACKUP_PREFIX) } ?: emptyList()
            assertTrue(backups.isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun chunkedUploadWithoutLengthIs411() {
        val root = booksRoot()
        val body = zipBytes(validEntries())
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = post(
                server.listeningPort, code, sha256Hex(body), body, chunked = true
            )
            assertEquals(411, status)
            assertTrue(text.contains("length-required"))
            assertTrue(library.imported.isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun lowFreeSpaceIs507() {
        val root = booksRoot()
        val body = zipBytes(validEntries())
        val server = ReceiveServer(0, code, root, storage, library, freeSpace = { 0L })
        server.start()
        try {
            val (status, text) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(507, status)
            assertTrue(text.contains("insufficient-storage"))
            assertTrue(strayTemps(root).isEmpty())
            assertTrue(library.imported.isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun lowTempSpaceIs507() {
        val root = booksRoot()
        val body = zipBytes(validEntries())
        // 1.9x the zip passes a 1x rule but not the 2x NanoHTTPD needs (body temp plus part copy).
        val server = ReceiveServer(0, code, root, storage, library, tempFreeSpace = { body.size * 19L / 10L })
        server.start()
        try {
            val (status, text) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(507, status)
            assertTrue(text.contains("insufficient-storage"))
            assertTrue(text.contains("app cache"))
            assertTrue(strayTemps(root).isEmpty())
            assertTrue(library.imported.isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun unsafeChapterTextPathIsRejected() {
        val root = booksRoot()
        val entries = validEntries().toMutableMap()
        entries["manifest.json"] = String(entries.getValue("manifest.json"), Charsets.UTF_8)
            .replace("\"text\":\"text/ch001.json\"", "\"text\":\"../evil.json\"")
            .toByteArray(Charsets.UTF_8)
        val body = zipBytes(entries)
        val server = ReceiveServer(0, code, root, storage, library)
        server.start()
        try {
            val (status, text) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(400, status)
            assertTrue(text.contains("path escapes bundle"))
            assertTrue(strayTemps(root).isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun wrongCodeIsCappedAtTooManyAttempts() {
        val root = booksRoot()
        val server = ReceiveServer(0, code, root, storage, library, badCodeDelayMs = 0L)
        server.start()
        try {
            var last = 0
            for (i in 0..ReceiveServer.MAX_BAD_GUESSES) {
                last = post(server.listeningPort, "000000", null, ByteArray(0), multipart = false).first
            }
            assertEquals(429, last)
        } finally {
            server.stop()
        }
    }

    @Test
    fun parallelWrongGuessesNeverExceedCap() {
        val root = booksRoot()
        // A zero brake lets the requests serialize (the race never shows), so
        // this test keeps them overlapping with a 200 ms brake.
        val server = ReceiveServer(
            0, code, root, storage, library, badCodeDelayMs = 200L, maxConcurrent = 100
        )
        server.start()
        val pool = Executors.newFixedThreadPool(50)
        try {
            val go = CountDownLatch(1)
            val futures = (1..50).map {
                pool.submit(Callable {
                    go.await()
                    post(server.listeningPort, "000000", null, ByteArray(0), multipart = false).first
                })
            }
            go.countDown()
            val statuses = futures.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(ReceiveServer.MAX_BAD_GUESSES, statuses.count { it == 403 })
            assertEquals(50 - ReceiveServer.MAX_BAD_GUESSES, statuses.count { it == 429 })
        } finally {
            pool.shutdownNow()
            server.stop()
        }
    }

    @Test
    fun correctCodeRefusedAfterCap() {
        val root = booksRoot()
        val server = ReceiveServer(0, code, root, storage, library, badCodeDelayMs = 0L)
        server.start()
        try {
            repeat(ReceiveServer.MAX_BAD_GUESSES + 1) {
                post(server.listeningPort, "000000", null, ByteArray(0), multipart = false)
            }
            val body = zipBytes(validEntries())
            val (status, _) = post(server.listeningPort, code, sha256Hex(body), body)
            assertEquals(429, status)
            assertTrue(!java.io.File(root, "wifi-book-1").exists())
        } finally {
            server.stop()
        }
    }

    @Test
    fun receiveWaitsForTheSameBookLockAsImport() {
        val root = booksRoot()
        val body = zipBytes(validEntries())
        val zip = temp.newFile("held.zip").also { it.writeBytes(body) }
        val held = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val holder = Thread {
            runBlocking {
                ImportLocks.withBookLock("wifi-book-1") {
                    held.countDown()
                    release.await()
                }
            }
        }
        holder.start()
        held.await()
        var outcome: ReceiveOutcome? = null
        val receiver = Thread {
            outcome = runBlocking {
                ReceivePipeline.receive(zip, sha256Hex(body), root, storage, library)
            }
        }
        receiver.start()
        try {
            receiver.join(500)
            assertTrue("receive must wait for the book lock", receiver.isAlive)
            assertTrue(library.imported.isEmpty())
        } finally {
            release.complete(Unit)
        }
        receiver.join(10_000)
        holder.join(10_000)
        assertTrue(outcome is ReceiveOutcome.Imported)
    }

    @Test
    fun extraConnectionsBeyondTheCapAreClosed() {
        val root = booksRoot()
        val server = ReceiveServer(
            0, code, root, storage, library, badCodeDelayMs = 1500L, maxConcurrent = 1
        )
        server.start()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val first = pool.submit(Callable { post(server.listeningPort, "000000", null, ByteArray(0), multipart = false).first })
            Thread.sleep(300)
            val second = runCatching { post(server.listeningPort, "000000", null, ByteArray(0), multipart = false).first }
            assertTrue("second connection must be refused", second.isFailure)
            assertEquals(403, first.get(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
            server.stop()
        }
    }

    @Test
    fun uploadCapIsOneGiB() {
        assertEquals(1L shl 30, ReceiveServer.MAX_UPLOAD_BYTES)
    }

    @Test
    fun oversizeDeclaredLengthIsDetected() {
        assertTrue(ReceiveServer.oversizeDeclaredLength("${ReceiveServer.MAX_UPLOAD_BYTES + 1}"))
        assertTrue(!ReceiveServer.oversizeDeclaredLength("${ReceiveServer.MAX_UPLOAD_BYTES}"))
        assertTrue(!ReceiveServer.oversizeDeclaredLength(null))
        assertTrue(!ReceiveServer.oversizeDeclaredLength("not-a-number"))
    }

    @Test
    fun pairingCodeIsSixDigits() {
        val first = ReceiveServer.newPairingCode()
        val second = ReceiveServer.newPairingCode()
        assertTrue(first.matches(Regex("\\d{6}")))
        assertTrue(second.matches(Regex("\\d{6}")))
    }

    @Test
    fun codeCompareIsExact() {
        assertTrue(ReceiveServer.constantTimeEquals("123456", "123456"))
        assertTrue(!ReceiveServer.constantTimeEquals("123457", "123456"))
        assertTrue(!ReceiveServer.constantTimeEquals(null, "123456"))
    }

    @Test
    fun deviceIpNeverThrows() {
        val ip = ReceiveAddresses.deviceIpv4()
        if (ip != null) {
            assertTrue(ip.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}")))
        }
    }
}
