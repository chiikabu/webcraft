// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
import net.minecraft.SharedConstants;
import net.minecraft.client.web.mods.ModJarInspector;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;

/** Eaglercraft archives and pre-flattening Anvil saves. No browser or filesystem dependencies. */
final class WebEpkPack {
	private static final String V1 = "EAGPKG!!";
	private static final String V2 = "EAGPKG$$";
	private static final String FOOTER = ":::YEE:>";

	private WebEpkPack() {
	}

	private static boolean at(byte[] bytes, int offset, String text) {
		if (offset < 0 || bytes.length - offset < text.length()) return false;
		for (int i = 0; i < text.length(); i++) {
			if (bytes[offset + i] != text.charAt(i)) return false;
		}
		return true;
	}

	static boolean matches(byte[] bytes) {
		return at(bytes, 0, V2) || at(bytes, 0, V1);
	}

	static Map<String, byte[]> unpack(byte[] archive) throws IOException {
		if (at(archive, 0, V1)) return unpackOld(archive);
		if (!at(archive, 0, V2)) throw new IOException("Invalid EPK signature");
		boolean footer = at(archive, archive.length - 8, FOOTER);
		int end = archive.length - (footer ? 8 : 0);
		if (end < 10) throw new IOException("Truncated EPK header");
		ByteArrayInputStream bytes = new ByteArrayInputStream(archive, 8, end - 8);
		DataInputStream header = new DataInputStream(bytes);
		if (!name(header).startsWith("ver2.")) throw new IOException("Unsupported EPK version");
		name(header); // original filename
		// EPKCompiler writes a big-endian unsigned short. Some exporters use a byte instead.
		int start = end - bytes.available();
		int wide = start + 2 + header.readUnsignedShort() + 8;
		int narrow = start + 1 + (archive[start] & 255) + 8;
		boolean compact = !hasCompression(archive, wide, end) && hasCompression(archive, narrow, end);
		if (!compact && !footer) throw new IOException("Missing EPK footer");
		int countAt = compact ? narrow : wide;
		if (countAt > end - 5) throw new IOException("Truncated EPK header");
		header = new DataInputStream(new ByteArrayInputStream(archive, countAt, end - countAt));
		int count = header.readInt(); // includes HEAD objects
		if (count < 0 || count > WebZipPack.MAX_ENTRIES) throw new IOException("Invalid EPK entry count");
		InputStream stream = switch (header.readUnsignedByte()) {
			case 'G' -> new GZIPInputStream(header);
			case 'Z' -> new InflaterInputStream(header);
			case '0' -> header;
			default -> throw new IOException("Unsupported EPK compression");
		};
		Map<String, byte[]> files = new LinkedHashMap<>();
		WebZipPack.Budget budget = new WebZipPack.Budget();
		try (DataInputStream in = new DataInputStream(new BufferedInputStream(stream))) {
			int records = 0;
			while (true) {
				in.mark(1);
				int first = in.read();
				if (first == 'E') {
					expect(in, "ND$");
					break;
				}
				if (first == -1) {
					if (!compact || footer) throw new IOException("Missing EPK end marker");
					break;
				}
				in.reset();
				records++;
				String type = text(in, 4);
				String path = name(in);
				int size = in.readInt();
				if ("FILE".equals(type)) {
					if (files.size() >= count) throw new IOException("Too many EPK files");
					if (size < 5) throw new IOException("Invalid EPK file length");
					int expected = in.readInt();
					byte[] data = readFile(in, files, path, budget.reserve(size - 5));
					CRC32 crc = new CRC32();
					crc.update(data, 0, data.length);
					if ((int) crc.getValue() != expected) throw new IOException("EPK file CRC32 mismatch");
					// len includes the CRC and colon. The closing '>' belongs to the object.
					expect(in, ":>");
				} else if ("HEAD".equals(type)) {
					skip(in, budget.reserve(size));
					in.mark(1);
					if (in.read() != '>') {
						if (!compact) throw new IOException("Invalid EPK header record");
						in.reset();
					}
				} else {
					throw new IOException("Invalid EPK record or entry count");
				}
			}
			// Compact exporters sometimes exclude HEAD objects from the file count.
			if (records != count && !(compact && files.size() == count)) throw new IOException("Invalid EPK entry count");
			if (in.read() != -1) throw new IOException("Unexpected data after EPK records");
		}
		return files;
	}

	private static boolean hasCompression(byte[] a, int i, int end) {
		return i <= end - 5 && (a[i + 4] == '0' || a[i + 4] == 'G' || a[i + 4] == 'Z');
	}

	private static Map<String, byte[]> unpackOld(byte[] archive) throws IOException {
		DataInputStream header = new DataInputStream(new ByteArrayInputStream(archive, 8, archive.length - 8));
		boolean gzip = archive.length >= 10 && (archive[8] & 255) == 31 && (archive[9] & 255) == 139;
		// Original EAGPKG!! has a modified UTF comment, zlib, UTF tags and a SHA-1 per file.
		if (!gzip) header.readUTF();
		Map<String, byte[]> files = new LinkedHashMap<>();
		WebZipPack.Budget budget = new WebZipPack.Budget();
		InputStream stream = gzip ? new GZIPInputStream(header) : new InflaterInputStream(header);
		try (DataInputStream in = new DataInputStream(new BufferedInputStream(stream))) {
			while (true) {
				in.mark(1);
				int first = in.readUnsignedByte();
				in.reset();
				boolean utf = first == 0;
				String tag = utf ? in.readUTF() : text(in, first == '<' ? 5 : 4);
				if (" end".equals(tag) || (gzip && ("<END>".equals(tag) || "END$".equals(tag)))) break;
				boolean hashed = "<file>".equals(tag);
				if (!hashed && (!gzip || !("<FILE>".equals(tag) || "<FILE".equals(tag) || "FILE".equals(tag)))) {
					throw new IOException("Invalid EPK v1 record");
				}
				if ("<FILE".equals(tag)) expect(in, ">");
				in.mark(1);
				int prefix = in.readUnsignedByte();
				in.reset();
				String path = utf || prefix == 0 ? in.readUTF() : name(in);
				byte[] digest = new byte[20];
				if (hashed) in.readFully(digest);
				byte[] data = readFile(in, files, path, budget.reserve(in.readInt()));
				if (hashed) {
					String actual = ModJarInspector.sha1Hex(data);
					for (int i = 0; i < 40; i++) {
						int digit = (digest[i / 2] >> ((1 - i % 2) * 4)) & 15;
						if (Character.digit(actual.charAt(i), 16) != digit) throw new IOException("EPK v1 checksum mismatch");
					}
					if (!"</file>".equals(in.readUTF())) throw new IOException("Invalid EPK v1 closing tag");
				} else if (utf) {
					in.mark(16);
					if (!"</FILE>".equals(in.readUTF())) in.reset();
				} else {
					in.mark(8);
					if (in.read() == '<' && in.read() == '/') expect(in, "FILE>");
					else in.reset();
				}
			}
			if (in.read() != -1) throw new IOException("Unexpected data after EPK v1 records");
		}
		return files;
	}

