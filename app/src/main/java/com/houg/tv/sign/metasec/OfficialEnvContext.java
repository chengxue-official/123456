package com.houg.tv.sign.metasec;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.util.Log;

/**
 * Official package-name / version / signature environment wrapper.
 * Covers the v2.b.a Context path and MSManagerUtils.init Context path.
 */
public class OfficialEnvContext extends ContextWrapper {
    private static final String TAG = "OfficialEnv";
    public static final String OFFICIAL_PKG = "com.phoenix.read";
    public static final String HOST_PKG = "com.houg.tv";
    private static volatile PackageManager sPm;

    private OfficialEnvContext(Context base) {
        super(base);
    }

    public static Context wrap(Context base) {
        if (base == null) return null;
        if (base instanceof OfficialEnvContext) return base;
        Context app = base.getApplicationContext();
        Context real = app != null ? app : base;
        OfficialEnvContext w = new OfficialEnvContext(real);
        sPm = new OfficialPackageManager(real.getPackageManager());
        return w;
    }

    @Override public ApplicationInfo getApplicationInfo() {
        ApplicationInfo ai;
        try { ai = getBaseContext().getPackageManager().getApplicationInfo(HOST_PKG, 0); } catch (Throwable t) { ai = new ApplicationInfo(); }
        fillOfficialAi(ai);
        return ai;
    }
    @Override public String getPackageName() { return OFFICIAL_PKG; }
    @Override public Context getApplicationContext() { return this; }
    @Override public PackageManager getPackageManager() {
        PackageManager p = sPm;
        return p != null ? p : super.getPackageManager();
    }

    static boolean isSelfPkg(String pkg) {
        return pkg != null && (OFFICIAL_PKG.equals(pkg) || HOST_PKG.equals(pkg));
    }

    static Signature officialSignature() {
        try {
            byte[] b = android.util.Base64.decode(MetasecSigner.OFFICIAL_CERT_BASE64, android.util.Base64.DEFAULT);
            return new Signature(b);
        } catch (Throwable t) {
            Log.w(TAG, "officialSignature fail: " + t);
            return null;
        }
    }

    static void fillOfficial(PackageInfo pi) {
        pi.packageName = OFFICIAL_PKG;
        pi.versionCode = MetasecSigner.officialVersionCode;
        pi.versionName = MetasecSigner.officialVersionName;
        Signature s = officialSignature();
        if (s != null) pi.signatures = new Signature[]{s};
        pi.signingInfo = null;
        if (pi.applicationInfo != null) fillOfficialAi(pi.applicationInfo);
    }

    static void fillOfficialAi(ApplicationInfo ai) {
        if (ai == null) return;
        ai.packageName = OFFICIAL_PKG;
        try {
            if (ai.metaData == null) ai.metaData = new android.os.Bundle();
            ai.metaData.putString("SS_VERSION_NAME", MetasecSigner.officialVersionName);
        } catch (Throwable ignored) {}
    }

    static PackageInfo newOfficialPackageInfo() {
        PackageInfo pi = new PackageInfo();
        pi.applicationInfo = new ApplicationInfo();
        pi.applicationInfo.packageName = OFFICIAL_PKG;
        fillOfficial(pi);
        return pi;
    }

    static ApplicationInfo newOfficialAppInfo() {
        ApplicationInfo ai = new ApplicationInfo();
        fillOfficialAi(ai);
        return ai;
    }

