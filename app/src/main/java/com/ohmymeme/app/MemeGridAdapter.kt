package com.ohmymeme.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.AnimatedImageDrawable
import android.view.DragEvent
import android.view.MotionEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class MemeGridAdapter(
    private val context: Context,
    items: List<Meme>,
    private val canOrder: Boolean,
    private val manageMode: Boolean = false,
    private val selectedIds: MutableSet<Long> = mutableSetOf()
) : RecyclerView.Adapter<MemeGridAdapter.MemeViewHolder>() {

    private val items: MutableList<Meme> = items.toMutableList()
    private var attachedRecycler: RecyclerView? = null

    var onItemClick: ((View, Meme) -> Unit)? = null
    var onSelectToggle: ((Meme, Int) -> Unit)? = null
    var onMenuClick: ((View, Meme) -> Unit)? = null
    var onDragStart: ((View, Meme) -> Unit)? = null
    var onDragFailed: ((View, Meme) -> Unit)? = null
    var onReorderStart: ((MemeViewHolder) -> Unit)? = null

    fun move(from: Int, to: Int) {
        if (from == to) return
        val item = items.removeAt(from)
        items.add(to, item)
        notifyItemMoved(from, to)
    }

    fun currentIds(): List<Long> = items.map { it.id }

    fun itemsByIds(ids: Collection<Long>): List<Meme> = items.filter { ids.contains(it.id) }

    fun itemAt(position: Int): Meme? = items.getOrNull(position)

    /** 锚点身份：本地行用稳定 id，云行 id 随清单位置漂移，故退回文件名 */
    fun anchorKeyOf(meme: Meme): String =
        if (meme.id > 0) "id:${meme.id}" else "file:${meme.filename}"

    fun positionOfAnchorKey(key: String): Int =
        items.indexOfFirst { anchorKeyOf(it) == key }

    /** 云端下载状态用伴生对象，跨 adapter 实例（reloadData 重建）保持遮罩与防连点 */
    fun setDownloading(id: Long, active: Boolean) {
        if (active) downloadingIds.add(id) else downloadingIds.remove(id)
        val pos = items.indexOfFirst { it.id == id }
        if (pos >= 0) notifyItemChanged(pos)
    }

    /** 下载完成：遮罩自上而下退场动画，结束后回调刷新（holder 不可见时直接回调） */
    fun wipeDownloadingMask(id: Long, onWiped: () -> Unit) {
        val pos = items.indexOfFirst { it.id == id }
        val holder = pos.takeIf { it >= 0 }
            ?.let { attachedRecycler?.findViewHolderForAdapterPosition(it) as? MemeViewHolder }
        val mask = holder?.itemView?.findViewById<TextView>(R.id.cloud_mask)
        if (mask == null || mask.visibility != View.VISIBLE || mask.height == 0) {
            downloadingIds.remove(id)
            onWiped()
            return
        }
        val h = mask.height
        ValueAnimator.ofInt(0, h).apply {
            duration = 400
            interpolator = AccelerateInterpolator()
            addUpdateListener {
                val top = it.animatedValue as Int
                mask.clipBounds = Rect(0, top, mask.width, h)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    downloadingIds.remove(id)
                    mask.clipBounds = null
                    mask.visibility = View.GONE
                    onWiped()
                }
            })
            start()
        }
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecycler = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        attachedRecycler = null
    }

    class MemeViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MemeViewHolder {
        val itemView = LayoutInflater.from(parent.context).inflate(R.layout.item_meme, parent, false)
        return MemeViewHolder(itemView)
    }

    override fun onBindViewHolder(holder: MemeViewHolder, position: Int) {
        val meme = items[position]
        val img = holder.itemView.findViewById<ImageView>(R.id.img_meme)
        val name = holder.itemView.findViewById<TextView>(R.id.tv_meme_name)
        val badge = holder.itemView.findViewById<TextView>(R.id.tv_meme_badge)
        val cloudBadge = holder.itemView.findViewById<ImageView>(R.id.tv_cloud_badge)
        val cloudMask = holder.itemView.findViewById<TextView>(R.id.cloud_mask)
        val dragHandle = holder.itemView.findViewById<ImageView>(R.id.btn_drag_handle)
        val menuButton = holder.itemView.findViewById<View>(R.id.btn_meme_menu)
        val selectCheck = holder.itemView.findViewById<TextView>(R.id.tv_select_check)
        (img.drawable as? AnimatedImageDrawable)?.stop()
        img.setImageResource(R.drawable.ic_photo)
        img.setColorFilter(context.getColor(R.color.muted))
        // 每次绑定使用独立令牌：云行复用负 id 或列表内 id 变化时，旧回调不会写进当前视图
        val bindToken = Any()
        img.tag = bindToken
        name.text = meme.originalName.ifEmpty { meme.filename.substringBeforeLast('.') }
        // 云卡片：名称左让位云角标（对齐桌面端 .cloud-card .meme-name 的 padding-left: 30px）
        val namePadDp = if (meme.cloud) 30f else 7f
        name.setPadding(
            (namePadDp * holder.itemView.resources.displayMetrics.density).toInt(),
            name.paddingTop,
            name.paddingRight,
            name.paddingBottom
        )
        badge.visibility = View.GONE
        badge.text = ""
        cloudBadge.visibility = if (meme.cloud) View.VISIBLE else View.GONE
        cloudMask.clipBounds = null
        cloudMask.visibility =
            if (meme.cloud && downloadingIds.contains(meme.id)) View.VISIBLE else View.GONE
        holder.itemView.setOnClickListener {
            if (meme.cloud && downloadingIds.contains(meme.id)) return@setOnClickListener
            if (manageMode && !meme.cloud) onSelectToggle?.invoke(meme, holder.bindingAdapterPosition)
            else onItemClick?.invoke(it, meme)
        }
        holder.itemView.setOnLongClickListener {
            when {
                meme.cloud -> true
                manageMode -> false
                else -> {
                    onDragStart?.invoke(it, meme)
                    true
                }
            }
        }
        holder.itemView.setOnDragListener { v, e ->
            if (e.action == DragEvent.ACTION_DRAG_ENDED && !e.result) {
                onDragFailed?.invoke(v, meme)
            }
            true
        }
        menuButton.visibility = if (manageMode || meme.cloud) View.GONE else View.VISIBLE
        menuButton.setOnClickListener {
            onMenuClick?.invoke(it, meme)
        }
        menuButton.setOnLongClickListener { true }
        selectCheck.visibility =
            if (manageMode && !meme.cloud && selectedIds.contains(meme.id)) View.VISIBLE else View.GONE
        dragHandle.visibility =
            if (!meme.cloud && (canOrder || manageMode)) View.VISIBLE else View.GONE
        dragHandle.setOnTouchListener(null)
        if (!meme.cloud && (canOrder || manageMode)) {
            dragHandle.setOnTouchListener { _, event ->
                if (event.action != MotionEvent.ACTION_DOWN) return@setOnTouchListener true
                if (holder.bindingAdapterPosition == RecyclerView.NO_POSITION) {
                    return@setOnTouchListener false
                }
                onReorderStart?.invoke(holder)
                true
            }
        }
        val isCancelled = { img.tag !== bindToken }
        if (meme.cloud) {
            ThumbLoader.cached(context, meme)?.let { applyThumb(img, it) }
            ThumbLoader.loadCloudThumb(context, meme, isCancelled) { bitmap ->
                applyThumb(img, bitmap)
            }
            return
        }
        ThumbLoader.cached(context, meme)?.let { applyThumb(img, it) }
        val autoPlay = ConfigStore.getBoolean(context, "auto_play_gif", true)
        val isGif = meme.mimeType.endsWith("gif") || meme.filename.lowercase().endsWith(".gif")
        ThumbLoader.loadThumb(context, meme, isCancelled) { bitmap, animated ->
            applyThumb(img, bitmap)
            badge.text = when {
                meme.fromStego == 1 -> context.getString(R.string.badge_stego)
                animated -> if (isGif) context.getString(R.string.badge_gif) else context.getString(R.string.badge_webp)
                else -> ""
            }
            badge.visibility = if (meme.fromStego == 1 || animated) View.VISIBLE else View.GONE
            if (animated && autoPlay) {
                ThumbLoader.loadAnimated(context, meme, isCancelled) { drawable ->
                    if (drawable != null && img.tag === bindToken) {
                        img.setColorFilter(null)
                        img.setImageTintList(null)
                        img.setImageDrawable(drawable)
                        (drawable as? AnimatedImageDrawable)?.start()
                    }
                }
            }
        }
    }

    override fun onViewRecycled(holder: MemeViewHolder) {
        super.onViewRecycled(holder)
        val img = holder.itemView.findViewById<ImageView>(R.id.img_meme)
        (img.drawable as? AnimatedImageDrawable)?.stop()
        img.tag = null
    }

    private fun applyThumb(img: ImageView, bitmap: Bitmap?) {
        if (bitmap == null) return
        img.setColorFilter(null)
        img.setImageTintList(null)
        img.setImageBitmap(bitmap)
    }

    override fun getItemCount() = items.size

    companion object {
        val downloadingIds: MutableSet<Long> = mutableSetOf()
    }
}
