package app.auloud.player.tts

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SqliteSpeechCacheTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        tempDir = File(context.cacheDir, "speech-cache-test-${UUID.randomUUID()}")
        assertTrue(tempDir.mkdirs())
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun roundTripExactFloat32EmptyLargeBlobAndOverwrite() {
        val dbFile = File(tempDir, "roundtrip.db")
        SqliteSpeechCache(dbFile, maxBytes = 16L * 1024 * 1024).use { cache ->
            val special = SynthesizedAudio(
                sampleRateHz = 24_000,
                samples = floatArrayOf(
                    -1.0f,
                    -0.0f,
                    0.0f,
                    0.1234567f,
                    -0.9876543f,
                    1.0f,
                    Float.MIN_VALUE,
                    Float.MAX_VALUE,
                ),
            )
            cache.put("book-1", "k-special", special)
            assertExactAudio(special, cache.get("book-1", "k-special"))

            val empty = SynthesizedAudio(sampleRateHz = 22_050, samples = FloatArray(0))
            cache.put("book-1", "k-empty", empty)
            assertExactAudio(empty, cache.get("book-1", "k-empty"))

            // 700,000 float32 samples = 2.8 MB, exceeding Android's 2 MiB CursorWindow limit.
            val large = makeAudio(sampleRateHz = 24_000, sampleCount = 700_000, seed = 7)
            cache.put("book-1", "k-large", large)
            assertExactAudio(large, cache.get("book-1", "k-large"))

            val replacement = makeAudio(sampleRateHz = 16_000, sampleCount = 128, seed = 99)
            cache.put("book-1", "k-special", replacement)
            assertExactAudio(replacement, cache.get("book-1", "k-special"))

            cache.put("book-1", "k-invalid", SynthesizedAudio(sampleRateHz = 0, samples = floatArrayOf(0.5f)))
            assertNull(cache.get("book-1", "k-invalid"))
        }
    }

    @Test
    fun doesNotOpenDatabaseOnMainThread() {
        val dbFile = File(tempDir, "main-thread.db")
        val audio = makeAudio(sampleRateHz = 22_050, sampleCount = 256, seed = 1)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var cache: SqliteSpeechCache
        var mainThreadResult: SynthesizedAudio? = audio

        instrumentation.runOnMainSync {
            cache = SqliteSpeechCache(dbFile)
            assertFalse(dbFile.exists())
            cache.put("book-1", "k1", audio)
            mainThreadResult = cache.get("book-1", "k1")
        }

        try {
            assertNull(mainThreadResult)
            assertFalse(dbFile.exists())

            cache.put("book-1", "k1", audio)
            assertTrue(dbFile.exists())
            assertExactAudio(audio, cache.get("book-1", "k1"))
        } finally {
            cache.close()
        }
    }

    @Test
    fun removeBookDeletesOnlyTargetBookAndReclaimsBudget() {
        val dbFile = File(tempDir, "delete-book.db")
        val sampleCount = 4_096 // 16 KiB payload per entry
        val budget = 40L * 1024 // fits 2 entries, not 3
        val a1 = makeAudio(24_000, sampleCount, seed = 1)
        val b1 = makeAudio(24_000, sampleCount, seed = 2)
        val c1 = makeAudio(24_000, sampleCount, seed = 3)

        SqliteSpeechCache(dbFile, maxBytes = budget).use { cache ->
            cache.put("book-a", "k1", a1)
            cache.put("book-b", "k1", b1)

            cache.removeBook("book-a")
            assertNull(cache.get("book-a", "k1"))
            assertExactAudio(b1, cache.get("book-b", "k1"))

            // Budget reclaimed from book-a allows book-c without evicting book-b.
            cache.put("book-c", "k1", c1)
            assertExactAudio(b1, cache.get("book-b", "k1"))
            assertExactAudio(c1, cache.get("book-c", "k1"))
        }
    }

    @Test
    fun globalByteBoundedLruEvictsOldestAcrossBooksAndSkipsOversized() {
        val dbFile = File(tempDir, "lru.db")
        val sampleCount = 4_096 // 16 KiB payload per entry
        val budget = 40L * 1024 // fits 2 entries, not 3
        val a = makeAudio(24_000, sampleCount, seed = 10)
        val b = makeAudio(24_000, sampleCount, seed = 20)
        val c = makeAudio(24_000, sampleCount, seed = 30)
        val huge = makeAudio(24_000, sampleCount = 16_384, seed = 40) // 64 KiB > 40 KiB budget

        SqliteSpeechCache(dbFile, maxBytes = budget).use { cache ->
            cache.put("book-a", "k1", a)
            cache.put("book-b", "k2", b)

            // Refresh book-a so book-b becomes least recently used.
            assertExactAudio(a, cache.get("book-a", "k1"))

            cache.put("book-c", "k3", c)
            assertNull(cache.get("book-b", "k2"))
            assertExactAudio(a, cache.get("book-a", "k1"))
            assertExactAudio(c, cache.get("book-c", "k3"))

            // Oversized put for a new key is skipped.
            cache.put("book-d", "k-huge", huge)
            assertNull(cache.get("book-d", "k-huge"))

            // Oversized put for an existing key removes the stale cached value.
            cache.put("book-a", "k1", huge)
            assertNull(cache.get("book-a", "k1"))
            assertExactAudio(c, cache.get("book-c", "k3"))
        }
    }

    @Test
    fun reopenPersistsEntriesAndPreservesLruOrder() {
        val dbFile = File(tempDir, "reopen.db")
        val sampleCount = 4_096 // 16 KiB payload
        val budget = 40L * 1024 // fits 2 entries, not 3
        val a = makeAudio(24_000, sampleCount, seed = 1)
        val b = makeAudio(24_000, sampleCount, seed = 2)
        val c = makeAudio(24_000, sampleCount, seed = 3)

        SqliteSpeechCache(dbFile, maxBytes = budget).use { cache ->
            cache.put("book-1", "a", a)
            cache.put("book-1", "b", b)
            assertExactAudio(a, cache.get("book-1", "a"))
        }

        SqliteSpeechCache(dbFile, maxBytes = budget).use { reopened ->
            // Immediately inserting "c" after reopen must evict "b", proving persisted LRU order.
            reopened.put("book-1", "c", c)
            assertNull(reopened.get("book-1", "b"))
            assertExactAudio(a, reopened.get("book-1", "a"))
            assertExactAudio(c, reopened.get("book-1", "c"))
        }
    }

    @Test
    fun concurrentReadersWithWriterAndDeletionStayConsistent() {
        val dbFile = File(tempDir, "concurrent.db")
        val v1 = makeAudio(24_000, sampleCount = 90_000, seed = 11) // 360 KiB (multi-chunk)
        val v2 = makeAudio(22_050, sampleCount = 90_000, seed = 22)
        val transient = makeAudio(24_000, sampleCount = 8_192, seed = 33)

        val cache = SqliteSpeechCache(dbFile, maxBytes = 4L * 1024 * 1024)
        cache.put("shared", "k1", v1)
        cache.put("shared", "k2", v2)
        cache.put("ephemeral", "e1", transient)

        val readerCount = 6
        val pool = Executors.newFixedThreadPool(readerCount + 1)
        val start = CountDownLatch(1)
        val stop = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)

        try {
            val futures = ArrayList<java.util.concurrent.Future<*>>(readerCount + 1)
            repeat(readerCount) { idx ->
                futures.add(
                    pool.submit {
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            var iter = 0
                            while (!stop.get() && iter < 80) {
                                iter++
                                val key = if ((iter + idx) % 2 == 0) "k1" else "k2"
                                val got = cache.get("shared", key)
                                if (got != null) {
                                    val valid = got == v1 || got == v2
                                    assertTrue("Observed torn or corrupted audio on $key", valid)
                                }
                                val e = cache.get("ephemeral", "e1")
                                if (e != null) {
                                    assertExactAudio(transient, e)
                                }
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                        }
                    },
                )
            }

            futures.add(
                pool.submit {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        for (round in 0 until 20) {
                            val next = if (round % 2 == 0) v2 else v1
                            cache.put("shared", "k1", next)
                            cache.put("ephemeral", "e1", transient)
                            if (round % 4 == 0) {
                                cache.removeBook("ephemeral")
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        stop.set(true)
                    }
                },
            )

            start.countDown()
            for (future in futures) {
                future.get(30, TimeUnit.SECONDS)
            }
            failure.get()?.let { throw AssertionError("Concurrent access failed", it) }
        } finally {
            stop.set(true)
            cache.close()
            pool.shutdownNow()
        }

        // Operations after close return misses / no-ops safely.
        assertNull(cache.get("shared", "k1"))
        cache.put("shared", "k3", transient)
        cache.removeBook("shared")
    }

    @Test
    fun corruptFilePayloadAndIncompleteEntryRecoverCleanly() {
        val fresh = makeAudio(24_000, sampleCount = 512, seed = 5)
        val multiChunk = makeAudio(24_000, sampleCount = 90_000, seed = 8) // 360 KiB = 2 chunks

        // 1. Corrupt non-SQLite file on disk.
        val garbageFile = File(tempDir, "garbage.db")
        garbageFile.writeBytes("corrupt-not-a-sqlite-database".toByteArray())
        SqliteSpeechCache(garbageFile).use { cache ->
            assertNull(cache.get("book-1", "k1"))
            cache.put("book-1", "k1", fresh)
            assertExactAudio(fresh, cache.get("book-1", "k1"))
        }

        // 2. Corrupt BLOB payload (bit flip detected via CRC32).
        val tamperedFile = File(tempDir, "tampered.db")
        SqliteSpeechCache(tamperedFile).use { cache ->
            cache.put("book-1", "k1", fresh)
        }
        SQLiteDatabase.openDatabase(tamperedFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            val blob = raw.rawQuery("SELECT data FROM speech_chunks LIMIT 1", null).use { c ->
                assertTrue(c.moveToFirst())
                c.getBlob(0)
            }
            blob[0] = (blob[0].toInt() xor 0xFF).toByte()
            raw.execSQL("UPDATE speech_chunks SET data = ?", arrayOf<Any>(blob))
        }
        SqliteSpeechCache(tamperedFile).use { cache ->
            assertNull(cache.get("book-1", "k1"))
            cache.put("book-1", "k1", fresh)
            assertExactAudio(fresh, cache.get("book-1", "k1"))
        }

        // 3. Incomplete entry (missing chunk) plus orphan chunk row.
        val incompleteFile = File(tempDir, "incomplete.db")
        SqliteSpeechCache(incompleteFile).use { cache ->
            cache.put("book-1", "k-multi", multiChunk)
        }
        SQLiteDatabase.openDatabase(incompleteFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            assertEquals(1, raw.delete("speech_chunks", "seq = ?", arrayOf("1")))
            raw.execSQL(
                "INSERT INTO speech_chunks(entry_id, seq, data) VALUES (?, ?, ?)",
                arrayOf<Any>(999_999L, 0, ByteArray(16)),
            )
        }
        SqliteSpeechCache(incompleteFile).use { cache ->
            assertNull(cache.get("book-1", "k-multi"))
            cache.put("book-1", "k-multi", multiChunk)
            assertExactAudio(multiChunk, cache.get("book-1", "k-multi"))
        }
    }

    @Test
    fun diskFullAndIoFailureHandledAsMissOrNoOp() {
        val dbFile = File(tempDir, "full.db")
        val small = makeAudio(24_000, sampleCount = 256, seed = 3) // 1 KiB
        val tooLargeForPages = makeAudio(24_000, sampleCount = 128_000, seed = 4) // 512 KiB

        SqliteSpeechCache(
            file = dbFile,
            maxBytes = 4L * 1024 * 1024,
            configureDb = { db ->
                val currentPages = db.rawQuery("PRAGMA page_count", null).use { c ->
                    if (c.moveToFirst()) c.getLong(0) else 10L
                }
                val limit = currentPages + 8L
                db.rawQuery("PRAGMA max_page_count = $limit", null).use { it.moveToFirst() }
            },
        ).use { cache ->
            cache.put("book-1", "small", small)
            assertExactAudio(small, cache.get("book-1", "small"))

            // Triggers SQLiteFullException; must degrade to no-op and keep prior entry intact.
            cache.put("book-1", "large", tooLargeForPages)
            assertNull(cache.get("book-1", "large"))
            assertExactAudio(small, cache.get("book-1", "small"))
        }

        // Unwritable path (existing directory instead of file) degrades to miss / no-op.
        val directoryPath = File(tempDir, "not-a-file")
        assertTrue(directoryPath.mkdirs())
        SqliteSpeechCache(directoryPath).use { cache ->
            cache.put("book-1", "k1", small)
            assertNull(cache.get("book-1", "k1"))
            cache.removeBook("book-1")
        }
    }

    private fun makeAudio(sampleRateHz: Int, sampleCount: Int, seed: Int): SynthesizedAudio {
        val samples = FloatArray(sampleCount) { i ->
            val v = ((i * 31 + seed * 17) % 2001) - 1000
            v / 1000.0f
        }
        return SynthesizedAudio(sampleRateHz = sampleRateHz, samples = samples)
    }

    private fun assertExactAudio(expected: SynthesizedAudio, actual: SynthesizedAudio?) {
        assertNotNull(actual)
        assertEquals(expected, actual)
    }
}