    public static class OfficialPackageManager extends PackageManager {
        private final PackageManager pm;
        OfficialPackageManager(PackageManager p) { this.pm = p; }
        PackageManager real() { return pm; }
        @Override public void addPackageToPreferred(java.lang.String p0) {
            pm.addPackageToPreferred(p0);
        }
        @Override public boolean addPermission(android.content.pm.PermissionInfo p0) {
            return pm.addPermission(p0);
        }
        @Override public boolean addPermissionAsync(android.content.pm.PermissionInfo p0) {
            return pm.addPermissionAsync(p0);
        }
        @Override public void addPreferredActivity(android.content.IntentFilter p0, int p1, android.content.ComponentName[] p2, android.content.ComponentName p3) {
            pm.addPreferredActivity(p0, p1, p2, p3);
        }
        @Override public boolean canRequestPackageInstalls() {
            return pm.canRequestPackageInstalls();
        }
        @Override public java.lang.String[] canonicalToCurrentPackageNames(java.lang.String[] p0) {
            return pm.canonicalToCurrentPackageNames(p0);
        }
        @Override public int checkPermission(java.lang.String p0, java.lang.String p1) {
            return pm.checkPermission(p0, p1);
        }
        @Override public int checkSignatures(int p0, int p1) {
            return pm.checkSignatures(p0, p1);
        }
        @Override public int checkSignatures(java.lang.String p0, java.lang.String p1) {
            return pm.checkSignatures(p0, p1);
        }
        @Override public void clearInstantAppCookie() {
            pm.clearInstantAppCookie();
        }
        @Override public void clearPackagePreferredActivities(java.lang.String p0) {
            pm.clearPackagePreferredActivities(p0);
        }
        @Override public java.lang.String[] currentToCanonicalPackageNames(java.lang.String[] p0) {
            return pm.currentToCanonicalPackageNames(p0);
        }
        @Override public void extendVerificationTimeout(int p0, int p1, long p2) {
            pm.extendVerificationTimeout(p0, p1, p2);
        }
        @Override public android.graphics.drawable.Drawable getActivityBanner(android.content.ComponentName p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getActivityBanner(p0);
        }
        @Override public android.graphics.drawable.Drawable getActivityBanner(android.content.Intent p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getActivityBanner(p0);
        }
        @Override public android.graphics.drawable.Drawable getActivityIcon(android.content.ComponentName p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getActivityIcon(p0);
        }
        @Override public android.graphics.drawable.Drawable getActivityIcon(android.content.Intent p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getActivityIcon(p0);
        }
        @Override public android.content.pm.ActivityInfo getActivityInfo(android.content.ComponentName p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getActivityInfo(p0, p1);
        }
        @Override public android.graphics.drawable.Drawable getActivityLogo(android.content.ComponentName p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getActivityLogo(p0);
        }
        @Override public android.graphics.drawable.Drawable getActivityLogo(android.content.Intent p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getActivityLogo(p0);
        }
        @Override public java.util.List<android.content.pm.PermissionGroupInfo> getAllPermissionGroups(int p0) {
            return pm.getAllPermissionGroups(p0);
        }
        @Override public android.graphics.drawable.Drawable getApplicationBanner(android.content.pm.ApplicationInfo p0) {
            return pm.getApplicationBanner(p0);
        }
        @Override public android.graphics.drawable.Drawable getApplicationBanner(java.lang.String p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getApplicationBanner(p0);
        }
        @Override public int getApplicationEnabledSetting(java.lang.String p0) {
            return pm.getApplicationEnabledSetting(p0);
        }
        @Override public android.graphics.drawable.Drawable getApplicationIcon(android.content.pm.ApplicationInfo p0) {
            return pm.getApplicationIcon(p0);
        }
        @Override public android.graphics.drawable.Drawable getApplicationIcon(java.lang.String p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getApplicationIcon(p0);
        }
        @Override public android.content.pm.ApplicationInfo getApplicationInfo(java.lang.String p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            if (isSelfPkg(p0)) {
                ApplicationInfo ai;
                try { ai = pm.getApplicationInfo(HOST_PKG, p1); } catch (Throwable t) { ai = null; }
                if (ai == null) ai = newOfficialAppInfo();
                fillOfficialAi(ai);
                return ai;
            }
            return pm.getApplicationInfo(p0, p1);
        }
        @Override public java.lang.CharSequence getApplicationLabel(android.content.pm.ApplicationInfo p0) {
            return pm.getApplicationLabel(p0);
        }
        @Override public android.graphics.drawable.Drawable getApplicationLogo(android.content.pm.ApplicationInfo p0) {
            return pm.getApplicationLogo(p0);
        }
        @Override public android.graphics.drawable.Drawable getApplicationLogo(java.lang.String p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getApplicationLogo(p0);
        }
        @Override public android.content.pm.ChangedPackages getChangedPackages(int p0) {
            return pm.getChangedPackages(p0);
        }
        @Override public int getComponentEnabledSetting(android.content.ComponentName p0) {
            return pm.getComponentEnabledSetting(p0);
        }
        @Override public android.graphics.drawable.Drawable getDefaultActivityIcon() {
            return pm.getDefaultActivityIcon();
        }
        @Override public android.graphics.drawable.Drawable getDrawable(java.lang.String p0, int p1, android.content.pm.ApplicationInfo p2) {
            return pm.getDrawable(p0, p1, p2);
        }
        @Override public java.util.List<android.content.pm.ApplicationInfo> getInstalledApplications(int p0) {
            return pm.getInstalledApplications(p0);
        }
        @Override public java.util.List<android.content.pm.PackageInfo> getInstalledPackages(int p0) {
            return pm.getInstalledPackages(p0);
        }
        @Override public java.lang.String getInstallerPackageName(java.lang.String p0) {
            return pm.getInstallerPackageName(p0);
        }
        @Override public byte[] getInstantAppCookie() {
            return pm.getInstantAppCookie();
        }
        @Override public int getInstantAppCookieMaxBytes() {
            return pm.getInstantAppCookieMaxBytes();
        }
        @Override public android.content.pm.InstrumentationInfo getInstrumentationInfo(android.content.ComponentName p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getInstrumentationInfo(p0, p1);
        }
        @Override public android.content.Intent getLaunchIntentForPackage(java.lang.String p0) {
            return pm.getLaunchIntentForPackage(p0);
        }
        @Override public android.content.Intent getLeanbackLaunchIntentForPackage(java.lang.String p0) {
            return pm.getLeanbackLaunchIntentForPackage(p0);
        }
        @Override public java.lang.String getNameForUid(int p0) {
            return pm.getNameForUid(p0);
        }
        @Override public int[] getPackageGids(java.lang.String p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getPackageGids(p0);
        }
        @Override public int[] getPackageGids(java.lang.String p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getPackageGids(p0, p1);
        }
        @Override public android.content.pm.PackageInfo getPackageInfo(android.content.pm.VersionedPackage p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            String pkg = p0 == null ? null : p0.getPackageName();
            if (isSelfPkg(pkg)) {
                PackageInfo pi;
                try { pi = pm.getPackageInfo(HOST_PKG, p1); } catch (Throwable t) { pi = null; }
                if (pi == null) pi = newOfficialPackageInfo();
                fillOfficial(pi);
                return pi;
            }
            return pm.getPackageInfo(p0, p1);
        }
        @Override public android.content.pm.PackageInfo getPackageInfo(java.lang.String p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            String pkg = p0;
            if (isSelfPkg(pkg)) {
                PackageInfo pi;
                try { pi = pm.getPackageInfo(HOST_PKG, p1); } catch (Throwable t) { pi = null; }
                if (pi == null) pi = newOfficialPackageInfo();
                fillOfficial(pi);
                return pi;
            }
            return pm.getPackageInfo(p0, p1);
        }
        @Override public android.content.pm.PackageInstaller getPackageInstaller() {
            return pm.getPackageInstaller();
        }
        @Override public int getPackageUid(java.lang.String p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getPackageUid(p0, p1);
        }
        @Override public java.lang.String[] getPackagesForUid(int p0) {
            return pm.getPackagesForUid(p0);
        }
        @Override public java.util.List<android.content.pm.PackageInfo> getPackagesHoldingPermissions(java.lang.String[] p0, int p1) {
            return pm.getPackagesHoldingPermissions(p0, p1);
        }
        @Override public android.content.pm.PermissionGroupInfo getPermissionGroupInfo(java.lang.String p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getPermissionGroupInfo(p0, p1);
        }
        @Override public android.content.pm.PermissionInfo getPermissionInfo(java.lang.String p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getPermissionInfo(p0, p1);
        }
        @Override public int getPreferredActivities(java.util.List<android.content.IntentFilter> p0, java.util.List<android.content.ComponentName> p1, java.lang.String p2) {
            return pm.getPreferredActivities(p0, p1, p2);
        }
        @Override public java.util.List<android.content.pm.PackageInfo> getPreferredPackages(int p0) {
            return pm.getPreferredPackages(p0);
        }
        @Override public android.content.pm.ProviderInfo getProviderInfo(android.content.ComponentName p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getProviderInfo(p0, p1);
        }
        @Override public android.content.pm.ActivityInfo getReceiverInfo(android.content.ComponentName p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getReceiverInfo(p0, p1);
        }
        @Override public android.content.res.Resources getResourcesForActivity(android.content.ComponentName p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getResourcesForActivity(p0);
        }
        @Override public android.content.res.Resources getResourcesForApplication(android.content.pm.ApplicationInfo p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getResourcesForApplication(p0);
        }
        @Override public android.content.res.Resources getResourcesForApplication(java.lang.String p0) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getResourcesForApplication(p0);
        }
        @Override public android.content.pm.ServiceInfo getServiceInfo(android.content.ComponentName p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.getServiceInfo(p0, p1);
        }
        @Override public java.util.List<android.content.pm.SharedLibraryInfo> getSharedLibraries(int p0) {
            return pm.getSharedLibraries(p0);
        }
        @Override public android.content.pm.FeatureInfo[] getSystemAvailableFeatures() {
            return pm.getSystemAvailableFeatures();
        }
        @Override public java.lang.String[] getSystemSharedLibraryNames() {
            return pm.getSystemSharedLibraryNames();
        }
        @Override public java.lang.CharSequence getText(java.lang.String p0, int p1, android.content.pm.ApplicationInfo p2) {
            return pm.getText(p0, p1, p2);
        }
        @Override public android.graphics.drawable.Drawable getUserBadgedDrawableForDensity(android.graphics.drawable.Drawable p0, android.os.UserHandle p1, android.graphics.Rect p2, int p3) {
            return pm.getUserBadgedDrawableForDensity(p0, p1, p2, p3);
        }
        @Override public android.graphics.drawable.Drawable getUserBadgedIcon(android.graphics.drawable.Drawable p0, android.os.UserHandle p1) {
            return pm.getUserBadgedIcon(p0, p1);
        }
        @Override public java.lang.CharSequence getUserBadgedLabel(java.lang.CharSequence p0, android.os.UserHandle p1) {
            return pm.getUserBadgedLabel(p0, p1);
        }
        @Override public android.content.res.XmlResourceParser getXml(java.lang.String p0, int p1, android.content.pm.ApplicationInfo p2) {
            return pm.getXml(p0, p1, p2);
        }
        @Override public boolean hasSystemFeature(java.lang.String p0) {
            return pm.hasSystemFeature(p0);
        }
        @Override public boolean hasSystemFeature(java.lang.String p0, int p1) {
            return pm.hasSystemFeature(p0, p1);
        }
        @Override public boolean isInstantApp() {
            return pm.isInstantApp();
        }
        @Override public boolean isInstantApp(java.lang.String p0) {
            return pm.isInstantApp(p0);
        }
        @Override public boolean isPermissionRevokedByPolicy(java.lang.String p0, java.lang.String p1) {
            return pm.isPermissionRevokedByPolicy(p0, p1);
        }
        @Override public boolean isSafeMode() {
            return pm.isSafeMode();
        }
        @Override public java.util.List<android.content.pm.ResolveInfo> queryBroadcastReceivers(android.content.Intent p0, int p1) {
            return pm.queryBroadcastReceivers(p0, p1);
        }
        @Override public java.util.List<android.content.pm.ProviderInfo> queryContentProviders(java.lang.String p0, int p1, int p2) {
            return pm.queryContentProviders(p0, p1, p2);
        }
        @Override public java.util.List<android.content.pm.InstrumentationInfo> queryInstrumentation(java.lang.String p0, int p1) {
            return pm.queryInstrumentation(p0, p1);
        }
        @Override public java.util.List<android.content.pm.ResolveInfo> queryIntentActivities(android.content.Intent p0, int p1) {
            return pm.queryIntentActivities(p0, p1);
        }
        @Override public java.util.List<android.content.pm.ResolveInfo> queryIntentActivityOptions(android.content.ComponentName p0, android.content.Intent[] p1, android.content.Intent p2, int p3) {
            return pm.queryIntentActivityOptions(p0, p1, p2, p3);
        }
        @Override public java.util.List<android.content.pm.ResolveInfo> queryIntentContentProviders(android.content.Intent p0, int p1) {
            return pm.queryIntentContentProviders(p0, p1);
        }
        @Override public java.util.List<android.content.pm.ResolveInfo> queryIntentServices(android.content.Intent p0, int p1) {
            return pm.queryIntentServices(p0, p1);
        }
        @Override public java.util.List<android.content.pm.PermissionInfo> queryPermissionsByGroup(java.lang.String p0, int p1) throws android.content.pm.PackageManager.NameNotFoundException {
            return pm.queryPermissionsByGroup(p0, p1);
        }
        @Override public void removePackageFromPreferred(java.lang.String p0) {
            pm.removePackageFromPreferred(p0);
        }
        @Override public void removePermission(java.lang.String p0) {
            pm.removePermission(p0);
        }
        @Override public android.content.pm.ResolveInfo resolveActivity(android.content.Intent p0, int p1) {
            return pm.resolveActivity(p0, p1);
        }
        @Override public android.content.pm.ProviderInfo resolveContentProvider(java.lang.String p0, int p1) {
            return pm.resolveContentProvider(p0, p1);
        }
        @Override public android.content.pm.ResolveInfo resolveService(android.content.Intent p0, int p1) {
            return pm.resolveService(p0, p1);
        }
        @Override public void setApplicationCategoryHint(java.lang.String p0, int p1) {
            pm.setApplicationCategoryHint(p0, p1);
        }
        @Override public void setApplicationEnabledSetting(java.lang.String p0, int p1, int p2) {
            pm.setApplicationEnabledSetting(p0, p1, p2);
        }
        @Override public void setComponentEnabledSetting(android.content.ComponentName p0, int p1, int p2) {
            pm.setComponentEnabledSetting(p0, p1, p2);
        }
        @Override public void setInstallerPackageName(java.lang.String p0, java.lang.String p1) {
            pm.setInstallerPackageName(p0, p1);
        }
        @Override public void updateInstantAppCookie(byte[] p0) {
            pm.updateInstantAppCookie(p0);
        }
        @Override public void verifyPendingInstall(int p0, int p1) {
            pm.verifyPendingInstall(p0, p1);
        }
    }
}
