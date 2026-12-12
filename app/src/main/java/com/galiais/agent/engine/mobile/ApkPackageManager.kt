package com.galiais.agent.engine.mobile

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import com.galiais.agent.GaliaisApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class InstalledAppEntry(
    val packageName: String, val label: String, val versionName: String, val versionCode: Long,
    val minSdk: Int, val targetSdk: Int, val isSystem: Boolean, val sourceDir: String,
    val splitDirs: List<String>, val totalSizeBytes: Long, val lastUpdateTimeMs: Long, val signingSha256: String?,
)

enum class ApkInstallCheckStatus { OK, SIGNATURE_MISMATCH, DOWNGRADE, UNSIGNED, SDK_INCOMPATIBLE, PARSE_ERROR }

data class ApkInstallPrecheck(
    val status: ApkInstallCheckStatus, val packageName: String?, val label: String?,
    val candidateVersionName: String?, val candidateVersionCode: Long?, val installedVersionName: String?,
    val installedVersionCode: Long?, val candidateSha256: String?, val installedSha256: String?,
    val splitCount: Int, val obbCount: Int, val message: String,
)

enum class ApkInstallBackend(val id: String, val label: String) {
    AUTO("auto", "自动降级链"), SHIZUKU("shizuku", "Shizuku"), DHIZUKU("dhizuku", "Dhizuku"),
    ROOT("root", "Root"), SYSTEM("system", "系统安装器"),
}

data class BundleInspection(
    val format: String, val apkEntryNames: List<String>, val obbEntries: List<Pair<String, String>>,
    val packageName: String?, val versionName: String?, val versionCode: Long?, val label: String?,
)

object ApkPackageManager {
    private val installLock = Mutex()
    private val packageId = Regex("""[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)*""")
    private const val SIGNING = PackageManager.GET_SIGNING_CERTIFICATES
    private const val MAX_MANIFEST = 1_048_576L
    private const val MAX_PAYLOAD = 16L * 1024 * 1024 * 1024

    @Suppress("DEPRECATION")
    fun listInstalledApps(context: Context, includeSystem: Boolean = false, query: String = ""): List<InstalledAppEntry> {
        val pm = context.packageManager
        val packages = runCatching { pm.getInstalledPackages(0) }.getOrDefault(emptyList())
        val term = query.trim()
        return packages.mapNotNull { info ->
            val app = info.applicationInfo ?: return@mapNotNull null
            val system = app.flags and ApplicationInfo.FLAG_SYSTEM != 0
            if (!includeSystem && system) return@mapNotNull null
            val label = runCatching { app.loadLabel(pm).toString() }.getOrDefault(info.packageName)
            if (!label.contains(term, true) && !info.packageName.contains(term, true)) return@mapNotNull null
            val splits = app.splitSourceDirs.orEmpty().toList()
            val size = (splits + app.sourceDir).sumOf { runCatching { File(it).length() }.getOrDefault(0L) }
            InstalledAppEntry(info.packageName, label, info.versionName.orEmpty(), info.longVersionCode,
                app.minSdkVersion, app.targetSdkVersion, system, app.sourceDir, splits, size, info.lastUpdateTime, null)
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { entry: InstalledAppEntry -> entry.label }.thenBy { it.packageName })
    }

    private fun fingerprints(info: PackageInfo): String? = info.signingInfo?.apkContentsSigners
        ?.map { signer -> digest(signer.toByteArray()) }?.sorted()?.takeIf { it.isNotEmpty() }?.joinToString(",")

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02X".format(it) }

    @Suppress("DEPRECATION")
    fun getInstalledSigningSha256(context: Context, packageName: String): String? = runCatching {
        fingerprints(context.packageManager.getPackageInfo(packageName, SIGNING))
    }.getOrNull()

    @Suppress("UNUSED_PARAMETER")
    fun extractInstalledApp(context: Context, entry: InstalledAppEntry, destDir: File): File {
        fun safe(text: String) = text.replace(Regex("""[^\p{L}\p{N}._-]"""), "_").take(50).trim('.').ifEmpty { "_" }
        val extension = if (entry.splitDirs.isEmpty()) "apk" else "apks"
        val dest = File(destDir, safe(entry.label) + "_" + safe(entry.versionName) + "." + extension)
        require((entry.splitDirs + entry.sourceDir).none { File(it).canonicalFile == dest.canonicalFile }) { "导出目标与源文件相同" }
        atomicWrite(dest) { out ->
            if (entry.splitDirs.isEmpty()) File(entry.sourceDir).inputStream().use { it.copyTo(out) }
            else ZipOutputStream(out).use { writeSplitArchive(it, entry) }
        }
        return dest
    }

