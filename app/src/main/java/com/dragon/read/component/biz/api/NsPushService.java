package com.dragon.read.component.biz.api;

import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;

public interface NsPushService {
    boolean isInterceptStartPushBind(Context context, Intent intent, ServiceConnection connection, int flags);

    boolean isInterceptStartPushStart(Context context, Intent intent);

    NsPushService IMPL = new NsPushService() {
        @Override
        public boolean isInterceptStartPushBind(Context context, Intent intent, ServiceConnection connection, int flags) {
            return false;
        }

        @Override
        public boolean isInterceptStartPushStart(Context context, Intent intent) {
            return false;
        }
    };
}
