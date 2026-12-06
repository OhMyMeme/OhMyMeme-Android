package com.ohmymeme.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.ByteArrayOutputStream

/**
 * 缩略图：命名统一为 `thumbnails/{sha256}.webp`（对齐桌面端），内容哈希使本地/云端共用同一文件；
 * 历史版本生成的 `{id}_{size}.png` 不再复用（旧实现强制 150×150 拉伸，已失真），启动时由 [migrateLegacy] 清理。
 */
object Thumbnailer {

    private const val TAG = "OhMyMeme/Thumbnailer"
    const val DEFAULT_SIZE = 150
    const val DEFAULT_QUALITY = 85
    const val MIN_QUALITY = 40
    const val MAX_QUALITY = 100

    private val SHA256 = Regex("^[0-9a-f]{64}$")
    private val LEGACY_THUMB = Regex("^\\d+_\\d+\\.png$")
    private val TEMP_FILE = Regex("\\.tmp$")

    private const val MISS_TTL_MS = 60_000L
    private const val SOURCE_CACHE_ENTRIES = 1000
    private const val MISS_CACHE_ENTRIES = 1024
    private const val LOCK_STRIPES = 32

    /** 同一缩略图键的读写串行化；固定条带避免按 meme 数量无限增长 */
    private val lockStripes = Array(LOCK_STRIPES) { Any() }

    private fun lockFor(key: String): Any =
        lockStripes[(key.hashCode() and 0x7fffffff) % LOCK_STRIPES]

    private data class CachedSource(val root: String, val file: StorFile)
    private val sourceCache by lazy { LruCache<String, CachedSource>(SOURCE_CACHE_ENTRIES) }
    private val missingUntil by lazy { LruCache<String, Long>(MISS_CACHE_ENTRIES) }

    /** 删除发生时递增，正在生成的任务据此放弃落盘，避免删除后又被写回 */
    @Volatile
    private var deleteEpoch = 0L
    private val commitLock = Any()

    /** 缩略图键：有内容哈希用哈希（与桌面端/云端一致），否则退回稳定 id */
    fun thumbKey(meme: Meme): String {
        val hash = meme.fileHash
        return if (SHA256.matches(hash)) hash else "id_${meme.id}"
    }

    fun thumbFileName(meme: Meme): String = "${thumbKey(meme)}.webp"

    fun isLegacyThumbName(name: String): Boolean = LEGACY_THUMB.matches(name)

    fun clampQuality(value: Int): Int = value.coerceIn(MIN_QUALITY, MAX_QUALITY)

    private fun qualityOf(context: Context): Int =
        clampQuality(ConfigStore.getInt(context, "thumbnail_quality", DEFAULT_QUALITY))

    fun getThumbBitmap(context: Context, meme: Meme, size: Int = DEFAULT_SIZE): Bitmap? {
        val dir = StoragePaths.thumbnailDir(context)
        val name = thumbFileName(meme)
        val key = thumbKey(meme)
        synchronized(lockFor(key)) {
            decodeExisting(dir, name)?.let { return it }
            val epoch = deleteEpoch
            val source = findMemeFile(context, meme.filename) ?: return null
            val bitmap = decodeFit(source, size) ?: return null
            val bytes = encodeWebp(bitmap, qualityOf(context))
            if (bytes != null) {
                synchronized(commitLock) {
                    if (epoch == deleteEpoch) {
                        try {
                            dir.createFile(name, "image/webp").writeBytesAtomic(bytes)
                        } catch (e: Exception) {
                            android.util.Log.w(TAG, "write thumb failed for ${meme.filename}: $e")
                        }
                    }
                }
            }
            android.util.Log.d(TAG, "generated thumb for ${meme.filename}")
            return bitmap
        }
    }

    private fun decodeExisting(dir: StorFile, name: String): Bitmap? {
        val thumb = dir.child(name)
        if (!thumb.exists) return null
        val bitmap = decodeStorFile(thumb)
        if (bitmap == null) thumb.delete()
        return bitmap
    }

