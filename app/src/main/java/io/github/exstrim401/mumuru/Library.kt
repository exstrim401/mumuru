package io.github.exstrim401.mumuru

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Entity
data class Subscription(@PrimaryKey val id: String, val title: String, val address: ByteArray,
                        val artwork: ByteArray? = null, val refreshed: Long? = null,
                        val parserVersion: Int? = null, val validator: ByteArray? = null,
                        val failure: Int? = null, val retryAfter: Long? = null,
                        val rssHash: String? = null, val fullRefresh: Long? = null)

@Entity(indices = [Index("source")])
data class Episode(
    @PrimaryKey val id: String, val source: String, val title: String, val author: String,
    val body: String, val published: Long, val audio: ByteArray, val artwork: ByteArray? = null,
    val rssDuration: Long? = null, val contentHash: String? = null, val postUrl: ByteArray? = null
)

data class EpisodeRevision(val id: String, val contentHash: String?)

@Entity
data class Listening(
    @PrimaryKey val id: String, val favorite: Boolean = false,
    val position: Long = 0, val local: String? = null,
    val favoriteSince: Long? = null, val lastPlayed: Long? = null, val measuredDuration: Long? = null,
    @ColumnInfo(defaultValue = "0") val completedCount: Int = 0
)

@Entity
data class PartialDownload(@PrimaryKey val id: String, val uri: String, val urlHash: String,
                           val etag: String?, val total: Long)

data class Entry(@Embedded val episode: Episode, val favorite: Boolean, val position: Long, val local: String?,
                 val feedArtwork: ByteArray?, val favoriteSince: Long?, val lastPlayed: Long?,
                 val duration: Long?, val completedCount: Int) {
    val unplayed: Boolean get() = lastPlayed == null && position == 0L && completedCount == 0
}

private const val ENTRY_QUERY = """
    SELECT Episode.*, favorite, position, local, Subscription.artwork AS feedArtwork,
           favoriteSince, lastPlayed, completedCount, COALESCE(measuredDuration, rssDuration) AS duration
    FROM Episode JOIN Listening USING(id) LEFT JOIN Subscription ON Episode.source = Subscription.id
"""

@Dao
interface LibraryDao {
    @Query("SELECT * FROM Subscription ORDER BY title")
    fun feeds(): Flow<List<Subscription>>
    @Query("SELECT * FROM Subscription WHERE id = :id")
    fun feed(id: String): Subscription?
    @Query("SELECT id, contentHash FROM Episode WHERE source = :source")
    fun revisions(source: String): List<EpisodeRevision>
    @Query("DELETE FROM Subscription WHERE id = :id")
    fun unsubscribe(id: String)

    @Query(ENTRY_QUERY + " ORDER BY published DESC")
    fun entries(): Flow<List<Entry>>

    @Query(ENTRY_QUERY + " WHERE Episode.id = :id")
    suspend fun entry(id: String): Entry?

    @Query(ENTRY_QUERY + " WHERE lastPlayed IS NOT NULL ORDER BY lastPlayed DESC, Episode.id LIMIT 1")
    suspend fun lastPlayedEntry(): Entry?

    @Upsert fun save(source: Subscription)
    @Upsert fun upsertEpisodes(episodes: List<Episode>)
    @Insert fun insertSearch(rows: List<EpisodeSearch>)
    @Insert fun insertTags(rows: List<EpisodeTag>)
    @Query("DELETE FROM EpisodeSearch WHERE episodeId IN (:ids)")
    fun deleteSearch(ids: List<String>)
    @Query("DELETE FROM EpisodeTag WHERE episodeId IN (:ids)")
    fun deleteTags(ids: List<String>)
    @Query("SELECT * FROM EpisodeTag ORDER BY normalized, label")
    fun tags(): Flow<List<EpisodeTag>>
    @Query("SELECT episodeId FROM EpisodeSearch WHERE words MATCH :expression")
    fun search(expression: String): Flow<List<String>>
    @Query("SELECT * FROM Episode WHERE id NOT IN (SELECT episodeId FROM EpisodeSearch WHERE revision = :version)")
    fun staleSearch(version: String): List<Episode>