	private static byte[] readFile(DataInputStream in, Map<String, byte[]> files, String path, int size) throws IOException {
		path = WebZipPack.worldPath(path);
		if (path.endsWith("/") || files.containsKey(path)) throw new IOException("Invalid or duplicate EPK path");
		byte[] data = new byte[size];
		in.readFully(data);
		files.put(path, data);
		return data;
	}

	private static void skip(DataInputStream in, int length) throws IOException {
		while (length > 0) {
			int n = in.skipBytes(length);
			if (n == 0) throw new IOException("Truncated EPK metadata");
			length -= n;
		}
	}

	private static String name(DataInputStream in) throws IOException {
		return text(in, in.readUnsignedByte());
	}

	private static String text(DataInputStream in, int length) throws IOException {
		byte[] bytes = new byte[length];
		in.readFully(bytes);
		return new String(bytes, StandardCharsets.UTF_8);
	}

	private static void expect(DataInputStream in, String token) throws IOException {
		if (!token.equals(text(in, token.length()))) throw new IOException("Invalid EPK record terminator");
	}

	private static final int VERSION = SharedConstants.WORLD_VERSION;
	private static final String[] DIMENSIONS = {"overworld", "the_nether", "the_end"};
	private static final String[] LEGACY = {"region/", "DIM-1/region/", "DIM1/region/"};
	private static final String[] EAGLER = {"level0/", "level-1/", "level1/"};

	static CompoundTag readLevel(byte[] bytes) throws IOException {
		CompoundTag tag = readNbt(bytes, 0, bytes.length, 1, WebZipPack.MAX_ENTRY_BYTES);
		if (!(tag.get("Data") instanceof CompoundTag data)) throw new IOException("Missing level.dat Data compound");
		return data;
	}

	private static CompoundTag readNbt(byte[] bytes, int start, int length, int compression, int quota) throws IOException {
		InputStream raw = new ByteArrayInputStream(bytes, start, length);
		InputStream stream = switch (compression) {
			case 1 -> new GZIPInputStream(raw);
			case 2 -> new InflaterInputStream(raw);
			case 3 -> raw;
			default -> throw new IOException("Unsupported Anvil chunk compression");
		};
		try (DataInputStream in = new DataInputStream(new BufferedInputStream(stream))) {
			CompoundTag tag = NbtIo.read(in, new NbtAccounter(quota, 128));
			if (in.read() != -1) throw new IOException("Trailing data in world NBT");
			return tag;
		}
	}

	static Map<String, byte[]> convert(Map<String, byte[]> files, String root, CompoundTag level) throws IOException {
		Conversion conversion = new Conversion(root);
		for (Map.Entry<String, byte[]> file : files.entrySet()) {
			String path = WebWorlds.safeEntry(root, file.getKey());
			if (path == null) continue;
			for (int d = 0; d < 3; d++) {
				if (path.startsWith(LEGACY[d]) || path.startsWith(EAGLER[d])) {
					byte[] bytes = file.getValue();
					if (path.endsWith(".mca")) {
						conversion.region(bytes, d);
					} else if (path.endsWith(".mcr") || path.endsWith(".mcc")) {
						throw new IOException("Unsupported legacy region format");
					} else {
						int codec = bytes.length >= 2 && (bytes[0] & 255) == 31 && (bytes[1] & 255) == 139 ? 1 : 2;
						conversion.chunk(bytes, 0, bytes.length, codec, d);
					}
					break;
				}
			}
		}
		if (conversion.regions.isEmpty()) throw new IOException("No legacy Anvil chunks found in this world");
		conversion.metadata(level);
		if (files.containsKey(root + "icon.png")) conversion.put("icon.png", files.get(root + "icon.png"));
		for (Map.Entry<String, Region> entry : conversion.regions.entrySet()) {
			conversion.put(entry.getKey(), entry.getValue().finish());
		}
		return conversion.output;
	}

	private static final class Conversion {
		final String root;
		final Map<String, Region> regions = new LinkedHashMap<>();
		final Map<String, byte[]> output = new LinkedHashMap<>();
		final WebZipPack.Budget budget = new WebZipPack.Budget();
		long regionBytes;
		int chunks;

		Conversion(String root) {
			this.root = root;
		}

		void put(String path, byte[] data) throws IOException {
			budget.reserve(data.length);
			output.put(root + path, data);
		}

		void region(byte[] bytes, int dimension) throws IOException {
			if (bytes.length < 8192 || bytes.length % 4096 != 0) throw new IOException("Truncated Anvil region");
			boolean[] used = new boolean[bytes.length / 4096];
			for (int i = 0; i < 4096; i += 4) {
				int location = integer(bytes, i);
				if (location == 0) continue;
				int sector = location >>> 8, count = location & 255;
				if (sector < 2 || count == 0 || sector + count > used.length) throw new IOException("Invalid Anvil location");
				for (int j = sector; j < sector + count; j++) {
					if (used[j]) throw new IOException("Overlapping Anvil chunks");
					used[j] = true;
				}
				int offset = sector * 4096;
				int length = integer(bytes, offset);
				if (length < 2 || length > count * 4096 - 4) throw new IOException("Invalid Anvil chunk size");
				chunk(bytes, offset + 5, length - 1, bytes[offset + 4], dimension);
			}
		}

		void chunk(byte[] bytes, int offset, int length, int codec, int dimension) throws IOException {
			if (++chunks > WebZipPack.MAX_ENTRIES) throw new IOException("Too many legacy chunks");
			CompoundTag source = readNbt(bytes, offset, length, codec, 4 * 1024 * 1024);
			CompoundTag level = source.getCompoundOrEmpty("Level");
			if (source.getIntOr("DataVersion", 0) >= 1451 || !(level.get("Sections") instanceof ListTag sections)
					|| sections.size() > 16 || level.getInt("xPos").isEmpty() || level.getInt("zPos").isEmpty()) {
				throw new IOException("Expected a pre-flattening Anvil chunk with Level.Sections");
			}
			int x = level.getIntOr("xPos", 0), z = level.getIntOr("zPos", 0);
			if (x < -1875000 || x >= 1875000 || z < -1875000 || z >= 1875000) throw new IOException("Invalid chunk coordinates");
			String path = "dimensions/minecraft/" + DIMENSIONS[dimension] + "/region/r." + (x >> 5) + "." + (z >> 5) + ".mca";
			Region region = regions.get(path);
			if (region == null) {
				regionBytes += 8192;
				region = new Region();
				regions.put(path, region);
			}
			CompoundTag modern = new CompoundTag();
			modern.putInt("DataVersion", VERSION);
			modern.putInt("xPos", x);
			modern.putInt("zPos", z);
			modern.putInt("yPos", dimension == 0 ? -4 : 0);
			modern.putLong("LastUpdate", level.getLongOr("LastUpdate", 0));
			modern.putLong("InhabitedTime", level.getLongOr("InhabitedTime", 0));
			modern.putString("Status", "minecraft:full");
			modern.putBoolean("isLightOn", false);
			modern.put("sections", convertSections(sections, level.getByteArray("Biomes").orElse(null), dimension));
			modern.put("block_entities", blockEntities(level.getListOrEmpty("TileEntities"), x, z));
			modern.put("block_ticks", new ListTag());
			modern.put("fluid_ticks", new ListTag());
			modern.put("structures", new CompoundTag());
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			try (DataOutputStream data = new DataOutputStream(new DeflaterOutputStream(out))) {
				NbtIo.write(modern, data);
			}
			regionBytes += region.add((x & 31) + 32 * (z & 31), out.toByteArray());
			if (regionBytes > WebZipPack.MAX_TOTAL_BYTES) throw new IOException("Converted regions exceed 128 MiB");
		}

