package io.github.exstrim401.mumuru

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import coil.ImageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

object Artwork {
    private var loader: ImageLoader? = null

    @Synchronized
    private fun loader(context: Context) = loader ?: ImageLoader.Builder(context.applicationContext)
        .okHttpClient { OkHttpClient.Builder().followSslRedirects(false).build() }
        .build().also { loader = it }

    suspend fun load(context: Context, primary: ByteArray?, fallback: ByteArray?): Bitmap? =
        withContext(Dispatchers.IO) {
            for (encrypted in listOfNotNull(primary, fallback)) {
                val url = runCatching { Addresses.open(encrypted) }.getOrNull() ?: continue
                val request = ImageRequest.Builder(context.applicationContext)
                    .data(url).diskCacheKey(digest(url)).size(640).allowHardware(false).build()
                val drawable = loader(context).execute(request).drawable as? BitmapDrawable
                if (drawable != null) return@withContext drawable.bitmap
            }
            null
        }
}

@Composable
fun Cover(primary: ByteArray?, fallback: ByteArray?, modifier: Modifier) {
    // Reused library rows must never show another entry's artwork.
    key(primary.contentHashCode(), fallback.contentHashCode()) {
        CoverImage(rememberArtwork(primary, fallback), modifier)
    }
}

@Composable
internal fun rememberArtwork(primary: ByteArray?, fallback: ByteArray?,
                             load: suspend (Context, ByteArray?, ByteArray?) -> Bitmap? = Artwork::load): Bitmap? {
    val context = LocalContext.current
    if (primary == null && fallback == null) return null
    // Restart only the request, keeping the player's cover and backdrop until it finishes.
    val image by produceState<Bitmap?>(null, primary.contentHashCode(), fallback.contentHashCode()) {
        value = load(context, primary, fallback)
    }
    return image
}

@Composable
internal fun CoverImage(bitmap: Bitmap?, modifier: Modifier) {
    Box(modifier.clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Rounded.GraphicEq, null, Modifier.fillMaxSize(0.5f),
            tint = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

@Composable
internal fun PlayerBackdrop(entry: Entry, content: @Composable (Bitmap?, Modifier) -> Unit) {
    val bitmap = rememberArtwork(entry.episode.artwork, entry.feedArtwork)
    val colors = MaterialTheme.colorScheme
    var controlsHeight by remember { mutableIntStateOf(0) }
    Box(Modifier.fillMaxSize().background(colors.surfaceContainerLow)) {
        // Crop against the controls and status bar, independent of the description and scroll offset.
        Box(Modifier.fillMaxWidth().testTag("player-backdrop")) {
            Spacer(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                .height(with(LocalDensity.current) { controlsHeight.toDp() }))
            if (bitmap != null) {
                Image(bitmap.asImageBitmap(), null, Modifier.matchParentSize().blur(38.dp),
                    contentScale = ContentScale.Crop)
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(
                    Color.Black.copy(alpha = .55f), Color.Black.copy(alpha = .24f),
                    Color.Black.copy(alpha = .62f), Color.Black.copy(alpha = .74f)))))
            } else {
                Box(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.safeDrawing)
                    .background(Color.Black.copy(alpha = .58f)))
            }
        }
        content(bitmap, Modifier.onSizeChanged { controlsHeight = it.height })
    }
}

@Composable
internal fun PlayerArtwork(bitmap: Bitmap?, modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val palette = if (bitmap == null) colors else colors.copy(
            primary = Color.White, onPrimary = Color(0xFF18181B),
            onSurface = Color.White, onSurfaceVariant = Color.White.copy(alpha = .86f),
            secondaryContainer = Color.White.copy(alpha = .16f), onSecondaryContainer = Color.White,
            secondary = Color.White, onSecondary = Color.Black,
            surfaceVariant = Color.White.copy(alpha = .3f))
    MaterialTheme(colorScheme = palette) {
        CompositionLocalProvider(LocalContentColor provides palette.onSurface) {
            Column(modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 22.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally, content = content)
        }
    }
}
