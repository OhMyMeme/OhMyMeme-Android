package com.ohmymeme.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 输入联想无障碍服务：监听白名单聊天应用的输入框文本变化，
 * 在输入框上方弹出表情推荐浮窗；QQ 可拖拽直发，其余应用点击走分享面板。
 * 输入文本只用于本地匹配，不落盘、不上传。
 */
class TypedTextService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private val queryPool = Executors.newSingleThreadExecutor()
    private val sendPool = Executors.newSingleThreadExecutor()
    private val dragPool = Executors.newSingleThreadExecutor()

    private var overlay: SuggestionOverlay? = null
    private var pendingQuery: Runnable? = null
    private var showingPkg = ""
    private var showingTarget: TypedPrompt.Target? = null
    private var lastKeyword = ""
    private var generation = 0

    private val dragUris = ConcurrentHashMap<Long, Uri>()
    private var pendingRecord: Meme? = null
    private var inputTop = -1

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo?.let { info ->
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            serviceInfo = info
        }
        main.post { clearOverlayCache() }
    }

    override fun onInterrupt() {
        hideOverlay()
    }

    override fun onDestroy() {
        hideOverlayNow()
        queryPool.shutdownNow()
        sendPool.shutdownNow()
        dragPool.shutdownNow()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName) {
            hideOverlay()
            return
        }
        val target = TypedPrompt.targetOf(pkg) ?: run {
            if (showingPkg.isNotEmpty()) hideOverlay()
            return
        }
        if (!enabledFor(this, pkg)) {
            if (showingPkg.isNotEmpty()) hideOverlay()
            return
        }
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> onTextChanged(e, target)
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (showingPkg.isNotEmpty() && pkg != showingPkg) hideOverlay()
            }
        }
    }

    private fun onTextChanged(e: AccessibilityEvent, target: TypedPrompt.Target) {
        if (e.isPassword) return
        val text = eventText(e) ?: return
        inputTop = sourceTop(e)
        val keyword = TypedPrompt.tailKeyword(text)
        if (keyword.isEmpty()) {
            lastKeyword = ""
            inputTop = -1
            hideOverlay()
            return
        }
        if (keyword == lastKeyword && overlay?.isShowing == true && showingPkg == target.pkg) return
        lastKeyword = keyword
        scheduleQuery(target, keyword)
    }

    /** 输入框在屏幕上的上沿；微信拿不到节点时返回 -1，改按输入法窗口推算 */
    private fun sourceTop(e: AccessibilityEvent): Int {
        val node = e.source ?: return -1
        return try {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val height = screenHeightPx()
            if (rect.height() > 0 && rect.top > height / 3 && rect.bottom <= height + dp(2)) rect.top else -1
        } catch (ex: Exception) {
            -1
        }
    }

    private fun eventText(e: AccessibilityEvent): String? {
        val sb = StringBuilder()
        for (part in e.text) if (part != null) sb.append(part)
        if (sb.isNotEmpty()) return sb.toString()
        val node = e.source ?: return null
        return try {
            node.text?.toString()
        } catch (ex: Exception) {
            null
        }
    }

    private fun scheduleQuery(target: TypedPrompt.Target, keyword: String) {
        pendingQuery?.let { main.removeCallbacks(it) }
        val gen = ++generation
        val task = Runnable {
            queryPool.execute { runQuery(target, keyword, gen) }
        }
        pendingQuery = task
        main.postDelayed(task, QUERY_DELAY_MS)
    }

    private fun runQuery(target: TypedPrompt.Target, keyword: String, gen: Int) {
        if (gen != generation) return
        val rows: List<Meme>
        val fallback: Boolean
        try {
            val db = MemeDb.get(this)
            val hit = db.search(keyword = keyword, limit = SUGGEST_LIMIT)
            if (hit.isNotEmpty()) {
                rows = hit
                fallback = false
            } else {
                rows = db.getRecent(SUGGEST_LIMIT)
                fallback = true
            }
        } catch (ex: Exception) {
            android.util.Log.w(TAG, "query failed: $ex")
            return
        }
        if (gen != generation) return
        if (rows.isEmpty()) {
            main.post { if (gen == generation) hideOverlay() }
            return
        }
        val items = rows.map { meme ->
            SuggestionOverlay.Item(meme, thumbOf(meme))
        }
        main.post {
            if (gen != generation) return@post
            showOverlay(target, keyword, fallback, items)
        }
    }

    private fun thumbOf(meme: Meme): Bitmap? = try {
        Thumbnailer.getThumbBitmap(this, meme, OVERLAY_THUMB_PX)
    } catch (ex: Exception) {
        null
    }

    private fun showOverlay(
        target: TypedPrompt.Target,
        keyword: String,
        fallback: Boolean,
        items: List<SuggestionOverlay.Item>
    ) {
        if (!isOverlayAllowed(this)) return
        val title = if (fallback) getString(R.string.overlay_recent_title)
        else getString(R.string.overlay_suggest_title, keyword)
        val hint = if (target.canDrag) getString(R.string.overlay_hint_drag)
        else getString(R.string.overlay_hint_tap)
        val view = overlay ?: SuggestionOverlay(this).also { created ->
            created.onItemTap = { meme -> showingTarget?.let { sendByShare(it, meme) } }
            created.onItemDrag = { cell, meme -> startDrag(cell, meme) }
            created.onDragEnded = { sent ->
                // QQ 接受拖放即已作为消息发出，此时才计入最近使用
                val dragged = pendingRecord
                hideOverlay()
                if (sent && dragged != null) recordUse(dragged)
            }
            created.onHidden = {
                showingPkg = ""
                showingTarget = null
                pendingRecord = null
            }
            overlay = created
        }
        showingPkg = target.pkg
        showingTarget = target
        view.show(title, hint, items, imeBottomInset(), target.canDrag)
        if (target.canDrag) prepareDragFiles(items)
    }

    private fun startDrag(cell: View, meme: Meme) {
        val uri = dragUris[meme.id]
        if (uri == null) {
            toast(getString(R.string.overlay_drag_preparing))
            prepareDragFile(meme)
            return
        }
        val label = meme.originalName.ifEmpty { meme.filename.substringBeforeLast('.') }
        val clip = ClipData.newUri(contentResolver, label, uri)
        val started = try {
            cell.startDragAndDrop(
                clip,
                View.DragShadowBuilder(cell),
                meme,
                View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
            )
        } catch (ex: Exception) {
            android.util.Log.w(TAG, "startDragAndDrop failed: $ex")
            false
        }
        if (!started) {
            toast(getString(R.string.overlay_drag_unsupported))
            return
        }
        pendingRecord = meme
    }

    private fun prepareDragFiles(items: List<SuggestionOverlay.Item>) {
        dragPool.execute {
            for (item in items) {
                if (dragUris.containsKey(item.meme.id)) continue
                prepareDragFile(item.meme)
            }
        }
    }

    private fun prepareDragFile(meme: Meme) {
        if (dragUris.containsKey(meme.id)) return
        val uri = try {
            val stor = Thumbnailer.findMemeFile(this, meme.filename) ?: return
            val ext = meme.filename.substringAfterLast('.', "img")
            val dir = File(cacheDir, OVERLAY_DIR).apply { mkdirs() }
            val out = File(dir, "${meme.id}_${System.nanoTime()}.$ext")
            stor.copyTo(out)
            FileProvider.getUriForFile(this, "$packageName.fileprovider", out)
        } catch (ex: Exception) {
            android.util.Log.w(TAG, "materialize failed: $ex")
            null
        } ?: return
        main.post { dragUris[meme.id] = uri }
    }

    private fun sendByShare(target: TypedPrompt.Target, meme: Meme) {
        hideOverlay()
        sendPool.execute {
            val shareFile: File
            val mime: String
            try {
                val stor = Thumbnailer.findMemeFile(this, meme.filename) ?: run {
                    main.post { toast(getString(R.string.share_file_missing)) }
                    return@execute
                }
                val processed = MemeCopyProcessor.process(this, stor)
                shareFile = processed?.file
                    ?: File(cacheDir, "overlay_share_${meme.id}_${stor.name}").also { stor.copyTo(it) }
                mime = processed?.mimeType ?: meme.mimeType.ifEmpty { "image/*" }
            } catch (ex: Exception) {
                android.util.Log.w(TAG, "prepare share failed: $ex")
                main.post { toast(getString(R.string.share_failed)) }
                return@execute
            }
            val uri = try {
                FileProvider.getUriForFile(this, "$packageName.fileprovider", shareFile)
            } catch (ex: Exception) {
                main.post { toast(getString(R.string.share_failed)) }
                return@execute
            }
            main.post {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    setPackage(target.pkg)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    startActivity(send)
                } catch (ex: Exception) {
                    android.util.Log.w(TAG, "direct send failed: $ex")
                    val chooser = Intent.createChooser(
                        Intent(Intent.ACTION_SEND).apply {
                            type = mime
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        },
                        getString(R.string.share_title)
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        startActivity(chooser)
                    } catch (ex2: Exception) {
                        toast(getString(R.string.overlay_no_app))
                        return@post
                    }
                }
                recordUse(meme)
            }
        }
    }

    private fun recordUse(meme: Meme) {
        if (!ConfigStore.get(this).optBoolean("record_recent_use", true)) return
        sendPool.execute {
            try {
                MemeDb.get(this).recordUse(meme.id)
            } catch (ex: Exception) {
                android.util.Log.w(TAG, "recordUse failed: $ex")
            }
        }
    }

    private fun hideOverlay() {
        generation++
        overlay?.hide()
    }

    private fun hideOverlayNow() {
        generation++
        overlay?.dismissImmediately()
        clearOverlayCache()
        showingPkg = ""
        showingTarget = null
        pendingRecord = null
        inputTop = -1
    }

    private fun clearOverlayCache() {
        dragUris.clear()
        try {
            File(cacheDir, OVERLAY_DIR).listFiles()?.forEach { it.delete() }
        } catch (ex: Exception) {
            android.util.Log.w(TAG, "clear overlay cache failed: $ex")
        }
    }

    /** 屏幕全高（含系统栏），与无障碍给出的屏幕坐标保持同一坐标系 */
    private fun screenHeightPx(): Int {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return try {
                wm.currentWindowMetrics.bounds.height()
            } catch (ex: Exception) {
                resources.displayMetrics.heightPixels
            }
        }
        @Suppress("DEPRECATION")
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        return metrics.heightPixels
    }

    /** 浮窗底边距：优先贴着输入框上沿，其次贴输入法上沿，都拿不到时按屏高估算 */
    private fun imeBottomInset(): Int {
        val height = screenHeightPx()
        val imeTop = imeTopPx()
        val inset = when {
            inputTop in 1 until height -> height - inputTop + dp(8)
            imeTop in 1 until height -> height - imeTop + dp(INPUT_BAR_DP)
            else -> (height * 0.44f).toInt()
        }
        return inset.coerceAtMost(height - dp(180))
    }

    private fun imeTopPx(): Int {
        return try {
            val list = windows ?: return -1
            for (w in list) {
                if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    val rect = Rect()
                    w.getBoundsInScreen(rect)
                    if (rect.height() > 0) return rect.top
                }
            }
            -1
        } catch (ex: Exception) {
            android.util.Log.w(TAG, "read ime window failed: $ex")
            -1
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(text: String) {
        main.post { android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show() }
    }

    companion object {
        private const val TAG = "OhMyMeme/TypedText"
        private const val QUERY_DELAY_MS = 180L
        private const val SUGGEST_LIMIT = 12
        private const val OVERLAY_THUMB_PX = 54
        private const val OVERLAY_DIR = "overlay"
        private const val INPUT_BAR_DP = 56

        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, TypedTextService::class.java)
            val flat = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(flat)
            while (splitter.hasNext()) {
                if (ComponentName.unflattenFromString(splitter.next()) == expected) return true
            }
            return false
        }

        fun isOverlayAllowed(context: Context): Boolean = Settings.canDrawOverlays(context)

        fun enabledFor(context: Context, pkg: String): Boolean {
            val cfg = ConfigStore.get(context)
            if (!cfg.optBoolean("overlay_enabled", false)) return false
            return when (pkg) {
                TypedPrompt.QQ -> cfg.optBoolean("overlay_app_qq", true)
                TypedPrompt.WECHAT -> cfg.optBoolean("overlay_app_wechat", true)
                TypedPrompt.TELEGRAM -> cfg.optBoolean("overlay_app_telegram", true)
                else -> false
            }
        }
    }
}