		void metadata(CompoundTag data) throws IOException {
			data.putInt("DataVersion", VERSION);
			data.putInt("version", 19133);
			CompoundTag version = new CompoundTag();
			version.putInt("Id", VERSION);
			version.putString("Name", "26.3");
			version.putString("Series", SharedConstants.SERIES);
			version.putBoolean("Snapshot", false);
			data.put("Version", version);
			data.putBoolean("initialized", true);
			data.putLong("LastPlayed", System.currentTimeMillis());
			CompoundTag spawn = new CompoundTag();
			spawn.putString("dimension", "minecraft:overworld");
			spawn.putIntArray("pos", new int[]{data.getIntOr("SpawnX", 0), data.getIntOr("SpawnY", 64), data.getIntOr("SpawnZ", 0)});
			spawn.putFloat("yaw", data.getFloatOr("SpawnAngle", 0));
			spawn.putFloat("pitch", 0);
			data.put("spawn", spawn);
			CompoundTag difficulty = new CompoundTag();
			String[] names = {"peaceful", "easy", "normal", "hard"};
			difficulty.putString("difficulty", names[data.getIntOr("Difficulty", 2) & 3]);
			difficulty.putBoolean("hardcore", data.getBooleanOr("hardcore", false));
			difficulty.putBoolean("locked", data.getBooleanOr("DifficultyLocked", false));
			data.put("difficulty_settings", difficulty);
			if (data.remove("Player") instanceof CompoundTag player) {
				long hi = player.getLongOr("UUIDMost", 0), lo = player.getLongOr("UUIDLeast", 0);
				if (hi == 0 && lo == 0) {
					// An old offline player may have no UUID. Its key is local to this save.
					hi = 0x0000000000004000L;
					lo = 0x8000000000000000L | (data.getLongOr("RandomSeed", 0) & 0x3fffffffffffffffL);
				}
				int[] id = {(int)(hi >>> 32), (int)hi, (int)(lo >>> 32), (int)lo};
				data.putIntArray("singleplayer_uuid", id);
				player.putIntArray("UUID", id);
				player.putInt("DataVersion", VERSION);
				int d = player.getIntOr("Dimension", 0);
				player.putString("Dimension", "minecraft:" + DIMENSIONS[d == -1 ? 1 : d == 1 ? 2 : 0]);
				player.putInt("playerGameType", player.getIntOr("playerGameType", player.getIntOr("GameType", data.getIntOr("GameType", 0))));
				player.putInt("foodLevel", player.getIntOr("foodLevel", player.getIntOr("FoodLevel", 20)));
				player.putFloat("Health", player.getFloatOr("HealF", player.getFloatOr("Health", 20)));
				CompoundTag equipment = new CompoundTag();
				player.put("Inventory", items(player.getListOrEmpty("Inventory"), equipment));
				if (!equipment.isEmpty()) player.put("equipment", equipment);
				player.put("EnderItems", items(player.getListOrEmpty("EnderItems")));
				put("players/data/" + new UUID(hi, lo) + ".dat", compressed(player));
			}
			CompoundTag top = new CompoundTag();
			top.put("Data", data);
			put("level.dat", compressed(top));

			CompoundTag gen = new CompoundTag();
			gen.putLong("seed", data.getLongOr("RandomSeed", 0));
			gen.putBoolean("generate_structures", data.getBooleanOr("MapFeatures", true));
			gen.putBoolean("bonus_chest", false);
			CompoundTag dimensions = new CompoundTag();
			for (int d = 0; d < 3; d++) {
				String id = "minecraft:" + DIMENSIONS[d];
				String preset = d == 1 ? "minecraft:nether" : d == 2 ? "minecraft:end" : id;
				CompoundTag stem = new CompoundTag();
				stem.putString("type", id);
				CompoundTag generator = new CompoundTag();
				generator.putString("type", "minecraft:noise");
				generator.putString("settings", preset);
				CompoundTag biomes = new CompoundTag();
				biomes.putString("type", d == 2 ? id : "minecraft:multi_noise");
				if (d != 2) biomes.putString("preset", preset);
				generator.put("biome_source", biomes);
				stem.put("generator", generator);
				dimensions.put(id, stem);
			}
			gen.put("dimensions", dimensions);
			saved("world_gen_settings", gen);
			CompoundTag oldRules = data.getCompoundOrEmpty("GameRules");
			CompoundTag rules = new CompoundTag();
			String[] keys = {"doDaylightCycle", "doWeatherCycle", "keepInventory", "doMobSpawning", "mobGriefing",
				"doTileDrops", "doMobLoot", "naturalRegeneration", "showDeathMessages", "commandBlockOutput"};
			String[] targets = {"advance_time", "advance_weather", "keep_inventory", "spawn_mobs", "mob_griefing",
				"block_drops", "mob_drops", "natural_health_regeneration", "show_death_messages", "command_block_output"};
			for (int i = 0; i < keys.length; i++) {
				if (oldRules.contains(keys[i])) rules.putBoolean("minecraft:" + targets[i],
					Boolean.parseBoolean(oldRules.getStringOr(keys[i], "false")));
			}
			saved("game_rules", rules);
			CompoundTag weather = new CompoundTag();
			weather.putBoolean("raining", data.getBooleanOr("raining", false));
			weather.putBoolean("thundering", data.getBooleanOr("thundering", false));
			weather.putInt("rain_time", data.getIntOr("rainTime", 0));
			weather.putInt("thunder_time", data.getIntOr("thunderTime", 0));
			weather.putInt("clear_weather_time", data.getIntOr("clearWeatherTime", 0));
			saved("weather", weather);
			CompoundTag clocks = new CompoundTag(), time = new CompoundTag();
			time.putLong("total_ticks", data.getLongOr("DayTime", data.getLongOr("Time", 0)));
			clocks.put("minecraft:overworld", time);
			saved("world_clocks", clocks);
		}

