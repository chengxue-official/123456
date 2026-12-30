package com.houg.tv.sign.metasec

import android.content.Context
import android.util.Log
import com.houg.tv.util.AppLog
import java.io.File
import java.io.FileOutputStream

/**
 * 把内置的官方 metasec settings 容器写入本 App 私有目录，供 native mssdk 在 init 时读取。
 * 缺这个容器时 getToken()==null、Medusa 短档(~851B)，取流 200 空体；
 * 写入后 Medusa 长档(~908B)、取流正常。必须在 MetasecSigner.init() 之前调用。
 *
 * 2026-12-30（2.1.7.2 修正）：只补缺键 + 修空值/过短 sdi；非空的 sdi 是 native 按本机
 * 身份刷新出的有效值，绝不覆盖。旧逻辑「非空但 != asset 也覆盖」在 native 每次刷新 sdi 后
 * 都把容器改回 asset 并置 pendingReset → 每次取流杀一次 :signer（MiTV-ANSP0 实测）。
 * 现在只有真写了盘才置 pendingReset，由 MetasecIso 统一在 bind 前一次性重读快照。
 */
object MetasecSettingsInstaller {
    private const val TAG = "MetasecPort"
    private const val MAIN_BLOB = ".mss_442656d8b09bcb0a6e6ee93f4b7b1e09ea93796b"
    private const val MAIN_BLOB_FALLBACK_SIZE = 177951L
    private const val SETTINGS_XML = "d8b674543fc0b023b69f6a3f5a0f287d458ea204.xml"
    private const val ASSET_DIR = "metasec/settings"

    /**
     * 缺失或为空才补的 4 个键：都是 native getToken() 的输入，
     * 空值等价于「没有」（native 看到键名在就不再重新生成）。
     *
     * 注意：**非空值绝不覆盖**。native 运行期会按当前设备刷新 `8662-0-sdi`，
     * 旧逻辑「与 asset 不同就覆盖」把设备自己的 sdi 反复改回别的机器的 sdi，
     * 每次都触发一次 :signer 退出重读（MiTV-ANSP0 实测每次取流都在杀子进程）。
     */
    private val REPAIR_KEYS = arrayOf(
        "8662-0-sdi",
        "8662-0-risk_app_key_cache",
        "ptmr",
        "cb_value"
    )

    /** sdi 正常是一长串 hex（asset 为 72 字符）；短到不成形才算坏值。 */
    private const val SDI_MIN_LEN = 32

    /** 容器已健康时的复检节流：每次取流都读一遍 xml + asset 只会刷日志和抢 IO。 */
    private const val HEALTHY_RECHECK_MS = 60_000L

    @Volatile
    private var lastHealthyAt = 0L

    @Volatile
    private var loggedHealthy = false

    /** `<string name="k">v</string>` 的单条目形态：容器值是 hex/base64，值里不含 '<' / '&'。 */
    private val ENTRY_RE = Regex("<string name=\"([^\"]+)\"[^>]*>([^<]*)</string>")

    private val ML_FILES = arrayOf(
        ".msp_092fde7a53a0274594af0984c7830fc0c13dc8bd",
        ".msp_589c22335a381f122d129225f5c0ba3056ed5811",
        ".mss_2fc7f1452374b6e341d67717f032abbe0da0f4a6",
        ".mss_442656d8b09bcb0a6e6ee93f4b7b1e09ea93796b",
        ".mss_64750e04a9a148327d6c1be46d348587266888df",
        ".mss_9b8ed9956d7e60469912dd239a0251f93cd1e80d",
        ".msf3_2d380627968775a593c3e8b8d72b10a47c3cddbe",
        ".msf3_42e46a1b374860cbbbd6ef4bf245b713ea326bcc",
        ".msf3_6c818dea4962e336261cfeec68976edb44f5846f",
        ".msf3_860ee5b3eb02ae1dbfa3c3edad4209d82af48c75",
        ".msf3_a2c1fbad8731da75423eb57599985db945e7c6da",
        ".msf3_d270e330f74551dd945fdcc89324fa5922bccfb8",
        ".msf3_dbbb89b204134a1cfdf05fa9b4a681c06052ae21",
        ".msf3_fce7d408bfb0e915d002539a7abd511a745391bb",
        ".msfs_54a6b02d1bd289e7eb0cba94533bb2eae398ab19",
        ".msfs_9893091c6eb67fa4460195bc94948f551762e3ff",
        ".msfs_a27c9590f849a233578fe59080a95524e510f402"
    )

