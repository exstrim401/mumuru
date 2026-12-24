package io.github.exstrim401.mumuru

import org.junit.Assert.*
import org.junit.Test

class RssTest {
    @Test fun onlyOpenEpisodePages() {
        val feed = "https://example.org/private.xml?key=secret"
        val audio = "https://example.org/file.mp3?sig=private"
        fun page(link: String) = parseRss("""<rss><channel><title>Test</title>
            <item><guid>fixture</guid>$link<enclosure url="$audio"/></item>
            </channel></rss>""", feed).posts.single().postUrl
        for (url in listOf("https://patreon.com/posts/demo-123?utm_source=rss",
            "https://www.patreon.com/CreatorName/posts/episode-title-123456789",
            "https://patreon.com/creator/posts/any-slug", "http://blog.example.org/?p=123#comments",
            "https://example.net/", "https://example.org/article?author=writer")) {
            assertEquals(url, page("<link>$url</link>"))
        }
        assertEquals("https://example.org/?p=42",
            postLink("https://example.org/?p=42", audio, "https://example.org/?feed=rss"))
        assertEquals("https://example.org/post/1",
            page("""<atom:link rel="alternate" href="https://example.org/post/1"/>"""))
        assertNull(page(""))
        for (value in listOf(audio, feed, "https://example.org/private.xml", "https://example.org/post?token=secret",
            "intent://example.org/post", "https://user:pass@example.org/post")) {
            assertNull(page("<link>$value</link>"))
        }
    }

    @Test fun podcastLinksPreserveSignedQueries() {
        val url = "https://example.org:8443/a%2Fb/feed.xml?sig=a+b%3D&x=1&x=2"
        assertEquals(url, feedAddress(url))
        assertEquals(url, feedAddress(url.replaceFirst("https:", "podcast:")))
        assertEquals(url, feedAddress("podcast://$url"))
        assertEquals(url, feedAddress("podcast://" + java.net.URLEncoder.encode(url, "UTF-8")))
        assertEquals("https://example.org/feed?src=https://ref.invalid/",
            feedAddress("podcast://example.org/feed?src=https://ref.invalid/"))
    }

    @Test fun rejectMalformedAndInsecurePodcastLinks() {
        for (target in listOf("", "/feed", "?url=x", "user:pass@example.org", "http://example.org",
            "file:///feed", "https://", "https%3A%2F%2Fbad%xx", "https://user@example.org")) {
            assertNull(feedAddress("podcast://$target"))
        }
    }

    @Test fun paragraphsStaySeparateFromLineBreaksAndInlineMarkup() {
        val post = parseRss("""<rss><channel><title>Channel</title><item>
            <content:encoded><![CDATA[<p>First <b>paragraph</b>.</p><p>Second<br>line</p><p>Tags: quiet, rain</p>]]></content:encoded>
            <enclosure type="audio/mpeg" url="https://example.org/a"/>
            </item></channel></rss>""").posts.single()
        assertEquals("First paragraph.\n\nSecond\nline\n\nTags: quiet, rain", post.body)
    }
    @Test fun descriptionTagsSurviveRssFormatting() {
        val variants = listOf(
            "<![CDATA[<p>Intro!</p><p><strong>Tags:</strong> F4M, soft-spoken, slice of life</p><p>Credits: One, Two</p>]]>",
            "&lt;div&gt;Intro!&lt;/div&gt;&lt;div&gt;Tags: F4M, soft-spoken, slice of life&lt;/div&gt;&lt;div&gt;Credits: One, Two&lt;/div&gt;",
            "<p>Intro!</p><p>Tags: F4M, soft-spoken, slice of life</p><p>Credits: One, Two</p>",
            "Intro!\nTags: F4M, soft-spoken,\nslice of life\nCredits: One, Two",
            "Intro!\nTags:\n[F4M] [soft-spoken][slice of life]\nCredits: One, Two"
        )
        variants.forEach { description ->
            val post = parseRss("""<rss><channel><title>Channel</title><item>
                <description>$description</description><enclosure type="audio/mpeg" url="https://example.org/a"/>
                </item></channel></rss>""").posts.single()
            assertEquals(post.body, listOf("F4M", "soft-spoken", "slice of life"), labels("", post.body).tags)
        }
    }

    @Test fun moreTagsAndWriterTagsMergeWithExistingTags() {
        val body = """
            Tags: Rain
            More tags: Soft-Spoken | Sleep Aid
            More tags by writer:
            [rain] [Bedtime] [Soft spoken]
            Credits: One, Two
        """.trimIndent()
        assertEquals(listOf("Rain", "Soft-Spoken", "Sleep Aid", "Bedtime"), labels("", body).tags)
        for (header in listOf("Tags by writer:", "MORE TAGS BY WRITER:")) {
            assertEquals(listOf("Quiet", "Ocean"), labels("", "$header Quiet, Ocean").tags)
        }
    }

