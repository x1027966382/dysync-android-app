package com.example.dysync

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

/**
 * 博主视频列表弹层：点博主先看他的视频网格（封面+标题，分页加载），
 * 点某一条才播放；关闭/返回不影响后面正在播的视频。
 */
class AuthorVideosSheet(
    private val activity: Activity,
    private val api: ApiClient,
    private val authorId: String,
    private val authorName: String,
    private val avatarUrl: String,
    /** 点选视频：带回已加载的全部条目与下标，调用方据此切换信息流并继续分页。 */
    private val onPlay: (items: List<FeedItem>, index: Int, total: Int, nextPage: Int) -> Unit
) {
    private val dialog = BottomSheetDialog(activity)
    private val adapter = VideoAdapter()
    private var nextPage = 1
    private var total = 0
    private var loading = false
    private var dismissed = false

    private lateinit var list: RecyclerView
    private lateinit var state: View
    private lateinit var progress: ProgressBar
    private lateinit var message: TextView
    private lateinit var retry: Button
    private lateinit var countText: TextView

    fun show() {
        val view = LayoutInflater.from(activity)
            .inflate(R.layout.dialog_author_videos, null)
        dialog.setContentView(view)
        // 居中大弹层：展开到接近全屏，列表区域足够大
        view.minimumHeight =
            (activity.resources.displayMetrics.heightPixels * 0.88f).toInt()
        dialog.setOnShowListener {
            dialog.behavior.apply {
                state = BottomSheetBehavior.STATE_EXPANDED
                skipCollapsed = true
            }
        }
        dialog.setOnDismissListener { dismissed = true }

        val displayName = authorName.ifBlank { "未知博主" }
        view.findViewById<TextView>(R.id.authorSheetName).text = "@$displayName"
        countText = view.findViewById(R.id.authorSheetCount)
        countText.text = "加载中…"
        AvatarImage.load(
            view.findViewById(R.id.authorSheetAvatar), avatarUrl, displayName
        )
        view.findViewById<View>(R.id.authorSheetClose).setOnClickListener { dialog.dismiss() }

        list = view.findViewById(R.id.authorSheetList)
        state = view.findViewById(R.id.authorSheetState)
        progress = view.findViewById(R.id.authorSheetProgress)
        message = view.findViewById(R.id.authorSheetMessage)
        retry = view.findViewById(R.id.authorSheetRetry)

        list.layoutManager = GridLayoutManager(activity, 3)
        list.adapter = adapter
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lm = recyclerView.layoutManager as GridLayoutManager
                if (lm.findLastVisibleItemPosition() >= adapter.itemCount - 9) loadNext()
            }
        })
        retry.setOnClickListener { loadNext() }

        AppLogger.i("Feed", "打开博主视频列表 author=$displayName id=$authorId")
        showState(loading = true, text = "加载中…")
        dialog.show()
        loadNext()
    }

    private fun loadNext() {
        if (loading || dismissed) return
        if (total > 0 && adapter.itemCount >= total) return
        loading = true
        val page = nextPage
        api.feed(
            type = null, authorId = authorId, keyword = null,
            order = "latest", seed = 0, pageIndex = page, pageSize = PAGE_SIZE,
            authorName = authorName
        ) { result ->
            activity.runOnUiThread {
                loading = false
                if (dismissed) return@runOnUiThread
                result.onSuccess { feedPage ->
                    total = feedPage.total
                    nextPage = page + 1
                    adapter.appendItems(feedPage.items)
                    countText.text = "共 $total 个视频"
                    if (adapter.itemCount == 0) {
                        showState(loading = false, text = "这位博主还没有可播放的视频", retry = true)
                    } else {
                        state.visibility = View.GONE
                    }
                }.onFailure { e ->
                    AppLogger.w("Feed", "博主视频列表加载失败 author=$authorName: ${e.message}")
                    if (adapter.itemCount == 0) {
                        showState(loading = false, text = e.message ?: "加载失败", retry = true)
                    } else {
                        Toast.makeText(activity, e.message ?: "加载失败", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun showState(loading: Boolean, text: String, retry: Boolean = false) {
        state.visibility = View.VISIBLE
        progress.visibility = if (loading) View.VISIBLE else View.GONE
        message.text = text
        this.retry.visibility = if (retry) View.VISIBLE else View.GONE
    }

    private inner class VideoAdapter : RecyclerView.Adapter<VideoAdapter.Holder>() {
        private val items = mutableListOf<FeedItem>()

        fun appendItems(newItems: List<FeedItem>) {
            val known = items.mapTo(HashSet()) { it.id }
            val fresh = newItems.filter { known.add(it.id) }
            val start = items.size
            items.addAll(fresh)
            if (fresh.isNotEmpty()) notifyItemRangeInserted(start, fresh.size)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_author_video, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) =
            holder.bind(items[position])

        override fun getItemCount(): Int = items.size

        override fun onViewRecycled(holder: Holder) {
            holder.unbind()
            super.onViewRecycled(holder)
        }

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            private val cover: ImageView = view.findViewById(R.id.authorVideoCover)
            private val title: TextView = view.findViewById(R.id.authorVideoTitle)
            private val badge: TextView = view.findViewById(R.id.authorVideoBadge)

            init {
                view.setOnClickListener {
                    val index = bindingAdapterPosition
                    if (index == RecyclerView.NO_POSITION) return@setOnClickListener
                    val snapshot = items.toList()
                    AppLogger.i(
                        "Feed",
                        "博主列表点选播放 author=$authorName index=$index id=${snapshot[index].id}"
                    )
                    dialog.dismiss()
                    onPlay(snapshot, index, total, nextPage)
                }
            }

            fun unbind() = ThumbCache.unbind(cover)

            fun bind(item: FeedItem) {
                title.text = item.title.ifBlank { "（无标题）" }
                val badgeText = item.cateName.ifBlank { item.typeName }
                badge.text = badgeText
                badge.visibility = if (badgeText.isBlank()) View.GONE else View.VISIBLE
                // 封面链：本地抽帧缓存 -> 实体/bridge 封面 -> 本地抽帧生成 -> 占位
                ThumbCache.loadCover(
                    cover, item.id,
                    item.coverUrl.ifBlank { api.coverUrl(item.id) },
                    api.playUrl(item)
                )
            }
        }
    }

    companion object {
        private const val PAGE_SIZE = 30
    }
}