    private fun writeSplitArchive(zip: ZipOutputStream, entry: InstalledAppEntry) {
        val splits = JSONArray()
        fun add(path: String, id: String, name: String) {
            zip.putNextEntry(ZipEntry(name))
            File(path).inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
            splits.put(JSONObject().put("id", id).put("file", name))
        }
        add(entry.sourceDir, "base", "base.apk")
        entry.splitDirs.forEachIndexed { index, path ->
            val id = File(path).nameWithoutExtension.removePrefix("split_")
            val name = "split_" + index + "_" + id.replace(Regex("[^A-Za-z0-9_.-]"), "_") + ".apk"
            add(path, id, name)
        }
        val manifest = JSONObject().put("package_name", entry.packageName).put("version_name", entry.versionName)
            .put("version_code", entry.versionCode).put("name", entry.label).put("split_apks", splits)
        zip.putNextEntry(ZipEntry("manifest.json"))
        zip.write(manifest.toString().toByteArray())
        zip.closeEntry()
    }

    private fun atomicWrite(target: File, write: (OutputStream) -> Unit) {
        val dir = requireNotNull(target.absoluteFile.parentFile)
        check(dir.isDirectory || dir.mkdirs()) { "无法创建目标目录" }
        val temp = File.createTempFile(".apk-export-", ".tmp", dir)
        try {
            temp.outputStream().buffered().use(write)
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun checkedPath(path: String): String {
        require(path.isNotEmpty() && '\\' !in path && ':' !in path && path.none { it.isISOControl() } &&
            path.split('/').none { it.isEmpty() || it == ".." || it == "." }) { "归档路径无效：$path" }
        return path
    }

    private fun copyLimited(input: InputStream, output: OutputStream, limit: Long) {
        val buf = ByteArray(65536)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read < 0) return
            total += read
            require(total <= limit) { "归档条目超出长度限制" }
            output.write(buf, 0, read)
        }
    }

    fun inspectBundleArchive(file: File): BundleInspection {
        val format = file.extension.lowercase()
        require(file.isFile && format in setOf("apk", "apks", "xapk", "apkm")) { "安装包格式无效" }
        if (format == "apk") return BundleInspection(format, listOf(file.name), emptyList(), null, null, null, null)
        return ZipFile(file).use { inspectZip(it, format) }
    }

