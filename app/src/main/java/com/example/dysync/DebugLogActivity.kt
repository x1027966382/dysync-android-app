package com.example.dysync

import android.app.AlertDialog
import android.os.Bundle
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** 调试日志查看页：等宽字体、可选中复制，打开自动滚到底部（最新在底部）。 */
class DebugLogActivity : AppCompatActivity() {

    private lateinit var scroll: ScrollView
    private lateinit var text: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_debug_log)
        scroll = findViewById(R.id.debugLogScroll)
        text = findViewById(R.id.debugLogText)

        findViewById<Button>(R.id.debugLogCopy).setOnClickListener {
            val ok = DebugLogExport.copyToClipboard(this)
            Toast.makeText(
                this,
                if (ok) "日志已复制，可直接粘贴发送" else "复制失败，可改用分享日志",
                Toast.LENGTH_SHORT
            ).show()
        }
        findViewById<Button>(R.id.debugLogShare).setOnClickListener {
            DebugLogExport.share(this)
        }
        findViewById<Button>(R.id.debugLogClear).setOnClickListener { confirmClear() }
        findViewById<Button>(R.id.debugLogRefresh).setOnClickListener { refresh() }

        refresh()
    }

    private fun refresh() {
        val dump = AppLogger.dump()
        text.text = if (dump.isBlank()) "（暂无日志）" else dump
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("清空调试日志？")
            .setMessage("内存与文件中的日志都会被删除，无法恢复。")
            .setPositiveButton("清空") { _, _ ->
                AppLogger.clear()
                refresh()
                Toast.makeText(this, "日志已清空", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
