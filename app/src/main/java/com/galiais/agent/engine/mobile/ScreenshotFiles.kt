package com.galiais.agent.engine.mobile

import java.io.File

/** Create the file as the app before a privileged producer opens it for writing. */
internal suspend fun <T> withPrivateScreenshotFile(cacheDir: File, block: suspend (File) -> T): T {
    val directory = File(cacheDir, "mobile-shots")
    check(directory.isDirectory || directory.mkdirs()) { "无法创建截图临时目录" }
    val file = File.createTempFile("capture-", ".png", directory)
    try {
        // Keep app ownership and SELinux context; root must write into this existing file.
        check(file.setReadable(false, false) && file.setWritable(false, false) &&
            file.setReadable(true, true) && file.setWritable(true, true)) { "无法设置截图临时文件权限" }
        return block(file)
    } finally {
        file.delete()
    }
}
