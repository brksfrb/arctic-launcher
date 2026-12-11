package org.lwjgl;

/**
 * LWJGL 2's system layer on Android. LWJGL 2 picks its "Linux" classes on our JDK (os.name is
 * Linux); this one replaces the class of the same name in LWJGL's jar, which starts AWT and
 * calls natives we don't have. Everything else in `org.lwjgl.Sys` is LWJGL's own code.
 */
final class LinuxSysImplementation implements SysImplementation {
    private static final int JNI_VERSION = 19;

    public int getRequiredJNIVersion() {
        return JNI_VERSION;
    }

    public int getJNIVersion() {
        return JNI_VERSION;
    }

    public int getPointerSize() {
        return 8;
    }

    public void setDebug(boolean debug) {
    }

    public long getTimerResolution() {
        return 1000;
    }

    public long getTime() {
        return System.nanoTime() / 1000000L;
    }

    public void alert(String title, String message) {
        System.err.println("[LWJGL] " + title + ": " + message);
    }

    public boolean openURL(String url) {
        return false;
    }

    public String getClipboard() {
        return null;
    }

    public boolean has64Bit() {
        return true;
    }
}
