package com.example.dysync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 纯逻辑部分（不依赖 Android），方便单元测试：环形缓冲、敏感信息脱敏、文件轮转截尾。
 */
object LogCore {
    const val MAX_ENTRIES = 500
    const val MAX_FILE_BYTES = 512 * 1024
    const val KEEP_TAIL_BYTES = 256 * 1024

    private val bearerRegex = Regex("""(?i)(Bearer\s+)[A-Za-z0-9\-._~+/=]+""")
    private val authHeaderRegex = Regex("""(?i)(Authorization\s*[:=]\s*)\S+""")
    private val jsonSecretRegex =
        Regex("""(?i)("(?:password|token|access_token|refresh_token)"\s*:\s*")[^"]*(")""")
    private val kvSecretRegex =
        Regex("""(?i)\b(password|token|access_token|refresh_token)=[^\s&,;]+""")
    private val jwtRegex = Regex("""eyJ[A-Za-z0-9\-_]+\.[A-Za-z0-9\-_]+\.[A-Za-z0-9\-_]+""")

    /** 脱敏：密码、token、Authorization、JWT 一律不落日志。 */
    fun redact(message: String): String {
        var out = message
        out = bearerRegex.replace(out) { "${it.groupValues[1]}***" }
        out = authHeaderRegex.replace(out) { "${it.groupValues[1]}***" }
        out = jsonSecretRegex.replace(out) { "${it.groupValues[1]}***${it.groupValues[2]}" }
        out = kvSecretRegex.replace(out) { "${it.groupValues[1]}=***" }
        out = jwtRegex.replace(out, "***jwt***")
        return out
    }

    /** token 只留前 4 位用于区分会话，绝不记录完整 token。 */
    fun maskToken(token: String?): String =
        if (token.isNullOrBlank()) "(无)" else token.take(4) + "***(" + token.length + ")"

    fun formatEntry(timestamp: String, level: String, tag: String, message: String): String =
        "$timestamp $level/$tag: ${redact(message)}"

    /** 超过上限时保留尾部，并对齐到行首，避免半行。 */
    fun tailForRotation(content: String, keepBytes: Int = KEEP_TAIL_BYTES): String {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size <= keepBytes) return content
        var start = bytes.size - keepBytes
        while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
        if (start < bytes.size) start++ // 跳过换行本身
        return String(bytes, start, bytes.size - start, Charsets.UTF_8)
    }
}

/** 线程安全的环形缓冲，只保留最近 [capacity] 条。 */
class LogRingBuffer(private val capacity: Int = LogCore.MAX_ENTRIES) {
    private val entries = ArrayDeque<String>()

    @Synchronized
    fun add(entry: String) {
        entries.addLast(entry)
        while (entries.size > capacity) entries.removeFirst()
    }

    @Synchronized
    fun snapshot(): List<String> = entries.toList()

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun size(): Int = entries.size
}

/**
 * App 调试日志：内存环形缓冲 + 内部存储文件（filesDir/debug.log，约 512KB 轮转）。
 * 设置页可查看/复制/分享，用户遇到问题可直接把日志发给开发者。
 * 严禁记录密码与完整 token，所有消息都会先脱敏。
 */
