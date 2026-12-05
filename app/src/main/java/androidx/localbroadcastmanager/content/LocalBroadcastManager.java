// METASEC-STUB 手工修正版：官方 metasec dex 需要真实父类/接口语义
package androidx.localbroadcastmanager.content;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

/** 本地广播管理器占位实现（本工程未引入 androidx.localbroadcastmanager）。 */
@SuppressWarnings({"unused","WeakerAccess"})
public class LocalBroadcastManager {
    private static volatile LocalBroadcastManager sInstance;

    public static LocalBroadcastManager getInstance(Context p0) {
        if (sInstance == null) {
            synchronized (LocalBroadcastManager.class) {
                if (sInstance == null) {
                    sInstance = new LocalBroadcastManager();
                }
            }
        }
        return sInstance;
    }

    public void registerReceiver(BroadcastReceiver p0, IntentFilter p1) {}

    public void unregisterReceiver(BroadcastReceiver p0) {}

    public boolean sendBroadcast(Intent p0) { return true; }
}
