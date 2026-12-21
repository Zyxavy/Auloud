package app.auloud.player

import android.app.Instrumentation
import android.os.Bundle
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.AuloudDatabase
import app.auloud.player.data.BookEntity
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.RoomLibraryRepository
import app.auloud.player.receive.ReceiveOutcome
import app.auloud.player.receive.ReceiveServer
import app.auloud.player.storage.FileBundleStorage
import java.io.File
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

class P15TransferTest {
    @Test
    fun pairedUploads() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val context = runner.targetContext
        val args = InstrumentationRegistry.getArguments()
        val code = args.getString("pairing")
        assumeTrue(context.packageName == "app.auloud.player.packbench" && code != null)
        require(code != null && code.matches(Regex("[0-9]{6}")))
        val count = requireNotNull(args.getString("uploads")).toInt()
        val root = File(context.cacheDir, "p15-${UUID.randomUUID()}")
        check(root.mkdir())
        val storage = FileBundleStorage()
        val db = Room.databaseBuilder(context, AuloudDatabase::class.java, File(root, "test.db").path).build()
        val repository = RoomLibraryRepository(db.bookDao(), storage)
        val completed = LinkedBlockingQueue<ReceiveOutcome>()
        var start = 0L
        var receipt = 0L
        var beforeRegistration = 0L
        var registration = 0L
        val library = object : LibraryRepository by repository {
            override suspend fun importBundle(bundleDir: String, manifest: Manifest): Result<BookEntity> {
                val before = System.nanoTime()
                beforeRegistration = before - start
                return repository.importBundle(bundleDir, manifest).also {
                    registration = System.nanoTime() - before
                }
            }
        }
        val server = ReceiveServer(
            0, code, root.path, storage, library,
            onReceiveStarted = { start = System.nanoTime() },
            onReceiveFinished = {
                receipt = System.nanoTime() - start
                completed.add(it)
            },
            maxConcurrent = 1
        )
        fun report(line: String) = runner.sendStatus(0, Bundle().apply {
            putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n$line\n")
        })
        try {
            server.start()
            report("P15_PORT ${server.listeningPort}")
            repeat(count) { trial ->
                val outcome = completed.poll(90, TimeUnit.SECONDS)
                check(outcome is ReceiveOutcome.Imported && !outcome.updated) { "Upload $trial failed: $outcome" }
                check(beforeRegistration > 0 && registration > 0 && beforeRegistration + registration <= receipt)
                val row = JSONObject().put("trial", trial).put("receipt_ns", receipt)
                    .put("pre_registration_ns", beforeRegistration).put("registration_ns", registration)
                runBlocking {
                    val book = requireNotNull(repository.book(outcome.bookId))
                    val dir = File(book.bundlePath)
                    val manifest = BundleParser.parse(dir).getOrThrow()
                    check(manifest.id == book.id && book.durationMs > 0 && !book.isMissing)
                    val source = requireNotNull(manifest.source)
                    val omitted = source.omitted == true
                    check(File(dir, "source").exists() != omitted)
                    row.put("book_id", book.id).put("source_sha256", source.sha256)
                        .put("codec", requireNotNull(manifest.audio).format)
                        .put("policy", if (omitted) "omitted" else "included")
                    repository.deleteBook(book.id).getOrThrow()
                    check(repository.book(book.id) == null && !dir.exists())
                }
                report("P15_UPLOAD $row")
            }
        } finally {
            server.stop()
            db.close()
            check(root.deleteRecursively())
        }
    }
}
