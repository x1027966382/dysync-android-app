package com.example.dysync

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** 博主列表：点一位博主先弹他的视频列表，点某一条才进播放页播。 */
class AuthorsActivity : AppCompatActivity() {

    private lateinit var api: ApiClient
    private lateinit var list: RecyclerView
    private lateinit var state: View
    private lateinit var progress: ProgressBar
    private lateinit var message: TextView
    private lateinit var retry: Button
    private val adapter = AuthorAdapter()
    private var nextPage = 1
    private var total = 0
    private var loading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_authors)
        api = ApiClient.get(this)

        val toolbar = findViewById<androidx.appcompat.widget.Toolbar>(R.id.authorsToolbar)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.setPadding(0, statusBarHeight(), 0, 0)

        list = findViewById(R.id.authorsList)
        state = findViewById(R.id.authorsState)
        progress = findViewById(R.id.authorsProgress)
        message = findViewById(R.id.authorsMessage)
        retry = findViewById(R.id.authorsRetry)

        list.layoutManager = GridLayoutManager(this, 3)
        list.adapter = adapter
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lm = recyclerView.layoutManager as GridLayoutManager
                if (lm.findLastVisibleItemPosition() >= adapter.itemCount - 9) loadNext()
            }
        })
        retry.setOnClickListener { reload() }
        reload()
    }

    override fun onResume() {
        super.onResume()
        // 上层播放页登录过期已清 session 时，网格也别留着
        if (::api.isInitialized && SessionStore.token(this) == null) finish()
    }

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun reload() {
        nextPage = 1
        total = 0
        adapter.setItems(emptyList())
        showState(loading = true, text = "加载中…")
        loadNext()
    }

    private fun loadNext() {
        if (loading) return
        if (total > 0 && adapter.itemCount >= total) return
        loading = true
        val page = nextPage
        api.authors(keyword = null, pageIndex = page) { result ->
            runOnUiThread {
                loading = false
                result.onSuccess { authorPage ->
                    total = authorPage.total
                    nextPage = page + 1
                    adapter.appendItems(authorPage.items)
                    if (adapter.itemCount == 0) {
                        showState(loading = false, text = "还没有博主数据\n先同步一些视频吧", retry = true)
                    } else {
                        state.visibility = View.GONE
                    }
                }.onFailure { e ->
                    if ((e as? ApiException)?.unauthorized == true) {
                        SessionStore.clearSession(this)
                        Toast.makeText(this, "登录已过期，请重新登录", Toast.LENGTH_LONG).show()
                        startActivity(Intent(this, LoginActivity::class.java))
                        finish()
                    } else if (adapter.itemCount == 0) {
                        showState(loading = false, text = e.message ?: "加载失败", retry = true)
                    } else {
                        Toast.makeText(this, e.message ?: "加载失败", Toast.LENGTH_LONG).show()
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

    private inner class AuthorAdapter : RecyclerView.Adapter<AuthorAdapter.Holder>() {
        private val items = mutableListOf<AuthorItem>()

        fun setItems(newItems: List<AuthorItem>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        fun appendItems(newItems: List<AuthorItem>) {
            val known = items.mapTo(HashSet()) { it.authorId }
            val fresh = newItems.filter { known.add(it.authorId) }
            val start = items.size
            items.addAll(fresh)
            if (fresh.isNotEmpty()) notifyItemRangeInserted(start, fresh.size)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_author, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])
        override fun getItemCount(): Int = items.size

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            private val avatar: ImageView = view.findViewById(R.id.authorAvatar)
            private val name: TextView = view.findViewById(R.id.authorName)
            private val count: TextView = view.findViewById(R.id.authorCount)
            private var item: AuthorItem? = null

            init {
                view.setOnClickListener {
                    item?.let { author ->
                        val avatarUrl = author.avatarUrl.ifBlank {
                            if (author.sampleVideoId.isNotBlank()) {
                                api.avatarUrl(author.sampleVideoId)
                            } else {
                                ""
                            }
                        }
                        AuthorVideosSheet(
                            this@AuthorsActivity, api,
                            author.authorId, author.name, avatarUrl
                        ) { items, index, _, _ ->
                            // 不 finish 网格页、也不 CLEAR_TOP：新的 MainActivity
                            // 叠在网格之上（singleTop 只在栈顶时复用），返回时
                            // finish 播放页即可回到网格原滚动位置。
                            startActivity(
                                Intent(this@AuthorsActivity, MainActivity::class.java)
                                    .putExtra(MainActivity.EXTRA_AUTHOR_ID, author.authorId)
                                    .putExtra(MainActivity.EXTRA_AUTHOR_NAME, author.name)
                                    .putExtra(
                                        MainActivity.EXTRA_VIDEO_ID, items[index].id
                                    )
                                    .putExtra(MainActivity.EXTRA_FROM_AUTHORS, true)
                            )
                        }.show()
                    }
                }
            }

            fun bind(author: AuthorItem) {
                item = author
                name.text = author.name.ifBlank { "未知博主" }
                count.text = "${author.count} 个视频"
                val avatarUrl = author.avatarUrl.ifBlank {
                    if (author.sampleVideoId.isNotBlank()) api.avatarUrl(author.sampleVideoId) else ""
                }
                AvatarImage.load(avatar, avatarUrl, author.name)
            }
        }
    }
}
