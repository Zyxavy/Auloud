package app.auloud.player.receive

import app.auloud.player.bundle.Manifest
import app.auloud.player.data.BookEntity
import app.auloud.player.data.LibraryRepository
import app.auloud.player.ingest.ImportLocks
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.tts.ModelPacks
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Goal #70: JVM protocol, validation, extraction, and atomic-install tests for
 * `POST /voice-pack` within the paired LAN receiver.
 */
class VoicePackReceiveTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class FakeLibrary : LibraryRepository {
        val imported = mutableListOf<Pair<String, Manifest>>()
        override fun books(): Flow<List<BookEntity>> = emptyFlow()
        override suspend fun importBundle(bundleDir: String, manifest: Manifest): Result<BookEntity> {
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
    private val code = "654321"

    private fun booksRoot(): File = temp.newFolder("Auloud")

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { String.format(Locale.US, "%02x", it) }

    private fun fileSpec(bytes: ByteArray): VerifiedFileSpec =
        VerifiedFileSpec(sizeBytes = bytes.size.toLong(), sha256 = sha256Hex(bytes))

    private fun zipBytes(
        entries: Map<String, ByteArray>,
        directories: List<String> = emptyList()
    ): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for (dir in directories) {
                val name = if (dir.endsWith("/")) dir else "$dir/"
                zip.putNextEntry(ZipEntry(name))
                zip.closeEntry()
            }
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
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
        path: String,
        pairingCode: String?,
        sha: String?,
        body: ByteArray,
        field: String = if (path == ReceiveServer.VOICE_PACK_PATH) "pack" else "bundle",
        filename: String = if (path == ReceiveServer.VOICE_PACK_PATH) "voice-pack.zip" else "bundle.zip",
        method: String = "POST",
        multipart: Boolean = true,
        chunked: Boolean = false
    ): Pair<Int, String> {
        val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            if (pairingCode != null) connection.setRequestProperty("X-Pairing-Code", pairingCode)
            if (sha != null) connection.setRequestProperty("X-Sha256", sha)
            if (method == "POST") {
                connection.doOutput = true
                if (chunked) connection.setChunkedStreamingMode(0)
                val payload = if (multipart) {
                    val boundary = "auloud-vp-test-boundary"
                    connection.setRequestProperty(
                        "Content-Type",
                        "multipart/form-data; boundary=$boundary"
                    )
                    multipartBody(boundary, field, filename, body)
                } else {
                    body
                }
                if (!chunked && payload.size > 1024 * 1024) connection.setFixedLengthStreamingMode(payload.size)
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

    private fun rawPost(port: Int, path: String, extraHeaders: String): Pair<Int, String> =
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            val head = "POST $path HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pairing-Code: $code\r\n" +
                "X-Sha256: ${sha256Hex(ByteArray(0))}\r\n$extraHeaders" +
                "Connection: close\r\n\r\n"
            socket.getOutputStream().write(head.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            val raw = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            raw.lineSequence().first().split(" ")[1].toInt() to raw.substringAfter("\r\n\r\n")
        }

    private data class SyntheticFixture(
        val piperSpec: VerifiedVoicePackSpec,
        val piperRequired: Map<String, ByteArray>,
        val piperOptional: Map<String, ByteArray>,
        val kittenSpec: VerifiedVoicePackSpec,
        val kittenRequired: Map<String, ByteArray>,
        val kittenOptional: Map<String, ByteArray>,
        val catalog: List<VerifiedVoicePackSpec>
    )

    private fun syntheticFixture(): SyntheticFixture {
        val espeak = linkedMapOf(
            "espeak-ng-data/en_dict" to "espeak-en-dict-v1".toByteArray(),
            "espeak-ng-data/phontab" to "espeak-phontab-v1".toByteArray(),
            "espeak-ng-data/lang/gmw/en-US" to "name english-us\n".toByteArray()
        )
        val espeakEntries = espeak.map { (rel, bytes) ->
            VerifiedVoicePacks.ExtractedFile(rel, bytes.size.toLong(), sha256Hex(bytes))
        }
        val espeakDigest = VerifiedVoicePacks.canonicalTreeDigest(espeakEntries)
        val espeakTotal = espeak.values.sumOf { it.size.toLong() }

        val piperModel = "synthetic-piper-lessac-onnx".toByteArray()
        val piperTokens = "a 0\nb 1\n".toByteArray()
        val piperJson = """{"audio":{"sample_rate":22050}}""".toByteArray()
        val piperCard = "Lessac card\n".toByteArray()
        val piperSpec = VerifiedVoicePackSpec(
            id = "vits-piper-en_US-lessac-medium",
            displayName = "Piper Lessac Medium",
            modelFileName = "en_US-lessac-medium.onnx",
            requiredFiles = mapOf(
                "en_US-lessac-medium.onnx" to fileSpec(piperModel),
                "tokens.txt" to fileSpec(piperTokens)
            ),
            optionalFiles = mapOf(
                "en_US-lessac-medium.onnx.json" to fileSpec(piperJson),
                "MODEL_CARD" to fileSpec(piperCard)
            ),
            espeakFileCount = espeak.size,
            espeakTotalBytes = espeakTotal,
            espeakCanonicalSha256 = espeakDigest
        )

        val kittenModel = "synthetic-kitten-nano-fp32-onnx".toByteArray()
        val kittenVoices = "synthetic-voices-bin".toByteArray()
        val kittenTokens = "x 0\ny 1\n".toByteArray()
        val kittenLicense = "Apache-2.0\n".toByteArray()
        val kittenReadme = "Kitten Nano FP32\n".toByteArray()
        val kittenSpec = VerifiedVoicePackSpec(
            id = "kitten-nano-en-v0_8-fp32",
            displayName = "Kitten Nano FP32",
            modelFileName = "model.fp32.onnx",
            requiredFiles = mapOf(
                "model.fp32.onnx" to fileSpec(kittenModel),
                "voices.bin" to fileSpec(kittenVoices),
                "tokens.txt" to fileSpec(kittenTokens)
            ),
            optionalFiles = mapOf(
                "LICENSE" to fileSpec(kittenLicense),
                "README.md" to fileSpec(kittenReadme)
            ),
            espeakFileCount = espeak.size,
            espeakTotalBytes = espeakTotal,
            espeakCanonicalSha256 = espeakDigest
        )

        return SyntheticFixture(
            piperSpec = piperSpec,
            piperRequired = linkedMapOf(
                "en_US-lessac-medium.onnx" to piperModel,
                "tokens.txt" to piperTokens
            ) + espeak,
            piperOptional = linkedMapOf(
                "en_US-lessac-medium.onnx.json" to piperJson,
                "MODEL_CARD" to piperCard
            ),
            kittenSpec = kittenSpec,
            kittenRequired = linkedMapOf(
                "model.fp32.onnx" to kittenModel,
                "voices.bin" to kittenVoices,
                "tokens.txt" to kittenTokens
            ) + espeak,
            kittenOptional = linkedMapOf(
                "LICENSE" to kittenLicense,
                "README.md" to kittenReadme
            ),
            catalog = listOf(piperSpec, kittenSpec)
        )
    }

    private fun stagingChildren(modelsRoot: File): List<String> =
        File(modelsRoot, VoicePackPipeline.STAGING_DIR_NAME)
            .listFiles()
            ?.map { it.name }
            ?: emptyList()

    private fun seedExistingBook(booksRoot: File, bookId: String = "existing-book-1"): File {
        val dir = File(booksRoot, bookId).apply { mkdirs() }
        File(dir, "manifest.json").writeText("""{"id":"$bookId","title":"Keep Me"}""")
        return dir
    }

    @Test
    fun disabledByDefaultReturns404AndWritesNothing() {
        val root = booksRoot()
        val fixture = syntheticFixture()
        val body = zipBytes(fixture.piperRequired)
        val server = ReceiveServer(
            port = 0,
            pairingCode = code,
            booksRoot = root.path,
            storage = storage,
            library = library,
            voicePackCatalog = fixture.catalog
        )
        server.start()
        try {
            val (status, text) = post(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                sha256Hex(body),
                body
            )
            assertEquals(404, status)
            assertTrue(text.contains("disabled"))
            assertFalse(File(root, ModelPacks.MODELS_DIR_NAME).exists())
        } finally {
            server.stop()
        }
    }

    @Test
    fun wrongCodeAndLockoutAreSharedBetweenBundleAndVoicePack() {
        val root = booksRoot()
        val fixture = syntheticFixture()
        val body = zipBytes(fixture.piperRequired)
        val server = ReceiveServer(
            port = 0,
            pairingCode = code,
            booksRoot = root.path,
            storage = storage,
            library = library,
            badCodeDelayMs = 0L,
            voicePacksEnabled = true,
            voicePackCatalog = fixture.catalog
        )
        server.start()
        try {
            // Half the bad guesses on /voice-pack, half on /bundle -> shared lockout.
            val half = ReceiveServer.MAX_BAD_GUESSES / 2
            repeat(half) {
                val (status, text) = post(
                    server.listeningPort,
                    ReceiveServer.VOICE_PACK_PATH,
                    "000000",
                    null,
                    ByteArray(0)
                )
                assertEquals(403, status)
                assertTrue(text.contains("bad-code"))
            }
            repeat(ReceiveServer.MAX_BAD_GUESSES - half) {
                val (status, _) = post(
                    server.listeningPort,
                    ReceiveServer.BUNDLE_PATH,
                    "000000",
                    null,
                    ByteArray(0)
                )
                assertEquals(403, status)
            }
            val (vpStatus, vpText) = post(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                sha256Hex(body),
                body
            )
            assertEquals(429, vpStatus)
            assertTrue(vpText.contains("too-many-attempts"))
            assertFalse(File(root, ModelPacks.MODELS_DIR_NAME).exists())
        } finally {
            server.stop()
        }
    }

    @Test
    fun missingNegativeAndOversizeContentLengthAreRejected() {
        val root = booksRoot()
        val fixture = syntheticFixture()
        val body = zipBytes(fixture.piperRequired)
        val server = ReceiveServer(
            port = 0,
            pairingCode = code,
            booksRoot = root.path,
            storage = storage,
            library = library,
            voicePacksEnabled = true,
            voicePackCatalog = fixture.catalog
        )
        server.start()
        try {
            val (chunkedStatus, chunkedText) = post(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                sha256Hex(body),
                body,
                chunked = true
            )
            assertEquals(411, chunkedStatus)
            assertTrue(chunkedText.contains("length-required"))

            val (negStatus, negText) = rawPost(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                "Content-Length: -1\r\n"
            )
            assertEquals(400, negStatus)
            assertTrue(negText.contains("bad-length"))

            val (bigStatus, bigText) = rawPost(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                "Content-Length: ${VoicePackPipeline.MAX_UPLOAD_BYTES + 1}\r\n"
            )
            assertEquals(413, bigStatus)
            assertTrue(bigText.contains("too-large"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun lowModelsAndCacheSpaceReturn507() {
        val root = booksRoot()
        val fixture = syntheticFixture()
        val body = zipBytes(fixture.piperRequired)

        val lowModels = ReceiveServer(
            port = 0,
            pairingCode = code,
            booksRoot = root.path,
            storage = storage,
            library = library,
            freeSpace = { 0L },
            voicePacksEnabled = true,
            voicePackCatalog = fixture.catalog
        )
        lowModels.start()
        try {
            val (status, text) = post(
                lowModels.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                sha256Hex(body),
                body
            )
            assertEquals(507, status)
            assertTrue(text.contains("models folder"))
        } finally {
            lowModels.stop()
        }

        val lowCache = ReceiveServer(
            port = 0,
            pairingCode = code,
            booksRoot = root.path,
            storage = storage,
            library = library,
            tempFreeSpace = { body.size * 19L / 10L },
            voicePacksEnabled = true,
            voicePackCatalog = fixture.catalog
        )
        lowCache.start()
        try {
            val (status, text) = post(
                lowCache.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                sha256Hex(body),
                body
            )
            assertEquals(507, status)
            assertTrue(text.contains("app cache"))
        } finally {
            lowCache.stop()
        }
    }

    @Test
    fun plainBinaryMissingPartMissingShaAndHashMismatchAreRejected() {
        val root = booksRoot()
        val fixture = syntheticFixture()
        val body = zipBytes(fixture.piperRequired)
        val server = ReceiveServer(
            port = 0,
            pairingCode = code,
            booksRoot = root.path,
            storage = storage,
            library = library,
            voicePacksEnabled = true,
            voicePackCatalog = fixture.catalog
        )
        server.start()
        try {
            val (plainStatus, plainText) = post(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                sha256Hex(body),
                body,
                multipart = false
            )
            assertEquals(400, plainStatus)
            assertTrue(plainText.contains("bad-body"))

            val (wrongFieldStatus, wrongFieldText) = post(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                sha256Hex(body),
                body,
                field = "bundle"
            )
            assertEquals(400, wrongFieldStatus)
            assertTrue(wrongFieldText.contains("empty-body"))

            val (noShaStatus, noShaText) = post(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                null,
                body
            )
            assertEquals(400, noShaStatus)
            assertTrue(noShaText.contains("missing-sha256"))

            val (badShaStatus, badShaText) = post(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                "00".repeat(32),
                body
            )
            assertEquals(409, badShaStatus)
            assertTrue(badShaText.contains("hash-mismatch"))
            assertTrue(stagingChildren(File(root, ModelPacks.MODELS_DIR_NAME)).isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun p3CatalogMatchesMeasuredDigestsAndRejectsUnverifiedPacks() {
        assertEquals(
            listOf("vits-piper-en_US-lessac-medium", "vits-piper-en_US-joe-medium", "kitten-nano-en-v0_8-fp32"),
            VerifiedVoicePacks.P3_CATALOG.map { it.id }
        )
        assertEquals(
            "4ba07d8549906668ee855fd9abf9faf66c5db74742712ff026a159f7277fca9f",
            VerifiedVoicePacks.LESSAC_MEDIUM.requiredFiles["en_US-lessac-medium.onnx"]?.sha256
        )
        assertEquals(
            "2174dbf67b58b7b50d7b65294f89c2c53c172834533519b853c579879a04cc22",
            VerifiedVoicePacks.NANO_FP32.requiredFiles["model.fp32.onnx"]?.sha256
        )
        assertEquals(
            "4fe5efbea8825c8efbbf21f2a8edc02595f1584f38426253106e418fab29021a",
            VerifiedVoicePacks.P3_ESPEAK_CANONICAL_SHA256
        )

        val root = booksRoot()
        val server = ReceiveServer(
            port = 0,
            pairingCode = code,
            booksRoot = root.path,
            storage = storage,
            library = library,
            voicePacksEnabled = true
        )
        server.start()
        try {
            // Unverified fake Lessac model rejected against real P3 catalog.
            val fakeLessac = zipBytes(
                mapOf(
                    "en_US-lessac-medium.onnx" to "not-the-real-lessac".toByteArray(),
                    "tokens.txt" to "a 0\n".toByteArray(),
                    "espeak-ng-data/en_dict" to "fake".toByteArray()
                )
            )
            val (fakeStatus, fakeText) = post(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                sha256Hex(fakeLessac),
                fakeLessac
            )
            assertEquals(400, fakeStatus)
            assertTrue(fakeText.contains("unverified-model"))

            // Unverified Nano INT8 model rejected by name before acceptance.
            val nanoInt8 = zipBytes(
                mapOf(
                    "model.int8.onnx" to "int8-weights".toByteArray(),
                    "voices.bin" to "voices".toByteArray(),
                    "tokens.txt" to "a 0\n".toByteArray(),
                    "espeak-ng-data/en_dict" to "fake".toByteArray()
                )
            )
            val (int8Status, int8Text) = post(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                sha256Hex(nanoInt8),
                nanoInt8
            )
            assertEquals(400, int8Status)
            assertTrue(int8Text.contains("unsupported-pack"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun localReferenceArchivesMatchTheProductionCatalog() {
        val path = System.getenv("AULOUD_REFERENCE_ZIPS") ?: return
        val root = booksRoot()
        val server = ReceiveServer(0, code, root.path, storage, library, voicePacksEnabled = true)
        server.start()
        try {
            for (name in listOf("piper", "nano-fp32")) {
                val bytes = File(path, "$name.zip").readBytes()
                val (status, reply) = post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(bytes), bytes)
                assertEquals(reply, 200, status)
            }
            val packs = ModelPacks.scan(listOf(File(root, ModelPacks.MODELS_DIR_NAME)))
            assertEquals(listOf(VerifiedVoicePacks.LESSAC_MEDIUM.id, VerifiedVoicePacks.NANO_FP32.id).sorted(), packs.map { it.label })
        } finally {
            server.stop()
        }
    }

    @Test
    fun verifiedPiperAndKittenPacksInstallAtomicallyAndDiscoverCleanly() {
        val root = booksRoot()
        val bookDir = seedExistingBook(root)
        val bookBefore = File(bookDir, "manifest.json").readText()
        val fixture = syntheticFixture()
        val settled = mutableListOf<VoicePackOutcome>()
        val server = ReceiveServer(
            port = 0,
            pairingCode = code,
            booksRoot = root.path,
            storage = storage,
            library = library,
            voicePacksEnabled = true,
            onVoicePackFinished = { settled.add(it) },
            voicePackCatalog = fixture.catalog
        )
        server.start()
        try {
            // 1. Flat Piper Lessac Medium pack (with optional metadata files).
            val piperZip = zipBytes(
                fixture.piperRequired + fixture.piperOptional,
                directories = listOf("espeak-ng-data/", "espeak-ng-data/lang/", "espeak-ng-data/lang/gmw/")
            )
            val (s1, b1) = post(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                sha256Hex(piperZip),
                piperZip
            )
            assertEquals(200, s1)
            assertTrue(b1.contains("\"ok\":true"))
            assertTrue(b1.contains("\"packId\":\"vits-piper-en_US-lessac-medium\""))
            assertFalse(b1.contains("\"updated\":true"))
            assertFalse(b1.contains("\"duplicate\":true"))

            // 2. Resend identical Piper pack -> Duplicate.
            val (s2, b2) = post(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                sha256Hex(piperZip),
                piperZip
            )
            assertEquals(200, s2)
            assertTrue(b2.contains("\"duplicate\":true"))

            // 3. Single-folder-wrapped Kitten Nano FP32 pack (inference files only).
            val kittenWrapped = fixture.kittenRequired.mapKeys { "nano-fp32/${it.key}" }
            val kittenZip = zipBytes(
                kittenWrapped,
                directories = listOf("nano-fp32/", "nano-fp32/espeak-ng-data/")
            )
            val (s3, b3) = post(
                server.listeningPort,
                ReceiveServer.VOICE_PACK_PATH,
                code,
                sha256Hex(kittenZip),
                kittenZip
            )
            assertEquals(200, s3)
            assertTrue(b3.contains("\"packId\":\"kitten-nano-en-v0_8-fp32\""))

            val modelsRoot = File(root, ModelPacks.MODELS_DIR_NAME)
            val discovered = ModelPacks.scan(ModelPacks.roots(root, null))
            assertEquals(
                listOf("kitten-nano-en-v0_8-fp32", "vits-piper-en_US-lessac-medium"),
                discovered.map { it.label }
            )
            assertTrue(ModelPacks.scanProblems(ModelPacks.roots(root, null)).isEmpty())
            assertTrue(stagingChildren(modelsRoot).isEmpty())
            assertEquals(bookBefore, File(bookDir, "manifest.json").readText())
            assertTrue(library.imported.isEmpty())
            assertEquals(3, settled.size)
            assertTrue(settled[0] is VoicePackOutcome.Installed)
            assertTrue(settled[1] is VoicePackOutcome.Duplicate)
            assertTrue(settled[2] is VoicePackOutcome.Installed)
        } finally {
            server.stop()
        }
    }

    @Test
    fun tamperedInferenceEspeakOrOptionalFilesAreRejected() {
        val root = booksRoot()
        val fixture = syntheticFixture()
        val server = ReceiveServer(
            port = 0,
            pairingCode = code,
            booksRoot = root.path,
            storage = storage,
            library = library,
            voicePacksEnabled = true,
            voicePackCatalog = fixture.catalog
        )
        server.start()
        try {
            val cases = listOf(
                "bad-digest" to (fixture.piperRequired + ("tokens.txt" to "tampered".toByteArray())),
                "bad-digest" to (fixture.kittenRequired + ("voices.bin" to "tampered".toByteArray())),
                "bad-digest" to (fixture.piperRequired + ("MODEL_CARD" to "tampered".toByteArray())),
                "bad-espeak-data" to (fixture.piperRequired + ("espeak-ng-data/en_dict" to "tampered".toByteArray())),
                "bad-espeak-data" to (fixture.piperRequired + ("espeak-ng-data/extra_file" to "evil".toByteArray())),
                "bad-espeak-data" to (fixture.piperRequired - "espeak-ng-data/phontab"),
                "missing-file" to (fixture.kittenRequired - "voices.bin"),
                "missing-file" to fixture.piperRequired.filterKeys { !it.startsWith("espeak-ng-data/") }
            )
            for ((expectedRule, entries) in cases) {
                val zip = zipBytes(entries)
                val (status, text) = post(
                    server.listeningPort,
                    ReceiveServer.VOICE_PACK_PATH,
                    code,
                    sha256Hex(zip),
                    zip
                )
                assertEquals("Expected 400 for $expectedRule, got $text", 400, status)
                assertTrue("Expected $expectedRule in $text", text.contains(expectedRule))
            }
            val modelsRoot = File(root, ModelPacks.MODELS_DIR_NAME)
            assertTrue(ModelPacks.scan(listOf(modelsRoot)).isEmpty())
            assertTrue(stagingChildren(modelsRoot).isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun extraModelUnexpectedFilesUnexpectedDirAndTwoPacksAreRejected() {
        val root = booksRoot()
        val fixture = syntheticFixture()
        val server = ReceiveServer(
            port = 0,
            pairingCode = code,
            booksRoot = root.path,
            storage = storage,
            library = library,
            voicePacksEnabled = true,
            voicePackCatalog = fixture.catalog
        )
        server.start()
        try {
            // Extra .onnx model alongside a verified pack.
            val extraModelZip = zipBytes(fixture.piperRequired + ("extra.onnx" to "x".toByteArray()))
            val (s1, t1) = post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(extraModelZip), extraModelZip)
            assertEquals(400, s1)
            assertTrue(t1.contains("extra-model"))

            // Two verified packs combined in one zip.
            val twoPacks = fixture.piperRequired.mapKeys { "piper/${it.key}" } +
                fixture.kittenRequired.mapKeys { "kitten/${it.key}" }
            val twoPacksZip = zipBytes(twoPacks)
            val (s2, t2) = post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(twoPacksZip), twoPacksZip)
            assertEquals(400, s2)
            assertTrue(t2.contains("extra-model"))

            // Unexpected pack.json on Kitten (could forge speaker count).
            val forgedPackJson = zipBytes(fixture.kittenRequired + ("pack.json" to """{"speakers":999}""".toByteArray()))
            val (s3, t3) = post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(forgedPackJson), forgedPackJson)
            assertEquals(400, s3)
            assertTrue(t3.contains("unexpected-file"))

            // Unexpected extra text file.
            val extraTxt = zipBytes(fixture.piperRequired + ("notes.txt" to "hi".toByteArray()))
            val (s4, t4) = post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(extraTxt), extraTxt)
            assertEquals(400, s4)
            assertTrue(t4.contains("unexpected-file"))

            // Unexpected empty directory.
            val strayDir = zipBytes(fixture.piperRequired, directories = listOf("empty-dir/"))
            val (s5, t5) = post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(strayDir), strayDir)
            assertEquals(400, s5)
            assertTrue(t5.contains("unexpected-dir"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun boundedExtractionRejectsTraversalDuplicatePathsTooManyEntriesAndZipBomb() {
        val root = booksRoot()
        val fixture = syntheticFixture()
        val server = ReceiveServer(
            port = 0,
            pairingCode = code,
            booksRoot = root.path,
            storage = storage,
            library = library,
            voicePacksEnabled = true,
            voicePackCatalog = fixture.catalog
        )
        server.start()
        try {
            // Traversal and illegal paths.
            val badPaths = listOf(
                "../evil.txt",
                "espeak-ng-data/../../evil.txt",
                "/etc/passwd",
                "C:evil.txt",
                "espeak-ng-data\\en_dict",
                "./tokens.txt"
            )
            for (badPath in badPaths) {
                val zip = zipBytes(mapOf(badPath to "x".toByteArray()))
                val (status, text) = post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(zip), zip)
                assertEquals("Expected 400 for $badPath", 400, status)
                assertTrue(
                    "Expected traversal/entry error for $badPath: $text",
                    text.contains("path-escape") || text.contains("bad-entry")
                )
            }

            // Exact duplicate path in zip local headers.
            val baseDup = zipBytes(
                fixture.piperRequired + ("tokens.txX" to "override".toByteArray())
            )
            val dupBytes = replaceAsciiBytes(baseDup, "tokens.txX", "tokens.txt")
            val (dupStatus, dupText) = post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(dupBytes), dupBytes)
            assertEquals(400, dupStatus)
            assertTrue(dupText.contains("duplicate-path"))

            // Case-insensitive duplicate path.
            val caseDup = zipBytes(fixture.piperRequired + ("TOKENS.TXT" to "dup".toByteArray()))
            val (caseStatus, caseText) = post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(caseDup), caseDup)
            assertEquals(400, caseStatus)
            assertTrue(caseText.contains("duplicate-path"))

            // File colliding with directory prefix.
            val collideZip = zipBytes(
                mapOf(
                    "espeak-ng-data" to "not-a-dir".toByteArray(),
                    "espeak-ng-data/en_dict" to "dict".toByteArray()
                )
            )
            val (colStatus, colText) = post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(collideZip), collideZip)
            assertEquals(400, colStatus)
            assertTrue(colText.contains("duplicate-path"))

            // Entry count cap (MAX_ZIP_ENTRIES + 1).
            val manyEntries = (1..(VoicePackPipeline.MAX_ZIP_ENTRIES + 1))
                .associate { "espeak-ng-data/f$it" to byteArrayOf(1) }
            val manyZip = zipBytes(manyEntries)
            val (manyStatus, manyText) = post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(manyZip), manyZip)
            assertEquals(400, manyStatus)
            assertTrue(manyText.contains("too-many-files"))

            // Zip bomb: 129 MiB of zeros compresses to ~130 KiB and trips MAX_TOTAL_BYTES.
            val bombZip = zipBombBytes(VoicePackPipeline.MAX_TOTAL_BYTES + 1024L * 1024L)
            val (bombStatus, bombText) = post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(bombZip), bombZip)
            assertEquals(400, bombStatus)
            assertTrue(bombText.contains("too-large"))

            assertTrue(stagingChildren(File(root, ModelPacks.MODELS_DIR_NAME)).isEmpty())
            assertFalse(File(root, "evil.txt").exists())
        } finally {
            server.stop()
        }
    }

    @Test
    fun existingLocalFilesAreNeverReplacedByAnUpload() {
        val root = booksRoot()
        val modelsDir = File(root, ModelPacks.MODELS_DIR_NAME).apply { mkdirs() }
        val fixture = syntheticFixture()
        val packDir = File(modelsDir, fixture.piperSpec.id).apply { mkdirs() }
        File(packDir, "en_US-lessac-medium.onnx").writeText("corrupt-old-bytes")

        // Stale staging temp left by a prior crash must be invisible to ModelPacks.scan.
        val staleTemp = File(modelsDir, "${VoicePackPipeline.STAGING_DIR_NAME}/${VoicePackPipeline.TEMP_PREFIX}deadbeef").apply { mkdirs() }
        File(staleTemp, "en_US-lessac-medium.onnx").writeText("half-extracted")
        assertEquals(listOf(fixture.piperSpec.id), ModelPacks.scan(listOf(modelsDir)).map { it.label })

        val zipFile = temp.newFile("piper.zip").apply { writeBytes(zipBytes(fixture.piperRequired)) }
        val zipSha = sha256Hex(zipFile.readBytes())

        val result = runBlocking {
            VoicePackPipeline.receive(zipFile, zipSha, modelsDir.path, storage, fixture.catalog)
        }
        assertTrue(result is VoicePackOutcome.Failed)
        assertEquals("corrupt-old-bytes", File(packDir, "en_US-lessac-medium.onnx").readText())
        assertTrue(staleTemp.isDirectory)
    }

    @Test
    fun bookPushCannotOverwriteModelsAndVoicePackRefusesBookManifestDir() {
        val root = booksRoot()
        val fixture = syntheticFixture()
        val server = ReceiveServer(
            port = 0,
            pairingCode = code,
            booksRoot = root.path,
            storage = storage,
            library = library,
            voicePacksEnabled = true,
            voicePackCatalog = fixture.catalog
        )
        server.start()
        try {
            val packZip = zipBytes(fixture.piperRequired)
            assertEquals(
                200,
                post(server.listeningPort, ReceiveServer.VOICE_PACK_PATH, code, sha256Hex(packZip), packZip).first
            )

            // Malicious book bundle with id="models" must be rejected without touching Auloud/models.
            val evilBookManifest = """
                {"spec_version":"1.0","id":"models","title":"Evil","type":"epub",
                 "audio":{"format":"mp3","channels":1,"sample_rate":24000,"bitrate_kbps":64,"cbr":true},
                 "voices":{"narrator":{"engine":"kokoro","voice":"af_heart","speed":1.0,"pitch":1.0}},
                 "chapters":[{"index":1,"title":"Ch 1","audio":"audio/ch001.mp3",
                              "text":"text/ch001.json","duration_ms":1000}]}
            """.trimIndent().toByteArray()
            val evilBookText = """
                {"spec_version":"1.0","chapter":1,"title":"Ch 1","duration_ms":1000,
                 "blocks":[{"id":1,"type":"para","sentences":[
                   {"sid":1,"speaker":"narrator","start_ms":0,"end_ms":1000,"text":"Hi."}]}]}
            """.trimIndent().toByteArray()
            val evilBookZip = zipBytes(
                mapOf(
                    "manifest.json" to evilBookManifest,
                    "text/ch001.json" to evilBookText,
                    "audio/ch001.mp3" to byteArrayOf(0x49, 0x44, 0x33, 0x21)
                )
            )
            val (bookStatus, bookText) = post(
                server.listeningPort,
                ReceiveServer.BUNDLE_PATH,
                code,
                sha256Hex(evilBookZip),
                evilBookZip
            )
            assertEquals(400, bookStatus)
            assertTrue(bookText.contains("bad-id"))
            assertTrue(File(root, "models/${fixture.piperSpec.id}/en_US-lessac-medium.onnx").isFile)

            // VoicePackPipeline refuses if modelsRoot itself holds a book manifest.
            val bookAsModels = seedExistingBook(root, "book-folder")
            val zipFile = temp.newFile("vp-book-guard.zip").apply { writeBytes(packZip) }
            val outcome = runBlocking {
                VoicePackPipeline.receive(zipFile, sha256Hex(packZip), bookAsModels.path, storage, fixture.catalog)
            }
            assertTrue(outcome is VoicePackOutcome.Failed)
            assertTrue((outcome as VoicePackOutcome.Failed).problems.any { it.contains("unsafe-target") })
            assertTrue(File(bookAsModels, "manifest.json").isFile)
        } finally {
            server.stop()
        }
    }

    @Test
    fun concurrentVoicePackReceivesSerializeOnPackLock() {
        val root = booksRoot()
        val modelsDir = File(root, ModelPacks.MODELS_DIR_NAME)
        val fixture = syntheticFixture()
        val zipFile = temp.newFile("locked-pack.zip").apply {
            writeBytes(zipBytes(fixture.piperRequired))
        }
        val zipSha = sha256Hex(zipFile.readBytes())
        val held = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val holder = Thread {
            runBlocking {
                ImportLocks.withBookLock("voice-pack:${fixture.piperSpec.id}") {
                    held.countDown()
                    release.await()
                }
            }
        }
        holder.start()
        held.await()

        var outcome: VoicePackOutcome? = null
        val receiver = Thread {
            outcome = runBlocking {
                VoicePackPipeline.receive(zipFile, zipSha, modelsDir.path, storage, fixture.catalog)
            }
        }
        receiver.start()
        try {
            receiver.join(400)
            assertTrue("voice pack receive must wait for its pack lock", receiver.isAlive)
            assertFalse(File(modelsDir, fixture.piperSpec.id).exists())
        } finally {
            release.complete(Unit)
        }
        receiver.join(10_000)
        holder.join(10_000)
        assertTrue(outcome is VoicePackOutcome.Installed)
    }

    private fun replaceAsciiBytes(source: ByteArray, target: String, replacement: String): ByteArray {
        val find = target.toByteArray(Charsets.US_ASCII)
        val put = replacement.toByteArray(Charsets.US_ASCII)
        require(find.size == put.size)
        val out = source.copyOf()
        var i = 0
        while (i <= out.size - find.size) {
            var match = true
            for (j in find.indices) {
                if (out[i + j] != find[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                System.arraycopy(put, 0, out, i, put.size)
                i += find.size
            } else {
                i++
            }
        }
        return out
    }

    private fun zipBombBytes(uncompressedBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.setLevel(Deflater.BEST_SPEED)
            zip.putNextEntry(ZipEntry("en_US-lessac-medium.onnx"))
            val zeros = ByteArray(64 * 1024)
            var remaining = uncompressedBytes
            while (remaining > 0) {
                val chunk = minOf(remaining, zeros.size.toLong()).toInt()
                zip.write(zeros, 0, chunk)
                remaining -= chunk
            }
            zip.closeEntry()
        }
        return out.toByteArray()
    }
}
