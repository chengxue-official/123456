package com.houg.tv.util

import android.os.Handler
import android.os.Looper

/**
 * 主线程卡死看门狗：给「闪退」补上唯一能落盘的一类证据。
 *
 * 进程被 ANR 杀掉时不会走 UncaughtExceptionHandler，用户只会上报「闪退」，而日志里
 * 干干净净什么都没有（线上 17 份用户日志全部如此）。这里每 1s 往主线程塞一个空
 * Runnable：只要 Looper 还在转就会执行；连续 [STUCK_MS] 没执行就说明主线程被同步
 * 网络/IO 卡住了，立刻把主线程栈写进日志文件。只取证，不干预运行。
 */
object MainThreadWatchdog {

    private const val TAG = "Watchdog"
    private const val TICK_MS = 1_000L
    private const val STUCK_MS = 8_000L
    private const val REPORT_INTERVAL_MS = 60_000L

    private var started = false
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var lastBeatAt = 0L

    @Volatile
    private var startedAt = 0L

    fun watch() {
        if (started) return
        started = true
        startedAt = System.currentTimeMillis()
        lastBeatAt = startedAt
        beat()
        val t = Thread({
            var lastReport = 0L
            while (true) {
                try {
                    Thread.sleep(TICK_MS)
                    val idle = System.currentTimeMillis() - lastBeatAt
                    if (idle >= STUCK_MS && System.currentTimeMillis() - lastReport >= REPORT_INTERVAL_MS) {
                        lastReport = System.currentTimeMillis()
                        report(idle)
                    }
                } catch (_: Throwable) {
                }
            }
        }, "hg-watchdog")
        t.isDaemon = true
        t.start()
    }

    private fun beat() {
        handler.post {
            lastBeatAt = System.currentTimeMillis()
            beat()
        }
    }

    private fun report(idle: Long) {
        try {
            val sb = StringBuilder()
            val uptime = System.currentTimeMillis() - startedAt
            sb.append("[WD] 主线程停滞 ").append(idle).append("ms（进程已运行 ").append(uptime).append("ms）")
            sb.append("\n[WD] 主线程栈:\n")
            Looper.getMainLooper().thread.stackTrace.take(30).forEach {
                sb.append("[WD]     at ").append(it).append('\n')
            }
            // 双写：文件日志（用户上传用）+ logcat（连不上设备的现场只能靠用户截屏，
            // 但 adb 可查的场景必须有可见痕迹，否则「看门狗在跑」这件事无法自证）
            android.util.Log.w(TAG, sb.toString())
            AppLog.e(TAG, sb.toString(), null)
        } catch (_: Throwable) {
        }
    }
}
