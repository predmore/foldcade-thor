/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;
import android.content.ContentProvider;
import android.content.Context;
import android.os.Binder;
import android.util.Log;

final class CallerAuth {
    private CallerAuth() {}

    static boolean allowed(ContentProvider provider) {
        int uid = Binder.getCallingUid();
        String caller = null;
        try { caller = provider.getCallingPackage(); }
        catch (SecurityException ignored) { }
        if (allowed(provider.getContext(), caller, uid)) return true;
        Log.w("FoldcadeThor", "Rejected caller package=" + caller + " uid=" + uid);
        return false;
    }

    // For activities Android supplies the actual result recipient via getCallingActivity().
    static boolean allowed(Context context, String caller, Integer uid) {
        boolean allowed = false;
        try {
            if (caller != null && CallerPolicy.PINS.containsKey(caller)) {
                PackageInfo info = context.getPackageManager().getPackageInfo(caller, PackageManager.GET_SIGNING_CERTIFICATES);
                Set<String> signers = new HashSet<>();
                if (info.signingInfo != null) for (Signature signer : info.signingInfo.getApkContentsSigners()) {
                    byte[] digest = MessageDigest.getInstance("SHA-256").digest(signer.toByteArray());
                    StringBuilder hex = new StringBuilder();
                    for (byte b : digest) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
                    signers.add(hex.toString());
                }
                allowed = info.applicationInfo != null && CallerPolicy.allows(caller, uid == null ? context.getPackageManager().getPackageUid(caller, 0) : uid, info.applicationInfo.uid, signers);
            }
        } catch (Exception ignored) { /* Fail closed, including a binder/package mismatch. */ }
        return allowed;
    }
}
