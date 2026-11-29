package com.galiais.agent

import android.content.Context
import android.content.pm.PackageManager
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/** 每种运行模式只保留一次完整握手成功的 APK 平台资源，不保存用户工作区和配置。 */
internal class RuntimeCheckpoint(private val context: Context, mode: String) {
    private val prefix = "galiais/runtime"
    private val directory = File(context.noBackupFilesDir, "runtime-checkpoint-$mode")
    private val prefs = context.getSharedPreferences("runtime-checkpoint-$mode", Context.MODE_PRIVATE)
    private val manifestName = "package-manifest.json"
    private val candidate by lazy { digest(context.assets.open("$prefix/$manifestName")) }
    private val healthy get() = prefs.getString("healthy", null)
    val changed get() = healthy != null && healthy != candidate
    val useBaseline get() = changed && prefs.getString("rejected", null) == candidate

    fun markReady(recovered: Boolean) {
        if (recovered) {
            check(prefs.edit().putString("rejected", candidate).commit()) { "无法保存安全模式状态" }
            return
        }
        val old = healthy
        val baseline = archive(candidate)
        if (old == candidate && baseline.baseFile.isFile) return
        val output = baseline.startWrite()
        try {
            File(context.applicationInfo.sourceDir).inputStream().use { it.copyTo(output, 262144) }
            baseline.finishWrite(output)
        } catch (error: Exception) {
            baseline.failWrite(output)
            throw error
        }
        check(prefs.edit().putString("healthy", candidate).remove("rejected").commit()) { "无法保存已验证的运行版本" }
        if (old != null && old != candidate) archive(old).delete()
    }

    private fun archive(id: String): AtomicFile {
        require(id.matches(Regex("[0-9a-f]{64}")))
        return AtomicFile(File(directory, "$id.apk"))
    }

    fun restore(directory: File, cancelled: () -> Boolean) {
        val baseline = archive(requireNotNull(healthy))
        baseline.openRead().close()
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val saved = pm.getPackageArchiveInfo(baseline.baseFile.path, flags)
        val installed = pm.getPackageInfo(context.packageName, flags)
        val signers = installed.signingInfo?.apkContentsSigners?.toSet()
        check(!signers.isNullOrEmpty() && saved?.packageName == context.packageName &&
            saved.signingInfo?.apkContentsSigners?.toSet() == signers) { "安全模式安装包签名不匹配" }
        ZipFile(baseline.baseFile).use { zip ->
            val manifest = requireNotNull(zip.getEntry("assets/$prefix/$manifestName"))
            check(digest(zip.getInputStream(manifest)) == healthy) { "安全模式组件清单校验失败" }
            val files = JSONObject(zip.getInputStream(manifest).bufferedReader().use { it.readText() }).getJSONArray("files")
            for (i in 0 until files.length()) {
                check(!cancelled()) { "已取消恢复" }
                val spec = files.getJSONObject(i)
                val name = spec.getString("name")
                require(name.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]*")))
                val entry = requireNotNull(zip.getEntry("assets/$prefix/$name")) { "安全模式缺少组件：$name" }
                val target = AtomicFile(File(directory, name))
                val output = target.startWrite()
                try {
                    val hash = MessageDigest.getInstance("SHA-256")
                    val count = java.security.DigestInputStream(zip.getInputStream(entry), hash).use { it.copyTo(output) }
                    check(count == spec.getLong("size") && hex(hash.digest()) == spec.getString("sha256")) { "安全模式组件校验失败：$name" }
                    target.finishWrite(output)
                } catch (error: Exception) {
                    target.failWrite(output)
                    throw error
                }
            }
            val target = AtomicFile(File(directory, manifestName))
            val output = target.startWrite()
            try {
                zip.getInputStream(manifest).use { it.copyTo(output) }
                target.finishWrite(output)
            } catch (error: Exception) {
                target.failWrite(output)
                throw error
            }
        }
    }

    private fun digest(input: InputStream): String = input.use {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
        hex(hash.digest())
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}
