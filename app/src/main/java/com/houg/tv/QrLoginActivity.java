package com.houg.tv;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Base64;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.houg.tv.sign.PlaybackSignerV5;
import com.houg.tv.util.AppLog;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 扫码登录页：全屏显示红果官方登录二维码，后台轮询扫码状态。
 *
 * 接口来自 HGTV 1.4.1.4 反编译 + 实测：
 *   生成 GET /passport/web/get_qrcode/?next=&aid=513755&language=zh
 *   轮询 GET /passport/web/check_qrconnect/?next=&token=&aid=513755
 * 域名必须走 *lq* 节点，aid 必须 513755（8662 会回 error_code 16）。
 */
public class QrLoginActivity extends Activity {

    private static final String TAG = "QrLogin";
    private static final String HOST = "https://api5-normal-lq.fqnovel.com";
    private static final String AID = "513755";

    /** 登录过程中收集到的全部 Set-Cookie（必须成套，单条 sessionid_ss 无效）。 */
    private final java.util.LinkedHashMap<String, String> cookies = new java.util.LinkedHashMap<>();

    private ImageView qrView;
    private TextView statusView;
    private volatile boolean running = true;
    private volatile String token;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#0E1116"));

        TextView title = new TextView(this);
        title.setText("扫码登录");
        title.setTextSize(24);
        title.setTextColor(Color.WHITE);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        qrView = new ImageView(this);
        int size = (int) (getResources().getDisplayMetrics().density * 240);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        lp.topMargin = (int) (getResources().getDisplayMetrics().density * 24);
        qrView.setLayoutParams(lp);
        qrView.setBackgroundColor(Color.WHITE);
        root.addView(qrView);

        statusView = new TextView(this);
        statusView.setTextSize(16);
        statusView.setTextColor(Color.parseColor("#CCFFFFFF"));
        statusView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = (int) (getResources().getDisplayMetrics().density * 20);
        statusView.setLayoutParams(slp);
        statusView.setText("正在生成二维码…");
        root.addView(statusView);

