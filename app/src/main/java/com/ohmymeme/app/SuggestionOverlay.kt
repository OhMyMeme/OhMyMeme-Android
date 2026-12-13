package com.ohmymeme.app

import android.animation.ValueAnimator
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
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 输入框上方的推荐浮窗：右对齐、最多 3 列可见、内容更新时交叉溶解。
 * 首次出现做位移入场；后续更新只换内容与宽度，不做位移。
 */
class SuggestionOverlay(private val context: Context) {

    class Item(val meme: Meme, val thumb: Bitmap?)

    var onItemTap: ((Meme) -> Unit)? = null
    var onItemDrag: ((View, Meme) -> Unit)? = null
    var onDragEnded: ((Boolean) -> Unit)? = null
    var onHidden: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null
    var onAutoHide: (() -> Unit)? = null

    var isShowing = false
        private set

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density
    private val dragSlop = dp(8f)

    private var dragEnabled = false
    private var dragSource: View? = null
    private var interactionsLocked = false
    private var pendingRemoval: View? = null
    private var container: FrameLayout? = null
    private var contentHost: FrameLayout? = null
    private var titleView: TextView? = null
    private var hintView: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var hideTask: Runnable? = null
    private var removeTask: Runnable? = null
    private var widthAnimator: ValueAnimator? = null
    private var currentScroll: View? = null

    private val cellPx: Int get() = dp(54f).toInt()
    private val gapPx: Int get() = dp(6f).toInt()
    private val padPx: Int get() = dp(8f).toInt()

