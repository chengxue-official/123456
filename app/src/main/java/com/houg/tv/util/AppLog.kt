package com.houg.tv.util

import android.content.Context
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.FileReader
import java.io.FileWriter
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 日志存储：
 * 1. 进程内环形缓冲（上限 [MAX] 条）——日志页展示用，避免低端电视 TextView 渲染过多行；
 * 2. 文件全量持久化（[attach] 后开启）——跨启动保留、自动轮转，上传/分享用。
 * 兼容 API 21：仅 java.io/java.text/java.util。
 */
object AppLog {

    /** 内存缓冲上限（页面展示用） */
    private const val MAX = 200

    /**
     * 单个日志文件字符上限，超过轮转到 applog-old.txt（保留两代）。
     *
     * <p>2026-10-26 从 30k 提到 100k：线上 VIDAA 电视排查「该集未开放免费观看」时，
     * 30k 只够装播放阶段，启动/注册段全被轮掉，设备注册失败的关键报错丢失、只能靠猜。
     * 两代合计 ~200k 字符（中文按 UTF-8 最大 ~500KB），远低于日志上传的 900KB 上限
     * （edge-functions/api/log.js MAX_BYTES），不会撑爆接口。
     */
    private const val FILE_MAX_CHARS = 100_000

    private val buffer = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val lock = Any()

    /** 接口信息快照（供 LogActivity 展示） */
    @Volatile var baseUrl: String = ""
    @Volatile var deviceId: String = ""
    @Volatile var iid: String = ""
    @Volatile var lastGorgon: String = ""

    private var logDir: File? = null
    private var writer: BufferedWriter? = null
    private var fileChars = 0

    /** 跨进程互斥用的锁文件（主进程轮转/清空、子进程追加，都抢这一把）。 */
    private const val LOCK_NAME = ".applog.lock"

    /** 统一给「签名子进程 / metasec」相关打点用的 tag（线上按 `MetasecPort: HgSigner` 检索）。 */
    private const val SIGNER_TAG = "MetasecPort"

    /** 第二个进程（:signer）追加模式；为 true 时本进程不持有 writer、不轮转。 */
    @Volatile
    private var secondary = false

    /** 子进程追加目录（与主进程同一个 filesDir/logs）。 */
    private var secDir: File? = null

    /** 子进程进程内串行锁（跨进程靠 [withLogFileLock]）。 */
    private val secLock = Any()

    /**
     * 在 Application.onCreate 里调用，开启文件持久化，并写一行启动分隔标记。
     * 必须在第一笔日志之前调用；失败（磁盘异常）时自动降级为纯内存模式。
     */
    fun attach(context: Context) {
        synchronized(lock) {
            try {
                val dir = File(context.filesDir, "logs").apply { mkdirs() }
                logDir = dir
                val cur = File(dir, "applog.txt")
                fileChars = if (cur.exists()) try { readFile(cur).length } catch (e: Exception) { 0 } else 0
                val w = BufferedWriter(FileWriter(cur, true))
                val mark = "\n===== 启动 " + dayFmt.format(Date()) + " =====\n"
                w.write(mark)
                w.flush()
                fileChars += mark.length
                writer = w
            } catch (e: Exception) {
                writer = null
            }
        }
    }

    /**
     * 第二个进程（当前只有 `:signer`）的安全追加模式。
     *
     * <p>为什么需要：`:signer` 里 TvApplication.onCreate 直接 return，[attach] 从未执行，
     * 于是 MetasecSigner.log() 只写 android.util.Log，而线上只能拿到上传的 applog.txt、
     * 没有 logcat —— 2.1.6.4(220) 真机日志里连一行 metasec 初始化都没有，子进程崩在哪一步
     * 完全无痕。
     *
     * <p>为什么不复用 [attach]：那套是「进程内内存缓冲 + BufferedWriter + 100k 字符轮转」，
     * 轮转要 rename/delete applog.txt。两个进程同时动同一个文件会互相把对方正在写的 inode
     * 抽走。所以子进程只做最笨的事：**每行一次 O_APPEND 追加，写完就关**，不缓冲、不轮转、
     * 不 rename/delete/截断；写之前与主进程的轮转抢同一把文件锁（[withLogFileLock]）。
     *
     * <p>文件结构保持不变（还是 `filesDir/logs/applog.txt`），所以 LogUploader 与上传链路
     * 一行都不用改。
     */
    fun attachSecondary(context: Context) {
        synchronized(lock) {
            try {
                val dir = File(context.filesDir, "logs").apply { mkdirs() }
                logDir = dir
                secDir = dir
                // 明确：子进程不持有主进程那套 BufferedWriter / 轮转计数
                writer = null
                fileChars = 0
                secondary = true
                writeSecondaryRaw("\n===== 子进程启动 " + dayFmt.format(Date()) + " =====\n", false)
            } catch (e: Exception) {
                secondary = false
            }
        }
    }

