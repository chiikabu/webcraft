package net.minecraft.client.web.mods;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Synthesizes a compact built-in {@code data/c/tags/**} conventional tag datapack
 * ({@code "replace": false} on every file) mapping standard cross-loader {@code c:} community tags
 * to vanilla Minecraft items, blocks, fluids, entity types, enchantments, and biomes.
 *
 * <p>Fabric packs typically receive {@code c:} tags from {@code fabric-convention-tags-v2} inside
 * Fabric API, whereas NeoForge and Forge ship them inside the loader itself. Attaching this pack
 * ahead of mod datapacks in modded worlds allows standard NeoForge/Forge crafting recipes and
 * advancements referencing {@code #c:*} tags to load cleanly and remain craftable, while any mod
 * or Fabric API tag file merges on top with {@code "replace": false}.
 */
public final class WebModConventionalTags {

	public static final String PACK_FILE_NAME = "__mcweb_c_tags_data.zip";

	private static final String[] DYE_COLORS = {
		"white", "orange", "magenta", "light_blue",
		"yellow", "lime", "pink", "gray",
		"light_gray", "cyan", "purple", "blue",
		"brown", "green", "red", "black"
	};

	private static int cachedDataMajor = -1;
	private static byte[] cachedZipBytes;

	private WebModConventionalTags() {
	}

	/** Returns the cached built-in {@code c:} conventional tag datapack ZIP for {@code dataMajor}. */
	public static byte[] buildZip(final int dataMajor) {
		int major = dataMajor > 0 ? dataMajor : WebMods.FALLBACK_DATA_FORMAT;
		if (cachedZipBytes != null && cachedDataMajor == major) {
			return cachedZipBytes;
		}
		Map<String, List<String>> tags = collectTags();
		ByteArrayOutputStream baos = new ByteArrayOutputStream(16384);
		try (ZipOutputStream zos = new ZipOutputStream(baos)) {
			String mcmeta = "{\"pack\":{\"description\":\"Built-in conventional c: tags\","
				+ "\"min_format\":" + major + ",\"max_format\":" + major
				+ ",\"pack_format\":" + major + "}}";
			writeEntry(zos, "pack.mcmeta", mcmeta);
			StringBuilder sb = new StringBuilder(256);
			for (Map.Entry<String, List<String>> e : tags.entrySet()) {
				sb.setLength(0);
				sb.append("{\"replace\":false,\"values\":[");
				List<String> vals = e.getValue();
				for (int i = 0; i < vals.size(); i++) {
					if (i > 0) {
						sb.append(',');
					}
					String v = vals.get(i);
					sb.append('"');
					if (v.startsWith("#")) {
						String inner = v.substring(1);
						sb.append('#');
						if (inner.indexOf(':') < 0) {
							sb.append("minecraft:");
						}
						sb.append(inner);
					} else {
						if (v.indexOf(':') < 0) {
							sb.append("minecraft:");
						}
						sb.append(v);
					}
					sb.append('"');
				}
				sb.append("]}");
				writeEntry(zos, "data/c/tags/" + e.getKey() + ".json", sb.toString());
			}
		} catch (Exception ex) {
			System.err.println("[WebModConventionalTags] Failed to build conventional tags zip: " + ex.getMessage());
			return new byte[0];
		}
		byte[] bytes = baos.toByteArray();
		cachedDataMajor = major;
		cachedZipBytes = bytes;
		return bytes;
	}

	private static void writeEntry(final ZipOutputStream zos, final String name, final String content) throws Exception {
		ZipEntry ze = new ZipEntry(name);
		ze.setTime(0L);
		zos.putNextEntry(ze);
		zos.write(content.getBytes(StandardCharsets.UTF_8));
		zos.closeEntry();
	}

	private static void put(final Map<String, List<String>> m, final String path, final String... values) {
		List<String> list = m.computeIfAbsent(path, k -> new ArrayList<>(values.length));
		for (String v : values) {
			list.add(v);
		}
	}

	private static void putBoth(final Map<String, List<String>> m, final String subPath, final String... values) {
		put(m, "item/" + subPath, values);
		put(m, "block/" + subPath, values);
	}

	private static Map<String, List<String>> collectTags() {
		Map<String, List<String>> m = new LinkedHashMap<>(280);

		// 1. 16-color dyes, dyed blocks/items, stained glass, concrete, terracotta, shulker boxes
		String[] dyeTags = new String[DYE_COLORS.length];
		String[] dyedTags = new String[DYE_COLORS.length];
		String[] glassColorTags = new String[DYE_COLORS.length];
		String[] paneColorTags = new String[DYE_COLORS.length];
		String[] concretes = new String[DYE_COLORS.length];
		String[] concretePowders = new String[DYE_COLORS.length];
		String[] glazed = new String[DYE_COLORS.length];
		String[] terracottas = new String[DYE_COLORS.length + 1];
		terracottas[0] = "terracotta";
		String[] shulkers = new String[DYE_COLORS.length + 1];
		shulkers[0] = "shulker_box";

		for (int i = 0; i < DYE_COLORS.length; i++) {
			String c = DYE_COLORS[i];
			put(m, "item/dyes/" + c, c + "_dye");
			dyeTags[i] = "#c:dyes/" + c;
			putBoth(m, "dyed/" + c,
				c + "_banner", c + "_bed", c + "_candle", c + "_carpet",
				c + "_concrete", c + "_concrete_powder", c + "_glazed_terracotta",
				c + "_shulker_box", c + "_stained_glass", c + "_stained_glass_pane",
				c + "_terracotta", c + "_wool");
			dyedTags[i] = "#c:dyed/" + c;
			putBoth(m, "glass_blocks/" + c, c + "_stained_glass");
			putBoth(m, "glass_panes/" + c, c + "_stained_glass_pane");
			glassColorTags[i] = "#c:glass_blocks/" + c;
			paneColorTags[i] = "#c:glass_panes/" + c;
			concretes[i] = c + "_concrete";
			concretePowders[i] = c + "_concrete_powder";
			glazed[i] = c + "_glazed_terracotta";
			terracottas[i + 1] = c + "_terracotta";
			shulkers[i + 1] = c + "_shulker_box";
		}
		put(m, "item/dyes", dyeTags);
		putBoth(m, "dyed", dyedTags);
		putBoth(m, "concretes", concretes);
		putBoth(m, "concrete_powders", concretePowders);
		putBoth(m, "glazed_terracottas", glazed);
		putBoth(m, "terracottas", terracottas);
		putBoth(m, "shulker_boxes", shulkers);

		// 2. Glass blocks & panes
		putBoth(m, "glass_blocks/colorless", "glass");
		putBoth(m, "glass_blocks/tinted", "tinted_glass");
		putBoth(m, "glass_blocks/cheap", "glass");
		putBoth(m, "glass_blocks/cheap", glassColorTags);
		putBoth(m, "glass_blocks", "#c:glass_blocks/colorless", "#c:glass_blocks/tinted");
		putBoth(m, "glass_blocks", glassColorTags);

		putBoth(m, "glass_panes/colorless", "glass_pane");
		putBoth(m, "glass_panes", "#c:glass_panes/colorless");
		putBoth(m, "glass_panes", paneColorTags);

		// 3. Metals, minerals, ores, gems, dusts, raw materials, storage blocks
		put(m, "item/ingots/copper", "copper_ingot");
		put(m, "item/ingots/iron", "iron_ingot");
		put(m, "item/ingots/gold", "gold_ingot");
		put(m, "item/ingots/netherite", "netherite_ingot");
		put(m, "item/ingots", "#c:ingots/copper", "#c:ingots/iron", "#c:ingots/gold", "#c:ingots/netherite");

		put(m, "item/nuggets/copper", "copper_nugget");
		put(m, "item/nuggets/iron", "iron_nugget");
		put(m, "item/nuggets/gold", "gold_nugget");
		put(m, "item/nuggets", "#c:nuggets/copper", "#c:nuggets/iron", "#c:nuggets/gold");

		put(m, "item/raw_materials/copper", "raw_copper");
		put(m, "item/raw_materials/iron", "raw_iron");
		put(m, "item/raw_materials/gold", "raw_gold");
		put(m, "item/raw_materials", "#c:raw_materials/copper", "#c:raw_materials/iron", "#c:raw_materials/gold");

		put(m, "item/gems/amethyst", "amethyst_shard");
		put(m, "item/gems/diamond", "diamond");
		put(m, "item/gems/emerald", "emerald");
		put(m, "item/gems/lapis", "lapis_lazuli");
		put(m, "item/gems/prismarine", "prismarine_crystals");
		put(m, "item/gems/quartz", "quartz");
		put(m, "item/gems", "#c:gems/amethyst", "#c:gems/diamond", "#c:gems/emerald",
			"#c:gems/lapis", "#c:gems/prismarine", "#c:gems/quartz");

		put(m, "item/dusts/redstone", "redstone");
		put(m, "item/dusts/glowstone", "glowstone_dust");
		put(m, "item/dusts", "#c:dusts/redstone", "#c:dusts/glowstone");

		putBoth(m, "ores/coal", "#coal_ores");
		putBoth(m, "ores/copper", "#copper_ores");
		putBoth(m, "ores/iron", "#iron_ores");
		putBoth(m, "ores/gold", "#gold_ores");
		putBoth(m, "ores/redstone", "#redstone_ores");
		putBoth(m, "ores/emerald", "#emerald_ores");
		putBoth(m, "ores/lapis", "#lapis_ores");
		putBoth(m, "ores/diamond", "#diamond_ores");
		putBoth(m, "ores/quartz", "nether_quartz_ore");
		putBoth(m, "ores/netherite_scrap", "ancient_debris");
		putBoth(m, "ores", "#c:ores/coal", "#c:ores/copper", "#c:ores/iron", "#c:ores/gold",
			"#c:ores/redstone", "#c:ores/emerald", "#c:ores/lapis", "#c:ores/diamond",
			"#c:ores/quartz", "#c:ores/netherite_scrap");
		putBoth(m, "ore_rates/singular", "ancient_debris", "coal_ore", "deepslate_coal_ore",
			"diamond_ore", "deepslate_diamond_ore", "emerald_ore", "deepslate_emerald_ore",
			"gold_ore", "deepslate_gold_ore", "iron_ore", "deepslate_iron_ore", "nether_quartz_ore");
		putBoth(m, "ore_rates/sparse", "nether_gold_ore");
		putBoth(m, "ore_rates/dense", "copper_ore", "deepslate_copper_ore",
			"lapis_ore", "deepslate_lapis_ore", "redstone_ore", "deepslate_redstone_ore");
		putBoth(m, "ores_in_ground/stone", "coal_ore", "copper_ore", "diamond_ore", "emerald_ore",
			"gold_ore", "iron_ore", "lapis_ore", "redstone_ore");
		putBoth(m, "ores_in_ground/deepslate", "deepslate_coal_ore", "deepslate_copper_ore",
			"deepslate_diamond_ore", "deepslate_emerald_ore", "deepslate_gold_ore",
			"deepslate_iron_ore", "deepslate_lapis_ore", "deepslate_redstone_ore");
		putBoth(m, "ores_in_ground/netherrack", "nether_gold_ore", "nether_quartz_ore");

		putBoth(m, "storage_blocks/bone_meal", "bone_block");
		putBoth(m, "storage_blocks/coal", "coal_block");
		putBoth(m, "storage_blocks/copper", "copper_block");
		putBoth(m, "storage_blocks/diamond", "diamond_block");
		putBoth(m, "storage_blocks/dried_kelp", "dried_kelp_block");
		putBoth(m, "storage_blocks/emerald", "emerald_block");
		putBoth(m, "storage_blocks/gold", "gold_block");
		putBoth(m, "storage_blocks/iron", "iron_block");
		putBoth(m, "storage_blocks/lapis", "lapis_block");
		putBoth(m, "storage_blocks/netherite", "netherite_block");
		putBoth(m, "storage_blocks/quartz", "quartz_block");
		putBoth(m, "storage_blocks/raw_copper", "raw_copper_block");
		putBoth(m, "storage_blocks/raw_gold", "raw_gold_block");
		putBoth(m, "storage_blocks/raw_iron", "raw_iron_block");
		putBoth(m, "storage_blocks/redstone", "redstone_block");
		putBoth(m, "storage_blocks/resin", "resin_block");
		putBoth(m, "storage_blocks/slime", "slime_block");
		putBoth(m, "storage_blocks/wheat", "hay_block");
		putBoth(m, "storage_blocks/amethyst", "amethyst_block");
		putBoth(m, "storage_blocks",
			"#c:storage_blocks/amethyst", "#c:storage_blocks/bone_meal", "#c:storage_blocks/coal",
			"#c:storage_blocks/copper", "#c:storage_blocks/diamond", "#c:storage_blocks/dried_kelp",
			"#c:storage_blocks/emerald", "#c:storage_blocks/gold", "#c:storage_blocks/iron",
			"#c:storage_blocks/lapis", "#c:storage_blocks/netherite", "#c:storage_blocks/quartz",
			"#c:storage_blocks/raw_copper", "#c:storage_blocks/raw_gold", "#c:storage_blocks/raw_iron",
			"#c:storage_blocks/redstone", "#c:storage_blocks/resin", "#c:storage_blocks/slime",
			"#c:storage_blocks/wheat");

		// 4. Stones, earth, wood, containers, building blocks
		putBoth(m, "stones", "andesite", "diorite", "granite", "stone", "deepslate", "tuff");
		putBoth(m, "cobblestones/normal", "cobblestone");
		putBoth(m, "cobblestones/mossy", "mossy_cobblestone");
		putBoth(m, "cobblestones/infested", "infested_cobblestone");
		putBoth(m, "cobblestones/deepslate", "cobbled_deepslate");
		putBoth(m, "cobblestones", "#c:cobblestones/normal", "#c:cobblestones/mossy",
			"#c:cobblestones/infested", "#c:cobblestones/deepslate");
		putBoth(m, "netherracks", "netherrack");
		putBoth(m, "end_stones", "end_stone");
		putBoth(m, "obsidians/normal", "obsidian");
		putBoth(m, "obsidians/crying", "crying_obsidian");
		putBoth(m, "obsidians", "#c:obsidians/normal", "#c:obsidians/crying");
		putBoth(m, "gravels", "gravel");
		putBoth(m, "sands/colorless", "sand");
		putBoth(m, "sands/red", "red_sand");
		putBoth(m, "sands", "#c:sands/colorless", "#c:sands/red");
		putBoth(m, "sandstone/uncolored_blocks", "sandstone", "cut_sandstone", "smooth_sandstone", "chiseled_sandstone");
		putBoth(m, "sandstone/red_blocks", "red_sandstone", "cut_red_sandstone", "smooth_red_sandstone", "chiseled_red_sandstone");
		putBoth(m, "sandstone/blocks", "#c:sandstone/uncolored_blocks", "#c:sandstone/red_blocks");
		putBoth(m, "sandstone/uncolored_slabs", "sandstone_slab", "cut_sandstone_slab", "smooth_sandstone_slab");
		putBoth(m, "sandstone/red_slabs", "red_sandstone_slab", "cut_red_sandstone_slab", "smooth_red_sandstone_slab");
		putBoth(m, "sandstone/slabs", "#c:sandstone/uncolored_slabs", "#c:sandstone/red_slabs");
		putBoth(m, "sandstone/uncolored_stairs", "sandstone_stairs", "smooth_sandstone_stairs");
		putBoth(m, "sandstone/red_stairs", "red_sandstone_stairs", "smooth_red_sandstone_stairs");
		putBoth(m, "sandstone/stairs", "#c:sandstone/uncolored_stairs", "#c:sandstone/red_stairs");

		putBoth(m, "barrels/wooden", "barrel");
		putBoth(m, "barrels", "#c:barrels/wooden");
		putBoth(m, "chests/wooden", "chest", "trapped_chest");
		putBoth(m, "chests/trapped", "trapped_chest");
		putBoth(m, "chests/ender", "ender_chest");
		putBoth(m, "chests", "#c:chests/wooden", "#c:chests/trapped", "#c:chests/ender");
		putBoth(m, "bookshelves", "bookshelf");
		putBoth(m, "chains", "iron_chain", "copper_chain");
		putBoth(m, "enchanting_tables", "enchanting_table");
		putBoth(m, "fences/wooden", "#wooden_fences");
		putBoth(m, "fences/nether_brick", "nether_brick_fence");
		putBoth(m, "fences", "#c:fences/wooden", "#c:fences/nether_brick");
		putBoth(m, "fence_gates/wooden", "#fence_gates");
		putBoth(m, "fence_gates", "#c:fence_gates/wooden");
		putBoth(m, "player_workstations/crafting_tables", "crafting_table");
		putBoth(m, "player_workstations/furnaces", "furnace");
		putBoth(m, "budding_blocks", "budding_amethyst");
		putBoth(m, "clusters", "amethyst_cluster");
		putBoth(m, "pumpkins/normal", "pumpkin");
		putBoth(m, "pumpkins/carved", "carved_pumpkin");
		putBoth(m, "pumpkins/jack_o_lanterns", "jack_o_lantern");
		putBoth(m, "pumpkins", "#c:pumpkins/normal", "#c:pumpkins/carved", "#c:pumpkins/jack_o_lanterns");
		putBoth(m, "ices/ice", "ice");
		putBoth(m, "ices/packed", "packed_ice");
		putBoth(m, "ices/blue", "blue_ice");
		putBoth(m, "ices", "#c:ices/ice", "#c:ices/packed", "#c:ices/blue");
		putBoth(m, "mushroom_blocks", "brown_mushroom_block", "red_mushroom_block", "mushroom_stem");
		putBoth(m, "iron_bars", "iron_bars");
		putBoth(m, "magma", "magma_block");
		putBoth(m, "skulls", "#skulls");
		putBoth(m, "stripped_logs",
			"stripped_oak_log", "stripped_spruce_log", "stripped_birch_log",
			"stripped_jungle_log", "stripped_acacia_log", "stripped_dark_oak_log",
			"stripped_mangrove_log", "stripped_cherry_log", "stripped_pale_oak_log",
			"stripped_crimson_stem", "stripped_warped_stem", "stripped_bamboo_block");
		putBoth(m, "stripped_woods",
			"stripped_oak_wood", "stripped_spruce_wood", "stripped_birch_wood",
			"stripped_jungle_wood", "stripped_acacia_wood", "stripped_dark_oak_wood",
			"stripped_mangrove_wood", "stripped_cherry_wood", "stripped_pale_oak_wood",
			"stripped_crimson_hyphae", "stripped_warped_hyphae");
		putBoth(m, "villager_job_sites",
			"barrel", "blast_furnace", "brewing_stand", "cartography_table", "cauldron",
			"composter", "fletching_table", "grindstone", "lectern", "loom",
			"smithing_table", "smoker", "stonecutter");
		putBoth(m, "flowers/small", "#small_flowers");
		putBoth(m, "flowers/tall", "sunflower", "lilac", "rose_bush", "peony", "pitcher_plant");
		putBoth(m, "flowers", "#c:flowers/small", "#c:flowers/tall");
		putBoth(m, "saplings", "#saplings");
		putBoth(m, "mushrooms", "brown_mushroom", "red_mushroom");
		putBoth(m, "relocation_not_supported", "bedrock", "end_portal_frame", "spawner", "trial_spawner");

		// 5. Common crafting items, rods, buckets, crops, seeds, foods, drinks, tools, armors
		put(m, "item/bones", "bone");
		put(m, "item/books", "book", "written_book", "writable_book", "enchanted_book");
		put(m, "item/bricks/normal", "brick");
		put(m, "item/bricks/nether", "nether_brick");
		put(m, "item/bricks/resin", "resin_brick");
		put(m, "item/bricks", "#c:bricks/normal", "#c:bricks/nether", "#c:bricks/resin");
		put(m, "item/clays", "clay_ball");
		put(m, "item/eggs", "egg", "brown_egg", "blue_egg");
		put(m, "item/ender_pearls", "ender_pearl");
		put(m, "item/feathers", "feather");
		put(m, "item/fertilizers", "bone_meal");
		put(m, "item/flints", "flint");
		put(m, "item/gunpowders", "gunpowder");
		put(m, "item/honeycombs", "honeycomb");
		put(m, "item/ink_sacs", "ink_sac", "glow_ink_sac");
		put(m, "item/leathers", "leather");
		put(m, "item/nether_stars", "nether_star");
		put(m, "item/nether_warts", "nether_wart");
		put(m, "item/paper", "paper");
		put(m, "item/papers", "paper");
		put(m, "item/slime_balls", "slime_ball");
		put(m, "item/snowballs", "snowball");
		put(m, "item/strings", "string");
		put(m, "item/coals", "#coals");
		put(m, "item/potions", "potion", "splash_potion", "lingering_potion");
		put(m, "item/tube_corals", "tube_coral", "tube_coral_fan");

		put(m, "item/rods/wooden", "stick");
		put(m, "item/rods/blaze", "blaze_rod");
		put(m, "item/rods/breeze", "breeze_rod");
		put(m, "item/rods", "#c:rods/wooden", "#c:rods/blaze", "#c:rods/breeze");

		put(m, "item/buckets/empty", "bucket");
		put(m, "item/buckets/water", "water_bucket");
		put(m, "item/buckets/lava", "lava_bucket");
		put(m, "item/buckets/milk", "milk_bucket");
		put(m, "item/buckets/powder_snow", "powder_snow_bucket");
		put(m, "item/buckets/entity_water", "axolotl_bucket", "cod_bucket", "pufferfish_bucket",
			"salmon_bucket", "tadpole_bucket", "tropical_fish_bucket");
		put(m, "item/buckets", "#c:buckets/empty", "#c:buckets/water", "#c:buckets/lava",
			"#c:buckets/milk", "#c:buckets/powder_snow", "#c:buckets/entity_water");

		put(m, "item/crops/wheat", "wheat");
		put(m, "item/crops/beetroot", "beetroot");
		put(m, "item/crops/carrot", "carrot");
		put(m, "item/crops/potato", "potato");
		put(m, "item/crops/nether_wart", "nether_wart");
		put(m, "item/crops/cactus", "cactus");
		put(m, "item/crops/sugar_cane", "sugar_cane");
		put(m, "item/crops/cocoa_bean", "cocoa_beans");
		put(m, "item/crops/melon", "melon");
		put(m, "item/crops/pumpkin", "pumpkin");
		put(m, "item/crops", "#c:crops/wheat", "#c:crops/beetroot", "#c:crops/carrot",
			"#c:crops/potato", "#c:crops/nether_wart", "#c:crops/cactus",
			"#c:crops/sugar_cane", "#c:crops/cocoa_bean", "#c:crops/melon", "#c:crops/pumpkin");

		put(m, "item/seeds/wheat", "wheat_seeds");
		put(m, "item/seeds/beetroot", "beetroot_seeds");
		put(m, "item/seeds/melon", "melon_seeds");
		put(m, "item/seeds/pumpkin", "pumpkin_seeds");
		put(m, "item/seeds/torchflower", "torchflower_seeds");
		put(m, "item/seeds/pitcher_pod", "pitcher_pod");
		put(m, "item/seeds", "#c:seeds/wheat", "#c:seeds/beetroot", "#c:seeds/melon",
			"#c:seeds/pumpkin", "#c:seeds/torchflower", "#c:seeds/pitcher_pod");

		put(m, "item/foods/fruit", "apple", "golden_apple", "enchanted_golden_apple", "melon_slice",
			"chorus_fruit", "sweet_berries", "glow_berries");
		put(m, "item/foods/vegetable", "carrot", "golden_carrot", "potato", "beetroot");
		put(m, "item/foods/berry", "sweet_berries", "glow_berries");
		put(m, "item/foods/bread", "bread");
		put(m, "item/foods/cookie", "cookie");
		put(m, "item/foods/pie", "pumpkin_pie");
		put(m, "item/foods/soup", "mushroom_stew", "beetroot_soup", "rabbit_stew", "suspicious_stew");
		put(m, "item/foods/raw_meat", "beef", "porkchop", "mutton", "chicken", "rabbit");
		put(m, "item/foods/cooked_meat", "cooked_beef", "cooked_porkchop", "cooked_mutton", "cooked_chicken", "cooked_rabbit");
		put(m, "item/foods/raw_fish", "cod", "salmon", "tropical_fish", "pufferfish");
		put(m, "item/foods/cooked_fish", "cooked_cod", "cooked_salmon");
		put(m, "item/foods/golden", "golden_apple", "enchanted_golden_apple", "golden_carrot");
		put(m, "item/foods/edible_when_placed", "cake");
		put(m, "item/foods", "#c:foods/fruit", "#c:foods/vegetable", "#c:foods/bread",
			"#c:foods/cookie", "#c:foods/pie", "#c:foods/soup", "#c:foods/raw_meat",
			"#c:foods/cooked_meat", "#c:foods/raw_fish", "#c:foods/cooked_fish",
			"baked_potato", "dried_kelp", "honey_bottle", "rotten_flesh", "spider_eye", "poisonous_potato");

		put(m, "item/drinks/milk", "milk_bucket");
		put(m, "item/drinks/honey", "honey_bottle");
		put(m, "item/drinks/water", "potion");
		put(m, "item/drinks", "#c:drinks/milk", "#c:drinks/honey", "#c:drinks/water");

		put(m, "item/tools/shield", "shield");
		put(m, "item/tools/bow", "bow");
		put(m, "item/tools/crossbow", "crossbow");
		put(m, "item/tools/fishing_rod", "fishing_rod");
		put(m, "item/tools/shear", "shears");
		put(m, "item/tools/brush", "brush");
		put(m, "item/tools/igniter", "flint_and_steel");
		put(m, "item/tools/mace", "mace");
		put(m, "item/tools/spear", "trident");
		put(m, "item/tools/melee_weapon", "#swords", "#axes", "trident", "mace");
		put(m, "item/tools/ranged_weapon", "bow", "crossbow", "trident");
		put(m, "item/tools/mining_tool", "#pickaxes", "#axes", "#shovels", "#hoes");
		put(m, "item/tools", "#c:tools/shield", "#c:tools/bow", "#c:tools/crossbow",
			"#c:tools/fishing_rod", "#c:tools/shear", "#c:tools/brush", "#c:tools/igniter",
			"#c:tools/mace", "#c:tools/spear", "#c:tools/melee_weapon", "#c:tools/mining_tool");
		put(m, "item/tridents", "trident");
		put(m, "item/armors", "#enchantable/armor");

		// 6. Fluids
		put(m, "fluid/water", "water", "flowing_water");
		put(m, "fluid/lava", "lava", "flowing_lava");

		// 7. Entity types
		put(m, "entity_type/bosses", "ender_dragon", "wither");
		put(m, "entity_type/boats", "#boat");
		put(m, "entity_type/minecarts", "minecart", "chest_minecart", "command_block_minecart",
			"furnace_minecart", "hopper_minecart", "spawner_minecart", "tnt_minecart");
		put(m, "entity_type/capturing_not_supported", "#c:bosses", "player", "warden");
		put(m, "entity_type/teleporting_not_supported", "#c:bosses", "player");
		put(m, "entity_type/cows", "cow", "mooshroom");
		put(m, "entity_type/donkeys", "donkey");
		put(m, "entity_type/goats", "goat");
		put(m, "entity_type/hoglins", "hoglin");
		put(m, "entity_type/horses", "horse", "skeleton_horse", "zombie_horse");
		put(m, "entity_type/llamas", "llama", "trader_llama");
		put(m, "entity_type/mules", "mule");
		put(m, "entity_type/pandas", "panda");
		put(m, "entity_type/pigs", "pig");
		put(m, "entity_type/sheep", "sheep");

		// 8. Enchantments
		put(m, "enchantment/increase_block_drops", "fortune");
		put(m, "enchantment/increase_entity_drops", "looting");
		put(m, "enchantment/weapon_damage_enhancements", "sharpness", "smite", "bane_of_arthropods",
			"power", "impaling", "density", "breach");
		put(m, "enchantment/entity_defense_enhancements", "protection", "blast_protection",
			"fire_protection", "projectile_protection", "feather_falling");
		put(m, "enchantment/entity_movement_enhancements", "depth_strider", "frost_walker",
			"soul_speed", "swift_sneak");
		put(m, "enchantment/entity_auxiliary_movement_enhancements", "respiration", "aqua_affinity");

		// 9. Worldgen biomes
		put(m, "worldgen/biome/is_overworld", "#is_overworld");
		put(m, "worldgen/biome/is_nether", "#is_nether");
		put(m, "worldgen/biome/is_end", "#is_end");
		put(m, "worldgen/biome/is_forest", "#is_forest");
		put(m, "worldgen/biome/is_taiga", "#is_taiga");
		put(m, "worldgen/biome/is_jungle", "#is_jungle");
		put(m, "worldgen/biome/is_savanna", "#is_savanna");
		put(m, "worldgen/biome/is_badlands", "#is_badlands");
		put(m, "worldgen/biome/is_mountain", "#is_mountain");
		put(m, "worldgen/biome/is_ocean", "#is_ocean");
		put(m, "worldgen/biome/is_deep_ocean", "#is_deep_ocean");
		put(m, "worldgen/biome/is_river", "#is_river");
		put(m, "worldgen/biome/is_beach", "#is_beach");
		put(m, "worldgen/biome/is_hill", "#is_hill");
		put(m, "worldgen/biome/is_plains", "plains", "sunflower_plains");
		put(m, "worldgen/biome/is_snowy_plains", "snowy_plains", "ice_spikes");
		put(m, "worldgen/biome/is_desert", "desert");
		put(m, "worldgen/biome/is_swamp", "swamp", "mangrove_swamp");
		put(m, "worldgen/biome/is_mushroom", "mushroom_fields");
		put(m, "worldgen/biome/is_void", "the_void");
		put(m, "worldgen/biome/is_cave", "lush_caves", "dripstone_caves", "deep_dark");
		put(m, "worldgen/biome/is_underground", "#c:is_cave");
		put(m, "worldgen/biome/is_snowy", "snowy_plains", "ice_spikes", "snowy_taiga",
			"snowy_beach", "grove", "snowy_slopes", "jagged_peaks", "frozen_peaks", "frozen_river", "frozen_ocean", "deep_frozen_ocean");
		put(m, "worldgen/biome/is_icy", "ice_spikes", "frozen_peaks", "frozen_river", "frozen_ocean", "deep_frozen_ocean");
		put(m, "worldgen/biome/is_cold/overworld", "#c:is_snowy", "taiga", "old_growth_pine_taiga",
			"old_growth_spruce_taiga", "windswept_hills", "windswept_gravelly_hills", "windswept_forest",
			"stony_shore", "cold_ocean", "deep_cold_ocean");
		put(m, "worldgen/biome/is_cold", "#c:is_cold/overworld");
		put(m, "worldgen/biome/is_hot/overworld", "desert", "#is_savanna", "#is_badlands", "#is_jungle", "stony_peaks", "warm_ocean");
		put(m, "worldgen/biome/is_hot/nether", "#is_nether");
		put(m, "worldgen/biome/is_hot", "#c:is_hot/overworld", "#c:is_hot/nether");
		put(m, "worldgen/biome/is_temperate/overworld", "plains", "sunflower_plains", "forest",
			"flower_forest", "birch_forest", "old_growth_birch_forest", "dark_forest", "pale_garden",
			"cherry_grove", "meadow", "swamp", "mangrove_swamp", "beach", "river", "ocean", "deep_ocean",
			"lukewarm_ocean", "deep_lukewarm_ocean", "mushroom_fields");
		put(m, "worldgen/biome/is_temperate", "#c:is_temperate/overworld");
		put(m, "worldgen/biome/is_dry/overworld", "desert", "#is_savanna", "#is_badlands");
		put(m, "worldgen/biome/is_dry/nether", "#is_nether");
		put(m, "worldgen/biome/is_dry/end", "#is_end");
		put(m, "worldgen/biome/is_dry", "#c:is_dry/overworld", "#c:is_dry/nether", "#c:is_dry/end");
		put(m, "worldgen/biome/is_wet/overworld", "#is_ocean", "#is_river", "#is_jungle", "swamp", "mangrove_swamp", "beach", "lush_caves");
		put(m, "worldgen/biome/is_wet", "#c:is_wet/overworld");
		put(m, "worldgen/biome/is_aquatic", "#is_ocean", "#is_river");
		put(m, "worldgen/biome/is_sandy", "desert", "beach", "snowy_beach");
		put(m, "worldgen/biome/is_floral", "sunflower_plains", "flower_forest", "meadow", "cherry_grove");
		put(m, "worldgen/biome/is_birch_forest", "birch_forest", "old_growth_birch_forest");
		put(m, "worldgen/biome/is_dark_forest", "dark_forest", "pale_garden");
		put(m, "worldgen/biome/is_spooky", "dark_forest", "pale_garden", "deep_dark");
		put(m, "worldgen/biome/is_lush", "lush_caves");
		put(m, "worldgen/biome/is_windswept", "windswept_hills", "windswept_gravelly_hills", "windswept_forest", "windswept_savanna");
		put(m, "worldgen/biome/is_stony_shores", "stony_shore");
		put(m, "worldgen/biome/is_tree/coniferous", "#is_taiga", "grove");
		put(m, "worldgen/biome/is_tree/deciduous", "forest", "flower_forest", "birch_forest", "old_growth_birch_forest", "dark_forest", "pale_garden", "cherry_grove", "windswept_forest");
		put(m, "worldgen/biome/is_tree/jungle", "#is_jungle");
		put(m, "worldgen/biome/is_tree/savanna", "#is_savanna");

		return m;
	}
}
