package com.ohmymeme.app

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 缩略图加载器：进程级单例，替代每个 adapter 自建单线程池。
 * - 内存 LruCache 按内容哈希缓存已解码 Bitmap，刷新/回滚不再读盘解码；
 * - 缩略图线程池 LIFO 取任务（最近绑定优先），动图整图解码走独立单线程；
 * - 回调回主线程，调用方用 `img.tag` 判定视图是否已被复用（取消过期结果）。
 */
object ThumbLoader {

    private const val TAG = "OhMyMeme/ThumbLoader"
    private const val THUMB_SIZE = 150
    private const val ANIM_SAMPLE_TARGET = 300
    private const val WARM_UP_MAX = 400
    private const val MAX_QUEUED_THUMBS = 128

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var cache: LruCache<String, Bitmap>? = null

    private val animatedFlags = LruCache<String, Boolean>(4096)

    private val thumbQueue = LinkedBlockingDeque<Runnable>()
    private val thumbPool = ThreadPoolExecutor(
        2, 2, 30L, TimeUnit.SECONDS, thumbQueue, daemonFactory("memethumb")
    ).apply { prestartAllCoreThreads() }

    private val animPool = ThreadPoolExecutor(
        1, 1, 30L, TimeUnit.SECONDS, LinkedBlockingDeque<Runnable>(), daemonFactory("memeanim")
    ).apply { prestartAllCoreThreads() }

    @Volatile
    private var warming = false
    private var warmAgain = false
    private val warmLock = Any()

    private fun daemonFactory(prefix: String): ThreadFactory {
        return ThreadFactory { r ->
            Thread(r, prefix).apply { isDaemon = true }
        }
    }

