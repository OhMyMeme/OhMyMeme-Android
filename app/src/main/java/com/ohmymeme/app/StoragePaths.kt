package com.ohmymeme.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object StoragePaths {

    private const val TAG = "OhMyMeme/StoragePaths"
    private const val PREFS = "ohmymeme_prefs"
    private const val KEY_DATA_DIR = "data_dir"
    private const val KEY_DATA_TREE = "data_tree"
    private const val KEY_SETUP_DONE = "setup_done"
    /** 只有系统外部存储提供方的文档 ID 能映射为真实路径 */
    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    private val IMAGE_EXTENSIONS = setOf("bmp", "gif", "heic", "heif", "jpeg", "jpg", "png", "webp")
    private val galleryLock = Any()

    @Volatile
    private var dataDirLoaded = false
    @Volatile
    private var dataDirCache: File? = null
    @Volatile
    private var treeLoaded = false
    @Volatile
    private var treeCache: Uri? = null
    private val dirCache = ConcurrentHashMap<String, StorFile>()
    @Volatile
    private var dirsVerifiedAt = 0L
    private const val DIR_VERIFY_INTERVAL_MS = 2_000L

    private fun invalidateDirCache() {
        dirCache.clear()
        dirsVerifiedAt = 0L
        Thumbnailer.clearCaches()
        ThumbLoader.clear()
    }

    fun isFirstRun(context: Context): Boolean {
        return !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SETUP_DONE, false)
    }

    fun markSetupDone(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SETUP_DONE, true).apply()
    }

    /** config 所在根目录：Android/data/com.ohmymeme.app/（应用专属数据根） */
    fun configRoot(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return base.parentFile ?: base
    }

    /**
     * localdata 真实路径目录：默认 Android/data/com.ohmymeme.app/files/，可被用户以真实路径自定义覆盖。
     * memes.db 与云端临时清单始终保存在此（SQLite 需要真实文件路径）；
     * SAF 模式下 cache/thumbnails 经 [dataRoot] 走 content URI，DB 仍在本目录。
     */
    fun dataDir(context: Context): File {
        val cached = dataDirCache
        if (dataDirLoaded && cached != null && cached.isDirectory) return cached
        synchronized(this) {
            val ready = dataDirCache
            if (dataDirLoaded && ready != null && ready.isDirectory) return ready
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val saved = prefs.getString(KEY_DATA_DIR, null)
            var result: File? = null
            if (saved != null && saved.isNotEmpty()) {
                val dir = File(saved)
                if (isUsableDataDir(dir)) {
                    result = dir
                } else {
                    android.util.Log.w(TAG, "saved dataDir not usable, resetting to default: $saved")
                    prefs.edit().remove(KEY_DATA_DIR).apply()
                }
            }
            val def = result ?: (context.getExternalFilesDir(null) ?: context.filesDir)
            def.mkdirs()
            dataDirCache = def
            dataDirLoaded = true
            return def
        }
    }

    /** 同步落盘（commit）后再更新缓存，供迁移在删除源数据前确认新路径已持久化 */
    @SuppressLint("ApplySharedPref", "UseKtx")
    fun setDataDir(context: Context, dir: File): Boolean {
        dir.mkdirs()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = prefs.getString(KEY_DATA_DIR, null)
        val saved = prefs.edit().putString(KEY_DATA_DIR, dir.absolutePath).commit()
        if (!saved) {
            // commit 失败时内存值已变为目标路径，写回旧值保持与 dataDirCache 一致
            if (previous == null) {
                prefs.edit().remove(KEY_DATA_DIR).commit()
            } else {
                prefs.edit().putString(KEY_DATA_DIR, previous).commit()
            }
            android.util.Log.w(TAG, "setDataDir commit failed: ${dir.absolutePath}")
            return false
        }
        synchronized(this) {
            dataDirCache = dir
            dataDirLoaded = true
            invalidateDirCache()
        }
        android.util.Log.d(TAG, "setDataDir ${dir.absolutePath}")
        return true
    }

    /** 用户选择的 SAF 树 URI（content://.../tree/...），cache/thumbnails 的存放位置 */
    fun dataTreeUri(context: Context): Uri? {
        if (treeLoaded) return treeCache
        synchronized(this) {
            if (treeLoaded) return treeCache
            val s = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_DATA_TREE, null)
            treeCache = if (s != null && s.isNotEmpty()) Uri.parse(s) else null
            treeLoaded = true
            return treeCache
        }
    }

    fun useSaf(context: Context): Boolean = dataTreeUri(context) != null

    fun setDataTree(context: Context, uri: Uri) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_DATA_TREE, uri.toString()).apply()
        synchronized(this) {
            treeCache = uri
            treeLoaded = true
            invalidateDirCache()
        }
        android.util.Log.d(TAG, "setDataTree $uri")
    }

    fun resetDataDir(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        dataTreeUri(context)?.let {
            try {
                context.contentResolver.releasePersistableUriPermission(
                    it,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (e: Exception) {
                // ignore
            }
        }
        prefs.edit().remove(KEY_DATA_DIR).remove(KEY_DATA_TREE).apply()
        synchronized(this) {
            dataDirCache = null
            dataDirLoaded = false
            treeCache = null
            treeLoaded = false
            invalidateDirCache()
        }
    }

    /**
     * 目录是否可被本应用以原始 File API 写入（mkdirs + 探针文件）。
     * 仅用于真实路径模式的历史兼容校验；用户经 SAF 选择的目录用 [persistDataTree] 校验。
     */
    fun isUsableDataDir(dir: File): Boolean {
        return try {
            if (!dir.isDirectory && !dir.mkdirs()) return false
            val probe = File(dir, ".ohmymeme_probe")
            probe.createNewFile()
            val ok = probe.isFile
            probe.delete()
            ok
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 取得所选 SAF 树的持久化读写权限并校验可写（创建/删除探针文件）。
     * 必须在用户选择后立即调用，否则重启后权限丢失。
     */
    fun persistDataTree(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            val root = StorFile.safRoot(context, uri)
            val probe = root.createFile(".ohmymeme_probe", "text/plain")
            val ok = probe.exists
            probe.delete()
            ok
        } catch (e: Exception) {
            android.util.Log.w(TAG, "persistDataTree failed: $e")
            false
        }
    }

    /**
     * 将 SAF 树 URI 解析为真实文件路径（用于展示与媒体重扫）；无法映射时返回 null。
     * 只信任系统外部存储提供方，并要求解析结果仍位于该卷内，
     * 避免提供方伪造带 `..` 的文档 ID 把路径解析到所选目录之外。
     */
    fun resolveTreeUriPath(context: Context, uri: Uri): File? {
        if (uri.authority != EXTERNAL_STORAGE_AUTHORITY) return null
        return try {
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val idx = docId.indexOf(':')
            val root = if (idx >= 0) docId.substring(0, idx) else docId
            val rel = if (idx >= 0) docId.substring(idx + 1) else ""
            val base = volumeRoot(context, root)?.canonicalFile ?: return null
            val target = (if (rel.isEmpty()) base else File(base, rel)).canonicalFile
            if (target != base && !target.path.startsWith(base.path + File.separator)) return null
            target
        } catch (e: Exception) {
            null
        }
    }

    /** 文档 ID 前缀（primary/home/卷 UUID）对应的真实卷根目录 */
    private fun volumeRoot(context: Context, docRoot: String): File? {
        return when (docRoot) {
            "primary" -> Environment.getExternalStorageDirectory()
            "home" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            else -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
                val manager = context.getSystemService(StorageManager::class.java) ?: return null
                try {
                    manager.storageVolumes
                        .firstOrNull { it.uuid?.equals(docRoot, true) == true }
                        ?.directory
                } catch (e: Exception) {
                    null
                }
            }
        }
    }

    /** 数据根：SAF 模式下为用户选择的树；否则为真实路径 localdata 目录。缓存使用 applicationContext 防泄漏 */
    fun dataRoot(context: Context): StorFile =
        dirCache["root"] ?: synchronized(this) {
            dirCache["root"] ?: run {
                val app = context.applicationContext
                val tree = dataTreeUri(context)
                val root = if (tree != null) {
                    StorFile.safRoot(app, tree)
                } else {
                    StorFile.real(app, dataDir(context))
                }
                dirCache["root"] = root
                root
            }
        }

    fun cacheDir(context: Context): StorFile =
        cachedDir(context, "cache") { root -> root.childOrCreateDir("cache") }

    fun thumbnailDir(context: Context): StorFile =
        cachedDir(context, "thumbnails") { root -> root.childOrCreateDir("thumbnails") }

    /**
     * 目录缓存：按间隔校验 SAF 文档是否仍存在（提供方可能移除目录），
     * 失效时重新解析/创建，避免一直复用陈旧句柄。
     */
    private fun cachedDir(context: Context, name: String, create: (StorFile) -> StorFile): StorFile {
        val cached = dirCache[name]
        if (cached != null) {
            val now = SystemClock.elapsedRealtime()
            if (now - dirsVerifiedAt < DIR_VERIFY_INTERVAL_MS) return cached
            if (cached.exists) {
                dirsVerifiedAt = now
                return cached
            }
            dirCache.remove(name)
        }
        synchronized(this) {
            val again = dirCache[name]
            if (again != null && again.exists) return again
            val created = create(dataRoot(context))
            dirCache[name] = created
            return created
        }
    }

    fun dbPath(context: Context): File {
        return File(dataDir(context), "memes.db")
    }

    /** 应用默认外部目录（Android/data/com.ohmymeme.app/files） */
    fun defaultExternalDir(context: Context): File =
        context.getExternalFilesDir(null) ?: context.filesDir

    /** 应用内部目录（/data/data/com.ohmymeme.app/files） */
    fun internalDir(context: Context): File = context.filesDir

    fun isInternalDataDir(context: Context): Boolean =
        !useSaf(context) && samePath(dataDir(context), internalDir(context))

    fun isExternalDataDir(context: Context): Boolean =
        !useSaf(context) && samePath(dataDir(context), defaultExternalDir(context))

    /** 自定义 SAF 目录下不支持内外存储互转（需先切回默认位置） */
    fun canMigrateInternalExternal(context: Context): Boolean = !useSaf(context)

    private fun samePath(a: File, b: File): Boolean = try {
        a.canonicalFile == b.canonicalFile
    } catch (e: Exception) {
        a.absolutePath == b.absolutePath
    }

    /** 设置页展示：SAF 树解析为真实路径（仅展示），解析失败显示 URI */
    fun describeDataLocation(context: Context): String {
        val tree = dataTreeUri(context)
        if (tree != null) {
            return resolveTreeUriPath(context, tree)?.absolutePath ?: tree.toString()
        }
        return dataDir(context).absolutePath
    }

    fun configFile(context: Context): File {
        val f = File(configRoot(context), "config.json")
        f.parentFile?.mkdirs()
        return f
    }

    /** 自定义存储目录中的图片是否从系统相册隐藏（Android 专有配置，默认开） */
    fun hideFromGallery(context: Context): Boolean {
        return ConfigStore.getBoolean(context, "hide_from_gallery", true)
    }

    /**
     * 按 [hideFromGallery] 维护 .nomedia：应用私有目录始终写入；自定义 SAF 目录在树根与
     * cache/、thumbnails/ 写入或删除标记，隐藏或恢复整棵所选目录。标记有实际变化（或
     * [forceRescan]）时重扫媒体库。返回标记操作是否全部成功，供设置页提示失败。
     * 云端同步以 DB 驱动，`.nomedia` 不在库中故不会上传。
     */
    fun applyGalleryVisibility(context: Context, forceRescan: Boolean = false): Boolean {
        for (marker in listOf(File(configRoot(context), ".nomedia"), File(dataDir(context), ".nomedia"))) {
            try {
                if (!marker.exists()) marker.createNewFile()
            } catch (e: Exception) {
                android.util.Log.w(TAG, "write ${marker.path} failed: $e")
            }
        }
        val tree = dataTreeUri(context) ?: return true
        val root = try {
            StorFile.safRoot(context, tree)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "open saf root failed: $e")
            return false
        }
        // 串行化：并发的保存/恢复/启动任务会读到不同开关值，交错改标记会留下与配置不符的状态
        synchronized(galleryLock) {
            val hide = hideFromGallery(context)
            var changed = false
            var failed = false
            val dirs = mutableListOf<Pair<String, StorFile>>()
            for (name in listOf("cache", "thumbnails")) {
                val dir = if (hide) root.childOrCreateDir(name) else root.child(name)
                if (!dir.exists || !dir.isDirectory) continue
                dirs.add(name to dir)
                when (if (hide) writeNomediaMarker(dir) else removeNomediaMarker(dir)) {
                    MarkerResult.CHANGED -> changed = true
                    MarkerResult.FAILED -> failed = true
                    MarkerResult.UNCHANGED -> Unit
                }
            }
            when (if (hide) writeNomediaMarker(root) else removeNomediaMarker(root)) {
                MarkerResult.CHANGED -> changed = true
                MarkerResult.FAILED -> failed = true
                MarkerResult.UNCHANGED -> Unit
            }
            if (changed || forceRescan) {
                // 隐藏时扫描目录让媒体库按 .nomedia 更新整棵子树；恢复可见时逐个文件重新编入
                if (hide) rescanDirs(context, tree) else rescanImages(context, tree, dirs)
            }
            return !failed
        }
    }

    private enum class MarkerResult { CHANGED, UNCHANGED, FAILED }

    private fun writeNomediaMarker(dir: StorFile): MarkerResult {
        return try {
            if (dir.child(".nomedia").exists) {
                MarkerResult.UNCHANGED
            } else {
                val created = dir.createFile(".nomedia", "application/octet-stream")
                when {
                    created.exists && created.name != ".nomedia" -> {
                        created.delete()
                        MarkerResult.FAILED
                    }

                    !created.exists -> {
                        created.writeBytes(ByteArray(0))
                        MarkerResult.CHANGED
                    }

                    else -> MarkerResult.CHANGED
                }
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "write .nomedia in $dir failed: $e")
            MarkerResult.FAILED
        }
    }

    private fun removeNomediaMarker(dir: StorFile): MarkerResult {
        return try {
            val marker = dir.child(".nomedia")
            when {
                !marker.exists -> MarkerResult.UNCHANGED
                marker.delete() -> MarkerResult.CHANGED
                else -> MarkerResult.FAILED
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "delete .nomedia in $dir failed: $e")
            MarkerResult.FAILED
        }
    }

    /** 隐藏后让媒体库按 .nomedia 重扫 cache/thumbnails 整棵子树 */
    private fun rescanDirs(context: Context, tree: Uri) {
        val base = resolveTreeUriPath(context, tree)?.canonicalFile ?: return
        val paths = listOf("cache", "thumbnails")
            .map { File(base, it) }
            .filter { it.isDirectory }
            .map { it.absolutePath }
        if (paths.isEmpty()) return
        try {
            MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "rescan media failed: $e")
        }
    }

    /** 恢复可见时逐个图片文件重新索引（目录扫描不保证递归，按文件传入最稳妥） */
    private fun rescanImages(context: Context, tree: Uri, dirs: List<Pair<String, StorFile>>) {
        val base = resolveTreeUriPath(context, tree)?.canonicalFile ?: return
        val prefix = base.path + File.separator
        val paths = mutableListOf<String>()
        for ((name, dir) in dirs) {
            for (file in dir.listFiles()) {
                if (file.isDirectory) continue
                if (file.name.substringAfterLast('.', "").lowercase() !in IMAGE_EXTENSIONS) continue
                val path = try {
                    File(File(base, name), file.name).canonicalFile
                } catch (e: Exception) {
                    continue
                }
                if (path.path.startsWith(prefix)) paths.add(path.path)
            }
        }
        if (paths.isEmpty()) return
        paths.chunked(200).forEach { chunk ->
            try {
                MediaScannerConnection.scanFile(context, chunk.toTypedArray(), null, null)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "rescan media failed: $e")
            }
        }
    }
}
