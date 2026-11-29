package com.galiais.agent.engine

import java.io.File
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** Durable, content-addressed images. Timeline state carries file references, not base64 payloads. */
internal class MessageImageStore(private val directory: File) {
    private fun hash(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }
    private fun manifest(key: ConversationKey, id: String) = File(directory, "messages/${hash("${key.route}\u0000$id".toByteArray())}.json")

    fun file(image: MessageImage): File? {
        val id = image.source.removePrefix("attachment:")
        return if (image.source.startsWith("attachment:") && id.matches(Regex("[a-f0-9]{64}"))) File(directory, "blobs/$id") else null
    }

    @Synchronized
    fun retain(key: ConversationKey, message: TimelineItem.UserMessage): TimelineItem.UserMessage {
        val saved = runCatching {
            JSONArray(manifest(key, message.id).readText()).objects().map {
                MessageImage(it.getString("source"), it.getString("mimeType"), it.getString("name"))
            }
        }.getOrDefault(emptyList())
        val incoming = message.images.ifEmpty { saved }
        val images = incoming.map { image ->
            if (!image.source.startsWith("data:image/")) return@map image
            // Malformed historical payloads must not prevent the rest of the conversation loading.
            runCatching {
                val split = image.source.indexOf(',')
                require(split > 0 && image.source.substring(0, split).endsWith(";base64"))
                require(image.source.length <= 12 * 1024 * 1024)
                val data = Base64.getDecoder().decode(image.source.substring(split + 1).filterNot(Char::isWhitespace))
                require(data.isNotEmpty() && data.size <= 8 * 1024 * 1024)
                val id = hash(data)
                val target = File(directory, "blobs/$id")
                if (!target.isFile) atomicWrite(target, data)
                image.copy(source = "attachment:$id", mimeType = image.source.substring(5, split).substringBefore(';'))
            }.getOrElse { image }
        }
        if (images.isNotEmpty() && images != saved) {
            val json = JSONArray().apply { images.forEach { put(JSONObject().put("source", it.source).put("mimeType", it.mimeType).put("name", it.name)) } }
            atomicWrite(manifest(key, message.id), json.toString().toByteArray())
        }
        return message.copy(images = images, imageCount = maxOf(message.imageCount, images.size))
    }

    private fun atomicWrite(target: File, data: ByteArray) {
        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) { "无法创建图片目录" }
        val temporary = File.createTempFile("image-", ".tmp", target.parentFile)
        try {
            temporary.outputStream().use { it.write(data); it.fd.sync() }
            check(temporary.renameTo(target)) { "无法保存会话图片" }
        } finally { temporary.delete() }
    }
}
