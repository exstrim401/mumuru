package io.github.exstrim401.mumuru

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity
data class TagFolder(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val sortOrder: Int,
    @ColumnInfo(defaultValue = "1") val hideFromFeed: Boolean = true
)

// Keep the rule even if reindexing removes the last episode with this tag.
@Entity(primaryKeys = ["folderId", "normalizedTag"], foreignKeys = [
    ForeignKey(entity = TagFolder::class, parentColumns = ["id"], childColumns = ["folderId"],
        onDelete = ForeignKey.CASCADE)
])
data class TagFolderTag(val folderId: Long, val normalizedTag: String)

data class FolderWithTags(
    @Embedded val folder: TagFolder,
    @Relation(parentColumn = "id", entityColumn = "folderId", entity = TagFolderTag::class,
        projection = ["normalizedTag"]) val tags: Set<String>
)

@Dao
interface FolderDao {
    @Transaction
    @Query("SELECT * FROM TagFolder ORDER BY sortOrder, id")
    fun folders(): Flow<List<FolderWithTags>>

    @Query("SELECT * FROM TagFolder ORDER BY sortOrder, id")
    fun ordered(): List<TagFolder>

    @Insert fun insert(folder: TagFolder): Long
    @Update fun update(folder: TagFolder)
    @Query("DELETE FROM TagFolder WHERE id = :id")
    fun delete(id: Long)
    @Query("DELETE FROM TagFolderTag WHERE folderId = :id")
    fun clearTags(id: Long)
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun addTags(tags: List<TagFolderTag>)

    @Transaction
    fun save(id: Long, name: String, hide: Boolean, tags: Set<String>) {
        require(name.isNotBlank() && tags.isNotEmpty())
        val folders = ordered()
        val folderId = if (id == 0L) {
            insert(TagFolder(name = name.trim(), sortOrder = (folders.lastOrNull()?.sortOrder ?: -1) + 1,
                hideFromFeed = hide))
        } else {
            val folder = folders.find { it.id == id } ?: return
            update(folder.copy(name = name.trim(), hideFromFeed = hide))
            clearTags(id)
            id
        }
        addTags(tags.map { TagFolderTag(folderId, it) })
    }

    @Transaction
    fun move(id: Long, delta: Int) {
        val folders = ordered()
        val index = folders.indexOfFirst { it.id == id }
        val current = folders.getOrNull(index) ?: return
        val other = folders.getOrNull(index + delta) ?: return
        update(current.copy(sortOrder = other.sortOrder))
        update(other.copy(sortOrder = current.sortOrder))
    }
}

internal const val MAIN_FEED = 0L
internal const val ALL_AUDIO = -1L

internal class FolderFilter(folders: List<FolderWithTags>, selected: Long) {
    private val folder = folders.find { it.folder.id == selected }
    private val hidden = folders.filter { it.folder.hideFromFeed }.flatMapTo(hashSetOf()) { it.tags }
    private val all = selected == ALL_AUDIO

    fun matches(tags: Set<String>): Boolean = when {
        all -> true
        folder != null -> tags.any { it in folder.tags }
        else -> tags.none { it in hidden }
    }
}
