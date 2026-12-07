package app.auloud.player.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "reader_marks",
    foreignKeys = [ForeignKey(
        entity = BookEntity::class,
        parentColumns = ["id"],
        childColumns = ["bookId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("bookId")]
)
data class ReaderMark(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: String,
    val chapterIndex: Int,
    val startSid: Int,
    val startOffset: Int,
    val endSid: Int,
    val endOffset: Int,
    val highlight: Boolean,
    val preview: String,
    val textHash: String
)

@Dao
interface ReaderMarkDao {
    @Query("SELECT * FROM reader_marks WHERE bookId = :bookId ORDER BY chapterIndex, startSid, startOffset, id")
    fun observe(bookId: String): Flow<List<ReaderMark>>

    @Insert
    suspend fun add(mark: ReaderMark)

    @Query("DELETE FROM reader_marks WHERE bookId = :bookId AND id = :id")
    suspend fun remove(bookId: String, id: Long)
}
