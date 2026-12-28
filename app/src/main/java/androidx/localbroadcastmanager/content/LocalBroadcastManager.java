package androidx.localbroadcastmanager.content;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@SuppressWarnings({"unused","WeakerAccess"})
public class LocalBroadcastManager {
    private static volatile LocalBroadcastManager sInstance;

    private final Context mAppContext;
    private final Handler mHandler;
    private final Map<BroadcastReceiver, List<IntentFilter>> mReceivers = new HashMap<>();

    private LocalBroadcastManager(Context context) {
        Context app = context != null ? context.getApplicationContext() : null;
        mAppContext = app != null ? app : context;
        mHandler = new Handler(Looper.getMainLooper());
    }

    public static LocalBroadcastManager getInstance(Context context) {
        LocalBroadcastManager r = sInstance;
        if (r == null) {
            synchronized (LocalBroadcastManager.class) {
                r = sInstance;
                if (r == null) {
                    r = new LocalBroadcastManager(context);
                    sInstance = r;
                }
            }
        }
        return r;
    }

    public void registerReceiver(BroadcastReceiver receiver, IntentFilter filter) {
        if (receiver == null || filter == null) return;
        synchronized (mReceivers) {
            List<IntentFilter> list = mReceivers.get(receiver);
            if (list == null) {
                list = new ArrayList<>();
                mReceivers.put(receiver, list);
            }
            list.add(filter);
        }
    }

    public void unregisterReceiver(BroadcastReceiver receiver) {
        if (receiver == null) return;
        synchronized (mReceivers) {
            mReceivers.remove(receiver);
        }
    }

    public boolean sendBroadcast(final Intent intent) {
        if (intent == null) return false;
        final String action = intent.getAction();
        List<BroadcastReceiver> matched = new ArrayList<>();
        synchronized (mReceivers) {
            for (Map.Entry<BroadcastReceiver, List<IntentFilter>> e : mReceivers.entrySet()) {
                BroadcastReceiver receiver = e.getKey();
                for (IntentFilter f : e.getValue()) {
                    if (action != null && f.matchAction(action)) {
                        if (!matched.contains(receiver)) matched.add(receiver);
                        break;
                    }
                }
            }
        }
        if (matched.isEmpty()) return false;
        final Context ctx = mAppContext;
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                for (BroadcastReceiver r : matched) {
                    try {
                        r.onReceive(ctx, intent);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
        return true;
    }
}
