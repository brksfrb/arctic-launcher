"""Run Fabric's actual crash exit against the different vanilla server lifetimes."""
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

from test_ctm_pack_priority import preprocess

MOD = Path(__file__).resolve().parents[1]
PLATFORM = MOD / "versions/fabric/src/main/java/com/arcticlauncher/mod/FabricPlatform.java"

# Disconnect loses the client reference on every version. Keep a separate handle so
# losing the reference cannot make a running server look stopped.
GAME = """
class CrashExit {
    static final Minecraft client = new Minecraft();
    static Minecraft mc() { return client; }
    static class Minecraft {
        Object level;
        IntegratedServer server;
        IntegratedServer getSingleplayerServer() { return server; }
        ClientPacketListener getConnection() { return null; }
    }
    static class IntegratedServer {
        int stops;
        void close() {
            if (!legacy) throw new AssertionError("expected halt(false)");
            stops++;
        }
        void halt(boolean wait) {
            if (legacy || wait) throw new AssertionError("unexpected halt");
            stops++;
        }
    }
    static class ClientPacketListener {
        ClientPacketListener getConnection() { return this; }
        void disconnect(Object reason) {}
    }
    static class Compat {
        static Object empty() { return null; }
        static void setScreen(TitleScreen screen) {}
    }
    static class TitleScreen {}
    static void leaveWorld(Minecraft mc) { throw new AssertionError("no level"); }
    static boolean legacy, vanillaHalts;
    static int stopsAtDisconnect;
    static void disconnect(Minecraft mc) {
        if (vanillaHalts) mc.server.halt(false);
        stopsAtDisconnect = mc.server.stops;
        mc.server = null;
    }
    public static void main(String[] args) {
        legacy = args[0].equals("1.13.2");
        vanillaHalts = args[0].startsWith("26.");
        IntegratedServer running = client.server = new IntegratedServer();
        if (!leaveWorldAfterCrash() || client.server != null) throw new AssertionError("still connected");
        if (stopsAtDisconnect != 1 || running.stops != 1)
            throw new AssertionError("stops at disconnect: " + stopsAtDisconnect + ", total: " + running.stops);
        if (leaveWorldAfterCrash()) throw new AssertionError("nothing left to disconnect");
    }
    METHOD
}
"""


class CrashRecoveryTest(unittest.TestCase):
    def test_server_without_level(self):
        source = PLATFORM.read_text(encoding="utf-8")
        start = source.index("static boolean leaveWorldAfterCrash()")
        method = source[start:source.index("\n\t}", start) + 3]
        # Use the nested doubles for Minecraft types, including fully qualified names.
        method = re.sub(r"net\.minecraft\.(?:\w+\.)+", "", method)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "CrashExit.java"
            for version in ((1, 13, 2), (1, 14, 4), (1, 21, 11), (26, 1), (26, 2), (26, 3), (26, 4)):
                with self.subTest(version=version):
                    path.write_text(GAME.replace("METHOD", preprocess(method, version)), encoding="utf-8")
                    subprocess.run(["java", str(path), ".".join(map(str, version))], check=True)


if __name__ == "__main__":
    unittest.main()