    @Transaction
    fun save(episodes: List<Episode>) {
        upsertEpisodes(episodes)
        reindex(episodes.associateBy { it.id }.values.toList())
    }

    fun reindex(episodes: List<Episode>) {
        for (batch in episodes.chunked(500)) {
            val ids = batch.map { it.id }
            val rows = batch.map { it.searchRows() }
            deleteSearch(ids)
            deleteTags(ids)
            insertSearch(rows.map { it.first })
            insertTags(rows.flatMap { it.second })
        }
    }

    @Transaction
    fun rebuildSearch() {
        reindex(staleSearch(SEARCH_VERSION.toString()))
    }
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun initialize(states: List<Listening>)
    @Query("""UPDATE Listening SET favoriteSince = CASE WHEN favorite THEN NULL ELSE :now END,
        favorite = NOT favorite WHERE id = :id""")
    suspend fun toggle(id: String, now: Long = System.currentTimeMillis())
    @Query("""UPDATE Listening SET lastPlayed = :now, measuredDuration = COALESCE(:duration, measuredDuration)
        WHERE id = :id""")
    fun started(id: String, now: Long, duration: Long?)
    @Query("""UPDATE Listening SET position = 0, lastPlayed = :now, completedCount = completedCount + 1,
        measuredDuration = COALESCE(:duration, measuredDuration) WHERE id = :id""")
    fun completed(id: String, now: Long, duration: Long?)
    @Query("UPDATE Listening SET position = :position WHERE id = :id")
    fun checkpoint(id: String, position: Long)
    @Query("UPDATE Listening SET local = :uri WHERE id = :id")
    fun downloaded(id: String, uri: String?)
    @Query("SELECT * FROM PartialDownload WHERE id = :id")
    fun partial(id: String): PartialDownload?
    @Upsert fun save(partial: PartialDownload)
    @Query("DELETE FROM PartialDownload WHERE id = :id")
    fun forgetPartial(id: String)
    @Query("SELECT * FROM Listening WHERE local IS NOT NULL")
    fun savedFiles(): List<Listening>
    @Query("UPDATE Listening SET local = NULL WHERE id = :id AND local = :uri")
    fun detach(id: String, uri: String)
}

@Database(entities = [Subscription::class, Episode::class, Listening::class, PartialDownload::class,
    EpisodeSearch::class, EpisodeTag::class, TagFolder::class, TagFolderTag::class], version = 10, exportSchema = false)
abstract class Library : RoomDatabase() {
    abstract fun dao(): LibraryDao
    abstract fun folderDao(): FolderDao