    /**
     * 本进程内是否发生过容器重写（repair）。MetasecIso 在 bind :signer 之前取走这个标记：
     * native 只认进程启动瞬间的 SharedPreferences 快照，容器变了就必须先让旧子进程退出，
     * 否则 bind 回来的还是同一个进程，旧快照继续生效（getToken() 仍 null）。
     */
    @Volatile
    private var pendingReset = false

    /** 主 blob 的期望长度（APK 内固定不变）：缓存一次，避免 150ms 一轮的轮询反复打开 182KB asset。 */
    @Volatile
    private var cachedMainLen = 0L

    /**
     * @return true = 本次真的改写了容器（shared_prefs xml 或 ml blob），调用方必须先让
     *         已在跑的 :signer 退出，再 bind 才能拿到新快照。
     */
    @JvmStatic
    @Synchronized
    fun install(context: Context): Boolean {
        var repaired = false
        try {
            // 主 blob 尺寸不对属于真修复，不能被健康缓存跳过
            val mlDir0 = File(context.filesDir, ".msdata/mssdk/ml")
            val mainBlob0 = File(mlDir0, MAIN_BLOB)
            val expected0 = assetLength(context, "ml_" + MAIN_BLOB.removePrefix("."))
            if (mainBlob0.exists() && expected0 > 0L && mainBlob0.length() == expected0
                    && lastHealthyAt > 0L
                    && System.currentTimeMillis() - lastHealthyAt < HEALTHY_RECHECK_MS) {
                return false
            }
            // 必须先写正确的 shared_prefs（/data/data/<pkg>/shared_prefs/），不能写 files/shared_prefs/
            repaired = ensurePrefsXml(context)
            val mlDir = File(context.filesDir, ".msdata/mssdk/ml")
            val mainBlob = File(mlDir, MAIN_BLOB)
            val expectedMainSize = assetLength(context, "ml_" + MAIN_BLOB.removePrefix("."))
            if (mainBlob.exists() && expectedMainSize > 0L && mainBlob.length() == expectedMainSize) {
                if (repaired) {
                    append("[BLOB] main blob present size=" + mainBlob.length() + " (prefs repaired)")
                }
                return repaired
            }
            if (!mlDir.exists()) mlDir.mkdirs()
            val am = context.assets
            var count = 0
            for (name in ML_FILES) {
                val assetName = ASSET_DIR + "/ml_" + name.removePrefix(".")
                val dst = File(mlDir, name)
                try {
                    val bytes = am.open(assetName).use { it.readBytes() }
                    writeAtomic(dst, bytes)
                    count++
                } catch (t: Throwable) {
                    append("[BLOB] skip " + name + " : " + t)
                }
            }
            // 清理历史版本误写到 files/shared_prefs/ 的文件，避免留下误导副本
            try {
                File(context.filesDir, "shared_prefs/" + SETTINGS_XML).delete()
            } catch (ignored: Throwable) {
            }
            append("[BLOB] installed " + count + "/" + ML_FILES.size + " ml files; main=" + File(mlDir, MAIN_BLOB).length())
            if (count > 0) {
                // 17 个 ml blob 同样只在 init 时读一次：这次真写了就得让 :signer 重读
                pendingReset = true
                repaired = true
            }
            return repaired
        } catch (t: Throwable) {
            append("[BLOB] install fail: " + t)
            return repaired
        }
    }

    /** 取走「容器刚被改过」的标记：true = 调用方必须先让已在跑的 :signer 退出再 bind。 */
    @JvmStatic
    @Synchronized
    fun consumePendingReset(): Boolean {
        val r = pendingReset
        pendingReset = false
        return r
    }

