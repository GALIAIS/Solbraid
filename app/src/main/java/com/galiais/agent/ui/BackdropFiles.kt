package com.galiais.agent.ui

import com.galiais.agent.engine.ThemeConfig
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import kotlin.math.roundToInt

internal object BackdropFiles {
    private const val MAX_EDGE = 1440
    private val generated = Regex("""custom_(?:[0-9]+|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})\.(?:jpg|png)""")

    fun targetSize(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val longest = maxOf(width, height)
        if (longest <= MAX_EDGE) return width to height
        val ratio = MAX_EDGE.toDouble() / longest
        return (width * ratio).roundToInt().coerceAtLeast(1) to
            (height * ratio).roundToInt().coerceAtLeast(1)
    }

    fun resolve(dir: File, name: String): File? {
        val safe = ThemeConfig.sanitizeCustomBackdropName(name).ifEmpty { return null }
        val file = File(dir, safe)
        return try {
            file.takeIf { it.canonicalFile == File(dir.canonicalFile, safe) }
        } catch (_: IOException) {
            null
        }
    }

    fun save(dir: File, hasAlpha: Boolean, encode: (OutputStream) -> Boolean): String {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("背景目录不可用")
        val name = "custom_" + UUID.randomUUID() + if (hasAlpha) ".png" else ".jpg"
        val temp = File(dir, "$name.tmp")
        try {
            FileOutputStream(temp).use { out ->
                if (!encode(out) || out.channel.size() == 0L) throw IOException("图片编码失败")
                out.fd.sync()
            }
            if (!temp.renameTo(File(dir, name))) throw IOException("背景写入失败")
            return name
        } finally {
            temp.delete()
        }
    }

    fun prune(dir: File, keepNames: Set<String>, onRemoved: (String) -> Unit) {
        val keep = keepNames.mapTo(mutableSetOf(), ThemeConfig::sanitizeCustomBackdropName)
        dir.listFiles().orEmpty().filter { file ->
            generated.matches(file.name) && file.name !in keep && file.isFile && resolve(dir, file.name) != null
        }.sortedByDescending { it.lastModified() }.drop(8).forEach { old ->
            if (old.delete()) onRemoved(old.name)
        }
    }
}
