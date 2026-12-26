// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.renderer.chunk;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.Web263RenderFlags;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.dispatch.SingleVariant;
import net.minecraft.client.renderer.block.dispatch.WeightedVariants;
import net.minecraft.client.renderer.block.dispatch.multipart.MultiPartModel;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.SimpleModelWrapper;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.random.Weighted;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.IceBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.MangroveRootsBlock;
import net.minecraft.world.level.block.PowderSnowBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.lighting.SkyLightSectionStorage;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Vector3fc;
import org.lwjgl.system.MemoryUtil;

public final class Web263MeshOffload {
   public interface Bridge {
      int caps();

      int capacity();

      void post(long address, int length);

      void reference(long address, int length);

      int peek();

      void take(long address);

      void note(int kind, int a, int b);

      default void onDispose() {
      }

      default int resyncEpoch() {
         return 0;
      }
   }

   public interface Job {
      boolean web263Cancelled();

      void web263Complete(long resultAddress);
   }

   @FunctionalInterface
   public interface TranslucentSortHook {
      VertexSorting wrap(MeshData mesh, VertexSorting sorting);
   }

   public static TranslucentSortHook translucentSortHook;

   public static final int CAP_ACTIVE = 1;
   public static final int CAP_VERIFY = 2;
   public static final int CAP_AO = 4;
   public static final int NEED_NONCUBE = 1 << 8;
   public static final int NEED_TINT = 1 << 9;
   public static final int NEED_SHAPES = 1 << 10;
   public static final int NEED_FLUID = 1 << 11;
   public static final int NEED_TRANSLUCENT = 1 << 12;
   public static final int NEED_OFFSET = 1 << 13;
   public static final int NEED_SEED = 1 << 14;
   public static final int NEED_CUTOUT = 1 << 15;
   public static final int NEED_DYNAMIC_NEIGHBOUR = 1 << 17;
   public static final int NEED_NEVER_NEIGHBOUR = 1 << 29;
   public static final int NEED_NEVER = 1 << 30;
   private static final int NEED_MASK = 0x3FFFFF00;

   public static final int NOTE_SUBMITTED = 1;
   public static final int NOTE_FALLBACK = 2;
   public static final int NOTE_STALE = 3;
   public static final int NOTE_DECLINED = 4;
   public static final int NOTE_ERROR = 5;
   public static final int NOTE_PARKED = 6;
   public static final int NOTE_RESET = 7;
   public static final int NOTE_SNAPSHOT_MICROS = 8;
   public static final int NOTE_PUBLISH_MICROS = 9;

   private static final int MSG_DEFS = 1;
   private static final int MSG_JOB = 2;
   private static final int MSG_RESET = 3;
   private static final int MSG_REFERENCE = 4;

   private static final int REC_SHAPE = 1;
   private static final int REC_PART = 2;
   private static final int REC_MODEL = 3;
   private static final int REC_FLUID_MODEL = 4;
   private static final int REC_STATE = 5;

   private static final int F_AIR = 1;
   private static final int F_SOLID_RENDER = 1 << 1;
   private static final int F_MODEL = 1 << 2;
   private static final int F_EMISSIVE = 1 << 3;
   private static final int F_FORCE_OPAQUE = 1 << 4;
   private static final int F_LIGHT_PERMEABLE = 1 << 5;
   private static final int F_COLLISION_FULL = 1 << 6;
   private static final int F_HAS_OFFSET = 1 << 7;
   private static final int F_CUSTOM_SEED = 1 << 8;
   private static final int F_LEAVES = 1 << 9;
   private static final int F_SOLID = 1 << 10;
   private static final int F_BLOCKS_FLUID_FLOW = 1 << 11;
   private static final int F_ICE = 1 << 12;
   private static final int F_OVERLAY_NEIGHBOUR = 1 << 13;
   private static final int F_CAN_OCCLUDE = 1 << 14;
   private static final int F_FLUID_SOURCE = 1 << 15;
   private static final int F_FLUID_FALLING = 1 << 16;
   private static final int F_FLUID_TINT = 1 << 17;
   private static final int F_DYNAMIC_SHAPE = 1 << 18;

   private static final int BIT_BLOCK_ENTITY = 1;
   private static final int BIT_EXTRA = 2;
   private static final int EX_OFFSET = 1;
   private static final int EX_SEED = 2;

   private static final int MAX_PAD = 2;
   // 0xffff also marks unresolved entries in a section palette.
   private static final int MAX_WIRE_STATES = 0xffff;
   private static final int JOB_HEADER = 64;
   private static final int JOB_STATES = JOB_HEADER;
   private static final int JOB_CAPACITY = JOB_HEADER + (16 + 2 * MAX_PAD) * (16 + 2 * MAX_PAD) * (16 + 2 * MAX_PAD) * 3 + 4096 * 56;
   private static final int PROTOCOL = 2;
   public static final int NOTE_HELLO = 10;
   private static final int RESULT_HEADER = 64;

   private static final Direction[] DIRECTIONS = Direction.values();
   private static ChunkSectionLayer[] layers;

   private static ChunkSectionLayer[] layers() {
      if (layers == null) {
         layers = ChunkSectionLayer.values();
      }

      return layers;
   }
   private static final BlockTintSource[] NO_TINTS = new BlockTintSource[0];

   public static Bridge bridge;

   private static SectionCompiler epochCompiler;
   private static int epoch;
   private static int lastResyncEpoch;
   private static boolean broken;
   private static byte[] known = new byte[0];
   private static int[] stateNeed = new int[0];
   private static byte[] stateBits = new byte[0];
   private static byte[] stateExtra = new byte[0];
   private static byte[] stateOccludes = new byte[0];
   private static byte[] stateUnculled = new byte[0];
   private static final int[] extraCells = new int[4096];
   private static final BlockState[] centerFlatScratch = new BlockState[4096];
   private static final int[] centerIdxScratch = new int[4096];
   private static final BlockState[] centerPaletteScratch = new BlockState[256];
   private static final short[] centerPalIds = new short[256];
   private static final byte[] centerPalBits = new byte[256];
   private static final BlockState[] neighborPaletteScratch = new BlockState[256];
   private static final int[] neighborPalIds = new int[256];
   private static final int[] neighborRowIdxScratch = new int[16];
   private static BlockTintSource[][] stateTints = new BlockTintSource[0][];
   private static BlockTintSource[] stateFluidTint = new BlockTintSource[0];
   private static byte[] stateTint2dMask = new byte[0];
   private static int uniformTintGeneration = 1;
   private static int[] stateUniformTintGen = new int[0];
   private static int[] stateUniformTint0 = new int[0];
   private static int[] stateUniformFluidTint = new int[0];
   private static final int TINT2D_SLOTS = 8;
   private static final int TINT2D_BIOME_SLOTS = 4;
   private static final int STENCIL_MAX_SPAN = 12;
   private static final Object[] stencilColBiome = new Object[STENCIL_MAX_SPAN * STENCIL_MAX_SPAN];
   private static final net.minecraft.world.level.chunk.ChunkAccess[] stencilChunks = new net.minecraft.world.level.chunk.ChunkAccess[9];
   private static int tint2dDist;
   private static int tint2dQMin;
   private static int tint2dQSpan;
   private static int col2dGeneration = 1;
   private static final int[] col2dMaskGen = new int[256];
   private static final byte[] col2dUniform = new byte[256];
   private static final Object[] col2dBiome = new Object[256];
   private static final BlockTintSource[] tint2dSlotSource = new BlockTintSource[TINT2D_SLOTS];
   private static final int[] tint2dSlotGen = new int[TINT2D_SLOTS];
   private static final int[][] tint2dVal = new int[TINT2D_SLOTS][256];
   private static final int[][] tint2dValGen = new int[TINT2D_SLOTS][256];
   private static final Object[][] tint2dSlotBiomeKey = new Object[TINT2D_SLOTS][TINT2D_BIOME_SLOTS];
   private static final int[][] tint2dSlotBiomeVal = new int[TINT2D_SLOTS][TINT2D_BIOME_SLOTS];
   private static final int[] tint2dSlotBiomeCount = new int[TINT2D_SLOTS];
   private static int airId = -1;
   private static final IdentityHashMap<BlockStateModelPart, Integer> partIds = new IdentityHashMap<>();
   private static final IdentityHashMap<BlockStateModel, Integer> modelIds = new IdentityHashMap<>();
   private static final IdentityHashMap<BlockStateModel, Integer> modelTraits = new IdentityHashMap<>();
   private static final IdentityHashMap<BlockStateModelPart, Integer> partTraits = new IdentityHashMap<>();
   private static final IdentityHashMap<VoxelShape, Integer> shapeIds = new IdentityHashMap<>();
   private static long[] shapeMaskTable = new long[64 * 4];
   private static int[] shapeMaskIds = new int[64];
   private static int shapeMaskCount;
   private static final int[] shapeRowsScratch = new int[16];
   private static final boolean[] shapeOffGridScratch = new boolean[1];
   private static final int[] defineOcclusionScratch = new int[6];
   private static final BlockPos.MutableBlockPos customSeedPos = new BlockPos.MutableBlockPos();
   private static final IdentityHashMap<SpriteContents, Integer> spriteIds = new IdentityHashMap<>();
   private static final ArrayList<SpriteContents> sprites = new ArrayList<>();
   private static final IdentityHashMap<FluidModel, Integer> fluidModelIds = new IdentityHashMap<>();
   private static final IdentityHashMap<Fluid, Integer> fluidGroups = new IdentityHashMap<>();

   private static final int TRAIT_UNCULLED = 1;
   private static final int TRAIT_RANDOM = 2;
   private static final int TRAIT_LAYER_SHIFT = 4;

   private static long defAddress;
   private static int defCapacity;
   private static int defLength;
   private static int recordStart = -1;
   private static long jobAddress;
   private static long resultAddress;
   private static int resultCapacity;
   private static long referenceAddress;
   private static int referenceCapacity;
   private static SectionBufferBuilderPack verifyPack;
   private static int nextJob = 1;
   private static int[] pendingKeys = new int[64];
   private static Job[] pendingJobs = new Job[64];
   @SuppressWarnings("unchecked")
   private static List<BlockEntity>[] pendingBlockEntities = (List<BlockEntity>[])new List<?>[64];
   private static int pendingCount;
   private static int pendingTombstones;
   private static final ArrayList<Runnable> parked = new ArrayList<>();
   private static final ArrayList<Runnable> parkedDrain = new ArrayList<>();
   private static List<BlockEntity> currentBlockEntities;
   private static final boolean[] skyFlat = new boolean[1];
   private static final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();

   private Web263MeshOffload() {
   }

   private static int mixKey32(int x) {
      x ^= x >>> 16;
      x *= 0x7FEB352D;
      x ^= x >>> 15;
      return x;
   }

   private static void pendingRehash(final int newCap) {
      int[] oldKeys = pendingKeys;
      Job[] oldJobs = pendingJobs;
      List<BlockEntity>[] oldBes = pendingBlockEntities;
      int[] nk = new int[newCap];
      Job[] nj = new Job[newCap];
      @SuppressWarnings("unchecked")
      List<BlockEntity>[] nb = (List<BlockEntity>[])new List<?>[newCap];
      int mask = newCap - 1;
      for (int i = 0; i < oldKeys.length; i++) {
         int k = oldKeys[i];
         if (k > 0) {
            int slot = mixKey32(k) & mask;
            while (nk[slot] != 0) {
               slot = (slot + 1) & mask;
            }
            nk[slot] = k;
            nj[slot] = oldJobs[i];
            nb[slot] = oldBes[i];
         }
      }
      pendingKeys = nk;
      pendingJobs = nj;
      pendingBlockEntities = nb;
      pendingTombstones = 0;
   }

   private static void pendingPut(final int jobId, final Job job, final List<BlockEntity> bes) {
      if ((pendingCount + pendingTombstones + 1) * 2 >= pendingKeys.length) {
         int newCap = pendingCount * 4 >= pendingKeys.length ? pendingKeys.length * 2 : pendingKeys.length;
         pendingRehash(newCap);
      }
      int[] keys = pendingKeys;
      int mask = keys.length - 1;
      int slot = mixKey32(jobId) & mask;
      int firstTomb = -1;
      for (;;) {
         int k = keys[slot];
         if (k == 0) {
            int dst = firstTomb >= 0 ? firstTomb : slot;
            if (firstTomb >= 0) {
               pendingTombstones--;
            }
            keys[dst] = jobId;
            pendingJobs[dst] = job;
            pendingBlockEntities[dst] = bes;
            pendingCount++;
            return;
         }
         if (k == jobId) {
            pendingJobs[slot] = job;
            pendingBlockEntities[slot] = bes;
            return;
         }
         if (k == -1 && firstTomb < 0) {
            firstTomb = slot;
         }
         slot = (slot + 1) & mask;
      }
   }

   private static int pendingRemoveSlot(final int jobId) {
      if (jobId <= 0 || pendingCount == 0) {
         return -1;
      }
      int[] keys = pendingKeys;
      int mask = keys.length - 1;
      int slot = mixKey32(jobId) & mask;
      for (;;) {
         int k = keys[slot];
         if (k == 0) {
            return -1;
         }
         if (k == jobId) {
            keys[slot] = -1;
            pendingCount--;
            pendingTombstones++;
            return slot;
         }
         slot = (slot + 1) & mask;
      }
   }

   private static void pendingClear() {
      java.util.Arrays.fill(pendingKeys, 0);
      java.util.Arrays.fill(pendingJobs, null);
      java.util.Arrays.fill(pendingBlockEntities, null);
      pendingCount = 0;
      pendingTombstones = 0;
   }

   private static void clearShapeMasks() {
      java.util.Arrays.fill(shapeMaskIds, 0);
      shapeMaskCount = 0;
   }

   public static boolean saturated() {
      Bridge b = bridge;
      return b != null && !broken && (b.caps() & CAP_ACTIVE) != 0 && b.capacity() <= 0;
   }

   public static void park(final Runnable rearm) {
      parked.add(rearm);
      Bridge b = bridge;
      if (b != null) {
         b.note(NOTE_PARKED, parked.size(), 0);
      }
   }

