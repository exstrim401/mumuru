package io.github.exstrim401.mumuru

import android.webkit.CookieManager
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal const val PATREON = "patreon:"
internal const val PATREON_HOME = "https://www.patreon.com"
private const val POSTS = "$PATREON_HOME/api/posts"
internal const val CREATOR_FEED = "/api/cwh_feed/v1"
private val numericId = Regex("[0-9]+")
private val creatorPath = Regex("/cw/[^/]+/?")

// Keep the creator page for Referer, but discard tracking parameters and pagination.
internal fun patreonAddress(request: HttpUrl, page: HttpUrl, currentUser: () -> String? = { null }): String? {
    if (page.host != request.host || !page.isHttps || page.port != 443) return null
    val campaign = request.queryParameter("filter[campaign_id]") ?: return null
    if (!campaign.matches(numericId)) return null
    val viewer = when (request.newBuilder().query(null).build().toString()) {
        POSTS -> request.queryParameter("filter[accessible_by_user_id]")
        PATREON_HOME + CREATOR_FEED -> if (creatorPath.matches(page.encodedPath)) currentUser() else null
        else -> null
    } ?: return null
    if (!viewer.matches(numericId)) return null
    return "$PATREON$campaign:$viewer:${page.encodedPath}"
}

internal fun patreonSource(address: String) = PATREON + digest(address.split(':')[1])

// Direct subscriptions already store the post ID in the encrypted playback reference.
internal fun patreonPostUrl(reference: String): String? {
    val parts = reference.split(':', limit = 4)
    if (parts.size != 4 || parts[0] != "patreon" || !parts[1].matches(numericId)) return null
    val id = parts[2].removeSuffix(".m3u8")
    return if (id.matches(numericId)) "$PATREON_HOME/posts/$id" else null
}

internal fun patreonPostsUrl(campaign: String, viewer: String) = (
    "$POSTS?$POST_FIELDS&filter[campaign_id]=$campaign&filter[contains_exclusive_posts]=true" +
        "&filter[is_draft]=false&filter[include_lives]=true&filter[include_drops]=true" +
        "&filter[accessible_by_user_id]=$viewer&sort=-published_at&$VERSION"
    ).toHttpUrl()

internal fun patreonCookies(url: HttpUrl): String? =
    CookieManager.getInstance().getCookie(url.toString())?.takeIf { header ->
        header.split(';').any { it.trim().startsWith("session_id=") && it.substringAfter('=').isNotBlank() }
    }

private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }
private fun JSONObject.text(key: String) = (opt(key) as? String)?.takeIf { it.isNotBlank() }
private fun JSONObject.link(key: String) = text(key)?.let(::httpsUrl)

private fun JSONObject.plainText(): String {
    text("text")?.let { return it }
    if (optString("type") == "hardBreak") return "\n"
    val separator = if (optString("type") == "doc") "\n\n" else ""
    return optJSONArray("content")?.objects()?.joinToString(separator) { it.plainText() }.orEmpty()
}

internal class PatreonPage(json: JSONObject, campaign: String) {
    private val included = json.getJSONArray("included").objects().associateBy {
        it.getString("type") to it.getString("id")
    }
    private val creator = included.getValue("campaign" to campaign).getJSONObject("attributes")
    val title = requireNotNull(creator.text("name"))
    val artwork = creator.link("avatar_photo_url")?.toString()
    val next = json.optJSONObject("links")?.link("next")
    val posts = (json.optJSONArray("data")?.objects() ?: listOf(json.getJSONObject("data"))).mapNotNull { row ->
        val id = row.getString("id")
        val attrs = row.getJSONObject("attributes")
        val relations = row.getJSONObject("relationships")
        fun related(key: String) = relations.optJSONObject(key)?.optJSONObject("data")?.optString("id")
        if (!id.matches(numericId) || related("campaign") != campaign ||
            !attrs.optBoolean("current_user_can_view")) return@mapNotNull null
        // Only the primary audio/video relationship is safe: media also contains trailers.
        val mediaId = related("audio") ?: related("video")
        val media = mediaId?.let { included["media" to it]?.optJSONObject("attributes") }
        val file = attrs.optJSONObject("post_file") ?: media?.optJSONObject("display")
        val url = file?.link("url") ?: media?.link("download_url") ?: return@mapNotNull null
        if (mediaId == null && !url.encodedPath.endsWith(".m3u8") &&
            !attrs.optString("post_type").startsWith("audio")) return@mapNotNull null
        val body = attrs.text("content_json_string")?.let {
            runCatching { JSONObject(it).plainText().trim() }.getOrNull()
        } ?: attrs.text("cleaned_teaser_text").orEmpty()
        val date = runCatching { Instant.parse(attrs.getString("published_at")).toEpochMilli() }.getOrDefault(0L)
        val cover = attrs.optJSONObject("thumbnail")?.link("default") ?: attrs.link("thumbnail_url")
        Post(id, attrs.text("title") ?: title, body, date, url.toString(), cover?.toString(),
            file?.optDouble("duration")?.takeIf { it > 0 }?.let { (it * 1000).toLong() })
    }
}

