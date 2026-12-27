package com.example.dysync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetDialog

/**
 * MainActivity 拆分：视频详情弹层与博主列表弹层（纯搬移，逻辑不变）。
 * 以扩展函数形式访问 Activity 的 internal 成员，MainActivity 只负责组装协调。
 */

/**
 * 弹博主视频列表。underDialog 非空时（从详情页进来）详情不关、压在弹层下面，
 * 返回/关闭弹层先回详情；点选播放时才把详情一起关掉。
 */
internal fun MainActivity.showAuthorSheet(item: FeedItem, underDialog: BottomSheetDialog?) {
    if (item.authorId.isBlank()) {
        Toast.makeText(this, "这位博主没有可用的 ID", Toast.LENGTH_SHORT).show()
        return
    }
    AuthorVideosSheet(
        this, api, item.authorId, item.author,
        item.avatarUrl.ifBlank { api.avatarUrl(item.id) }
    ) { items, index, authorTotal, authorNextPage ->
        underDialog?.dismiss()
        playAuthorSelection(item, items, index, authorTotal, authorNextPage)
    }.show()
}

internal fun MainActivity.showVideoDetail(item: FeedItem) {
    val dialog = BottomSheetDialog(this)
    val view = layoutInflater.inflate(R.layout.dialog_video_detail, null)
    dialog.setContentView(view)
    view.findViewById<TextView>(R.id.detailTitle).text =
        item.title.ifBlank { "（无标题）" }
    val playerDurationMs =
        if (adapter.itemAt(currentPosition)?.id == item.id && players.isNotEmpty()) {
            currentPlayer.duration
        } else {
            0L
        }
    val container = view.findViewById<LinearLayout>(R.id.detailRows)
    var detailItem = item
    fillDetailRows(container, item, playerDurationMs) { category ->
        dialog.dismiss()
        applyCategoryFromDetail(category)
    }
    // bridge 模式再拉一次详情接口补全字段（标签/收藏夹/宽高/时长）
    if (api.isBridge) {
        api.videoDetail(item.id) { result ->
            runOnUiThread {
                result.onSuccess { detail ->
                    detailItem = detail
                    if (dialog.isShowing) {
                        view.findViewById<TextView>(R.id.detailTitle).text =
                            detail.title.ifBlank { "（无标题）" }
                        fillDetailRows(container, detail, playerDurationMs) { category ->
                            dialog.dismiss()
                            applyCategoryFromDetail(category)
                        }
                    }
                }.onFailure { e ->
                    AppLogger.w("Feed", "视频详情接口失败 id=${item.id}: ${e.message}")
                }
            }
        }
    }
    view.findViewById<View>(R.id.detailCopyTitle).setOnClickListener {
        copyToClipboard("视频标题", detailItem.title)
    }
    view.findViewById<View>(R.id.detailCopyId).setOnClickListener {
        copyToClipboard("视频ID", detailItem.id)
    }
    view.findViewById<View>(R.id.detailDownload).setOnClickListener {
        dialog.dismiss()
        onDownload(item)
    }
    val authorButton = view.findViewById<View>(R.id.detailAuthor)
    if (item.authorId.isBlank()) {
        authorButton.visibility = View.GONE
    } else {
        authorButton.setOnClickListener {
            // 详情不关：博主列表弹层叠在上面，返回先回详情
            showAuthorSheet(item, underDialog = dialog)
        }
    }
    dialog.show()
}

internal fun MainActivity.fillDetailRows(
    container: LinearLayout,
    item: FeedItem,
    playerDurationMs: Long,
    onCategoryClick: (String) -> Unit = {}
) {
    container.removeAllViews()
    val durationMs = if (item.durationMs > 0) item.durationMs else playerDurationMs
    val resolution = when {
        item.width > 0 && item.height > 0 -> "${item.width}x${item.height}"
        else -> item.resolution.ifBlank { "未知" }
    }
    val rows = mutableListOf(
        "博主" to item.author.ifBlank { "未知" },
        "分类" to item.typeName.ifBlank { "未知" }
    )
    if (item.category.isNotBlank()) rows.add("风格" to item.category)
    if (item.cateName.isNotBlank()) rows.add("收藏夹/合集" to item.cateName)
    if (item.tags.isNotEmpty()) rows.add("标签" to item.tags.joinToString("、"))
    rows += listOf(
        "类型" to if (item.isImagePost) "图文合成视频" else "视频",
        "发布时间" to DetailFormat.dateTime(item.createTime),
        "同步时间" to DetailFormat.dateTime(item.syncTime),
        "分辨率" to resolution,
        "实际解码" to if (diagnosticsItemId == item.id) {
            currentDiagnostics?.formatLine() ?: "未知"
        } else {
            "未播放"
        },
        "时长" to DetailFormat.duration(durationMs),
        "文件大小" to DetailFormat.fileSize(item.fileSize),
        "视频ID" to item.id
    )
    rows.forEach { (label, value) ->
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 6, 0, 6)
        }
        row.addView(TextView(this).apply {
            text = label
            setTextColor(0xFF9E9E9E.toInt())
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(dpOf(96), LinearLayout.LayoutParams.WRAP_CONTENT)
        })
        row.addView(TextView(this).apply {
            val isCategory = label == "风格"
            text = if (isCategory) "$value  ›" else value
            setTextColor(if (isCategory) 0xFFFE2C55.toInt() else 0xFFFFFFFF.toInt())
            textSize = 13f
            setTextIsSelectable(!isCategory)
            if (isCategory) {
                setOnClickListener { onCategoryClick(value) }
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        container.addView(row)
    }
}

internal fun MainActivity.dpOf(v: Int): Int = (v * resources.displayMetrics.density).toInt()

internal fun MainActivity.copyToClipboard(label: String, text: String) {
    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(this, "已复制$label", Toast.LENGTH_SHORT).show()
}