        setContentView(root);
        start();
    }

    /** 登录成功后自动返回上一页（我的页）。 */
    private void finishAfter(long delayMs) {
        runOnUiThread(() -> new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(this::finish, delayMs));
    }

    private void setStatus(String s) {
        runOnUiThread(() -> statusView.setText(s));
        writeResult("STATUS: " + s);
    }

    /** 把关键事件写到公开目录，日志坏了也能看。 */
    private void writeResult(String line) {
        try {
            java.io.File f = new java.io.File(android.os.Environment.getExternalStorageDirectory(),
                    "qr_login_result.txt");
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f, true);
            fo.write((new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date()) + " " + line + "\n").getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignore) {
        }
    }

    private void start() {
        new Thread(() -> {
            while (running) {
                try {
                    if (!fetchQr()) {
                        Thread.sleep(3000);
                        continue;
                    }
                    pollLoop();
                } catch (Throwable t) {
                    AppLog.INSTANCE.e(TAG, "登录流程异常", t);
                    setStatus("网络异常，重试中…");
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException ignore) {
                    }
                }
            }
        }, "qr-login").start();
    }

    private boolean fetchQr() {
        try {
            setStatus("正在生成二维码…");
            LinkedHashMap<String, String> q = new LinkedHashMap<>();
            q.put("next", Long.toHexString(System.nanoTime()));
            q.put("aid", AID);
            q.put("language", "zh");
            PlaybackSignerV5.Request r = PlaybackSignerV5.sign(HOST + "/passport/web/get_qrcode/", q, null);
            JSONObject data = new JSONObject(http(r)).optJSONObject("data");
            if (data == null || data.optInt("error_code") != 0) {
                setStatus("二维码获取失败，重试中…");
                return false;
            }
            token = data.optString("token");
            String qr = data.optString("qrcode");
            int comma = qr.indexOf(',');
            if (comma > 0) {
                byte[] png = Base64.decode(qr.substring(comma + 1), Base64.DEFAULT);
                Bitmap bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
                runOnUiThread(() -> qrView.setImageBitmap(bmp));
            }
            setStatus("请用红果 App 扫码");
            return token != null && !token.isEmpty();
        } catch (Throwable t) {
            AppLog.INSTANCE.e(TAG, "get_qrcode 失败", t);
            setStatus("二维码获取失败，重试中…");
            return false;
        }
    }

    private void pollLoop() throws Exception {
        for (int i = 0; i < 60 && running; i++) {
            Thread.sleep(2000);
            LinkedHashMap<String, String> q = new LinkedHashMap<>();
            q.put("next", Long.toHexString(System.nanoTime()));
            q.put("token", token);
            q.put("aid", AID);
            PlaybackSignerV5.Request r = PlaybackSignerV5.sign(
                    HOST + "/passport/web/check_qrconnect/", q, null);
            String body = http(r);
            JSONObject data = new JSONObject(body).optJSONObject("data");
            if (data == null) continue;
            String st = data.optString("status");
            AppLog.INSTANCE.d(TAG, "status=" + st);
            if ("scan".equals(st) || "scanned".equals(st)) {
                setStatus("已扫码，请在手机上确认");
            } else if ("confirmed".equals(st)) {
                AppLog.INSTANCE.d(TAG, "confirmed 完整响应=" + body);
                writeResult("CONFIRMED_BODY: " + body);
                String tk = data.optString("token");
                // 兜底：登录态也可能放在这些字段里
                if (tk.isEmpty()) tk = data.optString("sessionid");
                if (tk.isEmpty()) tk = data.optString("sid_tt");
                if (tk.isEmpty()) tk = data.optString("redirect_url");
                if (!cookies.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (Map.Entry<String, String> ce : cookies.entrySet()) {
                        if (sb.length() > 0) sb.append("; ");
                        sb.append(ce.getKey()).append('=').append(ce.getValue());
                    }
                    java.io.File tf = new java.io.File(getFilesDir(), "session_cookie.txt");
                    java.io.FileOutputStream to = new java.io.FileOutputStream(tf);
                    to.write(sb.toString().getBytes("UTF-8"));
                    to.close();
                    AppLog.INSTANCE.d(TAG, "登录 cookie 已存 " + cookies.size() + " 条");
                    writeResult("COOKIE_COUNT: " + cookies.size());
                }
                if (tk.length() > 64 && !tk.endsWith("_lq")) {
                    File f = new File(getFilesDir(), "session_token.txt");
                    FileOutputStream fo = new FileOutputStream(f);
                    fo.write(tk.getBytes("UTF-8"));
                    fo.close();
                    AppLog.INSTANCE.d(TAG, "登录成功 token len=" + tk.length());
                    writeResult("TOKEN: " + tk);
                    setStatus("登录成功");
                    finishAfter(1200);
                    return;
                }
                // 已确认但没拿到 token：cookie 已经落盘，同样算登录成功
                setStatus("登录成功");
                finishAfter(1200);
                return;
            } else if ("expired".equals(st)) {
                setStatus("二维码已过期，正在刷新…");
                return;
            }
        }
        setStatus("二维码已过期，正在刷新…");
    }

    private String http(PlaybackSignerV5.Request r) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(r.url).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        for (Map.Entry<String, String> e : r.headers.entrySet()) {
            c.setRequestProperty(e.getKey(), e.getValue());
        }
        int code = c.getResponseCode();
        // 登录态可能在 Set-Cookie 里，逐条记录
        try {
            for (Map.Entry<String, java.util.List<String>> e : c.getHeaderFields().entrySet()) {
                String k = e.getKey();
                if (k == null || !k.toLowerCase(java.util.Locale.US).contains("cookie")) continue;
                for (String v : e.getValue()) {
                    if (v == null) continue;
                    java.util.regex.Matcher mm = java.util.regex.Pattern
                            .compile("^([A-Za-z_]+)=([^;]*)").matcher(v);
                    if (mm.find() && mm.group(2) != null && !mm.group(2).isEmpty()) {
                        cookies.put(mm.group(1), mm.group(2));
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (in != null) {
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) bos.write(b, 0, n);
            in.close();
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    @Override
    protected void onDestroy() {
        running = false;
        super.onDestroy();
    }
}
