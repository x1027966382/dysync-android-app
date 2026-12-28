package com.example.dysync

import android.view.GestureDetector
import android.view.ViewConfiguration
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.RecyclerView

interface FeedActions {
    fun onTogglePlay()
    fun onAuthorClick(item: FeedItem)
    fun onDownload(item: FeedItem)
    fun onSpeedClick()
    fun onMuteClick()
    fun onSeek(fraction: Float)
    fun onLongPressSpeed(start: Boolean)
    fun onDetailClick(item: FeedItem)
    fun onModeClick()
}

class FeedAdapter(
    private val api: ApiClient,
    private val actions: FeedActions
) : RecyclerView.Adapter<FeedAdapter.FeedViewHolder>() {

    private val items = mutableListOf<FeedItem>()

    /** 当前选定倍速/播放模式标签，bind 时写到每个条目，避免回收后显示旧状态。 */
    var speedLabel: String = "1.0x"
    var modeLabel: String = "循环"

    fun setItems(newItems: List<FeedItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    /** 追加一页，按 id 去重；返回实际新增数量。 */
    fun appendItems(newItems: List<FeedItem>): Int {
        val known = items.mapTo(HashSet()) { it.id }
        val fresh = newItems.filter { known.add(it.id) }
        if (fresh.isNotEmpty()) {
            val start = items.size
            items.addAll(fresh)
            notifyItemRangeInserted(start, fresh.size)
        }
        return fresh.size
    }

    /** 当前全部条目的拷贝，用于返回快照。 */
    fun snapshotItems(): List<FeedItem> = items.toList()

    fun itemAt(position: Int): FeedItem? = items.getOrNull(position)
    fun indexOfId(id: String): Int = items.indexOfFirst { it.id == id }
    fun size(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FeedViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_feed, parent, false)
        return FeedViewHolder(view)
    }

    override fun onBindViewHolder(holder: FeedViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun onViewRecycled(holder: FeedViewHolder) {
        actions.onLongPressSpeed(false)
        holder.unbind()
        super.onViewRecycled(holder)
    }

    override fun onViewDetachedFromWindow(holder: FeedViewHolder) {
        actions.onLongPressSpeed(false)
        super.onViewDetachedFromWindow(holder)
    }

    override fun getItemCount(): Int = items.size

    inner class FeedViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val playerView: PlayerView = view.findViewById(R.id.playerView)
        private val coverImage: ImageView = view.findViewById(R.id.coverImage)
        val centerPlayIcon: ImageView = view.findViewById(R.id.centerPlayIcon)
        private val avatarImage: ImageView = view.findViewById(R.id.avatarImage)
        private val authorText: TextView = view.findViewById(R.id.authorText)
        private val typeBadge: TextView = view.findViewById(R.id.typeBadge)
        private val titleText: TextView = view.findViewById(R.id.titleText)
        val timeText: TextView = view.findViewById(R.id.timeText)
        val progressBar: SeekBar = view.findViewById(R.id.progressBar)
        val speedButton: TextView = view.findViewById(R.id.speedButton)
        val modeButton: TextView = view.findViewById(R.id.modeButton)
        val boostIndicator: TextView = view.findViewById(R.id.boostIndicator)
        val muteButton: ImageView = view.findViewById(R.id.muteButton)
        private var boundItem: FeedItem? = null

        init {
            // 单击暂停/播放，长按 2 倍速（松手恢复）。
            // 触摸监听必须消费事件（返回 true）：否则本 View 不是触摸目标，
            // 后续 ACTION_UP/CANCEL 不会送达，长按加速就永远恢复不了（2.0.1 的 bug）。
            // 上下滑由 ViewPager2/RecyclerView 在移动超阈值时拦截，届时本 View 收到
            // ACTION_CANCEL，同样走恢复逻辑，所以消费事件不影响翻页。
            val touchSlop = ViewConfiguration.get(view.context).scaledTouchSlop
            var downX = 0f
            var downY = 0f
            val detector = GestureDetector(view.context, object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    actions.onTogglePlay()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    actions.onLongPressSpeed(true)
                }
            })
            view.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                    }
                    MotionEvent.ACTION_MOVE -> {
                        // 按住后明显移动（开始滑动）就结束加速
                        val dx = event.x - downX
                        val dy = event.y - downY
                        if (dx * dx + dy * dy > touchSlop * touchSlop * 4) {
                            actions.onLongPressSpeed(false)
                        }
                    }
                    MotionEvent.ACTION_UP,
                    MotionEvent.ACTION_CANCEL,
                    MotionEvent.ACTION_POINTER_UP -> actions.onLongPressSpeed(false)
                }
                detector.onTouchEvent(event)
                true
            }
            avatarImage.setOnClickListener { boundItem?.let { actions.onAuthorClick(it) } }
            authorText.setOnClickListener { boundItem?.let { actions.onAuthorClick(it) } }
            view.findViewById<View>(R.id.downloadButton).setOnClickListener {
                boundItem?.let { actions.onDownload(it) }
            }
            view.findViewById<View>(R.id.detailButton).setOnClickListener {
                boundItem?.let { actions.onDetailClick(it) }
            }
            modeButton.setOnClickListener { actions.onModeClick() }
            speedButton.setOnClickListener { actions.onSpeedClick() }
            muteButton.setOnClickListener { actions.onMuteClick() }
            progressBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    seekBar?.let { actions.onSeek(it.progress / 1000f) }
                }
            })
        }

        fun bind(item: FeedItem) {
            boundItem = item
            authorText.text = "@${item.author.ifBlank { "未知博主" }}"
            titleText.text = item.title.ifBlank { "（无标题）" }
            // bridge 条目带收藏夹/合集名时优先显示它
            val badge = item.cateName.ifBlank { item.typeName }
            typeBadge.text = badge
            typeBadge.visibility = if (badge.isBlank()) View.GONE else View.VISIBLE
            timeText.text = ""
            progressBar.progress = 0
            speedButton.text = speedLabel
            modeButton.text = modeLabel
            boostIndicator.visibility = View.GONE
            centerPlayIcon.visibility = View.GONE
            coverImage.visibility = View.VISIBLE
            // 封面链：本地抽帧缓存 -> 实体/bridge 封面 -> 本地抽帧生成 -> 占位
            ThumbCache.loadCover(
                coverImage, item.id,
                item.coverUrl.ifBlank { api.coverUrl(item.id) },
                api.playUrl(item)
            )
            AvatarImage.load(
                avatarImage,
                item.avatarUrl.ifBlank { api.avatarUrl(item.id) },
                item.author
            )
        }

        fun unbind() {
            boundItem = null
            ThumbCache.unbind(coverImage)
            AvatarImage.unbind(avatarImage)
            if (playerView.player != null) playerView.player = null
        }

        fun hideCover() {
            coverImage.visibility = View.GONE
        }

        fun showCover() {
            coverImage.visibility = View.VISIBLE
        }
    }
}
