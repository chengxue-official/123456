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
 * 只在主 blob 缺失或明显偏短时注入，不覆盖 native 运行时已更新的正常态。
 */
object MetasecSettingsInstaller {
    private const val TAG = "MetasecPort"
    private const val MAIN_BLOB = ".mss_442656d8b09bcb0a6e6ee93f4b7b1e09ea93796b"
    private const val MAIN_BLOB_FALLBACK_SIZE = 177951L
    private const val SETTINGS_XML = "d8b674543fc0b023b69f6a3f5a0f287d458ea204.xml"
    private const val ASSET_DIR = "metasec/settings"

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

    @Synchronized
    fun install(context: Context) {
        try {
            // 必须先写正确的 shared_prefs（/data/data/<pkg>/shared_prefs/），不能写 files/shared_prefs/
            ensurePrefsXml(context)
            val mlDir = File(context.filesDir, ".msdata/mssdk/ml")
            val mainBlob = File(mlDir, MAIN_BLOB)
            val expectedMainSize = assetLength(context, "ml_" + MAIN_BLOB.removePrefix("."))
            if (mainBlob.exists() && expectedMainSize > 0L && mainBlob.length() == expectedMainSize) {
                append("[BLOB] already present size=" + mainBlob.length())
                return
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
            // shared_prefs 容器（统一走 ensurePrefsXml 补缺）
            ensurePrefsXml(context)
            append("[BLOB] installed " + count + "/" + ML_FILES.size + " ml files; main=" + File(mlDir, MAIN_BLOB).length())
        } catch (t: Throwable) {
            append("[BLOB] install fail: " + t)
        }
    }

    /**
     * 把 assets 里的官方 settings xml 合并进 Android 真实 SharedPreferences 目录。
     * 之前误写到 context.filesDir/shared_prefs/（files/shared_prefs/），native 读的是
     * /data/data/<pkg>/shared_prefs/，结果 8 个键里 native 自建的 4 个把文件占位后，
     * sdi / risk_app_key_cache / ptmr / cb_value 永远缺失 → getToken() 恒 null。
     * 策略：文件不存在→全量写；已存在→只把 asset 里有、文件里缺的 <string name=...> 补进去，
     * 不覆盖 native 运行期已经生成/更新的键值。
     */
    @Synchronized
    private fun ensurePrefsXml(context: Context) {
        try {
            val spDir = File(context.applicationInfo.dataDir, "shared_prefs")
            if (!spDir.exists()) spDir.mkdirs()
            val dst = File(spDir, SETTINGS_XML)
            val am = context.assets
            val assetText = String(am.open(ASSET_DIR + "/settings_xml").readBytes(), Charsets.UTF_8)
            val entryRe = Regex("<string name=\"([^\"]+)\"[^>]*>[^<]*</string>")
            val assetEntries = entryRe.findAll(assetText).associate { it.groupValues[1] to it.value }
            if (!dst.exists() || dst.length() == 0L) {
                writeAtomic(dst, assetText.toByteArray(Charsets.UTF_8))
                dst.setReadable(true, false)
                append("[BLOB] settings_xml created in " + dst.absolutePath + " keys=" + assetEntries.size)
                return
            }
            val cur = String(dst.readBytes(), Charsets.UTF_8)
            val missing = assetEntries.filterKeys { !cur.contains("name=\"" + it + "\"") }
            if (missing.isEmpty()) return
            val merged = cur.replace("</map>", missing.values.joinToString("\n    ", "", "\n") + "</map>")
            // native 正在运行，直接改磁盘 xml 不会刷进 native 已加载的 SharedPreferences 内存；
            // 首次安装/清数据场景（install 在 MetasecSigner.init 之前跑）native 尚未加载，写入即生效。
            // 若已存在旧文件，也通过写文件保底下次进程启动读到完整配置。
            writeAtomic(dst, merged.toByteArray(Charsets.UTF_8))
            dst.setReadable(true, false)
            append("[BLOB] settings_xml merged missing keys=" + missing.keys.joinToString(","))
        } catch (t: Throwable) {
            append("[BLOB] settings_xml fail: " + t)
        }
    }

    private fun assetLength(context: Context, fileName: String): Long {
        return try {
            context.assets.open("$ASSET_DIR/$fileName").use { it.available().toLong() }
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