internal class Patreon(client: OkHttpClient, private val cookiesFor: (HttpUrl) -> String? = ::patreonCookies) {
    // Never forward WebView cookies through a redirect or a server-supplied pagination URL.
    private val api = client.newBuilder().followRedirects(false).build()

    fun currentUser(page: String): String =
        request("$PATREON_HOME/api/current_user".toHttpUrl(), page).getJSONObject("data").getString("id")

    private fun load(url: HttpUrl, page: String, campaign: String): PatreonPage {
        require(url.pathSegments.take(2) == listOf("api", "posts"))
        return PatreonPage(request(url, page), campaign)
    }

    private fun request(url: HttpUrl, page: String): JSONObject {
        require(url.isHttps && url.host == "www.patreon.com" && url.port == 443)
        val cookies = requireNotNull(cookiesFor(url))
        val get = Request.Builder().url(url)
            .header("Cookie", cookies).header("Referer", PATREON_HOME + page)
            .header("Content-Type", "application/vnd.api+json").header("Accept", "*/*").build()
        return api.newCall(get).execute().use {
            if (it.code != 200) throw HttpFailure(it.code, retryDeadline(it.header("Retry-After"), System.currentTimeMillis()))
            val stream = requireNotNull(it.body).source()
            require(!stream.request(16L * 1024 * 1024 + 1))
            JSONObject(stream.readUtf8())
        }
    }

    fun feed(address: String, stopAfter: (PatreonPage) -> Boolean = { false }): Feed {
        val (_, campaign, viewer, page) = address.split(':', limit = 4)
        val url = patreonPostsUrl(campaign, viewer)
        val first = load(url, page, campaign)
        val posts = mutableListOf<Post>()
        val seen = mutableSetOf(url)
        var current = first
        while (true) {
            for (post in current.posts) {
                val extension = if (post.audio.toHttpUrl().encodedPath.endsWith(".m3u8")) ".m3u8" else ""
                posts.add(post.copy(audio = "$PATREON$campaign:${post.identity}$extension:$page"))
            }
            // Include the overlapping page so recent edits are still picked up.
            if (stopAfter(current)) break
            val next = current.next ?: break
            if (!seen.add(next)) break
            current = load(next, page, campaign)
        }
        return Feed(first.title, posts.distinctBy { it.identity }, first.artwork)
    }

    fun resolve(reference: String): String {
        val (_, campaign, key, page) = reference.split(':', limit = 4)
        val id = key.removeSuffix(".m3u8")
        require(id.matches(numericId))
        return load("$POSTS/$id?$POST_FIELDS&$VERSION".toHttpUrl(), page, campaign)
            .posts.single { it.identity == id }.audio
    }
}

private const val VERSION = "json-api-use-default-includes=false&json-api-version=1.0"

