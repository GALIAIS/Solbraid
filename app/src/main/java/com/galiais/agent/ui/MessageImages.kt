package com.galiais.agent.ui

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.DEFAULT_WORKSPACE
import com.galiais.agent.engine.MessageImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

internal val LocalImageDirectory = staticCompositionLocalOf { DEFAULT_WORKSPACE }
internal val LocalMarkdownImagePreview = staticCompositionLocalOf<((MessageImage) -> Unit)?> { null }
private const val IMAGE_BYTE_LIMIT = 8 * 1024 * 1024

// Only immutable sources are cached. Files and URLs can change between previews.
private val messageBitmapCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
}

private fun InputStream.readImageBytes(): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(output.size() + count <= IMAGE_BYTE_LIMIT) { "图片超过 8 MB，无法预览" }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

private suspend fun imageBytes(app: GaliaisApplication, image: MessageImage, directory: String): ByteArray {
    app.conversations.messageImages.file(image)?.let { file ->
        return file.inputStream().use { it.readImageBytes() }
    }
    val source = image.source.trim().removeSurrounding("<", ">")
    if (source.startsWith("data:image/", ignoreCase = true)) {
        require(source.length <= 12 * 1024 * 1024) { "图片超过 8 MB，无法预览" }
        val comma = source.indexOf(',')
        require(comma > 0 && source.substring(0, comma).endsWith(";base64", ignoreCase = true)) { "图片数据格式不受支持" }
        return Base64.getDecoder().decode(source.substring(comma + 1).filterNot(Char::isWhitespace)).also {
            require(it.size <= IMAGE_BYTE_LIMIT) { "图片超过 8 MB，无法预览" }
        }
    }
    parseFileLinkTarget(source)?.let { (path, _) ->
        val ref = resolveChatFileLink(path, null, directory).ref
        // Request one extra byte so oversized files fail explicitly instead of decoding a truncated copy.
        return app.fileManager.stageReadableFile(ref, maxBytes = IMAGE_BYTE_LIMIT + 1L)
            .inputStream().use { it.readImageBytes() }
    }
    require(source.startsWith("https://", true) || source.startsWith("http://", true)) { "图片地址不受支持" }
    val connection = URI(source).toURL().openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        require(connection.responseCode in 200..299) { "图片请求失败（HTTP ${connection.responseCode}）" }
        require(connection.contentLengthLong <= IMAGE_BYTE_LIMIT) { "图片超过 8 MB，无法预览" }
        return connection.inputStream.use { it.readImageBytes() }
    } finally { connection.disconnect() }
}

private data class MessageBitmap(val bitmap: ImageBitmap? = null, val error: String? = null)

/** Bounds translation to the visible edges of a centered, ContentScale.Fit image. */
internal fun clampImagePanOffset(
    offset: Offset,
    containerSize: IntSize,
    bitmapWidth: Int,
    bitmapHeight: Int,
    scale: Float,
): Offset {
    if (scale <= 1f || containerSize.width <= 0 || containerSize.height <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0) {
        return Offset.Zero
    }
    val fitScale = minOf(containerSize.width.toFloat() / bitmapWidth, containerSize.height.toFloat() / bitmapHeight)
    val fitW = bitmapWidth * fitScale
    val fitH = bitmapHeight * fitScale
    val scaledW = fitW * scale
    val scaledH = fitH * scale
    val maxPanX = ((scaledW - containerSize.width) / 2f).coerceAtLeast(0f)
    val maxPanY = ((scaledH - containerSize.height) / 2f).coerceAtLeast(0f)
    return Offset(offset.x.coerceIn(-maxPanX, maxPanX), offset.y.coerceIn(-maxPanY, maxPanY))
}

