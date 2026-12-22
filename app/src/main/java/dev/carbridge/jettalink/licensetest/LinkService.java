package dev.carbridge.jettalink.licensetest;

/** Session flags expected by the QingLink SDK. */
public final class LinkService {
    private LinkService() {}
    public static boolean usbTransportAllowed() { return false; }
}