package org.lwjgl.opengl;

import java.awt.Canvas;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

import org.lwjgl.LWJGLException;

/**
 * LWJGL 2's window and input on Android, through our GLFW (android/native/glfw): the game's
 * surface is the one window, and touch, keyboard and mouse arrive as GLFW events. Replaces
 * the X11 class of the same name in LWJGL's jar; `Display`, `Keyboard` and `Mouse` stay
 * LWJGL's own code and call this through their implementation interfaces.
 */
final class LinuxDisplay implements DisplayImplementation {
    private static final int MAX_EVENTS = 64;
    private static final int KEY_FIELDS = 4;
    private static final int MOUSE_FIELDS = 5;

    /** Width and height of the screen, packed; starts GLFW. */
    private static native long nInit();
    private static native boolean nCreateWindow(int width, int height, String title);
    private static native void nDestroyWindow();
    static native boolean nHasWindow();
    static native void nMakeCurrent(boolean current);
    static native boolean nIsCurrent();
    static native void nSwapBuffers();
    static native void nSwapInterval(int interval);
    private static native void nPollEvents();
    /** Width and height of the window now, packed. */
    private static native long nSize();
    private static native boolean nFocused();
    /** True once after the player asked to close the game. */
    private static native boolean nCloseRequested();
    private static native void nSetTitle(String title);
    private static native void nGrab(boolean grab);
    private static native void nSetCursor(int x, int y);
    /** Fills key, state, character, repeat per event; returns the number of events. */
    private static native int nKeyEvents(int[] fields, long[] nanos, int max);
    private static native void nKeyStates(byte[] down);
    /** Fills button, state, x (or dx), y (or dy), wheel per event. */
    private static native int nMouseEvents(int[] fields, long[] nanos, int max);
    /** x, y (deltas since the last call while grabbed), wheel, then the buttons. */
    private static native void nMouseState(int[] state);

    private final int[] keyFields = new int[MAX_EVENTS * KEY_FIELDS];
    private final int[] mouseFields = new int[MAX_EVENTS * MOUSE_FIELDS];
    private final long[] nanos = new long[MAX_EVENTS];
    private final byte[] keyStates = new byte[256];
    private final int[] mouseState = new int[3 + 8];
    private DisplayMode screen;
    private int width;
    private int height;
    /**
     * Updates that still report "resized". Display.create runs one update of its own before the
     * game looks, which would swallow a single report, so a change is reported a few times;
     * the game compares sizes and does nothing the second time.
     */
    private int resizedReports;
    private static final int RESIZED_REPORTS = 8;
    private String title = "";

    private static int high(long packed) {
        return (int) (packed >>> 32);
    }

    public DisplayMode init() throws LWJGLException {
        long size = nInit();
        if (size == 0) {
            throw new LWJGLException("The window system could not be started");
        }
        screen = new DisplayMode(high(size), (int) size, 32, 60);
        return screen;
    }

    public void createWindow(DrawableLWJGL drawable, DisplayMode mode, Canvas parent, int x, int y) throws LWJGLException {
        if (!nCreateWindow(mode.getWidth(), mode.getHeight(), title)) {
            throw new LWJGLException("The game's window could not be created (see the game log for what OpenGL this device offers)");
        }
        long size = nSize();
        width = high(size);
        height = (int) size;
        // The window is the screen, whatever size the game asked for: say so once.
        resizedReports = width != mode.getWidth() || height != mode.getHeight() ? RESIZED_REPORTS : 0;
    }

    public void destroyWindow() {
        nDestroyWindow();
    }

    public void switchDisplayMode(DisplayMode mode) {
    }

    public void resetDisplayMode() {
    }

    public int getGammaRampLength() {
        return 0;
    }

    public void setGammaRamp(FloatBuffer gammaRamp) throws LWJGLException {
        throw new LWJGLException("No gamma ramp on Android");
    }

    public String getAdapter() {
        return null;
    }

    public String getVersion() {
        return null;
    }

    public void setTitle(String title) {
        this.title = title == null ? "" : title;
        nSetTitle(this.title);
    }

    public boolean isCloseRequested() {
        return nCloseRequested();
    }

    public boolean isVisible() {
        return true;
    }

    public boolean isActive() {
        return nFocused();
    }

    public boolean isDirty() {
        return false;
    }

    public PeerInfo createPeerInfo(PixelFormat pixelFormat, ContextAttribs attribs) {
        return new ArcticPeerInfo();
    }

