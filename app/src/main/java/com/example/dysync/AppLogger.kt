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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.Date
import java.util.Locale

/**
 * 纯逻辑部分（不依赖 Android），方便单元测试：环形缓冲、敏感信息脱敏、文件轮转截尾。
 */
object LogCore {
    const val MAX_ENTRIES = 500
    const val MAX_FILE_BYTES = 512 * 1024
    const val KEEP_TAIL_BYTES = 256 * 1024

    // 密钥类键名变体：下划线/连字符/驼峰写法都要盖住（accessToken、api-key 等）
    private const val SECRET_KEYS =
        "password|passwd|pwd|token|access[-_]?token|refresh[-_]?token|" +
            "api[-_]?key|apikey|secret|client[-_]?secret|cookie|session[-_]?id"
    private val bearerRegex = Regex("""(?i)(Bearer\s+)[A-Za-z0-9\-._~+/=]+""")
    private val authHeaderRegex = Regex("""(?i)(Authorization\s*[:=]\s*)\S+""")
    // Cookie 头整行都是凭据（多对 k=v 以 ; 分隔），冒号形式整段盖掉
    private val cookieHeaderRegex = Regex("""(?i)\b(set-cookie|cookie)(\s*:\s*)[^\r\n]+""")
    private val jsonSecretRegex =
        Regex("""(?i)("(?:$SECRET_KEYS)"\s*:\s*")[^"]*(")""")
    private val kvSecretRegex =
        Regex("""(?i)\b($SECRET_KEYS)(\s*[:=]\s*)[^\s&,;]+""")
    private val jwtRegex = Regex("""eyJ[A-Za-z0-9\-_]+\.[A-Za-z0-9\-_]+\.[A-Za-z0-9\-_]+""")

    /** 脱敏：密码、token、api_key、cookie、Authorization、JWT 一律不落日志。 */
    fun redact(message: String): String {
        var out = message
        out = bearerRegex.replace(out) { "${it.groupValues[1]}***" }
        out = authHeaderRegex.replace(out) { "${it.groupValues[1]}***" }
        out = cookieHeaderRegex.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}***" }
        out = jsonSecretRegex.replace(out) { "${it.groupValues[1]}***${it.groupValues[2]}" }
        out = kvSecretRegex.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}***" }
        out = jwtRegex.replace(out, "***jwt***")
        return out
    }

    /** token 只留前 4 位用于区分会话，绝不记录完整 token。 */
    fun maskToken(token: String?): String =
        if (token.isNullOrBlank()) "(无)" else token.take(4) + "***(" + token.length + ")"

    fun formatEntry(timestamp: String, level: String, tag: String, message: String): String =
        "$timestamp $level/$tag: ${redact(message)}"

    /** 剪贴板文本上限（字符）：Binder 事务约 1MB，UTF-16 编码下留足余量。 */
    const val MAX_CLIPBOARD_CHARS = 100_000

    /**
     * 复制日志超限截尾：保留头部（环境信息）+ 尾部（最新日志），中间标注省略，
     * 避免 setPrimaryClip 抛 TransactionTooLargeException。纯逻辑，可测。
     */
    fun truncateForClipboard(text: String, maxChars: Int = MAX_CLIPBOARD_CHARS): String {
        if (text.length <= maxChars) return text
        val marker = "\n……（日志过长，中间已省略，完整日志请用分享附件）……\n"
        val headChars = minOf(2_000, maxChars / 4)
        val tailChars = (maxChars - headChars - marker.length).coerceAtLeast(0)
        // 尾部对齐到行首，避免半行
        var tail = text.takeLast(tailChars)
        val firstNewline = tail.indexOf('\n')
        if (firstNewline in 0 until tail.length - 1) tail = tail.substring(firstNewline + 1)
        return text.take(headChars) + marker + tail
    }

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
    // SimpleDateFormat 非线程安全，日志多线程打点，用 ThreadLocal 各用一份
    private val timeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    /**
     * 日志写盘单线程异步队列：log() 只入队，不在调用线程做文件 IO
     * （主线程切页打点不再同步 append/轮转掉帧）。队列有界、满时丢最旧，
     * 日志洪泛不拖垮内存。崩溃路径 logCrash 先 flush 再同步刷盘。
     */
    private val writeExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(1000),
        { r -> Thread(r, "dysync-log").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )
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
        val entry = LogCore.formatEntry(timeFormat.get()!!.format(Date()), level, tag, message)
        buffer.add(entry)
        runCatching {
            when (level) {
                "D" -> Log.d(tag, entry)
                "I" -> Log.i(tag, entry)
                "W" -> Log.w(tag, entry)
                else -> Log.e(tag, entry)
            }
        }
        writeExecutor.execute { appendToFile(entry) }
    }

    /** 等异步队列里已入队的日志写完（崩溃刷盘/导出/清空前调用）。 */
    fun flushPending(timeoutMs: Long = 2_000) {
        runCatching {
            writeExecutor.submit { }.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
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

    /** 崩溃前同步刷盘：先等异步队列写完保序，再把崩溃文本直接追加进文件。 */
    fun logCrash(thread: Thread, throwable: Throwable) {
        flushPending()
        val entry = LogCore.formatEntry(
            timeFormat.get()!!.format(Date()), "E", "Crash",
            "未捕获异常 thread=${thread.name}: ${throwable.javaClass.name}: ${throwable.message}"
        )
        buffer.add(entry)
        appendToFile(entry)
        val stack = runCatching { Log.getStackTraceString(throwable) }
            .getOrElse { throwable.stackTraceToString() }
        stack.lineSequence().forEach { line ->
            val e = LogCore.formatEntry(timeFormat.get()!!.format(Date()), "E", "Crash", line)
            buffer.add(e)
            appendToFile(e)
        }
    }

    /** 全部日志文本（优先文件内容，含上次运行；文件不可用时用内存缓冲）。 */
    fun dump(): String {
        flushPending() // 导出含刚打的日志，不漏队列里未写盘的
        val file = logFile
        val fromFile = runCatching {
            if (file != null && file.exists()) file.readText().trimEnd() else ""
        }.getOrDefault("")
        return fromFile.ifBlank { buffer.snapshot().joinToString("\n") }
    }

    fun entryCount(): Int = buffer.size()

    fun clear() {
        flushPending() // 先写完再清，避免队列里的旧日志清完又写回来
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

    /** 复制日志到剪贴板；超限自动截尾，失败返回 false 由调用方提示（不崩）。 */
    fun copyToClipboard(context: Context): Boolean = runCatching {
        val clipboard =
            context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = LogCore.truncateForClipboard(fullReport(context))
        clipboard.setPrimaryClip(ClipData.newPlainText("DysyncApp 调试日志", text))
        true
    }.onFailure { e ->
        AppLogger.e("DebugLog", "复制日志失败: ${e.message}", e)
    }.getOrDefault(false)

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