@Composable
private fun messageBitmap(image: MessageImage, maxDimension: Int, retry: Int = 0): MessageBitmap {
    val app = LocalContext.current.applicationContext as GaliaisApplication
    val directory = LocalImageDirectory.current
    val result by produceState(MessageBitmap(), image.source, directory, maxDimension, retry) {
        value = MessageBitmap()
        value = try {
            val bitmap = withContext(Dispatchers.IO) {
                val immutable = image.source.startsWith("data:image/", true) || image.source.startsWith("attachment:")
                val cacheKey = if (immutable) "$maxDimension:" + MessageDigest.getInstance("SHA-256")
                    .digest(image.source.toByteArray()).joinToString("") { "%02x".format(it) } else null
                val cached = if (retry == 0 && cacheKey != null) messageBitmapCache.get(cacheKey) else null
                cached ?: run {
                    val bytes = imageBytes(app, image, directory)
                    val decoded = requireNotNull(decodePreviewBitmap(bytes, maxDimension)) { "图片数据无效或格式不受支持" }
                    if (cacheKey != null) messageBitmapCache.put(cacheKey, decoded)
                    decoded
                }
            }
            MessageBitmap(bitmap = bitmap.asImageBitmap())
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            MessageBitmap(error = when (error) {
                is java.io.FileNotFoundException -> "图片文件不存在或无法读取"
                is java.net.SocketTimeoutException -> "图片加载超时，请重试"
                else -> error.message?.takeIf { it.isNotBlank() } ?: "图片无法读取"
            })
        }
    }
    return result
}

/** One preview path for Markdown images and user attachments, independent of the agent. */
@Composable
internal fun MessageImageCard(
    image: MessageImage,
    modifier: Modifier = Modifier,
    showCaption: Boolean = false,
    onClickOverride: (() -> Unit)? = null,
    compactTile: Boolean = false,
) {
    var selected by remember(image.source) { mutableStateOf(false) }
    val openPreview = LocalMarkdownImagePreview.current
    val result = messageBitmap(image, 640)
    val label = image.name.ifBlank { "图片" }
    Surface(
        modifier = modifier
            .semantics { contentDescription = "查看图片：$label" }
            .clickable(role = Role.Button, onClickLabel = "放大图片") {
                when {
                    onClickOverride != null -> onClickOverride()
                    openPreview != null -> openPreview(image)
                    else -> selected = true
                }
            },
        shape = D.shape(10.dp),
        color = G.surfaceSubtle,
        border = BorderStroke(0.75.dp, G.border),
    ) {
        Column {
            Box(
                modifier = if (compactTile) Modifier.fillMaxWidth().aspectRatio(1f)
                    else Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 240.dp),
                contentAlignment = Alignment.Center,
            ) {
                val bitmap = result.bitmap
                if (bitmap != null) Image(
                    bitmap, null,
                    Modifier.testTag("message-image-bitmap").then(
                        if (compactTile) Modifier.fillMaxSize()
                        else Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height),
                    ),
                    contentScale = if (compactTile) ContentScale.Crop else ContentScale.Fit,
                )
                else Text(if (result.error != null) "图片加载失败，点击查看详情" else "正在加载图片…",
                    style = MaterialTheme.typography.bodySmall, color = G.inkMuted, modifier = Modifier.padding(12.dp))
            }
            if (showCaption && image.name.isNotBlank()) {
                Text(image.name, style = MaterialTheme.typography.labelSmall, color = G.inkMuted,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
            }
        }
    }
    if (selected) MessageImagePreview(image) { selected = false }
}

