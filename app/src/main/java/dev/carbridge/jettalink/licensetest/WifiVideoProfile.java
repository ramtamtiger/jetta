package dev.carbridge.jettalink.licensetest;

/** Video profile helper expected by the QingLink SDK. */
public final class WifiVideoProfile {
    private static volatile boolean limited;
    private WifiVideoProfile() {}
    public static void qing(boolean value) { limited = value; }
    public static boolean limited() { return limited; }
    public static int bitrate(int value) { return limited ? Math.min(value, 1500000) : value; }
}