   public static void onDispose() {
      epoch++;
      epochCompiler = null;
      pendingClear();
      parked.clear();
      parkedDrain.clear();
      currentBlockEntities = null;
      java.util.Arrays.fill(centerFlatScratch, null);
      java.util.Arrays.fill(centerPaletteScratch, null);
      java.util.Arrays.fill(neighborPaletteScratch, null);
      known = new byte[0];
      stateNeed = new int[0];
      stateBits = new byte[0];
      stateExtra = new byte[0];
      stateOccludes = new byte[0];
      stateUnculled = new byte[0];
      stateTints = new BlockTintSource[0][];
      stateFluidTint = new BlockTintSource[0];
      stateTint2dMask = new byte[0];
      stateUniformTintGen = new int[0];
      stateUniformTint0 = new int[0];
      stateUniformFluidTint = new int[0];
      partIds.clear();
      modelIds.clear();
      modelTraits.clear();
      partTraits.clear();
      shapeIds.clear();
      clearShapeMasks();
      spriteIds.clear();
      sprites.clear();
      fluidModelIds.clear();
      fluidGroups.clear();
      java.util.Arrays.fill(stencilChunks, null);
      java.util.Arrays.fill(stencilColBiome, null);
      java.util.Arrays.fill(col2dBiome, null);
      java.util.Arrays.fill(tint2dSlotSource, null);
      for (int s = 0; s < TINT2D_SLOTS; s++) {
         java.util.Arrays.fill(tint2dSlotBiomeKey[s], null);
         tint2dSlotBiomeCount[s] = 0;
      }
      if (resultAddress != 0L) {
         MemoryUtil.nmemFree(resultAddress);
         resultAddress = 0L;
         resultCapacity = 0;
      }
      if (jobAddress != 0L) {
         MemoryUtil.nmemFree(jobAddress);
         jobAddress = 0L;
      }
      if (defAddress != 0L) {
         MemoryUtil.nmemFree(defAddress);
         defAddress = 0L;
         defCapacity = 0;
         defLength = 0;
      }
      if (referenceAddress != 0L) {
         MemoryUtil.nmemFree(referenceAddress);
         referenceAddress = 0L;
         referenceCapacity = 0;
      }
      if (verifyPack != null) {
         verifyPack.close();
         verifyPack = null;
      }
      Bridge b = bridge;
      if (b != null) {
         b.onDispose();
      }
   }

   public static boolean web263LowEnd;
   private static final long PUBLISH_BUDGET_NANOS = 4_000_000L;
   private static final long PUBLISH_BURST_BUDGET_NANOS = 7_000_000L;
   private static final long LOW_END_PUBLISH_BUDGET_NANOS = 2_500_000L;
   private static final long LOW_END_PUBLISH_BURST_BUDGET_NANOS = 4_000_000L;
   private static final int MAX_PUBLISHES_PER_FRAME = 8;
   private static final int LOW_END_MAX_PUBLISHES_PER_FRAME = 4;
   private static final int MAX_PUBLISH_BYTES_PER_FRAME = 1024 * 1024;
   private static final int LOW_END_MAX_PUBLISH_BYTES_PER_FRAME = 512 * 1024;

   private static boolean isThroughputMode() {
      net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
      return mc == null
         || mc.level == null
         || mc.gui == null
         || mc.gui.overlay() != null
         || mc.gui.screen() instanceof net.minecraft.client.gui.screens.LevelLoadingScreen;
   }

   public static void frame() {
      Bridge b = bridge;
      if (b == null) {
         return;
      }

      boolean bounded = !isThroughputMode();
      boolean lowEnd = web263LowEnd;
      long budget = lowEnd
         ? (pendingCount >= 16 ? LOW_END_PUBLISH_BURST_BUDGET_NANOS : LOW_END_PUBLISH_BUDGET_NANOS)
         : (pendingCount >= 16 ? PUBLISH_BURST_BUDGET_NANOS : PUBLISH_BUDGET_NANOS);
      long deadline = bounded ? System.nanoTime() + budget : Long.MAX_VALUE;
      int maxPublishes = bounded ? (lowEnd ? LOW_END_MAX_PUBLISHES_PER_FRAME : MAX_PUBLISHES_PER_FRAME) : Integer.MAX_VALUE;
      int maxBytes = bounded ? (lowEnd ? LOW_END_MAX_PUBLISH_BYTES_PER_FRAME : MAX_PUBLISH_BYTES_PER_FRAME) : Integer.MAX_VALUE;
      int published = 0;
      int publishedBytes = 0;

      int length;
      while ((length = b.peek()) >= 0) {
         if (bounded && published > 0 && (published >= maxPublishes || publishedBytes >= maxBytes || System.nanoTime() >= deadline)) {
            break;
         }

         if (length > resultCapacity || resultAddress == 0L) {
            resultCapacity = Math.max(length, Math.max(1 << 20, resultCapacity * 2));
            resultAddress = resultAddress == 0L ? MemoryUtil.nmemAlloc(resultCapacity) : MemoryUtil.nmemRealloc(resultAddress, resultCapacity);
         }

         b.take(resultAddress);
         if (length < RESULT_HEADER) {
            continue;
         }

         long r = resultAddress;
         int jobId = MemoryUtil.memGetInt(r + 4L);
         int resultEpoch = MemoryUtil.memGetInt(r + 8L);
         int status = MemoryUtil.memGetInt(r + 12L);
         int slot = pendingRemoveSlot(jobId);
         if (slot < 0) {
            continue;
         }
         Job pJob = pendingJobs[slot];
         List<BlockEntity> pBes = pendingBlockEntities[slot];
         pendingJobs[slot] = null;
         pendingBlockEntities[slot] = null;

         if (pJob.web263Cancelled()) {
            b.note(NOTE_STALE, jobId, 0);
            continue;
         }

         boolean usable = status == 0 && resultEpoch == epoch;
         if (!usable) {
            b.note(NOTE_DECLINED, jobId, status);
         }

         long start = System.nanoTime();
         currentBlockEntities = pBes;

         try {
            pJob.web263Complete(usable ? r : 0L);
         } catch (Throwable t) {
            System.out.println("[26.3-web] mesh worker: publishing job " + jobId + " failed: " + t);
            b.note(NOTE_ERROR, jobId, 1);
            if (usable && !pJob.web263Cancelled()) {
               try {
                  pJob.web263Complete(0L);
               } catch (Throwable fallbackErr) {
                  System.out.println("[26.3-web] mesh worker: fallback compile for job " + jobId + " failed: " + fallbackErr);
                  b.note(NOTE_ERROR, jobId, 3);
               }
            }
         } finally {
            currentBlockEntities = null;
         }

         published++;
         publishedBytes += length;
         long end = System.nanoTime();
         b.note(NOTE_PUBLISH_MICROS, (int)((end - start) / 1000L), 0);
         if (bounded && (published >= maxPublishes || publishedBytes >= maxBytes || end >= deadline)) {
            break;
         }
      }

      if (!parked.isEmpty() && !saturated()) {
         parkedDrain.clear();
         parkedDrain.addAll(parked);
         parked.clear();

         for (int i = 0, n = parkedDrain.size(); i < n; i++) {
            parkedDrain.get(i).run();
         }
         parkedDrain.clear();
      }
   }

   public static boolean trySubmit(final Job job, final SectionPos sectionPos, final RenderSectionRegion region, final SectionCompiler compiler) {
      Bridge b = bridge;
      if (b == null || broken) {
         return false;
      }

      int caps = b.caps();
      if ((caps & CAP_ACTIVE) == 0) {
         return false;
      }

      boolean ambientOcclusion = compiler.web263AmbientOcclusion();
      if (ambientOcclusion && (caps & CAP_AO) == 0) {
         return false;
      }

      SectionCopy[] sections = region.web263Sections();
      SectionCopy center = sections[13];
      if (!center.web263HasBlocks() || center.web263Debug()) {
         return false;
      }

      try {
         int resync = b.resyncEpoch();
         if (compiler != epochCompiler || resync != lastResyncEpoch) {
            lastResyncEpoch = resync;
            reset(compiler, b);
         }

         return snapshot(b, caps, job, sectionPos, region, compiler, sections, ambientOcclusion);
      } catch (Throwable t) {
         broken = true;
         System.out.println("[26.3-web] mesh worker disabled, snapshot failed: " + t);
         b.note(NOTE_ERROR, 0, 2);
         return false;
      }
   }

   private static void fillShorts(long at, final int count, final long packed4, final short sid) {
      int i = 0;
      for (; i + 4 <= count; i += 4) {
         MemoryUtil.memPutLong(at, packed4);
         at += 8L;
      }
      if (i + 2 <= count) {
         MemoryUtil.memPutInt(at, (int)packed4);
         at += 4L;
         i += 2;
      }
      if (i < count) {
         MemoryUtil.memPutShort(at, sid);
      }
   }

