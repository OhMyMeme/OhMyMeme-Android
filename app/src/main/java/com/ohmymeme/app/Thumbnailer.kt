package com.ohmymeme.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * 缩略图：命名统一为 `thumbnails/{sha256}.webp`（对齐桌面端），内容哈希使本地/云端共用同一文件；
 * 历史版本生成的 `{id}_{size}.png` 不再读取，启动时由 [migrateLegacy] 清理并按需重建。
 */
object Thumbnailer {

    private const val TAG = "OhMyMeme/Thumbnailer"
    const val DEFAULT_SIZE = 150

    private val SHA256 = Regex("^[0-9a-f]{64}$")
    private val LEGACY_THUMB = Regex("^\\d+_\\d+\\.png$")
    private val TEMP_FILE = Regex("\\.tmp$")

    /** 同一缩略图键的生成串行化，避免并发解码同一原图重复写盘 */
    private val locks = ConcurrentHashMap<String, Any>()

    private data class CachedSource(val root: String, val file: StorFile)
    private val sourceCache = ConcurrentHashMap<String, CachedSource>()
    /** 未命中的短时缓存：避免文件缺失时每次绑定都递归遍历整棵缓存目录 */
    private val missingUntil = ConcurrentHashMap<String, Long>()
    private const val MISS_TTL_MS = 60_000L

    /** 缩略图键：有内容哈希用哈希（与桌面端/云端一致），否则退回稳定 id */
    fun thumbKey(meme: Meme): String {
        val hash = meme.fileHash
        return if (SHA256.matches(hash)) hash else "id_${meme.id}"
    }

    fun thumbFileName(meme: Meme): String = "${thumbKey(meme)}.webp"

    fun isLegacyThumbName(name: String): Boolean = LEGACY_THUMB.matches(name)

    fun getThumbBitmap(context: Context, meme: Meme, size: Int = DEFAULT_SIZE): Bitmap? {
        val dir = StoragePaths.thumbnailDir(context)
        val name = thumbFileName(meme)
        decodeExisting(dir, name)?.let { return it }
        val lock = locks.getOrPut(thumbKey(meme)) { Any() }
        synchronized(lock) {
            // 取锁后再查一次：并发的同键请求可能已经生成
            decodeExisting(dir, name)?.let { return it }
            val source = findMemeFile(context, meme.filename) ?: return null
            val bitmap = decodeFit(source, size) ?: return null
            val bytes = encodeWebp(bitmap)
            if (bytes != null) {
                try {
                    dir.createFile(name, "image/webp").writeBytesAtomic(bytes)
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "write thumb failed for ${meme.filename}: $e")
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

    /** 缩略图字节：已有文件直接读，缺失则生成后读回（供云端补传复用，避免重复解码原图） */
    fun thumbBytes(context: Context, meme: Meme): ByteArray? {
        val dir = StoragePaths.thumbnailDir(context)
        val name = thumbFileName(meme)
        val existing = dir.child(name)
        if (existing.exists) {
            try {
                return existing.readBytes()
            } catch (e: Exception) {
                android.util.Log.w(TAG, "read thumb failed for ${meme.filename}: $e")
            }
        }
        val bitmap = getThumbBitmap(context, meme) ?: return null
        val bytes = encodeWebp(bitmap)
        bitmap.recycle()
        return bytes
    }

    /** 删除某表情的缩略图（新命名 + 历史 {id}_*.png），返回删除数量 */
    fun deleteThumbs(context: Context, meme: Meme): Int = deleteThumbs(context, listOf(meme))

    /** 批量删除缩略图：只遍历一次目录，避免批量删除时按张重复列目录 */
    fun deleteThumbs(context: Context, memes: Collection<Meme>): Int {
        if (memes.isEmpty()) return 0
        var removed = 0
        val names = memes.mapTo(HashSet()) { thumbFileName(it) }
        val legacyPrefixes = memes.map { "${it.id}_" }
        StoragePaths.thumbnailDir(context).listFiles().forEach { f ->
            if (f.isDirectory) return@forEach
            val isTarget = f.name in names ||
                (f.name.endsWith(".png") && legacyPrefixes.any { f.name.startsWith(it) })
            if (isTarget && f.delete()) removed++
        }
        return removed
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
            sourceCache[filename] = CachedSource(rootKey, direct)
            return direct
        }
        sourceCache[filename]?.let { cached ->
            if (cached.root == rootKey && cached.file.exists) return cached.file
            sourceCache.remove(filename)
        }
        val missKey = "$rootKey|$filename"
        val until = missingUntil[missKey]
        if (until != null && System.currentTimeMillis() < until) return null
        val hit = cacheDir.listFilesRecursive().firstOrNull { !it.isDirectory && it.name == filename }
        if (hit != null) {
            sourceCache[filename] = CachedSource(rootKey, hit)
            missingUntil.remove(missKey)
        } else {
            missingUntil[missKey] = System.currentTimeMillis() + MISS_TTL_MS
        }
        return hit
    }

    /** 导入/扫描后调用：新文件可能命中此前的缺失缓存 */
    fun clearMissing() {
        missingUntil.clear()
    }

    fun clearCaches() {
        sourceCache.clear()
        missingUntil.clear()
        locks.clear()
    }

    fun cloudThumbFile(context: Context, sha256: String): StorFile? {
        if (sha256.isEmpty()) return null
        val thumb = StoragePaths.thumbnailDir(context).child("$sha256.webp")
        return if (thumb.exists) thumb else null
    }

    fun cloudThumbBitmap(context: Context, sha256: String): Bitmap? {
        val thumb = cloudThumbFile(context, sha256) ?: return null
        return decodeStorFile(thumb)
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

    private fun encodeWebp(bitmap: Bitmap): ByteArray? {
        return try {
            val out = ByteArrayOutputStream()
            @Suppress("DEPRECATION")
            val format = if (android.os.Build.VERSION.SDK_INT >= 30) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                Bitmap.CompressFormat.WEBP
            }
            if (!bitmap.compress(format, 85, out)) return null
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