		void saved(String name, CompoundTag data) throws IOException {
			CompoundTag root = new CompoundTag();
			root.putInt("DataVersion", VERSION);
			root.put("data", data);
			put("data/minecraft/" + name + ".dat", compressed(root));
		}
	}

	private static byte[] compressed(CompoundTag tag) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		NbtIo.writeCompressed(tag, bytes);
		return bytes.toByteArray();
	}

	private static int integer(byte[] b, int p) {
		return (b[p] << 24) | ((b[p + 1] & 255) << 16) | ((b[p + 2] & 255) << 8) | (b[p + 3] & 255);
	}

	private static void integer(byte[] b, int p, int value) {
		for (int i = 3; i >= 0; i--) {
			b[p + i] = (byte) value;
			value >>>= 8;
		}
	}

	private static final class Region {
		final byte[][] chunks = new byte[1024][];
		int size = 8192;

		int add(int slot, byte[] payload) throws IOException {
			if (chunks[slot] != null) throw new IOException("Duplicate legacy chunk coordinates");
			int bytes = (payload.length + 5 + 4095) & ~4095;
			if (bytes > 255 * 4096 || (size += bytes) > WebZipPack.MAX_ENTRY_BYTES) {
				throw new IOException("Converted chunk or region is too large");
			}
			chunks[slot] = payload;
			return bytes;
		}

		byte[] finish() {
			byte[] region = new byte[size];
			int pos = 8192;
			for (int i = 0; i < chunks.length; i++) {
				byte[] payload = chunks[i];
				if (payload == null) continue;
				int sectors = (payload.length + 5 + 4095) >> 12;
				integer(region, i * 4, (pos >> 12) * 256 + sectors);
				integer(region, i * 4 + 4096, (int)(System.currentTimeMillis() / 1000L));
				integer(region, pos, payload.length + 1);
				region[pos + 4] = 2;
				System.arraycopy(payload, 0, region, pos + 5, payload.length);
				chunks[i] = null;
				pos += sectors * 4096;
			}
			return region;
		}
	}

	private static ListTag convertSections(ListTag old, byte[] biomes, int dimension) throws IOException {
		if (biomes != null && biomes.length != 256) throw new IOException("Invalid legacy biome array");
		// Index by Y so doors and double plants can read their other half across a section boundary.
		int[][] blocks = new int[16][];
		for (Tag tag : old) {
			if (!(tag instanceof CompoundTag section)) throw new IOException("Invalid legacy section");
			int y = section.getIntOr("Y", -1);
			byte[] ids = section.getByteArray("Blocks").orElse(null);
			byte[] data = section.getByteArray("Data").orElse(null);
			byte[] add = section.getByteArray("Add").orElse(null);
			if (y < 0 || y > 15 || blocks[y] != null || ids == null || ids.length != 4096
					|| (data != null && data.length != 2048) || (add != null && add.length != 2048)) {
				throw new IOException("Invalid Blocks, Data, Add or Y in legacy section");
			}
			blocks[y] = new int[4096];
			for (int i = 0; i < 4096; i++) {
				int id = (ids[i] & 255) | (nibble(add, i) << 8);
				blocks[y][i] = id > 255 ? 16 : (id << 4) | nibble(data, i);
			}
		}
		ListTag sections = new ListTag();
		CompoundTag biomeData = biomePalette(biomes, dimension);
		CompoundTag air = new CompoundTag();
		ListTag empty = new ListTag();
		empty.add(state(0, 0, 0));
		air.put("palette", empty);
		for (int y = dimension == 0 ? -4 : 0; y < (dimension == 0 ? 20 : 16); y++) {
			CompoundTag section = new CompoundTag();
			section.putByte("Y", (byte)y);
			section.put("biomes", biomeData);
			section.put("block_states", y < 0 || y >= 16 || blocks[y] == null ? air : blockPalette(blocks, y));
			sections.add(section);
		}
		return sections;
	}

	private static int nibble(byte[] data, int index) {
		return data == null ? 0 : (data[index >> 1] >> (4 * (index & 1))) & 15;
	}

	private static CompoundTag blockPalette(int[][] blocks, int y) {
		int[] indices = new int[4096];
		int[] cached = new int[4096];
		ListTag palette = new ListTag();
		Map<CompoundTag, Integer> ids = new HashMap<>();
		for (int i = 0; i < 4096; i++) {
			int code = blocks[y][i], block = code >> 4, meta = code & 15;
			if (cached[code] != 0) {
				indices[i] = cached[code] - 1;
				continue;
			}
			boolean paired = block == 64 || block == 71 || block == 175 || (block >= 193 && block <= 197);
			int other = 0;
			if (paired) {
				int adjacent = (y << 12) + i + ((meta & 8) == 0 ? 256 : -256);
				if (adjacent >= 0 && adjacent < 65536 && blocks[adjacent >> 12] != null) {
					int value = blocks[adjacent >> 12][adjacent & 4095];
					if (value >> 4 == block) other = value & 15;
				}
			}
			CompoundTag entry = state(block, meta, other);
			Integer index = ids.get(entry);
			if (index == null) {
				index = palette.size();
				ids.put(entry, index);
				palette.add(entry);
			}
			indices[i] = index;
			if (!paired) cached[code] = index + 1;
		}
		return packed(palette, indices, 4);
	}

	private static CompoundTag biomePalette(byte[] biomes, int dimension) {
		int[] indices = new int[64];
		ListTag palette = new ListTag();
		for (int i = 0; i < 16; i++) {
			int sample = (i >> 2) * 64 + (i & 3) * 4 + 34;
			int id = biomes == null ? 1 : biomes[sample] & 255;
			String name = dimension == 1 ? "nether_wastes" : dimension == 2 ? "the_end" : biome(id);
			StringTag tag = StringTag.valueOf("minecraft:" + name);
			int index = palette.indexOf(tag);
			if (index < 0) {
				index = palette.size();
				palette.add(tag);
			}
			for (int j = i; j < 64; j += 16) indices[j] = index;
		}
		return packed(palette, indices, 1);
	}

	private static CompoundTag packed(ListTag palette, int[] indices, int minBits) {
		CompoundTag container = new CompoundTag();
		container.put("palette", palette);
		if (palette.size() > 1) {
			int bits = minBits;
			while ((1 << bits) < palette.size()) bits++;
			int perLong = 64 / bits;
			long[] data = new long[(indices.length + perLong - 1) / perLong];
			for (int i = 0; i < indices.length; i++) {
				data[i / perLong] |= (long)indices[i] << ((i % perLong) * bits);
			}
			container.putLongArray("data", data);
		}
		return container;
	}

	private static String biome(int id) {
		return switch (id) {
			case 0 -> "ocean";
			case 2, 17, 130 -> "desert";
			case 3, 20 -> "windswept_hills";
			case 4, 18 -> "forest";
			case 5, 19, 133 -> "taiga";
			case 6, 134 -> "swamp";
			case 7 -> "river";
			case 8 -> "nether_wastes";
			case 9 -> "the_end";
			case 10 -> "frozen_ocean";
			case 11 -> "frozen_river";
			case 12, 13 -> "snowy_plains";
			case 14, 15 -> "mushroom_fields";
			case 16 -> "beach";
			case 21, 22, 149 -> "jungle";
			case 23, 151 -> "sparse_jungle";
			case 24 -> "deep_ocean";
			case 25 -> "stony_shore";
			case 26 -> "snowy_beach";
			case 27, 28 -> "birch_forest";
			case 29, 157 -> "dark_forest";
			case 30, 31, 158 -> "snowy_taiga";
			case 32, 33 -> "old_growth_pine_taiga";
			case 34 -> "windswept_forest";
			case 35 -> "savanna";
			case 36 -> "savanna_plateau";
			case 37, 39, 167 -> "badlands";
			case 38, 166 -> "wooded_badlands";
			case 127 -> "the_void";
			case 129 -> "sunflower_plains";
			case 131, 162 -> "windswept_gravelly_hills";
			case 132 -> "flower_forest";
			case 140 -> "ice_spikes";
			case 155, 156 -> "old_growth_birch_forest";
			case 160, 161 -> "old_growth_spruce_taiga";
			case 163, 164 -> "windswept_savanna";
			case 165 -> "eroded_badlands";
			default -> "plains";
		};
	}

	private static final String[] WOOD = {"oak", "spruce", "birch", "jungle", "acacia", "dark_oak"};
	private static final String[] COLOR = {"white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray",
		"light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"};
	private static final String[] FACING = {"down", "up", "north", "south", "west", "east"};
	private static final String[] HORIZONTAL = {"south", "west", "north", "east"};
	private static final String[] RAIL = {"north_south", "east_west", "ascending_east", "ascending_west", "ascending_north",
		"ascending_south", "south_east", "south_west", "north_west", "north_east"};

	// Fixed names are indexed by the original numeric ID. Variants and metadata follow below.
	private static final String[] BLOCK = {
		/*   0 */ "air", "stone", "grass_block", "dirt", "cobblestone", "oak_planks", "oak_sapling", "bedrock",
		/*   8 */ "water", "water", "lava", "lava", "sand", "gravel", "gold_ore", "iron_ore",
		/*  16 */ "coal_ore", "oak_log", "oak_leaves", "sponge", "glass", "lapis_ore", "lapis_block", "dispenser",
		/*  24 */ "sandstone", "note_block", "red_bed", "powered_rail", "detector_rail", "sticky_piston", "cobweb", "short_grass",
		/*  32 */ "dead_bush", "piston", "piston_head", "white_wool", "air", "dandelion", "poppy", "brown_mushroom",
		/*  40 */ "red_mushroom", "gold_block", "iron_block", "smooth_stone_slab", "smooth_stone_slab", "bricks", "tnt", "bookshelf",
		/*  48 */ "mossy_cobblestone", "obsidian", "torch", "fire", "spawner", "oak_stairs", "chest", "redstone_wire",
		/*  56 */ "diamond_ore", "diamond_block", "crafting_table", "wheat", "farmland", "furnace", "furnace", "oak_sign",
		/*  64 */ "oak_door", "ladder", "rail", "cobblestone_stairs", "oak_wall_sign", "lever", "stone_pressure_plate", "iron_door",
		/*  72 */ "oak_pressure_plate", "redstone_ore", "redstone_ore", "redstone_torch", "redstone_torch", "stone_button", "snow", "ice",
		/*  80 */ "snow_block", "cactus", "clay", "sugar_cane", "jukebox", "oak_fence", "carved_pumpkin", "netherrack",
		/*  88 */ "soul_sand", "glowstone", "nether_portal", "jack_o_lantern", "cake", "repeater", "repeater", "white_stained_glass",
		/*  96 */ "oak_trapdoor", "infested_stone", "stone_bricks", "brown_mushroom_block", "red_mushroom_block", "iron_bars", "glass_pane", "melon",
		/* 104 */ "pumpkin_stem", "melon_stem", "vine", "oak_fence_gate", "brick_stairs", "stone_brick_stairs", "mycelium", "lily_pad",
		/* 112 */ "nether_bricks", "nether_brick_fence", "nether_brick_stairs", "nether_wart", "enchanting_table", "brewing_stand", "cauldron", "end_portal",
		/* 120 */ "end_portal_frame", "end_stone", "dragon_egg", "redstone_lamp", "redstone_lamp", "oak_slab", "oak_slab", "cocoa",
		/* 128 */ "sandstone_stairs", "emerald_ore", "ender_chest", "tripwire_hook", "tripwire", "emerald_block", "spruce_stairs", "birch_stairs",
		/* 136 */ "jungle_stairs", "command_block", "beacon", "cobblestone_wall", "flower_pot", "carrots", "potatoes", "oak_button",
		/* 144 */ "skeleton_skull", "anvil", "trapped_chest", "light_weighted_pressure_plate", "heavy_weighted_pressure_plate", "comparator", "comparator", "daylight_detector",
		/* 152 */ "redstone_block", "nether_quartz_ore", "hopper", "quartz_block", "quartz_stairs", "activator_rail", "dropper", "white_terracotta",
		/* 160 */ "white_stained_glass_pane", "acacia_leaves", "acacia_log", "acacia_stairs", "dark_oak_stairs", "slime_block", "barrier", "iron_trapdoor",
		/* 168 */ "prismarine", "sea_lantern", "hay_block", "white_carpet", "terracotta", "coal_block", "packed_ice", "sunflower",
		/* 176 */ "white_banner", "white_wall_banner", "daylight_detector", "red_sandstone", "red_sandstone_stairs", "red_sandstone_slab", "red_sandstone_slab", "spruce_fence_gate",
		/* 184 */ "birch_fence_gate", "jungle_fence_gate", "dark_oak_fence_gate", "acacia_fence_gate", "spruce_fence", "birch_fence", "jungle_fence", "dark_oak_fence",
		/* 192 */ "acacia_fence", "spruce_door", "birch_door", "jungle_door", "acacia_door", "dark_oak_door", "end_rod", "chorus_plant",
		/* 200 */ "chorus_flower", "purpur_block", "purpur_pillar", "purpur_stairs", "purpur_slab", "purpur_slab", "end_stone_bricks", "beetroots",
		/* 208 */ "dirt_path", "end_gateway", "repeating_command_block", "chain_command_block", "frosted_ice", "magma_block", "nether_wart_block", "red_nether_bricks",
		/* 216 */ "bone_block", "structure_void", "observer", "white_shulker_box", "orange_shulker_box", "magenta_shulker_box", "light_blue_shulker_box", "yellow_shulker_box",
		/* 224 */ "lime_shulker_box", "pink_shulker_box", "gray_shulker_box", "light_gray_shulker_box", "cyan_shulker_box", "purple_shulker_box", "blue_shulker_box", "brown_shulker_box",
		/* 232 */ "green_shulker_box", "red_shulker_box", "black_shulker_box", "white_glazed_terracotta", "orange_glazed_terracotta", "magenta_glazed_terracotta", "light_blue_glazed_terracotta", "yellow_glazed_terracotta",
		/* 240 */ "lime_glazed_terracotta", "pink_glazed_terracotta", "gray_glazed_terracotta", "light_gray_glazed_terracotta", "cyan_glazed_terracotta", "purple_glazed_terracotta", "blue_glazed_terracotta", "brown_glazed_terracotta",
		/* 248 */ "green_glazed_terracotta", "red_glazed_terracotta", "black_glazed_terracotta", "white_concrete", "white_concrete_powder", "stone", "stone", "structure_block"
	};

	private static String variant(int meta, String... names) {
		return names[meta < names.length ? meta : 0];
	}

	private static String blockName(int id, int m) {
		return switch (id) {
			case 1 -> variant(m, "stone", "granite", "polished_granite", "diorite", "polished_diorite", "andesite", "polished_andesite");
			case 3 -> variant(m, "dirt", "coarse_dirt", "podzol");
			case 5 -> variant(m, WOOD) + "_planks";
			case 6 -> variant(m & 7, WOOD) + "_sapling";
			case 12 -> m == 1 ? "red_sand" : "sand";
			case 17, 162 -> WOOD[id == 17 ? m & 3 : 4 + (m & 1)] + ((m & 12) == 12 ? "_wood" : "_log");
			case 18, 161 -> WOOD[id == 18 ? m & 3 : 4 + (m & 1)] + "_leaves";
			case 19 -> m == 1 ? "wet_sponge" : "sponge";
			case 24 -> variant(m, "sandstone", "chiseled_sandstone", "cut_sandstone");
			case 31 -> variant(m, "dead_bush", "short_grass", "fern");
			case 35, 95, 159, 160, 171, 251, 252 -> COLOR[m] + BLOCK[id].substring(5);
			case 38 -> variant(m, "poppy", "blue_orchid", "allium", "azure_bluet", "red_tulip", "orange_tulip",
				"white_tulip", "pink_tulip", "oxeye_daisy");
			case 43, 44 -> variant(m & 7, "smooth_stone", "sandstone", "petrified_oak", "cobblestone",
				"brick", "stone_brick", "nether_brick", "quartz") + "_slab";
			case 50, 75, 76 -> (id == 50 ? "" : "redstone_") + (m >= 1 && m <= 4 ? "wall_torch" : "torch");
			case 97 -> "infested_" + variant(m, "stone", "cobblestone", "stone_bricks", "mossy_stone_bricks",
				"cracked_stone_bricks", "chiseled_stone_bricks");
			case 98 -> variant(m, "stone_bricks", "mossy_stone_bricks", "cracked_stone_bricks", "chiseled_stone_bricks");
			case 99, 100 -> m == 10 || m == 15 ? "mushroom_stem" : BLOCK[id];
			case 118 -> m == 0 ? "cauldron" : "water_cauldron";
			case 125, 126 -> variant(m & 7, WOOD) + "_slab";
			case 139 -> m == 1 ? "mossy_cobblestone_wall" : "cobblestone_wall";
			case 145 -> variant(m >> 2, "anvil", "chipped_anvil", "damaged_anvil");
			case 155 -> m == 1 ? "chiseled_quartz_block" : m >= 2 ? "quartz_pillar" : "quartz_block";
			case 168 -> variant(m, "prismarine", "prismarine_bricks", "dark_prismarine");
			case 175 -> variant(m & 7, "sunflower", "lilac", "tall_grass", "large_fern", "rose_bush", "peony");
			case 179 -> variant(m, "red_sandstone", "chiseled_red_sandstone", "cut_red_sandstone");
			default -> id >= 0 && id < 256 ? BLOCK[id] : "stone";
		};
	}

	static CompoundTag state(int id, int m, int other) {
		CompoundTag entry = new CompoundTag(), p = new CompoundTag();
		String name = blockName(id, id == 175 && (m & 8) != 0 ? other : m);
		entry.putString("id", "minecraft:" + name);
		String facing = HORIZONTAL[m & 3];
		String side = FACING[(m & 7) < 6 ? m & 7 : 2];
		String wall = variant(m & 7, "north", "east", "west", "south", "north");
		switch (id) {
			case 6 -> p.putString("stage", "" + (m >> 3));
			case 8, 9, 10, 11 -> p.putString("level", "" + m);
			case 17, 162, 170, 202, 216 -> p.putString("axis", variant(m >> 2, "y", "x", "z"));
			case 18, 161 -> p.putString("persistent", Boolean.toString((m & 4) != 0));
			case 23, 29, 33, 34, 137, 158, 198, 210, 211, 218 -> {
				p.putString("facing", side);
				if (id == 29 || id == 33) p.putString("extended", Boolean.toString(m >= 8));
				if (id == 34) p.putString("type", m >= 8 ? "sticky" : "normal");
				if (id == 218) p.putString("powered", Boolean.toString(m >= 8));
			}
			case 26 -> {
				p.putString("facing", facing);
				p.putString("part", m >= 8 ? "head" : "foot");
			}
			case 27, 28, 66, 157 -> {
				p.putString("shape", id == 66 ? variant(m, RAIL) : RAIL[(m & 7) % 6]);
				if (id != 66) p.putString("powered", Boolean.toString(m >= 8));
			}
			case 43, 44, 125, 126, 181, 182, 204, 205 ->
				p.putString("type", id == 43 || id == 125 || id == 181 || id == 204 ? "double" : m >= 8 ? "top" : "bottom");
			case 50, 75, 76 -> {
				if (m >= 1 && m <= 4) p.putString("facing", wall);
				if (id != 50) p.putString("lit", Boolean.toString(id == 76));
			}
			case 51, 81, 83 -> p.putString("age", "" + m);
			case 53, 67, 108, 109, 114, 128, 134, 135, 136, 156, 163, 164, 180, 203 -> {
				p.putString("facing", variant(m & 3, "east", "west", "south", "north"));
				p.putString("half", (m & 4) != 0 ? "top" : "bottom");
			}
			case 54, 61, 62, 65, 68, 130, 146, 177 -> {
				p.putString("facing", m >= 2 && m < 6 ? side : "north");
				if (id == 61 || id == 62) p.putString("lit", Boolean.toString(id == 62));
			}
			case 55, 147, 148, 151, 178 -> {
				p.putString("power", "" + m);
				if (id == 151 || id == 178) p.putString("inverted", Boolean.toString(id == 178));
			}
			case 59, 104, 105, 141, 142 -> p.putString("age", "" + (m & 7));
			case 60 -> p.putString("moisture", "" + (m & 7));
			case 63, 176 -> p.putString("rotation", "" + m);
			case 64, 71, 193, 194, 195, 196, 197 -> {
				int lower = m < 8 ? m : other, upper = m < 8 ? other : m;
				p.putString("half", m >= 8 ? "upper" : "lower");
				p.putString("facing", HORIZONTAL[(lower + 3) & 3]);
				p.putString("open", Boolean.toString((lower & 4) != 0));
				p.putString("hinge", (upper & 1) != 0 ? "right" : "left");
				p.putString("powered", Boolean.toString((upper & 2) != 0));
			}
			case 69, 77, 143 -> {
				int mount = m & 7;
				p.putString("face", mount == 0 || mount == 7 ? "ceiling" : mount > 4 ? "floor" : "wall");
				p.putString("facing", mount == 0 || mount == 6 ? "east" : wall);
				p.putString("powered", Boolean.toString(m >= 8));
			}
			case 70, 72 -> p.putString("powered", Boolean.toString(m != 0));
			case 73, 74, 123, 124 -> p.putString("lit", Boolean.toString(id == 74 || id == 124));
			case 78 -> p.putString("layers", "" + ((m & 7) + 1));
			case 86, 91, 145 -> p.putString("facing", facing);
			case 90 -> p.putString("axis", m == 2 ? "z" : "x");
			case 92 -> p.putString("bites", "" + Math.min(6, m));
			case 93, 94, 149, 150 -> {
				p.putString("facing", HORIZONTAL[(m + 2) & 3]);
				p.putString("powered", Boolean.toString(id == 94 || id == 150 || (id == 149 && m >= 8)));
				if (id < 149) p.putString("delay", "" + ((m >> 2) + 1));
				else p.putString("mode", (m & 4) == 0 ? "compare" : "subtract");
			}
			case 96, 167 -> {
				p.putString("facing", variant(m & 3, "north", "south", "west", "east"));
				p.putString("open", Boolean.toString((m & 4) != 0));
				p.putString("half", m >= 8 ? "top" : "bottom");
			}
			case 106 -> {
				for (int i = 0; i < 4; i++) p.putString(HORIZONTAL[i], Boolean.toString((m & (1 << i)) != 0));
			}
			case 107, 183, 184, 185, 186, 187 -> {
				p.putString("facing", facing);
				p.putString("open", Boolean.toString((m & 4) != 0));
				p.putString("powered", Boolean.toString(m >= 8));
			}
			case 115, 207, 212 -> p.putString("age", "" + (m & 3));
			case 118 -> { if (m > 0) p.putString("level", "" + Math.min(3, m)); }
			case 120 -> {
				p.putString("facing", facing);
				p.putString("eye", Boolean.toString((m & 4) != 0));
			}
			case 127 -> {
				p.putString("facing", facing);
				p.putString("age", "" + Math.min(2, m >> 2));
			}
			case 131 -> {
				p.putString("facing", facing);
				p.putString("attached", Boolean.toString((m & 4) != 0));
				p.putString("powered", Boolean.toString(m >= 8));
			}
			case 154 -> {
				p.putString("facing", (m & 7) == 1 ? "down" : side);
				p.putString("enabled", Boolean.toString(m < 8));
			}
			case 155 -> { if (m >= 2) p.putString("axis", m == 3 ? "x" : m == 4 ? "z" : "y"); }
			case 175 -> p.putString("half", m >= 8 ? "upper" : "lower");
			case 200 -> p.putString("age", "" + Math.min(5, m));
			default -> {
				if (id >= 219 && id <= 234) p.putString("facing", side);
				if (id >= 235 && id <= 250) p.putString("facing", facing);
			}
		}
		if (!p.isEmpty()) entry.put("properties", p);
		return entry;
	}

	private static ListTag blockEntities(ListTag old, int x, int z) {
		ListTag result = new ListTag();
		for (Tag tag : old) {
			if (!(tag instanceof CompoundTag tile) || (tile.getIntOr("x", 0) >> 4) != x || (tile.getIntOr("z", 0) >> 4) != z) continue;
			String id = switch (tile.getStringOr("id", "")) {
				case "Chest", "minecraft:chest" -> "chest";
				case "minecraft:trapped_chest" -> "trapped_chest";
				case "Furnace", "minecraft:furnace" -> "furnace";
				case "Hopper", "minecraft:hopper" -> "hopper";
				case "Dropper", "minecraft:dropper" -> "dropper";
				case "Trap", "minecraft:dispenser" -> "dispenser";
				case "Cauldron", "minecraft:brewing_stand" -> "brewing_stand";
				case "minecraft:shulker_box" -> "shulker_box";
				default -> null;
			};
			if (id == null) continue;
			CompoundTag entity = new CompoundTag();
			entity.putString("id", "minecraft:" + id);
			entity.putInt("x", tile.getIntOr("x", 0));
			entity.putInt("y", tile.getIntOr("y", 0));
			entity.putInt("z", tile.getIntOr("z", 0));
			entity.put("Items", items(tile.getListOrEmpty("Items")));
			result.add(entity);
		}
		return result;
	}

	private static final String[] ITEM = {
		/* 256 */ "iron_shovel", "iron_pickaxe", "iron_axe", "flint_and_steel", "apple", "bow", "arrow", "coal",
		/* 264 */ "diamond", "iron_ingot", "gold_ingot", "iron_sword", "wooden_sword", "wooden_shovel", "wooden_pickaxe", "wooden_axe",
		/* 272 */ "stone_sword", "stone_shovel", "stone_pickaxe", "stone_axe", "diamond_sword", "diamond_shovel", "diamond_pickaxe", "diamond_axe",
		/* 280 */ "stick", "bowl", "mushroom_stew", "golden_sword", "golden_shovel", "golden_pickaxe", "golden_axe", "string",
		/* 288 */ "feather", "gunpowder", "wooden_hoe", "stone_hoe", "iron_hoe", "diamond_hoe", "golden_hoe", "wheat_seeds",
		/* 296 */ "wheat", "bread", "leather_helmet", "leather_chestplate", "leather_leggings", "leather_boots", "chainmail_helmet", "chainmail_chestplate",
		/* 304 */ "chainmail_leggings", "chainmail_boots", "iron_helmet", "iron_chestplate", "iron_leggings", "iron_boots", "diamond_helmet", "diamond_chestplate",
		/* 312 */ "diamond_leggings", "diamond_boots", "golden_helmet", "golden_chestplate", "golden_leggings", "golden_boots", "flint", "porkchop",
		/* 320 */ "cooked_porkchop", "painting", "golden_apple", "oak_sign", "oak_door", "bucket", "water_bucket", "lava_bucket",
		/* 328 */ "minecart", "saddle", "iron_door", "redstone", "snowball", "oak_boat", "leather", "milk_bucket",
		/* 336 */ "brick", "clay_ball", "sugar_cane", "paper", "book", "slime_ball", "chest_minecart", "furnace_minecart",
		/* 344 */ "egg", "compass", "fishing_rod", "clock", "glowstone_dust", "cod", "cooked_cod", "ink_sac",
		/* 352 */ "bone", "sugar", "cake", "red_bed", "repeater", "cookie", "filled_map", "shears",
		/* 360 */ "melon_slice", "pumpkin_seeds", "melon_seeds", "beef", "cooked_beef", "chicken", "cooked_chicken", "rotten_flesh",
		/* 368 */ "ender_pearl", "blaze_rod", "ghast_tear", "gold_nugget", "nether_wart", "potion", "glass_bottle", "spider_eye",
		/* 376 */ "fermented_spider_eye", "blaze_powder", "magma_cream", "brewing_stand", "cauldron", "ender_eye", "glistering_melon_slice", "",
		/* 384 */ "experience_bottle", "fire_charge", "writable_book", "written_book", "emerald", "item_frame", "flower_pot", "carrot",
		/* 392 */ "potato", "baked_potato", "poisonous_potato", "map", "golden_carrot", "skeleton_skull", "carrot_on_a_stick", "nether_star",
		/* 400 */ "pumpkin_pie", "firework_rocket", "firework_star", "enchanted_book", "comparator", "netherbrick", "quartz", "tnt_minecart",
		/* 408 */ "hopper_minecart", "prismarine_shard", "prismarine_crystals", "rabbit", "cooked_rabbit", "rabbit_stew", "rabbit_foot", "rabbit_hide",
		/* 416 */ "armor_stand", "iron_horse_armor", "golden_horse_armor", "diamond_horse_armor", "lead", "name_tag", "command_block_minecart"
	};

	private static String itemName(String name, int damage) {
		return switch (name) {
			case "coal" -> damage == 1 ? "charcoal" : name;
			case "golden_apple" -> damage == 1 ? "enchanted_golden_apple" : name;
			case "fish", "cod" -> variant(damage, "cod", "salmon", "tropical_fish", "pufferfish");
			case "cooked_fish", "cooked_cod" -> damage == 1 ? "cooked_salmon" : "cooked_cod";
			case "dye", "ink_sac" -> variant(damage, "ink_sac", "red_dye", "green_dye", "cocoa_beans",
				"lapis_lazuli", "purple_dye", "cyan_dye", "light_gray_dye", "gray_dye", "pink_dye",
				"lime_dye", "yellow_dye", "light_blue_dye", "magenta_dye", "orange_dye", "bone_meal");
			case "wooden_door" -> "oak_door";
			case "boat" -> "oak_boat";
			case "sign" -> "oak_sign";
			case "bed" -> damage == 0 ? "red_bed" : COLOR[damage & 15] + "_bed";
			case "reeds" -> "sugar_cane";
			case "melon" -> "melon_slice";
			case "speckled_melon" -> "glistering_melon_slice";
			case "fireworks" -> "firework_rocket";
			case "firework_charge" -> "firework_star";
			case "golden_rail" -> "powered_rail";
			case "slime" -> "slime_block";
			case "web" -> "cobweb";
			case "brick_block" -> "bricks";
			case "netherbrick" -> "nether_brick";
			case "nether_brick" -> "nether_bricks";
			case "fence" -> "oak_fence";
			case "fence_gate" -> "oak_fence_gate";
			case "hardened_clay" -> "terracotta";
			case "snow_layer" -> "snow";
			case "snow" -> "snow_block";
			case "waterlily" -> "lily_pad";
			case "quartz_ore" -> "nether_quartz_ore";
			case "grass_path" -> "dirt_path";
			case "melon_block" -> "melon";
			default -> name;
		};
	}

	private static ListTag items(ListTag old) {
		return items(old, null);
	}

	private static ListTag items(ListTag old, CompoundTag equipment) {
		ListTag result = new ListTag();
		for (Tag tag : old) {
			if (!(tag instanceof CompoundTag stack)) continue;
			int numeric = stack.getIntOr("id", -1);
			int damage = Math.max(0, stack.getIntOr("Damage", 0));
			String name = stack.getStringOr("id", "");
			if (name.startsWith("minecraft:")) name = name.substring(10);
			numeric = switch (name) {
				case "stone" -> 1;
				case "grass" -> 2;
				case "dirt" -> 3;
				case "planks" -> 5;
				case "sapling" -> 6;
				case "sand" -> 12;
				case "log" -> 17;
				case "leaves" -> 18;
				case "sandstone" -> 24;
				case "wool" -> 35;
				case "red_flower" -> 38;
				case "stone_slab" -> 44;
				case "stained_glass" -> 95;
				case "stonebrick" -> 98;
				case "wooden_slab" -> 126;
				case "quartz_block" -> 155;
				case "stained_hardened_clay" -> 159;
				case "stained_glass_pane" -> 160;
				case "leaves2" -> 161;
				case "log2" -> 162;
				case "prismarine" -> 168;
				case "carpet" -> 171;
				case "double_plant" -> 175;
				case "concrete" -> 251;
				case "concrete_powder" -> 252;
				default -> numeric;
			};
			if (numeric >= 0 && numeric <= 255) name = blockName(numeric, damage & 15);
			else if (numeric >= 256 && numeric - 256 < ITEM.length) {
				name = itemName(ITEM[numeric - 256], damage);
			} else name = itemName(name, damage);
			int count = stack.getIntOr("Count", 0);
			if (name.isEmpty() || name.contains(":") || name.equals("air") || count < 1 || count > 99) continue;
			CompoundTag item = new CompoundTag();
			item.putString("id", "minecraft:" + name);
			item.putInt("count", count);
			if (damage > 0 && (name.endsWith("_pickaxe") || name.endsWith("_sword") || name.endsWith("_axe")
					|| name.endsWith("_hoe") || name.endsWith("_shovel") || name.endsWith("_helmet")
					|| name.endsWith("_chestplate") || name.endsWith("_leggings") || name.endsWith("_boots")
					|| name.equals("bow") || name.equals("shears") || name.equals("fishing_rod") || name.equals("flint_and_steel"))) {
				CompoundTag components = new CompoundTag();
				components.putInt("minecraft:damage", damage);
				item.put("components", components);
			}
			byte slot = stack.getByteOr("Slot", (byte)0);
			if (equipment != null && ((slot >= 100 && slot <= 103) || slot == -106)) {
				equipment.put(slot == -106 ? "offhand" : variant(slot - 100, "feet", "legs", "chest", "head"), item);
			} else {
				item.putByte("Slot", slot);
				result.add(item);
			}
		}
		return result;
	}
}
