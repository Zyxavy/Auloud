package app.auloud.player.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

/**
 * WP4: [ProgressRepository] over Room. [now] supplies epoch millis for
 * [ProgressEntity.updatedAt] (injectable for deterministic tests).
 *
 * API 24 safe: no `java.time`.
 */
class RoomProgressRepository(
    private val progressDao: ProgressDao,
    private val now: () -> Long = System::currentTimeMillis
) : ProgressRepository {

    override suspend fun save(
        bookId: String,
        chapterIndex: Int,
        positionMs: Long,
        sentenceSid: Int?
    ): Result<Unit> {
        require(bookId.isNotBlank()) { "bookId must not be blank" }
        require(chapterIndex >= 0) { "chapterIndex must be >= 0, was $chapterIndex" }
        require(positionMs >= 0) { "positionMs must be >= 0, was $positionMs" }
        require(sentenceSid == null || sentenceSid >= 1) {
            "sentenceSid must be >= 1, was $sentenceSid"
        }
        return runBoundary {
            progressDao.upsert(ProgressEntity(bookId, chapterIndex, positionMs, now(), sentenceSid))
        }
    }

    override suspend fun load(bookId: String): Result<ProgressEntity?> =
        runBoundary { progressDao.load(bookId) }

    override suspend fun saveIfUnchanged(expected: ProgressEntity?, next: ProgressEntity): Result<Boolean> =
        runBoundary { progressDao.replaceIfUnchanged(expected, next.copy(updatedAt = now())) }

    override fun observeAll(): Flow<Map<String, ProgressEntity>> =
        progressDao.observeAll()
            .map { rows -> rows.associateBy { it.bookId } }
            .catch { error ->
                if (error !is Exception || error is CancellationException) throw error
                throw DataError.Local(error)
            }

    override suspend fun delete(bookId: String): Result<Unit> =
        runBoundary { progressDao.deleteById(bookId) }
}
