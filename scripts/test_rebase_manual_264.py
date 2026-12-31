import tempfile
from pathlib import Path
import unittest
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import rebase_manual_264 as tool


class ManualRebaseTests(unittest.TestCase):
    def test_level_loading_recipe_requires_one_anchor(self):
        source = """   public void update(final LevelLoadTracker loadTracker, final LevelLoadingScreen.Reason reason) {
      this.loadTracker = loadTracker;
      this.reason = reason;
   }
"""
        result = tool._level_loading_screen(source)
        self.assertIn("public LevelLoadTracker loadTracker()", result)
        with self.assertRaises(ValueError):
            tool._level_loading_screen(source + source)

    def test_data_layer_recipe_preserves_internal_helpers(self):
        source = """import java.util.Arrays;
class DataLayer {
   private int defaultValue;
   private void set(final int index, final int val) {
      byte[] data = this.getData();
      int position = getByteIndex(index);
      int nibble = getNibbleIndex(index);
      int mask = ~(15 << 4 * nibble);
      int valueToSet = (val & 15) << 4 * nibble;
      data[position] = (byte)(data[position] & mask | valueToSet);
   }
}
"""
        result = tool._data_layer(source)
        self.assertIn("web263FromNetworkBytes", result)
        self.assertIn("int clamped = val & 15", result)
        self.assertIn("Arrays.fill(cached, packFilled(val))", result)

    def test_materialize_isolated_outputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            raw = root / "net/minecraft/client/gui/screens/LevelLoadingScreen.java"
            raw.parent.mkdir(parents=True)
            raw.write_text("""class LevelLoadingScreen {\n   public void update(final LevelLoadTracker loadTracker, final LevelLoadingScreen.Reason reason) {\n      this.loadTracker = loadTracker;\n      this.reason = reason;\n   }\n}\n""", encoding="utf-8")
            out = root / "out"
            files = tool.materialize(root, out, ["net/minecraft/client/gui/screens/LevelLoadingScreen"])
            self.assertEqual(len(files), 1)
            self.assertTrue((out / "port264/java/net/minecraft/client/gui/screens/LevelLoadingScreen.java").is_file())

    def test_particle_and_sound_recipes_add_one_hook_each(self):
        particle = """class ParticleEngine {
   private final RandomSource random = RandomSource.create();
   public Particle createParticle(
      final ParticleOptions options, final double x, final double y, final double z, final double xa, final double ya, final double za
   ) {
      Particle particle = this.makeParticle(options, x, y, z, xa, ya, za);
      return particle;
   }
}
"""
        result = tool._particle_engine(particle)
        self.assertIn("webParticleAddHook", result)
        self.assertIn("return null", result)
        sound = """class SoundEngine {
   private boolean loaded;
   private final List<Sound> preloadQueue = new ArrayList<>();
   public void requestPreload(final Sound sound) {
      this.preloadQueue.add(sound);
   }
}
"""
        result = tool._sound_engine(sound)
        self.assertIn("web263FlushPreloadQueue", result)
        self.assertIn("soundBuffers.preload", result)

    def test_safe4_recipes_use_unique_anchors(self):
        skin = "   private static NativeImage processLegacySkin(NativeImage image, final String url) {\n"
        self.assertIn("public static NativeImage processLegacySkin", tool._skin_texture_downloader(skin))

        packet = """   public Map<Types, long[]> getHeightmaps() {
      return this.heightmaps;
   }
"""
        packet_result = tool._clientbound_level_chunk_packet_data(packet)
        self.assertIn("firstDifference", packet_result)
        self.assertIn("payloadLength", packet_result)

        spatial = "      this.weightsBySource.mergeDouble(attributes, weight, Double::sum);"
        self.assertIn("(a, b) -> a + b", tool._spatial_attribute_interpolator(spatial))

        torch = "   protected RedstoneTorchBlock(final Properties properties) {\n"
        torch_result = tool._redstone_torch_block(torch)
        self.assertIn("web263ClearRecentToggles", torch_result)

if __name__ == "__main__":
    unittest.main()
