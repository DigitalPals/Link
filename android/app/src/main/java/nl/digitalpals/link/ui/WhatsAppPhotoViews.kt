package nl.digitalpals.link.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import nl.digitalpals.link.domain.WhatsAppAttachment
import nl.digitalpals.link.domain.WhatsAppPhotoLoad
import nl.digitalpals.link.domain.WhatsAppPhotoSlot
import nl.digitalpals.link.domain.WhatsAppReplyRules
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/*
 * WhatsApp photos on screen (docs/android-app.md, section 9n): a bubble's photo, the photos picked
 * for a send with their captions, the full-screen viewer with zoom, Save and Share, and the reply
 * suggestions. Pictures are decoded from memory into memory; nothing here writes one to disk.
 */

/** Decoded pictures, by the JPEG they came from (its identity) and the size asked for: memory only. */
internal object PhotoBitmaps {
    private val cache = object : LruCache<Pair<ByteArray, Int>, ImageBitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: Pair<ByteArray, Int>, value: ImageBitmap): Int = value.width * value.height * 4
    }

    /** [jpeg] decoded to no more than [maxEdge] pixels on its longest edge, or null when it doesn't decode. */
    fun get(jpeg: ByteArray, maxEdge: Int): ImageBitmap? {
        val key = jpeg to maxEdge
        cache.get(key)?.let { return it }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        return bmp.asImageBitmap().also { cache.put(key, it) }
    }

    fun clear() = cache.evictAll()
}

/** A bubble's photo: at most this wide, and this tall (a portrait one is narrower). */
private val PHOTO_WIDTH = 240.dp
private val PHOTO_HEIGHT = 260.dp

/** The picture's aspect, kept between a square and a tall or wide strip so a bubble never gets extreme. */
private fun aspect(w: Int, h: Int): Float = (w.toFloat() / h.coerceAtLeast(1)).coerceIn(0.5f, 2f)

/**
 * A bubble's photo: read when it shows ([onNeeded], for a received one), a spinner while it is on
 * its way, the picture (a tap opens it), or a line when Link no longer holds it or couldn't read it.
 */
@Composable
internal fun WaPhoto(
    slot: WhatsAppPhotoSlot,
    load: WhatsAppPhotoLoad?,
    outgoing: Boolean,
    onNeeded: (String) -> Unit,
    onOpen: () -> Unit,
    onRetry: (String) -> Unit,
) {
    val id = slot.messageId
    LaunchedEffect(slot.key, load == null) { if (load == null && id != null) onNeeded(id) }
    val fg = if (outgoing) Color.White else LinkTheme.ios.label
    val corner = RoundedCornerShape(12.dp)
    when (load) {
        is WhatsAppPhotoLoad.Ready -> {
            val bmp = remember(load) { PhotoBitmaps.get(load.jpeg, 1080) }
            if (bmp == null) {
                PhotoLine(Icons.Filled.BrokenImage, "Photo", "Link couldn't show it", fg)
            } else {
                val a = aspect(load.width, load.height)
                Image(
                    bmp,
                    contentDescription = "Photo",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .width(minOf(PHOTO_WIDTH, PHOTO_HEIGHT * a))
                        .aspectRatio(a)
                        .clip(corner)
                        .clickable(role = Role.Button, onClickLabel = "Open the photo", onClick = onOpen),
                )
            }
        }
        WhatsAppPhotoLoad.Gone -> PhotoLine(Icons.Filled.Image, "Photo", "No longer on Link · Open it on your primary phone", fg)
        WhatsAppPhotoLoad.Failed -> {
            val retry = id?.let { { onRetry(it) } }
            Row(
                Modifier.then(if (retry != null) Modifier.clickable(role = Role.Button, onClickLabel = "Load the photo again", onClick = retry) else Modifier),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PhotoLine(Icons.Filled.BrokenImage, "Photo", if (retry != null) "Couldn't load it · Tap to try again" else "Not on this phone any more", fg)
                if (retry != null) Icon(Icons.Rounded.Refresh, contentDescription = null, tint = fg, modifier = Modifier.padding(start = 6.dp).size(18.dp))
            }
        }
        WhatsAppPhotoLoad.Loading, null -> Box(
            Modifier.width(PHOTO_WIDTH).aspectRatio(4f / 3f).clip(corner).background(fg.copy(alpha = 0.12f)).semantics { contentDescription = "Loading the photo" },
            contentAlignment = Alignment.Center,
        ) {
            if (id != null) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = fg.copy(alpha = 0.8f))
            } else {
                Icon(Icons.Filled.Image, contentDescription = null, tint = fg.copy(alpha = 0.7f), modifier = Modifier.size(28.dp))
            }
        }
    }
}