private const val POST_FIELDS =
    "include=campaign%2Caccess_rules%2Caccess_rules.tier.null%2Cattachments_media%2Caudio%2Caudio_preview.null%2C" +
    "custom_thumbnail_media.null%2Cdrop%2Cimages%2Cmedia%2Cnative_video_insights%2Cprimary_image%2Cpoll.choices%2C" +
    "poll.current_user_responses.user%2Cpoll.current_user_responses.choice%2Cpoll.current_user_responses.poll%2C" +
    "shows.null%2Cuser%2Cuser_defined_tags%2Cvideo.null%2Ccontent_unlock_options.product_variant.null%2C" +
    "content_unlock_options.reward.null%2Ccontent_unlock_options.product_variant.collection.null%2Clivestream%2C" +
    "livestream.state%2Clivestream.display%2Crss_synced_feed%2Cpost_new_comment_identity%2C" +
    "post_new_comment_identity.avatar%2Cpost_new_comment_identity.community_profile%2C" +
    "post_new_comment_identity.identity_badges%2Cauthors%2Cauthors.avatar%2Cauthors.community_profile" +
    "&fields[campaign]=currency%2Cshow_audio_post_download_links%2Cavatar_photo_url%2Cavatar_photo_image_urls%2C" +
    "is_nsfw%2Cis_monthly%2Cname%2Curl%2Cpatron_count%2Cprimary_theme_color%2Cshow_free_membership_cta" +
    "&fields[post]=attachments_preview_metadata%2Cchange_visibility_at%2Ccomment_count%2Ccommenter_count%2C" +
    "content_json_string%2Ccreated_at%2Cedited_at%2Ccurrent_user_can_comment%2Ccurrent_user_can_delete%2C" +
    "current_user_can_edit%2Ccurrent_user_can_report%2Ccurrent_user_can_view%2C" +
    "current_user_comment_disallowed_reason%2Ccurrent_user_has_liked%2Ccurrent_user_has_reshared%2Cembed%2Cimage%2C" +
    "insights_last_updated_at%2Cis_paid%2Cis_preview_blurred%2Chas_custom_thumbnail%2Clike_count%2Creshare_count%2C" +
    "meta_image_url%2Cmin_cents_pledged_to_view%2Cmonetization_ineligibility_reason%2Cpost_file%2Cpost_metadata%2C" +
    "published_at%2Cpatreon_url%2Cpost_type%2Cpledge_url%2Cpreview_asset_type%2Cthumbnail%2Cthumbnail_url%2C" +
    "teaser_text_json_string%2Ccontent_teaser_text%2Ccleaned_teaser_text%2Ctitle%2Cupgrade_url%2Curl%2C" +
    "was_posted_by_campaign_owner%2Chas_ti_violation%2Cmoderation_status%2Cpost_level_suspension_removal_date%2C" +
    "pls_one_liners_by_category%2Cvideo%2Cvideo_preview%2Cview_count%2Ccontent_unlock_options%2C" +
    "is_new_to_current_user%2Cwatch_state%2Cauthors%2Cis_fan_giftable%2Cis_header_media_free" +
    "&fields[post_tag]=tag_type%2Cvalue" +
    "&fields[user]=image_url%2Cfull_name%2Curl" +
    "&fields[access_rule]=access_rule_type%2Camount_cents" +
    "&fields[livestream]=display%2Cstate" +
    "&fields[media]=id%2Cimage_urls%2Cdisplay%2Cdownload_url%2Cmetadata%2Cfile_name%2Cstate" +
    "&fields[native_video_insights]=average_view_duration%2Caverage_view_pct%2Chas_preview%2Cid%2C" +
    "last_updated_at%2Cnum_views%2Cpreview_views%2Cvideo_duration" +
    "&fields[content-unlock-option]=content_unlock_type%2Cis_current_user_eligible%2Creward_benefit_categories" +
    "&fields[product-variant]=price_cents%2Ccurrency_code%2Ccheckout_url%2Cis_hidden%2Cpublished_at_datetime%2C" +
    "content_type%2Corders_count%2Caccess_metadata%2Clive_sale_discounted_price_info" +
    "&fields[shows]=id%2Ctitle%2Cdescription%2Cthumbnail" +
    "&fields[display-identity]=name%2Clink_url" +
    "&fields[community-profile]=name%2Centity_id" +
    "&fields[primary-image]=image_icon%2Cimage_small%2Cimage_medium%2Cimage_large%2Cprimary_image_type%2C" +
    "alt_text%2Cimage_colors%2Cis_fallback%2Cprefer_alternate_display%2Cid" +
    "&fields[identity-badge]=badge_type"
