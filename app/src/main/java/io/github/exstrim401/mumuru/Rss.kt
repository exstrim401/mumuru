package io.github.exstrim401.mumuru

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.text.Normalizer
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

const val RSS_PARSER_VERSION = 5

data class Feed(val title: String, val posts: List<Post>, val artwork: String?)
data class Post(val identity: String, val title: String, val body: String, val date: Long,
                val audio: String, val artwork: String?, val duration: Long?, val postUrl: String? = null)

internal fun durationMillis(value: String): Long? {
    val fields = value.trim().split(':')
    if (fields.size !in 1..3) return null
    var total = 0L
    fields.forEachIndexed { index, field ->
        val n = field.toIntOrNull() ?: return null
        if (n < 0 || index > 0 && n >= 60) return null
        total = total * 60 + n
    }
    return (total * 1000).takeIf { it > 0 }
}

private fun Element.artwork(): String? {
    val children = children()
    val media = children + children.filter { it.tagName() == "media:group" }.flatMap { it.children() }
    fun imageUrl(node: Element): String? {
        val value = node.attr("href").ifBlank { node.attr("url") }
            .ifBlank { node.children().firstOrNull { it.tagName() == "url" }?.text().orEmpty() }
        return httpsUrl(value)?.toString()
    }
    return listOf("itunes:image", "media:thumbnail", "media:content", "image").firstNotNullOfOrNull { tag ->
        media.firstNotNullOfOrNull { node ->
            if (node.tagName() != tag) null
            else if (tag == "media:content" && node.attr("medium") != "image" &&
                !node.attr("type").startsWith("image/")) null
            else imageUrl(node)
        }
    }
}

internal fun webUrl(value: String) = value.trim().toHttpUrlOrNull()?.takeIf {
    it.username.isEmpty() && it.password.isEmpty()
}

fun httpsUrl(value: String) = webUrl(value)?.takeIf { it.isHttps }

internal fun feedAddress(raw: String): String? {
    val text = raw.trim()
    if (!text.startsWith("podcast://", ignoreCase = true)) return httpsUrl(text)?.toString()
    val target = text.substring("podcast://".length)
    if (target.isBlank() || target.startsWith('/') || target.any { it == '\\' || it.isISOControl() }) return null
    // Preserve percent escapes and '+' in signed paths and query strings.
    val address = when {
        target.startsWith("https://", ignoreCase = true) -> target
        target.startsWith("https%3A%2F%2F", ignoreCase = true) -> runCatching {
            java.net.URLDecoder.decode(target.replace("+", "%2B"), "UTF-8")
        }.getOrNull() ?: return null
        else -> "https://$target"
    }
    val authority = address.substring(8).substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isBlank() || authority.endsWith(':') || '@' in authority ||
        address.any { it == '\\' || it.isISOControl() }) return null
    return httpsUrl(address)?.toString()
}

private fun Element.descriptionText(): String {
    // RSS can contain escaped HTML, CDATA, or literal child elements.
    val fragment = if (childrenSize() == 0) wholeText() else html()
    val body = Jsoup.parseBodyFragment(fragment).body()
    body.select("script,style,template").remove()
    // wholeText preserves explicit breaks but adds none between adjacent blocks.
    for (block in body.select("p,div,li,section,blockquote,h1,h2,h3,h4,h5,h6,hr,tr")) {
        block.before("\n")
        block.after("\n")
    }
    return body.wholeText().replace('\u00a0', ' ').replace("\r\n", "\n")
        .replace(Regex("""[ \t]*\n[ \t]*"""), "\n").replace(Regex("\n{3,}"), "\n\n").trim()
}

private val privateQuery = Regex("(?i)token|signature|secret|password|credential|api[_-]?key|(?:^|[_-])auth(?:$|[_-])|^sig$|^key$")

internal fun postLink(value: String, audio: String, feed: String?): String? {
    val link = webUrl(value) ?: return null
    for (other in listOfNotNull(httpsUrl(audio), feed?.let(::httpsUrl))) {
        if (link.host == other.host && link.encodedPath == other.encodedPath &&
            (link.query == null || other.queryParameterNames.all {
                link.queryParameterValues(it).containsAll(other.queryParameterValues(it))
            })) return null
    }
    if (link.queryParameterNames.any { privateQuery.containsMatchIn(it) }) return null
    return link.toString()
}