   private static boolean snapshot(
      final Bridge b,
      final int caps,
      final Job job,
      final SectionPos sectionPos,
      final RenderSectionRegion region,
      final SectionCompiler compiler,
      final SectionCopy[] sections,
      final boolean ambientOcclusion
   ) {
      long startNanos = System.nanoTime();
      final int pad = ambientOcclusion ? 2 : 1;
      final int HALO = 16 + 2 * pad;
      final int cells = HALO * HALO * HALO;
      long base = jobAddress;
      long statesAt = base + JOB_STATES;
      long lightAt = statesAt + 2L * cells;
      long extraBase = lightAt + cells;
      int originX = sectionPos.minBlockX();
      int originY = sectionPos.minBlockY();
      int originZ = sectionPos.minBlockZ();
      int haloMask = NEED_NEVER_NEIGHBOUR | NEED_SHAPES | (ambientOcclusion ? NEED_DYNAMIC_NEIGHBOUR : 0);
      int missing = ~caps & NEED_MASK;
      int need = 0;
      int offender = -1;
      int air = airId;
      short airShort = (short)air;
      long airPacked4 = (airShort & 0xFFFFL) * 0x0001000100010001L;

      // Palette-first center inspection: resolve used center states and early-decline BEFORE unpacking 4,096 blocks or reading 26 neighbors
      SectionCopy center = sections[13];
      int centerPalSize = center.web263CopyPalette(centerPaletteScratch);
      boolean centerUnpacked = false;
      boolean anyCenterBits = false;
      if (centerPalSize == 0) {
         return false;
      } else if (centerPalSize == 1) {
         int id = idOf(centerPaletteScratch[0], compiler);
         centerPalIds[0] = (short)id;
         byte b0 = stateBits[id];
         centerPalBits[0] = b0;
         anyCenterBits = b0 != 0;
         int n = stateNeed[id];
         if ((n & (missing | NEED_NEVER | NEED_NEVER_NEIGHBOUR)) != 0) {
            offender = id;
         }
         need |= n & ~NEED_DYNAMIC_NEIGHBOUR;
         if (offender >= 0 || (need & (NEED_NEVER | NEED_NEVER_NEIGHBOUR)) != 0 || (need & missing) != 0) {
            b.note(NOTE_FALLBACK, need, offender);
            flushDefinitions(b);
            return false;
         }
      } else if (centerPalSize > 1 && centerPalSize <= 64) {
         long usedMask = center.web263UsedMask(centerPalSize);
         for (int p = 0; p < centerPalSize; p++) {
            if ((usedMask & (1L << p)) != 0L) {
               int id = idOf(centerPaletteScratch[p], compiler);
               centerPalIds[p] = (short)id;
               byte bp = stateBits[id];
               centerPalBits[p] = bp;
               if (bp != 0) {
                  anyCenterBits = true;
               }
               int n = stateNeed[id];
               if ((n & (missing | NEED_NEVER | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) {
                  offender = id;
               }
               need |= n & ~NEED_DYNAMIC_NEIGHBOUR;
            }
         }
         if (offender >= 0 || (need & (NEED_NEVER | NEED_NEVER_NEIGHBOUR)) != 0 || (need & missing) != 0) {
            b.note(NOTE_FALLBACK, need, offender);
            flushDefinitions(b);
            return false;
         }
      } else if (centerPalSize > 64) {
         java.util.Arrays.fill(centerPalIds, 0, centerPalSize, (short)-1);
      } else {
         if (!center.web263UnpackInto(centerFlatScratch)) {
            return false;
         }
      }

      BlockState last = null;
      int lastId = air;

      for (int sz = 0; sz < 3; sz++) {
         int z0 = sz == 0 ? 16 - pad : 0;
         int z1 = sz == 2 ? pad - 1 : 15;
         int dz = sz == 0 ? 0 : (sz == 1 ? pad : 16 + pad);

         for (int sy = 0; sy < 3; sy++) {
            int y0 = sy == 0 ? 16 - pad : 0;
            int y1 = sy == 2 ? pad - 1 : 15;
            int dy = sy == 0 ? 0 : (sy == 1 ? pad : 16 + pad);

            for (int sx = 0; sx < 3; sx++) {
               if (sx == 1 && sy == 1 && sz == 1) {
                  continue;
               }

               int x0 = sx == 0 ? 16 - pad : 0;
               int x1 = sx == 2 ? pad - 1 : 15;
               int dx = sx == 0 ? 0 : (sx == 1 ? pad : 16 + pad);
               int rowLen = x1 - x0 + 1;
               SectionCopy neighbor = sections[sx + sy * 3 + sz * 9];

               if (!neighbor.web263HasBlocks()) {
                  if (rowLen == 16) {
                     for (int ly = y0; ly <= y1; ly++) {
                        int yRow = (dy + ly - y0) * HALO;
                        for (int lz = z0; lz <= z1; lz++) {
                           long rowAt = statesAt + 2L * ((yRow + (dz + lz - z0)) * HALO + dx);
                           MemoryUtil.memPutLong(rowAt, airPacked4);
                           MemoryUtil.memPutLong(rowAt + 8L, airPacked4);
                           MemoryUtil.memPutLong(rowAt + 16L, airPacked4);
                           MemoryUtil.memPutLong(rowAt + 24L, airPacked4);
                        }
                     }
                  } else if (rowLen == 2) {
                     int airPacked2 = (int)airPacked4;
                     for (int ly = y0; ly <= y1; ly++) {
                        int yRow = (dy + ly - y0) * HALO;
                        for (int lz = z0; lz <= z1; lz++) {
                           long rowAt = statesAt + 2L * ((yRow + (dz + lz - z0)) * HALO + dx);
                           MemoryUtil.memPutInt(rowAt, airPacked2);
                        }
                     }
                  } else {
                     for (int ly = y0; ly <= y1; ly++) {
                        int yRow = (dy + ly - y0) * HALO;
                        for (int lz = z0; lz <= z1; lz++) {
                           long rowAt = statesAt + 2L * ((yRow + (dz + lz - z0)) * HALO + dx);
                           fillShorts(rowAt, rowLen, airPacked4, airShort);
                        }
                     }
                  }
               } else {
                  BlockState single = neighbor.web263SingleState();
                  if (single != null) {
                     if (single != last) {
                        last = single;
                        lastId = idOf(single, compiler);
                        int n = stateNeed[lastId] & haloMask;
                        if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) {
                           offender = lastId;
                        }
                        need |= n;
                     }
                     short sid = (short)lastId;
                     long packed4 = (sid & 0xFFFFL) * 0x0001000100010001L;
                     if (rowLen == 16) {
                        for (int ly = y0; ly <= y1; ly++) {
                           int yRow = (dy + ly - y0) * HALO;
                           for (int lz = z0; lz <= z1; lz++) {
                              long rowAt = statesAt + 2L * ((yRow + (dz + lz - z0)) * HALO + dx);
                              MemoryUtil.memPutLong(rowAt, packed4);
                              MemoryUtil.memPutLong(rowAt + 8L, packed4);
                              MemoryUtil.memPutLong(rowAt + 16L, packed4);
                              MemoryUtil.memPutLong(rowAt + 24L, packed4);
                           }
                        }
                     } else if (rowLen == 2) {
                        int packed2 = (int)packed4;
                        for (int ly = y0; ly <= y1; ly++) {
                           int yRow = (dy + ly - y0) * HALO;
                           for (int lz = z0; lz <= z1; lz++) {
                              long rowAt = statesAt + 2L * ((yRow + (dz + lz - z0)) * HALO + dx);
                              MemoryUtil.memPutInt(rowAt, packed2);
                           }
                        }
                     } else {
                        for (int ly = y0; ly <= y1; ly++) {
                           int yRow = (dy + ly - y0) * HALO;
                           for (int lz = z0; lz <= z1; lz++) {
                              long rowAt = statesAt + 2L * ((yRow + (dz + lz - z0)) * HALO + dx);
                              fillShorts(rowAt, rowLen, packed4, sid);
                           }
                        }
                     }
                  } else {
                     int nPalSize = neighbor.web263CopyPalette(neighborPaletteScratch);
                     if (nPalSize > 1) {
                        java.util.Arrays.fill(neighborPalIds, 0, nPalSize, -1);
                        if (rowLen == 16) {
                           for (int ly = y0; ly <= y1; ly++) {
                              int yBase = ly << 8;
                              int yRow = (dy + ly - y0) * HALO;
                              for (int lz = z0; lz <= z1; lz++) {
                                 neighbor.web263UnpackRow(yBase | (lz << 4) | x0, 16, neighborRowIdxScratch);
                                 long rowAt = statesAt + 2L * ((yRow + (dz + lz - z0)) * HALO + dx);
                                 for (int k = 0; k < 16; k += 4) {
                                    int p0 = neighborRowIdxScratch[k];
                                    int id0 = neighborPalIds[p0];
                                    if (id0 < 0) {
                                       id0 = idOf(neighborPaletteScratch[p0], compiler);
                                       neighborPalIds[p0] = id0;
                                       int n = stateNeed[id0] & haloMask;
                                       if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) offender = id0;
                                       need |= n;
                                    }
                                    int p1 = neighborRowIdxScratch[k + 1];
                                    int id1 = neighborPalIds[p1];
                                    if (id1 < 0) {
                                       id1 = idOf(neighborPaletteScratch[p1], compiler);
                                       neighborPalIds[p1] = id1;
                                       int n = stateNeed[id1] & haloMask;
                                       if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) offender = id1;
                                       need |= n;
                                    }
                                    int p2 = neighborRowIdxScratch[k + 2];
                                    int id2 = neighborPalIds[p2];
                                    if (id2 < 0) {
                                       id2 = idOf(neighborPaletteScratch[p2], compiler);
                                       neighborPalIds[p2] = id2;
                                       int n = stateNeed[id2] & haloMask;
                                       if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) offender = id2;
                                       need |= n;
                                    }
                                    int p3 = neighborRowIdxScratch[k + 3];
                                    int id3 = neighborPalIds[p3];
                                    if (id3 < 0) {
                                       id3 = idOf(neighborPaletteScratch[p3], compiler);
                                       neighborPalIds[p3] = id3;
                                       int n = stateNeed[id3] & haloMask;
                                       if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) offender = id3;
                                       need |= n;
                                    }
                                    long w = (id0 & 0xFFFFL)
                                       | ((id1 & 0xFFFFL) << 16)
                                       | ((id2 & 0xFFFFL) << 32)
                                       | ((id3 & 0xFFFFL) << 48);
                                    MemoryUtil.memPutLong(rowAt, w);
                                    rowAt += 8L;
                                 }
                              }
                           }
                        } else if (rowLen == 2) {
                           for (int ly = y0; ly <= y1; ly++) {
                              int yBase = ly << 8;
                              int yRow = (dy + ly - y0) * HALO;
                              for (int lz = z0; lz <= z1; lz++) {
                                 neighbor.web263UnpackRow(yBase | (lz << 4) | x0, 2, neighborRowIdxScratch);
                                 int p0 = neighborRowIdxScratch[0];
                                 int id0 = neighborPalIds[p0];
                                 if (id0 < 0) {
                                    id0 = idOf(neighborPaletteScratch[p0], compiler);
                                    neighborPalIds[p0] = id0;
                                    int n = stateNeed[id0] & haloMask;
                                    if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) offender = id0;
                                    need |= n;
                                 }
                                 int p1 = neighborRowIdxScratch[1];
                                 int id1 = neighborPalIds[p1];
                                 if (id1 < 0) {
                                    id1 = idOf(neighborPaletteScratch[p1], compiler);
                                    neighborPalIds[p1] = id1;
                                    int n = stateNeed[id1] & haloMask;
                                    if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) offender = id1;
                                    need |= n;
                                 }
                                 long rowAt = statesAt + 2L * ((yRow + (dz + lz - z0)) * HALO + dx);
                                 MemoryUtil.memPutInt(rowAt, (id0 & 0xFFFF) | ((id1 & 0xFFFF) << 16));
                              }
                           }
                        } else {
                           for (int ly = y0; ly <= y1; ly++) {
                              int yBase = ly << 8;
                              int yRow = (dy + ly - y0) * HALO;
                              for (int lz = z0; lz <= z1; lz++) {
                                 neighbor.web263UnpackRow(yBase | (lz << 4) | x0, rowLen, neighborRowIdxScratch);
                                 long rowAt = statesAt + 2L * ((yRow + (dz + lz - z0)) * HALO + dx);
                                 for (int k = 0; k < rowLen; k++) {
                                    int p = neighborRowIdxScratch[k];
                                    int id = neighborPalIds[p];
                                    if (id < 0) {
                                       id = idOf(neighborPaletteScratch[p], compiler);
                                       neighborPalIds[p] = id;
                                       int n = stateNeed[id] & haloMask;
                                       if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) {
                                          offender = id;
                                       }
                                       need |= n;
                                    }
                                    MemoryUtil.memPutShort(rowAt, (short)id);
                                    rowAt += 2L;
                                 }
                              }
                           }
                        }
                     } else {
                        for (int ly = y0; ly <= y1; ly++) {
                           int yRow = (dy + ly - y0) * HALO;
                           for (int lz = z0; lz <= z1; lz++) {
                              long rowAt = statesAt + 2L * ((yRow + (dz + lz - z0)) * HALO + dx);
                              int lx = x0;
                              for (; lx + 3 <= x1; lx += 4) {
                                 BlockState s0 = neighbor.web263GetLocal(lx, ly, lz);
                                 if (s0 != last) {
                                    last = s0;
                                    lastId = idOf(s0, compiler);
                                    int n = stateNeed[lastId] & haloMask;
                                    if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) offender = lastId;
                                    need |= n;
                                 }
                                 int id0 = lastId;
                                 BlockState s1 = neighbor.web263GetLocal(lx + 1, ly, lz);
                                 if (s1 != last) {
                                    last = s1;
                                    lastId = idOf(s1, compiler);
                                    int n = stateNeed[lastId] & haloMask;
                                    if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) offender = lastId;
                                    need |= n;
                                 }
                                 int id1 = lastId;
                                 BlockState s2 = neighbor.web263GetLocal(lx + 2, ly, lz);
                                 if (s2 != last) {
                                    last = s2;
                                    lastId = idOf(s2, compiler);
                                    int n = stateNeed[lastId] & haloMask;
                                    if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) offender = lastId;
                                    need |= n;
                                 }
                                 int id2 = lastId;
                                 BlockState s3 = neighbor.web263GetLocal(lx + 3, ly, lz);
                                 if (s3 != last) {
                                    last = s3;
                                    lastId = idOf(s3, compiler);
                                    int n = stateNeed[lastId] & haloMask;
                                    if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) offender = lastId;
                                    need |= n;
                                 }
                                 long w = (id0 & 0xFFFFL)
                                    | ((id1 & 0xFFFFL) << 16)
                                    | ((id2 & 0xFFFFL) << 32)
                                    | ((lastId & 0xFFFFL) << 48);
                                 MemoryUtil.memPutLong(rowAt, w);
                                 rowAt += 8L;
                              }
                              for (; lx <= x1; lx++) {
                                 BlockState s = neighbor.web263GetLocal(lx, ly, lz);
                                 if (s != last) {
                                    last = s;
                                    lastId = idOf(s, compiler);
                                    int n = stateNeed[lastId] & haloMask;
                                    if ((n & (missing | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) {
                                       offender = lastId;
                                    }
                                    need |= n;
                                 }
                                 MemoryUtil.memPutShort(rowAt, (short)lastId);
                                 rowAt += 2L;
                              }
                           }
                        }
                     }
                  }
               }
            }
         }
      }

      if (offender >= 0 || (need & (NEED_NEVER | NEED_NEVER_NEIGHBOUR)) != 0 || (need & missing) != 0) {
         b.note(NOTE_FALLBACK, need, offender);
         flushDefinitions(b);
         return false;
      }

      List<BlockEntity> blockEntities = null;
      long extraAt = extraBase;
      BlockPos.MutableBlockPos pos = scratchPos;
      int extraCount = 0;

      if (centerPalSize == 1) {
         short sid = centerPalIds[0];
         long packed4 = (sid & 0xFFFFL) * 0x0001000100010001L;
         int bits = centerPalBits[0];
         for (int ly = 0; ly < 16; ly++) {
            int yRow = (pad + ly) * HALO;
            for (int lz = 0; lz < 16; lz++) {
               long rowAt = statesAt + 2L * ((yRow + (pad + lz)) * HALO + pad);
               MemoryUtil.memPutLong(rowAt, packed4);
               MemoryUtil.memPutLong(rowAt + 8L, packed4);
               MemoryUtil.memPutLong(rowAt + 16L, packed4);
               MemoryUtil.memPutLong(rowAt + 24L, packed4);
               if (bits != 0) {
                  int row = (ly << 8) | (lz << 4);
                  for (int lx = 0; lx < 16; lx++) {
                     if ((bits & BIT_BLOCK_ENTITY) != 0) {
                        BlockEntity blockEntity = region.getBlockEntity(pos.set(originX + lx, originY + ly, originZ + lz));
                        if (blockEntity != null) {
                           if (blockEntities == null) {
                              blockEntities = new ArrayList<>();
                           }
                           blockEntities.add(blockEntity);
                        }
                     }
                     if ((bits & BIT_EXTRA) != 0) {
                        extraCells[extraCount++] = row | lx;
                     }
                  }
               }
            }
         }
      } else if (centerPalSize > 1) {
         center.web263UnpackStorage(centerIdxScratch);
         centerUnpacked = true;
         boolean lazyResolve = centerPalSize > 64;
         if (!anyCenterBits && !lazyResolve) {
            for (int ly = 0; ly < 16; ly++) {
               int yBase = ly << 8;
               int yRow = (pad + ly) * HALO;
               for (int lz = 0; lz < 16; lz++) {
                  int row = yBase | (lz << 4);
                  long rowAt = statesAt + 2L * ((yRow + (pad + lz)) * HALO + pad);
                  for (int lx = 0; lx < 16; lx += 4) {
                     int r0 = row | lx;
                     long w = (centerPalIds[centerIdxScratch[r0]] & 0xFFFFL)
                        | ((centerPalIds[centerIdxScratch[r0 + 1]] & 0xFFFFL) << 16)
                        | ((centerPalIds[centerIdxScratch[r0 + 2]] & 0xFFFFL) << 32)
                        | ((centerPalIds[centerIdxScratch[r0 + 3]] & 0xFFFFL) << 48);
                     MemoryUtil.memPutLong(rowAt, w);
                     rowAt += 8L;
                  }
               }
            }
         } else if (!lazyResolve) {
            for (int ly = 0; ly < 16; ly++) {
               int yBase = ly << 8;
               int yRow = (pad + ly) * HALO;
               for (int lz = 0; lz < 16; lz++) {
                  int row = yBase | (lz << 4);
                  long rowAt = statesAt + 2L * ((yRow + (pad + lz)) * HALO + pad);
                  for (int lx = 0; lx < 16; lx += 4) {
                     int r0 = row | lx;
                     int p0 = centerIdxScratch[r0];
                     int p1 = centerIdxScratch[r0 + 1];
                     int p2 = centerIdxScratch[r0 + 2];
                     int p3 = centerIdxScratch[r0 + 3];
                     long w = (centerPalIds[p0] & 0xFFFFL)
                        | ((centerPalIds[p1] & 0xFFFFL) << 16)
                        | ((centerPalIds[p2] & 0xFFFFL) << 32)
                        | ((centerPalIds[p3] & 0xFFFFL) << 48);
                     MemoryUtil.memPutLong(rowAt, w);
                     rowAt += 8L;
                     int b0 = centerPalBits[p0];
                     int b1 = centerPalBits[p1];
                     int b2 = centerPalBits[p2];
                     int b3 = centerPalBits[p3];
                     if ((b0 | b1 | b2 | b3) != 0) {
                        if (b0 != 0) {
                           if ((b0 & BIT_BLOCK_ENTITY) != 0) {
                              BlockEntity blockEntity = region.getBlockEntity(pos.set(originX + lx, originY + ly, originZ + lz));
                              if (blockEntity != null) {
                                 if (blockEntities == null) blockEntities = new ArrayList<>();
                                 blockEntities.add(blockEntity);
                              }
                           }
                           if ((b0 & BIT_EXTRA) != 0) extraCells[extraCount++] = r0;
                        }
                        if (b1 != 0) {
                           if ((b1 & BIT_BLOCK_ENTITY) != 0) {
                              BlockEntity blockEntity = region.getBlockEntity(pos.set(originX + lx + 1, originY + ly, originZ + lz));
                              if (blockEntity != null) {
                                 if (blockEntities == null) blockEntities = new ArrayList<>();
                                 blockEntities.add(blockEntity);
                              }
                           }
                           if ((b1 & BIT_EXTRA) != 0) extraCells[extraCount++] = r0 + 1;
                        }
                        if (b2 != 0) {
                           if ((b2 & BIT_BLOCK_ENTITY) != 0) {
                              BlockEntity blockEntity = region.getBlockEntity(pos.set(originX + lx + 2, originY + ly, originZ + lz));
                              if (blockEntity != null) {
                                 if (blockEntities == null) blockEntities = new ArrayList<>();
                                 blockEntities.add(blockEntity);
                              }
                           }
                           if ((b2 & BIT_EXTRA) != 0) extraCells[extraCount++] = r0 + 2;
                        }
                        if (b3 != 0) {
                           if ((b3 & BIT_BLOCK_ENTITY) != 0) {
                              BlockEntity blockEntity = region.getBlockEntity(pos.set(originX + lx + 3, originY + ly, originZ + lz));
                              if (blockEntity != null) {
                                 if (blockEntities == null) blockEntities = new ArrayList<>();
                                 blockEntities.add(blockEntity);
                              }
                           }
                           if ((b3 & BIT_EXTRA) != 0) extraCells[extraCount++] = r0 + 3;
                        }
                     }
                  }
               }
            }
         } else {
            for (int ly = 0; ly < 16; ly++) {
               int yBase = ly << 8;
               int yRow = (pad + ly) * HALO;
               for (int lz = 0; lz < 16; lz++) {
                  int row = yBase | (lz << 4);
                  long rowAt = statesAt + 2L * ((yRow + (pad + lz)) * HALO + pad);
                  for (int lx = 0; lx < 16; lx += 4) {
                     long w = 0L;
                     for (int k = 0; k < 4; k++) {
                        int x = lx + k;
                        int p = centerIdxScratch[row | x];
                        short sid = centerPalIds[p];
                        if (sid == -1) {
                           int id = idOf(centerPaletteScratch[p], compiler);
                           sid = (short)id;
                           centerPalIds[p] = sid;
                           centerPalBits[p] = stateBits[id];
                           int n = stateNeed[id];
                           if ((n & (missing | NEED_NEVER | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) {
                              offender = id;
                           }
                           need |= n & ~NEED_DYNAMIC_NEIGHBOUR;
                        }
                        w |= (sid & 0xFFFFL) << (k << 4);
                        int bits = centerPalBits[p];
                        if (bits != 0 && offender < 0) {
                           if ((bits & BIT_BLOCK_ENTITY) != 0) {
                              BlockEntity blockEntity = region.getBlockEntity(pos.set(originX + x, originY + ly, originZ + lz));
                              if (blockEntity != null) {
                                 if (blockEntities == null) {
                                    blockEntities = new ArrayList<>();
                                 }
                                 blockEntities.add(blockEntity);
                              }
                           }
                           if ((bits & BIT_EXTRA) != 0) {
                              extraCells[extraCount++] = row | x;
                           }
                        }
                     }
                     MemoryUtil.memPutLong(rowAt, w);
                     rowAt += 8L;
                  }
               }
            }
         }
      } else {
         last = null;
         int lastBits = 0;
         for (int ly = 0; ly < 16; ly++) {
            int yBase = ly << 8;
            int yRow = (pad + ly) * HALO;
            for (int lz = 0; lz < 16; lz++) {
               int row = yBase | (lz << 4);
               long rowAt = statesAt + 2L * ((yRow + (pad + lz)) * HALO + pad);
               for (int lx = 0; lx < 16; lx += 4) {
                  long w = 0L;
                  for (int k = 0; k < 4; k++) {
                     int x = lx + k;
                     BlockState s = centerFlatScratch[row | x];
                     if (s != last) {
                        last = s;
                        lastId = idOf(s, compiler);
                        lastBits = stateBits[lastId];
                        int n = stateNeed[lastId];
                        if ((n & (missing | NEED_NEVER | NEED_NEVER_NEIGHBOUR)) != 0 && offender < 0) {
                           offender = lastId;
                        }
                        need |= n & ~NEED_DYNAMIC_NEIGHBOUR;
                     }
                     w |= (lastId & 0xFFFFL) << (k << 4);
                     if (lastBits != 0 && offender < 0) {
                        if ((lastBits & BIT_BLOCK_ENTITY) != 0) {
                           BlockEntity blockEntity = region.getBlockEntity(pos.set(originX + x, originY + ly, originZ + lz));
                           if (blockEntity != null) {
                              if (blockEntities == null) {
                                 blockEntities = new ArrayList<>();
                              }
                              blockEntities.add(blockEntity);
                           }
                        }
                        if ((lastBits & BIT_EXTRA) != 0) {
                           extraCells[extraCount++] = row | x;
                        }
                     }
                  }
                  MemoryUtil.memPutLong(rowAt, w);
                  rowAt += 8L;
               }
            }
         }
      }

      if (offender >= 0 || (need & (NEED_NEVER | NEED_NEVER_NEIGHBOUR)) != 0 || (need & missing) != 0) {
         b.note(NOTE_FALLBACK, need, offender);
         flushDefinitions(b);
         return false;
      }

      int tintMode = extraCount > 1 ? prepareBiomeTintMode(sectionPos, sections) : 0;
      int tintGen = 0;
      boolean tint2dActive = tintMode == 2;
      if (tintMode == 1) {
         if (++uniformTintGeneration == Integer.MAX_VALUE) {
            uniformTintGeneration = 1;
            java.util.Arrays.fill(stateUniformTintGen, 0);
         }
         tintGen = uniformTintGeneration;
         if (stateUniformTintGen.length < stateTints.length) {
            int grown = stateTints.length;
            stateUniformTintGen = java.util.Arrays.copyOf(stateUniformTintGen, grown);
            stateUniformTint0 = java.util.Arrays.copyOf(stateUniformTint0, grown);
            stateUniformFluidTint = java.util.Arrays.copyOf(stateUniformFluidTint, grown);
         }
      }
      for (int i = 0; i < extraCount; i++) {
         int cell = extraCells[i];
         int lx = cell & 15;
         int lz = cell >> 4 & 15;
         int ly = cell >> 8;
         int index = ((pad + ly) * HALO + (pad + lz)) * HALO + pad + lx;
         int id = MemoryUtil.memGetShort(statesAt + 2L * index) & 65535;
         if (stateExtra[id] == 0 && !canDraw(id, statesAt, index, HALO)) {
            continue;
         }

         BlockState extraState = centerPalSize == 1
            ? centerPaletteScratch[0]
            : (centerUnpacked ? centerPaletteScratch[centerIdxScratch[cell]] : centerFlatScratch[cell]);
         extraAt = writeExtra(extraAt, id, extraState, cell, region, pos.set(originX + lx, originY + ly, originZ + lz), tintGen, tint2dActive);
      }

      writeLight(lightAt, region, pad);
      boolean verify = (caps & CAP_VERIFY) != 0;
      int jobId = nextJob++;
      if (nextJob <= 0) {
         nextJob = 1;
      }
      CardinalLighting lighting = region.cardinalLighting();
      MemoryUtil.memPutInt(base, MSG_JOB);
      MemoryUtil.memPutInt(base + 4L, jobId);
      MemoryUtil.memPutInt(base + 8L, epoch);
      MemoryUtil.memPutInt(base + 12L, (ambientOcclusion ? 1 : 0) | (verify ? 2 : 0));
      MemoryUtil.memPutFloat(base + 16L, lighting.down());
      MemoryUtil.memPutFloat(base + 20L, lighting.up());
      MemoryUtil.memPutFloat(base + 24L, lighting.north());
      MemoryUtil.memPutFloat(base + 28L, lighting.south());
      MemoryUtil.memPutFloat(base + 32L, lighting.west());
      MemoryUtil.memPutFloat(base + 36L, lighting.east());
      MemoryUtil.memPutInt(base + 40L, originX);
      MemoryUtil.memPutInt(base + 44L, originY);
      MemoryUtil.memPutInt(base + 48L, originZ);
      int extraBytes = (int)(extraAt - extraBase);
      MemoryUtil.memPutInt(base + 52L, extraBytes);
      MemoryUtil.memPutInt(base + 56L, HALO);
      MemoryUtil.memPutInt(base + 60L, 0);
      flushDefinitions(b);
      if (!verify) {
         pendingPut(jobId, job, blockEntities);
      }

      b.post(base, (int)(extraAt - base));
      b.note(NOTE_SNAPSHOT_MICROS, (int)((System.nanoTime() - startNanos) / 1000L), 0);
      b.note(NOTE_SUBMITTED, jobId, need);
      if (verify) {
         sendReference(b, jobId, sectionPos, region, compiler);
         return false;
      }

      return true;
   }

   private static boolean canDraw(final int id, final long statesAt, final int index, final int halo) {
      boolean hasBlockTint = stateTints[id].length > 0;
      if (hasBlockTint && stateUnculled[id] != 0) {
         return true;
      }
      boolean hasFluidTint = stateFluidTint[id] != null;
      if (!hasBlockTint && !hasFluidTint) {
         return false;
      }
      long cellAt = statesAt + 2L * index;
      long hhBytes = 2L * halo * halo;
      long hBytes = 2L * halo;
      int up = MemoryUtil.memGetShort(cellAt + hhBytes) & 65535;
      boolean upFull = (stateOccludes[up] & 1) != 0;
      if (hasBlockTint && !upFull) {
         return true;
      }
      if (hasFluidTint && up != id) {
         return true;
      }
      int north = MemoryUtil.memGetShort(cellAt - hBytes) & 65535;
      boolean northFull = (stateOccludes[north] & 8) != 0;
      if (hasBlockTint && !northFull) {
         return true;
      }
      if (hasFluidTint && north != id && !northFull) {
         return true;
      }
      int south = MemoryUtil.memGetShort(cellAt + hBytes) & 65535;
      boolean southFull = (stateOccludes[south] & 4) != 0;
      if (hasBlockTint && !southFull) {
         return true;
      }
      if (hasFluidTint && south != id && !southFull) {
         return true;
      }
      int west = MemoryUtil.memGetShort(cellAt - 2L) & 65535;
      boolean westFull = (stateOccludes[west] & 32) != 0;
      if (hasBlockTint && !westFull) {
         return true;
      }
      if (hasFluidTint && west != id && !westFull) {
         return true;
      }
      int east = MemoryUtil.memGetShort(cellAt + 2L) & 65535;
      boolean eastFull = (stateOccludes[east] & 16) != 0;
      if (hasBlockTint && !eastFull) {
         return true;
      }
      if (hasFluidTint && east != id && !eastFull) {
         return true;
      }
      int down = MemoryUtil.memGetShort(cellAt - hhBytes) & 65535;
      boolean downFull = (stateOccludes[down] & 2) != 0;
      if (hasBlockTint && !downFull) {
         return true;
      }
      return hasFluidTint && down != id && !downFull;
   }

   private static boolean isSwampBiome(final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> b) {
      return b.value().getSpecialEffects().grassColorModifier()
         == net.minecraft.world.level.biome.BiomeSpecialEffects.GrassColorModifier.SWAMP;
   }

   private static boolean isUniformNonSwampBiome(final SectionCopy[] sections) {
      net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> b = sections[13].web263SingleBiome();
      if (b == null || isSwampBiome(b)) {
         return false;
      }
      for (int i = 0; i < 27; i++) {
         if (sections[i].web263SingleBiome() != b) {
            return false;
         }
      }
      return true;
   }

   private static int prepareBiomeTintMode(final SectionPos sectionPos, final SectionCopy[] sections) {
      if (isUniformNonSwampBiome(sections)) {
         return 1;
      }
      net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
      if (mc == null || mc.level == null || mc.options == null) {
         return 0;
      }
      int dist = mc.options.biomeBlendRadius().get();
      if (dist < 0 || dist > 7) {
         return 0;
      }

      int qMin = (-dist - 2) >> 2;
      int qMax = ((15 + dist - 2) >> 2) + 1;
      int qSpan = qMax - qMin + 1;
      if (qSpan > STENCIL_MAX_SPAN) {
         return 0;
      }

      int secX = sectionPos.x();
      int secY = sectionPos.y();
      int secZ = sectionPos.z();
      int minSecX = secX - 1;
      int minSecZ = secZ - 1;
      int qBaseX = secX << 2;
      int qBaseY = secY << 2;
      int qBaseZ = secZ << 2;
      int qyMin = qBaseY - 1;
      int qyMax = qBaseY + 4;

      net.minecraft.client.multiplayer.ClientChunkCache chunkSource = mc.level.getChunkSource();
      for (int i = 0; i < 9; i++) {
         stencilChunks[i] = null;
      }

      int minSc = (qMin + 4) >> 2;
      int maxSc = (qMax + 4) >> 2;
      for (int sz = minSc; sz <= maxSc; sz++) {
         for (int sx = minSc; sx <= maxSc; sx++) {
            net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> b0 = sections[sx + sz * 9].web263SingleBiome();
            if (b0 != null && b0 == sections[sx + 3 + sz * 9].web263SingleBiome() && b0 == sections[sx + 6 + sz * 9].web263SingleBiome()) {
               continue;
            }
            net.minecraft.world.level.chunk.ChunkAccess chunk = chunkSource.getChunk(
               minSecX + sx, minSecZ + sz, net.minecraft.world.level.chunk.status.ChunkStatus.BIOMES, false
            );
            if (chunk != null && !(chunk instanceof net.minecraft.world.level.chunk.EmptyLevelChunk)) {
               stencilChunks[sx + sz * 3] = chunk;
            }
         }
      }

      boolean anyUniformCol = false;
      net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> allSame = null;
      boolean allSameValid = true;

      for (int rqz = qMin; rqz <= qMax; rqz++) {
         int sz = (rqz + 4) >> 2;
         int rowOff = (rqz - qMin) * qSpan;
         for (int rqx = qMin; rqx <= qMax; rqx++) {
            int sx = (rqx + 4) >> 2;
            int cIdx = sx + sz * 3;
            net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> colB = null;
            net.minecraft.world.level.chunk.ChunkAccess chunk = stencilChunks[cIdx];
            if (chunk == null) {
               net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> b0 = sections[sx + sz * 9].web263SingleBiome();
               if (b0 != null && b0 == sections[sx + 3 + sz * 9].web263SingleBiome() && b0 == sections[sx + 6 + sz * 9].web263SingleBiome()) {
                  colB = b0;
               }
            } else {
               net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> sLow = chunk.web263SingleSectionBiome(qyMin);
               net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> sMid = chunk.web263SingleSectionBiome(qBaseY);
               net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> sHigh = chunk.web263SingleSectionBiome(qyMax);
               if (sLow != null && sLow == sMid && sLow == sHigh) {
                  colB = sLow;
               } else {
                  int wqx = qBaseX + rqx;
                  int wqz = qBaseZ + rqz;
                  net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> first = sLow != null ? sLow : chunk.getNoiseBiome(wqx, qyMin, wqz);
                  if (first != null) {
                     boolean ySame = true;
                     if (sMid != null) {
                        if (sMid != first) {
                           ySame = false;
                        }
                     } else {
                        for (int qy = qBaseY; qy <= qBaseY + 3; qy++) {
                           if (chunk.getNoiseBiome(wqx, qy, wqz) != first) {
                              ySame = false;
                              break;
                           }
                        }
                     }
                     if (ySame) {
                        net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> top = sHigh != null ? sHigh : chunk.getNoiseBiome(wqx, qyMax, wqz);
                        if (top == first) {
                           colB = first;
                        }
                     }
                  }
               }
            }

            stencilColBiome[rowOff + (rqx - qMin)] = colB;
            if (colB == null) {
               allSameValid = false;
            } else {
               anyUniformCol = true;
               if (allSameValid) {
                  if (allSame == null) {
                     allSame = colB;
                  } else if (allSame != colB) {
                     allSameValid = false;
                  }
               }
            }
         }
      }

      for (int i = 0; i < 9; i++) {
         stencilChunks[i] = null;
      }

      if (allSameValid && allSame != null && !isSwampBiome(allSame)) {
         return 1;
      }
      if (!anyUniformCol) {
         return 0;
      }

      tint2dDist = dist;
      tint2dQMin = qMin;
      tint2dQSpan = qSpan;
      if (++col2dGeneration == Integer.MAX_VALUE) {
         col2dGeneration = 1;
         java.util.Arrays.fill(col2dMaskGen, 0);
         java.util.Arrays.fill(tint2dSlotGen, 0);
         for (int s = 0; s < TINT2D_SLOTS; s++) {
            java.util.Arrays.fill(tint2dValGen[s], 0);
         }
      }
      return 2;
   }

   @SuppressWarnings("unchecked")
   private static int lookupTint2d(
      final BlockTintSource tint, final BlockState s, final RenderSectionRegion region, final BlockPos pos, final int lx, final int lz
   ) {
      int xz = lz << 4 | lx;
      int gen = col2dGeneration;
      if (col2dMaskGen[xz] != gen) {
         col2dMaskGen[xz] = gen;
         int dist = tint2dDist;
         int qMin = tint2dQMin;
         int qSpan = tint2dQSpan;
         int rx0 = ((lx - dist - 2) >> 2) - qMin;
         int rx1 = (((lx + dist - 2) >> 2) + 1) - qMin;
         int rz0 = ((lz - dist - 2) >> 2) - qMin;
         int rz1 = (((lz + dist - 2) >> 2) + 1) - qMin;
         Object first = null;
         Object lastChecked = null;
         boolean allUniformCols = true;
         boolean singleBiome = true;
         for (int rz = rz0; rz <= rz1 && allUniformCols; rz++) {
            int rowOff = rz * qSpan;
            for (int rx = rx0; rx <= rx1; rx++) {
               Object b = stencilColBiome[rowOff + rx];
               if (b == null) {
                  allUniformCols = false;
                  break;
               }
               if (b != lastChecked) {
                  if (isSwampBiome((net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>)b)) {
                     allUniformCols = false;
                     break;
                  }
                  lastChecked = b;
               }
               if (first == null) {
                  first = b;
               } else if (first != b) {
                  singleBiome = false;
               }
            }
         }
         if (allUniformCols && first != null) {
            if (singleBiome) {
               col2dUniform[xz] = 1;
               col2dBiome[xz] = first;
            } else {
               col2dUniform[xz] = 2;
               col2dBiome[xz] = null;
            }
         } else {
            col2dUniform[xz] = 0;
            col2dBiome[xz] = null;
         }
      }

      byte colMode = col2dUniform[xz];
      if (colMode == 0) {
         return tint.colorInWorld(s, region, pos);
      }

      int slot = -1;
      for (int i = 0; i < TINT2D_SLOTS; i++) {
         if (tint2dSlotGen[i] == gen) {
            if (tint2dSlotSource[i] == tint) {
               slot = i;
               break;
            }
         } else {
            slot = i;
            tint2dSlotGen[i] = gen;
            tint2dSlotSource[i] = tint;
            tint2dSlotBiomeCount[i] = 0;
            break;
         }
      }
      if (slot < 0) {
         return tint.colorInWorld(s, region, pos);
      }
      if (tint2dValGen[slot][xz] == gen) {
         return tint2dVal[slot][xz];
      }
      if (colMode == 2) {
         int color = tint.colorInWorld(s, region, pos);
         tint2dVal[slot][xz] = color;
         tint2dValGen[slot][xz] = gen;
         return color;
      }

      Object biome = col2dBiome[xz];
      int bCount = tint2dSlotBiomeCount[slot];
      Object[] bKeys = tint2dSlotBiomeKey[slot];
      for (int k = 0; k < bCount; k++) {
         if (bKeys[k] == biome) {
            int cached = tint2dSlotBiomeVal[slot][k];
            tint2dVal[slot][xz] = cached;
            tint2dValGen[slot][xz] = gen;
            return cached;
         }
      }

      int color = tint.colorInWorld(s, region, pos);
      if (bCount < TINT2D_BIOME_SLOTS) {
         bKeys[bCount] = biome;
         tint2dSlotBiomeVal[slot][bCount] = color;
         tint2dSlotBiomeCount[slot] = bCount + 1;
      }
      tint2dVal[slot][xz] = color;
      tint2dValGen[slot][xz] = gen;
      return color;
   }

   private static long writeExtra(
      long at,
      final int id,
      final BlockState s,
      final int cell,
      final RenderSectionRegion region,
      final BlockPos pos,
      final int tintGen,
      final boolean tint2dActive
   ) {
      int extra = stateExtra[id];
      BlockTintSource[] tints = stateTints[id];
      BlockTintSource fluidTint = stateFluidTint[id];
      int colours = tints.length + (fluidTint != null ? 1 : 0);
      MemoryUtil.memPutShort(at, (short)cell);
      MemoryUtil.memPutByte(at + 2L, (byte)extra);
      MemoryUtil.memPutByte(at + 3L, (byte)colours);
      at += 4L;
      if ((extra & EX_OFFSET) != 0) {
         Vec3 offset = s.getOffset(pos);
         MemoryUtil.memPutFloat(at, (float)offset.x);
         MemoryUtil.memPutFloat(at + 4L, (float)offset.y);
         MemoryUtil.memPutFloat(at + 8L, (float)offset.z);
         at += 12L;
      }

      if ((extra & EX_SEED) != 0) {
         long seed = s.getSeed(pos);
         MemoryUtil.memPutInt(at, (int)seed);
         MemoryUtil.memPutInt(at + 4L, (int)(seed >>> 32));
         at += 8L;
      }

      if (tintGen != 0 && tints.length <= 1) {
         if (stateUniformTintGen[id] == tintGen) {
            if (tints.length == 1) {
               MemoryUtil.memPutInt(at, stateUniformTint0[id]);
               at += 4L;
            }
            if (fluidTint != null) {
               MemoryUtil.memPutInt(at, stateUniformFluidTint[id]);
               at += 4L;
            }
            return at;
         }
         int c0 = 0;
         if (tints.length == 1) {
            c0 = tints[0].colorInWorld(s, region, pos);
            MemoryUtil.memPutInt(at, c0);
            at += 4L;
         }
         int cf = 0;
         if (fluidTint != null) {
            cf = fluidTint.colorInWorld(s, region, pos);
            MemoryUtil.memPutInt(at, cf);
            at += 4L;
         }
         stateUniformTint0[id] = c0;
         stateUniformFluidTint[id] = cf;
         stateUniformTintGen[id] = tintGen;
         return at;
      }

      int mask2d = tint2dActive ? (stateTint2dMask[id] & 255) : 0;
      if (mask2d != 0) {
         int lx = cell & 15;
         int lz = cell >> 4 & 15;
         for (int ti = 0; ti < tints.length; ti++) {
            BlockTintSource tint = tints[ti];
            int color = (mask2d & (1 << ti)) != 0
               ? lookupTint2d(tint, s, region, pos, lx, lz)
               : tint.colorInWorld(s, region, pos);
            MemoryUtil.memPutInt(at, color);
            at += 4L;
         }

         if (fluidTint != null) {
            int color = (mask2d & 128) != 0
               ? lookupTint2d(fluidTint, s, region, pos, lx, lz)
               : fluidTint.colorInWorld(s, region, pos);
            MemoryUtil.memPutInt(at, color);
            at += 4L;
         }

         return at;
      }

      for (BlockTintSource tint : tints) {
         MemoryUtil.memPutInt(at, tint.colorInWorld(s, region, pos));
         at += 4L;
      }

      if (fluidTint != null) {
         MemoryUtil.memPutInt(at, fluidTint.colorInWorld(s, region, pos));
         at += 4L;
      }

      return at;
   }

   private static void fillBytes(long at, final int count, final long packed8, final byte packedByte) {
      int i = 0;
      for (; i + 8 <= count; i += 8) {
         MemoryUtil.memPutLong(at, packed8);
         at += 8L;
      }
      if (i + 4 <= count) {
         MemoryUtil.memPutInt(at, (int)packed8);
         at += 4L;
         i += 4;
      }
      if (i + 2 <= count) {
         MemoryUtil.memPutShort(at, (short)packed8);
         at += 2L;
         i += 2;
      }
      if (i < count) {
         MemoryUtil.memPutByte(at, packedByte);
      }
   }

   private static long packSky8(final byte[] skyData, final int bi, final long bc8) {
      int s0 = skyData[bi] & 0xFF;
      int s1 = skyData[bi + 1] & 0xFF;
      int s2 = skyData[bi + 2] & 0xFF;
      int s3 = skyData[bi + 3] & 0xFF;
      int lo4 = (((s0 & 0x0F) << 4) | ((s0 & 0xF0) << 8)) | ((((s1 & 0x0F) << 4) | ((s1 & 0xF0) << 8)) << 16);
      int hi4 = (((s2 & 0x0F) << 4) | ((s2 & 0xF0) << 8)) | ((((s3 & 0x0F) << 4) | ((s3 & 0xF0) << 8)) << 16);
      return (lo4 & 0xFFFFFFFFL) | ((long)hi4 << 32) | bc8;
   }

   private static long packBlock8(final byte[] blockData, final int bi, final long sky8) {
      int b0 = blockData[bi] & 0xFF;
      int b1 = blockData[bi + 1] & 0xFF;
      int b2 = blockData[bi + 2] & 0xFF;
      int b3 = blockData[bi + 3] & 0xFF;
      int lo4 = ((b0 & 0x0F) | ((b0 & 0xF0) << 4)) | (((b1 & 0x0F) | ((b1 & 0xF0) << 4)) << 16);
      int hi4 = ((b2 & 0x0F) | ((b2 & 0xF0) << 4)) | (((b3 & 0x0F) | ((b3 & 0xF0) << 4)) << 16);
      return (lo4 & 0xFFFFFFFFL) | ((long)hi4 << 32) | sky8;
   }

   private static long packBoth8(final byte[] skyData, final int sbi, final byte[] blockData, final int bbi) {
      int s0 = skyData[sbi] & 0xFF;
      int s1 = skyData[sbi + 1] & 0xFF;
      int s2 = skyData[sbi + 2] & 0xFF;
      int s3 = skyData[sbi + 3] & 0xFF;
      int b0 = blockData[bbi] & 0xFF;
      int b1 = blockData[bbi + 1] & 0xFF;
      int b2 = blockData[bbi + 2] & 0xFF;
      int b3 = blockData[bbi + 3] & 0xFF;
      int p0 = ((s0 & 0x0F) << 4) | ((s0 & 0xF0) << 8) | (b0 & 0x0F) | ((b0 & 0xF0) << 4);
      int p1 = ((s1 & 0x0F) << 4) | ((s1 & 0xF0) << 8) | (b1 & 0x0F) | ((b1 & 0xF0) << 4);
      int p2 = ((s2 & 0x0F) << 4) | ((s2 & 0xF0) << 8) | (b2 & 0x0F) | ((b2 & 0xF0) << 4);
      int p3 = ((s3 & 0x0F) << 4) | ((s3 & 0xF0) << 8) | (b3 & 0x0F) | ((b3 & 0xF0) << 4);
      return ((p0 | (p1 << 16)) & 0xFFFFFFFFL) | ((long)(p2 | (p3 << 16)) << 32);
   }

   private static void writeLightSkyRow(
      long at, final byte[] skyData, final int skyRow, final int x0, final int x1, final int blockConst, final long bc8
   ) {
      int lx = x0;
      if ((lx & 1) != 0 && lx <= x1) {
         int sky = (skyData[(skyRow | lx) >> 1] >>> 4) & 15;
         MemoryUtil.memPutByte(at++, (byte)((sky << 4) | blockConst));
         lx++;
      }
      for (; lx + 7 <= x1; lx += 8) {
         MemoryUtil.memPutLong(at, packSky8(skyData, (skyRow | lx) >> 1, bc8));
         at += 8L;
      }
      int bcPair = blockConst | (blockConst << 8);
      for (; lx + 1 <= x1; lx += 2) {
         int s0 = skyData[(skyRow | lx) >> 1] & 0xFF;
         MemoryUtil.memPutShort(at, (short)(((s0 & 0x0F) << 4) | ((s0 & 0xF0) << 8) | bcPair));
         at += 2L;
      }
      if (lx <= x1) {
         int sky = skyData[(skyRow | lx) >> 1] & 15;
         MemoryUtil.memPutByte(at, (byte)((sky << 4) | blockConst));
      }
   }

   private static void writeLightBlockRow(
      long at, final byte[] blockData, final int row, final int x0, final int x1, final int skyShifted, final long sky8
   ) {
      int lx = x0;
      if ((lx & 1) != 0 && lx <= x1) {
         int block = (blockData[(row | lx) >> 1] >>> 4) & 15;
         MemoryUtil.memPutByte(at++, (byte)(skyShifted | block));
         lx++;
      }
      for (; lx + 7 <= x1; lx += 8) {
         MemoryUtil.memPutLong(at, packBlock8(blockData, (row | lx) >> 1, sky8));
         at += 8L;
      }
      int skyPair = skyShifted | (skyShifted << 8);
      for (; lx + 1 <= x1; lx += 2) {
         int b0 = blockData[(row | lx) >> 1] & 0xFF;
         MemoryUtil.memPutShort(at, (short)((b0 & 0x0F) | ((b0 & 0xF0) << 4) | skyPair));
         at += 2L;
      }
      if (lx <= x1) {
         int block = blockData[(row | lx) >> 1] & 15;
         MemoryUtil.memPutByte(at, (byte)(skyShifted | block));
      }
   }

   private static void writeLightBothRow(
      long at, final byte[] skyData, final int skyRow, final byte[] blockData, final int row, final int x0, final int x1
   ) {
      int lx = x0;
      if ((lx & 1) != 0 && lx <= x1) {
         int sky = (skyData[(skyRow | lx) >> 1] >>> 4) & 15;
         int block = (blockData[(row | lx) >> 1] >>> 4) & 15;
         MemoryUtil.memPutByte(at++, (byte)((sky << 4) | block));
         lx++;
      }
      for (; lx + 7 <= x1; lx += 8) {
         MemoryUtil.memPutLong(at, packBoth8(skyData, (skyRow | lx) >> 1, blockData, (row | lx) >> 1));
         at += 8L;
      }
      for (; lx + 1 <= x1; lx += 2) {
         int s0 = skyData[(skyRow | lx) >> 1] & 0xFF;
         int b0 = blockData[(row | lx) >> 1] & 0xFF;
         MemoryUtil.memPutShort(at, (short)(((s0 & 0x0F) << 4) | ((s0 & 0xF0) << 8) | (b0 & 0x0F) | ((b0 & 0xF0) << 4)));
         at += 2L;
      }
      if (lx <= x1) {
         int sky = skyData[(skyRow | lx) >> 1] & 15;
         int block = blockData[(row | lx) >> 1] & 15;
         MemoryUtil.memPutByte(at, (byte)((sky << 4) | block));
      }
   }

   private static void writeLight(final long lightAt, final RenderSectionRegion region, final int pad) {
      final int HALO = 16 + 2 * pad;
      LevelLightEngine engine = region.getLightEngine();
      LayerLightEventListener skyListener = engine.getLayerListener(LightLayer.SKY);
      LayerLightEventListener blockListener = engine.getLayerListener(LightLayer.BLOCK);
      SkyLightSectionStorage skyStorage = null;
      LayerLightSectionStorage<?> blockStorage = null;
      boolean skyGeneric = false;
      boolean blockGeneric = false;
      if (skyListener instanceof LightEngine<?, ?> lightEngine) {
         if (lightEngine.web263Storage() instanceof SkyLightSectionStorage storage) {
            skyStorage = storage;
         } else {
            skyGeneric = true;
         }
      } else if (skyListener != LayerLightEventListener.DummyLightLayerEventListener.INSTANCE) {
         skyGeneric = true;
      }

      if (blockListener instanceof LightEngine<?, ?> lightEngine) {
         blockStorage = lightEngine.web263Storage();
      } else if (blockListener != LayerLightEventListener.DummyLightLayerEventListener.INSTANCE) {
         blockGeneric = true;
      }

      int minX = region.web263MinSectionX();
      int minY = region.web263MinSectionY();
      int minZ = region.web263MinSectionZ();
      BlockPos.MutableBlockPos pos = scratchPos;

      for (int sz = 0; sz < 3; sz++) {
         int z0 = sz == 0 ? 16 - pad : 0;
         int z1 = sz == 2 ? pad - 1 : 15;
         int dz = sz == 0 ? 0 : (sz == 1 ? pad : 16 + pad);

         for (int sy = 0; sy < 3; sy++) {
            int y0 = sy == 0 ? 16 - pad : 0;
            int y1 = sy == 2 ? pad - 1 : 15;
            int dy = sy == 0 ? 0 : (sy == 1 ? pad : 16 + pad);

            for (int sx = 0; sx < 3; sx++) {
               int x0 = sx == 0 ? 16 - pad : 0;
               int x1 = sx == 2 ? pad - 1 : 15;
               int dx = sx == 0 ? 0 : (sx == 1 ? pad : 16 + pad);
               int rowLen = x1 - x0 + 1;
               long node = SectionPos.asLong(minX + sx, minY + sy, minZ + sz);
               byte[] skyData = null;
               int skyConstant = 0;
               boolean flatSky = false;
               if (skyStorage != null) {
                  DataLayer layer = skyStorage.web263LayerFor(node, skyFlat);
                  if (layer == null) {
                     skyConstant = 15;
                  } else if (layer.isDefinitelyHomogenous()) {
                     skyConstant = layer.get(0, 0, 0);
                  } else {
                     skyData = layer.getData();
                     flatSky = skyFlat[0];
                  }
               }

               byte[] blockData = null;
               int blockConstant = 0;
               if (blockStorage != null) {
                  DataLayer layer = blockStorage.web263VisibleLayer(node);
                  if (layer != null) {
                     if (layer.isDefinitelyHomogenous()) {
                        blockConstant = layer.get(0, 0, 0);
                     } else {
                        blockData = layer.getData();
                     }
                  }
               }

               if (!skyGeneric && !blockGeneric) {
                  if (skyData == null && blockData == null) {
                     byte packed = (byte)(skyConstant << 4 | blockConstant);
                     long packed8 = (packed & 0xFFL) * 0x0101010101010101L;
                     if (rowLen == 16) {
                        for (int ly = y0; ly <= y1; ly++) {
                           int baseAt = (dy + ly - y0) * HALO;
                           for (int lz = z0; lz <= z1; lz++) {
                              long at = lightAt + ((baseAt + (dz + lz - z0)) * HALO + dx);
                              MemoryUtil.memPutLong(at, packed8);
                              MemoryUtil.memPutLong(at + 8L, packed8);
                           }
                        }
                     } else if (rowLen == 2) {
                        short packed2 = (short)packed8;
                        for (int ly = y0; ly <= y1; ly++) {
                           int baseAt = (dy + ly - y0) * HALO;
                           for (int lz = z0; lz <= z1; lz++) {
                              long at = lightAt + ((baseAt + (dz + lz - z0)) * HALO + dx);
                              MemoryUtil.memPutShort(at, packed2);
                           }
                        }
                     } else {
                        for (int ly = y0; ly <= y1; ly++) {
                           int baseAt = (dy + ly - y0) * HALO;
                           for (int lz = z0; lz <= z1; lz++) {
                              long at = lightAt + ((baseAt + (dz + lz - z0)) * HALO + dx);
                              fillBytes(at, rowLen, packed8, packed);
                           }
                        }
                     }
                  } else if (skyData != null && blockData == null) {
                     int blockConst = blockConstant;
                     long bc8 = (blockConst & 0xFFL) * 0x0101010101010101L;
                     if (rowLen == 16) {
                        for (int ly = y0; ly <= y1; ly++) {
                           int baseAt = (dy + ly - y0) * HALO;
                           int yShift = flatSky ? 0 : ly << 8;
                           for (int lz = z0; lz <= z1; lz++) {
                              long at = lightAt + ((baseAt + (dz + lz - z0)) * HALO + dx);
                              int bi = (yShift | (lz << 4)) >> 1;
                              MemoryUtil.memPutLong(at, packSky8(skyData, bi, bc8));
                              MemoryUtil.memPutLong(at + 8L, packSky8(skyData, bi + 4, bc8));
                           }
                        }
                     } else if (rowLen == 2 && (x0 & 1) == 0) {
                        int bcPair = blockConst | (blockConst << 8);
                        int xHalf = x0 >> 1;
                        for (int ly = y0; ly <= y1; ly++) {
                           int baseAt = (dy + ly - y0) * HALO;
                           int yShift = flatSky ? 0 : ly << 7;
                           for (int lz = z0; lz <= z1; lz++) {
                              long at = lightAt + ((baseAt + (dz + lz - z0)) * HALO + dx);
                              int s0 = skyData[yShift | (lz << 3) | xHalf] & 0xFF;
                              MemoryUtil.memPutShort(at, (short)(((s0 & 0x0F) << 4) | ((s0 & 0xF0) << 8) | bcPair));
                           }
                        }
                     } else {
                        for (int ly = y0; ly <= y1; ly++) {
                           int baseAt = (dy + ly - y0) * HALO;
                           int yShift = flatSky ? 0 : ly << 8;
                           for (int lz = z0; lz <= z1; lz++) {
                              long at = lightAt + ((baseAt + (dz + lz - z0)) * HALO + dx);
                              writeLightSkyRow(at, skyData, yShift | (lz << 4), x0, x1, blockConst, bc8);
                           }
                        }
                     }
                  } else if (skyData == null) {
                     int skyShifted = skyConstant << 4;
                     long sky8 = (skyShifted & 0xFFL) * 0x0101010101010101L;
                     if (rowLen == 16) {
                        for (int ly = y0; ly <= y1; ly++) {
                           int baseAt = (dy + ly - y0) * HALO;
                           int yShift = ly << 8;
                           for (int lz = z0; lz <= z1; lz++) {
                              long at = lightAt + ((baseAt + (dz + lz - z0)) * HALO + dx);
                              int bi = (yShift | (lz << 4)) >> 1;
                              MemoryUtil.memPutLong(at, packBlock8(blockData, bi, sky8));
                              MemoryUtil.memPutLong(at + 8L, packBlock8(blockData, bi + 4, sky8));
                           }
                        }
                     } else if (rowLen == 2 && (x0 & 1) == 0) {
                        int skyPair = skyShifted | (skyShifted << 8);
                        int xHalf = x0 >> 1;
                        for (int ly = y0; ly <= y1; ly++) {
                           int baseAt = (dy + ly - y0) * HALO;
                           int yShift = ly << 7;
                           for (int lz = z0; lz <= z1; lz++) {
                              long at = lightAt + ((baseAt + (dz + lz - z0)) * HALO + dx);
                              int b0 = blockData[yShift | (lz << 3) | xHalf] & 0xFF;
                              MemoryUtil.memPutShort(at, (short)((b0 & 0x0F) | ((b0 & 0xF0) << 4) | skyPair));
                           }
                        }
                     } else {
                        for (int ly = y0; ly <= y1; ly++) {
                           int baseAt = (dy + ly - y0) * HALO;
                           int yShift = ly << 8;
                           for (int lz = z0; lz <= z1; lz++) {
                              long at = lightAt + ((baseAt + (dz + lz - z0)) * HALO + dx);
                              writeLightBlockRow(at, blockData, yShift | (lz << 4), x0, x1, skyShifted, sky8);
                           }
                        }
                     }
                  } else {
                     if (rowLen == 16) {
                        for (int ly = y0; ly <= y1; ly++) {
                           int baseAt = (dy + ly - y0) * HALO;
                           int yShift = ly << 8;
                           int skyYShift = flatSky ? 0 : yShift;
                           for (int lz = z0; lz <= z1; lz++) {
                              long at = lightAt + ((baseAt + (dz + lz - z0)) * HALO + dx);
                              int zHalf = lz << 3;
                              int sbi = (skyYShift >> 1) | zHalf;
                              int bbi = (yShift >> 1) | zHalf;
                              MemoryUtil.memPutLong(at, packBoth8(skyData, sbi, blockData, bbi));
                              MemoryUtil.memPutLong(at + 8L, packBoth8(skyData, sbi + 4, blockData, bbi + 4));
                           }
                        }
                     } else if (rowLen == 2 && (x0 & 1) == 0) {
                        int xHalf = x0 >> 1;
                        for (int ly = y0; ly <= y1; ly++) {
                           int baseAt = (dy + ly - y0) * HALO;
                           int yHalf = ly << 7;
                           int skyYHalf = flatSky ? 0 : yHalf;
                           for (int lz = z0; lz <= z1; lz++) {
                              long at = lightAt + ((baseAt + (dz + lz - z0)) * HALO + dx);
                              int zxHalf = (lz << 3) | xHalf;
                              int s0 = skyData[skyYHalf | zxHalf] & 0xFF;
                              int b0 = blockData[yHalf | zxHalf] & 0xFF;
                              MemoryUtil.memPutShort(at, (short)(((s0 & 0x0F) << 4) | ((s0 & 0xF0) << 8) | (b0 & 0x0F) | ((b0 & 0xF0) << 4)));
                           }
                        }
                     } else {
                        for (int ly = y0; ly <= y1; ly++) {
                           int baseAt = (dy + ly - y0) * HALO;
                           int yShift = ly << 8;
                           int skyYShift = flatSky ? 0 : yShift;
                           for (int lz = z0; lz <= z1; lz++) {
                              long at = lightAt + ((baseAt + (dz + lz - z0)) * HALO + dx);
                              int zShift = lz << 4;
                              writeLightBothRow(at, skyData, skyYShift | zShift, blockData, yShift | zShift, x0, x1);
                           }
                        }
                     }
                  }
               } else {
                  int blockX = SectionPos.sectionToBlockCoord(minX + sx);
                  int blockY = SectionPos.sectionToBlockCoord(minY + sy);
                  int blockZ = SectionPos.sectionToBlockCoord(minZ + sz);

                  for (int ly = y0; ly <= y1; ly++) {
                     for (int lz = z0; lz <= z1; lz++) {
                        long at = lightAt + (((dy + ly - y0) * HALO + (dz + lz - z0)) * HALO + dx);
                        int row = ly << 8 | lz << 4;
                        int skyRow = flatSky ? lz << 4 : row;

                        for (int lx = x0; lx <= x1; lx++) {
                           int sky;
                           if (skyGeneric) {
                              sky = skyListener.getLightValue(pos.set(blockX + lx, blockY + ly, blockZ + lz));
                           } else if (skyData != null) {
                              int index = skyRow | lx;
                              sky = skyData[index >> 1] >> 4 * (index & 1) & 15;
                           } else {
                              sky = skyConstant;
                           }

                           int block;
                           if (blockGeneric) {
                              block = blockListener.getLightValue(pos.set(blockX + lx, blockY + ly, blockZ + lz));
                           } else if (blockData != null) {
                              int index = row | lx;
                              block = blockData[index >> 1] >> 4 * (index & 1) & 15;
                           } else {
                              block = blockConstant;
                           }

                           MemoryUtil.memPutByte(at, (byte)(sky << 4 | block));
                           at++;
                        }
                     }
                  }
               }
            }
         }
      }
   }

   public static SectionCompiler.Results buildResults(final long r, final SectionBufferBuilderPack pack, final VertexSorting sorting) {
      List<BlockEntity> bes = currentBlockEntities;
      SectionCompiler.Results results = new SectionCompiler.Results();
      long visibility = (MemoryUtil.memGetInt(r + 16L) & 0xFFFFFFFFL) | ((long)MemoryUtil.memGetInt(r + 20L) << 32);
      VisibilitySet visibilitySet = new VisibilitySet();
      long visBits = visibility & 0xFFFFFFFFFL;
      if (visBits == 0xFFFFFFFFFL) {
         visibilitySet.setAll(true);
      } else if (visBits != 0L) {
         while (visBits != 0L) {
            int bit = Long.numberOfTrailingZeros(visBits);
            visBits &= visBits - 1L;
            int d2 = bit / 6;
            int d1 = bit - d2 * 6;
            visibilitySet.set(DIRECTIONS[d1], DIRECTIONS[d2], true);
         }
      }

      results.visibilitySet = visibilitySet;
      int animated = MemoryUtil.memGetInt(r + 36L);
      if (Web263RenderFlags.VISIBLE_ANIMATIONS) {
         for (int i = 0; i < animated; i++) {
            int id = MemoryUtil.memGetInt(r + RESULT_HEADER + 4L * i);
            if (id > 0 && id <= sprites.size()) {
               results.animatedSprites.add(sprites.get(id - 1));
            }
         }
      }

      if (bes != null) {
         results.blockEntities.addAll(bes);
      }

      long source = r + RESULT_HEADER + 4L * animated;

      for (int i = 0; i < 3; i++) {
         int bytes = MemoryUtil.memGetInt(r + 24L + 4L * i);
         if (bytes > 0) {
            ChunkSectionLayer layer = layers()[i];
            VertexFormat format = layer.vertexFormat();
            ByteBufferBuilder builder = pack.buffer(layer);
            long target = builder.reserve(bytes);
            MemoryUtil.memCopy(source, target, bytes);
            ByteBufferBuilder.Result vertexBuffer = builder.build();
            int vertices = bytes / format.getVertexSize();
            MeshData mesh = new MeshData(
               vertexBuffer,
               new MeshData.DrawState(format, vertices, PrimitiveTopology.QUADS.indexCount(vertices), PrimitiveTopology.QUADS, IndexType.least(vertices))
            );
            if (layer == ChunkSectionLayer.TRANSLUCENT) {
               TranslucentSortHook sortHook = translucentSortHook;
               VertexSorting effectiveSorting = sortHook != null ? sortHook.wrap(mesh, sorting) : sorting;
               results.transparencyState = mesh.sortQuads(builder, effectiveSorting);
            }

            results.renderedLayers.put(layer, mesh);
            source += bytes;
         }
      }

      return results;
   }

   private static void sendReference(final Bridge b, final int jobId, final SectionPos sectionPos, final RenderSectionRegion region, final SectionCompiler compiler) {
      if (verifyPack == null) {
         verifyPack = new SectionBufferBuilderPack();
      }

      SectionCompiler.Results reference = compiler.compile(sectionPos, region, VertexSorting.byDistance(0.0F, 0.0F, 0.0F), verifyPack);

      try {
         int animated = reference.animatedSprites.size();
         int total = RESULT_HEADER + 4 * animated;

         for (MeshData mesh : reference.renderedLayers.values()) {
            total += mesh.vertexBuffer().remaining();
         }

         if (total > referenceCapacity) {
            referenceCapacity = Math.max(total, Math.max(1 << 20, referenceCapacity * 2));
            referenceAddress = referenceAddress == 0L
               ? MemoryUtil.nmemAlloc(referenceCapacity)
               : MemoryUtil.nmemRealloc(referenceAddress, referenceCapacity);
         }

         long r = referenceAddress;
         long visibility = 0L;

         for (int d1 = 0; d1 < 6; d1++) {
            for (int d2 = 0; d2 < 6; d2++) {
               if (reference.visibilitySet.visibilityBetween(DIRECTIONS[d1], DIRECTIONS[d2])) {
                  visibility |= 1L << d1 + d2 * 6;
               }
            }
         }

         MemoryUtil.memPutInt(r, MSG_REFERENCE);
         MemoryUtil.memPutInt(r + 4L, jobId);
         MemoryUtil.memPutInt(r + 8L, epoch);
         MemoryUtil.memPutInt(r + 12L, 0);
         MemoryUtil.memPutInt(r + 16L, (int)visibility);
         MemoryUtil.memPutInt(r + 20L, (int)(visibility >>> 32));
         MemoryUtil.memPutInt(r + 36L, animated);
         MemoryUtil.memPutInt(r + 40L, reference.blockEntities.size());

         for (long at = r + 44L; at < r + RESULT_HEADER; at += 4L) {
            MemoryUtil.memPutInt(at, 0);
         }

         long at = r + RESULT_HEADER;

         for (SpriteContents sprite : reference.animatedSprites) {
            MemoryUtil.memPutInt(at, spriteId(sprite));
            at += 4L;
         }

         for (int i = 0; i < 3; i++) {
            MeshData mesh = reference.renderedLayers.get(layers()[i]);
            int bytes = 0;
            if (mesh != null) {
               java.nio.ByteBuffer vertices = mesh.vertexBuffer();
               bytes = vertices.remaining();
               MemoryUtil.memCopy(MemoryUtil.memAddress(vertices), at, bytes);
               at += bytes;
            }

            MemoryUtil.memPutInt(r + 24L + 4L * i, bytes);
         }

         b.reference(r, total);
      } finally {
         reference.release();
         verifyPack.discardAll();
      }
   }

   private static int resetStateTables(final int registrySize) {
      // State ids also index shader tags. Keep them unchanged. The extra slot
      // is local to the eligibility scan. Either a center or a halo hit forces
      // this job through the synchronous compiler before any job is posted.
      int states = Math.min(registrySize, MAX_WIRE_STATES);
      known = new byte[states];
      stateNeed = new int[states + 1];
      stateNeed[states] = NEED_NEVER | NEED_NEVER_NEIGHBOUR;
      stateBits = new byte[states + 1];
      stateExtra = new byte[states];
      stateOccludes = new byte[states];
      stateUnculled = new byte[states];
      stateTints = new BlockTintSource[states][];
      stateFluidTint = new BlockTintSource[states];
      stateTint2dMask = new byte[states];
      return states;
   }

   private static void reset(final SectionCompiler compiler, final Bridge b) {
      epochCompiler = compiler;
      epoch++;
      int states = resetStateTables(Block.BLOCK_STATE_REGISTRY.size());
      java.util.Arrays.fill(stencilColBiome, null);
      java.util.Arrays.fill(col2dBiome, null);
      java.util.Arrays.fill(tint2dSlotSource, null);
      for (int s = 0; s < TINT2D_SLOTS; s++) {
         java.util.Arrays.fill(tint2dSlotBiomeKey[s], null);
         tint2dSlotBiomeCount[s] = 0;
      }
      partIds.clear();
      modelIds.clear();
      modelTraits.clear();
      partTraits.clear();
      shapeIds.clear();
      clearShapeMasks();
      spriteIds.clear();
      sprites.clear();
      fluidModelIds.clear();
      fluidGroups.clear();
      if (jobAddress == 0L) {
         jobAddress = MemoryUtil.nmemAlloc(JOB_CAPACITY);
      }

      if (defAddress == 0L) {
         defCapacity = 1 << 18;
         defAddress = MemoryUtil.nmemAlloc(defCapacity);
      }

      defLength = 0;
      d32(MSG_RESET);
      d32(epoch);
      d32(compiler.web263CutoutLeaves() ? 1 : 0);
      d32(states);
      b.post(defAddress, defLength);
      beginDefinitions();
      b.note(NOTE_RESET, epoch, states);
      b.note(NOTE_HELLO, PROTOCOL, 16 + 2 * MAX_PAD);
      airId = -1;
      airId = idOf(Blocks.AIR.defaultBlockState(), compiler);
      if (airId == states) {
         throw new IllegalStateException("air outside mesh worker state table");
      }
   }

   private static void beginDefinitions() {
      defLength = 0;
      d32(MSG_DEFS);
      d32(epoch);
   }

   private static void flushDefinitions(final Bridge b) {
      if (defLength > 8) {
         b.post(defAddress, defLength);
         beginDefinitions();
      }
   }

   private static int idOf(final BlockState s, final SectionCompiler compiler) {
      int id = s.web263Id;
      if (id < 0) {
         id = Block.getId(s);
         s.web263Id = id;
      }

      if (id >= known.length) {
         return known.length;
      }
      if (known[id] == 0) {
         known[id] = 1;
         define(s, id, compiler);
      }

      return id;
   }

   private static void define(final BlockState s, final int id, final SectionCompiler compiler) {
      int need = 0;
      int flags = 0;
      int bits = 0;
      int extra = 0;
      int modelId = 65535;
      int fluidGroup = 0;
      int fluidModelId = 65535;
      int amount = 0;
      float ownHeight = 0.0F;
      int skipRule = 0;
      int skipKey = 0;
      int[] occlusion = defineOcclusionScratch;
      java.util.Arrays.fill(occlusion, 0);
      BlockTintSource[] tints = NO_TINTS;
      BlockTintSource fluidTint = null;
      Block block = s.getBlock();
      int blockId = BuiltInRegistries.BLOCK.getId(block);
      if (blockId > 0xffff) {
         stateNeed[id] = NEED_NEVER | NEED_NEVER_NEIGHBOUR;
         return;
      }
      float shade = 1.0F;
      int sturdy = 0;
      int emission = 0;
      int occludes = 0;
      boolean unculled = true;

      try {
         boolean dynamic = block.hasDynamicShape();
         emission = s.getLightEmission();
         shade = s.getShadeBrightness(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
         if (s.isAir()) flags |= F_AIR;
         if (s.isSolidRender()) flags |= F_SOLID_RENDER;
         if (s.emissiveRendering()) flags |= F_EMISSIVE;
         if (s.isLightPermeable()) flags |= F_LIGHT_PERMEABLE;
         if (s.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) flags |= F_COLLISION_FULL;
         if (s.isSolid()) flags |= F_SOLID;
         if (s.canOcclude()) flags |= F_CAN_OCCLUDE;
         if (s.is(BlockTags.BLOCKS_FLUID_FLOW)) flags |= F_BLOCKS_FLUID_FLOW;
         if (block instanceof IceBlock) flags |= F_ICE;
         if (block instanceof LeavesBlock) flags |= F_LEAVES;
         if (block instanceof HalfTransparentBlock || block instanceof LeavesBlock) flags |= F_OVERLAY_NEIGHBOUR;
         if (ModelBlockRenderer.forceOpaque(compiler.web263CutoutLeaves(), s)) flags |= F_FORCE_OPAQUE;
         if (dynamic) {
            flags |= F_DYNAMIC_SHAPE;
            if (s.hasBlockEntity()) {
               need |= NEED_NEVER | NEED_DYNAMIC_NEIGHBOUR;
            }
         }

         if (s.hasBlockEntity()) bits |= BIT_BLOCK_ENTITY;

         for (Direction direction : DIRECTIONS) {
            if (!dynamic && s.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, direction)) {
               sturdy |= 1 << direction.ordinal();
            }

            VoxelShape shape = s.getFaceOcclusionShape(direction);
            int shapeId;
            if (shape == Shapes.empty()) {
               shapeId = 0;
            } else if (shape == Shapes.block()) {
               shapeId = 1;
            } else {
               shapeId = shapeId(shape, direction.getAxis());
               need |= shapeId == 65535 ? NEED_NEVER_NEIGHBOUR : NEED_SHAPES;
            }

            occlusion[direction.ordinal()] = shapeId;
            if (shapeId == 1) {
               occludes |= 1 << direction.ordinal();
            }
         }

         if (block instanceof LiquidBlock) {
            skipRule = 3;
         } else if (block instanceof IronBarsBlock) {
            skipRule = 5;
            skipKey = (s.getValue(IronBarsBlock.NORTH) ? 1 : 0)
               | (s.getValue(IronBarsBlock.SOUTH) ? 2 : 0)
               | (s.getValue(IronBarsBlock.WEST) ? 4 : 0)
               | (s.getValue(IronBarsBlock.EAST) ? 8 : 0);
         } else if (block instanceof MangroveRootsBlock) {
            skipRule = 4;
            skipKey = BuiltInRegistries.BLOCK.getId(Blocks.MANGROVE_ROOTS);
         } else if (block instanceof HalfTransparentBlock || block instanceof PowderSnowBlock) {
            skipRule = 1;
            skipKey = blockId;
         } else if (block instanceof LeavesBlock) {
            skipRule = compiler.web263CutoutLeaves() ? 0 : 2;
         }

         if (s.hasOffsetFunction()) {
            flags |= F_HAS_OFFSET;
            extra |= EX_OFFSET;
            need |= NEED_OFFSET | NEED_NONCUBE;
         }

         if (s.getRenderShape() == RenderShape.MODEL) {
            flags |= F_MODEL;
            BlockStateModel model = compiler.web263BlockModels().get(s);
            modelId = modelId(model);
            if (modelId == 65535) {
               need |= NEED_NEVER;
            } else {
               int traits = modelTraits.get(model);
               unculled = (traits & TRAIT_UNCULLED) != 0;
               int layers = traits >> TRAIT_LAYER_SHIFT;
               if ((layers & 1 << ChunkSectionLayer.TRANSLUCENT.ordinal()) != 0) need |= NEED_TRANSLUCENT;
               if ((layers & 1 << ChunkSectionLayer.CUTOUT.ordinal()) != 0) need |= NEED_CUTOUT;
               boolean cube = (traits & TRAIT_UNCULLED) == 0 && (flags & F_SOLID_RENDER) != 0;

               for (int i = 0; i < 6 && cube; i++) {
                  cube = occlusion[i] == 1;
               }

               if (!cube) need |= NEED_NONCUBE;
               if ((traits & TRAIT_RANDOM) != 0 && customSeed(s)) {
                  flags |= F_CUSTOM_SEED;
                  extra |= EX_SEED;
                  need |= NEED_SEED;
               }
            }

            List<BlockTintSource> sources = compiler.web263BlockColors().getTintSources(s);
            if (!sources.isEmpty()) {
               if (sources.size() > 7) {
                  need |= NEED_NEVER;
               } else {
                  tints = sources.toArray(new BlockTintSource[0]);
                  need |= NEED_TINT;
               }
            }
         }

         FluidState fluid = s.getFluidState();
         if (!fluid.isEmpty()) {
            need |= NEED_FLUID | NEED_NONCUBE;
            Fluid type = fluid.getType();
            Fluid groupKey = type instanceof FlowingFluid flowing ? flowing.getSource() : type;
            Integer group = fluidGroups.get(groupKey);
            if (group == null) {
               group = fluidGroups.size() + 1;
               fluidGroups.put(groupKey, group);
            }

            fluidGroup = group;
            amount = fluid.getAmount();
            ownHeight = fluid.getOwnHeight();
            if (fluid.isSource()) flags |= F_FLUID_SOURCE;
            if (fluid.hasProperty(FlowingFluid.FALLING) && fluid.getValue(FlowingFluid.FALLING)) flags |= F_FLUID_FALLING;
            FluidModel fluidModel = compiler.web263FluidModels().get(fluid);
            fluidModelId = fluidModelId(fluidModel);
            if (fluidModel.layer() == ChunkSectionLayer.TRANSLUCENT) need |= NEED_TRANSLUCENT;
            if (fluidModel.tintSource() != null) {
               fluidTint = fluidModel.tintSource();
               flags |= F_FLUID_TINT;
               need |= NEED_TINT;
            }
         }
      } catch (Throwable t) {
         if (recordStart >= 0) {
            defLength = recordStart;
            recordStart = -1;
         }

         System.out.println("[26.3-web] mesh worker: cannot flatten " + s + ": " + t);
         need |= NEED_NEVER | NEED_NEVER_NEIGHBOUR;
         modelId = 65535;
         tints = NO_TINTS;
         fluidTint = null;
      }

      if (tints.length > 0 || fluidTint != null || extra != 0) {
         bits |= BIT_EXTRA;
      }

      stateNeed[id] = need;
      stateBits[id] = (byte)bits;
      stateExtra[id] = (byte)extra;
      stateOccludes[id] = (byte)occludes;
      stateUnculled[id] = (byte)(unculled ? 1 : 0);
      stateTints[id] = tints;
      stateFluidTint[id] = fluidTint;
      int tint2dMask = 0;
      for (int ti = 0; ti < tints.length; ti++) {
         if (tints[ti].relevantProperties().isEmpty()) {
            tint2dMask |= 1 << ti;
         }
      }
      if (fluidTint != null && fluidTint.relevantProperties().isEmpty()) {
         tint2dMask |= 1 << 7;
      }
      stateTint2dMask[id] = (byte)tint2dMask;
      byte[] name = s.toString().getBytes(StandardCharsets.UTF_8);
      int nameLen = Math.min(name.length, 200);

      dEnsure(48 + nameLen);
      long at = defAddress + defLength;
      MemoryUtil.memPutByte(at, (byte)REC_STATE);
      MemoryUtil.memPutShort(at + 1L, (short)id);
      MemoryUtil.memPutInt(at + 3L, flags);
      MemoryUtil.memPutInt(at + 7L, need);
      MemoryUtil.memPutByte(at + 11L, (byte)emission);
      MemoryUtil.memPutInt(at + 12L, Float.floatToRawIntBits(shade));
      MemoryUtil.memPutByte(at + 16L, (byte)skipRule);
      MemoryUtil.memPutShort(at + 17L, (short)skipKey);
      MemoryUtil.memPutShort(at + 19L, (short)blockId);
      MemoryUtil.memPutShort(at + 21L, (short)occlusion[0]);
      MemoryUtil.memPutShort(at + 23L, (short)occlusion[1]);
      MemoryUtil.memPutShort(at + 25L, (short)occlusion[2]);
      MemoryUtil.memPutShort(at + 27L, (short)occlusion[3]);
      MemoryUtil.memPutShort(at + 29L, (short)occlusion[4]);
      MemoryUtil.memPutShort(at + 31L, (short)occlusion[5]);
      MemoryUtil.memPutByte(at + 33L, (byte)tints.length);
      MemoryUtil.memPutShort(at + 34L, (short)modelId);
      MemoryUtil.memPutByte(at + 36L, (byte)fluidGroup);
      MemoryUtil.memPutShort(at + 37L, (short)fluidModelId);
      MemoryUtil.memPutByte(at + 39L, (byte)amount);
      MemoryUtil.memPutInt(at + 40L, Float.floatToRawIntBits(ownHeight));
      MemoryUtil.memPutByte(at + 44L, (byte)sturdy);
      MemoryUtil.memPutByte(at + 45L, (byte)extra);
      MemoryUtil.memPutShort(at + 46L, (short)nameLen);
      long nameAt = at + 48L;
      for (int i = 0; i < nameLen; i++) {
         MemoryUtil.memPutByte(nameAt + i, name[i]);
      }
      defLength += 48 + nameLen;
   }

   private static boolean customSeed(final BlockState s) {
      BlockPos.MutableBlockPos pos = customSeedPos;

      for (int i = 0; i < 6; i++) {
         pos.set(37 * i - 91, 13 * i - 20, 61 - 29 * i);
         if (s.getSeed(pos) != net.minecraft.util.Mth.getSeed(pos)) {
            return true;
         }
      }

      return false;
   }

   private static int modelId(final BlockStateModel model) {
      Integer existing = modelIds.get(model);
      if (existing != null) {
         return existing;
      }

      int traits;
      int id;
      if (model != null && model.getClass() == SingleVariant.class) {
         SingleVariant single = (SingleVariant)model;
         BlockStateModelPart part = single.web263Part();
         int part0 = partId(part);
         if (part0 == 65535) {
            return 65535;
         }
         traits = partTraits.get(part);
         id = modelIds.size();
         recordStart = defLength;
         d8(REC_MODEL);
         d16(id);
         d8(0);
         d16(part0);
      } else if (model != null && model.getClass() == WeightedVariants.class) {
         WeightedVariants weighted = (WeightedVariants)model;
         List<Weighted<BlockStateModel>> entries = weighted.web263List().unwrap();
         int[] children = new int[entries.size()];
         int total = 0;
         traits = entries.size() > 1 ? TRAIT_RANDOM : 0;

         for (int i = 0; i < children.length; i++) {
            BlockStateModel child = entries.get(i).value();
            children[i] = modelId(child);
            if (children[i] == 65535) {
               return 65535;
            }

            traits |= modelTraits.get(child);
            total += entries.get(i).weight();
         }

         id = modelIds.size();
         recordStart = defLength;
         d8(REC_MODEL);
         d16(id);
         d8(1);
         d16(children.length);
         d32(total);

         for (int i = 0; i < children.length; i++) {
            d32(entries.get(i).weight());
            d16(children[i]);
         }
      } else if (model != null && model.getClass() == MultiPartModel.class) {
         MultiPartModel multi = (MultiPartModel)model;
         List<BlockStateModel> models = multi.web263Models();
         int[] children = new int[models.size()];
         traits = 0;

         for (int i = 0; i < children.length; i++) {
            children[i] = modelId(models.get(i));
            if (children[i] == 65535) {
               return 65535;
            }

            traits |= modelTraits.get(models.get(i));
         }

         id = modelIds.size();
         recordStart = defLength;
         d8(REC_MODEL);
         d16(id);
         d8(2);
         d16(children.length);

         for (int child : children) {
            d16(child);
         }
      } else {
         return 65535;
      }

      if (id >= 65535) {
         throw new IllegalStateException("model table full");
      }

      recordStart = -1;
      modelIds.put(model, id);
      modelTraits.put(model, traits);
      return id;
   }

   private static int partId(final BlockStateModelPart part) {
      if (part == null || part.getClass() != SimpleModelWrapper.class) {
         return 65535;
      }
      QuadCollection qc = ((SimpleModelWrapper)part).quads();
      if (qc == null || qc.getClass() != QuadCollection.class) {
         return 65535;
      }
      Integer existing = partIds.get(part);
      if (existing != null) {
         return existing;
      }

      int id = partIds.size();
      if (id >= 65535) {
         throw new IllegalStateException("part table full");
      }

      int traits = 0;
      recordStart = defLength;
      d8(REC_PART);
      d16(id);
      d8(part.useAmbientOcclusion() ? 1 : 0);

      for (int bucket = 0; bucket < 7; bucket++) {
         List<BakedQuad> quads = part.getQuads(bucket < 6 ? DIRECTIONS[bucket] : null);
         d16(quads.size());
         if (bucket == 6 && !quads.isEmpty()) {
            traits |= TRAIT_UNCULLED;
         }

         for (BakedQuad quad : quads) {
            BakedQuad.MaterialInfo material = quad.materialInfo();

            for (int v = 0; v < 4; v++) {
               Vector3fc position = quad.position(v);
               df(position.x());
               df(position.y());
               df(position.z());
            }

            for (int v = 0; v < 4; v++) {
               long packed = quad.packedUV(v);
               df(UVPair.unpackU(packed));
               df(UVPair.unpackV(packed));
            }

            Direction shade = material.shadeDirectionOverride();
            TextureAtlasSprite sprite = material.sprite();
            int layer = material.layer().ordinal();
            traits |= 1 << layer + TRAIT_LAYER_SHIFT;
            d8(quad.direction().ordinal());
            d8(layer);
            d8(material.tintIndex());
            d8(shade == null ? -1 : shade.ordinal());
            d8(material.lightEmission());
            d8(0);
            d16(sprite.isAnimated() ? spriteId(sprite.contents()) : 0);
         }
      }

      recordStart = -1;
      partIds.put(part, id);
      partTraits.put(part, traits);
      return id;
   }

   private static int fluidModelId(final FluidModel model) {
      Integer existing = fluidModelIds.get(model);
      if (existing != null) {
         return existing;
      }

      int id = fluidModelIds.size();
      recordStart = defLength;
      d8(REC_FLUID_MODEL);
      d16(id);
      d8(model.layer().ordinal());
      d8(model.overlayMaterial() != null ? 1 : 0);
      d8(model.tintSource() != null ? 1 : 0);
      dSprite(model.stillMaterial().sprite());
      dSprite(model.flowingMaterial().sprite());
      dSprite(model.overlayMaterial() != null ? model.overlayMaterial().sprite() : model.stillMaterial().sprite());
      recordStart = -1;
      fluidModelIds.put(model, id);
      return id;
   }

   private static void dSprite(final TextureAtlasSprite sprite) {
      df(sprite.getU0());
      df(sprite.getU1());
      df(sprite.getV0());
      df(sprite.getV1());
      d16(sprite.isAnimated() ? spriteId(sprite.contents()) : 0);
   }

   private static int spriteId(final SpriteContents contents) {
      Integer existing = spriteIds.get(contents);
      if (existing != null) {
         return existing;
      }

      sprites.add(contents);
      int id = sprites.size();
      spriteIds.put(contents, id);
      return id;
   }

   private static int shapeMaskHash(final long m0, final long m1, final long m2, final long m3) {
      long h = m0 * 0x9E3779B97F4A7C15L ^ m1 * 0xBF58476D1CE4E5B9L ^ m2 * 0x94D049BB133111EBL ^ m3;
      h ^= h >>> 30;
      h *= 0xBF58476D1CE4E5B9L;
      h ^= h >>> 27;
      return (int)(h ^ (h >>> 31));
   }

   private static void shapeMaskRehash(final int newCap) {
      long[] oldTbl = shapeMaskTable;
      int[] oldIds = shapeMaskIds;
      long[] newTbl = new long[newCap * 4];
      int[] newIds = new int[newCap];
      int mask = newCap - 1;
      for (int i = 0; i < oldIds.length; i++) {
         int id = oldIds[i];
         if (id != 0) {
            int o = i << 2;
            long m0 = oldTbl[o];
            long m1 = oldTbl[o + 1];
            long m2 = oldTbl[o + 2];
            long m3 = oldTbl[o + 3];
            int slot = shapeMaskHash(m0, m1, m2, m3) & mask;
            while (newIds[slot] != 0) {
               slot = (slot + 1) & mask;
            }
            int d = slot << 2;
            newTbl[d] = m0;
            newTbl[d + 1] = m1;
            newTbl[d + 2] = m2;
            newTbl[d + 3] = m3;
            newIds[slot] = id;
         }
      }
      shapeMaskTable = newTbl;
      shapeMaskIds = newIds;
   }

   private static int shapeMaskLookupOrInsert(final long m0, final long m1, final long m2, final long m3) {
      int[] ids = shapeMaskIds;
      long[] tbl = shapeMaskTable;
      int mask = ids.length - 1;
      int slot = shapeMaskHash(m0, m1, m2, m3) & mask;
      for (;;) {
         int existing = ids[slot];
         if (existing == 0) {
            int newId = shapeMaskCount + 2;
            if (newId >= 65535) {
               throw new IllegalStateException("shape table full");
            }
            if ((shapeMaskCount + 1) * 2 >= ids.length) {
               shapeMaskRehash(ids.length * 2);
               ids = shapeMaskIds;
               tbl = shapeMaskTable;
               mask = ids.length - 1;
               slot = shapeMaskHash(m0, m1, m2, m3) & mask;
               while (ids[slot] != 0) {
                  slot = (slot + 1) & mask;
               }
            }
            int d = slot << 2;
            tbl[d] = m0;
            tbl[d + 1] = m1;
            tbl[d + 2] = m2;
            tbl[d + 3] = m3;
            ids[slot] = newId;
            shapeMaskCount++;
            return -newId; // negative indicates newly inserted
         }
         int o = slot << 2;
         if (tbl[o] == m0 && tbl[o + 1] == m1 && tbl[o + 2] == m2 && tbl[o + 3] == m3) {
            return existing;
         }
         slot = (slot + 1) & mask;
      }
   }

   private static int shapeId(final VoxelShape shape, final Direction.Axis axis) {
      Integer existing = shapeIds.get(shape);
      if (existing != null) {
         return existing;
      }

      final int[] rows = shapeRowsScratch;
      java.util.Arrays.fill(rows, 0);
      final boolean[] offGrid = shapeOffGridScratch;
      offGrid[0] = false;
      shape.forAllBoxes((x1, y1, z1, x2, y2, z2) -> {
         double u1;
         double u2;
         double v1;
         double v2;
         switch (axis) {
            case X:
               u1 = z1;
               u2 = z2;
               v1 = y1;
               v2 = y2;
               break;
            case Y:
               u1 = x1;
               u2 = x2;
               v1 = z1;
               v2 = z2;
               break;
            default:
               u1 = x1;
               u2 = x2;
               v1 = y1;
               v2 = y2;
         }

         int a1 = grid(u1, offGrid);
         int a2 = grid(u2, offGrid);
         int b1 = grid(v1, offGrid);
         int b2 = grid(v2, offGrid);

         for (int v = b1; v < b2; v++) {
            for (int u = a1; u < a2; u++) {
               rows[v] |= 1 << u;
            }
         }
      });
      int id;
      if (offGrid[0]) {
         id = 65535;
      } else {
         long m0 = (rows[0] & 0xFFFFL) | ((rows[1] & 0xFFFFL) << 16) | ((rows[2] & 0xFFFFL) << 32) | ((rows[3] & 0xFFFFL) << 48);
         long m1 = (rows[4] & 0xFFFFL) | ((rows[5] & 0xFFFFL) << 16) | ((rows[6] & 0xFFFFL) << 32) | ((rows[7] & 0xFFFFL) << 48);
         long m2 = (rows[8] & 0xFFFFL) | ((rows[9] & 0xFFFFL) << 16) | ((rows[10] & 0xFFFFL) << 32) | ((rows[11] & 0xFFFFL) << 48);
         long m3 = (rows[12] & 0xFFFFL) | ((rows[13] & 0xFFFFL) << 16) | ((rows[14] & 0xFFFFL) << 32) | ((rows[15] & 0xFFFFL) << 48);

         int lookup = shapeMaskLookupOrInsert(m0, m1, m2, m3);
         if (lookup > 0) {
            id = lookup;
         } else {
            id = -lookup;
            recordStart = defLength;
            dEnsure(35);
            long at = defAddress + defLength;
            MemoryUtil.memPutByte(at, (byte)REC_SHAPE);
            MemoryUtil.memPutShort(at + 1L, (short)id);
            MemoryUtil.memPutLong(at + 3L, m0);
            MemoryUtil.memPutLong(at + 11L, m1);
            MemoryUtil.memPutLong(at + 19L, m2);
            MemoryUtil.memPutLong(at + 27L, m3);
            defLength += 35;
            recordStart = -1;
         }
      }

      shapeIds.put(shape, id);
      return id;
   }

   private static int grid(final double value, final boolean[] offGrid) {
      double scaled = value * 16.0;
      int rounded = (int)Math.round(scaled);
      if (Math.abs(scaled - rounded) > 1.0E-6 || rounded < 0 || rounded > 16) {
         offGrid[0] = true;
         return 0;
      }

      return rounded;
   }

   private static void dEnsure(final int more) {
      if (defLength + more > defCapacity) {
         defCapacity = Math.max(defCapacity * 2, defLength + more);
         defAddress = MemoryUtil.nmemRealloc(defAddress, defCapacity);
      }
   }

   private static void d8(final int value) {
      dEnsure(1);
      MemoryUtil.memPutByte(defAddress + defLength, (byte)value);
      defLength++;
   }

   private static void d16(final int value) {
      dEnsure(2);
      MemoryUtil.memPutShort(defAddress + defLength, (short)value);
      defLength += 2;
   }

   private static void d32(final int value) {
      dEnsure(4);
      MemoryUtil.memPutInt(defAddress + defLength, value);
      defLength += 4;
   }

   private static void df(final float value) {
      d32(Float.floatToRawIntBits(value));
   }
}
