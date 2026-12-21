package io.github.exstrim401.mumuru

import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.Index
import java.io.Serializable

const val SEARCH_VERSION = 1

@Fts4(tokenizer = "unicode61", notIndexed = ["episodeId", "revision", "displayTitle"])
@Entity
data class EpisodeSearch(val episodeId: String, val revision: String, val displayTitle: String, val words: String)

@Entity(primaryKeys = ["episodeId", "normalized"], indices = [Index("normalized")])
data class EpisodeTag(val episodeId: String, val normalized: String, val label: String, val inTitle: Boolean)

internal fun Episode.searchRows(): Pair<EpisodeSearch, List<EpisodeTag>> {
    val parsed = labels(title, body)
    val titleTags = labels(title, "").tags.mapTo(hashSetOf(), ::searchKey)
    val tags = parsed.tags.map { label ->
        val key = searchKey(label)
        EpisodeTag(id, key, label, key in titleTags)
    }.filter { it.normalized.isNotEmpty() }
    val words = searchKey("$title $author $body ${parsed.title} ${parsed.tags.joinToString(" ")}")
    return EpisodeSearch(id, SEARCH_VERSION.toString(), parsed.title, words) to tags
}

private val word = Regex("""[\p{L}\p{N}][\p{L}\p{N}\p{M}]*""")

// Never let input punctuation or FTS operators change the query structure.
internal fun searchExpression(text: String) = word.findAll(searchKey(text))
    .map { it.value }.distinct().take(32).joinToString(" ") { "\"$it*\"" }

internal data class TagFilter(
    val included: Set<String> = emptySet(),
    val excluded: Set<String> = emptySet(),
    val any: Boolean = false,
    val favorites: Boolean = false,
    val downloaded: Boolean = false
) : Serializable {
    val count get() = included.size + excluded.size + (if (favorites) 1 else 0) + (if (downloaded) 1 else 0)

    fun include(key: String) = copy(included = included + key, excluded = excluded - key)
    fun exclude(key: String) = copy(excluded = excluded + key, included = included - key)
    fun remove(key: String) = copy(included = included - key, excluded = excluded - key)

    fun matches(tags: Set<String>): Boolean {
        if (excluded.any { it in tags }) return false
        return included.isEmpty() || if (any) included.any { it in tags } else tags.containsAll(included)
    }
}
