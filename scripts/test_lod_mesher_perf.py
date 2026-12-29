"""Exercise the production LOD top emitters without requiring a linked game or GPU."""
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

LOD = Path(__file__).resolve().parents[1] / "target_teavm_263/src/main/java/net/minecraft/client/web/lod"


def methods(source, *names):
    # Extract whole methods from the Java class, including multi-line signatures.
    return "\n".join(re.search(rf"(?ms)^\t(?:private|public) [^\n]*\b{name}\(.*?^\t\}}", source)[0]
                     for name in names)


def probe(source):
    materials = (LOD / "WebLodMaterials.java").read_text(encoding="utf-8")
    fields = source[source.index("\tprivate final int[] activeSpans"):source.index("\tprivate @Nullable ByteBuffer uploadScratch")]
    return r"""
import java.util.*;
class LodTops {
    static final int MAX_DIM = 64, MAX_CELLS = 4096, SHADE_TOP = 256, SHADER_FACE_UP = 2 << 8;
    static final float GRAIN_UV_SCALE = .25f, WATER_SURFACE_OFFSET = .88f, BORDER_SINK_Y = .16f;
    static final short VANILLA_SKIP_Y = Short.MIN_VALUE + 1, WATER_SKIP_Y = VANILLA_SKIP_Y;
    final short[] padSolidY = new short[66*66], padWaterY = new short[66*66];
    final int[] solidMergeKey = new int[MAX_CELLS], waterCL = new int[MAX_CELLS];
    final boolean[] borderCell = new boolean[MAX_CELLS];
    final byte[] waterAlpha = new byte[MAX_CELLS];
    static class WebLodMaterials {
        static final int GRAIN_WATER_UNSCALE_256 = 288;
        static final int GRAIN_SOLID_UNSCALE_256 = 288;
""" + methods(materials, "grainWaterTintFor", "grainSolidTintFor", "scaleRgbClamp256") + "\n}\n" + fields + methods(
        source, "emitGreedySolidTops", "emitGreedyWaterTops", "emitTopQuadOpaque", "emitTopQuadOpaqueBits",
        "emitTopQuadWater", "emitTopQuadWaterBits", "rgbToAbgrShaded", "packVertexLight",
        "ensureOpaqueCap", "ensureWaterCap") + r"""

    // Independent greedy reference. Each cell holds a packed height, color/light and alpha or border flag.
    void check(int dim, int size, boolean water, boolean border) {
        int pad = dim + 2;
        long[] grid = new long[dim * dim];
        for (int i=0; i<grid.length; i++) {
            int p = (i/dim + 1)*pad + i%dim + 1;
            short height = water ? padWaterY[p] : padSolidY[p];
            if (height <= VANILLA_SKIP_Y) continue;
            int key = water ? waterCL[i] : solidMergeKey[i];
            int mask = water ? waterAlpha[i] & 255 : border && borderCell[i] ? 1 : 0;
            grid[i] = ((long)(height - VANILLA_SKIP_Y) << 40) | ((long)mask << 32) | (key & 0xffffffffL);
        }
        opaqueIntCount = waterIntCount = 0;
        if (water) emitGreedyWaterTops(dim,pad,size);
        else emitGreedySolidTops(dim,pad,size,border);
        int[] actual = water ? Arrays.copyOf(waterInts,waterIntCount) : Arrays.copyOf(opaqueInts,opaqueIntCount);

        opaqueIntCount = waterIntCount = 0;
        for (int i=0; i<grid.length; i++) {
            long cell = grid[i];
            if (cell == 0) continue;
            int x = i%dim, z = i/dim, w=1, h=1;
            while (x+w<dim && grid[i+w]==cell) w++;
            depth: while (z+h<dim) {
                for (int k=0; k<w; k++) if (grid[i+h*dim+k]!=cell) break depth;
                h++;
            }
            for (int j=0; j<h; j++) Arrays.fill(grid,i+j*dim,i+j*dim+w,0L);
            int height = (int)(cell >>> 40) + VANILLA_SKIP_Y;
            int mask = (int)(cell >>> 32) & 255, rgb = (int)cell & 0xffffff;
            int light = packVertexLight((int)cell);
            float x0=x*size, x1=(x+w)*size, z0=z*size, z1=(z+h)*size;
            if (water) {
                emitTopQuadWater(x0,x1,height+WATER_SURFACE_OFFSET,z0,z1,x0/4,z0/4,x1/4,z1/4,
                    rgbToAbgrShaded(WebLodMaterials.grainWaterTintFor(rgb),mask,SHADE_TOP),light);
            } else {
                emitTopQuadOpaque(x0,x1,height+1-mask*BORDER_SINK_Y,z0,z1,x0/4,z0/4,x1/4,z1/4,
                    rgbToAbgrShaded(WebLodMaterials.grainSolidTintFor(rgb),255,SHADE_TOP),light);
            }
        }
        int[] expected = water ? Arrays.copyOf(waterInts,waterIntCount) : Arrays.copyOf(opaqueInts,opaqueIntCount);
        if (!Arrays.equals(actual, expected)) throw new AssertionError("dim="+dim+" water="+water+" border="+border);
    }

    void run() {
        Random r = new Random(263);
        for (int pass=0; pass<36; pass++) for (int dim : new int[]{64,4,32,8,16}) {
            activeShaderTagged = pass%2==1;
            activeWaterBlockBits = 17 << 24;
            for (int i=0; i<dim*dim; i++) {
                int x = i%dim, z = i/dim, p=(z+1)*(dim+2)+x+1;
                // Full rectangles, thin vertical runs, intersecting runs, gaps and noisy terrain.
                int a = pass < 2 ? 0 : pass < 4 ? x%2 : pass < 6 ? (z==0 && x%3==0 ? 1 : 0)
                        : r.nextInt(pass%6+1);
                padSolidY[p] = (short)(a==4 ? Short.MIN_VALUE : 61-a%2);
                padWaterY[p] = a==5 ? WATER_SKIP_Y : (short)(63+a%2);
                solidMergeKey[i] = 0xf178a94f ^ ((a/2) << 24);
                waterCL[i] = 0xd22177bd ^ (a/3);
                waterAlpha[i] = (byte)(145 + a/2);
                borderCell[i] = x==0 || z==dim-1 || (pass>6 && r.nextInt(7)==0);
            }
            int size = pass%2==0 && dim==16 ? 16 : 64/dim;
            check(dim,size,false,false);
            check(dim,size,true,false);
            check(dim,size,false,true);
        }
    }
    public static void main(String[] args) { new LodTops().run(); }
}
"""


class TestLodMesher(unittest.TestCase):
    @unittest.skipUnless(shutil.which("java"), "JDK required")
    def test_greedy_top_vertices(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "LodTops.java"
            path.write_text(probe((LOD / "WebLodMesher.java").read_text(encoding="utf-8")), encoding="utf-8")
            subprocess.run(["java", str(path)], check=True, timeout=60)


if __name__ == "__main__":
    unittest.main()