    /** 缩略图字节：已有文件校验后读回，缺失或损坏则重新生成（供云端补传复用，避免重解原图） */
    fun thumbBytes(context: Context, meme: Meme): ByteArray? {
        val dir = StoragePaths.thumbnailDir(context)
        val name = thumbFileName(meme)
        val key = thumbKey(meme)
        synchronized(lockFor(key)) {
            val existing = dir.child(name)
            if (existing.exists) {
                try {
                    val bytes = existing.readBytes()
                    if (isValidImage(bytes)) return bytes
                    existing.delete()
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "read thumb failed for ${meme.filename}: $e")
                }
            }
            val bitmap = getThumbBitmap(context, meme) ?: return null
            val bytes = encodeWebp(bitmap, qualityOf(context))
            bitmap.recycle()
            return bytes
        }
    }

    /** 删除某表情的缩略图（新命名 + 历史 {id}_*.png），返回删除数量 */
    fun deleteThumbs(context: Context, meme: Meme): Int = deleteThumbs(context, listOf(meme), emptySet())

    /**
     * 批量删除缩略图：只遍历一次目录；同哈希仍被其他行引用时保留哈希文件，
     * 避免删除一行后另一行（同内容的别名）失去缩略图。
     */
    fun deleteThumbs(
        context: Context,
        memes: Collection<Meme>,
        keepHashes: Set<String> = emptySet()
    ): Int {
        if (memes.isEmpty()) return 0
        synchronized(commitLock) { deleteEpoch++ }
        val dir = StoragePaths.thumbnailDir(context)
        val ids = memes.mapTo(HashSet()) { it.id }
        val names = memes.mapTo(HashSet()) { thumbFileName(it) }
        val keepNames = HashSet<String>()
        keepHashes.forEach { if (SHA256.matches(it)) keepNames.add("$it.webp") }
        try {
            val db = MemeDb.get(context)
            memes.map { it.fileHash }.filter { SHA256.matches(it) }.distinct().forEach { hash ->
                if (db.hashReferencedOutside(hash, ids)) keepNames.add("$hash.webp")
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "check shared thumb refs failed: $e")
        }
        val legacyPrefixes = memes.map { "${it.id}_" }
        var removed = 0
        try {
            dir.listFiles().forEach { f ->
                if (f.isDirectory) return@forEach
                val isTarget = (f.name in names && f.name !in keepNames) ||
                    (f.name.endsWith(".png") && legacyPrefixes.any { f.name.startsWith(it) })
                if (!isTarget) return@forEach
                // 与生成端使用同一键锁：删除期间不会再有写入把文件补回来
                val key = f.name.removeSuffix(".webp")
                synchronized(lockFor(key)) {
                    if (f.delete()) removed++
                }
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "delete thumbs failed: $e")
        }
        return removed
    }

    data class ResetResult(val removed: Int, val failed: Int)

    /**
     * 按新质量重建：删除全部缩略图与缓存（含云端预取的本地副本），
     * 保留 `.nomedia` 标记；由调用方随后触发预热或云端预取。
     */
    fun resetAll(context: Context): ResetResult {
        synchronized(commitLock) { deleteEpoch++ }
        var removed = 0
        var failed = 0
        try {
            StoragePaths.thumbnailDir(context).listFiles().forEach { f ->
                if (f.isDirectory) return@forEach
                if (f.name == ".nomedia") return@forEach
                // K.webp.tmp 与 K.webp 都映射到生成端键 K
                val key = f.name.removeSuffix(".tmp").substringBeforeLast('.')
                // 与生成端共用键锁：等待在途写入结束后再删除，避免旧质量文件落盘
                synchronized(lockFor(key)) {
                    when {
                        !f.exists -> Unit
                        f.delete() -> removed++
                        else -> failed++
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "reset thumbs failed: $e")
            failed++
        }
        clearCaches()
        if (failed > 0) {
            android.util.Log.w(TAG, "reset thumbs incomplete: removed=$removed failed=$failed")
        }
        return ResetResult(removed, failed)
    }

    /** 启动迁移：清除旧命名 PNG 与中断残留的临时文件，幂等 */
    fun migrateLegacy(context: Context): Int {
        var removed = 0
        try {
            StoragePaths.thumbnailDir(context).listFiles().forEach { f ->
                if (f.isDirectory) return@forEach
                if (isLegacyThumbName(f.name) || TEMP_FILE.containsMatchIn(f.name)) {
                    if (f.delete()) removed++
                }
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "migrate legacy thumbs failed: $e")
        }
        if (removed > 0) android.util.Log.d(TAG, "migrate legacy thumbs removed=$removed")
        return removed
    }

    fun findMemeFile(context: Context, filename: String): StorFile? {
        val cacheDir = StoragePaths.cacheDir(context)
        val rootKey = cacheDir.toString()
        val direct = cacheDir.child(filename)
        if (direct.exists) {
            sourceCache.put(filename, CachedSource(rootKey, direct))
            return direct
        }
        sourceCache.get(filename)?.let { cached ->
            if (cached.root == rootKey && cached.file.exists) return cached.file
            sourceCache.remove(filename)
        }
        val missKey = "$rootKey|$filename"
        val until = missingUntil.get(missKey)
        if (until != null && System.currentTimeMillis() < until) return null
        missingUntil.remove(missKey)
        val hit = cacheDir.listFilesRecursive().firstOrNull { !it.isDirectory && it.name == filename }
        if (hit != null) {
            sourceCache.put(filename, CachedSource(rootKey, hit))
        } else {
            missingUntil.put(missKey, System.currentTimeMillis() + MISS_TTL_MS)
        }
        return hit
    }

    /** 导入/扫描/恢复后调用：新文件可能命中此前的缺失缓存 */
    fun clearMissing() {
        missingUntil.evictAll()
    }

    fun clearCaches() {
        sourceCache.evictAll()
        missingUntil.evictAll()
    }

    fun cloudThumbFile(context: Context, sha256: String): StorFile? {
        if (sha256.isEmpty()) return null
        val thumb = StoragePaths.thumbnailDir(context).child("$sha256.webp")
        return if (thumb.exists) thumb else null
    }

    fun cloudThumbBitmap(context: Context, sha256: String): Bitmap? {
        if (sha256.isEmpty()) return null
        synchronized(lockFor("cloud:$sha256")) {
            val thumb = cloudThumbFile(context, sha256) ?: return null
            return decodeStorFile(thumb)
        }
    }

    /** 云端缩略图落盘：下载端与读取端共用同一键锁，避免读到写了一半的文件 */
    fun putCloudThumb(context: Context, sha256: String, bytes: ByteArray) {
        if (!SHA256.matches(sha256) || bytes.isEmpty()) return
        synchronized(lockFor("cloud:$sha256")) {
            StoragePaths.thumbnailDir(context)
                .createFile("$sha256.webp", "image/webp")
                .writeBytesAtomic(bytes)
        }
    }

    /** 原图是否动图：GIF 直接按扩展名判定，WebP 读文件头（需真实/SAF 读取一次） */
    fun isAnimated(context: Context, meme: Meme): Boolean {
        val lower = meme.filename.lowercase()
        if (meme.mimeType.endsWith("gif") || lower.endsWith(".gif")) return true
        if (!lower.endsWith(".webp")) return false
        val file = findMemeFile(context, meme.filename) ?: return false
        return try {
            FileUtils.isAnimatedFile(file)
        } catch (e: Exception) {
            false
        }
    }

    private fun isValidImage(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        return try {
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            bitmap?.recycle()
            bitmap != null
        } catch (e: Exception) {
            false
        }
    }

    private fun encodeWebp(bitmap: Bitmap, quality: Int): ByteArray? {
        return try {
            val out = ByteArrayOutputStream()
            @Suppress("DEPRECATION")
            val format = if (android.os.Build.VERSION.SDK_INT >= 30) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                Bitmap.CompressFormat.WEBP
            }
            if (!bitmap.compress(format, quality, out)) return null
            out.toByteArray()
        } catch (e: Exception) {
            android.util.Log.w(TAG, "encode webp failed: $e")
            null
        }
    }

    private fun decodeStorFile(stor: StorFile): Bitmap? {
        return try {
            stor.openInputStream().use { BitmapFactory.decodeStream(it, null, null) }
        } catch (e: Exception) {
            null
        }
    }

    /** 等比缩放到最长边 ≤ maxSide，不放大；与桌面端 `img.thumbnail((size, size))` 语义一致 */
    private fun decodeFit(stor: StorFile, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options()
        bounds.inJustDecodeBounds = true
        stor.openInputStream().use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxSide * 2 || bounds.outHeight / sample > maxSide * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options()
        opts.inSampleSize = sample
        val src = stor.openInputStream().use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val longest = maxOf(src.width, src.height)
        if (longest <= maxSide) return src
        val scale = maxSide.toFloat() / longest
        val w = maxOf(1, Math.round(src.width * scale))
        val h = maxOf(1, Math.round(src.height * scale))
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        if (scaled !== src) src.recycle()
        return scaled
    }
}
