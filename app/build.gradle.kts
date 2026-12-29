plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 鍙?ABI 鎵撳寘寮€鍏筹細-PabiTarget=32锛堥粯璁わ級鍑?armeabi-v7a 鍖咃紝-PabiTarget=64 鍑?arm64-v8a 鍖呫€?
// 涓や釜鍖呯増鏈彿鐩稿悓銆佸姛鑳戒竴鑷达紝浠呭師鐢熷簱鏋舵瀯涓嶅悓锛涘彂鐗堟椂鍚勬墦涓€娆★紙瑙?release.ps1锛夈€?
val abiTarget = (project.findProperty("abiTarget") as String?) ?: "32"

android {
    namespace = "com.houg.tv"
    compileSdk = 35
    // SDK 閲屽彧鏈?build-tools 36锛屾樉寮忔寚瀹氶伩鍏?AGP 灏濊瘯涓嬭浇 34
    buildToolsVersion = "36.0.0"

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.houg.tv"
        // 閫傞厤 Android 5.0锛圓PI 21锛夊強浠ヤ笂锛欻G鐗囨簮涓?HEVC+CENC锛岄渶 API 21 璧风殑 HEVC 纭В鑳藉姏
        minSdk = 21
        targetSdk = 35
        versionCode = 220
        versionName = "2.1.6.4"
        val msVc = if (abiTarget == "64") 74732 else 74932
        val msVn = if (abiTarget == "64") "7.4.7.32" else "7.4.9.32"
        buildConfigField("int", "METASEC_VC", msVc.toString())
        buildConfigField("String", "METASEC_VN", "\"" + msVn + "\"")
        // 打包用的 ABI 目标（"32"/"64"）：运行期日志（HgEmptyBody）要能一眼区分
        // 「这个包是 32 位包」还是「64 位包」，避免现场把两者日志混看。
        buildConfigField("String", "ABI_TARGET", "\"" + abiTarget + "\"")
        // 鍘熺敓搴撳彧鍓?libheifdecoder锛堝皝闈?HEIC 瑙ｇ爜锛夈€?2 浣嶅寘鍙甫 armeabi-v7a锛?
        // 鍏煎鑰佺數瑙嗙洅瀛愶紱64 浣嶅寘鍙甫 arm64-v8a锛屼緵绾?64 浣嶇郴缁熷畨瑁咃紙閮ㄥ垎鏂版満鍨?
        // 鏂扮數瑙嗗凡涓嶆敮鎸?32 浣嶅簲鐢級銆傜敱 abiTarget 灞炴€у湪鎵撳寘鏃堕€夋嫨銆?
        ndk {
            abiFilters += if (abiTarget == "64") listOf("arm64-v8a") else listOf("armeabi-v7a")
        }
    }

    // 浼犵粺 View 浣撶郴锛屼笉浣跨敤 Compose
    buildFeatures { }

    // Release builds go through assembleDebug (see hongguoTV-release/release.ps1),
    // but a shipped APK must NOT be android:debuggable -- debuggable=true lets a
    // debugger attach, changes JNI/hardening behaviour on some ROMs, and was the
    // only blocking finding of the 2026-12-05 release audit.
    buildTypes {
        getByName("debug") {
            isDebuggable = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions { jvmTarget = "1.8" }

    lint {
        // 鑰佽澶囬€傞厤锛氬叧闂?NewApi 绛夊浣庣増鏈?API 鐨?lint 鎶ラ敊锛堢紪璇戞湡涓嶉樆鏂級
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // androidx 鍩虹锛坢inSdk 14 鍏煎鐗堟湰锛?
    implementation("androidx.core:core-ktx:1.9.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.cardview:cardview:1.0.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")

    // 缃戠粶锛歄kHttp 3.12.x 鏄渶鍚庢敮鎸?API 14 鐨勭増鏈紙3.13+ 闇€ API 21锛?
    implementation("com.squareup.okhttp3:okhttp:3.12.13")

    // 鎾斁鍣細ExoPlayer media3锛堜粎 exoplayer锛岄伩鍏?datasource-okhttp 涓?OkHttp 3.12.13 鍐茬獊锛?
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    // media3-ui锛氭彁渚?AspectRatioFrameLayout锛堢敾闈㈡寜姣斾緥缂╂斁锛?
    implementation("androidx.media3:media3-ui:1.4.1")

    // 鍥剧墖鍔犺浇锛欸lide 4.12锛圓PI 14+ 鍏煎锛?
    implementation("com.github.bumptech.glide:glide:4.12.0")
    annotationProcessor("com.github.bumptech.glide:compiler:4.12.0")

    // HEIC/HEIF 灏侀潰瑙ｇ爜锛圚G灏侀潰涓?HEIC 鏍煎紡锛屽熀浜?libheif/libde265锛?
    // 鎺掗櫎 debug 鍙樹綋锛氳搴撳悓鏃跺彂甯?release/debug AAR 閫犳垚閲嶅绫?
    implementation("com.github.msisuzney:GlideHeifDecoder:0.5") {
        exclude(group = "com.github.msisuzney.GlideHeifDecoder", module = "heifdecoder-debug")
    }

    // 浜岀淮鐮佺敓鎴愶紙璺ㄥ睆杈撳叆寮圭獥锛氱數瑙嗗嚭鐮侊紝鎵嬫満鎵爜鎵撳紑灞€鍩熺綉杈撳叆椤碉級
    // core 涓虹函 Java 鏃?Android 渚濊禆锛宮inSdk 21 瀹夊叏
    implementation("com.google.zxing:core:3.5.3")

    // 鍗忕▼锛圓PI 14+ 鍏煎锛?
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // JSON 浣跨敤绯荤粺鑷甫 org.json锛屾棤闇€棰濆渚濊禆

    // 绛惧悕鏍堢绾垮洖褰掞紙signing.json 鍥哄畾鍚戦噺瀵规媿锛夛紝绾?JVM 鍗曟祴
    testImplementation("junit:junit:4.13.2")
}