    @Test fun inlineTagsAndBoundaries() {
        assertEquals(listOf("F4M", "quiet", "rain", "night"),
            labels("[F4M] Title", "Intro!Tags: F4M, quiet | rain\n\n#night #rain").tags)
        assertEquals(listOf("rain", "fireplace"),
            labels("", "Intro. Triggers : rain, fireplace\nOther prose, here.").tags)
        assertTrue(labels("", "Hashtags: a, b\nhttps://example.org/#section").tags.isEmpty())
    }
    @Test fun artworkIsScopedToEachItemAndChannel() {
        val feed = parseRss("""
            <rss><channel><title>Creator</title>
              <image><url>https://example.org/feed.jpg</url></image>
              <item><itunes:image href="https://example.org/first.jpg?a=1&amp;b=2"/>
                <enclosure type="audio/mpeg" url="https://example.org/1"/></item>
              <item><media:group><media:thumbnail url="https://example.org/second.jpg"/></media:group>
                <enclosure type="audio/mpeg" url="https://example.org/2"/></item>
              <item><itunes:image href="http://example.org/unsafe.jpg"/>
                <description><![CDATA[<img src="https://example.org/tracker"/>]]></description>
                <enclosure type="audio/mpeg" url="https://example.org/3"/></item>
            </channel></rss>""")
        assertEquals("https://example.org/feed.jpg", feed.artwork)
        assertEquals("https://example.org/first.jpg?a=1&b=2", feed.posts[0].artwork)
        assertEquals("https://example.org/second.jpg", feed.posts[1].artwork)
        assertNull(feed.posts[2].artwork)
    }
    @Test fun rssIdentityAndEnclosures() {
        val channel = parseRss("""
            <rss version="2.0"><channel><title>Creator</title>
              <item><title>Same</title><guid>a</guid>
                <description><![CDATA[<p>One &amp; two</p><br>Tags: fireplace]]></description>
                <pubDate>Mon, 21 Dec 2026 10:00:00 GMT</pubDate>
                <enclosure type="audio/mpeg" url="https://example.org/a?x=1&amp;y=2"/>
              </item>
              <item><title>Same</title><guid>b</guid>
                <enclosure type="audio/mp4" url="https://example.org/b"/>
              </item>
              <item><enclosure type="video/mp4" url="https://example.org/c"/></item>
              <item><enclosure type="audio/mpeg" url="http://example.org/d"/></item>
            </channel></rss>""")
        assertEquals("Creator", channel.title)
        assertEquals(listOf("a", "b"), channel.posts.map { it.identity })
        val first = channel.posts.first()
        assertEquals("https://example.org/a?x=1&y=2", first.audio)
        assertTrue(first.date > 0)
        assertTrue(first.body.contains("One & two"))
        assertEquals(listOf("fireplace"), labels(first.title, first.body).tags)
    }

    @Test fun tagExamples() {
        val a = labels("[NO ADS] [F4M] Your Girlfriend Catches You Coming Home Late [Jealous] [Fdom] [Possessive] [Soft Dom] [Not What It Looks Like]", "")
        assertEquals("Your Girlfriend Catches You Coming Home Late", a.title)
        assertEquals(listOf("NO ADS"), a.markers)
        assertEquals(6, a.tags.size)
        val b = labels("Title [𝓼𝓹𝓲𝓬𝔂 SFW | Friends to Lovers | Playful Teasing | Lots of Kisses | Christmas Confession]", "")
        assertEquals(5, b.tags.size)
        assertEquals("spicy sfw", searchKey(b.tags.first()))
        val c = labels("Motherly Innkeeper Spoils Her Returning Traveler [Lap Pillow | Christmas Bedtime Story | Sleep-Aid]", "")
        assertEquals("sleep aid", searchKey(c.tags.last()))
        val d = labels("Lamia Wife Comes Home to Her House Husband ❤️ [House Hubby | Domestic Romance | Coiling & Cuddling | Gentle Kisses |F4M EA]", "")
        assertTrue(d.title.endsWith("❤️"))
        assertTrue(d.tags.containsAll(listOf("Coiling & Cuddling", "F4M")))
        assertEquals(listOf("EA"), d.markers)
        val e = labels("🎧 Anniversary Cuddles With Your Wife 🌹 (Parts 1 and 2) [#1 poll winner!]", "")
        assertTrue(e.title.endsWith("(Parts 1 and 2)"))
        assertEquals(listOf("#1 poll winner!"), e.markers)
        val f = labels("Trapped in a Cabin With Your Academic Rival [Enemies to Lovers | Heated Argument to Kisses | Forced Proximity | Fireplace Ambience | EA]", "")
        assertEquals(4, f.tags.size)
        assertEquals(listOf("EA"), f.markers)
        val g = labels("Title", "Tags: F4M, ASMR, wife, cuddles, kisses, clingy, affection, committed, domestic, slice of life, soft-spoken, fireplace, sleep-friendly")
        assertEquals(13, g.tags.size)
        assertTrue("slice of life" in g.tags)
    }
}
