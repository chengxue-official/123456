package com.dragon.read.app;

@SuppressWarnings({"unused", "WeakerAccess"})
public class PrivacyMgr {
    private static final PrivacyMgr INSTANCE = new PrivacyMgr();
    public static com.dragon.read.app.PrivacyMgr inst() { return INSTANCE; }
    public boolean hasConfirmed() { return true; }
    public boolean hasConfirmedAndNotBasic() { return true; }
}