    /**
     * 把 assets 里的官方 settings xml 合并进 Android 真实 SharedPreferences 目录。
     * 之前误写到 context.filesDir/shared_prefs/（files/shared_prefs/），native 读的是
     * /data/data/<pkg>/shared_prefs/，结果 8 个键里 native 自建的 4 个把文件占位后，
     * sdi / risk_app_key_cache / ptmr / cb_value 永远缺失 → getToken() 恒 null。
     * 策略：文件不存在→全量写；已存在→① asset 有、容器没有的键补进去；② 4 个关键键
     * 为空或 sdi 长度异常时按 asset 补回；native 已写出的非空值一律保留，不重写、不杀子进程。
     *
     * @return true = 本次真的写了盘
     */
    @Synchronized
    private fun ensurePrefsXml(context: Context): Boolean {
        try {
            val spDir = File(context.applicationInfo.dataDir, "shared_prefs")
            if (!spDir.exists()) spDir.mkdirs()
            val dst = File(spDir, SETTINGS_XML)
            val am = context.assets
            val assetText = String(am.open(ASSET_DIR + "/settings_xml").readBytes(), Charsets.UTF_8)
            val assetEntries = LinkedHashMap<String, String>()   // name -> 完整 <string …></string>
            for (m in ENTRY_RE.findAll(assetText)) {
                assetEntries[m.groupValues[1]] = m.value
            }
            if (!dst.exists() || dst.length() == 0L) {
                writeAtomic(dst, assetText.toByteArray(Charsets.UTF_8))
                dst.setReadable(true, false)
                append("[BLOB] settings_xml created in " + dst.absolutePath + " keys=" + assetEntries.size)
                pendingReset = true
                return true
            }
            var cur = String(dst.readBytes(), Charsets.UTF_8)
            val curValues = HashMap<String, String>()
            for (m in ENTRY_RE.findAll(cur)) curValues[m.groupValues[1]] = m.groupValues[2]
            // 补缺（原行为）+ 只修空值/坏值：非空的 native 刷新值原样保留
            val repair = LinkedHashMap<String, String>()   // name -> asset 完整条目
            for ((name, entry) in assetEntries) {
                val have = curValues[name]
                if (have == null) {
                    repair[name] = entry
                } else if (REPAIR_KEYS.contains(name)) {
                    val bad = when (name) {
                        "8662-0-sdi" -> have.trim().length < SDI_MIN_LEN
                        else -> have.isEmpty()
                    }
                    if (bad) repair[name] = entry
                }
            }
            if (repair.isEmpty()) {
                lastHealthyAt = System.currentTimeMillis()
                if (!loggedHealthy) {
                    loggedHealthy = true
                    append("[BLOB] settings_xml ok keys=" + curValues.size + " (fill-missing/empty only)")
                }
                return false
            }
            for ((name, entry) in repair) {
                val re = Regex("<string name=\"" + Regex.escape(name) + "\"[^>]*>[^<]*</string>")
                cur = if (re.containsMatchIn(cur)) {
                    re.replace(cur) { entry }
                } else {
                    cur.replace("</map>", entry + "\n</map>")
                }
            }
            // native 正在运行，直接改磁盘 xml 不会刷进 native 已加载的 SharedPreferences 内存；
            // 首次安装/清数据场景（install 在 MetasecSigner.init 之前跑）native 尚未加载，写入即生效。
            writeAtomic(dst, cur.toByteArray(Charsets.UTF_8))
            dst.setReadable(true, false)
            pendingReset = true
            append("[BLOB] settings_xml repair keys=" + repair.size
                    + " [" + repair.keys.joinToString(",") + "]")
            return true
        } catch (t: Throwable) {
            append("[BLOB] settings_xml fail: " + t)
            return false
        }
    }

    private fun assetLength(context: Context, fileName: String): Long {
        val cacheable = fileName == "ml_" + MAIN_BLOB.removePrefix(".")
        if (cacheable && cachedMainLen > 0L) return cachedMainLen
        return try {
            val len = context.assets.open("$ASSET_DIR/$fileName").use { it.available().toLong() }
            if (cacheable && len > 0L) cachedMainLen = len
            if (len > 0L) len else MAIN_BLOB_FALLBACK_SIZE
        } catch (t: Throwable) {
            MAIN_BLOB_FALLBACK_SIZE
        }
    }

    private fun writeAtomic(target: File, data: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            FileOutputStream(tmp, false).use { fos ->
                fos.write(data)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) {
                    throw java.io.IOException("rename failed: " + tmp.absolutePath)
                }
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun append(msg: String) {
        Log.i(TAG, msg)
        try {
            AppLog.d(TAG, msg)
        } catch (ignored: Throwable) {
        }
    }
}
