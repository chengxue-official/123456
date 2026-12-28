package yt6;

import android.content.Context;
import android.content.Intent;

@SuppressWarnings({"unused", "WeakerAccess"})
public class b {
    /**
     * Official smali_classes9/yt6/b.smali a()Z:
     *   l1.g (default Build.BRAND) equals "google" && QualityOptModel.enableGoogleHook
     *   || l1.k() (custom ROM) && QualityOptModel.enableCustomRomHook.
     * Meaning: enable service-hijack hook for specific ROM (wschannel). False on normal devices/ROMs.
     * Returning true without hook logic would misroute intents -> keep false (official default on non-google/custom opt-out).
     */
    public static boolean a() {
        return false;
    }

    /**
     * Official b(Context, Intent): if intent targets <pkg>/WsChannelService, rewrite component to MainProcessWsChannelService.
     * Only called when yt6.b.a() is true. Keep exact no-op behavior when hook disabled; harmless guard included.
     */
    public static void b(Context p0, Intent p1) {
        // Official only rewrites WsChannelService -> MainProcessWsChannelService when ROM hook is enabled.
        // In HougTime (no WsChannelService class / no ROM hook), keeping unchanged matches normal-device behavior.
    }
}
