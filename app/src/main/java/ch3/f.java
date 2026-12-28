package ch3;

@SuppressWarnings({"unused", "WeakerAccess"})
public class f {
    /**
     * Official smali_classes2/ch3/f.smali a()Z:
     * NsBookmallApi.IMPL.getFirstStartLandingSeriesFeedService().enablePrivacyDialogDelayOpt()
     *   && !PrivacyMgr.inst().hasConfirmedAndNotBasic()
     * Meaning: "privacy dialog delay opt active AND user has NOT confirmed privacy yet" -> skip GAID bind / skip rmnet scan.
     * NOT root/emulator/hook detection. Normal confirmed privacy returns false in official.
     * Return false to match normal confirmed state (true would fake GMS bind success and suppress GAID without binding).
     */
    public static boolean a() {
        return false;
    }
}