fun parseRss(xml: String, feedUrl: String? = null): Feed {
    val root = Jsoup.parse(xml, "", Parser.xmlParser())
    val channel = requireNotNull(root.selectFirst("rss > channel"))
    val title = channel.children().first { it.tagName() == "title" }.text()
    require(title.isNotBlank())
    val posts = channel.children().filter { it.tagName() == "item" }.mapNotNull { item ->
        fun field(name: String) = item.children().firstOrNull { it.tagName() == name }?.text().orEmpty()
        val url = item.children().firstNotNullOfOrNull { child ->
            val type = child.attr("type").lowercase()
            if (child.tagName() == "enclosure" && (type.startsWith("audio/") ||
                    type.isBlank() || type == "application/octet-stream")) {
                httpsUrl(child.attr("url"))?.toString()
            } else null
        } ?: return@mapNotNull null
        val identity = field("guid").ifBlank { field("link") }.ifBlank { url }
        val date = runCatching {
            ZonedDateTime.parse(field("pubDate"), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }.getOrDefault(0L)
        val body = listOf("content:encoded", "description", "itunes:summary").firstNotNullOfOrNull { name ->
            item.children().firstOrNull { it.tagName() == name }?.descriptionText()?.takeIf { it.isNotBlank() }
        }.orEmpty()
        val page = item.children().firstNotNullOfOrNull { child ->
            when (child.tagName()) {
                "link" -> postLink(child.text(), url, feedUrl)
                "atom:link" -> if (child.attr("rel") == "alternate")
                    postLink(child.attr("href"), url, feedUrl) else null
                else -> null
            }
        }
        Post(identity, field("title").ifBlank { title }, body, date, url, item.artwork(),
            durationMillis(field("itunes:duration")), page)
    }
    return Feed(title, posts, channel.artwork())
}

data class Labels(val title: String, val tags: List<String>, val markers: List<String>)
private val bracket = Regex("""\[([^]\n]+)]""")
private val tagHeader = Regex(
    """(?i)(?<![\p{L}\p{N}_])(?:tags(?:\s+by\s+writer)?|triggers)[\p{Zs}\t]*[:：]"""
)
private val fieldHeader = Regex("""^[\p{L}][\p{L} \-]{0,30}[:：]""")
private val adjacentBrackets = Regex("""\]\s*\[""")
private val hashtag = Regex("""(?<!\S)#([\p{L}][\p{L}\p{N}_-]*)""")

private fun descriptionTags(body: String) = sequence {
    var continuation = false
    for (raw in body.lineSequence()) {
        val line = raw.trim()
        val header = tagHeader.find(line)
        val value = when {
            header != null -> line.substring(header.range.last + 1).trim()
            continuation && !fieldHeader.containsMatchIn(line) -> line
            line.startsWith('[') && line.endsWith(']') -> line
            else -> {
                continuation = false
                if (line.startsWith('#')) yieldAll(hashtag.findAll(line).map { it.groupValues[1] })
                continue
            }
        }
        continuation = (header != null && value.isEmpty()) || value.endsWith(',') || value.endsWith('|')
        if (value.isEmpty()) continue
        val list = value.replace(adjacentBrackets, "|").trim('[', ']')
        for (part in list.split(',', '|')) {
            val tag = part.trim().removePrefix("#")
            // Older cached descriptions may have prose glued to the final tag.
            if (tag.length > 80 || "://" in tag || fieldHeader.containsMatchIn(tag)) break
            yield(tag)
        }
    }
}
private val marker = Regex("""(?i)NO ADS|EA|#\d+ poll winner!""")
fun searchKey(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
    .lowercase().replace(Regex("""[-\s]+"""), " ").trim()

fun labels(title: String, body: String): Labels {
    val parts = bracket.findAll(title).map { it.groupValues[1] } + descriptionTags(body)
    val tokens = parts.flatMap { it.split('|', ',') }.map { it.trim().trim('[', ']').trim() }
        .filter { it.isNotEmpty() }
        .flatMap { if (it.equals("F4M EA", true)) listOf("F4M", "EA") else listOf(it) }
        .distinctBy(::searchKey)
    val (markers, tags) = tokens.partition { marker.matches(it) }
    return Labels(title.replace(bracket, "").trim().ifEmpty { title }, tags, markers)
}
