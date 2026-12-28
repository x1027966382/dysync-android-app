package com.example.dysync

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import coil.dispose
import coil.load
import java.util.concurrent.ConcurrentHashMap
import coil.transform.CircleCropTransformation
import kotlin.math.abs

/**
 * 博主头像加载：失败/无地址时显示首字占位图，不再留一个空圈。
 * （bridge 旧版曾把上游 SPA 网页当头像图片缓存，Coil 解码失败就是空白；
 * 服务端修复后 App 这边也兜底，并靠头像 URL 的版本参数绕开旧缓存。）
 */
object AvatarImage {

    private val palette = intArrayOf(
        0xFFFE2C55.toInt(), 0xFF25F4EE.toInt(), 0xFF7C4DFF.toInt(),
        0xFF00BFA5.toInt(), 0xFFFF9100.toInt(), 0xFF2979FF.toInt(),
        0xFFC51162.toInt(), 0xFF64DD17.toInt()
    )

    /** 博主名首字（跳过 @ 与空白）；空名用「博」。纯逻辑，可测。 */
    fun initialOf(name: String): String {
        val cleaned = name.trim().trimStart('@').trim()
        return if (cleaned.isEmpty()) "博" else cleaned.first().toString()
    }

    /** 按名字稳定取色，同一博主每次颜色一致。纯逻辑，可测。 */
    fun colorIndexOf(name: String): Int =
        abs(name.trim().hashCode()) % palette.size

    /** 占位图缓存：按 首字+颜色 缓存 Bitmap，bind 不再每次新建（同首字同色共用一张）。 */
    private val placeholderCache = ConcurrentHashMap<String, Bitmap>()
    private const val PLACEHOLDER_CACHE_MAX = 256

    fun placeholder(view: ImageView, name: String): Drawable {
        val initial = initialOf(name)
        val colorIndex = colorIndexOf(name)
        val bitmap = placeholderCache.getOrPut("$initial#$colorIndex") {
            if (placeholderCache.size >= PLACEHOLDER_CACHE_MAX) placeholderCache.clear()
            drawPlaceholder(initial, palette[colorIndex])
        }
        // Drawable 每次新建（绑当前 resources），Bitmap 共用缓存不回收
        return BitmapDrawable(view.resources, bitmap)
    }

    private fun drawPlaceholder(initial: String, color: Int): Bitmap {
        val size = 144
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = color
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.color = Color.WHITE
        paint.textSize = size * 0.44f
        paint.textAlign = Paint.Align.CENTER
        val metrics = paint.fontMetrics
        val baseline = size / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(initial, size / 2f, baseline, paint)
        return bitmap
    }

    /** 条目回收时调用：取消在途头像请求，避免回填到已复用的 View。 */
    fun unbind(view: ImageView) {
        view.dispose()
    }

    /** 加载头像；[url] 为空或加载失败都显示首字占位。 */
    fun load(view: ImageView, url: String, name: String) {
        val fallback = placeholder(view, name)
        if (url.isBlank()) {
            view.setImageDrawable(fallback)
            return
        }
        view.load(url) {
            placeholder(fallback)
            error(fallback)
            transformations(CircleCropTransformation())
        }
    }
}
