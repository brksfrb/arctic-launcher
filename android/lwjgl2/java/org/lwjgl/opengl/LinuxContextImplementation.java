package org.lwjgl.opengl;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

import org.lwjgl.LWJGLException;

/**
 * LWJGL 2's OpenGL context on Android: the context of the window [LinuxDisplay] made through
 * our GLFW (EGL on Mesa). Replaces the GLX class of the same name in LWJGL's jar.
 */
final class LinuxContextImplementation implements ContextImplementation {
    public ByteBuffer create(PeerInfo peerInfo, IntBuffer attribs, ByteBuffer sharedContext) throws LWJGLException {
        if (sharedContext != null) {
            throw new LWJGLException("Shared OpenGL contexts are not available on Android");
        }
        if (!LinuxDisplay.nHasWindow()) {
            throw new LWJGLException("No window: only Display's own context exists on Android");
        }
        return ByteBuffer.allocateDirect(8);
    }

    public void swapBuffers() {
        LinuxDisplay.nSwapBuffers();
    }

    public void releaseDrawable(ByteBuffer context) {
    }

    public void releaseCurrentContext() {
        LinuxDisplay.nMakeCurrent(false);
    }

    public void update(ByteBuffer context) {
    }

    public void makeCurrent(PeerInfo peerInfo, ByteBuffer handle) {
        LinuxDisplay.nMakeCurrent(true);
    }

    public boolean isCurrent(ByteBuffer handle) {
        return LinuxDisplay.nIsCurrent();
    }

    public void setSwapInterval(int value) {
        LinuxDisplay.nSwapInterval(value);
    }

    public void destroy(PeerInfo peerInfo, ByteBuffer handle) {
    }
}
