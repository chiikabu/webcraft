// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.web.mods.ModsScreen;
import net.minecraft.client.web.mods.WebMods;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.CommonColors;
import org.jspecify.annotations.Nullable;

/**
 * Streamlined per-world Mod &amp; Modpack picker opened from {@code CreateWorldScreen} or
 * {@code SelectWorldScreen}. Shows only world-affecting mods (client-only mods stay enabled
 * locally without cluttering this screen) with direct 1-click row toggles and right-click
 * backwards cycling on the Modpack selector.
 */
public final class WorldModsScreen extends Screen {
	private static final int HEADER_H_COMPACT = 54;
	private static final int HEADER_H_WITH_PACKS = 78;
	private static final int FOOTER_H = 38;
	private static final int ROW_H = 28;

	private static final int COLOR_WHITE = CommonColors.WHITE;
	private static final int COLOR_LIGHT_GRAY = CommonColors.LIGHT_GRAY;
	private static final int COLOR_MUTED = CommonColors.GRAY;
	private static final int COLOR_GREEN = 0xFF55FF55;
	private static final int COLOR_PURPLE = 0xFFD48BFF;
	private static final int COLOR_SOFT_RED = CommonColors.SOFT_RED;

	private final Screen parent;
	private final String baseTitle;
	private final @Nullable String existingWorldFolder;
	private final @Nullable Consumer<WorldModProfile> onSaveProfile;
	private final @Nullable Runnable onAfterSave;

