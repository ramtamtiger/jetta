package dev.carbridge.jettalink.licensetest;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** PendingIntent helper used by the SDK for USB accessory permission. */
public final class UsbPermission {
    private UsbPermission() {}

    public static PendingIntent getBroadcast(Context context, int requestCode, Intent intent, int flags) {
        intent.setPackage(context.getPackageName());
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        return PendingIntent.getBroadcast(context, requestCode, intent, flags | PendingIntent.FLAG_UPDATE_CURRENT);
    }
}