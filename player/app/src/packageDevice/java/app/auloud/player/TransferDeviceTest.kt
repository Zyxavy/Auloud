package app.auloud.player

import android.app.Instrumentation
import android.os.Bundle
import android.os.Debug
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.AuloudDatabase
import app.auloud.player.data.BookEntity
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.RoomLibraryRepository
import app.auloud.player.receive.ReceiveOutcome
import app.auloud.player.receive.ReceivePipeline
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

class TransferDeviceTest {
    @Test
    fun pairedUploads() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val context = runner.targetContext
        val code = InstrumentationRegistry.getArguments().getString("pairing")
        assumeTrue(context.packageName == "app.auloud.player.packbench" && code != null)
        require(code != null && code.matches(Regex("[0-9]{6}")))
        val root = File(context.cacheDir, "transfer-${UUID.randomUUID()}")
        check(root.mkdir())
        val storage = FileBundleStorage()
        val db = Room.databaseBuilder(context, AuloudDatabase::class.java, File(root, "test.db").path).build()
        val repository = RoomLibraryRepository(db.bookDao(), storage)
        val completed = LinkedBlockingQueue<ReceiveOutcome>()
        var start = 0L
        var receipt = 0L
        var registration = 0L
        val library = object : LibraryRepository by repository {
            override suspend fun importBundle(bundleDir: String, manifest: Manifest): Result<BookEntity> {
                val before = System.nanoTime()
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
            val archive = File(context.cacheDir, "p9.zip")
            val digest = requireNotNull(InstrumentationRegistry.getArguments().getString("sha256"))
            try {
                val sizes = listOf(8, 32, 64, 128)
                repeat(21) { trial ->
                    val round = (trial - 1) / sizes.size
                    val order = if (round % 2 == 0) sizes else sizes.reversed()
                    val kib = if (trial == 0) 8 else order[(trial - 1) % sizes.size]
                    val row = JSONObject().put("trial", trial).put("buffer_kib", kib)
                    runBlocking {
                        val outcome = ReceivePipeline.receiveMeasured(
                            archive, digest, root.path, storage, repository, kib * 1024
                        ) { times ->
                            row.put("hash_ns", times.hashNs).put("unpack_ns", times.unpackNs)
                                .put("validate_ns", times.validateNs).put("register_ns", times.registerNs)
                        }
                        check(outcome is ReceiveOutcome.Imported && !outcome.updated) { outcome.toString() }
                        row.put("pss_kb", Debug.getPss())
                        repository.deleteBook(outcome.bookId).getOrThrow()
                    }
                    report("P9_LOCAL $row")
                }
            } finally {
                archive.delete()
            }
            server.start()
            report("P9_PORT ${server.listeningPort}")
            repeat(21) { trial ->
                val outcome = completed.poll(45, TimeUnit.SECONDS)
                check(outcome is ReceiveOutcome.Imported && !outcome.updated) { "Upload $trial failed: $outcome" }
                check(registration in 1..receipt)
                val row = JSONObject().put("trial", trial).put("receipt_ns", receipt)
                    .put("registration_ns", registration).put("pss_kb", Debug.getPss())
                runBlocking { repository.deleteBook(outcome.bookId).getOrThrow() }
                report("P9_UPLOAD $row")
            }
        } finally {
            server.stop()
            db.close()
            check(root.deleteRecursively())
        }
    }
}