    public void update() {
        nPollEvents();
        long size = nSize();
        if (size != 0 && (high(size) != width || (int) size != height)) {
            width = high(size);
            height = (int) size;
            resizedReports = RESIZED_REPORTS;
        }
    }

    public void reshape(int x, int y, int width, int height) {
    }

    public DisplayMode[] getAvailableDisplayModes() throws LWJGLException {
        return new DisplayMode[] {screen == null ? init() : screen};
    }

    public int getPbufferCapabilities() {
        return 0;
    }

    public boolean isBufferLost(PeerInfo handle) {
        return false;
    }

    public PeerInfo createPbuffer(int width, int height, PixelFormat pixelFormat, ContextAttribs attribs,
            IntBuffer pixelFormatCaps, IntBuffer pBufferAttribs) throws LWJGLException {
        throw new LWJGLException("Pbuffers are not available on Android");
    }

    public void setPbufferAttrib(PeerInfo handle, int attrib, int value) {
    }

    public void bindTexImageToPbuffer(PeerInfo handle, int buffer) {
    }

    public void releaseTexImageFromPbuffer(PeerInfo handle, int buffer) {
    }

    public int setIcon(ByteBuffer[] icons) {
        return 0;
    }

    public void setResizable(boolean resizable) {
    }

    public boolean wasResized() {
        if (resizedReports == 0) {
            return false;
        }
        resizedReports--;
        return true;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getX() {
        return 0;
    }

    public int getY() {
        return 0;
    }

    public float getPixelScaleFactor() {
        return 1f;
    }

    // ---- Mouse (touch arrives as a mouse: see the app's TouchControls) ----

    public boolean hasWheel() {
        return true;
    }

    public int getButtonCount() {
        return 8;
    }

    public void createMouse() {
    }

    public void destroyMouse() {
    }

    public void pollMouse(IntBuffer coords, ByteBuffer buttons) {
        nMouseState(mouseState);
        coords.put(0, mouseState[0]);
        coords.put(1, mouseState[1]);
        coords.put(2, mouseState[2]);
        int count = Math.min(buttons.remaining(), mouseState.length - 3);
        for (int i = 0; i < count; i++) {
            buttons.put(buttons.position() + i, (byte) mouseState[3 + i]);
        }
    }

    public void readMouse(ByteBuffer buffer) {
        int max = Math.min(MAX_EVENTS, buffer.remaining() / 22);
        int count = nMouseEvents(mouseFields, nanos, max);
        for (int i = 0; i < count; i++) {
            int at = i * MOUSE_FIELDS;
            buffer.put((byte) mouseFields[at]);
            buffer.put((byte) mouseFields[at + 1]);
            buffer.putInt(mouseFields[at + 2]);
            buffer.putInt(mouseFields[at + 3]);
            buffer.putInt(mouseFields[at + 4]);
            buffer.putLong(nanos[i]);
        }
    }

    public void grabMouse(boolean grab) {
        nGrab(grab);
    }

    public int getNativeCursorCapabilities() {
        return 0;
    }

    public void setCursorPosition(int x, int y) {
        nSetCursor(x, y);
    }

    public void setNativeCursor(Object handle) {
    }

    public int getMinCursorSize() {
        return 0;
    }

    public int getMaxCursorSize() {
        return 0;
    }

    public Object createCursor(int width, int height, int xHotspot, int yHotspot, int numImages, IntBuffer images,
            IntBuffer delays) throws LWJGLException {
        throw new LWJGLException("No mouse cursors on Android");
    }

    public void destroyCursor(Object cursorHandle) {
    }

    public boolean isInsideWindow() {
        return true;
    }

    // ---- Keyboard (hardware keys, the on-screen buttons and the soft keyboard's text) ----

    public void createKeyboard() {
    }

    public void destroyKeyboard() {
    }

    public void pollKeyboard(ByteBuffer keyDownBuffer) {
        nKeyStates(keyStates);
        int position = keyDownBuffer.position();
        keyDownBuffer.put(keyStates, 0, Math.min(keyStates.length, keyDownBuffer.remaining()));
        keyDownBuffer.position(position);
    }

    public void readKeyboard(ByteBuffer buffer) {
        int max = Math.min(MAX_EVENTS, buffer.remaining() / 18);
        int count = nKeyEvents(keyFields, nanos, max);
        for (int i = 0; i < count; i++) {
            int at = i * KEY_FIELDS;
            buffer.putInt(keyFields[at]);
            buffer.put((byte) keyFields[at + 1]);
            buffer.putInt(keyFields[at + 2]);
            buffer.putLong(nanos[i]);
            buffer.put((byte) keyFields[at + 3]);
        }
    }
}
