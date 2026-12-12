package com.ohmymeme.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.hypot

/**
 * 输入框上方的推荐浮窗：TYPE_APPLICATION_OVERLAY + FLAG_NOT_FOCUSABLE，
 * 不抢聊天输入框焦点、不阻挡键盘。
 */
class SuggestionOverlay(private val context: Context) {

    class Item(val meme: Meme, val thumb: Bitmap?)

    var onItemTap: ((Meme) -> Unit)? = null
    var onItemDrag: ((View, Meme) -> Unit)? = null
    var onDragEnded: ((Boolean) -> Unit)? = null
    var onHidden: (() -> Unit)? = null

    var isShowing = false
        private set

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = context.resources.displayMetrics.density

    private var container: FrameLayout? = null
    private var card: LinearLayout? = null
    private var titleView: TextView? = null
    private var hintView: TextView? = null
    private var cellsRow: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var hideTask: Runnable? = null
    private var dragEnabled = false
    private var removeTask: Runnable? = null

    fun show(
        title: String,
        hint: String,
        items: List<Item>,
        bottomInset: Int,
        drag: Boolean
    ) {
        val root = ensureContainer()
        // 上一次的退场动画可能还在跑：取消移除并复位，避免同一视图被重复 addView
        removeTask?.let { handler.removeCallbacks(it) }
        removeTask = null
        root.animate().cancel()
        root.alpha = 1f
        root.translationY = 0f
        titleView?.text = title
        hintView?.text = hint
        dragEnabled = drag
        rebuildCells(items)
        val p = params ?: buildParams().also { params = it }
        p.y = bottomInset
        val alreadyAttached = root.parent != null
        try {
            if (alreadyAttached) {
                wm.updateViewLayout(root, p)
            } else {
                wm.addView(root, p)
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "show overlay failed: $e")
            return
        }
        isShowing = true
        if (alreadyAttached) animateContent() else animateIn()
        scheduleAutoHide()
    }