    companion object {
        val addFolders = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE TagFolder(id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL, sortOrder INTEGER NOT NULL, hideFromFeed INTEGER NOT NULL DEFAULT 1)""")
                db.execSQL("""CREATE TABLE TagFolderTag(folderId INTEGER NOT NULL, normalizedTag TEXT NOT NULL,
                    PRIMARY KEY(folderId, normalizedTag), FOREIGN KEY(folderId) REFERENCES TagFolder(id) ON DELETE CASCADE)""")
            }
        }
        val addPostUrl = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE Episode ADD COLUMN postUrl BLOB")
            }
        }
        val addRevisions = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE Episode ADD COLUMN contentHash TEXT")
                db.execSQL("ALTER TABLE Subscription ADD COLUMN rssHash TEXT")
                db.execSQL("ALTER TABLE Subscription ADD COLUMN fullRefresh INTEGER")
            }
        }
        private val addSearch = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE VIRTUAL TABLE IF NOT EXISTS `EpisodeSearch` USING FTS4(
                    `episodeId` TEXT NOT NULL, `revision` TEXT NOT NULL, `displayTitle` TEXT NOT NULL,
                    `words` TEXT NOT NULL, tokenize=unicode61, notindexed=`episodeId`,
                    notindexed=`revision`, notindexed=`displayTitle`)""")
                db.execSQL("""CREATE TABLE EpisodeTag(episodeId TEXT NOT NULL, normalized TEXT NOT NULL,
                    label TEXT NOT NULL, inTitle INTEGER NOT NULL, PRIMARY KEY(episodeId, normalized))""")
                db.execSQL("CREATE INDEX index_EpisodeTag_normalized ON EpisodeTag(normalized)")
            }
        }
        private val addRefresh = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE Subscription ADD COLUMN validator BLOB")
                db.execSQL("ALTER TABLE Subscription ADD COLUMN failure INTEGER")
                db.execSQL("ALTER TABLE Subscription ADD COLUMN retryAfter INTEGER")
            }
        }
        val addHistory = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE Episode ADD COLUMN rssDuration INTEGER")
                db.execSQL("ALTER TABLE Listening ADD COLUMN favoriteSince INTEGER")
                db.execSQL("ALTER TABLE Listening ADD COLUMN lastPlayed INTEGER")
                db.execSQL("ALTER TABLE Listening ADD COLUMN measuredDuration INTEGER")
                db.execSQL("ALTER TABLE Listening ADD COLUMN completedCount INTEGER NOT NULL DEFAULT 0")
            }
        }
        private val addDownloads = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE PartialDownload (id TEXT NOT NULL PRIMARY KEY,
                    uri TEXT NOT NULL, urlHash TEXT NOT NULL, etag TEXT, total INTEGER NOT NULL)""")
            }
        }
        private val addParserVersion = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE Subscription ADD COLUMN parserVersion INTEGER")
            }
        }
        val addArtwork = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE Subscription ADD COLUMN artwork BLOB")
                db.execSQL("ALTER TABLE Subscription ADD COLUMN refreshed INTEGER")
                db.execSQL("ALTER TABLE Episode ADD COLUMN artwork BLOB")
            }
        }
        @Volatile private var instance: Library? = null
        fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, Library::class.java, "library.db")
                .addMigrations(addArtwork, addParserVersion, addDownloads, addHistory, addRefresh, addSearch,
                    addRevisions, addPostUrl, addFolders)
                .build().also { instance = it }
        }
    }
}

fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).toHexString()

object Addresses {
    private const val alias = "mumuru.urls"
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16
    private const val KEY_BYTES = 32
    private const val WRAPPED_BYTES = IV_BYTES + KEY_BYTES + TAG_BYTES
    private val batchHeader = "MumuruMedia1".toByteArray()
    private val key by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
            generateKey()
        }
    }
    private fun encrypt(secret: SecretKey, data: ByteArray, aad: ByteArray? = null): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, secret)
            if (aad != null) updateAAD(aad)
            check(iv.size == IV_BYTES)
            iv + doFinal(data)
        }

    private fun decrypt(secret: SecretKey, bytes: ByteArray, offset: Int, length: Int,
                        aad: ByteArray? = null): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        require(length >= IV_BYTES + TAG_BYTES)
        init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(TAG_BYTES * 8, bytes, offset, IV_BYTES))
        if (aad != null) updateAAD(aad)
        doFinal(bytes, offset + IV_BYTES, length - IV_BYTES)
    }

    fun seal(value: String) = encrypt(key, value.toByteArray())

    // Wrap one fresh data key per import. Each URL has its own random IV and
    // carries the wrapped key so it remains readable after unsubscribe or refresh.
    internal fun mediaBatch(): (String) -> ByteArray {
        val dataKey = KeyGenerator.getInstance("AES").apply { init(KEY_BYTES * 8) }.generateKey()
        val raw = dataKey.encoded
        val wrapped = try {
            encrypt(key, raw, batchHeader)
        } finally {
            raw.fill(0)
        }
        val prefix = batchHeader + wrapped
        return { value -> prefix + encrypt(dataKey, value.toByteArray()) }
    }

    fun open(bytes: ByteArray): String {
        if (bytes.size < batchHeader.size || !batchHeader.indices.all { bytes[it] == batchHeader[it] }) {
            return decrypt(key, bytes, 0, bytes.size).decodeToString()
        }
        val offset = batchHeader.size + WRAPPED_BYTES
        require(bytes.size >= offset + IV_BYTES + TAG_BYTES)
        val raw = decrypt(key, bytes, batchHeader.size, WRAPPED_BYTES, batchHeader)
        return try {
            decrypt(SecretKeySpec(raw, "AES"), bytes, offset, bytes.size - offset).decodeToString()
        } finally {
            raw.fill(0)
        }
    }
}
