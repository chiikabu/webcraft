"""Run the chunk queue with deterministic frame starts and half-millisecond tasks."""

import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


WEB = Path(__file__).resolve().parents[1] / "target_teavm_263/src/main/java/net/minecraft/client/web"


class FrameBudget(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "JDK needed for chunk queue")
    def test_uncapped_cadence_and_chunk_progress(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            shutil.copyfile(WEB / "WebChunkBuildQueue.java", root / "WebChunkBuildQueue.java")
            (root / "Web263MeshOffload.java").write_text("""
                package net.minecraft.client.renderer.chunk;
                public class Web263MeshOffload {
                    public static boolean saturated() { return false; }
                }
            """, encoding="utf8")
            (root / "Budget.java").write_text("""
                package net.minecraft.client.web;
                import static net.minecraft.client.web.WebChunkBuildQueue.*;

                class System {
                    static final java.io.PrintStream out = java.lang.System.out;
                    static long clock;
                    static long nanoTime() { return clock; }
                }

                public class Budget {
                    static int sample(int limit, int hz) {
                        frameBudgetRate(limit, 0, false);
                        int rate = 0;
                        for (int i = 0; i <= 8; ++i) {
                            rate = frameBudgetRate(limit, i * 1_000_000_000L / hz, true);
                        }
                        return rate;
                    }

                    static int tasks(int rate, long renderCost) {
                        clear();
                        System.clock = 0;
                        for (int i = 0; i < 40; ++i) {
                            instance().execute(() -> System.clock += 500_000L);
                        }
                        long available = Math.min(920_000_000L / rate - renderCost, frameBudgetNanos(rate, 0));
                        drainForFrame(Math.max(250_000L, available), false);
                        return (int)(System.clock / 500_000L);
                    }

                    public static void main(String[] args) {
                        assert sample(260, 30) == 60;
                        assert sample(260, 60) == 60;
                        assert sample(260, 120) == 120;
                        // Alternate late and on-time callbacks, then drop to 60 Hz.
                        long t = 8_000_000_000L / 120;
                        for (int i = 1; i <= 8; ++i) {
                            long stamp = t + i * 1_000_000_000L / 144 + (i % 2) * 1_000_000L;
                            assert frameBudgetRate(260, stamp, true) == (i < 8 ? 120 : 144);
                        }
                        t += 8_000_000_000L / 144;
                        for (int i = 1; i <= 8; ++i) {
                            assert frameBudgetRate(260, t + i * 1_000_000_000L / 60, true) == (i < 8 ? 144 : 60);
                        }
                        assert sample(0, 144) == 144;
                        assert sample(260, 500) == 144;
                        assert frameBudgetRate(260, 0, true) == 60; // clock reset
                        assert sample(260, 144) == 144;
                        assert frameBudgetRate(260, 100_000_000L, false) == 60; // loading
                        assert frameBudgetRate(260, 105_000_000L, true) == 60;
                        for (int cap : new int[]{20, 30, 60, 120, 240, 259}) {
                            assert sample(cap, 144) == cap;
                        }
                        assert tasks(sample(260, 60), 3_000_000L) == 24;
                        assert tasks(sample(260, 144), 3_000_000L) == 7;
                        assert tasks(sample(260, 144), 20_000_000L) == 1;
                        setLowEnd(true);
                        assert sample(260, 144) == 60;
                        assert tasks(60, 3_000_000L) == 12;
                        setLowEnd(false);
                        setBudgetMs(2.0);
                        assert sample(260, 144) == 60;
                        assert tasks(60, 3_000_000L) == 4;
                    }
                }
            """, encoding="utf8")
            subprocess.run(["javac", "-d", ".", "WebChunkBuildQueue.java", "Web263MeshOffload.java", "Budget.java"],
                           cwd=root, check=True, timeout=45)
            subprocess.run(["java", "-ea", "-cp", ".", "net.minecraft.client.web.Budget"],
                           cwd=root, check=True, timeout=30)


if __name__ == "__main__":
    unittest.main()