object AppLogger {
    private val buffer = LogRingBuffer()
    private val lock = Any()
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile private var logFile: File? = null
    @Volatile private var initialized = false

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            initialized = true
            val file = File(context.filesDir, "debug.log")
            logFile = file
            // 把上次运行（包括崩溃前）的日志尾部载入缓冲，重启后仍能复制
            runCatching {
                if (file.exists()) {
                    file.readLines().takeLast(LogCore.MAX_ENTRIES)
                        .forEach { if (it.isNotBlank()) buffer.add(it) }
                }
            }
        }
    }

    fun d(tag: String, message: String) = log("D", tag, message)
    fun i(tag: String, message: String) = log("I", tag, message)
    fun w(tag: String, message: String) = log("W", tag, message)
    fun e(tag: String, message: String, throwable: Throwable? = null) {
        log("E", tag, message)
        throwable?.let { log("E", tag, Log.getStackTraceString(it)) }
    }

    private fun log(level: String, tag: String, message: String) {
        val entry = LogCore.formatEntry(timeFormat.format(Date()), level, tag, message)
        buffer.add(entry)
        runCatching {
            when (level) {
                "D" -> Log.d(tag, entry)
                "I" -> Log.i(tag, entry)
                "W" -> Log.w(tag, entry)
                else -> Log.e(tag, entry)
            }
        }
        appendToFile(entry)
    }

    private fun appendToFile(entry: String) {
        val file = logFile ?: return
        synchronized(lock) {
            runCatching {
                if (file.exists() && file.length() > LogCore.MAX_FILE_BYTES) {
                    val tail = LogCore.tailForRotation(file.readText())
                    file.writeText(tail)
                }
                file.appendText(entry + "\n")
            }
        }
    }

    /** 崩溃前同步刷盘：把整段文本直接追加进文件。 */
    fun logCrash(thread: Thread, throwable: Throwable) {
        val entry = LogCore.formatEntry(
            timeFormat.format(Date()), "E", "Crash",
            "未捕获异常 thread=${thread.name}: ${throwable.javaClass.name}: ${throwable.message}"
        )
        buffer.add(entry)
        appendToFile(entry)
        val stack = runCatching { Log.getStackTraceString(throwable) }
            .getOrElse { throwable.stackTraceToString() }
        stack.lineSequence().forEach { line ->
            val e = LogCore.formatEntry(timeFormat.format(Date()), "E", "Crash", line)
            buffer.add(e)
            appendToFile(e)
        }
    }

    /** 全部日志文本（优先文件内容，含上次运行；文件不可用时用内存缓冲）。 */
    fun dump(): String {
        val file = logFile
        val fromFile = runCatching {
            if (file != null && file.exists()) file.readText().trimEnd() else ""
        }.getOrDefault("")
        return fromFile.ifBlank { buffer.snapshot().joinToString("\n") }
    }

    fun entryCount(): Int = buffer.size()

    fun clear() {
        buffer.clear()
        synchronized(lock) {
            runCatching { logFile?.writeText("") }
        }
        i("DebugLog", "日志已清空")
    }
}

/** 复制/分享日志时附带的环境信息头，方便定位问题。 */
object DebugLogExport {

    fun header(context: Context): String {
        val version = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            "${info.versionName} (${info.versionCode})"
        }.getOrDefault("未知")
        val baseUrl = SessionStore.baseUrl(context)
        val mode = SessionStore.serverMode(context, baseUrl)
        val legacy = SessionStore.isLegacyServer(context, baseUrl)
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        return buildString {
            appendLine("=== DysyncApp 调试日志 ===")
            appendLine("时间: $time")
            appendLine("App 版本: $version")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("设备: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("服务器: $baseUrl")
            appendLine("服务器模式: ${mode.label}")
            if (mode == ServerMode.DIRECT) {
                appendLine("旧版服务端兼容模式: ${if (legacy) "是" else "否"}")
            }
            appendLine("账号: ${SessionStore.userName(context) ?: "未登录"}")
            appendLine("==========================")
        }
    }

    fun fullReport(context: Context): String = header(context) + "\n" + AppLogger.dump()

    fun copyToClipboard(context: Context) {
        val clipboard =
            context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DysyncApp 调试日志", fullReport(context)))
    }

    fun share(context: Context) {
        // 日志全文可达数百 KB，直接塞 EXTRA_TEXT 会超 Binder 事务上限抛
        // TransactionTooLargeException，点分享直接崩回桌面。改为写缓存文件、
        // 经 FileProvider 以附件分享（与复制功能区分，文本只带一句说明）。
        runCatching {
            val dir = File(context.cacheDir, "shared").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = File(dir, "dysync-log-$stamp.txt")
            file.writeText(fullReport(context))
            val uri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "DysyncApp 调试日志")
                putExtra(Intent.EXTRA_TEXT, "DysyncApp 调试日志见附件")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "分享调试日志"))
        }.onFailure { e ->
            AppLogger.e("DebugLog", "分享日志失败: ${e.message}", e)
            Toast.makeText(
                context, "分享失败：${e.message ?: "未知错误"}，可改用复制日志",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