    fun show(
        title: String,
        hint: String,
        items: List<Item>,
        bottomInset: Int,
        drag: Boolean,
        slots: Int
    ) {
        ensureViews()
        val root = container ?: return
        val host = contentHost ?: return
        val slotCount = slots.coerceIn(1, 3)
        val contentWidth = contentWidthPx(slotCount)
        val fresh = root.parent == null

        removeTask?.let { handler.removeCallbacks(it) }
        removeTask = null
        widthAnimator?.cancel()
        root.animate().cancel()
        root.alpha = 1f
        root.translationY = 0f

        titleView?.text = title
        hintView?.text = hint
        // 单列时头部放不下提示，只保留标题与关闭
        hintView?.visibility = if (slotCount > 1) View.VISIBLE else View.GONE
        dragEnabled = drag

        val newScroll = buildScroll(items, fresh)
        newScroll.alpha = if (fresh) 1f else 0f
        host.addView(newScroll, FrameLayout.LayoutParams(contentWidth, ViewGroup.LayoutParams.WRAP_CONTENT))
        val old = currentScroll
        currentScroll = newScroll
        if (old != null) {
            if (fresh) {
                host.removeView(old)
                interactionsLocked = false
            } else {
                // 交叉溶解期间先屏蔽操作，避免点到已透明的新列表
                interactionsLocked = true
                newScroll.animate()
                    .alpha(1f)
                    .setDuration(CROSS_FADE_MS)
                    .withEndAction {
                        interactionsLocked = false
                        // 拖拽进行中不能移除源单元，否则收不到 DRAG_ENDED
                        if (dragSource != null) pendingRemoval = old else host.removeView(old)
                    }
                    .start()
            }
        } else {
            interactionsLocked = false
        }

        val p = params ?: buildParams().also { params = it }
        p.y = bottomInset

        if (fresh) {
            host.layoutParams = host.layoutParams.apply { width = contentWidth }
            root.alpha = 0f
            root.translationY = dp(26f)
            try {
                wm.addView(root, p)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "addView failed: $e")
                return
            }
            isShowing = true
            animateIn()
        } else {
            try {
                wm.updateViewLayout(root, p)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "updateViewLayout failed: $e")
                return
            }
            // hide() 的延迟移除期间根视图仍在窗口上，复用时必须把显示状态恢复
            isShowing = true
            if (host.layoutParams.width != contentWidth) {
                animateWidth(host.layoutParams.width, contentWidth)
            }
        }
        scheduleAutoHide()
    }

    fun hide() {
        if (!isShowing) return
        isShowing = false
        pendingRemoval = null
        cancelAutoHide()
        widthAnimator?.cancel()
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
        pendingRemoval = null
        removeTask?.let { handler.removeCallbacks(it) }
        removeTask = null
        widthAnimator?.cancel()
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

    private fun ensureViews() {
        if (container != null) return
        val root = FrameLayout(context).apply {
            setPadding(0, 0, dp(8f).toInt(), 0)
        }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            elevation = dp(12f)
            setPadding(padPx, dp(6f).toInt(), padPx, padPx)
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(2f).toInt())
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
            setPadding(dp(4f).toInt(), 0, dp(2f).toInt(), 0)
        }
        val close = TextView(context).apply {
            text = "×"
            textSize = 16f
            setTextColor(0xFF8A94A8.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(8f).toInt(), 0, dp(4f).toInt(), dp(2f).toInt())
            contentDescription = context.getString(R.string.overlay_close)
            setOnClickListener {
                // 交给服务收起，顺带作废还在跑的查询，避免关掉后又被旧结果弹回来
                val close = onClose
                if (close != null) close() else hide()
            }
        }
        header.addView(titleView)
        header.addView(hintView)
        header.addView(close)

        val host = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(contentWidthPx(2), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        panel.addView(header)
        panel.addView(host)
        root.addView(
            panel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        container = root
        contentHost = host
    }

    private fun buildParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
        }

    private fun contentWidthPx(slots: Int): Int =
        slots * cellPx + (slots - 1) * gapPx

    private fun buildScroll(items: List<Item>, stagger: Boolean): HorizontalScrollView {
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        items.forEachIndexed { index, item ->
            row.addView(buildCell(item, index, items.size, stagger))
        }
        scroll.addView(
            row,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        return scroll
    }

    private fun buildCell(item: Item, index: Int, total: Int, stagger: Boolean): View {
        val cell = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(cellPx, cellPx).apply {
                if (index < total - 1) marginEnd = gapPx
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
        cell.setOnClickListener { onItemTap?.invoke(item.meme) }
        if (dragEnabled) {
            cell.setOnDragListener { view, event ->
                when (event.action) {
                    DragEvent.ACTION_DRAG_STARTED -> true
                    // 拖回浮窗松手不算发送成功
                    DragEvent.ACTION_DROP -> false
                    DragEvent.ACTION_DRAG_ENDED -> {
                        // DRAG_ENDED 会分发给窗内所有关心拖拽的视图，只有发起拖拽的那个才算数
                        if (view === dragSource) {
                            dragSource = null
                            removePendingRemoval()
                            onDragEnded?.invoke(event.result)
                        }
                        true
                    }
                    else -> true
                }
            }
        }
        attachTouch(cell, item)
        cell.contentDescription = item.meme.originalName.ifEmpty {
            item.meme.filename.substringBeforeLast('.')
        }
        if (stagger) {
            cell.alpha = 0f
            cell.translationY = dp(10f)
            cell.scaleX = 0.92f
            cell.scaleY = 0.92f
            cell.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setStartDelay(30L + index * 22L)
                .setDuration(180)
                .setInterpolator(PathInterpolator(0.2f, 0.9f, 0.2f, 1f))
                .start()
        }
        return cell
    }

    /**
     * 手势：移动超过阈值立即进入状态判定（无需长按）。
     * 竖向拖拽交发送逻辑，横向移动留给滚动容器；未拖动的松手即单击。
     */
    private fun attachTouch(cell: View, item: Item) {
        var downX = 0f
        var downY = 0f
        var moved = false
        cell.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    moved = false
                    cancelAutoHide()
                    view.animate().scaleX(0.97f).scaleY(0.97f).setDuration(70).start()
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!moved) {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (hypot(dx, dy) > dragSlop) {
                            moved = true
                            view.animate().scaleX(1f).scaleY(1f).setDuration(70).start()
                            if (!interactionsLocked && dragEnabled && abs(dy) >= abs(dx)) {
                                dragSource = view
                                onItemDrag?.invoke(view, item.meme)
                            }
                        }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
                    // performClick 同时覆盖触摸与无障碍点击
                    if (!moved && !interactionsLocked) view.performClick()
                    scheduleAutoHide()
                }

                MotionEvent.ACTION_CANCEL -> {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                    // 拖拽接管触摸后不重启自动隐藏，等 DRAG_ENDED 再收
                    if (dragSource !== view) scheduleAutoHide()
                }
            }
            true
        }
    }

    /** 仅首次出现（或重新出现）时做位移入场，内容更新不做位移 */
    private fun animateIn() {
        val root = container ?: return
        root.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(200)
            .setInterpolator(PathInterpolator(0.2f, 0.9f, 0.2f, 1f))
            .start()
    }

    private fun animateWidth(from: Int, to: Int) {
        val host = contentHost ?: return
        val anim = ValueAnimator.ofInt(from, to).apply {
            duration = WIDTH_MS
            interpolator = PathInterpolator(0.2f, 0.9f, 0.2f, 1f)
            addUpdateListener { a ->
                val w = a.animatedValue as Int
                // host 的父容器是 LinearLayout，LayoutParams 类型随父容器而定，不能强转
                host.layoutParams = host.layoutParams.apply { width = w }
                host.requestLayout()
            }
        }
        widthAnimator = anim
        anim.start()
    }

    private fun scheduleAutoHide() {
        cancelAutoHide()
        val task = Runnable {
            if (!isShowing) return@Runnable
            // 交给服务收起，顺带作废还没跑完的查询
            val autoHide = onAutoHide
            if (autoHide != null) autoHide() else hide()
        }
        hideTask = task
        handler.postDelayed(task, AUTO_HIDE_MS)
    }

    private fun removePendingRemoval() {
        val pending = pendingRemoval ?: return
        pendingRemoval = null
        if (pending.parent != null) contentHost?.removeView(pending)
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
        private const val CROSS_FADE_MS = 100L
        private const val WIDTH_MS = 180L
    }
}
