// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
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
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
import net.minecraft.SharedConstants;
import net.minecraft.client.web.mods.ModJarInspector;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.resources.Identifier;

/** Eaglercraft archives and pre-flattening Anvil saves. No browser or filesystem dependencies. */
final class WebEpkPack {
	private static final String V1 = "EAGPKG!!";
	private static final String V2 = "EAGPKG$$";
	private static final String FOOTER = ":::YEE:>";
	static final String PROFILE_TYPE = "webcraft/profile";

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

	static byte[] pack(final String archiveName, final Map<String, byte[]> files) throws IOException {
		if (files.size() >= WebZipPack.MAX_ENTRIES) throw new IOException("Too many EPK entries");
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		DataOutputStream header = new DataOutputStream(bytes);
		header.writeBytes(V2);
		writeName(header, "ver2.0");
		String filename = archiveName.replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|]", "_").trim();
		if (filename.isEmpty() || filename.equals(".") || filename.equals("..")
				|| filename.getBytes(StandardCharsets.UTF_8).length > 255) {
			filename = "webcraft-profile.epk";
		}
		writeName(header, filename);
		byte[] comment = "webcraft-profile".getBytes(StandardCharsets.UTF_8);
		header.writeShort(comment.length);
		header.write(comment);
		header.writeLong(System.currentTimeMillis());
		header.writeInt(files.size() + 1);
		header.writeByte('Z');
		try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(bytes))) {
			out.writeBytes("HEAD");
			writeName(out, "file-type");
			byte[] type = PROFILE_TYPE.getBytes(StandardCharsets.UTF_8);
			out.writeInt(type.length);
			out.write(type);
			out.writeByte('>');
			for (Map.Entry<String, byte[]> entry : files.entrySet()) {
				String path = WebZipPack.worldPath(entry.getKey());
				if (path.endsWith("/") || !path.equals(entry.getKey())) throw new IOException("Invalid EPK file path");
				byte[] data = entry.getValue();
				if (data.length > Integer.MAX_VALUE - 5) throw new IOException("EPK file too large");
				CRC32 crc = new CRC32();
				crc.update(data, 0, data.length);
				out.writeBytes("FILE");
				writeName(out, path);
				out.writeInt(data.length + 5);
				out.writeInt((int) crc.getValue());
				out.write(data);
				out.writeBytes(":>");
			}
			out.writeBytes("END$");
		}
		header.writeBytes(FOOTER);
		return bytes.toByteArray();
	}

	private static void writeName(DataOutputStream out, String name) throws IOException {
		byte[] encoded = name.getBytes(StandardCharsets.UTF_8);
		if (encoded.length > 255) throw new IOException("EPK path exceeds 255 bytes");
		out.writeByte(encoded.length);
		out.write(encoded);
	}

	// Charge every record, including HEAD, before allocating or skipping its payload.
	private static final class EpkBudget {
		private final WebZipPack.Budget worldBudget;
		private long remaining;
		private final int maxEntryBytes;
		private int count;

		EpkBudget(long maxTotalBytes, int maxEntryBytes) {
			this.worldBudget = maxTotalBytes == WebZipPack.MAX_TOTAL_BYTES && maxEntryBytes == WebZipPack.MAX_ENTRY_BYTES
				? new WebZipPack.Budget() : null;
			this.remaining = maxTotalBytes;
			this.maxEntryBytes = maxEntryBytes;
		}

		int reserve(int size) throws IOException {
			if (worldBudget != null) return worldBudget.reserve(size);
			if (++count > WebZipPack.MAX_ENTRIES || size < 0 || size > maxEntryBytes || size > remaining) {
				throw new IOException("EPK archive exceeds size or entry limits");
			}
			remaining -= size;
			return size;
		}
	}

	static Map<String, byte[]> unpack(final byte[] archive) throws IOException {
		return unpack(archive, WebZipPack.MAX_TOTAL_BYTES, WebZipPack.MAX_ENTRY_BYTES);
	}

	static Map<String, byte[]> unpack(final byte[] archive, final long maxTotalBytes, final int maxEntryBytes) throws IOException {
		if (at(archive, 0, V1)) return unpackOld(archive, new EpkBudget(maxTotalBytes, maxEntryBytes));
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
		// Only the wide format requires a footer. Its compression byte offset
		// can point anywhere in a compact archive's payload.
		if (footer) {
			try {
				return unpackRecords(archive, wide, end, false, true, new EpkBudget(maxTotalBytes, maxEntryBytes));
			} catch (IOException wideError) {
				try {
					return unpackRecords(archive, narrow, end, true, true, new EpkBudget(maxTotalBytes, maxEntryBytes));
				} catch (IOException invalidCompact) {
					throw wideError;
				}
			}
		}
		return unpackRecords(archive, narrow, end, true, false, new EpkBudget(maxTotalBytes, maxEntryBytes));
	}

	private static Map<String, byte[]> unpackRecords(byte[] archive, int countAt, int end,
			boolean compact, boolean footer, EpkBudget budget) throws IOException {
		if (countAt > end - 5) throw new IOException("Truncated EPK header");
		DataInputStream header = new DataInputStream(new ByteArrayInputStream(archive, countAt, end - countAt));
		int count = header.readInt(); // includes HEAD objects
		if (count < 0 || count > WebZipPack.MAX_ENTRIES) throw new IOException("Invalid EPK entry count");
		InputStream stream = switch (header.readUnsignedByte()) {
			case 'G' -> new GZIPInputStream(header);
			case 'Z' -> new InflaterInputStream(header);
			case '0' -> header;
			default -> throw new IOException("Unsupported EPK compression");
		};
		Map<String, byte[]> files = new LinkedHashMap<>();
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

	private static Map<String, byte[]> unpackOld(byte[] archive, EpkBudget budget) throws IOException {
		DataInputStream header = new DataInputStream(new ByteArrayInputStream(archive, 8, archive.length - 8));
		boolean gzip = archive.length >= 10 && (archive[8] & 255) == 31 && (archive[9] & 255) == 139;
		// Original EAGPKG!! has a modified UTF comment, zlib, UTF tags and a SHA-1 per file.
		if (!gzip) header.readUTF();
		Map<String, byte[]> files = new LinkedHashMap<>();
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
					} else if (looseChunk(path.substring(path.lastIndexOf('/') + 1), bytes)) {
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

	private static boolean looseChunk(String name, byte[] data) {
		if (name.matches("c\\.-?[0-9a-zA-Z]{1,7}\\.-?[0-9a-zA-Z]{1,7}\\.dat")) return true;
		if (name.endsWith(".dat")) return name.substring(0, name.length() - 4).matches("[0-9a-zA-Z]{1,12}");
		// Some exporters omit the extension. Require gzip or zlib as well so a README isn't a chunk.
		return name.matches("[0-9a-zA-Z]{1,12}") && data.length >= 2
			&& ((data[0] == 31 && (data[1] & 255) == 139) || (data[0] & 15) == 8 && ((data[0] & 255) * 256 + (data[1] & 255)) % 31 == 0);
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
			String directory = "dimensions/minecraft/" + DIMENSIONS[dimension] + "/";
			CompoundTag modern = new CompoundTag();
			modern.putInt("DataVersion", VERSION);
			modern.putInt("xPos", x);
			modern.putInt("zPos", z);
			modern.putInt("yPos", dimension == 0 ? -4 : 0);
			modern.putLong("LastUpdate", level.getLongOr("LastUpdate", 0));
			modern.putLong("InhabitedTime", level.getLongOr("InhabitedTime", 0));
			modern.putString("status", "minecraft:full");
			modern.putBoolean("isLightOn", false);
			Map<Integer, CompoundTag> tileStates = new HashMap<>();
			modern.put("block_entities", blockEntities(level.getListOrEmpty("TileEntities"), x, z, tileStates));
			modern.put("sections", convertSections(sections, level.getByteArray("Biomes").orElse(null), dimension, tileStates));
			modern.put("block_ticks", new ListTag());
			modern.put("fluid_ticks", new ListTag());
			modern.put("structures", new CompoundTag());
			writeChunk(directory + "region", x, z, modern);
			ListTag entities = entities(level.getListOrEmpty("Entities"));
			if (!entities.isEmpty()) {
				CompoundTag entityChunk = new CompoundTag();
				entityChunk.putInt("DataVersion", VERSION);
				entityChunk.putIntArray("Position", new int[]{x, z});
				entityChunk.put("Entities", entities);
				writeChunk(directory + "entities", x, z, entityChunk);
			}
		}

		void writeChunk(String directory, int x, int z, CompoundTag modern) throws IOException {
			String path = directory + "/r." + (x >> 5) + "." + (z >> 5) + ".mca";
			Region region = regions.get(path);
			if (region == null) {
				regionBytes += 8192;
				region = new Region();
				regions.put(path, region);
			}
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
			version.putString("Name", SharedConstants.getCurrentVersion().name());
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
				int[] id = uuidParts(hi, lo);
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
				if (d == 0 && "flat".equalsIgnoreCase(data.getStringOr("generatorName", ""))) {
					generator.putString("type", "minecraft:flat");
					generator.put("settings", flatSettings(data.getStringOr("generatorOptions", "")));
				} else {
					generator.putString("type", "minecraft:noise");
					generator.putString("settings", preset);
					CompoundTag biomes = new CompoundTag();
					biomes.putString("type", d == 2 ? id : "minecraft:multi_noise");
					if (d != 2) biomes.putString("preset", preset);
					generator.put("biome_source", biomes);
				}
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

	private static CompoundTag flatSettings(String options) {
		CompoundTag settings = new CompoundTag();
		String[] parts = options.split(";", 4);
		ListTag layers = new ListTag();
		int biomeId = 1;
		try {
			if (parts.length >= 2 && ("2".equals(parts[0]) || "3".equals(parts[0]))) {
				boolean numeric = "2".equals(parts[0]);
				int height = 0;
				for (String layer : parts[1].split(",", -1)) {
					int sep = layer.indexOf(numeric ? 'x' : '*');
					int count = sep < 0 ? 1 : Integer.parseInt(layer.substring(0, sep));
					String block = vanillaName(layer.substring(sep + 1));
					int colon = block.indexOf(':');
					int meta = colon < 0 ? 0 : Integer.parseInt(block.substring(colon + 1));
					if (colon >= 0) block = block.substring(0, colon);
					int id = numeric ? Integer.parseInt(block) : legacyBlockId(block);
					if (count < 1 || count > 256 - height || meta < 0 || meta > 15
							|| (numeric && (id < 0 || id > 255))) throw new NumberFormatException();
					if (id >= 0) block = blockName(id, meta);
					Identifier key = Identifier.tryParse("minecraft:" + block);
					if (key == null || BuiltInRegistries.BLOCK.getOptional(key).isEmpty()) throw new NumberFormatException();
					layers.add(flatLayer(block, count));
					height += count;
				}
				if (parts.length > 2 && !parts[2].isEmpty()) biomeId = Integer.parseInt(parts[2]);
			}
		} catch (NumberFormatException invalidPreset) {
			layers.clear();
		}
		if (layers.isEmpty()) {
			layers.add(flatLayer("bedrock", 1));
			layers.add(flatLayer("dirt", 2));
			layers.add(flatLayer("grass_block", 1));
		}
		// FlatLevelSource starts at the dimension minimum. Match WorldGenSettingsHeightAndBiomeFix
		// so the legacy bottom layer remains at Y=0 beside the imported chunks.
		layers.add(0, flatLayer("air", 64));
		settings.put("layers", layers);
		settings.putString("biome", "minecraft:" + biome(biomeId));
		return settings;
	}

	private static CompoundTag flatLayer(String block, int height) {
		CompoundTag layer = new CompoundTag();
		layer.putString("block", "minecraft:" + block);
		layer.putInt("height", height);
		return layer;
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

	private static ListTag convertSections(ListTag old, byte[] biomes, int dimension,
			Map<Integer, CompoundTag> tileStates) throws IOException {
		if (biomes != null && biomes.length != 256) throw new IOException("Invalid legacy biome array");
		// Index by Y so doors and double plants can read their other half across a section boundary.
		int[][] blocks = new int[16][];
		int logs = 0, leaves = 0;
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
				if (id == 17 || id == 162) logs++;
				if (id == 18 || id == 161) leaves++;
				blocks[y][i] = id > 255 ? 16 : (id << 4) | nibble(data, i);
			}
		}
		byte[] distances = leaves == 0 || logs == 0 ? null : leafDistances(blocks, logs + leaves);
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
			section.put("block_states", y < 0 || y >= 16 || blocks[y] == null ? air : blockPalette(blocks, y, distances, tileStates));
			sections.add(section);
		}
		return sections;
	}

	private static int nibble(byte[] data, int index) {
		return data == null ? 0 : (data[index >> 1] >> (4 * (index & 1))) & 15;
	}

	private static final int[] NEIGHBORS = {-1, 1, -16, 16, -256, 256};

	// Multi-source BFS in YZX order. Only unvisited leaves have distance 7.
	private static byte[] leafDistances(int[][] blocks, int capacity) {
		byte[] distances = new byte[65536];
		int[] queue = new int[capacity];
		int tail = 0;
		for (int y = 0; y < blocks.length; y++) {
			if (blocks[y] == null) continue;
			for (int i = 0; i < 4096; i++) {
				int id = blocks[y][i] >> 4, pos = (y << 12) | i;
				if (id == 17 || id == 162) queue[tail++] = pos;
				if (id == 18 || id == 161) distances[pos] = 7;
			}
		}
		for (int head = 0; head < tail; head++) {
			int pos = queue[head], next = distances[pos] + 1;
			for (int step : NEIGHBORS) {
				if ((step == -1 && (pos & 15) == 0) || (step == 1 && (pos & 15) == 15)
						|| (step == -16 && (pos & 240) == 0) || (step == 16 && (pos & 240) == 240)) continue;
				int neighbor = pos + step;
				if (neighbor < 0 || neighbor >= distances.length || distances[neighbor] != 7) continue;
				distances[neighbor] = (byte)next;
				if (next < 6) queue[tail++] = neighbor;
			}
		}
		return distances;
	}

	private static CompoundTag blockPalette(int[][] blocks, int y, byte[] distances, Map<Integer, CompoundTag> tileStates) {
		int[] indices = new int[4096];
		int[] cached = new int[4096 + 2 * 16 * 8];
		ListTag palette = new ListTag();
		Map<CompoundTag, Integer> ids = new HashMap<>();
		for (int i = 0; i < 4096; i++) {
			int code = blocks[y][i], block = code >> 4, meta = code & 15;
			int pos = (y << 12) | i;
			boolean leaf = block == 18 || block == 161;
			int distance = leaf && distances != null ? distances[pos] : 0;
			int key = leaf ? 4096 + (block == 161 ? 128 : 0) + meta * 8 + distance : code;
			boolean tile = block == 26 || block == 144 || block == 176 || block == 177 || block == 84;
			if (cached[key] != 0) {
				indices[i] = cached[key] - 1;
				continue;
			}
			boolean paired = block == 64 || block == 71 || block == 175 || (block >= 193 && block <= 197);
			int other = distance;
			if (paired) {
				int adjacent = (y << 12) + i + ((meta & 8) == 0 ? 256 : -256);
				if (adjacent >= 0 && adjacent < 65536 && blocks[adjacent >> 12] != null) {
					int value = blocks[adjacent >> 12][adjacent & 4095];
					if (value >> 4 == block) other = value & 15;
				}
			}
			CompoundTag entry = state(block, meta, other);
			if (tile) applyTileState(entry, block, meta, tileStates.get(pos));
			Integer index = ids.get(entry);
			if (index == null) {
				index = palette.size();
				ids.put(entry, index);
				palette.add(entry);
			}
			indices[i] = index;
			if (!paired && !tile) cached[key] = index + 1;
		}
		return packed(palette, indices, 4);
	}

	private static CompoundTag biomePalette(byte[] biomes, int dimension) {
		// 26.4 stores biomes per block. Repeat each legacy X/Z column through the section.
		int[] indices = new int[4096];
		ListTag palette = new ListTag();
		for (int i = 0; i < 256; i++) {
			int id = biomes == null ? 1 : biomes[i] & 255;
			String name = dimension == 1 ? "nether_wastes" : dimension == 2 ? "the_end" : biome(id);
			StringTag tag = StringTag.valueOf("minecraft:" + name);
			int index = palette.indexOf(tag);
			if (index < 0) {
				index = palette.size();
				palette.add(tag);
			}
			for (int j = i; j < indices.length; j += 256) indices[j] = index;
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
			case 18, 161 -> {
				p.putString("persistent", Boolean.toString((m & 4) != 0));
				p.putString("distance", "" + (other >= 1 && other <= 6 ? other : 7));
			}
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

	private static ListTag blockEntities(ListTag old, int x, int z, Map<Integer, CompoundTag> tileStates) {
		ListTag result = new ListTag();
		for (Tag tag : old) {
			if (!(tag instanceof CompoundTag tile)) continue;
			int bx = tile.getIntOr("x", 0), by = tile.getIntOr("y", -1), bz = tile.getIntOr("z", 0);
			if ((bx >> 4) != x || (bz >> 4) != z || by < 0 || by > 255) continue;
			String id = switch (vanillaName(tile.getStringOr("id", "")).toLowerCase(Locale.ROOT)) {
				case "chest" -> "chest";
				case "trapped_chest" -> "trapped_chest";
				case "furnace" -> "furnace";
				case "hopper" -> "hopper";
				case "dropper" -> "dropper";
				case "trap", "dispenser" -> "dispenser";
				case "cauldron", "brewingstand", "brewing_stand" -> "brewing_stand";
				case "shulkerbox", "shulker_box" -> "shulker_box";
				case "sign" -> "sign";
				case "control", "commandblock", "command_block" -> "command_block";
				case "mobspawner", "mob_spawner" -> "mob_spawner";
				case "beacon" -> "beacon";
				case "enchanttable", "enchanting_table" -> "enchanting_table";
				case "recordplayer", "jukebox" -> "jukebox";
				case "banner" -> "banner";
				case "bed" -> "bed";
				case "skull" -> "skull";
				default -> null;
			};
			if (id == null) continue;
			if (id.equals("bed") || id.equals("banner") || id.equals("skull") || id.equals("jukebox")) {
				tileStates.put((by << 8) | ((bz & 15) << 4) | (bx & 15), tile);
				// 26.3 stores the bed color entirely in the block, with no bed block entity.
				if (id.equals("bed")) continue;
			}
			CompoundTag entity = new CompoundTag();
			entity.putString("id", "minecraft:" + id);
			entity.putInt("x", bx);
			entity.putInt("y", by);
			entity.putInt("z", bz);
			if (tile.contains("Items")) entity.put("Items", items(tile.getListOrEmpty("Items")));
			if (tile.contains("CustomName")) entity.put(id.equals("skull") ? "custom_name" : "CustomName",
				legacyText(tile.getStringOr("CustomName", "")));
			switch (id) {
				case "sign" -> {
					CompoundTag front = new CompoundTag();
					ListTag messages = new ListTag();
					for (int line = 1; line <= 4; line++) messages.add(legacyText(tile.getStringOr("Text" + line, "")));
					front.put("messages", messages);
					entity.put("front_text", front);
				}
				case "command_block" -> copyFields(tile, entity, "Command", "SuccessCount", "TrackOutput",
					"powered", "conditionMet", "auto", "UpdateLastExecution", "LastExecution");
				case "mob_spawner" -> spawner(tile, entity);
				case "beacon" -> {
					copyFields(tile, entity, "Levels");
					beaconEffect(entity, "primary_effect", tile.getIntOr("Primary", 0));
					beaconEffect(entity, "secondary_effect", tile.getIntOr("Secondary", 0));
				}
				case "brewing_stand" -> copyFields(tile, entity, "BrewTime", "Fuel");
				case "furnace" -> {
					entity.putInt("lit_time_remaining", tile.getIntOr("BurnTime", 0));
					entity.putInt("cooking_time_spent", tile.getIntOr("CookTime", 0));
					entity.putInt("cooking_total_time", tile.getIntOr("CookTimeTotal", 200));
				}
				case "hopper" -> copyFields(tile, entity, "TransferCooldown");
				case "jukebox" -> {
					CompoundTag record = tile.getCompoundOrEmpty("RecordItem");
					if (record.isEmpty() && tile.getIntOr("Record", 0) > 0) {
						record.putInt("id", tile.getIntOr("Record", 0));
						record.putInt("Count", 1);
					}
					CompoundTag disc = item(record);
					if (disc != null) entity.put("RecordItem", disc);
				}
				case "banner" -> entity.put("patterns", bannerPatterns(tile.getListOrEmpty("Patterns")));
				case "skull" -> skullProfile(tile, entity);
			}
			result.add(entity);
		}
		return result;
	}

	private static void applyTileState(CompoundTag state, int block, int meta, CompoundTag tile) {
		if (tile == null) return;
		if (block == 26) {
			int color = tile.getIntOr("color", tile.getIntOr("Color", 14));
			state.putString("id", "minecraft:" + COLOR[color & 15] + "_bed");
		} else if (block == 176 || block == 177) {
			String color = COLOR[15 - (tile.getIntOr("Base", 15) & 15)];
			state.putString("id", "minecraft:" + color + (block == 176 ? "_banner" : "_wall_banner"));
		} else if (block == 144) {
			int type = tile.getIntOr("SkullType", 0) & 7;
			String skull = variant(type, "skeleton", "wither_skeleton", "zombie", "player", "creeper", "dragon");
			boolean wall = meta >= 2 && meta <= 5;
			state.putString("id", "minecraft:" + skull + (wall ? "_wall" : "") + (type < 2 ? "_skull" : "_head"));
			CompoundTag properties = new CompoundTag();
			if (wall) properties.putString("facing", FACING[meta]);
			else properties.putString("rotation", "" + (tile.getIntOr("Rot", 0) & 15));
			state.put("properties", properties);
		} else if (block == 84 && (tile.contains("RecordItem") || tile.getIntOr("Record", 0) > 0)) {
			CompoundTag properties = new CompoundTag();
			properties.putString("has_record", "true");
			state.put("properties", properties);
		}
	}

	private static void copyFields(CompoundTag from, CompoundTag to, String... keys) {
		for (String key : keys) {
			Tag value = from.get(key);
			if (value != null) to.put(key, value);
		}
	}

	private static void beaconEffect(CompoundTag entity, String key, int effect) {
		String name = switch (effect) {
			case 1 -> "speed";
			case 3 -> "haste";
			case 5 -> "strength";
			case 8 -> "jump_boost";
			case 10 -> "regeneration";
			case 11 -> "resistance";
			default -> null;
		};
		if (name != null) entity.putString(key, "minecraft:" + name);
	}

	private static void spawner(CompoundTag tile, CompoundTag out) {
		copyFields(tile, out, "Delay", "MinSpawnDelay", "MaxSpawnDelay", "SpawnCount", "MaxNearbyEntities",
			"RequiredPlayerRange", "SpawnRange");
		CompoundTag data = spawnData(tile.getCompoundOrEmpty("SpawnData"), tile.getStringOr("EntityId", "Pig"));
		if (data != null) out.put("SpawnData", data);
		ListTag potentials = new ListTag();
		for (Tag tag : tile.getListOrEmpty("SpawnPotentials")) {
			if (!(tag instanceof CompoundTag potential)) continue;
			CompoundTag properties = potential.getCompoundOrEmpty(potential.contains("Entity") ? "Entity" : "Properties");
			CompoundTag spawn = spawnData(properties, potential.getStringOr("Type", ""));
			if (spawn == null) continue;
			CompoundTag weighted = new CompoundTag();
			weighted.putInt("weight", Math.max(1, potential.getIntOr("Weight", 1)));
			weighted.put("data", spawn);
			potentials.add(weighted);
		}
		if (!potentials.isEmpty()) out.put("SpawnPotentials", potentials);
	}

	private static CompoundTag spawnData(CompoundTag source, String fallback) {
		CompoundTag mob = entity(source, source.getStringOr("id", fallback));
		if (mob == null) return null;
		CompoundTag data = new CompoundTag();
		data.put("entity", mob);
		return data;
	}

	private static final String[] PATTERN_CODES = {"b", "bl", "br", "tl", "tr", "bs", "ts", "ls", "rs", "cs", "ms",
		"drs", "dls", "ss", "cr", "sc", "bt", "tt", "bts", "tts", "ld", "rd", "lud", "rud", "mc", "mr", "vh",
		"hh", "vhr", "hhb", "bo", "cbo", "gra", "gru", "bri", "glb", "cre", "sku", "flo", "moj"};
	private static final String[] PATTERNS = {"base", "square_bottom_left", "square_bottom_right", "square_top_left",
		"square_top_right", "stripe_bottom", "stripe_top", "stripe_left", "stripe_right", "stripe_center", "stripe_middle",
		"stripe_downright", "stripe_downleft", "small_stripes", "cross", "straight_cross", "triangle_bottom", "triangle_top",
		"triangles_bottom", "triangles_top", "diagonal_left", "diagonal_up_right", "diagonal_up_left", "diagonal_right",
		"circle", "rhombus", "half_vertical", "half_horizontal", "half_vertical_right", "half_horizontal_bottom", "border",
		"curly_border", "gradient", "gradient_up", "bricks", "globe", "creeper", "skull", "flower", "mojang"};

	private static ListTag bannerPatterns(ListTag patterns) {
		ListTag result = new ListTag();
		for (Tag tag : patterns) {
			if (!(tag instanceof CompoundTag pattern)) continue;
			String code = pattern.getStringOr("Pattern", "");
			for (int i = 0; i < PATTERN_CODES.length; i++) {
				if (!PATTERN_CODES[i].equals(code)) continue;
				CompoundTag layer = new CompoundTag();
				layer.putString("pattern", "minecraft:" + PATTERNS[i]);
				layer.putString("color", COLOR[15 - (pattern.getIntOr("Color", 0) & 15)]);
				result.add(layer);
				break;
			}
		}
		return result;
	}

	private static void skullProfile(CompoundTag tile, CompoundTag entity) {
		CompoundTag owner = tile.getCompoundOrEmpty(tile.contains("Owner") ? "Owner" : "SkullOwner");
		String name = owner.getStringOr("Name", tile.getStringOr("SkullOwner", tile.getStringOr("ExtraType", "")));
		CompoundTag profile = new CompoundTag();
		if (!name.isEmpty() && name.length() <= 16) profile.putString("name", name);
		putUuid(profile, "id", owner.getStringOr("Id", ""));
		ListTag textures = new ListTag();
		for (Tag tag : owner.getCompoundOrEmpty("Properties").getListOrEmpty("textures")) {
			if (!(tag instanceof CompoundTag texture) || !texture.contains("Value")) continue;
			CompoundTag property = new CompoundTag();
			property.putString("name", "textures");
			property.putString("value", texture.getStringOr("Value", ""));
			if (texture.contains("Signature")) property.putString("signature", texture.getStringOr("Signature", ""));
			textures.add(property);
		}
		if (!textures.isEmpty()) profile.put("properties", textures);
		if (!profile.isEmpty()) entity.put("profile", profile);
	}

	private static ListTag entities(ListTag old) {
		ListTag result = new ListTag();
		for (Tag tag : old) {
			if (!(tag instanceof CompoundTag source)) continue;
			CompoundTag converted = entity(source, source.getStringOr("id", ""));
			if (converted == null) continue;
			// Before Passengers, each rider stored its vehicle instead.
			while (source.get("Riding") instanceof CompoundTag mount) {
				CompoundTag vehicle = entity(mount, mount.getStringOr("id", ""));
				if (vehicle == null) break;
				ListTag riders = vehicle.getListOrEmpty("Passengers");
				riders.add(converted);
				vehicle.put("Passengers", riders);
				converted = vehicle;
				source = mount;
			}
			result.add(converted);
		}
		return result;
	}

	private static String entityName(String raw, CompoundTag source) {
		String name = vanillaName(raw).toLowerCase(Locale.ROOT);
		return switch (name) {
			case "pigzombie", "zombie_pigman" -> "zombified_piglin";
			case "mushroomcow" -> "mooshroom";
			case "villagergolem", "villager_golem" -> "iron_golem";
			case "snowman" -> "snow_golem";
			case "lavaslime" -> "magma_cube";
			case "cavespider" -> "cave_spider";
			case "polarbear" -> "polar_bear";
			case "witherboss" -> "wither";
			case "enderdragon" -> "ender_dragon";
			case "evocation_illager" -> "evoker";
			case "vindication_illager" -> "vindicator";
			case "ozelot", "ocelot" -> source.getIntOr("CatType", 0) > 0 ? "cat" : "ocelot";
			case "entityhorse" -> variant(source.getIntOr("Type", 0) & 7, "horse", "donkey", "mule", "zombie_horse", "skeleton_horse");
			case "skeleton" -> variant(source.getIntOr("SkeletonType", 0) & 3, "skeleton", "wither_skeleton", "stray");
			case "zombie" -> source.getBooleanOr("IsVillager", false) ? "zombie_villager" : "zombie";
			case "armorstand" -> "armor_stand";
			case "itemframe" -> "item_frame";
			case "xporb" -> "experience_orb";
			case "boat" -> {
				String wood = source.getStringOr("Type", "oak");
				String boat = "oak_boat";
				for (String type : WOOD) if (type.equals(wood)) boat = wood + "_boat";
				yield boat;
			}
			case "minecart" -> variant(source.getIntOr("Type", 0) & 7, "minecart", "chest_minecart", "furnace_minecart",
				"tnt_minecart", "spawner_minecart", "hopper_minecart", "command_block_minecart");
			case "minecartrideable" -> "minecart";
			case "minecartchest" -> "chest_minecart";
			case "minecartfurnace" -> "furnace_minecart";
			case "minecarttnt" -> "tnt_minecart";
			case "minecartspawner" -> "spawner_minecart";
			case "minecarthopper" -> "hopper_minecart";
			case "minecartcommandblock" -> "command_block_minecart";
			default -> name;
		};
	}

	private static CompoundTag entity(CompoundTag source, String rawId) {
		String name = entityName(rawId, source);
		Identifier key = Identifier.tryParse("minecraft:" + name);
		if (key == null || name.equals("player") || BuiltInRegistries.ENTITY_TYPE.getOptional(key).isEmpty()) return null;
		CompoundTag out = new CompoundTag();
		out.putString("id", key.toString());
		copyFields(source, out, "Pos", "Motion", "Rotation", "Fire", "Air", "OnGround", "Invulnerable", "PortalCooldown",
			"CustomNameVisible", "Silent", "NoGravity", "Glowing", "Tags", "Health", "HurtTime", "DeathTime",
			"AbsorptionAmount", "CanPickUpLoot", "PersistenceRequired", "NoAI", "LeftHanded", "Age", "ForcedAge",
			"InLove", "IsBaby", "Size", "Color", "Sheared", "CollarColor", "Sitting", "Tame", "Temper", "Bred",
			"Variant", "ChestedHorse", "RabbitType", "EggLayTime", "powered", "Fuse", "ExplosionRadius", "ignited",
			"Invisible", "Small", "ShowArms", "DisabledSlots", "NoBasePlate", "Marker", "Pose", "PickupDelay",
			"ItemRotation", "ItemDropChance", "Fixed", "Command", "SuccessCount", "Fuel", "PushX", "PushZ", "Enabled");
		if (source.contains("FallDistance")) out.putFloat("fall_distance", source.getFloatOr("FallDistance", 0));
		if (source.contains("HealF")) out.putFloat("Health", source.getFloatOr("HealF", 20));
		if (source.contains("CustomName")) out.put("CustomName", legacyText(source.getStringOr("CustomName", "")));
		if (source.contains("UUIDMost") && source.contains("UUIDLeast")) {
			out.putIntArray("UUID", uuidParts(source.getLongOr("UUIDMost", 0), source.getLongOr("UUIDLeast", 0)));
		} else {
			putUuid(out, "UUID", source.getStringOr("UUID", ""));
		}
		String owner = source.getStringOr("OwnerUUID", source.getStringOr("Owner", ""));
		if (!owner.isEmpty() && !putUuid(out, "Owner", owner)) {
			// EntityReference.readWithOldOwnerConversion also accepts pre-UUID player names.
			out.putString("Owner", owner);
		}
		if (source.contains("Passengers")) out.put("Passengers", entities(source.getListOrEmpty("Passengers")));
		if (source.contains("Items")) out.put("Items", items(source.getListOrEmpty("Items")));
		if (source.contains("Inventory")) out.put("Inventory", items(source.getListOrEmpty("Inventory")));
		if (source.contains("Item")) putItem(out, "Item", source.getCompoundOrEmpty("Item"));
		CompoundTag equipment = new CompoundTag();
		equip(equipment, source.getListOrEmpty("Equipment"), "mainhand", "feet", "legs", "chest", "head");
		equip(equipment, source.getListOrEmpty("HandItems"), "mainhand", "offhand");
		equip(equipment, source.getListOrEmpty("ArmorItems"), "feet", "legs", "chest", "head");
		if (source.contains("ArmorItem")) putItem(equipment, "body", source.getCompoundOrEmpty("ArmorItem"));
		if (source.contains("SaddleItem")) putItem(equipment, "saddle", source.getCompoundOrEmpty("SaddleItem"));
		if (source.getBooleanOr("Saddle", false) && !equipment.contains("saddle")) {
			CompoundTag saddle = new CompoundTag();
			saddle.putString("id", "minecraft:saddle");
			equipment.put("saddle", saddle);
		}
		if (!equipment.isEmpty()) out.put("equipment", equipment);
		switch (name) {
			case "villager", "zombie_villager" -> villager(source, out);
			case "cat" -> out.putString("variant", "minecraft:" + variant(source.getIntOr("CatType", 0) & 3,
				"tabby", "black", "red", "siamese"));
			case "item_frame", "painting" -> hanging(source, out, name.equals("painting"));
			case "spawner_minecart" -> spawner(source, out);
		}
		return out;
	}

	private static int[] uuidParts(long hi, long lo) {
		return new int[]{(int)(hi >>> 32), (int)hi, (int)(lo >>> 32), (int)lo};
	}

	private static boolean putUuid(CompoundTag out, String key, String text) {
		if (text.isEmpty()) return false;
		try {
			UUID uuid = UUID.fromString(text);
			out.putIntArray(key, uuidParts(uuid.getMostSignificantBits(), uuid.getLeastSignificantBits()));
			return true;
		} catch (IllegalArgumentException invalidId) {
			return false;
		}
	}

	private static void putItem(CompoundTag out, String key, CompoundTag stack) {
		CompoundTag converted = item(stack);
		if (converted != null) out.put(key, converted);
	}

	private static void equip(CompoundTag out, ListTag items, String... slots) {
		for (int i = 0; i < slots.length && i < items.size(); i++) {
			if (items.get(i) instanceof CompoundTag stack) putItem(out, slots[i], stack);
		}
	}

	private static void hanging(CompoundTag source, CompoundTag out, boolean painting) {
		int facing = source.getIntOr("Facing", source.getIntOr("Direction", source.getIntOr("Dir", 0))) & 3;
		Direction direction = Direction.from2DDataValue(facing);
		int x = source.getIntOr("TileX", 0), z = source.getIntOr("TileZ", 0);
		if (!source.contains("Facing") && source.contains("Direction")) {
			// Older hanging entities stored the supporting block's coordinates.
			x += direction.getStepX();
			z += direction.getStepZ();
		}
		out.putIntArray("block_pos", new int[]{x, source.getIntOr("TileY", 0), z});
		if (painting) {
			String motive = vanillaName(source.getStringOr("Motive", "Kebab")).toLowerCase(Locale.ROOT);
			out.putString("variant", "minecraft:" + switch (motive) {
				case "skullandroses" -> "skull_and_roses";
				case "burningskull" -> "burning_skull";
				case "donkeykong" -> "donkey_kong";
				default -> motive;
			});
			out.putByte("facing", (byte)facing);
		} else {
			out.putByte("Facing", (byte)direction.get3DDataValue());
		}
	}

	private static void villager(CompoundTag source, CompoundTag out) {
		int career = source.getIntOr("Career", 0);
		String profession = switch (source.getIntOr("Profession", -1)) {
			case 0 -> switch (career) {
				case 2 -> "fisherman";
				case 3 -> "shepherd";
				case 4 -> "fletcher";
				default -> "farmer";
			};
			case 1 -> career == 2 ? "cartographer" : "librarian";
			case 2 -> "cleric";
			case 3 -> career == 2 ? "weaponsmith" : career == 3 ? "toolsmith" : "armorer";
			case 4 -> career == 2 ? "leatherworker" : "butcher";
			case 5 -> "nitwit";
			default -> "none";
		};
		CompoundTag data = new CompoundTag();
		data.putString("type", "minecraft:plains");
		data.putString("profession", "minecraft:" + profession);
		data.putInt("level", Math.max(1, Math.min(5, source.getIntOr("CareerLevel", 1))));
		out.put("VillagerData", data);
		out.putBoolean("VillagerDataFinalized", true);
		copyFields(source, out, "Xp", "FoodLevel");
		ListTag recipes = new ListTag();
		for (Tag tag : source.getCompoundOrEmpty("Offers").getListOrEmpty("Recipes")) {
			if (!(tag instanceof CompoundTag trade)) continue;
			CompoundTag recipe = new CompoundTag();
			putItem(recipe, "buy", trade.getCompoundOrEmpty("buy"));
			putItem(recipe, "sell", trade.getCompoundOrEmpty("sell"));
			putItem(recipe, "buyB", trade.getCompoundOrEmpty("buyB"));
			if (!recipe.contains("buy") || !recipe.contains("sell")) continue;
			copyFields(trade, recipe, "uses", "maxUses", "rewardExp");
			recipes.add(recipe);
		}
		if (!recipes.isEmpty()) {
			CompoundTag offers = new CompoundTag();
			offers.put("Recipes", recipes);
			out.put("Offers", offers);
		}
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
			case "silver_shulker_box" -> "light_gray_shulker_box";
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
			default -> name.startsWith("record_") ? "music_disc_" + name.substring(7) : name;
		};
	}

	private static String vanillaName(String name) {
		return name.startsWith("minecraft:") ? name.substring(10) : name;
	}

	private static int legacyBlockId(String name) {
		return switch (name) {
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
			default -> -1;
		};
	}

	private static ListTag items(ListTag old) {
		return items(old, null);
	}

	private static ListTag items(ListTag old, CompoundTag equipment) {
		ListTag result = new ListTag();
		for (Tag tag : old) {
			if (!(tag instanceof CompoundTag stack)) continue;
			CompoundTag item = item(stack);
			if (item == null) continue;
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

	// Slot belongs to the enclosing inventory. ItemStack.CODEC itself only takes id, count and components.
	private static CompoundTag item(CompoundTag stack) {
		int count = stack.getIntOr("Count", 0);
		if (count < 1 || count > 99) return null;
		int damage = Math.max(0, stack.getIntOr("Damage", 0));
		String name = vanillaName(stack.getStringOr("id", ""));
		int numeric = stack.getIntOr("id", legacyBlockId(name));
		if (numeric >= 0 && numeric <= 255) name = blockName(numeric, damage & 15);
		else if (numeric >= 256 && numeric - 256 < ITEM.length) name = itemName(ITEM[numeric - 256], damage);
		else if (numeric >= 2256 && numeric <= 2267) name = "music_disc_" + variant(numeric - 2256,
			"13", "cat", "blocks", "chirp", "far", "mall", "mellohi", "stal", "strad", "ward", "11", "wait");
		else name = itemName(name, damage);
		Identifier key = Identifier.tryParse("minecraft:" + name);
		if (key == null || name.equals("air") || BuiltInRegistries.ITEM.getOptional(key).isEmpty()) return null;

		CompoundTag item = new CompoundTag();
		item.putString("id", key.toString());
		item.putInt("count", count);
		if (damage == 0 && !stack.contains("tag")) return item;
		CompoundTag components = new CompoundTag();
		CompoundTag tag = stack.getCompoundOrEmpty("tag");
		// The top-level Damage also selected block and item variants before flattening.
		if (tag.contains("Damage")) damage = tag.getIntOr("Damage", 0);
		else if (!(name.endsWith("_pickaxe") || name.endsWith("_sword") || name.endsWith("_axe")
				|| name.endsWith("_hoe") || name.endsWith("_shovel") || name.endsWith("_helmet")
				|| name.endsWith("_chestplate") || name.endsWith("_leggings") || name.endsWith("_boots")
				|| name.equals("bow") || name.equals("shears") || name.equals("fishing_rod") || name.equals("flint_and_steel")
				|| name.equals("elytra") || name.equals("shield") || name.equals("carrot_on_a_stick"))) damage = 0;
		if (damage > 0) components.putInt("minecraft:damage", damage);
		String customName = tag.getCompoundOrEmpty("display").getStringOr("Name", "");
		if (!customName.isEmpty()) components.put("minecraft:custom_name", legacyText(customName));
		if (tag.getBooleanOr("Unbreakable", false)) components.put("minecraft:unbreakable", new CompoundTag());
		enchantments(components, "minecraft:enchantments", tag.getListOrEmpty("ench"));
		enchantments(components, "minecraft:enchantments", tag.getListOrEmpty("Enchantments"));
		enchantments(components, "minecraft:stored_enchantments", tag.getListOrEmpty("StoredEnchantments"));

		// Unlike block entity Items, a container component holds {slot, item} pairs.
		ListTag contents = new ListTag();
		for (Tag nested : tag.getCompoundOrEmpty("BlockEntityTag").getListOrEmpty("Items")) {
			if (!(nested instanceof CompoundTag child)) continue;
			int slot = child.getIntOr("Slot", 0);
			if (slot < 0 || slot > 255) continue;
			CompoundTag converted = item(child);
			if (converted == null) continue;
			CompoundTag pair = new CompoundTag();
			pair.putInt("slot", slot);
			pair.put("item", converted);
			contents.add(pair);
		}
		if (!contents.isEmpty()) components.put("minecraft:container", contents);
		if (!components.isEmpty()) item.put("components", components);
		return item;
	}

	private static final Map<Integer, String> ENCHANTMENTS = new HashMap<>();

	static {
		addEnchantments(0, "protection", "fire_protection", "feather_falling", "blast_protection", "projectile_protection",
			"respiration", "aqua_affinity", "thorns", "depth_strider", "frost_walker", "binding_curse");
		addEnchantments(16, "sharpness", "smite", "bane_of_arthropods", "knockback", "fire_aspect", "looting", "sweeping_edge");
		addEnchantments(32, "efficiency", "silk_touch", "unbreaking", "fortune");
		addEnchantments(48, "power", "punch", "flame", "infinity");
		addEnchantments(62, "luck_of_the_sea", "lure");
		addEnchantments(70, "mending", "vanishing_curse");
	}

	private static void addEnchantments(int firstId, String... names) {
		for (String name : names) ENCHANTMENTS.put(firstId++, name);
	}

	private static void enchantments(CompoundTag components, String key, ListTag old) {
		if (old.isEmpty()) return;
		CompoundTag levels = components.getCompoundOrEmpty(key);
		for (Tag entry : old) {
			if (!(entry instanceof CompoundTag enchantment)) continue;
			String name = ENCHANTMENTS.get(enchantment.getIntOr("id", -1));
			if (name == null) {
				name = vanillaName(enchantment.getStringOr("id", ""));
				if (name.equals("sweeping")) name = "sweeping_edge";
				// An unknown registry key would invalidate the component and lose the item.
				if (!ENCHANTMENTS.containsValue(name)) continue;
			}
			int level = enchantment.getIntOr("lvl", 0);
			if (level > 0) levels.putInt("minecraft:" + name, Math.min(255, level));
		}
		if (!levels.isEmpty()) components.put(key, levels);
	}

	private static Tag legacyText(String value) {
		String json = value.trim();
		if (json.startsWith("{") || json.startsWith("[") || json.startsWith("\"")) {
			try {
				return ComponentSerialization.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString(json))
					.flatMap(component -> ComponentSerialization.CODEC.encodeStart(NbtOps.INSTANCE, component))
					.result().orElse(StringTag.valueOf(value));
			} catch (RuntimeException invalidJson) {
				// Pre-JSON signs may contain literal braces and quotation marks.
			}
		}
		return StringTag.valueOf(value);
	}
}
