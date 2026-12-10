package org.lwjgl.opengl;

import java.nio.ByteBuffer;

/** The one drawable there is on Android: the game's surface, owned by our GLFW. */
final class ArcticPeerInfo extends PeerInfo {
    ArcticPeerInfo() {
        super(ByteBuffer.allocateDirect(8));
    }

    protected void doLockAndInitHandle() {
    }

    protected void doUnlock() {
    }
}