    private fun inspectZip(zip: ZipFile, format: String): BundleInspection {
        require(zip.size() <= 16384) { "归档条目过多" }
        val names = linkedSetOf<String>()
        for (entry in zip.entries()) {
            checkedPath(entry.name.removeSuffix("/"))
            if (!entry.isDirectory) require(names.add(entry.name)) { "归档条目重复" }
        }
        val apks = names.filter { it.endsWith(".apk", true) }
        require(apks.isNotEmpty()) { "归档缺少 APK" }
        val metadata = (zip.getEntry("manifest.json") ?: zip.getEntry("info.json"))?.let { entry ->
            require(entry.size in 0..MAX_MANIFEST) { "清单过大" }
            val bytes = java.io.ByteArrayOutputStream()
            zip.getInputStream(entry).use { copyLimited(it, bytes, MAX_MANIFEST) }
            JSONObject(bytes.toString("UTF-8"))
        } ?: JSONObject()
        val obbs = linkedMapOf<String, String>()
        for (name in names) if (name.startsWith("Android/obb/") && name.endsWith(".obb", true)) obbs[name] = obbPath(name)
        metadata.optJSONArray("expansions")?.let { items ->
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val name = checkedPath(item.getString("file"))
                require(name in names && name.endsWith(".obb", true)) { "缺少 OBB 条目" }
                obbs[name] = obbPath(item.getString("install_path"))
            }
        }
        require(obbs.values.toSet().size == obbs.size) { "OBB 目标重复" }
        fun field(name: String) = metadata.optString(name).takeUnless { metadata.isNull(name) || it.isBlank() }
        return BundleInspection(format, apks, obbs.toList(), field("package_name"), field("version_name"),
            field("version_code")?.toLongOrNull(), field("name") ?: field("app_name") ?: field("label"))
    }

    private fun obbPath(path: String): String {
        val parts = checkedPath(path).split('/')
        require(parts.size == 4 && parts[0] == "Android" && parts[1] == "obb" &&
            packageId.matches(parts[2]) && parts[3].endsWith(".obb", true)) { "OBB 目标路径无效" }
        return path
    }

    fun evaluatePrecheck(
        packageName: String?, candidateVersionCode: Long?, candidateSha256: String?, minSdk: Int, deviceSdk: Int,
        installedVersionCode: Long? = null, installedSha256: String? = null, label: String? = null,
        candidateVersionName: String? = null, installedVersionName: String? = null,
        splitCount: Int = 0, obbCount: Int = 0, signingLineageMatches: Boolean = false,
    ): ApkInstallPrecheck {
        val (status, message) = when {
            packageName.isNullOrBlank() || candidateVersionCode == null -> ApkInstallCheckStatus.PARSE_ERROR to "无法解析安装包"
            minSdk > deviceSdk -> ApkInstallCheckStatus.SDK_INCOMPATIBLE to "需要 Android API $minSdk，当前为 $deviceSdk"
            candidateSha256.isNullOrBlank() -> ApkInstallCheckStatus.UNSIGNED to "无法验证安装包签名"
            installedVersionCode != null && installedSha256.isNullOrBlank() -> ApkInstallCheckStatus.PARSE_ERROR to "无法读取已安装应用签名"
            installedSha256 != null && !signingLineageMatches && !candidateSha256.equals(installedSha256, true) ->
                ApkInstallCheckStatus.SIGNATURE_MISMATCH to "与已安装应用签名不符"
            installedVersionCode != null && candidateVersionCode < installedVersionCode -> ApkInstallCheckStatus.DOWNGRADE to "候选版本低于已安装版本"
            else -> ApkInstallCheckStatus.OK to "安装前校验通过"
        }
        return ApkInstallPrecheck(status, packageName, label, candidateVersionName, candidateVersionCode,
            installedVersionName, installedVersionCode, candidateSha256, installedSha256, splitCount, obbCount, message)
    }

    private data class Staged(val directory: File, val apks: List<File>, val inspection: BundleInspection, val obbs: List<Pair<File, String>>)

    private fun stage(file: File, dir: File, includeObbs: Boolean): Staged {
        val apkDir = File(dir, "apks").apply { check(mkdir()) }
        if (file.extension.equals("apk", true)) {
            val inspection = inspectBundleArchive(file)
            return Staged(apkDir, listOf(file.copyTo(File(apkDir, "base.apk"))), inspection, emptyList())
        }
        val format = file.extension.lowercase()
        require(format in setOf("apks", "xapk", "apkm")) { "未知安装包格式" }
        return ZipFile(file).use { zip ->
            val inspection = inspectZip(zip, format)
            var remaining = MAX_PAYLOAD
            fun extract(name: String, target: File): File {
                val entry = zip.getEntry(name)
                require(entry.size in 1..remaining) { "安装包条目长度无效" }
                remaining -= entry.size
                zip.getInputStream(entry).use { input ->
                    target.outputStream().use { copyLimited(input, it, entry.size) }
                }
                require(target.length() == entry.size) { "归档条目不完整" }
                return target
            }
            val apks = inspection.apkEntryNames.mapIndexed { i, name -> extract(name, File(apkDir, "part-$i.apk")) }
            val obbs = if (includeObbs) inspection.obbEntries.mapIndexed { i, (name, dest) ->
                extract(name, File(dir, "obb-$i")) to dest
            } else emptyList()
            Staged(apkDir, apks, inspection, obbs)
        }
    }

    private inline fun <T> withStage(context: Context, file: File, includeObbs: Boolean, block: (Staged) -> T): T {
        val exports = File(context.cacheDir, "exports")
        check(exports.isDirectory || exports.mkdirs())
        val dir = Files.createTempDirectory(exports.toPath(), "install-").toFile()
        try {
            return block(stage(file, dir, includeObbs))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Suppress("DEPRECATION")
    private fun precheck(context: Context, staged: Staged): ApkInstallPrecheck {
        val pm = context.packageManager
        val path = (staged.apks.singleOrNull() ?: staged.directory).path
        // Android's cluster parser verifies the package, version and signing certificates of every split.
        val candidate = pm.getPackageArchiveInfo(path, SIGNING) ?: pm.getPackageArchiveInfo(path, 0)
            ?: error("APK 或拆分包组合无效")
        val pkg = candidate.packageName
        require(packageId.matches(pkg) && staged.inspection.obbEntries.all { it.second.split('/')[2] == pkg }) {
            "OBB 目标与 APK 包名不符"
        }
        val current = try { pm.getPackageInfo(pkg, SIGNING) } catch (_: PackageManager.NameNotFoundException) { null }
        val installedSha = current?.let(::fingerprints)
        val rotated = installedSha != null && candidate.signingInfo?.signingCertificateHistory.orEmpty()
            .any { digest(it.toByteArray()) == installedSha }
        val app = requireNotNull(candidate.applicationInfo)
        if (staged.apks.size == 1) {
            app.sourceDir = path
            app.publicSourceDir = path
        }
        return evaluatePrecheck(pkg, candidate.longVersionCode, fingerprints(candidate), app.minSdkVersion, Build.VERSION.SDK_INT,
            current?.longVersionCode, installedSha, runCatching { app.loadLabel(pm).toString() }.getOrDefault(pkg),
            candidate.versionName, current?.versionName, staged.apks.size - 1, staged.inspection.obbEntries.size, rotated)
    }

    fun precheckPackageFile(context: Context, file: File): ApkInstallPrecheck = try {
        withStage(context, file, false) { precheck(context, it) }
    } catch (e: Exception) {
        evaluatePrecheck(null, null, null, 0, 0).copy(message = e.localizedMessage ?: "无法解析安装包")
    }


    suspend fun installPackageFile(
        app: GaliaisApplication, file: File, preferredBackend: ApkInstallBackend = ApkInstallBackend.AUTO,
        uninstallFirstOnConflict: Boolean = false, allowDowngrade: Boolean = false,
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            Result.success(installLock.withLock {
                withStage(app, file, true) { staged ->
                    val check = precheck(app, staged)
                    val remove = check.status == ApkInstallCheckStatus.SIGNATURE_MISMATCH && uninstallFirstOnConflict
                    require(check.status == ApkInstallCheckStatus.OK || remove ||
                        check.status == ApkInstallCheckStatus.DOWNGRADE && allowDowngrade) { check.message }
                    val pkg = requireNotNull(check.packageName)
                    require(!remove || pkg != app.packageName) { "无法通过卸载宿主解决自身签名冲突" }
                    val backend = installStaged(app, staged, pkg, preferredBackend, remove, allowDowngrade)
                    val obbResult = copyObbs(app, staged)
                    "$pkg 已通过 $backend 安装$obbResult"
                }
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun copyObbs(context: Context, staged: Staged): String {
        if (staged.obbs.isEmpty()) return ""
        val root = context.obbDir.parentFile ?: return "；未找到 OBB 存储目录"
        val failed = staged.obbs.mapNotNull { (source, relative) ->
            val target = File(root, relative.removePrefix("Android/obb/"))
            try {
                require(target.canonicalFile == File(root.canonicalFile, relative.removePrefix("Android/obb/")))
                atomicWrite(target) { out -> source.inputStream().use { it.copyTo(out) } }
                null
            } catch (_: Exception) { target.name }
        }
        return if (failed.isEmpty()) "；已复制全部 OBB" else "；无法写入 OBB：" + failed.joinToString()
    }

    private suspend fun installStaged(
        app: GaliaisApplication, staged: Staged, pkg: String, preferred: ApkInstallBackend, remove: Boolean, downgrade: Boolean,
    ): String {
        val dhizuku = DhizukuBridge.queryStatus(app)
        val status = app.mobileUse.refreshStatus()
        val chain = if (preferred == ApkInstallBackend.AUTO) buildList {
            if (status.shizukuGranted && status.shizukuAlive) add(ApkInstallBackend.SHIZUKU)
            if (status.rootAvailable) add(ApkInstallBackend.ROOT)
            add(ApkInstallBackend.SYSTEM)
        } else listOf(preferred)
        var needsRemoval = remove
        for (backend in chain) {
            val uninstalled = { needsRemoval = false }
            if (backend == ApkInstallBackend.SYSTEM || backend == ApkInstallBackend.DHIZUKU) {
                if (backend == ApkInstallBackend.DHIZUKU) check(dhizuku.granted) { dhizuku.summary }
                systemInstall(app, staged, pkg, needsRemoval)
                return ApkInstallBackend.SYSTEM.label + if (dhizuku.installed) " · " + dhizuku.summary else ""
            }
            try {
                shellInstall(app, backend, staged, pkg, needsRemoval, downgrade, uninstalled)
                return backend.label + if (dhizuku.installed) " · " + dhizuku.summary else ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: UncertainOutcome) {
                throw e
            } catch (e: Exception) {
                if (preferred != ApkInstallBackend.AUTO) throw e
            }
        }
        error("没有可用的安装后端")
    }

    private class UncertainOutcome(message: String, cause: Exception) : Exception(message, cause)

    private suspend fun shellInstall(
        app: GaliaisApplication, backend: ApkInstallBackend, staged: Staged, pkg: String, remove: Boolean,
        downgrade: Boolean, uninstalled: () -> Unit,
    ) {
        val engine = app.mobileUse
        suspend fun command(cmd: String): String {
            val out = when (backend) {
                ApkInstallBackend.SHIZUKU -> {
                    val status = engine.status.value
                    check(status.enabled && !status.emergencyStopped) { "手机操控已停用" }
                    engine.shizuku.exec(cmd, 120)
                }
                else -> {
                    check(engine.refreshStatus().rootAvailable) { "Root 不可用" }
                    checkNotNull(engine.runDebugPrivilegedCommand(cmd, 120, mutating = true)) { "Root 不可用" }
                }
            }
            check(out.exitCode == 0 && out.stdout.lineSequence().any { it.startsWith("Success") }) {
                out.stdout.trim().take(1024).ifEmpty { "安装命令执行失败" }
            }
            return out.stdout
        }
        val user = Process.myUid() / 100000
        val flags = if (downgrade) "-r -d" else "-r"
        val created = command("pm install-create --user $user $flags")
        val id = Regex("""\[(\d+)]""").find(created)?.groupValues?.get(1)?.toIntOrNull() ?: error("无法读取安装会话编号")
        var committed = false
        try {
            for ((index, apk) in staged.apks.withIndex()) {
                val write = "pm install-write -S " + apk.length() + " $id part-$index.apk -"
                if (backend == ApkInstallBackend.SHIZUKU) withShellReadGrant(app, apk) { uri ->
                    command("content read --user $user --uri '$uri' | $write")
                } else command("$write < '" + apk.path.replace("'", "'\\''") + "'")
            }
            if (remove) {
                command("pm uninstall --user $user $pkg")
                uninstalled()
            }
            try {
                command("pm install-commit $id")
                committed = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A disconnected shell may already have delivered commit. Do not install twice.
                throw UncertainOutcome("安装会话 $id 提交失败：" + e.message, e)
            }
        } finally {
            if (!committed) withContext(NonCancellable) { runCatching { command("pm install-abandon $id") } }
        }
    }

    private suspend fun withShellReadGrant(app: Context, file: File, write: suspend (Uri) -> Unit) {
        // Matches the existing FileProvider cache-path named "exports".
        val relative = file.relativeTo(File(app.cacheDir, "exports")).invariantSeparatorsPath
        val uri = Uri.Builder().scheme("content").authority(app.packageName + ".fileprovider")
            .appendEncodedPath("exports/" + Uri.encode(relative, "/")).build()
        app.grantUriPermission("com.android.shell", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { write(uri) } finally { app.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    private suspend fun systemInstall(context: Context, staged: Staged, pkg: String, remove: Boolean) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            setSize(staged.apks.sumOf { it.length() })
        }
        val id = installer.createSession(params)
        var complete = false
        try {
            installer.openSession(id).use { session ->
                for ((index, file) in staged.apks.withIndex()) {
                    session.openWrite("part-$index.apk", 0, file.length()).use { out ->
                        file.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                }
                if (remove) installerResult(context) { installer.uninstall(pkg, it) }
                installerResult(context) { session.commit(it) }
                complete = true
            }
        } finally {
            if (!complete) runCatching { installer.abandonSession(id) }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun installerResult(context: Context, submit: (android.content.IntentSender) -> Unit) {
        val result = CompletableDeferred<Unit>()
        val action = context.packageName + ".INSTALL_RESULT." + UUID.randomUUID()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                try {
                    when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                        PackageInstaller.STATUS_SUCCESS -> result.complete(Unit)
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            val confirm = checkNotNull(intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)) { "缺少系统确认界面" }
                            ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                        else -> error(intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "系统安装请求失败")
                    }
                } catch (e: Exception) {
                    result.completeExceptionally(e)
                }
            }
        }
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val callback = PendingIntent.getBroadcast(context, 0, Intent(action).setPackage(context.packageName), mutable)
        try {
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(receiver, IntentFilter(action))
            try {
                submit(callback.intentSender)
                check(withTimeoutOrNull(600_000L) { result.await(); true } == true) { "等待系统安装结果超时" }
            } finally {
                context.unregisterReceiver(receiver)
            }
        } finally {
            callback.cancel()
        }
    }
}