    fun hide() {
        if (!isShowing) return
        isShowing = false
        cancelAutoHide()
        val root = container ?: return
        root.animate().cancel()
        root.animate()
            .alpha(0f)
            .translationY(dp(16f))
            .setDuration(140)
            .start()
        val task = Runnable {
            removeTask = null
            if (root.parent != null) {
                try {
                    wm.removeView(root)
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "removeView failed: $e")
                }
            }
            root.alpha = 1f
            root.translationY = 0f
            onHidden?.invoke()
        }
        removeTask = task
        handler.postDelayed(task, 150)
    }

    fun dismissImmediately() {
        cancelAutoHide()
        isShowing = false
        removeTask?.let { handler.removeCallbacks(it) }
        removeTask = null
        val root = container ?: return
        root.animate().cancel()
        if (root.parent != null) {
            try {
                wm.removeView(root)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "removeView failed: $e")
            }
        }
        root.alpha = 1f
        root.translationY = 0f
    }

    private fun ensureContainer(): FrameLayout {
        container?.let { return it }
        val root = FrameLayout(context).apply {
            // 窗口铺满宽度，只让卡片本身接收触摸
            setPadding(dp(8f).toInt(), 0, dp(8f).toInt(), 0)
        }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            elevation = dp(12f)
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f).toInt(), dp(8f).toInt(), dp(4f).toInt(), dp(2f).toInt())
        }
        titleView = TextView(context).apply {
            setTextColor(0xFFE2E8F0.toInt())
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        hintView = TextView(context).apply {
            setTextColor(0xFF8A94A8.toInt())
            textSize = 10f
            maxLines = 1
            setPadding(dp(6f).toInt(), 0, dp(4f).toInt(), 0)
        }
        val close = TextView(context).apply {
            text = "×"
            textSize = 17f
            setTextColor(0xFF8A94A8.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(10f).toInt(), dp(2f).toInt(), dp(10f).toInt(), dp(6f).toInt())
            contentDescription = context.getString(R.string.overlay_close)
            setOnClickListener { hide() }
        }
        header.addView(titleView)
        header.addView(hintView)
        header.addView(close)
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(8f).toInt(), dp(2f).toInt(), dp(8f).toInt(), dp(8f).toInt())
        }
        cellsRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        scroll.addView(
            cellsRow,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        panel.addView(header)
        panel.addView(scroll)
        root.addView(
            panel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        card = panel
        container = root
        return root
    }

    private fun buildParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            y = 0
        }

    private fun rebuildCells(items: List<Item>) {
        val row = cellsRow ?: return
        row.removeAllViews()
        val size = dp(54f).toInt()
        items.forEach { item ->
            row.addView(buildCell(item, size))
        }
    }

    private fun buildCell(item: Item, sizePx: Int): View {
        val cell = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                marginEnd = dp(6f).toInt()
            }
        }
        val img = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(11f))
                }
            }
        }
        if (item.thumb != null) {
            img.setImageBitmap(item.thumb)
        } else {
            img.setImageResource(R.drawable.ic_photo)
            img.imageTintList = ColorStateList.valueOf(0xFF8A94A8.toInt())
            img.setBackgroundColor(0xFF222228.toInt())
        }
        cell.addView(
            img,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        if (dragEnabled) {
            cell.setOnDragListener { _, event ->
                if (event.action == DragEvent.ACTION_DRAG_ENDED) {
                    val sent = event.result
                    onDragEnded?.invoke(sent)
                }
                true
            }
        }
        attachTouch(cell, item)
        cell.contentDescription = item.meme.originalName.ifEmpty {
            item.meme.filename.substringBeforeLast('.')
        }
        return cell
    }

    private fun attachTouch(cell: View, item: Item) {
        var downX = 0f
        var downY = 0f
        var armed = false
        cell.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    armed = true
                    cancelAutoHide()
                    view.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90).start()
                }

                MotionEvent.ACTION_MOVE -> {
                    if (armed && hypot(event.rawX - downX, event.rawY - downY) > slop) {
                        armed = false
                        view.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                        if (dragEnabled) onItemDrag?.invoke(view, item.meme)
                    }
                }

                MotionEvent.ACTION_UP -> {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(130).start()
                    if (armed) {
                        armed = false
                        // 点击回弹后再触发，避免浮窗先消失时看不到反馈
                        view.postDelayed({ onItemTap?.invoke(item.meme) }, 60)
                    }
                    scheduleAutoHide()
                }

                MotionEvent.ACTION_CANCEL -> {
                    armed = false
                    view.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                    scheduleAutoHide()
                }
            }
            true
        }
    }

    private fun animateIn() {
        val root = container ?: return
        val panel = card ?: return
        root.alpha = 0f
        root.translationY = dp(30f)
        panel.scaleX = 0.96f
        panel.scaleY = 0.96f
        root.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(220)
            .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0.9f, 0.2f, 1f))
            .start()
        panel.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(260)
            .setInterpolator(android.view.animation.PathInterpolator(0.2f, 1.1f, 0.3f, 1f))
            .start()
        staggerCells()
    }

    private fun animateContent() {
        staggerCells()
    }

    /** 逐个轻推入场，让换词时的内容刷新也有连贯感 */
    private fun staggerCells() {
        val row = cellsRow ?: return
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i)
            child.animate().cancel()
            child.alpha = 0f
            child.translationY = dp(10f)
            child.scaleX = 0.9f
            child.scaleY = 0.9f
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setStartDelay(30L + i * 22L)
                .setDuration(180)
                .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0.9f, 0.2f, 1f))
                .start()
        }
    }

    private fun scheduleAutoHide() {
        cancelAutoHide()
        val task = Runnable {
            if (isShowing) hide()
        }
        hideTask = task
        handler.postDelayed(task, AUTO_HIDE_MS)
    }

    private fun cancelAutoHide() {
        hideTask?.let { handler.removeCallbacks(it) }
        hideTask = null
    }

    private fun cardBackground(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(14f)
        setColor(0xFF1A1A1F.toInt())
        setStroke(dp(1f).toInt(), 0xFF2A2A32.toInt())
    }

    private fun dp(value: Float): Float = value * density

    companion object {
        private const val TAG = "OhMyMeme/Overlay"
        private const val AUTO_HIDE_MS = 9000L
    }
}