@Composable
private fun PhotoLine(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, hint: String, fg: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Column {
            Text(title, style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = fg)
            Text(hint, style = IosType.caption, color = fg.copy(alpha = 0.75f))
        }
    }
}

/**
 * The photos picked for the next send: each one's thumbnail (the selected one's caption is in the
 * composer), a cross to leave it out, and the line saying each goes as its own message.
 */
@Composable
internal fun AttachmentTray(
    attachments: List<WhatsAppAttachment>,
    selected: String?,
    onSelect: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    val ios = LinkTheme.ios
    val teal = LinkTheme.colors.whatsApp
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            attachments.forEachIndexed { i, a ->
                val on = a.id == selected
                val label = "Photo ${i + 1} of ${attachments.size}"
                Box(Modifier.size(72.dp)) {
                    val bmp = remember(a.jpeg) { PhotoBitmaps.get(a.jpeg, 216) }
                    Box(
                        Modifier
                            .align(Alignment.BottomStart)
                            .size(64.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .border(if (on) 2.5.dp else 0.5.dp, if (on) teal else ios.separator, RoundedCornerShape(12.dp))
                            .background(ios.fill)
                            .clickable(role = Role.Button, onClickLabel = "Write its caption") { onSelect(a.id) }
                            .semantics { contentDescription = if (on) "$label, its caption is in the composer" else label },
                    ) {
                        if (bmp != null) Image(bmp, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    }
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.65f))
                            .border(1.dp, Color.White.copy(alpha = 0.85f), CircleShape)
                            .clickable(role = Role.Button, onClickLabel = "Leave out $label") { onRemove(a.id) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Leave out $label", tint = Color.White, modifier = Modifier.size(14.dp))
                    }
                }
            }
        }
        val index = attachments.indexOfFirst { it.id == selected }.takeIf { it >= 0 } ?: 0
        val line = if (attachments.size == 1) "One photo · the caption is optional" else "${attachments.size} photos, each its own message · caption for photo ${index + 1}"
        Text(line, style = IosType.caption, color = ios.secondaryLabel, modifier = Modifier.padding(start = 4.dp, top = 6.dp))
    }
}

/**
 * The replies OpenAI suggested (zero to three): a tap only fills the draft, the person still taps
 * Send. Labelled, so it is clear where they came from.
 */
