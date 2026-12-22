package dev.carbridge.jettalink.licensetest;

import android.content.Context;
import com.qinggan.qinglink.b;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Applies the QingLink USB/Wi-Fi category routing table from assets and verifies it
 * through the vendor helper library. The JNI symbol is bound to this exact class name.
 */
public final class QingWifiConfig {
    private static boolean configured;

    private static native int[] configureNative(String routes, int[] categories);

    static {
        System.loadLibrary("jetta_qing_wifi");
    }

    private QingWifiConfig() {}

    public static synchronized void enable(Context context) throws IOException {
        if (configured) {
            return;
        }
        InputStream in = context.getAssets().open("qing_wifi_routes.json");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        } finally {
            in.close();
        }
        String json = new String(out.toByteArray(), StandardCharsets.US_ASCII);
        int[] categories = {
                b.CATEGORY_AUTHENTICATION,
                b.CATEGORY_IDENTIFICATION,
                b.CATEGORY_HEARTBEAT,
                b.CATEGORY_VIDEOENCODER,
        };
        int[] result = configureNative(json, categories);
        if (result == null || result.length != categories.length) {
            throw new IOException("Native route verification failed");
        }
        for (int i = 0; i < result.length; i++) {
            if ((result[i] & 6) != 6) {
                throw new IOException("USB/Wi-Fi category route missing: "
                        + Integer.toHexString(categories[i]) + " mask=" + result[i]);
            }
        }
        configured = true;
    }
}