	private HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, HEADER_H_COMPACT, FOOTER_H);

	// Working selection state (preserved across resizes & visiting ModsScreen)
	private String selectedModpackId = "";
	private String selectedModpackSlug = "";
	private String selectedModpackName = "";
	private String selectedModpackVersion = "";
	private final List<String> selectedModpackFiles = new ArrayList<>();
	private final LinkedHashSet<String> selectedWorldModFiles = new LinkedHashSet<>();
	private final LinkedHashSet<String> originalMissingModIds = new LinkedHashSet<>();
	private final LinkedHashSet<String> removedMissingModFiles = new LinkedHashSet<>();
	private final LinkedHashSet<String> orphanWorldModIds = new LinkedHashSet<>();

	private String searchQuery = "";
	private String cachedHeaderTitle = "World Mods";

	private final List<ModpackOption> modpackOptions = new ArrayList<>();
	private @Nullable CycleButton<ModpackOption> modpackButton;
	private @Nullable EditBox searchBox;
	private @Nullable Button enableAllButton;
	private @Nullable Button clearButton;
	private @Nullable WorldModList modList;
	private int packButtonWidth = 220;

	private WorldModsScreen(
			final Screen parent,
			final String baseTitle,
			final @Nullable String existingWorldFolder,
			final WorldModProfile initial,
			final @Nullable Consumer<WorldModProfile> onSaveProfile,
			final @Nullable Runnable onAfterSave) {
		super(Component.literal(baseTitle));
		this.parent = parent;
		this.baseTitle = baseTitle;
		this.cachedHeaderTitle = baseTitle;
		this.existingWorldFolder = existingWorldFolder;
		this.onSaveProfile = onSaveProfile;
		this.onAfterSave = onAfterSave;
		this.loadFromProfile(initial == null ? WorldModProfile.empty() : initial);
	}

	/** Open for configuring a brand-new world inside {@code CreateWorldScreen}. */
	public static WorldModsScreen forNewWorld(
			final Screen parent,
			final WorldModProfile initial,
			final Consumer<WorldModProfile> onSave) {
		return new WorldModsScreen(
			parent,
			"World Mods",
			null,
			initial,
			onSave,
			null);
	}

	/** Open for editing an existing world's mods from {@code SelectWorldScreen}. */
	public static WorldModsScreen forExistingWorld(
			final Screen parent,
			final String worldFolder,
			final String worldName,
			final @Nullable Runnable onAfterSave) {
		String label = (worldName == null || worldName.trim().isEmpty()) ? worldFolder : worldName.trim();
		WorldModProfile current = WorldModProfile.loadForWorld(worldFolder);
		return new WorldModsScreen(
			parent,
			"Mods - " + label,
			worldFolder,
			current,
			null,
			onAfterSave);
	}

	private void loadFromProfile(final WorldModProfile profile) {
		this.selectedModpackId = profile.modpackId();
		this.selectedModpackSlug = profile.modpackSlug();
		this.selectedModpackName = profile.modpackName();
		this.selectedModpackVersion = profile.modpackVersion();
		this.selectedModpackFiles.clear();
		this.selectedModpackFiles.addAll(profile.modpackModFiles());
		this.selectedWorldModFiles.clear();
		this.originalMissingModIds.clear();
		this.removedMissingModFiles.clear();
		this.orphanWorldModIds.clear();

		Map<String, WebMods.InstalledMod> installedByFileLower = new LinkedHashMap<>();
		Map<String, WebMods.InstalledMod> installedWorldByIdLower = new LinkedHashMap<>();
		for (WebMods.InstalledMod mod : WebMods.listMods()) {
			if (mod == null || mod.file == null || mod.file.isEmpty()) {
				continue;
			}
			installedByFileLower.put(mod.file.toLowerCase(Locale.ROOT), mod);
			if (!WorldModProfile.isNonWorldModding(mod) && mod.info != null && !mod.info.id.isEmpty()) {
				installedWorldByIdLower.putIfAbsent(mod.info.id.toLowerCase(Locale.ROOT), mod);
			}
		}

		Set<String> loadedNonClientIds = new LinkedHashSet<>();
		for (String id : profile.enabledModIds()) {
			if (!WorldModProfile.isKnownNonWorldModdingId(id)) {
				loadedNonClientIds.add(id.toLowerCase(Locale.ROOT));
			}
		}

		if (profile.enabledModFiles().isEmpty() && !loadedNonClientIds.isEmpty()) {
			for (String id : loadedNonClientIds) {
				WebMods.InstalledMod installed = installedWorldByIdLower.get(id);
				if (installed != null) {
					this.selectedWorldModFiles.add(installed.file);
				} else {
					this.orphanWorldModIds.add(id);
				}
			}
			return;
		}

		for (String f : profile.enabledModFiles()) {
			if (WorldModProfile.isNonWorldModdingFile(f)) {
				continue;
			}
			WebMods.InstalledMod exact = installedByFileLower.get(f.toLowerCase(Locale.ROOT));
			if (exact != null) {
				this.selectedWorldModFiles.add(exact.file);
				continue;
			}
			// Seamlessly resolve version-upgraded mods (e.g. waystones-26.3.0.jar -> waystones-26.3.1.jar)
			WebMods.InstalledMod upgraded = null;
			for (String id : loadedNonClientIds) {
				WebMods.InstalledMod cand = installedWorldByIdLower.get(id);
				if (cand != null && WorldModProfile.filenameMatchesModId(f, id)) {
					upgraded = cand;
					break;
				}
			}
			if (upgraded != null) {
				this.selectedWorldModFiles.add(upgraded.file);
			} else {
				this.selectedWorldModFiles.add(f);
			}
		}
		for (String id : loadedNonClientIds) {
			if (!installedWorldByIdLower.containsKey(id)) {
				this.originalMissingModIds.add(id);
			}
		}
	}

	@Override
	protected void init() {
		this.refreshModpackOptions();
		boolean showModpackRow = this.modpackOptions.size() > 1;
		int headerH = showModpackRow ? HEADER_H_WITH_PACKS : HEADER_H_COMPACT;
		this.layout = new HeaderAndFooterLayout(this, headerH, FOOTER_H);

		int barW = Math.min(Math.max(240, this.width - 28), 380);
		int gap = 6;
		int getModsW = 76;

		LinearLayout headerRows = this.layout.addToHeader(
			LinearLayout.vertical().spacing(4),
			s -> s.paddingTop(24).alignHorizontallyCenter());
		headerRows.defaultCellSetting().alignHorizontallyCenter();

		if (showModpackRow) {
			int packW = Math.max(130, barW - getModsW - gap);
			this.packButtonWidth = packW;
			LinearLayout row1 = headerRows.addChild(LinearLayout.horizontal().spacing(gap));
			ModpackOption initialOpt = this.findSelectedModpackOption();
			this.modpackButton = row1.addChild(
				CycleButton.<ModpackOption>builder(opt -> Component.literal(this.fitModpackLabel(opt)), initialOpt)
					.withValues(this.modpackOptions)
					.withTooltip(opt -> Tooltip.create(Component.literal(opt.tooltip())))
					.create(0, 0, packW, 20, Component.literal("Modpack"), (btn, val) -> this.onSelectModpack(val)));
			row1.addChild(
				Button.builder(Component.literal("Get Mods"), b -> this.openManageMods())
					.width(getModsW)
					.build());

			this.searchBox = headerRows.addChild(
				new EditBox(this.font, 0, 0, barW, 20, Component.literal("Search Mods")));
		} else {
			this.modpackButton = null;
			int searchW = Math.max(130, barW - getModsW - gap);
			LinearLayout row1 = headerRows.addChild(LinearLayout.horizontal().spacing(gap));
			this.searchBox = row1.addChild(
				new EditBox(this.font, 0, 0, searchW, 20, Component.literal("Search Mods")));
			row1.addChild(
				Button.builder(Component.literal("Get Mods"), b -> this.openManageMods())
					.width(getModsW)
					.build());
		}

		this.searchBox.setMaxLength(100);
		this.searchBox.setValue(this.searchQuery);
		this.searchBox.setHint(Component.literal("Search mods...").withStyle(EditBox.SEARCH_HINT_STYLE));
		this.searchBox.setResponder(val -> {
			String next = val == null ? "" : val;
			if (!next.equals(this.searchQuery)) {
				this.searchQuery = next;
				if (this.modList != null) {
					this.modList.rebuild();
				}
			}
		});

		this.modList = this.layout.addToContents(
			new WorldModList(this.minecraft, this.width, this.layout.getContentHeight(), this.layout.getHeaderHeight()));
		this.modList.rebuild();

		LinearLayout footer = this.layout.addToFooter(
			LinearLayout.horizontal().spacing(6),
			s -> s.alignHorizontallyCenter());

		int bw = Math.min(88, Math.max(66, (this.width - 36) / 4));
		this.enableAllButton = footer.addChild(
			Button.builder(Component.literal("Enable All"), b -> this.enableAllWorldMods())
				.width(bw)
				.build());
		this.clearButton = footer.addChild(
			Button.builder(Component.literal("Clear"), b -> this.clearAllMods())
				.width(bw)
				.build());
		footer.addChild(
			Button.builder(CommonComponents.GUI_CANCEL, b -> this.cancelAndClose())
				.width(bw)
				.build());
		footer.addChild(
			Button.builder(CommonComponents.GUI_DONE, b -> this.saveAndClose())
				.width(bw)
				.build());

		this.layout.visitWidgets(this::addRenderableWidget);
		this.repositionElements();
		this.updateActionState();
	}

	@Override
	protected void repositionElements() {
		if (this.modList != null) {
			this.modList.updateSize(this.width, this.layout);
		}
		this.layout.arrangeElements();
	}

	private String fitModpackLabel(final ModpackOption opt) {
		if (opt == null || opt.isNone) {
			return "None";
		}
		String raw = opt.missing ? opt.name + " (Missing)" : opt.name;
		int prefixW = this.font != null ? this.font.width("Modpack: ") : 52;
		int avail = Math.max(52, this.packButtonWidth - prefixW - 14);
		return this.fitText(raw, avail);
	}

	private void refreshModpackOptions() {
		this.modpackOptions.clear();
		this.modpackOptions.add(ModpackOption.NONE);
		List<WebMods.InstalledModpack> packs = WebMods.listModpacks();
		boolean matchedCurrent = !this.hasSelectedModpack();
		if (packs != null) {
			for (WebMods.InstalledModpack pack : packs) {
				if (pack == null) {
					continue;
				}
				ModpackOption opt = ModpackOption.fromInstalled(pack);
				this.modpackOptions.add(opt);
				if (this.matchesModpack(pack)) {
					matchedCurrent = true;
					this.selectedModpackId = pack.id;
					this.selectedModpackSlug = pack.slug;
					this.selectedModpackName = pack.name;
					this.selectedModpackVersion = pack.version;
					this.selectedModpackFiles.clear();
					if (pack.modFiles != null) {
						this.selectedModpackFiles.addAll(pack.modFiles);
					}
				}
			}
		}
		if (!matchedCurrent && this.hasSelectedModpack()) {
			this.modpackOptions.add(new ModpackOption(
				this.selectedModpackId,
				this.selectedModpackSlug,
				this.selectedModpackName.isEmpty() ? this.selectedModpackId : this.selectedModpackName,
				this.selectedModpackVersion,
				new ArrayList<>(this.selectedModpackFiles),
				true));
		}
	}

	private ModpackOption findSelectedModpackOption() {
		if (!this.hasSelectedModpack()) {
			return ModpackOption.NONE;
		}
		for (ModpackOption opt : this.modpackOptions) {
			if (!opt.isNone && this.matchesOption(opt)) {
				return opt;
			}
		}
		return ModpackOption.NONE;
	}

	private boolean hasSelectedModpack() {
		return !this.selectedModpackId.isEmpty() || !this.selectedModpackName.isEmpty() || !this.selectedModpackSlug.isEmpty();
	}

	private boolean matchesModpack(final WebMods.InstalledModpack pack) {
		if (!this.hasSelectedModpack() || pack == null) {
			return false;
		}
		return (!this.selectedModpackId.isEmpty() && this.selectedModpackId.equalsIgnoreCase(pack.id))
			|| (!this.selectedModpackSlug.isEmpty() && this.selectedModpackSlug.equalsIgnoreCase(pack.slug))
			|| (!this.selectedModpackName.isEmpty() && this.selectedModpackName.equalsIgnoreCase(pack.name));
	}

	private boolean matchesOption(final ModpackOption opt) {
		if (!this.hasSelectedModpack() || opt == null || opt.isNone) {
			return false;
		}
		return (!this.selectedModpackId.isEmpty() && this.selectedModpackId.equalsIgnoreCase(opt.id))
			|| (!this.selectedModpackSlug.isEmpty() && this.selectedModpackSlug.equalsIgnoreCase(opt.slug))
			|| (!this.selectedModpackName.isEmpty() && this.selectedModpackName.equalsIgnoreCase(opt.name));
	}

	private void cycleModpack(final int step) {
		if (this.modpackOptions.size() <= 1 || this.modpackButton == null) {
			return;
		}
		ModpackOption cur = this.modpackButton.getValue();
		int idx = this.modpackOptions.indexOf(cur);
		if (idx < 0) {
			idx = 0;
		}
		int nextIdx = Math.floorMod(idx + step, this.modpackOptions.size());
		ModpackOption next = this.modpackOptions.get(nextIdx);
		this.modpackButton.setValue(next);
		this.onSelectModpack(next);
	}

	private void onSelectModpack(final ModpackOption opt) {
		if (opt == null || opt.isNone) {
			this.selectedModpackId = "";
			this.selectedModpackSlug = "";
			this.selectedModpackName = "";
			this.selectedModpackVersion = "";
			this.selectedModpackFiles.clear();
		} else {
			this.selectedModpackId = opt.id;
			this.selectedModpackSlug = opt.slug;
			this.selectedModpackName = opt.name;
			this.selectedModpackVersion = opt.version;
			this.selectedModpackFiles.clear();
			this.selectedModpackFiles.addAll(opt.modFiles);
		}
		if (this.modList != null) {
			this.modList.rebuild();
		}
		this.updateActionState();
	}

	private void openManageMods() {
		if (this.minecraft != null && this.minecraft.gui != null) {
			this.minecraft.gui.setScreen(ModsScreen.create(this));
		}
	}

	private void enableAllWorldMods() {
		boolean changed = false;
		for (WebMods.InstalledMod mod : WebMods.listMods()) {
			if (mod == null || mod.file == null || mod.file.isEmpty() || WorldModProfile.isNonWorldModding(mod)) {
				continue;
			}
			if (this.isFileInSelectedModpack(mod.file) || this.isWorldModSelected(mod.file)) {
				continue;
			}
			this.selectedWorldModFiles.add(mod.file);
			this.removedMissingModFiles.remove(mod.file);
			changed = true;
		}
		if (changed && this.modList != null) {
			this.modList.rebuild();
		}
		this.updateActionState();
	}

	private void clearAllMods() {
		this.selectedModpackId = "";
		this.selectedModpackSlug = "";
		this.selectedModpackName = "";
		this.selectedModpackVersion = "";
		this.selectedModpackFiles.clear();
		this.selectedWorldModFiles.clear();
		this.originalMissingModIds.clear();
		this.removedMissingModFiles.clear();
		this.orphanWorldModIds.clear();
		if (this.modpackButton != null) {
			this.modpackButton.setValue(ModpackOption.NONE);
		}
		if (this.modList != null) {
			this.modList.rebuild();
		}
		this.updateActionState();
	}

	private void toggleWorldMod(final String filename, final @Nullable String modId) {
		if (filename == null || filename.isEmpty()) {
			return;
		}
		if (this.isFileInSelectedModpack(filename)) {
			return;
		}
		String existingKey = findIgnoreCase(this.selectedWorldModFiles, filename);
		if (existingKey != null) {
			this.selectedWorldModFiles.remove(existingKey);
			if (modId == null || modId.isEmpty()) {
				// Track removed missing file so its matching originalMissingModId is not left orphaned.
				this.removedMissingModFiles.add(existingKey);
			}
		} else {
			this.selectedWorldModFiles.add(filename);
			this.removedMissingModFiles.remove(filename);
			for (String depFile : WebMods.getInstalledRequiredDepKeys(filename)) {
				if (depFile != null && !depFile.isEmpty()
						&& !WorldModProfile.isNonWorldModdingFile(depFile)
						&& !this.isFileInSelectedModpack(depFile)
						&& !this.isWorldModSelected(depFile)) {
					this.selectedWorldModFiles.add(depFile);
					this.removedMissingModFiles.remove(depFile);
				}
			}
		}
		this.updateActionState();
		if (this.modList != null) {
			this.modList.rebuild();
		}
	}

	private void removeOrphanModId(final String modId) {
		if (modId == null || modId.isEmpty()) {
			return;
		}
		String existing = findIgnoreCase(this.orphanWorldModIds, modId);
		if (existing != null) {
			this.orphanWorldModIds.remove(existing);
			this.updateActionState();
			if (this.modList != null) {
				this.modList.rebuild();
			}
		}
	}

	private boolean isWorldModSelected(final String filename) {
		return findIgnoreCase(this.selectedWorldModFiles, filename) != null;
	}

	private boolean isFileInSelectedModpack(final String filename) {
		if (!this.hasSelectedModpack() || filename == null || filename.isEmpty()) {
			return false;
		}
		for (String f : this.selectedModpackFiles) {
			if (filename.equalsIgnoreCase(f)) {
				return true;
			}
		}
		return false;
	}

	private static @Nullable String findIgnoreCase(final Collection<String> items, final String target) {
		for (String item : items) {
			if (item.equalsIgnoreCase(target)) {
				return item;
			}
		}
		return null;
	}

	private WorldModProfile buildDraftProfile() {
		WorldModProfile.Builder b = WorldModProfile.builder();
		if (this.hasSelectedModpack()) {
			b.modpack(
				this.selectedModpackId,
				this.selectedModpackSlug,
				this.selectedModpackName,
				this.selectedModpackVersion,
				this.selectedModpackFiles);
		}
		b.enabledModFiles(this.selectedWorldModFiles);
		Map<String, WebMods.InstalledMod> installedLower = new LinkedHashMap<>();
		for (WebMods.InstalledMod mod : WebMods.listMods()) {
			if (mod != null && mod.file != null) {
				installedLower.put(mod.file.toLowerCase(Locale.ROOT), mod);
			}
		}
		LinkedHashSet<String> derivedIds = new LinkedHashSet<>();
		List<String> stillMissingFiles = new ArrayList<>();
		for (String f : this.selectedWorldModFiles) {
			WebMods.InstalledMod mod = installedLower.get(f.toLowerCase(Locale.ROOT));
			if (mod != null) {
				if (mod.info != null && !mod.info.id.isEmpty()) {
					derivedIds.add(mod.info.id.toLowerCase(Locale.ROOT));
				}
			} else {
				stillMissingFiles.add(f);
			}
		}
		if (!stillMissingFiles.isEmpty()) {
			for (String origId : this.originalMissingModIds) {
				boolean belongsToRemoved = false;
				for (String removed : this.removedMissingModFiles) {
					if (WorldModProfile.filenameMatchesModId(removed, origId)) {
						belongsToRemoved = true;
						break;
					}
				}
				if (!belongsToRemoved) {
					derivedIds.add(origId);
				}
			}
		}
		derivedIds.addAll(this.orphanWorldModIds);
		b.enabledModIds(derivedIds);
		return b.build();
	}

	private void updateActionState() {
		WorldModProfile draft = this.buildDraftProfile();
		if (this.clearButton != null) {
			this.clearButton.active = draft.isModded();
		}
		if (this.enableAllButton != null) {
			boolean anyUnselected = false;
			for (WebMods.InstalledMod mod : WebMods.listMods()) {
				if (mod == null || mod.file == null || mod.file.isEmpty() || WorldModProfile.isNonWorldModding(mod)) {
					continue;
				}
				if (!this.isFileInSelectedModpack(mod.file) && !this.isWorldModSelected(mod.file)) {
					anyUnselected = true;
					break;
				}
			}
			this.enableAllButton.active = anyUnselected;
		}
		if (!draft.isModded()) {
			this.cachedHeaderTitle = this.baseTitle;
		} else if (draft.hasModpack()) {
			this.cachedHeaderTitle = this.baseTitle + " (" + draft.displayModpackName() + ")";
		} else {
			int count = draft.getEffectiveWorldModFiles().size();
			this.cachedHeaderTitle = this.baseTitle + " (" + count + ")";
		}
	}

	private void saveAndClose() {
		WorldModProfile result = this.buildDraftProfile();
		if (this.existingWorldFolder != null && !this.existingWorldFolder.isEmpty()) {
			WorldModProfile.saveForWorld(this.existingWorldFolder, result);
		}
		if (this.onSaveProfile != null) {
			this.onSaveProfile.accept(result);
		}
		if (this.onAfterSave != null) {
			this.onAfterSave.run();
		}
		if (this.minecraft != null && this.minecraft.gui != null) {
			this.minecraft.gui.setScreen(this.parent);
		}
	}

	private void cancelAndClose() {
		if (this.minecraft != null && this.minecraft.gui != null) {
			this.minecraft.gui.setScreen(this.parent);
		}
	}

	@Override
	public void onClose() {
		this.cancelAndClose();
	}

	@Override
	public boolean mouseClicked(final MouseButtonEvent event, final boolean doubleClick) {
		if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT
				&& this.modpackButton != null
				&& this.modpackButton.isVisible()
				&& this.modpackButton.active
				&& this.modpackButton.isMouseOver(event.x(), event.y())) {
			this.cycleModpack(-1);
			if (this.minecraft != null) {
				this.minecraft.getSoundManager().play(
					SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK));
			}
			return true;
		}
		return super.mouseClicked(event, doubleClick);
	}

	@Override
	public boolean keyPressed(final KeyEvent event) {
		if (event.key() == InputConstants.KEY_ESCAPE) {
			this.cancelAndClose();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public void extractRenderState(final GuiGraphicsExtractor graphics) {
		super.extractRenderState(graphics);
		int maxLineW = Math.max(120, this.width - 24);
		graphics.centeredText(this.font, this.fitText(this.cachedHeaderTitle, maxLineW), this.width / 2, 8, COLOR_WHITE);
	}

	private boolean matchesSearch(final String name, final String id, final String file, final String desc) {
		String q = this.searchQuery.trim().toLowerCase(Locale.ROOT);
		if (q.isEmpty()) {
			return true;
		}
		return (name != null && name.toLowerCase(Locale.ROOT).contains(q))
			|| (id != null && id.toLowerCase(Locale.ROOT).contains(q))
			|| (file != null && file.toLowerCase(Locale.ROOT).contains(q))
			|| (desc != null && desc.toLowerCase(Locale.ROOT).contains(q));
	}

	private String fitText(final String text, final int maxWidth) {
		if (text == null || text.isEmpty() || maxWidth <= 0) {
			return "";
		}
		if (this.font == null || this.font.width(text) <= maxWidth) {
			return text;
		}
		int ellipsisW = this.font.width("...");
		if (maxWidth <= ellipsisW) {
			return this.font.plainSubstrByWidth(text, maxWidth);
		}
		return this.font.plainSubstrByWidth(text, maxWidth - ellipsisW) + "...";
	}

	private static final class ModpackOption {
		static final ModpackOption NONE = new ModpackOption("", "", "None", "", Collections.emptyList(), false);

		final boolean isNone;
		final String id;
		final String slug;
		final String name;
		final String version;
		final List<String> modFiles;
		final boolean missing;

		ModpackOption(final String id, final String slug, final String name, final String version,
				final List<String> modFiles, final boolean missing) {
			this.isNone = id.isEmpty() && slug.isEmpty() && "None".equals(name);
			this.id = id;
			this.slug = slug;
			this.name = name;
			this.version = version;
			this.modFiles = modFiles == null ? Collections.emptyList() : modFiles;
			this.missing = missing;
		}

		static ModpackOption fromInstalled(final WebMods.InstalledModpack pack) {
			String label = (pack.name == null || pack.name.isEmpty()) ? pack.slug : pack.name;
			if (label == null || label.isEmpty()) {
				label = pack.id;
			}
			return new ModpackOption(
				pack.id == null ? "" : pack.id,
				pack.slug == null ? "" : pack.slug,
				label,
				pack.version == null ? "" : pack.version,
				pack.modFiles == null ? Collections.emptyList() : new ArrayList<>(pack.modFiles),
				false);
		}

		String tooltip() {
			if (this.isNone) {
				return "No modpack";
			}
			StringBuilder sb = new StringBuilder(this.name);
			if (!this.version.isEmpty()) {
				sb.append(" (").append(this.version).append(')');
			}
			if (this.missing) {
				sb.append(" - Missing");
			} else if (!this.modFiles.isEmpty()) {
				sb.append(" - ").append(this.modFiles.size())
					.append(this.modFiles.size() == 1 ? " mod" : " mods");
			}
			return sb.toString();
		}
	}

	private enum RowKind {
		EMPTY_NOTE,
		WORLD_MOD,
		MISSING_WORLD_MOD,
		MISSING_ORPHAN_ID
	}

	private final class WorldModList extends ObjectSelectionList<WorldModList.Entry> {
		WorldModList(final Minecraft minecraft, final int width, final int height, final int y) {
			super(minecraft, width, height, y, ROW_H);
			this.centerListVertically = false;
		}

		@Override
		public int getRowWidth() {
			return Math.min(Math.max(230, WorldModsScreen.this.width - 32), 380);
		}

		void rebuild() {
			double prevScroll = this.scrollAmount();
			Entry prevSelected = this.getSelected();
			String prevSelectedKey = prevSelected == null ? null : prevSelected.selectionKey();
			this.clearEntries();

			List<WebMods.InstalledMod> worldMods = new ArrayList<>();
			Map<String, WebMods.InstalledMod> installedLower = new LinkedHashMap<>();
			for (WebMods.InstalledMod mod : WebMods.listMods()) {
				if (mod == null || mod.file == null || mod.file.isEmpty()) {
					continue;
				}
				installedLower.put(mod.file.toLowerCase(Locale.ROOT), mod);
				if (!WorldModProfile.isNonWorldModding(mod)) {
					worldMods.add(mod);
				}
			}
			Comparator<WebMods.InstalledMod> byName = (a, b) -> {
				String na = (a.info != null && !a.info.name.isEmpty()) ? a.info.name : a.file;
				String nb = (b.info != null && !b.info.name.isEmpty()) ? b.info.name : b.file;
				return na.compareToIgnoreCase(nb);
			};
			worldMods.sort(byName);

			int rowsAdded = 0;

			// Missing world mods first so they can be removed with 1 click
			Set<String> shownMissing = new HashSet<>();
			for (String file : WorldModsScreen.this.selectedWorldModFiles) {
				String low = file.toLowerCase(Locale.ROOT);
				if (!installedLower.containsKey(low) && shownMissing.add(low)
						&& WorldModsScreen.this.matchesSearch(file, "", file, "missing")) {
					this.addEntry(this.missingWorldModEntry(file));
					rowsAdded++;
				}
			}
			for (String orphanId : WorldModsScreen.this.orphanWorldModIds) {
				if (WorldModsScreen.this.matchesSearch(orphanId, orphanId, orphanId, "missing")) {
					this.addEntry(this.missingOrphanIdEntry(orphanId));
					rowsAdded++;
				}
			}

			// Installed world-affecting mods (client-only mods stay out of the way!)
			for (WebMods.InstalledMod mod : worldMods) {
				String name = (mod.info != null && !mod.info.name.isEmpty()) ? mod.info.name : mod.file;
				String id = mod.info != null ? mod.info.id : "";
				String desc = mod.info != null ? mod.info.description : "";
				if (!WorldModsScreen.this.matchesSearch(name, id, mod.file, desc)) {
					continue;
				}
				this.addEntry(this.worldModEntry(mod));
				rowsAdded++;
			}

			if (rowsAdded == 0) {
				String q = WorldModsScreen.this.searchQuery.trim();
				if (!q.isEmpty()) {
					this.addEntry(this.emptyNoteEntry("No mods match \"" + q + "\".", "", COLOR_MUTED));
				} else if (WorldModsScreen.this.hasSelectedModpack()) {
					int n = WorldModsScreen.this.selectedModpackFiles.size();
					String msg = n > 0
						? "Modpack active (" + n + (n == 1 ? " mod" : " mods") + " included)."
						: "Modpack active.";
					this.addEntry(this.emptyNoteEntry(msg, "", COLOR_PURPLE));
				} else {
					this.addEntry(this.emptyNoteEntry(
						"No world mods installed.",
						"Click 'Get Mods' to browse Modrinth.",
						COLOR_LIGHT_GRAY));
				}
			}

			Entry restoredSelection = null;
			if (prevSelectedKey != null) {
				for (Entry entry : this.children()) {
					if (prevSelectedKey.equals(entry.selectionKey())) {
						restoredSelection = entry;
						break;
					}
				}
			}
			this.setSelected(restoredSelection);
			this.setScrollAmount(Math.min(prevScroll, this.maxScrollAmount()));
		}

		@Override
		public void setSelected(final @Nullable Entry selected) {
			if (selected != null && selected.kind == RowKind.EMPTY_NOTE) {
				super.setSelected(null);
			} else {
				super.setSelected(selected);
			}
		}

		private Entry emptyNoteEntry(final String title, final String subtitle, final int color) {
			return new Entry(RowKind.EMPTY_NOTE, null, title, subtitle, color);
		}

		private Entry worldModEntry(final WebMods.InstalledMod mod) {
			String name = (mod.info != null && !mod.info.name.isEmpty()) ? mod.info.name : mod.file;
			String ver = (mod.info != null && !mod.info.version.isEmpty()) ? " " + mod.info.version : "";
			String desc = (mod.info != null && !mod.info.description.isEmpty())
				? mod.info.description
				: mod.file;
			return new Entry(RowKind.WORLD_MOD, mod, name + ver, desc, COLOR_WHITE);
		}

		private Entry missingWorldModEntry(final String filename) {
			return new Entry(RowKind.MISSING_WORLD_MOD, null, filename, "Not installed", COLOR_SOFT_RED);
		}

		private Entry missingOrphanIdEntry(final String modId) {
			return new Entry(RowKind.MISSING_ORPHAN_ID, null, modId, "Not installed", COLOR_SOFT_RED);
		}

		final class Entry extends ObjectSelectionList.Entry<Entry> {
			final RowKind kind;
			final WebMods.@Nullable InstalledMod mod;
			final String title;
			final String subtitle;
			final int accentColor;

			Entry(final RowKind kind, final WebMods.@Nullable InstalledMod mod,
					final String title, final String subtitle, final int accentColor) {
				this.kind = kind;
				this.mod = mod;
				this.title = title;
				this.subtitle = subtitle;
				this.accentColor = accentColor;
			}

			@Nullable String selectionKey() {
				if (this.kind == RowKind.EMPTY_NOTE) {
					return null;
				}
				return this.kind.name() + ":" + (this.mod != null ? this.mod.file : this.title);
			}

			@Override
			public void extractContent(final GuiGraphicsExtractor graphics, final boolean hovered) {
				int mouseX = graphics.mouseX();
				int mouseY = graphics.mouseY();
				int x = this.getContentX();
				int y = this.getContentY();
				int w = this.getContentWidth();
				int h = this.getContentHeight();

				if (this.kind == RowKind.EMPTY_NOTE) {
					int cx = x + w / 2;
					if (this.subtitle.isEmpty()) {
						graphics.centeredText(
							WorldModsScreen.this.font,
							WorldModsScreen.this.fitText(this.title, w - 8),
							cx,
							y + (h - 8) / 2,
							this.accentColor);
					} else {
						graphics.centeredText(
							WorldModsScreen.this.font,
							WorldModsScreen.this.fitText(this.title, w - 8),
							cx,
							y + 4,
							this.accentColor);
						graphics.centeredText(
							WorldModsScreen.this.font,
							WorldModsScreen.this.fitText(this.subtitle, w - 8),
							cx,
							y + 15,
							COLOR_MUTED);
					}
					return;
				}

				String filename = this.mod != null ? this.mod.file : this.title;
				boolean missing = this.kind == RowKind.MISSING_WORLD_MOD || this.kind == RowKind.MISSING_ORPHAN_ID;
				boolean inPack = !missing && WorldModsScreen.this.isFileInSelectedModpack(filename);
				boolean enabled = inPack || (!missing && WorldModsScreen.this.isWorldModSelected(filename));

				// Clean card background + left accent bar
				int cardTop = y + 1;
				int cardBot = y + h - 1;
				int cardBg;
				int barColor;
				if (missing) {
					cardBg = hovered ? 0x88541C1C : 0x623B1616;
					barColor = COLOR_SOFT_RED;
				} else if (inPack) {
					cardBg = 0x62261640;
					barColor = COLOR_PURPLE;
				} else if (enabled) {
					cardBg = hovered ? 0x881E5228 : 0x6216381D;
					barColor = COLOR_GREEN;
				} else {
					cardBg = hovered ? 0x58363636 : 0x38000000;
					barColor = 0;
				}
				graphics.fill(x, cardTop, x + w, cardBot, cardBg);
				if (barColor != 0) {
					graphics.fill(x, cardTop, x + 3, cardBot, barColor);
				}

				// Right-aligned status toggle pill
				String pillText;
				int pillBg;
				int pillFg;
				int pillW;
				if (missing) {
					pillText = "REMOVE";
					pillBg = hovered ? 0xFFB02A2A : 0xFF8E2424;
					pillFg = 0xFFFFE0E0;
					pillW = 48;
				} else if (inPack) {
					pillText = "PACK";
					pillBg = 0xFF6A2FA8;
					pillFg = 0xFFF3E5FF;
					pillW = 40;
				} else if (enabled) {
					pillText = "ON";
					pillBg = hovered ? 0xFF38943D : 0xFF2E7D32;
					pillFg = COLOR_WHITE;
					pillW = 36;
				} else {
					pillText = "OFF";
					pillBg = hovered ? 0xFF4A4A4A : 0xFF333333;
					pillFg = COLOR_LIGHT_GRAY;
					pillW = 36;
				}
				int pillH = 14;
				int pillX = x + w - pillW - 5;
				int pillY = y + (h - pillH) / 2;
				graphics.fill(pillX, pillY, pillX + pillW, pillY + pillH, pillBg);
				graphics.centeredText(WorldModsScreen.this.font, pillText, pillX + pillW / 2, pillY + 3, pillFg);

				// Title + compact subtitle
				int textX = x + 8;
				int textMaxW = Math.max(40, pillX - textX - 6);
				int titleColor = missing ? COLOR_SOFT_RED : (enabled ? COLOR_WHITE : COLOR_LIGHT_GRAY);
				String fittedTitle = WorldModsScreen.this.fitText(this.title, textMaxW);
				graphics.text(WorldModsScreen.this.font, fittedTitle, textX, y + 4, titleColor);

				String fittedSub = WorldModsScreen.this.fitText(this.subtitle, textMaxW);
				graphics.text(WorldModsScreen.this.font, fittedSub, textX, y + 15, COLOR_MUTED);

				if (hovered && (!fittedTitle.equals(this.title) || !fittedSub.equals(this.subtitle) || missing)) {
					String tip = this.title + "\n" + this.subtitle;
					graphics.setTooltipForNextFrame(
						WorldModsScreen.this.font.split(Component.literal(tip), 220),
						mouseX,
						mouseY);
				}
			}

			@Override
			public boolean mouseClicked(final MouseButtonEvent event, final boolean doubleClick) {
				if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
					return false;
				}
				return this.activateRow();
			}

			@Override
			public boolean keyPressed(final KeyEvent event) {
				if (event.isSelection() || event.key() == InputConstants.KEY_SPACE) {
					return this.activateRow();
				}
				return super.keyPressed(event);
			}

			private boolean activateRow() {
				if (this.kind == RowKind.MISSING_ORPHAN_ID) {
					WorldModsScreen.this.removeOrphanModId(this.title);
					this.playClick();
					return true;
				}
				if (this.kind == RowKind.WORLD_MOD || this.kind == RowKind.MISSING_WORLD_MOD) {
					String filename = this.mod != null ? this.mod.file : this.title;
					String modId = (this.mod != null && this.mod.info != null) ? this.mod.info.id : "";
					if (!WorldModsScreen.this.isFileInSelectedModpack(filename)) {
						WorldModsScreen.this.toggleWorldMod(filename, modId);
						this.playClick();
					}
					return true;
				}
				return false;
			}

			private void playClick() {
				if (WorldModsScreen.this.minecraft != null) {
					WorldModsScreen.this.minecraft.getSoundManager().play(
						SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK));
				}
			}

			@Override
			public Component getNarration() {
				return Component.literal(this.title);
			}
		}
	}
}