@Composable
internal fun SuggestionChips(replies: List<String>, onPick: (String) -> Unit) {
    if (replies.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(Modifier.padding(start = 18.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = LinkTheme.ios.secondaryLabel, modifier = Modifier.size(12.dp))
            Spacer(Modifier.width(4.dp))
            Text(WhatsAppReplyRules.LABEL, style = IosType.caption, color = LinkTheme.ios.secondaryLabel)
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            replies.forEach { r ->
                Text(
                    r,
                    style = IosType.subheadline,
                    color = LinkTheme.colors.whatsAppText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .widthIn(max = 280.dp)
                        .clip(RoundedCornerShape(50))
                        .border(1.dp, LinkTheme.ios.separator, RoundedCornerShape(50))
                        .background(cardColor())
                        // Fills the draft only: the person still taps Send.
                        .clickable(role = Role.Button, onClickLabel = "Put in the draft") { onPick(r) }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
    }
}

/** Keep the same point under the fingers, then stop at the edges of the fitted picture. */
internal fun photoOffset(
    viewport: IntSize, image: IntSize, previous: Float, next: Float,
    offset: Offset, focus: Offset, pan: Offset,
): Offset {
    if (next <= 1f || viewport.width <= 0 || viewport.height <= 0) return Offset.Zero
    val fit = minOf(viewport.width.toFloat() / image.width, viewport.height.toFloat() / image.height)
    val center = Offset(viewport.width / 2f, viewport.height / 2f)
    val target = offset + pan + (focus - center - offset) * (1f - next / previous)
    val dx = ((image.width * fit * next - viewport.width) / 2f).coerceAtLeast(0f)
    val dy = ((image.height * fit * next - viewport.height) / 2f).coerceAtLeast(0f)
    return Offset(target.x.coerceIn(-dx, dx), target.y.coerceIn(-dy, dy))
}

/**
 * One photo full screen, on black: pinch or double-tap to zoom, drag to look around; Save puts it
 * in the phone's Pictures, Share hands it to another app. Both only on a tap.
 */
@Composable
internal fun WhatsAppPhotoViewer(
    photo: WhatsAppPhotoLoad.Ready,
    title: String,
    caption: String?,
    onClose: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
) {
    // A chat can occupy just the right pane. Give the viewer its own window across the fold.
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        PhotoContent(photo, title, caption, onClose, onSave, onShare)
    }
}

@Composable
private fun PhotoContent(
    photo: WhatsAppPhotoLoad.Ready,
    title: String,
    caption: String?,
    onClose: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
) {
    val bmp = remember(photo) { PhotoBitmaps.get(photo.jpeg, 4096) }
    var controls by remember(photo) { mutableStateOf(bmp == null) }
    val view = LocalView.current
    val window = (view.parent as DialogWindowProvider).window
    LaunchedEffect(controls, window) {
        val bars = WindowCompat.getInsetsController(window, view)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (controls) bars.show(WindowInsetsCompat.Type.systemBars()) else bars.hide(WindowInsetsCompat.Type.systemBars())
    }
    var scale by remember(photo) { mutableFloatStateOf(1f) }
    var offset by remember(photo) { mutableStateOf(Offset.Zero) }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        if (bmp != null) {
            Image(
                bmp,
                contentDescription = "Photo" + (caption?.let { ": $it" } ?: ""),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged {
                        scale = 1f
                        offset = Offset.Zero
                    }
                    .semantics {
                        onClick(if (controls) "Hide photo controls" else "Show photo controls") {
                            controls = !controls
                            true
                        }
                    }
                    .pointerInput(photo) {
                        detectTapGestures(onTap = { controls = !controls }, onDoubleTap = { point ->
                            val next = if (scale > 1f) 1f else 2.5f
                            offset = photoOffset(size, IntSize(bmp.width, bmp.height), scale, next, offset, point, Offset.Zero)
                            scale = next
                        })
                    }
                    .pointerInput(photo) {
                        detectTransformGestures { focus, pan, zoom, _ ->
                            val next = (scale * zoom).coerceIn(1f, 6f)
                            offset = photoOffset(size, IntSize(bmp.width, bmp.height), scale, next, offset, focus, pan)
                            scale = next
                        }
                    }
                    .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
            )
        } else {
            Text("Link couldn't show this photo", style = IosType.body, color = Color.White, modifier = Modifier.align(Alignment.Center))
        }
        if (!controls) return@Box
        Row(
            Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).statusBarsPadding().padding(8.dp).align(Alignment.TopCenter),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(44.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.16f)).clickable(role = Role.Button, onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "Close the photo", tint = Color.White)
            }
            Text(
                title,
                style = IosType.headline,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            )
        }
        Column(
            Modifier.fillMaxWidth().align(Alignment.BottomCenter).background(Color.Black.copy(alpha = 0.55f)).navigationBarsPadding().padding(16.dp),
        ) {
            if (!caption.isNullOrBlank()) {
                Text(messageText(caption), style = IosType.body, color = Color.White, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.heightIn(max = 120.dp))
                Spacer(Modifier.height(12.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ViewerButton(Icons.Rounded.Download, "Save", "Save to Pictures", onSave)
                ViewerButton(Icons.Rounded.Share, "Share", "Share the photo", onShare)
            }
        }
    }
}

@Composable
private fun ViewerButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, action: String, onClick: () -> Unit) {
    Row(
        Modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(alpha = 0.16f))
            .clickable(role = Role.Button, onClickLabel = action, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = Color.White)
    }
}
