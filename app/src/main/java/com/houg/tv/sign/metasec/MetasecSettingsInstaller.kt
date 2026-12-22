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
    private const val MAIN_BLOB_MIN = 170000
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

    fun install(context: Context) {
        try {
            val mlDir = File(context.filesDir, ".msdata/mssdk/ml")
            val mainBlob = File(mlDir, MAIN_BLOB)
            if (mainBlob.exists() && mainBlob.length() >= MAIN_BLOB_MIN) {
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
                    val input = am.open(assetName)
                    val out = FileOutputStream(dst, false)
                    val buf = ByteArray(8192)
                    var n: Int
                    while (true) {
                        n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.flush(); out.close(); input.close()
                    count++
                } catch (t: Throwable) {
                    append("[BLOB] skip " + name + " : " + t)
                }
            }
            // shared_prefs 容器
            try {
                val spDir = File(context.filesDir, "shared_prefs")
                if (!spDir.exists()) spDir.mkdirs()
                val input = am.open(ASSET_DIR + "/settings_xml")
                val out = FileOutputStream(File(spDir, SETTINGS_XML), false)
                val buf = ByteArray(8192)
                var n: Int
                while (true) {
                    n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.flush(); out.close(); input.close()
            } catch (t: Throwable) {
                append("[BLOB] settings_xml fail: " + t)
            }
            append("[BLOB] installed " + count + "/" + ML_FILES.size + " ml files; main=" + File(mlDir, MAIN_BLOB).length())
        } catch (t: Throwable) {
            append("[BLOB] install fail: " + t)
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
