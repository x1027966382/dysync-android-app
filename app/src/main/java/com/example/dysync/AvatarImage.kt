package com.example.dysync

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import coil.load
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

    fun placeholder(view: ImageView, name: String): Drawable {
        val size = 144
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = palette[colorIndexOf(name)]
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.color = Color.WHITE
        paint.textSize = size * 0.44f
        paint.textAlign = Paint.Align.CENTER
        val metrics = paint.fontMetrics
        val baseline = size / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(initialOf(name), size / 2f, baseline, paint)
        return BitmapDrawable(view.resources, bitmap)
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
