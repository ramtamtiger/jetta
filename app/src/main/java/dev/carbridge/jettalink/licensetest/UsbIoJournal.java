package dev.carbridge.jettalink.licensetest;

import java.io.InputStream;
import java.io.OutputStream;

/** Pass-through wrappers used by the SDK's USB sender. */
public final class UsbIoJournal {
    private UsbIoJournal() {}
    public static InputStream input(InputStream in) { return in; }
    public static OutputStream output(OutputStream out) { return out; }
}