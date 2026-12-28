package app.auloud.player.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * WP4: progress persistence. One row per manifest `id`; saves overwrite it.
 */
@Dao
interface ProgressDao {

    @Query("SELECT * FROM progress WHERE bookId = :bookId")
    suspend fun load(bookId: String): ProgressEntity?

    @Query("SELECT * FROM progress")
    fun observeAll(): Flow<List<ProgressEntity>>

    @Upsert
    suspend fun upsert(progress: ProgressEntity)

    @Transaction
    suspend fun replaceIfUnchanged(expected: ProgressEntity?, next: ProgressEntity): Boolean {
        if (load(next.bookId) != expected) return false
        upsert(next)
        return true
    }

    /**
     * IN8: removes the saved position for [bookId] (library delete must
     * not leave an orphan that a later re-import would resurrect).
     */
    @Query("DELETE FROM progress WHERE bookId = :bookId")
    suspend fun deleteById(bookId: String)
}
