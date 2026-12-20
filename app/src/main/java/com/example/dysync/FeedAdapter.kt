package com.example.dysync

import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.CircleCropTransformation

interface FeedActions {
    fun onTogglePlay()
    fun onAuthorClick(item: FeedItem)
    fun onDownload(item: FeedItem)
    fun onSpeedClick()
    fun onMuteClick()
    fun onSeek(fraction: Float)
    fun onLongPressSpeed(start: Boolean)
}

class FeedAdapter(
    private val api: ApiClient,
    private val actions: FeedActions
) : RecyclerView.Adapter<FeedAdapter.FeedViewHolder>() {

    private val items = mutableListOf<FeedItem>()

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

    fun itemAt(position: Int): FeedItem? = items.getOrNull(position)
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
        holder.unbind()
        super.onViewRecycled(holder)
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
        val muteButton: ImageView = view.findViewById(R.id.muteButton)
        private var boundItem: FeedItem? = null

        init {
            // 单击暂停/播放，长按 2 倍速（松手恢复）
            val detector = GestureDetector(view.context, object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    actions.onTogglePlay()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    actions.onLongPressSpeed(true)
                }
            })
            view.setOnTouchListener { v, event ->
                if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                    actions.onLongPressSpeed(false)
                }
                detector.onTouchEvent(event)
                // 返回 false 让 ViewPager2 继续处理上下滑
                false
            }
            avatarImage.setOnClickListener { boundItem?.let { actions.onAuthorClick(it) } }
            authorText.setOnClickListener { boundItem?.let { actions.onAuthorClick(it) } }
            view.findViewById<View>(R.id.downloadButton).setOnClickListener {
                boundItem?.let { actions.onDownload(it) }
            }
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
            typeBadge.text = item.typeName
            typeBadge.visibility = if (item.typeName.isBlank()) View.GONE else View.VISIBLE
            timeText.text = ""
            progressBar.progress = 0
            centerPlayIcon.visibility = View.GONE
            coverImage.visibility = View.VISIBLE
            // 旧版服务端没有 cover/avatar 接口，用实体里的远程 URL
            coverImage.load(item.coverUrl.ifBlank { api.coverUrl(item.id) }) {
                crossfade(true)
            }
            avatarImage.load(item.avatarUrl.ifBlank { api.avatarUrl(item.id) }) {
                transformations(CircleCropTransformation())
            }
        }

        fun unbind() {
            boundItem = null
            if (playerView.player != null) playerView.player = null
        }

        fun hideCover() {
            coverImage.visibility = View.GONE
        }
    }
}
