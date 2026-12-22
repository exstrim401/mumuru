package io.github.exstrim401.mumuru

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PatreonTest {
    @Test fun postLinksOnlyUseThePublicPostId() {
        for (suffix in listOf("", ".m3u8")) {
            assertEquals("https://www.patreon.com/posts/456",
                patreonPostUrl("patreon:123:456$suffix:/cw/creator"))
        }
        assertNull(patreonPostUrl("patreon:123:456?token=private:/cw/creator"))
        assertNull(patreonPostUrl("https://example.org/stream.m3u8"))
    }

    @Test fun landingPageUsesSignedInViewer() {
        val page = "$PATREON_HOME/cw/creator?tracking=1".toHttpUrl()
        val url = "$PATREON_HOME/api/cwh_feed/v1?filter%5Bcampaign_id%5D=123".toHttpUrl()
        val address = patreonAddress(url, page) { "456" }
        assertEquals("patreon:123:456:/cw/creator", address)
        assertEquals(patreonSource("patreon:123:456:/cw/creator/posts"), patreonSource(requireNotNull(address)))
        assertNull(patreonAddress(url, page))
        assertNull(patreonAddress(url, page) { "invalid" })
        assertNull(patreonAddress(url, "$PATREON_HOME/home".toHttpUrl()) { error("Unexpected lookup") })
        assertNull(patreonAddress(url.newBuilder().host("other.example").build(), page) { error("Unexpected lookup") })
    }

    @Test fun creatorRequest() {
        val page = "https://www.patreon.com/cw/creator/posts?tracking=1".toHttpUrl()
        val url = patreonPostsUrl("123", "456")
        assertEquals("patreon:123:456:/cw/creator/posts", patreonAddress(url, page))
        assertEquals("-published_at", url.queryParameter("sort"))
        assertTrue("post_file" in url.queryParameter("fields[post]")!!)
        assertNull(patreonAddress(url.newBuilder().host("other.example").build(), page))
        assertNull(patreonAddress(patreonPostsUrl("123", ""), page))
    }

    @Test fun playbackUsesOnlyTheAccessiblePrimaryMedia() {
        val json = JSONObject("""{
            "data":{"id":"42","type":"post","attributes":{"title":"Test","current_user_can_view":true},
                "relationships":{"campaign":{"data":{"id":"1"}},"audio":{"data":{"id":"2"}}}},
            "included":[
                {"type":"campaign","id":"1","attributes":{"name":"Creator"}},
                {"type":"media","id":"3","attributes":{"download_url":"https://example.org/preview.mp3"}},
                {"type":"media","id":"2","attributes":{"download_url":"https://example.org/full.mp3"}}
            ]}""")
        val post = PatreonPage(json, "1").posts.single()
        assertEquals("42", post.identity)
        assertEquals("https://example.org/full.mp3", post.audio)
        json.getJSONObject("data").getJSONObject("attributes").put("current_user_can_view", false)
        assertTrue(PatreonPage(json, "1").posts.isEmpty())
    }
}
