"""Exercise the generated movement handlers without starting a Minecraft server."""

import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
LISTENER = ROOT / "port263/java/net/minecraft/server/network/ServerGamePacketListenerImpl.java"


class PlayerMovementTests(unittest.TestCase):
    @unittest.skipUnless(LISTENER.is_file(), "run build.py sources to generate the packet handlers")
    def test_owner_and_remote_movement(self):
        home = os.getenv("JDK25_HOME")
        java = shutil.which("java", path=str(Path(home) / "bin") if home else None)
        if not java:
            self.skipTest("JDK 17+ required")
        source = LISTENER.read_text(encoding="utf-8")

        def method(signature):
            start = source.index(signature)
            return source[start:source.index("\n   }", start) + 5]

        handlers = "\n".join(method(sig) for sig in (
            "private static boolean containsInvalidValues(",
            "public void handleMovePlayer(",
            "public void handleClientTickEnd(",
        ))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "Movement.java"
            path.write_text(FIXTURE.replace("/* handlers */", handlers), encoding="utf-8")
            subprocess.run([java, "-ea", path], check=True)


# Use the real validation and tick reset. Record the effects at the boundary
# between the packet listener and the world, including the resync destination.
FIXTURE = """
class Movement {
    record ServerboundMovePlayerPacket(double x, float pitch, boolean hasPosition) {
        double getX(double value) { return hasPosition ? x : value; }
        double getY(double value) { return value; }
        double getZ(double value) { return value; }
        float getYRot(float value) { return value; }
        float getXRot(float value) { return pitch; }
        boolean isOnGround() { return true; }
        boolean horizontalCollision() { return false; }
    }
    enum ServerboundClientTickEndPacket { INSTANCE }
    enum Vec3 { ZERO }
    static class PacketUtils { static void ensureRunningOnSameThread(Object... args) {} }
    static class Mth { static float wrapDegrees(float f) { return f; } }
    static class Floats { static boolean isFinite(float f) { return Float.isFinite(f); } }
    static class Component { static String translatable(String key) { return key; } }

    final Movement player = this;
    final boolean owner;
    boolean wonGame, receivedMovementThisTick, receivedPositionThisTick;
    int tickCount = 1, moves, kicks, corrections;
    Movement(boolean owner) { this.owner = owner; }
    boolean isSingleplayerOwner() { return owner; }
    boolean hasClientLoaded() { return true; }
    boolean updateAwaitingTeleport() { return false; }
    Object level() { return null; }
    void resetPosition() {}
    void absSnapRotationTo(float y, float x) {}
    void setKnownMovement(Vec3 movement) {}
    double getX() { return 5; }
    double getY() { return 72; }
    double getZ() { return -8; }
    float getYRot() { return 30; }
    float getXRot() { return -12; }
    void handlePlayerPositionChange(double x, double y, double z, float yaw, float pitch,
                                    boolean grounded, boolean collision) { moves++; }
    void disconnect(String reason) { kicks++; }
    void teleport(double x, double y, double z, float yaw, float pitch) {
        assert x == 5 && y == 72 && z == -8 && yaw == 30 && pitch == -12;
        corrections++;
    }
    /* handlers */

    public static void main(String[] args) {
        var position = new ServerboundMovePlayerPacket(6, 0, true);
        for (boolean owner : new boolean[]{true, false}) {
            var listener = new Movement(owner);
            listener.handleMovePlayer(position);
            listener.handleMovePlayer(new ServerboundMovePlayerPacket(0, 10, false));
            listener.handleMovePlayer(position);
            assert listener.moves == (owner ? 3 : 2) && listener.kicks == (owner ? 0 : 1);
            listener.handleClientTickEnd(ServerboundClientTickEndPacket.INSTANCE);
            listener.handleMovePlayer(position);
            assert listener.moves == (owner ? 4 : 3) && listener.corrections == 0;

            for (var bad : new ServerboundMovePlayerPacket[]{
                    new ServerboundMovePlayerPacket(Double.NaN, 0, true),
                    new ServerboundMovePlayerPacket(0, Float.NEGATIVE_INFINITY, false)}) {
                var invalid = new Movement(owner);
                invalid.handleMovePlayer(bad);
                assert invalid.moves == 0 && !invalid.receivedPositionThisTick;
                assert invalid.corrections == (owner ? 1 : 0) && invalid.kicks == (owner ? 0 : 1);
            }
            var infinite = new Movement(owner);
            infinite.handleMovePlayer(new ServerboundMovePlayerPacket(Double.POSITIVE_INFINITY, 0, true));
            assert infinite.kicks == 0 && infinite.moves == (owner ? 0 : 1);
            assert infinite.corrections == (owner ? 1 : 0);
        }
    }
}
"""


if __name__ == "__main__":
    unittest.main()
