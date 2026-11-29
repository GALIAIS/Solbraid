package com.galiais.agent.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.MessageImage
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URI
import java.util.Base64

private suspend fun imageBytes(app: GaliaisApplication, image: MessageImage): ByteArray = withContext(Dispatchers.IO) {
    val limit = 8 * 1024 * 1024
    app.conversations.messageImages.file(image)?.let { file ->
        require(file.length() in 1..limit.toLong())
        return@withContext file.readBytes()
    }
    val source = image.source
    if (source.startsWith("data:image/")) {
        require(source.length <= 12 * 1024 * 1024)
        return@withContext Base64.getMimeDecoder().decode(source.substringAfter(','))
    }
    if (source.startsWith("/") || source.startsWith("file://")) {
        val path = if (source.startsWith("file://")) URI(source).path else source
        return@withContext app.fileManager.stageReadableFile(FileRef(FileScope.LINUX_WORKSPACE, path), maxBytes = limit.toLong()).readBytes()
    }
    require(source.startsWith("https://") || source.startsWith("http://")) { "图片来源不可用" }
    val connection = URI(source).toURL().openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        require(connection.responseCode in 200..299 && connection.contentLengthLong <= limit)
        connection.inputStream.use { stream ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                require(output.size() + count <= limit)
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    } finally { connection.disconnect() }
}

@Composable
private fun messageBitmap(image: MessageImage, maxDimension: Int): Pair<Boolean, ImageBitmap?> {
    val app = LocalContext.current.applicationContext as GaliaisApplication
    val result by produceState<Pair<Boolean, ImageBitmap?>>(false to null, image, maxDimension) {
        val bitmap = try {
            val bytes = imageBytes(app, image)
            withContext(Dispatchers.Default) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                require(bounds.outWidth > 0 && bounds.outHeight > 0)
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDimension) sample *= 2
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
        value = true to bitmap
    }
    return result
}

@Composable
internal fun MessageImages(images: List<MessageImage>, imageCount: Int) {
    var selected by remember { mutableStateOf<MessageImage?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        images.forEachIndexed { index, image ->
            key(index, image.source) {
                val (loaded, bitmap) = messageBitmap(image, 640)
                Box(
                    Modifier.width(260.dp).heightIn(min = 80.dp, max = 240.dp).clip(D.shape(10.dp))
                        .background(G.surfaceSubtle).clickable { selected = image },
                    contentAlignment = Alignment.Center,
                ) {
                    if (bitmap != null) Image(bitmap, "图片 ${index + 1}，点击放大", Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height), contentScale = ContentScale.Fit)
                    else Text(if (loaded) "图片无法读取，点击重试" else "正在加载图片…", color = G.inkMuted, modifier = Modifier.padding(12.dp))
                }
            }
        }
        if (imageCount > images.size) Text("${imageCount - images.size} 张历史图片未保存原始数据", color = G.onUserBubble.copy(alpha = 0.78f))
    }
    selected?.let { image ->
        Dialog(onDismissRequest = { selected = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            var scale by remember(image) { mutableFloatStateOf(1f) }
            var offset by remember(image) { mutableStateOf(Offset.Zero) }
            val (loaded, bitmap) = messageBitmap(image, 2048)
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                if (bitmap != null) {
                    Box(Modifier.fillMaxSize().clip(D.shape(0.dp)).pointerInput(image) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(1f, 6f)
                            offset = if (scale == 1f) Offset.Zero else offset + pan
                        }
                    }) {
                        Image(bitmap, image.name, Modifier.fillMaxSize().graphicsLayer {
                            scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
                        }, contentScale = ContentScale.Fit)
                    }
                } else Text(if (loaded) "图片无法读取或原文件已不存在" else "正在加载图片…", color = Color.White, modifier = Modifier.align(Alignment.Center))
                Icon(GaliaisIcons.Close, "关闭图片预览", tint = Color.White,
                    modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(12.dp).size(44.dp).clickable { selected = null }.padding(10.dp))
            }
        }
    }
}
