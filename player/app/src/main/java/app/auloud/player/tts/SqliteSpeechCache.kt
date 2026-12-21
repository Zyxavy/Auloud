package app.auloud.player.tts

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import android.os.Looper
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

internal class SqliteSpeechCache(
    private val file: File,
    private val maxBytes: Long = 64L * 1024 * 1024,
    private val configureDb: ((SQLiteDatabase) -> Unit)? = null,
) : SpeechCache, Closeable {
    private var database: SQLiteDatabase? = null
    private var closed = false

    // A replay should not force a journal commit for each sentence. Fold
    // recency into the next insert, or flush once at close. A process kill
    // can lose recent touches, never a partially written sentence.
    private val recent = linkedSetOf<Long>()

    private fun open(): SQLiteDatabase {
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            db.setForeignKeyConstraintsEnabled(true)
            db.enableWriteAheadLogging()
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS speech_entries (
                    id INTEGER PRIMARY KEY, book_id TEXT NOT NULL, cache_key TEXT NOT NULL,
                    sample_rate_hz INTEGER NOT NULL, sample_count INTEGER NOT NULL,
                    stored_bytes INTEGER NOT NULL, crc32 INTEGER NOT NULL, last_access INTEGER NOT NULL,
                    UNIQUE(book_id, cache_key))"""
            )
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS speech_chunks (
                    entry_id INTEGER REFERENCES speech_entries(id) ON DELETE CASCADE,
                    seq INTEGER NOT NULL, data BLOB NOT NULL, PRIMARY KEY(entry_id, seq))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS speech_lru ON speech_entries(last_access)")
            configureDb?.invoke(db)
            return db
        } catch (e: Exception) {
            db.close()
            throw e
        }
    }

    // One connection per process. Reads also update recency. Never hold this
    // monitor during synthesis, playback or encoding.
    @Synchronized
    private fun <T> access(create: Boolean, action: (SQLiteDatabase) -> T): T? {
        if (closed || Looper.myLooper() == Looper.getMainLooper()) return null
        if (database == null && (file.isDirectory || (!create && !file.exists()))) return null
        return try {
            val db = database ?: open().also { database = it }
            action(db)
        } catch (_: SQLiteDatabaseCorruptException) {
            database?.close()
            database = null
            recent.clear()
            SQLiteDatabase.deleteDatabase(file)
            null
        } catch (_: SQLiteException) {
            null
        } catch (_: IllegalStateException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    override fun get(bookId: String, key: String): SynthesizedAudio? = access(false) { db ->
        db.rawQuery(
            "SELECT id, sample_rate_hz, sample_count, crc32 FROM speech_entries WHERE book_id=? AND cache_key=?",
            arrayOf(bookId, key)
        ).use { row ->
            if (!row.moveToFirst()) return@access null
            val id = row.getLong(0)
            val rate = row.getInt(1)
            val count = row.getInt(2)
            val audio = readSamples(db, id, rate, count, row.getLong(3))
            if (audio == null) {
                db.delete("speech_entries", "id=?", arrayOf(id.toString()))
            } else {
                recent.remove(id)
                recent.add(id)
                if (recent.size >= 256) flush(db)
            }
            audio
        }
    }

    private fun readSamples(db: SQLiteDatabase, id: Long, rate: Int, count: Int, crc: Long): SynthesizedAudio? {
        if (rate <= 0 || count !in 0..MAX_SAMPLES || count * 4L > maxBytes) return null
        val samples = FloatArray(count)
        val checksum = headerChecksum(rate, count)
        var offset = 0
        db.rawQuery("SELECT seq, data FROM speech_chunks WHERE entry_id=? ORDER BY seq", arrayOf(id.toString())).use { rows ->
            while (rows.moveToNext()) {
                if (offset >= count || rows.getInt(0) != offset / CHUNK_SAMPLES) return null
                val bytes = rows.getBlob(1)
                val size = minOf(CHUNK_SAMPLES, count - offset)
                if (bytes.size != size * 4) return null
                checksum.update(bytes)
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(samples, offset, size)
                offset += size
            }
        }
        return if (offset == count && checksum.value == crc) SynthesizedAudio(rate, samples) else null
    }

    override fun put(bookId: String, key: String, audio: SynthesizedAudio) {
        val count = audio.samples.size
        if (audio.sampleRateHz <= 0 || count !in 0..MAX_SAMPLES) return
        val chunks = (count + CHUNK_SAMPLES - 1) / CHUNK_SAMPLES
        val bytes = count * 4L + 128 + 32L * chunks + 2L * (bookId.toByteArray().size + key.toByteArray().size)
        if (bytes > maxBytes) {
            access(false) { it.delete("speech_entries", "book_id=? AND cache_key=?", arrayOf(bookId, key)) }
            return
        }
        access(true) { db ->
            db.beginTransaction()
            try {
                updateRecency(db)
                db.delete("speech_entries", "book_id=? AND cache_key=?", arrayOf(bookId, key))
                var total = db.compileStatement("SELECT COALESCE(SUM(stored_bytes),0) FROM speech_entries")
                    .use { it.simpleQueryForLong() }
                while (total > maxBytes - bytes) {
                    db.rawQuery("SELECT id, stored_bytes FROM speech_entries ORDER BY last_access LIMIT 1", null).use {
                        if (!it.moveToFirst()) return@access
                        total -= it.getLong(1)
                        db.delete("speech_entries", "id=?", arrayOf(it.getString(0)))
                    }
                }
                val id = db.insertOrThrow("speech_entries", null, ContentValues().apply {
                    put("book_id", bookId)
                    put("cache_key", key)
                    put("sample_rate_hz", audio.sampleRateHz)
                    put("sample_count", count)
                    put("stored_bytes", bytes)
                    put("crc32", 0)
                    put("last_access", 0)
                })
                val checksum = headerChecksum(audio.sampleRateHz, count)
                for (offset in 0 until count step CHUNK_SAMPLES) {
                    val size = minOf(count - offset, CHUNK_SAMPLES)
                    val data = ByteArray(4 * size)
                    ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(audio.samples, offset, size)
                    checksum.update(data)
                    db.execSQL("INSERT INTO speech_chunks VALUES(?,?,?)", arrayOf(id, offset / CHUNK_SAMPLES, data))
                }
                db.execSQL("UPDATE speech_entries SET crc32=?, last_access=$NEXT_ACCESS WHERE id=?", arrayOf(checksum.value, id))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            recent.clear()
        }
    }

    override fun removeBook(bookId: String) {
        access(false) { it.delete("speech_entries", "book_id=?", arrayOf(bookId)) }
    }

    private fun updateRecency(db: SQLiteDatabase) {
        if (recent.isEmpty()) return
        db.compileStatement("UPDATE speech_entries SET last_access=$NEXT_ACCESS WHERE id=?").use { update ->
            for (id in recent) {
                update.bindLong(1, id)
                update.executeUpdateDelete()
            }
        }
    }

    private fun flush(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            updateRecency(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        recent.clear()
    }

    @Synchronized
    override fun close() {
        if (recent.isNotEmpty()) access(false) { flush(it) }
        closed = true
        database?.close()
        database = null
    }

    private fun headerChecksum(rate: Int, count: Int) = CRC32().apply {
        update(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(rate).putInt(count).array())
    }

    private companion object {
        // Keep rows below the Android cursor window and skip unusually large sentences.
        const val CHUNK_SAMPLES = 64 * 1024
        const val MAX_SAMPLES = 2 * 1024 * 1024
        const val NEXT_ACCESS = "(SELECT COALESCE(MAX(last_access),0)+1 FROM speech_entries)"
    }
}