    /** 当前进程位数（32/64）。metasec 的原生库按 ABI 分发，线上排障必须先看这个。 */
    fun abiBits(): Int {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 23 && android.os.Process.is64Bit()) 64 else 32
        } catch (t: Throwable) {
            32
        }
    }

    /**
     * metasec / 签名子进程的关键打点入口。
     *
     * <p>正文由调用方以 `HgSigner ` 开头（保持 `时间 [D] tag: msg` 的行文法不变，
     * 其它 agent 按前缀匹配的解析脚本不受影响）。
     */
    fun signer(msg: String) = append("D", SIGNER_TAG, msg)

    /**
     * 「崩溃前最后一行」哨兵：同步落盘（write + flush + fsync）。
     *
     * <p>进 native 签名前先写这一行，native 段 SIGSEGV 把进程带走后，这行仍在文件里，
     * 下一次上传就能看出断在第几次签名的哪一步。只有这种少数位置用 fsync，避免拖慢签名。
     */
    fun signerSentinel(msg: String) {
        if (secondary) {
            writeSecondaryRaw("${fmt.format(Date())} [D] $SIGNER_TAG: $msg\n", true)
        } else {
            // 主进程内签名（bench / 旧路径）：退化成普通追加，writeLine 本身也 flush
            append("D", SIGNER_TAG, msg)
        }
    }

    fun d(tag: String, msg: String) = append("D", tag, msg)

    fun e(tag: String, msg: String, t: Throwable?) {
        var detail = ""
        if (t != null) {
            detail = " | " + t.javaClass.name
            t.message?.takeIf { it.isNotEmpty() }?.let { detail += ": " + it }
            // 堆栈前 3 帧定位到文件:行号。线上 Android 5.1 大量异常无 message
            //（NPE），或只剩 lambda 类名（NoClassDefFoundError），只有类名无法
            // 定位代码位置——必须带行号才能从一份 Blob 日志定根因。
            try {
                val frames = t.stackTrace
                var taken = 0
                for (st in frames) {
                    if (taken >= 3) break
                    if (st.isNativeMethod) continue
                    val frame = " @ " + st.className + "." + st.methodName +
                            "(" + st.fileName + ":" + st.lineNumber + ")"
                    detail += frame
                    taken++
                }
            } catch (ignored: Throwable) {
                // 堆栈不可用时不影响主消息
            }
            t.cause?.let { c ->
                detail += " <= " + c.javaClass.name
                c.message?.takeIf { it.isNotEmpty() }?.let { detail += ": " + it }
            }
        }
        append("E", tag, msg + detail)
    }

    fun setInterfaceInfo(base: String, dev: String, install: String) {
        baseUrl = base
        deviceId = dev
        iid = install
    }

    /** 内存缓冲（页面展示用）。 */
    fun dump(): String = synchronized(lock) { buffer.joinToString("\n") }

    /**
     * 全量日志：applog-old.txt + applog.txt 拼接（跨启动、含全部轮转内容）。
     * 未 attach 或读文件失败时降级为内存缓冲。
     */
    fun dumpFile(): String {
        val dir = logDir ?: return dump()
        return try {
            val sb = StringBuilder()
            val old = File(dir, "applog-old.txt")
            if (old.exists()) sb.append(readFile(old))
            val cur = File(dir, "applog.txt")
            if (cur.exists()) sb.append(readFile(cur))
            if (sb.isEmpty()) dump() else sb.toString()
        } catch (e: Exception) {
            dump()
        }
    }

    /** 清空内存缓冲与全部日志文件（轮转文件一并删除）。 */
    fun clear() {
        synchronized(lock) {
            buffer.clear()
            closeWriterQuietly()
            val dir = logDir
            if (dir != null) {
                // 删文件同样要与子进程的追加互斥
                withLogFileLock {
                    File(dir, "applog-old.txt").delete()
                    File(dir, "applog.txt").delete()
                }
            }
            fileChars = 0
            reopenWriter(dir)
        }
    }

    private fun append(level: String, tag: String, msg: String) {
        val line = "${fmt.format(Date())} [$level] $tag: $msg"
        // 子进程：没有主进程那套缓冲/轮转，只做单行 O_APPEND（见 attachSecondary）
        if (secondary) {
            writeSecondaryRaw(line + "\n", false)
            return
        }
        synchronized(lock) {
            buffer.add(line)
            while (buffer.size > MAX) buffer.pollFirst()
            writeLine(line)
        }
    }

    /** 追加写入文件并按需轮转；磁盘异常静默降级（不影响内存缓冲）。 */
    private fun writeLine(line: String) {
        val w = writer ?: return
        try {
            w.write(line)
            w.write("\n")
            w.flush()
            fileChars += line.length + 1
            if (fileChars >= FILE_MAX_CHARS) rotate()
        } catch (e: Exception) {
            // 磁盘异常：关闭写句柄，后续日志仅保留在内存
            closeWriterQuietly()
        }
    }

    /** 轮转：applog.txt → applog-old.txt（覆盖旧 old），新开当前文件。 */
    private fun rotate() {
        closeWriterQuietly()
        val dir = logDir
        if (dir == null) {
            writer = null
            return
        }
        val cur = File(dir, "applog.txt")
        val old = File(dir, "applog-old.txt")
        // 与 :signer 子进程的追加互斥：子进程每行写之前都要先拿这把锁，
        // 所以改名/删除时不会有人正往里写，子进程的行也不会写进被抽走的 inode。
        withLogFileLock {
            old.delete()
            if (!cur.renameTo(old)) {
                // 轮转失败（被占用等）：截断当前文件重写，丢历史保可用
                cur.delete()
            }
        }
        fileChars = 0
        reopenWriter(dir)
    }

    private fun reopenWriter(dir: File?) {
        writer = if (dir != null) {
            try {
                BufferedWriter(FileWriter(File(dir, "applog.txt"), true))
            } catch (e: Exception) {
                null
            }
        } else null
    }

    private fun closeWriterQuietly() {
        try {
            writer?.close()
        } catch (e: Exception) {
        }
        writer = null
    }

    /**
     * 子进程单行追加：**每行重开一次文件**，所以永远落在「当前的」applog.txt 上，
     * 不会粘在已被主进程轮转改名/删除的 inode 上（那种情况下写进去等于丢日志）。
     *
     * @param sync 是否 fsync（只有崩溃哨兵需要，进程崩溃本身只需内核收下数据）
     */
    private fun writeSecondaryRaw(raw: String, sync: Boolean): Boolean {
        val dir = secDir ?: return false
        return try {
            synchronized(secLock) {
                withLogFileLock {
                    var fos: FileOutputStream? = null
                    try {
                        fos = FileOutputStream(File(dir, "applog.txt"), true)
                        fos.write(raw.toByteArray(Charsets.UTF_8))
                        fos.flush()
                        if (sync) {
                            try {
                                fos.fd.sync()
                            } catch (ignored: Exception) {
                            }
                        }
                    } finally {
                        try {
                            fos?.close()
                        } catch (ignored: Exception) {
                        }
                    }
                }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 跨进程互斥：主进程轮转/清空、子进程追加，都先抢 `logs/.applog.lock` 的排他锁。
     *
     * <p>拿不到锁（个别存储不支持 fcntl 锁、或锁文件建不出来）就退化为无锁执行：
     * O_APPEND 保证单次 write 原子追加，退化的代价只是极窄的「写入时正好被轮转」窗口。
     */
    private inline fun withLogFileLock(crossinline block: () -> Unit) {
        val dir = logDir
        if (dir == null) {
            block()
            return
        }
        var ch: FileChannel? = null
        var lk: FileLock? = null
        try {
            ch = FileOutputStream(File(dir, LOCK_NAME), true).channel
            lk = try {
                ch.lock()
            } catch (t: Throwable) {
                null
            }
        } catch (t: Throwable) {
            lk = null
        }
        try {
            block()
        } finally {
            try {
                lk?.release()
            } catch (ignored: Throwable) {
            }
            try {
                ch?.close()
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun readFile(f: File): String = BufferedReader(FileReader(f)).use { it.readText() }
}