    private fun cacheOf(context: Context): LruCache<String, Bitmap> {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val bytes = (am.memoryClass * 1024L * 1024L / 8L).coerceIn(
                16L * 1024 * 1024, 64L * 1024 * 1024
            )
            val created = object : LruCache<String, Bitmap>(bytes.toInt()) {
                override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
            }
            cache = created
            return created
        }
    }

    fun cached(context: Context, meme: Meme): Bitmap? {
        val key = cacheKey(meme)
        return try {
            cacheOf(context).get(key)
        } catch (e: Exception) {
            null
        }
    }

    private fun cacheKey(meme: Meme): String = Thumbnailer.thumbKey(meme)

    /**
     * 加载本地表情缩略图，回调同时给出是否为动图（供角标与后续动画播放）。
     * [isCancelled] 在后台线程读取视图 tag，返回 true 时仍会生成并缓存，但不回调。
     */
    fun loadThumb(
        context: Context,
        meme: Meme,
        isCancelled: () -> Boolean,
        onReady: (Bitmap?, Boolean) -> Unit
    ) {
        val key = cacheKey(meme)
        val cached = cacheOf(context).get(key)
        if (cached != null) {
            val known = animatedFlags.get(key)
            main.post {
                if (isCancelled()) return@post
                onReady(cached, known ?: false)
                if (known == null) {
                    submitThumb {
                        val animated = Thumbnailer.isAnimated(context, meme)
                        animatedFlags.put(key, animated)
                        main.post {
                            if (!isCancelled()) onReady(cached, animated)
                        }
                    }
                }
            }
            return
        }
        submitThumb {
            if (isCancelled()) return@submitThumb
            val bitmap = try {
                Thumbnailer.getThumbBitmap(context, meme, THUMB_SIZE)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "thumb failed for ${meme.filename}: $e")
                null
            }
            if (bitmap != null) cacheOf(context).put(key, bitmap)
            val animated = try {
                Thumbnailer.isAnimated(context, meme)
            } catch (e: Exception) {
                false
            }
            animatedFlags.put(key, animated)
            main.post {
                if (!isCancelled()) onReady(bitmap, animated)
            }
        }
    }

    /** 云端行缩略图：只读已预取的 `{sha}.webp`，不现场生成 */
    fun loadCloudThumb(
        context: Context,
        meme: Meme,
        isCancelled: () -> Boolean,
        onReady: (Bitmap?) -> Unit
    ) {
        val key = cacheKey(meme)
        cacheOf(context).get(key)?.let { cached ->
            main.post { if (!isCancelled()) onReady(cached) }
            return
        }
        submitThumb {
            if (isCancelled()) return@submitThumb
            val bitmap = try {
                Thumbnailer.cloudThumbBitmap(context, meme.fileHash)
            } catch (e: Exception) {
                null
            }
            if (bitmap != null) cacheOf(context).put(key, bitmap)
            main.post {
                if (!isCancelled()) onReady(bitmap)
            }
        }
    }

    /** 动图原图解码：独立线程池，绝不阻塞静态缩略图；与桌面端 `setTargetSampleSize(300)` 对齐 */
    fun loadAnimated(
        context: Context,
        meme: Meme,
        isCancelled: () -> Boolean,
        onReady: (Drawable?) -> Unit
    ) {
        animPool.execute {
            if (isCancelled()) return@execute
            val file = Thumbnailer.findMemeFile(context, meme.filename)
            val drawable = if (file != null) {
                try {
                    val source = if (file.uri != null) {
                        ImageDecoder.createSource(context.contentResolver, file.uri!!)
                    } else {
                        ImageDecoder.createSource(file.realFile!!)
                    }
                    ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                        decoder.setTargetSampleSize(
                            sampleSize(info.size.width, info.size.height, ANIM_SAMPLE_TARGET)
                        )
                    }
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "decode animated failed for ${meme.filename}: $e")
                    null
                }
            } else {
                null
            }
            main.post {
                if (!isCancelled()) onReady(drawable)
            }
        }
    }

    /** 后台预热：补齐缺失缩略图，把首次滑动的生成成本挪到启动后空闲时段 */
    fun warmUp(context: Context) {
        synchronized(warmLock) {
            if (warming) {
                warmAgain = true
                return
            }
            warming = true
            warmAgain = false
        }
        Thread({
            try {
                val memes = MemeDb.get(context).getAll(0, Int.MAX_VALUE)
                // SAF 下每次 child().exists 都会列举目录，先列举一次建立文件名集合
                val existing = try {
                    StoragePaths.thumbnailDir(context).listFiles()
                        .mapTo(HashSet()) { it.name }
                } catch (e: Exception) {
                    HashSet()
                }
                var generated = 0
                var attempted = 0
                for (m in memes) {
                    if (Thread.currentThread().isInterrupted) break
                    if (m.cloud || m.id <= 0) continue
                    val name = Thumbnailer.thumbFileName(m)
                    if (name in existing) continue
                    if (attempted >= WARM_UP_MAX) break
                    attempted++
                    val bitmap = try {
                        Thumbnailer.getThumbBitmap(context, m, THUMB_SIZE)
                    } catch (e: Exception) {
                        null
                    }
                    if (bitmap != null) {
                        bitmap.recycle()
                        existing.add(name)
                        generated++
                    }
                }
                if (generated > 0) {
                    android.util.Log.d(TAG, "warm up generated=$generated")
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "warm up failed: $e")
            } finally {
                val again = synchronized(warmLock) {
                    warming = false
                    val pending = warmAgain
                    warmAgain = false
                    pending
                }
                if (again) warmUp(context)
            }
        }, "memeWarmUp").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.start()
    }

    /** 缩略图被删除/重命名后调用，避免命中过期位图 */
    fun invalidate(meme: Meme) {
        cacheOfSafe()?.let { it.remove(cacheKey(meme)) }
        animatedFlags.remove(cacheKey(meme))
    }

    fun clear() {
        cacheOfSafe()?.evictAll()
        animatedFlags.evictAll()
    }

    private fun cacheOfSafe(): LruCache<String, Bitmap>? = cache

    private fun submitThumb(task: Runnable) {
        if (thumbPool.isShutdown) return
        // 队列有界：LIFO 下丢弃队尾（离视口最远的旧任务），避免快速滚动时无限持有视图回调
        while (thumbQueue.size >= MAX_QUEUED_THUMBS) {
            thumbQueue.pollLast() ?: break
        }
        if (!thumbQueue.offerFirst(task)) {
            thumbPool.execute(task)
        }
    }

    private fun sampleSize(w: Int, h: Int, target: Int): Int {
        var sample = 1
        while (w / sample > target * 2 || h / sample > target * 2) {
            sample *= 2
        }
        return sample
    }
}