@Composable
internal fun MessageImages(images: List<MessageImage>, imageCount: Int) {
    var previewIndex by remember(images) { mutableStateOf<Int?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (images.size == 1) {
            MessageImageCard(images.single(), Modifier.widthIn(max = 260.dp), onClickOverride = { previewIndex = 0 })
        } else if (images.size > 1) {
            Column(Modifier.widthIn(max = 268.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                images.chunked(2).forEachIndexed { rowIndex, rowImages ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        rowImages.forEachIndexed { columnIndex, image ->
                            val index = rowIndex * 2 + columnIndex
                            key(index, image.source) {
                                MessageImageCard(
                                    image,
                                    Modifier.weight(1f).aspectRatio(1f),
                                    onClickOverride = { previewIndex = index },
                                    compactTile = true,
                                )
                            }
                        }
                        if (rowImages.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
        if (imageCount > images.size) Text("${imageCount - images.size} 张历史图片未保存原始数据", color = G.onUserBubble.copy(alpha = 0.78f))
    }
    previewIndex?.let { index ->
        MessageImagePreview(images = images, initialIndex = index) { previewIndex = null }
    }
}

@Composable
internal fun MessageImagePreview(image: MessageImage, onDismiss: () -> Unit) =
    MessageImagePreview(images = listOf(image), initialIndex = 0, onDismiss = onDismiss)

@Composable
internal fun MessageImagePreview(images: List<MessageImage>, initialIndex: Int = 0, onDismiss: () -> Unit) {
    if (images.isEmpty()) return
    var currentIndex by remember(images, initialIndex) { mutableIntStateOf(initialIndex.coerceIn(images.indices)) }
    val current = images[currentIndex]
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        SyncFullscreenDialogWindow(Color.Black)
        var scale by remember(currentIndex, current.source) { mutableFloatStateOf(1f) }
        var offset by remember(currentIndex, current.source) { mutableStateOf(Offset.Zero) }
        var retry by remember(currentIndex, current.source) { mutableIntStateOf(0) }
        var containerSize by remember { mutableStateOf(IntSize.Zero) }
        val result = key(currentIndex, current.source) { messageBitmap(current, 2048, retry) }
        val bitmap = result.bitmap
        Column(
            Modifier.testTag("image-preview").fillMaxSize().background(Color.Black)
                // A single image has no gallery bar to reserve the navigation inset.
                .then(if (images.size == 1) Modifier.navigationBarsPadding() else Modifier),
        ) {
            Row(
                Modifier.fillMaxWidth().background(Color(0xFF0A0A0D))
                    .statusBarsPadding().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(current.name.ifBlank { "图片" }, color = Color.White, style = MaterialTheme.typography.titleSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (images.size > 1) Text("${currentIndex + 1} / ${images.size}", color = Color.White,
                        style = MaterialTheme.typography.labelMedium, maxLines = 1,
                        modifier = Modifier.background(Color.White.copy(alpha = 0.14f), CircleShape).padding(horizontal = 8.dp, vertical = 4.dp))
                }
                if (scale > 1.01f) TextButton(
                    onClick = { scale = 1f; offset = Offset.Zero },
                    modifier = Modifier.semantics { contentDescription = "重置缩放" },
                    shape = CircleShape,
                    colors = ButtonDefaults.textButtonColors(contentColor = Color.White, containerColor = Color.White.copy(alpha = 0.12f)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("${String.format(Locale.US, "%.1f", scale)}× 复位", maxLines = 1, style = MaterialTheme.typography.labelLarge)
                }
                Icon(GaliaisIcons.Close, "关闭图片预览", tint = Color.White,
                    modifier = Modifier.size(48.dp).clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onDismiss).padding(12.dp))
            }
            Box(
                Modifier.weight(1f).fillMaxWidth().clipToBounds()
                    .onSizeChanged {
                        containerSize = it
                        if (bitmap != null) {
                            offset = clampImagePanOffset(offset, it, bitmap.width, bitmap.height, scale)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (bitmap != null) {
                    Box(Modifier.fillMaxSize()
                        .pointerInput(currentIndex, current.source) { detectTapGestures(onDoubleTap = {
                            scale = if (scale > 1f) 1f else 2.5f
                            offset = Offset.Zero
                        }) }
                        .pointerInput(currentIndex, current.source, bitmap.width, bitmap.height) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scale = (scale * zoom).coerceIn(1f, 6f)
                                offset = clampImagePanOffset(offset + pan, containerSize, bitmap.width, bitmap.height, scale)
                            }
                        }) {
                        Image(bitmap, current.name, Modifier.testTag("image-preview-bitmap").fillMaxSize().graphicsLayer {
                            scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
                        }, contentScale = ContentScale.Fit)
                    }
                } else {
                    Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(result.error ?: "正在加载图片…", color = Color.White,
                            modifier = Modifier.testTag(if (result.error == null) "image-preview-loading" else "image-preview-error"))
                        if (result.error != null) TextButton(onClick = { retry++ }, modifier = Modifier.testTag("image-preview-retry")) {
                            Text("重新加载", color = Color.White)
                        }
                    }
                }
            }
            if (images.size > 1) {
                val navigationColors = ButtonDefaults.textButtonColors(
                    contentColor = Color.White,
                    disabledContentColor = Color.White.copy(alpha = 0.38f),
                )
                Row(
                    Modifier.fillMaxWidth().background(Color(0xFF0A0A0D))
                        .navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = { currentIndex = (currentIndex - 1).coerceIn(images.indices) },
                        enabled = currentIndex > 0,
                        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "上一张" },
                        colors = navigationColors,
                    ) { Text("上一张") }
                    Text("${currentIndex + 1} / ${images.size}", color = Color.White, style = MaterialTheme.typography.labelLarge)
                    TextButton(
                        onClick = { currentIndex = (currentIndex + 1).coerceIn(images.indices) },
                        enabled = currentIndex < images.lastIndex,
                        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "下一张" },
                        colors = navigationColors,
                    ) { Text("下一张") }
                }
            }
        }
    }
}
