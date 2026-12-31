package net.minecraft.client.web.mods;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.TabButton;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.components.tabs.MenuTabBar;
import net.minecraft.client.gui.components.tabs.Tab;
import net.minecraft.client.gui.components.tabs.TabManager;
import net.minecraft.client.gui.layouts.FrameLayout;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.Layout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.client.resources.metadata.gui.GuiMetadataSection;
import net.minecraft.client.resources.metadata.gui.GuiSpriteScaling;
import net.minecraft.client.resources.model.sprite.AtlasManager;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.web.WebSaves;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.AtlasIds;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.CommonColors;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.jspecify.annotations.Nullable;
import org.teavm.jso.typedarrays.Float64Array;

/**
 * Authentic Minecraft Mods Manager &amp; Modrinth Browser screen built on vanilla
 * {@link HeaderAndFooterLayout}, {@link MenuTabBar}, and {@link ObjectSelectionList}.
 * Enable/disable toggles are staged in memory with zero stutter and applied once on Done/Esc.
 */
public class ModsScreen extends Screen {
	private static final Component TITLE = Component.literal("Mods");
	private static final Component INSTALLED_SEARCH_HINT =
		Component.literal("Search installed mods...").withStyle(EditBox.SEARCH_HINT_STYLE);
	private static final Component MODRINTH_SEARCH_HINT =
		Component.literal("Search Modrinth mods or paste URL...").withStyle(EditBox.SEARCH_HINT_STYLE);
	private static final Component MODPACKS_SEARCH_HINT =
		Component.literal("Search Modrinth modpacks or paste URL...").withStyle(EditBox.SEARCH_HINT_STYLE);
	private static final String EMPTY_HINT =
		"Drop a .jar, .mrpack, .js, or .mcmod.zip here, or browse Modrinth";
	private static final String EMPTY_HINT_LINE_1 = "Drop a .jar, .mrpack, .js, or .mcmod.zip here";
	private static final String EMPTY_HINT_LINE_2 = "or switch to Browse Mods / Modpacks above";

	// Verified RGBA vanilla pack fallback icon (present in site/assets_index.json.gz)
	private static final Identifier DEFAULT_MOD_ICON =
		Identifier.withDefaultNamespace("textures/misc/unknown_pack.png");

	private static final int TAB_INSTALLED = 0;
	private static final int TAB_MODRINTH = 1;
	private static final int TAB_MODPACKS = 2;

	private static final int HEADER_H = 52;
	private static final int FOOTER_H_INSTALLED = 66;
	private static final int FOOTER_H_MODRINTH = 48;
	private static final int PAGE_SIZE = 20;

	private static final int COLOR_WHITE = CommonColors.WHITE;
	private static final int COLOR_TEXT_GRAY = CommonColors.TEXT_GRAY;
	private static final int COLOR_LIGHT_GRAY = CommonColors.LIGHT_GRAY;
	private static final int COLOR_MUTED = CommonColors.GRAY;
	private static final int COLOR_SUCCESS = 0xFF55FF55;
	private static final int COLOR_ACTIVE_SOFT = 0xFF7CE88C;
	private static final int COLOR_AMBER = 0xFFFFAA00;
	private static final int COLOR_AQUA = 0xFF55FFFF;
	private static final int COLOR_ERROR = CommonColors.SOFT_RED;

	// Lazy bounded LRU cache for 32x32 mod icons extracted from installed JARs
	private static final int MAX_MOD_ICONS = 64;
	private static final int MAX_ICON_BYTES = 2 * 1024 * 1024;
	private static final Map<Identifier, TextureResources> MOD_ICON_RESOURCES = new HashMap<>();
	private static final Map<String, Identifier> MOD_ICON_CACHE = new LinkedHashMap<>(32, 0.75F, true) {
		@Override
		protected boolean removeEldestEntry(final Map.Entry<String, Identifier> eldest) {
			if (this.size() > MAX_MOD_ICONS) {
				Identifier evicted = eldest.getValue();
				if (evicted != null && !DEFAULT_MOD_ICON.equals(evicted)) {
					Minecraft mc = Minecraft.getInstance();
					if (mc != null && mc.getTextureManager() != null) {
						try {
							mc.getTextureManager().release(evicted);
						} catch (Throwable ignored) {
						}
					}
					TextureResources res = MOD_ICON_RESOURCES.remove(evicted);
					if (res != null) {
						try {
							res.close();
						} catch (Throwable ignored) {
						}
					}
				}
				return true;
			}
			return false;
		}
	};
	private static final Set<String> MOD_ICON_TRIED = new HashSet<>();

	private enum InstalledFilter {
		ALL("All"),
		ENABLED("Enabled"),
		DISABLED("Disabled");

		final String label;

		InstalledFilter(final String label) {
			this.label = label;
		}
	}

	private enum SortMode {
		DOWNLOADS("downloads", "Downloads"),
		RELEVANCE("relevance", "Relevance"),
		UPDATED("updated", "Updated"),
		NEWEST("newest", "Newest");

		final String key;
		final String label;

		SortMode(final String key, final String label) {
			this.key = key;
			this.label = label;
		}
	}

	private enum BrowseFilter {
		COMPAT("Compat", "compatible", "any"),
		MC_TARGET(ModrinthClient.TARGET_MC_LABEL, "compatible", ModrinthClient.TARGET_MC_VERSION),
		ALL("All", "all", "any");

		final String label;
		final String loader;
		final String mcVersion;

		BrowseFilter(final String label, final String loader, final String mcVersion) {
			this.label = label;
			this.loader = loader;
			this.mcVersion = mcVersion;
		}
	}

	private enum BrowseCategory {
		ALL("", "Category"),
		OPTIMIZATION("optimization", "Optimize"),
		UTILITY("utility", "Utility"),
		WORLDGEN("worldgen", "Worldgen"),
		LIBRARY("library", "Library"),
		TECHNOLOGY("technology", "Tech"),
		MAGIC("magic", "Magic"),
		DECORATION("decoration", "Decor"),
		ADVENTURE("adventure", "Adventure"),
		EQUIPMENT("equipment", "Gear"),
		LIGHTWEIGHT("lightweight", "Light"),
		MULTIPLAYER("multiplayer", "Multi"),
		CHALLENGING("challenging", "Hard"),
		KITCHEN_SINK("kitchen-sink", "Kitchen"),
		QUESTS("quests", "Quests");

		static final BrowseCategory[] MOD_VALUES = {
			ALL, OPTIMIZATION, UTILITY, WORLDGEN, LIBRARY, TECHNOLOGY, MAGIC, DECORATION, ADVENTURE, EQUIPMENT
		};
		static final BrowseCategory[] PACK_VALUES = {
			ALL, OPTIMIZATION, ADVENTURE, LIGHTWEIGHT, MULTIPLAYER, MAGIC, TECHNOLOGY, CHALLENGING, KITCHEN_SINK, QUESTS
		};

		final String key;
		final String label;

		BrowseCategory(final String key, final String label) {
			this.key = key;
			this.label = label;
		}
	}

	private static final class BrowseState {
		final String projectType;
		final String itemNounPlural;
		String searchQuery = "";
		String lastSearchedQuery = "";
		BrowseCategory category = BrowseCategory.ALL;
		BrowseFilter filterMode = BrowseFilter.COMPAT;
		SortMode sortMode = SortMode.DOWNLOADS;
		boolean userPinnedSort;
		int activeSearchGen;
		final List<ModrinthClient.ProjectHit> hits = new ArrayList<>();
		int totalHits;
		int nextOffset;
		boolean hasMore;
		boolean loading;
		boolean loadingMore;
		boolean loadMoreFailed;
		boolean lastSearchFailed;
		boolean initialized;
		String fallbackNote = "";
		String status = "";
		int statusColor = COLOR_MUTED;

		BrowseState(final String projectType, final String itemNounPlural) {
			this.projectType = projectType;
			this.itemNounPlural = itemNounPlural;
		}
	}

	private final Screen lastScreen;
	private HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, HEADER_H, FOOTER_H_INSTALLED);

	// Vanilla MenuTabBar navigation
	private int activeTab = TAB_INSTALLED;
	private boolean initializingTabs;
	private @Nullable MenuTabBar tabNavigationBar;
	private @Nullable Tab installedTabDef;
	private @Nullable Tab modrinthTabDef;
	private @Nullable Tab modpacksTabDef;

	// Installed tab state (removals & enable/disable toggles staged here and committed atomically on Done)
	private final Map<String, Boolean> pendingEnabled = new LinkedHashMap<>();
	private final Set<String> pendingRemovals = new LinkedHashSet<>();
	private final Set<String> pendingModpackRemovals = new LinkedHashSet<>();
	private final Set<String> packAutoStagedRemovals = new LinkedHashSet<>();
	private int pendingStateRev;
	private @Nullable String selectedModFile;
	private @Nullable String selectedModpackKey;
	private String installedFilterQuery = "";
	private InstalledFilter installedFilterMode = InstalledFilter.ALL;
	private @Nullable EditBox installedSearchBox;
	private @Nullable CycleButton<InstalledFilter> installedFilterButton;
	private @Nullable ModList modList;
	private @Nullable Button toggleButton;
	private @Nullable Button configureButton;
	private @Nullable Button removeButton;
	private @Nullable Button addModButton;
	private @Nullable Button actionButton;
	private @Nullable Button doneButton;
	private @Nullable String transientStatus;
	private final Runnable liveListener = this::onLiveUpdate;
	private boolean resolvingDependencies;
	private int lastModListCount = -1;
	private String lastModListSignature = "";
	private int diagnosticsRefreshTicks;
	private @Nullable String hoveredErrorTooltip;

	// Modrinth Browse Mods & Modpacks tab state (independent state persisted across tab switches & resizes)
	private final BrowseState modsBrowse = new BrowseState("mod", "mods");
	private final BrowseState packsBrowse = new BrowseState("modpack", "modpacks");
	private @Nullable EditBox searchBox;
	private @Nullable CycleButton<BrowseCategory> browseCategoryButton;
	private @Nullable CycleButton<BrowseFilter> browseFilterButton;
	private @Nullable CycleButton<SortMode> sortButton;
	private @Nullable ModrinthList modrinthList;
	private @Nullable Button mrInstallButton;
	private @Nullable Button mrDetailsButton;
	private @Nullable Button mrAddPackButton;
	private @Nullable Button mrRefreshButton;
	private @Nullable Button mrDoneButton;

	private int searchDebounceTicks = -1;
	private boolean mrInstalling;
	private int mrProgressLoaded;
	private int mrProgressTotal;
	private String mrInstallingTitle = "";
	private String mrInstallStatus = "";
	private int mrInstallStatusColor = COLOR_AQUA;

	public ModsScreen(final Screen lastScreen, final Options options) {
		super(TITLE);
		this.lastScreen = lastScreen;
		this.engineReloadNeededAtOpen = WebMods.engineNeedsReloadNow();
	}

	/** Whether Java mods were already waiting for a reload when this screen was opened: it is asked about once. */
	private final boolean engineReloadNeededAtOpen;

	/** Convenience factory matching {@code Function<Screen, Screen>} title-screen hooks. */
	public static ModsScreen create(final Screen lastScreen) {
		return new ModsScreen(lastScreen, Minecraft.getInstance().options);
	}

	private boolean isBrowseTab() {
		return this.activeTab == TAB_MODRINTH || this.activeTab == TAB_MODPACKS;
	}

	private BrowseState activeBrowse() {
		return this.activeTab == TAB_MODPACKS ? this.packsBrowse : this.modsBrowse;
	}

	@Override
	protected void init() {
		int footerH = this.activeTab == TAB_INSTALLED ? FOOTER_H_INSTALLED : FOOTER_H_MODRINTH;
		this.layout = new HeaderAndFooterLayout(this, HEADER_H, footerH);

		this.installedSearchBox = null;
		this.installedFilterButton = null;
		this.modList = null;
		this.toggleButton = null;
		this.configureButton = null;
		this.removeButton = null;
		this.addModButton = null;
		this.actionButton = null;
		this.doneButton = null;
		this.searchBox = null;
		this.browseCategoryButton = null;
		this.browseFilterButton = null;
		this.sortButton = null;
		this.modrinthList = null;
		this.mrInstallButton = null;
		this.mrDetailsButton = null;
		this.mrAddPackButton = null;
		this.mrRefreshButton = null;
		this.mrDoneButton = null;

		int installedCount = WebMods.listMods().size();
		this.installedTabDef = new StubTab();
		this.modrinthTabDef = new StubTab();
		this.modpacksTabDef = new StubTab();
		TabManager tabManager = new TabManager(
			w -> {},
			w -> {},
			tab -> this.onTabSelected(tab),
			tab -> {});
		this.tabNavigationBar = MenuTabBar.builder(tabManager, this.width)
			.addTab(Component.literal("Installed (" + installedCount + ")"), this.installedTabDef)
			.addTab(Component.literal("Browse Mods"), this.modrinthTabDef)
			.addTab(Component.literal("Modpacks"), this.modpacksTabDef)
			.build();
		this.addRenderableWidget(this.tabNavigationBar);

		this.initializingTabs = true;
		try {
			this.tabNavigationBar.selectTab(this.activeTab, false);
		} finally {
			this.initializingTabs = false;
		}

		if (this.activeTab == TAB_INSTALLED) {
			this.initInstalledTab();
		} else {
			this.initModrinthTab();
		}

		this.layout.visitWidgets(this::addRenderableWidget);
		this.repositionElements();
	}

	private void initInstalledTab() {
		WebMods.refreshJvmDiagnostics();

		int barW = this.toolbarWidth();
		int filterW = Math.min(104, Math.max(76, barW / 3));
		int gap = 6;
		int searchW = Math.max(100, barW - filterW - gap);

		LinearLayout toolbar = this.layout.addToHeader(
			LinearLayout.horizontal().spacing(gap),
			s -> s.paddingTop(24).alignVerticallyMiddle());
		this.installedSearchBox = toolbar.addChild(
			new EditBox(this.font, 0, 0, searchW, 20, Component.literal("Search Installed Mods")));
		this.installedSearchBox.setMaxLength(100);
		this.installedSearchBox.setValue(this.installedFilterQuery);
		this.installedSearchBox.setHint(INSTALLED_SEARCH_HINT);
		this.installedSearchBox.setResponder(this::onInstalledFilterChanged);

		this.installedFilterButton = toolbar.addChild(
			CycleButton.<InstalledFilter>builder(m -> Component.literal(m.label), this.installedFilterMode)
				.withValues(InstalledFilter.values())
				.create(0, 0, filterW, 20, Component.literal("Show"), (b, v) -> {
					this.installedFilterMode = v;
					if (this.modList != null) {
						WebMods.InstalledMod cur = this.selectedMod();
						this.modList.reload(cur != null ? cur.file : null);
					}
					this.updateButtons();
				}));

		this.modList = this.layout.addToContents(
			new ModList(this.minecraft, this.width, this.layout.getContentHeight(), this.layout.getHeaderHeight()));

		int btnGap = 8;
		int bw = Math.min(100, Math.max(64, (this.width - 32) / 3));

		LinearLayout footer = this.layout.addToFooter(
			LinearLayout.vertical().spacing(4),
			s -> s.paddingTop(14).alignHorizontallyCenter());
		footer.defaultCellSetting().alignHorizontallyCenter();

		LinearLayout row1 = footer.addChild(LinearLayout.horizontal().spacing(btnGap));
		this.toggleButton = row1.addChild(
			Button.builder(Component.literal("Disable"), b -> this.toggleSelectedMod())
				.width(bw).build());
		this.configureButton = row1.addChild(
			Button.builder(Component.literal("Configure..."), b -> this.configureSelectedMod())
				.width(bw).build());
		this.removeButton = row1.addChild(
			Button.builder(Component.literal("Remove"), b -> this.removeSelectedMod())
				.width(bw).build());

		LinearLayout row2 = footer.addChild(LinearLayout.horizontal().spacing(btnGap));
		this.addModButton = row2.addChild(
			Button.builder(Component.literal("Add Mod..."), b -> this.chooseMod())
				.width(bw).build());
		this.actionButton = row2.addChild(
			Button.builder(Component.literal("Extract Pack"), b -> this.onActionButton())
				.width(bw).build());
		this.doneButton = row2.addChild(
			Button.builder(CommonComponents.GUI_DONE, b -> this.commitAndClose())
				.width(bw).build());

		this.updateButtons();
	}

	private void initModrinthTab() {
		BrowseState state = this.activeBrowse();
		boolean isPacks = this.activeTab == TAB_MODPACKS;
		int barW = this.toolbarWidth();
		int gap = 4;
		int catW = Math.min(70, Math.max(52, barW / 5));
		int filterW = Math.min(62, Math.max(48, barW / 6));
		int sortW = Math.min(72, Math.max(56, barW / 5));
		int searchW = Math.max(72, barW - catW - filterW - sortW - gap * 3);

		LinearLayout toolbar = this.layout.addToHeader(
			LinearLayout.horizontal().spacing(gap),
			s -> s.paddingTop(24).alignVerticallyMiddle());
		this.searchBox = toolbar.addChild(
			new EditBox(this.font, 0, 0, searchW, 20, Component.literal(isPacks ? "Search Modpacks" : "Search Modrinth")));
		this.searchBox.setMaxLength(160);
		this.searchBox.setValue(state.searchQuery);
		this.searchBox.setHint(isPacks ? MODPACKS_SEARCH_HINT : MODRINTH_SEARCH_HINT);
		this.searchBox.setResponder(this::onSearchInputChanged);

		BrowseCategory[] allowedCats = isPacks ? BrowseCategory.PACK_VALUES : BrowseCategory.MOD_VALUES;
		this.browseCategoryButton = toolbar.addChild(
			CycleButton.<BrowseCategory>builder(c -> Component.literal(c.label), state.category)
				.withValues(allowedCats)
				.displayOnlyValue()
				.create(0, 0, catW, 20, Component.literal("Category"), (b, val) -> {
					BrowseState st = this.activeBrowse();
					st.category = val;
					this.startModrinthSearch(false, false);
				}));

		this.browseFilterButton = toolbar.addChild(
			CycleButton.<BrowseFilter>builder(f -> Component.literal(f.label), state.filterMode)
				.withValues(BrowseFilter.values())
				.displayOnlyValue()
				.create(0, 0, filterW, 20, Component.literal("Filter"), (b, val) -> {
					BrowseState st = this.activeBrowse();
					st.filterMode = val;
					this.startModrinthSearch(false, false);
				}));

		this.sortButton = toolbar.addChild(
			CycleButton.<SortMode>builder(m -> Component.literal(m.label), state.sortMode)
				.withValues(SortMode.values())
				.displayOnlyValue()
				.create(0, 0, sortW, 20, Component.literal("Sort"), (b, val) -> {
					BrowseState st = this.activeBrowse();
					st.sortMode = val;
					st.userPinnedSort = true;
					this.startModrinthSearch(false, false);
				}));

		this.modrinthList = this.layout.addToContents(
			new ModrinthList(this.minecraft, this.width, this.layout.getContentHeight(), this.layout.getHeaderHeight()));

		int btnGap = isPacks ? 6 : 8;
		int bw = isPacks
			? Math.min(82, Math.max(48, (this.width - 44) / 5))
			: Math.min(92, Math.max(58, (this.width - 40) / 4));
		LinearLayout footer = this.layout.addToFooter(
			LinearLayout.horizontal().spacing(btnGap),
			s -> s.paddingTop(18).alignHorizontallyCenter());

		this.mrInstallButton = footer.addChild(
			Button.builder(Component.literal("Install"), b -> this.quickInstallHit(this.selectedHit()))
				.width(bw).build());
		this.mrDetailsButton = footer.addChild(
			Button.builder(Component.literal("Details..."), b -> this.openSelectedDetails())
				.width(bw).build());
		if (isPacks) {
			this.mrAddPackButton = footer.addChild(
				Button.builder(Component.literal("Add .mrpack"), b -> this.chooseMod())
					.width(bw).build());
		}
		this.mrRefreshButton = footer.addChild(
			Button.builder(Component.literal("Refresh"), b -> {
				ModrinthClient.clearFailedThumbnails();
				ModrinthClient.clearSearchCache();
				this.startModrinthSearch(false, true);
			}).width(bw).build());
		this.mrDoneButton = footer.addChild(
			Button.builder(CommonComponents.GUI_DONE, b -> this.commitAndClose())
				.width(bw).build());

		if (!state.initialized
				|| !state.searchQuery.trim().equals(state.lastSearchedQuery)
				|| (state.hits.isEmpty() && state.lastSearchFailed)) {
			state.initialized = true;
			this.startModrinthSearch(false, false);
		} else {
			this.modrinthList.rebuildFromState(false);
		}
		this.updateModrinthButtons();
	}

	private int toolbarWidth() {
		return Math.min(Math.max(200, this.width - 36), 380);
	}

	@Override
	protected void repositionElements() {
		if (this.tabNavigationBar != null) {
			this.tabNavigationBar.arrangeElements(this.width);
		}
		int barW = this.toolbarWidth();
		if (this.installedSearchBox != null && this.installedFilterButton != null) {
			int filterW = Math.min(104, Math.max(76, barW / 3));
			this.installedFilterButton.setWidth(filterW);
			this.installedSearchBox.setWidth(Math.max(100, barW - filterW - 6));
		}
		if (this.searchBox != null && this.browseCategoryButton != null && this.browseFilterButton != null && this.sortButton != null) {
			int gap = 4;
			int catW = Math.min(70, Math.max(52, barW / 5));
			int filterW = Math.min(62, Math.max(48, barW / 6));
			int sortW = Math.min(72, Math.max(56, barW / 5));
			this.browseCategoryButton.setWidth(catW);
			this.browseFilterButton.setWidth(filterW);
			this.sortButton.setWidth(sortW);
			this.searchBox.setWidth(Math.max(72, barW - catW - filterW - sortW - gap * 3));
		}
		int bw3 = Math.min(100, Math.max(64, (this.width - 32) / 3));
		if (this.toggleButton != null) this.toggleButton.setWidth(bw3);
		if (this.configureButton != null) this.configureButton.setWidth(bw3);
		if (this.removeButton != null) this.removeButton.setWidth(bw3);
		if (this.addModButton != null) this.addModButton.setWidth(bw3);
		if (this.actionButton != null) this.actionButton.setWidth(bw3);
		if (this.doneButton != null) this.doneButton.setWidth(bw3);

		int bwBrowse = this.mrAddPackButton != null
			? Math.min(82, Math.max(48, (this.width - 44) / 5))
			: Math.min(92, Math.max(58, (this.width - 40) / 4));
		if (this.mrInstallButton != null) this.mrInstallButton.setWidth(bwBrowse);
		if (this.mrDetailsButton != null) this.mrDetailsButton.setWidth(bwBrowse);
		if (this.mrAddPackButton != null) this.mrAddPackButton.setWidth(bwBrowse);
		if (this.mrRefreshButton != null) this.mrRefreshButton.setWidth(bwBrowse);
		if (this.mrDoneButton != null) this.mrDoneButton.setWidth(bwBrowse);

		this.layout.arrangeElements();
		if (this.modList != null) {
			this.modList.updateSize(this.width, this.layout);
		}
		if (this.modrinthList != null) {
			this.modrinthList.updateSize(this.width, this.layout);
		}
	}

	@Override
	public void setFocused(final @Nullable GuiEventListener focused) {
		if (focused != null && !this.children().contains(focused)) {
			return;
		}
		super.setFocused(focused);
	}

	@Override
	public boolean mouseClicked(final MouseButtonEvent event, final boolean doubleClick) {
		if (event.button() == 1) {
			for (GuiEventListener child : this.children()) {
				if (child instanceof CycleButton<?> cb && cb.isVisible() && cb.active && cb.isMouseOver(event.x(), event.y())) {
					if (this.minecraft != null) {
						cb.playDownSound(this.minecraft.getSoundManager());
					}
					cb.mouseScrolled(event.x(), event.y(), 0.0, 1.0);
					return true;
				}
			}
		}
		int prevTab = this.activeTab;
		boolean handled = super.mouseClicked(event, doubleClick);
		if (this.activeTab != prevTab) {
			this.setDragging(false);
			this.setInitialFocus();
		}
		return handled;
	}

	@Override
	protected void setInitialFocus() {
		if (this.isBrowseTab() && this.searchBox != null) {
			this.setInitialFocus(this.searchBox);
		}
	}

	private void onTabSelected(final Tab tab) {
		if (this.initializingTabs) {
			return;
		}
		int next = TAB_INSTALLED;
		if (tab == this.modrinthTabDef) {
			next = TAB_MODRINTH;
		} else if (tab == this.modpacksTabDef) {
			next = TAB_MODPACKS;
		}
		this.switchTab(next);
	}

	private void switchTab(final int tab) {
		if (this.activeTab == tab) {
			return;
		}
		this.searchDebounceTicks = -1;
		ModrinthClient.cancelPendingThumbnails();
		this.activeTab = tab;
		this.rebuildWidgets();
	}

	private void updateTabLabels() {
		if (this.tabNavigationBar == null) {
			return;
		}
		int count = WebMods.listMods().size();
		Component label = Component.literal("Installed (" + count + ")");
		if (!this.tabNavigationBar.children().isEmpty()
				&& this.tabNavigationBar.children().get(0) instanceof TabButton btn) {
			btn.setMessage(label);
		}
	}

	private boolean isPendingRemoval(final String file) {
		return file != null && this.pendingRemovals.contains(file);
	}

	private boolean isPendingModpackRemoval(final WebMods.@Nullable InstalledModpack pack) {
		return pack != null && this.pendingModpackRemovals.contains(pack.key().toLowerCase(Locale.ROOT));
	}

	private boolean isEffectiveEnabled(final WebMods.InstalledMod mod) {
		if (this.isPendingRemoval(mod.file)) {
			return false;
		}
		Boolean pending = this.pendingEnabled.get(mod.file);
		return pending != null ? pending : mod.enabled;
	}

	private int countActivePendingToggles() {
		int count = 0;
		for (String file : this.pendingEnabled.keySet()) {
			if (!this.pendingRemovals.contains(file)) {
				count++;
			}
		}
		return count;
	}

	/**
	 * Recomputes the set of mod files auto-staged by pending modpack removals.
	 * Preserves mods shared with any remaining (non-staged) modpack AND preserves any manual
	 * individual mod removal toggles made by the user.
	 */
	private void syncModpackStagedRemovals() {
		this.pendingStateRev++;
		if (!this.packAutoStagedRemovals.isEmpty()) {
			this.pendingRemovals.removeAll(this.packAutoStagedRemovals);
			this.packAutoStagedRemovals.clear();
		}
		if (this.pendingModpackRemovals.isEmpty()) {
			return;
		}
		List<WebMods.InstalledMod> allMods = WebMods.listMods();
		Set<String> installedFiles = new HashSet<>(allMods.size());
		for (WebMods.InstalledMod m : allMods) {
			installedFiles.add(m.file);
		}
		List<WebMods.InstalledModpack> packs = WebMods.listModpacks();
		Set<String> keptPackFilesLow = new HashSet<>();
		for (WebMods.InstalledModpack p : packs) {
			if (!this.pendingModpackRemovals.contains(p.key().toLowerCase(Locale.ROOT))) {
				for (String mf : p.modFiles) {
					if (mf != null) keptPackFilesLow.add(mf.toLowerCase(Locale.ROOT));
				}
			}
		}
		for (WebMods.InstalledModpack p : packs) {
			if (!this.pendingModpackRemovals.contains(p.key().toLowerCase(Locale.ROOT))) {
				continue;
			}
			for (String mf : p.modFiles) {
				if (mf == null || !installedFiles.contains(mf)) {
					continue;
				}
				if (keptPackFilesLow.contains(mf.toLowerCase(Locale.ROOT))) {
					continue;
				}
				if (!this.pendingRemovals.contains(mf)) {
					this.pendingRemovals.add(mf);
					this.packAutoStagedRemovals.add(mf);
				}
			}
		}
		this.pendingStateRev++;
	}

	private void prunePendingState(final List<WebMods.InstalledMod> all, final List<WebMods.InstalledModpack> packs) {
		if (this.pendingEnabled.isEmpty() && this.pendingRemovals.isEmpty() && this.pendingModpackRemovals.isEmpty()) {
			return;
		}
		if (!this.pendingModpackRemovals.isEmpty()) {
			Set<String> existingPackKeys = new HashSet<>(packs.size());
			for (WebMods.InstalledModpack p : packs) {
				existingPackKeys.add(p.key().toLowerCase(Locale.ROOT));
			}
			boolean changed = this.pendingModpackRemovals.removeIf(k -> !existingPackKeys.contains(k));
			if (changed) {
				this.syncModpackStagedRemovals();
			}
		}
		Map<String, Boolean> currentMap = new LinkedHashMap<>(all.size());
		for (WebMods.InstalledMod m : all) {
			currentMap.put(m.file, m.enabled);
		}
		this.pendingRemovals.removeIf(file -> !currentMap.containsKey(file));
		this.packAutoStagedRemovals.removeIf(file -> !currentMap.containsKey(file) || !this.pendingRemovals.contains(file));
		this.pendingStateRev++;
		this.pendingEnabled.entrySet().removeIf(entry -> {
			Boolean cur = currentMap.get(entry.getKey());
			return cur == null || cur.equals(entry.getValue());
		});
	}

	private void commitPendingChanges() {
		if (this.pendingRemovals.isEmpty() && this.pendingModpackRemovals.isEmpty() && this.pendingEnabled.isEmpty()) {
			return;
		}
		List<String> remBatch = new ArrayList<>(this.pendingRemovals);
		List<String> packRemBatch = new ArrayList<>(this.pendingModpackRemovals);
		Map<String, Boolean> enableBatch = new LinkedHashMap<>();
		for (Map.Entry<String, Boolean> e : this.pendingEnabled.entrySet()) {
			if (!this.pendingRemovals.contains(e.getKey())) {
				enableBatch.put(e.getKey(), e.getValue());
			}
		}
		this.pendingRemovals.clear();
		this.packAutoStagedRemovals.clear();
		this.pendingModpackRemovals.clear();
		this.pendingEnabled.clear();
		this.pendingStateRev++;
		Minecraft mc = Minecraft.getInstance();
		for (String removedFile : remBatch) {
			MOD_ICON_TRIED.remove(removedFile);
			Identifier evicted = MOD_ICON_CACHE.remove(removedFile);
			if (evicted != null && !DEFAULT_MOD_ICON.equals(evicted)) {
				if (mc != null && mc.getTextureManager() != null) {
					try {
						mc.getTextureManager().release(evicted);
					} catch (Throwable ignored) {
					}
				}
				TextureResources res = MOD_ICON_RESOURCES.remove(evicted);
				if (res != null) {
					try {
						res.close();
					} catch (Throwable ignored) {
					}
				}
			}
		}
		if (!remBatch.isEmpty() || !packRemBatch.isEmpty()) {
			WebMods.applyPendingChanges(remBatch, enableBatch, packRemBatch);
		} else if (!enableBatch.isEmpty()) {
			WebMods.applyEnabledChanges(enableBatch);
		}
	}

	private void commitAndClose() {
		WebMods.clearOnChanged(this.liveListener);
		boolean hadChanges = !this.pendingRemovals.isEmpty() || !this.pendingModpackRemovals.isEmpty() || !this.pendingEnabled.isEmpty();
		this.commitPendingChanges();
		if (!WebMods.resolvingDependencies() && WebMods.engineNeedsReloadNow() && (hadChanges || !this.engineReloadNeededAtOpen)) {
			// Java mods start and stop with the game here: ask rather than leave the change waiting unnoticed.
			final Screen back = this.lastScreen;
			final Minecraft mc = this.minecraft;
			boolean inWorld = mc.level != null;
			mc.gui.setScreen(new ConfirmScreen(
				confirmed -> {
					if (confirmed) {
						WebMods.reloadNow();
					} else {
						mc.gui.setScreen(back);
					}
				},
				Component.literal("Reload to apply mod changes?"),
				Component.literal(inWorld
					? "Java mods start together with the game. Your world is saved first, then the game reloads with the mods you chose."
					: "Java mods start together with the game. Reload now to start or stop the mods you changed."),
				Component.literal(inWorld ? "Save & Reload" : "Reload Now"),
				Component.literal("Later")));
			return;
		}
		this.minecraft.gui.setScreen(this.lastScreen);
	}

	@Override
	public void added() {
		super.added();
		this.resolvingDependencies = WebMods.resolvingDependencies();
		WebMods.setOnChanged(this.liveListener);
		WebMods.probeStoredModFiles();
		WebMods.probeBuilderIfNeeded();
		WebMods.refreshJvmDiagnostics();
		this.updateTabLabels();
		if (this.activeTab == TAB_INSTALLED) {
			if (this.modList != null) {
				WebMods.InstalledMod cur = this.selectedMod();
				this.modList.reload(cur != null ? cur.file : null);
			}
			this.updateButtons();
		} else {
			this.updateModrinthButtons();
		}
	}

	@Override
	public void removed() {
		ModrinthClient.cancelPendingThumbnails();
		WebMods.clearOnChanged(this.liveListener);
		super.removed();
	}

	@Override
	public void tick() {
		super.tick();
		if (this.activeTab == TAB_INSTALLED) {
			this.loadOnePendingModIcon();
			this.diagnosticsRefreshTicks++;
			if (this.diagnosticsRefreshTicks >= 20) {
				this.diagnosticsRefreshTicks = 0;
				WebMods.refreshJvmDiagnostics();
				List<WebMods.InstalledMod> all = WebMods.listMods();
				List<WebMods.InstalledModpack> packs = WebMods.listModpacks();
				String nextSig = modListSignature(all, packs);
				if (!nextSig.equals(this.lastModListSignature)) {
					this.lastModListSignature = nextSig;
					this.lastModListCount = all.size();
					this.updateButtons();
				}
			}
		} else if (this.isBrowseTab() && this.searchDebounceTicks > 0) {
			this.searchDebounceTicks--;
			if (this.searchDebounceTicks == 0) {
				this.searchDebounceTicks = -1;
				this.startModrinthSearch(false, false);
			}
		}
	}

	@Override
	public boolean keyPressed(final KeyEvent event) {
		if (this.tabNavigationBar != null && this.tabNavigationBar.keyPressed(event)) {
			return true;
		}
		if (this.activeTab == TAB_INSTALLED) {
			if (event.hasControlDown() && event.key() == InputConstants.KEY_F && this.installedSearchBox != null) {
				this.setFocused(this.installedSearchBox);
				return true;
			}
			if (event.isEscape() && this.installedSearchBox != null
					&& this.getFocused() == this.installedSearchBox && !this.installedFilterQuery.isEmpty()) {
				this.installedFilterQuery = "";
				this.installedSearchBox.setValue("");
				return true;
			}
			if ((event.isSelection() || event.key() == InputConstants.KEY_SPACE)
					&& this.modList != null && this.getFocused() == this.modList) {
				WebMods.InstalledMod sel = this.selectedMod();
				if (sel != null && sel.isToggleable() && !this.isPendingRemoval(sel.file)) {
					this.playClickSound();
					this.stageToggleMod(sel);
					return true;
				}
			}
			if ((event.key() == InputConstants.KEY_DELETE || event.key() == InputConstants.KEY_BACKSPACE)
					&& this.modList != null && this.getFocused() == this.modList
					&& (this.selectedMod() != null || this.selectedModpack() != null)) {
				this.playClickSound();
				this.removeSelectedMod();
				return true;
			}
		} else if (this.isBrowseTab()) {
			BrowseState state = this.activeBrowse();
			if (event.hasControlDown() && event.key() == InputConstants.KEY_F && this.searchBox != null) {
				this.setFocused(this.searchBox);
				return true;
			}
			if (event.isEscape() && this.searchBox != null
					&& this.getFocused() == this.searchBox && !state.searchQuery.isEmpty()) {
				this.clearSearch();
				return true;
			}
			if (this.searchBox != null && this.getFocused() == this.searchBox && event.isConfirmation()) {
				this.searchDebounceTicks = -1;
				this.startModrinthSearch(false, false);
				return true;
			}
			if (event.isConfirmation() && !this.mrInstalling && !ModrinthClient.isInstallInProgress()
					&& this.modrinthList != null && this.getFocused() == this.modrinthList
					&& this.selectedHit() != null) {
				this.openSelectedDetails();
				return true;
			}
		}
		return super.keyPressed(event);
	}

	@Override
	public void onClose() {
		if (!this.pendingRemovals.isEmpty() || !this.pendingModpackRemovals.isEmpty()) {
			int packCount = this.pendingModpackRemovals.size();
			int modCount = this.pendingRemovals.size();
			String msgStr;
			if (packCount > 0 && modCount > 0) {
				msgStr = (packCount == 1 ? "1 modpack" : (packCount + " modpacks"))
					+ " and " + (modCount == 1 ? "1 mod" : (modCount + " mods"))
					+ " are staged for removal. Apply all removals in one batch before closing?";
			} else if (packCount > 0) {
				msgStr = packCount == 1
					? "1 modpack is staged for removal. Apply this removal before closing?"
					: (packCount + " modpacks are staged for removal. Apply all removals in one batch before closing?");
			} else {
				msgStr = modCount == 1
					? "1 mod is staged for removal. Apply this removal before closing?"
					: (modCount + " mods are staged for removal. Apply all removals in one batch before closing?");
			}
			this.minecraft.gui.setScreen(new ConfirmScreen(
				confirmed -> {
					if (confirmed) {
						this.commitAndClose();
					} else {
						this.pendingRemovals.clear();
						this.packAutoStagedRemovals.clear();
						this.pendingModpackRemovals.clear();
						this.pendingEnabled.clear();
						WebMods.clearOnChanged(this.liveListener);
						this.minecraft.gui.setScreen(this.lastScreen);
					}
				},
				Component.literal("Pending Mod Removals"),
				Component.literal(msgStr),
				Component.literal("Apply & Close"),
				Component.literal("Discard")));
			return;
		}
		this.commitAndClose();
	}

	@Override
	protected void extractMenuBackground(final GuiGraphicsExtractor graphics) {
		int tabBottom = this.tabNavigationBar != null ? this.tabNavigationBar.getRectangle().bottom() : 24;
		graphics.blit(GuiPipeline.TEXTURED, CreateWorldScreen.TAB_HEADER_BACKGROUND, 0, 0, 0.0F, 0.0F, this.width, tabBottom, 16, 16);
		this.extractMenuBackground(graphics, 0, tabBottom, this.width, this.height);
	}

	@Override
	public void extractRenderState(final GuiGraphicsExtractor graphics) {
		int mouseX = graphics.mouseX();
		int mouseY = graphics.mouseY();
		this.hoveredErrorTooltip = null;
		super.extractRenderState(graphics);

		int maxStatusW = Math.max(80, Math.min(this.width - 20, 420));
		if (this.activeTab == TAB_INSTALLED) {
			Component st = this.statusText();
			if (st != null) {
				String raw = st.getString();
				if (!raw.isEmpty()) {
					int color = st.getStyle().getColor() != null ? (0xFF000000 | st.getStyle().getColor().getValue()) : COLOR_MUTED;
					graphics.centeredText(this.font, fitText(raw, maxStatusW), this.width / 2, this.height - FOOTER_H_INSTALLED + 4, color);
				}
			}
			if (this.hoveredErrorTooltip != null && this.modList != null && this.modList.isMouseOver(mouseX, mouseY)) {
				graphics.setTooltipForNextFrame(this.font, Component.literal(this.hoveredErrorTooltip).withColor(COLOR_ERROR), mouseX, mouseY);
			}
		} else {
			BrowseState state = this.activeBrowse();
			if (WebMods.resolvingDependencies()) {
				graphics.centeredText(this.font, fitText(WebMods.status(), maxStatusW), this.width / 2, this.height - 41, COLOR_AQUA);
			} else if (this.mrInstalling) {
				int barW = Math.min(maxStatusW - 24, 280);
				int barX = (this.width - barW) / 2;
				int barY = this.height - 34;
				graphics.fill(barX, barY, barX + barW, barY + 4, 0xFF1A1A1A);
				graphics.outline(barX, barY, barW, 4, 0xFF606060);
				if (this.mrProgressTotal > 0) {
					int fillW = (int) Math.min(barW - 2, ((long) this.mrProgressLoaded * (barW - 2)) / this.mrProgressTotal);
					if (fillW > 0) {
						graphics.fill(barX + 1, barY + 1, barX + 1 + fillW, barY + 3, COLOR_SUCCESS);
					}
				} else {
					int span = Math.max(1, barW - 38);
					int pulse = (int) ((System.currentTimeMillis() / 12L) % span);
					int segW = Math.min(barW - 2, 36);
					graphics.fill(barX + 1 + pulse, barY + 1, Math.min(barX + barW - 1, barX + 1 + pulse + segW), barY + 3, COLOR_SUCCESS);
				}
				graphics.centeredText(this.font, fitText(this.mrInstallStatus, maxStatusW), this.width / 2, this.height - 45, this.mrInstallStatusColor);
			} else {
				String footerMsg = !this.mrInstallStatus.isEmpty() ? this.mrInstallStatus : state.status;
				int footerColor = !this.mrInstallStatus.isEmpty() ? this.mrInstallStatusColor : state.statusColor;
				if (!footerMsg.isEmpty()) {
					int footerY = this.height - 41;
					String fitted = fitText(footerMsg, maxStatusW);
					graphics.centeredText(this.font, fitted, this.width / 2, footerY, footerColor);
					if (!fitted.equals(footerMsg) && mouseY >= footerY - 2 && mouseY <= footerY + 11) {
						int halfW = Math.min(maxStatusW, this.font.width(fitted)) / 2 + 4;
						if (mouseX >= this.width / 2 - halfW && mouseX <= this.width / 2 + halfW) {
							graphics.setTooltipForNextFrame(this.font, Component.literal(footerMsg).withColor(footerColor), mouseX, mouseY);
						}
					}
				}
			}
		}
	}

	private void playClickSound() {
		if (this.minecraft != null) {
			this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK));
		}
	}

	private void onInstalledFilterChanged(final String value) {
		String next = value == null ? "" : value;
		if (next.equals(this.installedFilterQuery)) {
			return;
		}
		this.installedFilterQuery = next;
		if (this.modList != null) {
			WebMods.InstalledMod cur = this.selectedMod();
			this.modList.reload(cur != null ? cur.file : null);
		}
		this.updateButtons();
	}

	private void onSearchInputChanged(final String value) {
		BrowseState state = this.activeBrowse();
		String next = value == null ? "" : value;
		if (next.equals(state.searchQuery)) {
			return;
		}
		String prevTrimmed = state.searchQuery.trim();
		String nextTrimmed = next.trim();
		boolean wasEmpty = prevTrimmed.isEmpty();
		boolean nowEmpty = nextTrimmed.isEmpty();
		state.searchQuery = next;
		if (!state.userPinnedSort) {
			if (wasEmpty && !nowEmpty && state.sortMode == SortMode.DOWNLOADS) {
				state.sortMode = SortMode.RELEVANCE;
				if (this.sortButton != null) {
					this.sortButton.setValue(state.sortMode);
				}
			} else if (!wasEmpty && nowEmpty && state.sortMode == SortMode.RELEVANCE) {
				state.sortMode = SortMode.DOWNLOADS;
				if (this.sortButton != null) {
					this.sortButton.setValue(state.sortMode);
				}
			}
		}
		if (nowEmpty) {
			state.userPinnedSort = false;
		}
		if (!nextTrimmed.equals(prevTrimmed) || !nextTrimmed.equals(state.lastSearchedQuery)) {
			this.searchDebounceTicks = 6;
		}
	}

	private void clearSearch() {
		BrowseState state = this.activeBrowse();
		if (state.searchQuery.isEmpty()) {
			return;
		}
		state.searchQuery = "";
		state.userPinnedSort = false;
		if (state.sortMode == SortMode.RELEVANCE) {
			state.sortMode = SortMode.DOWNLOADS;
			if (this.sortButton != null) {
				this.sortButton.setValue(state.sortMode);
			}
		}
		if (this.searchBox != null) {
			this.searchBox.setValue("");
		}
		this.searchDebounceTicks = -1;
		this.startModrinthSearch(false, false);
	}

	private void startModrinthSearch(final boolean loadMore, final boolean forceRefresh) {
		final BrowseState state = this.activeBrowse();
		if (loadMore && (state.loading || state.loadingMore || !state.hasMore)) {
			return;
		}
		final String q = state.searchQuery.trim();
		int offset = loadMore ? Math.max(state.nextOffset, state.hits.size()) : 0;
		final int gen = ModrinthClient.nextSearchGeneration();
		state.activeSearchGen = gen;
		this.searchDebounceTicks = -1;
		state.loadMoreFailed = false;
		if (!this.mrInstalling) {
			this.mrInstallStatus = "";
		}

		if (loadMore) {
			state.loadingMore = true;
			state.status = "Loading more " + state.itemNounPlural + "...";
			state.statusColor = COLOR_MUTED;
			if (this.modrinthList != null && this.activeBrowse() == state) {
				this.modrinthList.rebuildFromState(false);
			}
		} else {
			ModrinthClient.cancelPendingThumbnails();
			state.lastSearchedQuery = q;
			state.loading = true;
			state.loadingMore = false;
			state.lastSearchFailed = false;
			state.hits.clear();
			state.totalHits = 0;
			state.nextOffset = 0;
			state.hasMore = false;
			state.fallbackNote = "";
			state.status = q.isEmpty()
				? ("Loading Modrinth " + state.itemNounPlural + "...")
				: ("Searching Modrinth " + state.itemNounPlural + " for \"" + q + "\"...");
			state.statusColor = COLOR_MUTED;
			if (this.modrinthList != null && this.activeBrowse() == state) {
				this.modrinthList.rebuildFromState(true);
			}
		}
		this.updateModrinthButtons();

		ModrinthClient.search(
			gen,
			q,
			state.projectType,
			state.filterMode.mcVersion,
			state.filterMode.loader,
			state.category.key,
			state.sortMode.key,
			offset,
			PAGE_SIZE,
			forceRefresh,
			res -> {
				if (gen != state.activeSearchGen) {
					return;
				}
				state.loading = false;
				state.loadingMore = false;
				state.loadMoreFailed = false;
				state.lastSearchFailed = false;
				if (!loadMore) {
					state.hits.clear();
					state.hits.addAll(res.hits);
				} else {
					Set<String> seen = new HashSet<>(state.hits.size() + res.hits.size());
					for (ModrinthClient.ProjectHit existing : state.hits) {
						seen.add(existing.id);
					}
					for (ModrinthClient.ProjectHit incoming : res.hits) {
						if (seen.add(incoming.id)) {
							state.hits.add(incoming);
						}
					}
				}
				state.totalHits = res.totalHits;
				state.nextOffset = res.nextOffset;
				state.hasMore = res.hasMore() && (!loadMore || res.rawHitCount > 0);
				state.fallbackNote = res.fallbackNote;

				if (state.hits.isEmpty()) {
					if (!state.fallbackNote.isEmpty()) {
						state.status = state.fallbackNote;
						state.statusColor = COLOR_ERROR;
					} else {
						state.status = q.isEmpty()
							? ("No " + state.itemNounPlural + " found")
							: ("No " + state.itemNounPlural + " matched \"" + q + "\"");
						state.statusColor = COLOR_AMBER;
					}
				} else {
					String countStr = "Showing " + state.hits.size() + " of "
						+ ModrinthClient.formatCount(state.totalHits) + " " + state.itemNounPlural;
					if (!state.fallbackNote.isEmpty()) {
						state.status = countStr + " · " + state.fallbackNote;
						state.statusColor = COLOR_AQUA;
					} else {
						state.status = countStr;
						state.statusColor = COLOR_MUTED;
					}
				}
				if (this.modrinthList != null && this.activeBrowse() == state) {
					this.modrinthList.rebuildFromState(!loadMore);
				}
				this.updateTabLabels();
				this.updateModrinthButtons();
			},
			err -> {
				if (gen != state.activeSearchGen) {
					return;
				}
				state.loading = false;
				state.loadingMore = false;
				if (loadMore) {
					state.loadMoreFailed = true;
				} else {
					state.lastSearchFailed = true;
				}
				state.status = err;
				state.statusColor = COLOR_ERROR;
				if (this.modrinthList != null && this.activeBrowse() == state) {
					this.modrinthList.rebuildFromState(false);
				}
				this.updateTabLabels();
				this.updateModrinthButtons();
			});
	}

	private ModrinthClient.@Nullable ProjectHit selectedHit() {
		if (this.modrinthList == null || this.modrinthList.getSelected() == null) {
			return null;
		}
		return this.modrinthList.getSelected().hit;
	}

	private void openSelectedDetails() {
		ModrinthClient.ProjectHit hit = this.selectedHit();
		if (hit == null) {
			return;
		}
		this.minecraft.gui.setScreen(new ModrinthProjectScreen(this, hit));
	}

	private void quickInstallHit(final ModrinthClient.@Nullable ProjectHit hit) {
		if (this.mrInstalling || ModrinthClient.isInstallInProgress() || hit == null) {
			return;
		}
		final String title = hit.title.isEmpty() ? hit.slug : hit.title;

		this.mrInstalling = true;
		this.mrProgressLoaded = 0;
		this.mrProgressTotal = 0;
		this.mrInstallingTitle = title;
		this.mrInstallStatus = hit.isModpack()
			? ("Preparing modpack " + this.mrInstallingTitle + "...")
			: ("Resolving dependencies for " + this.mrInstallingTitle + "...");
		this.mrInstallStatusColor = COLOR_AQUA;
		this.updateModrinthButtons();

		ModrinthClient.quickInstall(
			hit,
			(label, step, totalSteps, loaded, total) -> {
				this.mrProgressLoaded = loaded;
				this.mrProgressTotal = total;
				String stepTag = totalSteps > 1 ? ("[" + step + "/" + totalSteps + "] ") : "";
				if (step == 0) {
					this.mrInstallStatus = label;
				} else if (total > 0) {
					int pct = (int) Math.min(100L, (loaded * 100L) / total);
					this.mrInstallStatus = stepTag + label + " (" + pct + "% - " + formatBytes(loaded) + ")";
				} else {
					this.mrInstallStatus = stepTag + label + " (" + formatBytes(loaded) + ")";
				}
			},
			(ok, msg) -> {
				this.mrInstalling = false;
				this.mrProgressLoaded = 0;
				this.mrProgressTotal = 0;
				this.mrInstallStatus = msg;
				this.mrInstallStatusColor = ok ? COLOR_ACTIVE_SOFT : COLOR_ERROR;
				this.updateTabLabels();
				this.updateButtons();
				this.updateModrinthButtons();
			});
	}

	private void updateModrinthButtons() {
		BrowseState state = this.activeBrowse();
		ModrinthClient.ProjectHit hit = this.selectedHit();
		boolean busyInstall = this.mrInstalling || ModrinthClient.isInstallInProgress();
		if (this.mrInstallButton != null) {
			if (busyInstall) {
				this.mrInstallButton.setMessage(Component.literal("Installing..."));
				this.mrInstallButton.active = false;
			} else if (hit != null) {
				boolean installed = ModrinthClient.isInstalled(hit);
				this.mrInstallButton.setMessage(Component.literal(installed ? "Reinstall" : "Install"));
				this.mrInstallButton.active = true;
			} else {
				this.mrInstallButton.setMessage(Component.literal("Install"));
				this.mrInstallButton.active = false;
			}
		}
		if (this.mrDetailsButton != null) {
			this.mrDetailsButton.active = hit != null && !busyInstall;
		}
		if (this.mrAddPackButton != null) {
			this.mrAddPackButton.active = !busyInstall;
		}
		if (this.mrRefreshButton != null) {
			this.mrRefreshButton.active = !state.loading && !busyInstall;
		}
	}

	private WebMods.@Nullable InstalledMod selectedMod() {
		if (this.modList == null || this.modList.getSelected() == null) {
			return null;
		}
		return this.modList.getSelected().mod;
	}

	private WebMods.@Nullable InstalledModpack selectedModpack() {
		if (this.modList == null || this.modList.getSelected() == null) {
			return null;
		}
		return this.modList.getSelected().modpack;
	}

	private void chooseMod() {
		MOD_ICON_TRIED.clear();
		this.transientStatus = null;
		WebMods.chooseMod(this.liveListener);
	}

	private static String modListSignature(final List<WebMods.InstalledMod> all, final List<WebMods.InstalledModpack> packs) {
		StringBuilder sig = new StringBuilder();
		sig.append(WebMods.isNativeLodEnabled() ? "LOD1|" : "LOD0|");
		sig.append(ModrinthClient.installRevision()).append('|');
		sig.append("P").append(packs.size()).append(':');
		for (WebMods.InstalledModpack p : packs) {
			sig.append(p.key()).append(':').append(p.modFiles.size()).append(',');
		}
		sig.append('|');
		for (WebMods.InstalledMod m : all) {
			sig.append(m.file).append(':')
				.append(m.enabled ? '1' : '0')
				.append(m.jvmTranslated ? 'J' : '-')
				.append(m.jvmRuntimeStatus).append(':')
				.append(m.jvmRuntimeReason.hashCode()).append(':').append(m.runtimeError.hashCode())
				.append('|');
		}
		return sig.toString();
	}

	private void onLiveUpdate() {
		boolean finishedDeps = this.resolvingDependencies && !WebMods.resolvingDependencies();
		this.resolvingDependencies = WebMods.resolvingDependencies();
		WebMods.refreshJvmDiagnostics();
		List<WebMods.InstalledMod> all = WebMods.listMods();
		List<WebMods.InstalledModpack> packs = WebMods.listModpacks();
		this.prunePendingState(all, packs);
		String nextSig = modListSignature(all, packs);
		if (finishedDeps || all.size() != this.lastModListCount || !nextSig.equals(this.lastModListSignature)) {
			WebMods.InstalledMod cur = this.selectedMod();
			WebMods.InstalledModpack curPack = this.selectedModpack();
			String keep = cur == null ? null : cur.file;
			String keepPack = curPack == null ? null : curPack.key();
			this.lastModListCount = all.size();
			this.lastModListSignature = nextSig;
			if (this.modList != null) {
				this.modList.reload(keep, keepPack);
			}
		}
		if (finishedDeps) {
			WebMods.engineNeedsReloadNow();
			this.transientStatus = WebMods.status();
		} else if (!WebMods.buildStatus().isEmpty()) {
			this.transientStatus = null;
		}
		this.updateTabLabels();
		this.updateButtons();
		if (this.isBrowseTab()) this.updateModrinthButtons();
	}

	private void refreshInstalled(final @Nullable String keepFile) {
		if (this.modList != null) {
			this.modList.reload(keepFile);
		}
		this.updateTabLabels();
		this.updateButtons();
	}

	/** Stages an enable/disable flip in memory with 0 reloads until leaving ModsScreen. */
	private void stageToggleMod(final WebMods.InstalledMod mod) {
		if (!mod.isToggleable() || this.isPendingRemoval(mod.file)) {
			return;
		}
		boolean next = !this.isEffectiveEnabled(mod);
		this.setPendingEnabled(mod, next);
		if (next) {
			Set<String> reqDeps = WebMods.getInstalledRequiredDepKeys(mod.file);
			if (reqDeps != null && !reqDeps.isEmpty()) {
				for (WebMods.InstalledMod candidate : WebMods.listMods()) {
					if (reqDeps.contains(candidate.file)
							&& candidate.isToggleable()
							&& !this.isPendingRemoval(candidate.file)
							&& !this.isEffectiveEnabled(candidate)) {
						this.setPendingEnabled(candidate, true);
					}
				}
			}
		}
		this.transientStatus = null;
		this.updateButtons();
	}

	private void setPendingEnabled(final WebMods.InstalledMod mod, final boolean desired) {
		if (desired == mod.enabled) {
			this.pendingEnabled.remove(mod.file);
		} else {
			this.pendingEnabled.put(mod.file, desired);
		}
	}

	private void toggleSelectedMod() {
		WebMods.InstalledMod mod = this.selectedMod();
		if (mod != null && mod.isToggleable()) {
			this.stageToggleMod(mod);
		}
	}

	private void onActionButton() {
		if (WebMods.resolvingDependencies()) return;
		if (WebMods.buildReadyForReload() || WebMods.profileNeedsReload() || WebMods.engineNeedsReload()) {
			this.commitPendingChanges();
			WebMods.reloadNow();
			return;
		}
		if (WebMods.isBuilding()) {
			return;
		}
		WebMods.InstalledMod mod = this.selectedMod();
		if (mod != null && !this.isPendingRemoval(mod.file) && !WebMods.getMissingExternalDepIds(mod).isEmpty()) {
			WebMods.installMissingDependencies(List.of(mod));
			return;
		}
		if (mod != null && mod.canRunViaTranslator()) {
			if (WebMods.isBuilderConnected()) {
				this.commitPendingChanges();
				this.rebuildMods();
				return;
			}
			if (mod.canExtractPack()) {
				this.extractSelected();
			}
			return;
		}
		if (mod != null && mod.canExtractPack()) {
			this.extractSelected();
			return;
		}
		if (WebMods.hasFabricMods() && WebMods.isBuilderConnected()) {
			this.commitPendingChanges();
			this.rebuildMods();
		}
	}

	private void configureSelectedMod() {
		WebMods.InstalledMod mod = this.selectedMod();
		if (mod == null || !this.isEffectiveEnabled(mod) || !(isLodBacked(mod) || WebMods.hasModConfigScreen(mod))) {
			return;
		}
		this.commitPendingChanges();
		if (isLodBacked(mod)) {
			if (this.minecraft != null && this.minecraft.gui != null && this.minecraft.options != null) {
				this.minecraft.gui.setScreen(new net.minecraft.client.web.lod.WebLodConfigScreen(
					this, this.minecraft.options, mod.info != null ? mod.info.name : "Distant Horizons"));
			}
			return;
		}
		boolean opened = WebMods.openModConfigScreen(mod);
		boolean nativeOpened = this.minecraft != null && this.minecraft.gui != null
			&& this.minecraft.gui.screen() != this && this.minecraft.gui.screen() != null;
		if (!opened || (!WebMods.isBridgeModScreenActive() && !nativeOpened)) {
			String reason = WebMods.getLastConfigScreenError();
			this.transientStatus = (reason != null && !reason.isEmpty())
				? ("Config unavailable for " + mod.info.name + ": " + reason)
				: ("Could not open config screen for " + mod.info.name + " (no screen returned)");
			return;
		}
		// Ensure JS-backed mod config screens stay hosted inside ModConfigHostScreen (while real
		// Minecraft Screens opened in engine mode render directly through mc.gui.screen()).
		if (!nativeOpened && this.minecraft != null && this.minecraft.gui != null
				&& !(this.minecraft.gui.screen() instanceof ModConfigHostScreen)) {
			WebMods.openModHostScreen(mod.info.name);
		}
	}

	private void rebuildMods() {
		WebMods.triggerRebuild();
		this.transientStatus = WebMods.status();
		this.updateButtons();
	}

	private void extractSelected() {
		WebMods.InstalledMod mod = this.selectedMod();
		if (mod == null || !mod.canExtractPack()) {
			return;
		}
		WebMods.extractPack(mod.file);
		this.transientStatus = WebMods.status();
		this.refreshInstalled(mod.file);
	}

	/** Stage or undo removal in memory with zero immediate reload/delete; applied atomically on Done. */
	private void removeSelectedMod() {
		WebMods.InstalledModpack pack = this.selectedModpack();
		if (pack != null) {
			String pk = pack.key().toLowerCase(Locale.ROOT);
			if (this.pendingModpackRemovals.contains(pk)) {
				this.pendingModpackRemovals.remove(pk);
			} else {
				this.pendingModpackRemovals.add(pk);
			}
			this.syncModpackStagedRemovals();
			this.transientStatus = null;
			this.updateButtons();
			return;
		}
		WebMods.InstalledMod mod = this.selectedMod();
		if (mod == null) {
			return;
		}
		if (this.pendingRemovals.contains(mod.file)) {
			this.pendingRemovals.remove(mod.file);
			this.packAutoStagedRemovals.remove(mod.file);
		} else {
			this.pendingRemovals.add(mod.file);
			this.pendingEnabled.remove(mod.file);
		}
		this.pendingStateRev++;
		this.transientStatus = null;
		this.updateButtons();
	}

	private void updateButtons() {
		WebMods.InstalledModpack pack = this.selectedModpack();
		WebMods.InstalledMod mod = this.selectedMod();
		boolean pendingPackDel = pack != null && this.isPendingModpackRemoval(pack);
		boolean pendingDel = mod != null && this.isPendingRemoval(mod.file);
		boolean effectiveOn = mod != null && !pendingDel && this.isEffectiveEnabled(mod);

		if (this.toggleButton != null) {
			if (pack == null && mod != null && mod.isToggleable() && !pendingDel) {
				this.toggleButton.setMessage(Component.literal(effectiveOn ? "Disable" : "Enable"));
				this.toggleButton.active = true;
			} else {
				this.toggleButton.setMessage(Component.literal("Enable"));
				this.toggleButton.active = false;
			}
		}

		if (this.configureButton != null) {
			this.configureButton.active = pack == null
				&& mod != null
				&& !pendingDel
				&& effectiveOn
				&& (isLodBacked(mod) || WebMods.hasModConfigScreen(mod));
		}

		if (this.removeButton != null) {
			this.removeButton.active = pack != null || mod != null;
			if (pendingPackDel || pendingDel) {
				this.removeButton.setMessage(Component.literal("Undo Remove").withColor(COLOR_AMBER));
			} else {
				this.removeButton.setMessage(Component.literal("Remove"));
			}
		}

		if (this.actionButton != null) {
			if (WebMods.resolvingDependencies()) {
				this.actionButton.setMessage(Component.literal("Installing..."));
				this.actionButton.active = false;
			} else if (WebMods.buildReadyForReload() || WebMods.profileNeedsReload() || WebMods.engineNeedsReload()) {
				boolean inWorld = this.minecraft != null && this.minecraft.level != null;
				String label = inWorld ? "Save & Reload" : "Reload Now";
				this.actionButton.setMessage(Component.literal(label).withColor(COLOR_ACTIVE_SOFT));
				this.actionButton.active = true;
			} else if (WebMods.isBuilding()) {
				this.actionButton.setMessage(Component.literal("Building...").withColor(COLOR_AMBER));
				this.actionButton.active = false;
			} else if (mod != null && !pendingDel && !WebMods.getMissingExternalDepIds(mod).isEmpty()) {
				this.actionButton.setMessage(Component.literal("Install Deps"));
				this.actionButton.active = !ModrinthClient.isInstallInProgress();
			} else if (mod != null && mod.canRunViaTranslator()) {
				if (WebMods.isBuilderConnected()) {
					this.actionButton.setMessage(Component.literal("Full Bake"));
					this.actionButton.active = true;
				} else if (mod.canExtractPack()) {
					this.actionButton.setMessage(Component.literal("Extract Pack"));
					this.actionButton.active = true;
				} else {
					this.actionButton.setMessage(Component.literal("Full Bake"));
					this.actionButton.active = false;
				}
			} else if (mod != null && mod.canExtractPack()) {
				this.actionButton.setMessage(Component.literal("Extract Pack"));
				this.actionButton.active = true;
			} else if (WebMods.hasFabricMods() && WebMods.isBuilderConnected()) {
				this.actionButton.setMessage(Component.literal("Full Bake"));
				this.actionButton.active = true;
			} else {
				this.actionButton.setMessage(Component.literal("Extract Pack"));
				this.actionButton.active = false;
			}
		}
	}

	private @Nullable Component statusText() {
		if (WebMods.resolvingDependencies()) return Component.literal(WebMods.status()).withColor(COLOR_AQUA);
		String liveBuild = WebMods.buildStatus();
		if (WebMods.isBuilding()) {
			return Component.literal(liveBuild.isEmpty() ? "Building..." : liveBuild).withColor(COLOR_AMBER);
		}
		if (this.transientStatus != null && !this.transientStatus.isEmpty()) {
			int col = (this.transientStatus.startsWith("Config unavailable") || this.transientStatus.startsWith("Could not open"))
				? COLOR_ERROR : COLOR_LIGHT_GRAY;
			return Component.literal(this.transientStatus).withColor(col);
		}
		if (WebMods.buildReadyForReload() || WebMods.profileNeedsReload()) {
			return Component.literal("Reload required to apply changes").withColor(COLOR_ACTIVE_SOFT);
		}
		String heldMods = WebMods.engineHeldNotice();
		if (heldMods != null) {
			return Component.literal(heldMods).withColor(COLOR_AMBER);
		}
		if (WebMods.engineNeedsReload()) {
			return Component.literal("Reload to start or stop the mods you changed").withColor(COLOR_ACTIVE_SOFT);
		}
		int packN = this.pendingModpackRemovals.size();
		int remN = this.pendingRemovals.size();
		int togN = this.countActivePendingToggles();
		if (packN > 0 || remN > 0 || togN > 0) {
			String msg;
			if (packN > 0) {
				StringBuilder sb = new StringBuilder();
				sb.append(packN).append(packN == 1 ? " modpack" : " modpacks");
				if (remN > 0) {
					sb.append(" (").append(remN).append(remN == 1 ? " mod)" : " mods)");
				}
				if (togN > 0) {
					sb.append(", ").append(togN).append(togN == 1 ? " change" : " changes");
				}
				sb.append(" staged (applied on Done)");
				msg = sb.toString();
			} else if (remN > 0 && togN > 0) {
				msg = remN + (remN == 1 ? " removal, " : " removals, ") + togN
					+ (togN == 1 ? " change pending (applied on Done)" : " changes pending (applied on Done)");
			} else if (remN > 0) {
				msg = remN == 1 ? "1 removal pending (applied on Done)" : (remN + " removals pending (applied on Done)");
			} else {
				msg = togN == 1 ? "1 pending change (applied on Done)" : (togN + " pending changes (applied on Done)");
			}
			return Component.literal(msg).withColor((packN > 0 || remN > 0) ? COLOR_ERROR : COLOR_AMBER);
		}
		return null;
	}

	private static boolean isLodBacked(final WebMods.InstalledMod mod) {
		return mod != null && (WebMods.isNativeLodMod(mod) || WebMods.isNativeLodActiveFor(mod));
	}

	private static @Nullable String realModError(final WebMods.InstalledMod mod) {
		if (mod == null) {
			return null;
		}
		if (!mod.runtimeError.isEmpty()) {
			return mod.runtimeError;
		}
		if (mod.info.kind == ModJarInspector.ModKind.INVALID) {
			return mod.info.compatibilitySummary.isEmpty() ? "Invalid or unreadable mod file" : mod.info.compatibilitySummary;
		}
		if ("error".equals(mod.jvmRuntimeStatus)) {
			if (!mod.jvmRuntimeReason.isEmpty()) {
				return mod.jvmRuntimeReason;
			}
			if (!mod.jvmLastHookError.isEmpty()) {
				return mod.jvmLastHookError;
			}
			return "Failed to initialize";
		}
		if (isLodBacked(mod) || mod.jvmTranslated) return null;
		String buildErr = WebMods.modBuildError(mod.file);
		return buildErr.isEmpty() ? null : buildErr;
	}

	// Lazily extract at most 1 mod icon per tick so opening ModsScreen never hitches
	private void loadOnePendingModIcon() {
		if (this.minecraft == null) {
			return;
		}
		List<WebMods.InstalledMod> all = WebMods.listMods();
		for (WebMods.InstalledMod mod : all) {
			if (MOD_ICON_TRIED.contains(mod.file) || MOD_ICON_CACHE.containsKey(mod.file)) {
				continue;
			}
			MOD_ICON_TRIED.add(mod.file);
			Identifier icon = loadModIconFromStorage(mod);
			if (icon != null) {
				MOD_ICON_CACHE.put(mod.file, icon);
			}
			break;
		}
	}

	private static Identifier getModIcon(final WebMods.InstalledMod mod) {
		Identifier cached = MOD_ICON_CACHE.get(mod.file);
		return cached != null ? cached : DEFAULT_MOD_ICON;
	}

	private @Nullable Identifier loadModIconFromStorage(final WebMods.InstalledMod mod) {
		if (mod == null || mod.info.isJavaScript()) {
			return null;
		}
		byte[] archive = WebSaves.readFile(WebMods.DIR + "/" + mod.file);
		if (archive == null || archive.length < 22
				|| archive[0] != 0x50 || archive[1] != 0x4B) {
			return null;
		}
		byte[] png;
		try {
			png = ModJarInspector.extractIconPng(archive, mod.info.id, MAX_ICON_BYTES);
		} finally {
			ModJarInspector.clearUnzipCache();
		}
		if (png == null || png.length < 16 || !isPngMagic(png)) {
			return null;
		}
		try (NativeImage image = NativeImage.read(new ByteArrayInputStream(png))) {
			if (image.getWidth() <= 0 || image.getHeight() <= 0) {
				return null;
			}
			String key = Integer.toHexString(mod.file.hashCode()) + "_" + Integer.toHexString(png.length);
			Identifier loc = Identifier.fromNamespaceAndPath("minecraft_web", "mod/icon/" + key);
			TextureResources resources = TextureResources.from2dImage(() -> "mod_icon_" + key, image);
			TextureResources prev = MOD_ICON_RESOURCES.put(loc, resources);
			this.minecraft.getTextureManager().registerProvider(loc, new ExternalTextureProvider(resources));
			if (prev != null && prev != resources) {
				try {
					prev.close();
				} catch (Throwable ignored) {
				}
			}
			return loc;
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static boolean isPngMagic(final byte[] b) {
		return b.length >= 8
			&& (b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47
			&& b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A;
	}

	private static String categorySummary(final ModrinthClient.ProjectHit hit) {
		StringBuilder sb = new StringBuilder();
		int added = 0;
		for (String cat : hit.categories) {
			if ("fabric".equalsIgnoreCase(cat) || "quilt".equalsIgnoreCase(cat)
					|| "forge".equalsIgnoreCase(cat) || "neoforge".equalsIgnoreCase(cat)
					|| "iris".equalsIgnoreCase(cat) || "optifine".equalsIgnoreCase(cat)) {
				continue;
			}
			if (added > 0) {
				sb.append(" · ");
			}
			sb.append(capitalizeWord(cat));
			if (++added >= 2) {
				break;
			}
		}
		return sb.toString();
	}

	private static String capitalizeWord(final String s) {
		if (s == null || s.isEmpty()) {
			return "";
		}
		return Character.toUpperCase(s.charAt(0)) + s.substring(1).toLowerCase(Locale.ROOT);
	}

	private String fitText(final String text, final int maxWidth) {
		if (text == null || text.isEmpty() || maxWidth <= 0) {
			return "";
		}
		if (this.font.width(text) <= maxWidth) {
			return text;
		}
		int ellipsisW = this.font.width("...");
		if (maxWidth <= ellipsisW) {
			return this.font.plainSubstrByWidth(text, maxWidth);
		}
		return this.font.plainSubstrByWidth(text, maxWidth - ellipsisW) + "...";
	}

	private static String formatBytes(final int bytes) {
		if (bytes >= 1024 * 1024) {
			int tenths = (int) ((bytes * 10L) / (1024L * 1024L));
			return (tenths / 10) + "." + (tenths % 10) + " MB";
		}
		return Math.max(1, bytes / 1024) + " KB";
	}

	private static final class StubTab implements Tab {
		private final FrameLayout emptyLayout = new FrameLayout();

		StubTab() {
		}

		@Override
		public Component getTabExtraNarration() {
			return Component.empty();
		}

		@Override
		public void visitChildren(final Consumer<AbstractWidget> consumer) {
		}

		@Override
		public void doLayout(final ScreenRectangle rectangle) {
		}

		@Override
		public Layout getLayout() {
			return this.emptyLayout;
		}
	}

	private final class ModrinthList extends ObjectSelectionList<ModrinthList.Entry> {
		private boolean rebuilding;

		ModrinthList(final Minecraft minecraft, final int width, final int height, final int y) {
			super(minecraft, width, height, y, 44);
			this.centerListVertically = false;
		}

		void rebuildFromState(final boolean resetScroll) {
			BrowseState state = ModsScreen.this.activeBrowse();
			ModrinthClient.ProjectHit prev = ModsScreen.this.selectedHit();
			String prevId = prev == null ? null : prev.id;
			double prevScroll = resetScroll ? 0.0 : this.scrollAmount();
			this.rebuilding = true;
			try {
				this.clearEntries();

				if (state.loading && state.hits.isEmpty()) {
					String loadingMsg = state.status.isEmpty()
						? ("Loading Modrinth " + state.itemNounPlural + "...")
						: state.status;
					this.addEntry(new Entry(null, loadingMsg, COLOR_MUTED, false));
					this.setSelected(null);
					this.setScrollAmount(0.0);
					return;
				}
				if (state.hits.isEmpty()) {
					String emptyMsg = !state.status.isEmpty()
						? state.status
						: ("No " + state.itemNounPlural + " found.");
					this.addEntry(new Entry(null, emptyMsg, state.statusColor, false));
					this.setSelected(null);
					this.setScrollAmount(0.0);
					return;
				}

				Entry pick = null;
				for (ModrinthClient.ProjectHit hit : state.hits) {
					Entry e = new Entry(hit, null, COLOR_WHITE, false);
					this.addEntry(e);
					if (prevId != null && prevId.equals(hit.id)) {
						pick = e;
					}
				}
				if (state.hasMore) {
					String moreLabel = state.loadingMore
						? ("Loading more " + state.itemNounPlural + "...")
						: ((state.loadMoreFailed ? "Retry Load More (" : "Load More (") + state.hits.size() + " / "
							+ ModrinthClient.formatCount(state.totalHits) + ")");
					this.addEntry(new Entry(null, moreLabel, state.loadMoreFailed ? COLOR_AMBER : COLOR_AQUA, true));
				}
				this.setSelected(pick != null ? pick : this.children().get(0));
				this.setScrollAmount(prevScroll);
			} finally {
				this.rebuilding = false;
			}
		}

		private void maybeAutoLoadMore() {
			if (this.rebuilding) {
				return;
			}
			BrowseState state = ModsScreen.this.activeBrowse();
			if (state.hasMore && !state.loading && !state.loadingMore && !state.loadMoreFailed) {
				int maxScroll = this.maxScrollAmount();
				if (maxScroll > 0 && this.scrollAmount() >= maxScroll - 28.0) {
					ModsScreen.this.startModrinthSearch(true, false);
				}
			}
		}

		@Override
		public void setScrollAmount(final double value) {
			double prev = this.scrollAmount();
			super.setScrollAmount(value);
			if (value > prev) {
				this.maybeAutoLoadMore();
			}
		}

		@Override
		public boolean mouseScrolled(final double mouseX, final double mouseY, final double scrollX, final double scrollY) {
			boolean handled = super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
			if (scrollY < 0.0) {
				this.maybeAutoLoadMore();
			}
			return handled;
		}

		@Override
		public void setSelected(final @Nullable Entry selected) {
			if (selected != null && selected.hit == null) {
				super.setSelected(null);
			} else {
				super.setSelected(selected);
			}
			ModsScreen.this.updateModrinthButtons();
		}

		@Override
		public int getRowWidth() {
			return Math.min(Math.max(200, ModsScreen.this.width - 36), 380);
		}

		final class Entry extends ObjectSelectionList.Entry<Entry> {
			final ModrinthClient.@Nullable ProjectHit hit;
			final @Nullable String message;
			final int messageColor;
			final boolean isLoadMore;
			private boolean cachedInstalled;
			private int cachedInstallRev = Integer.MIN_VALUE;

			Entry(final ModrinthClient.@Nullable ProjectHit hit, final @Nullable String message, final int messageColor, final boolean isLoadMore) {
				this.hit = hit;
				this.message = message;
				this.messageColor = messageColor;
				this.isLoadMore = isLoadMore;
			}

			private boolean isInstalledCached() {
				if (this.hit == null) {
					return false;
				}
				int rev = ModrinthClient.installRevision();
				if (this.cachedInstallRev != rev) {
					this.cachedInstallRev = rev;
					this.cachedInstalled = ModrinthClient.isInstalled(this.hit);
				}
				return this.cachedInstalled;
			}

			@Override
			public void extractContent(final GuiGraphicsExtractor graphics, final boolean hovered) {
				int mouseX = graphics.mouseX();
				int mouseY = graphics.mouseY();
				int x = this.getContentX();
				int y = this.getContentY();
				int w = this.getContentWidth();
				int h = this.getContentHeight();

				if (this.hit == null) {
					if (this.isLoadMore && hovered) {
						graphics.fill(x, y + 2, x + w, y + h - 2, 0x22FFFFFF);
					}
					graphics.centeredText(
						ModsScreen.this.font,
						ModsScreen.this.fitText(this.message == null ? "" : this.message, Math.max(0, w - 8)),
						x + w / 2,
						this.getContentYMiddle() - 4,
						this.messageColor);
					return;
				}

				if (hovered && ModrinthList.this.getSelected() != this) {
					graphics.fill(x, y, x + w, y + h, 0x16FFFFFF);
				}

				int thumbX = x + 2;
				int thumbY = y + Math.max(2, (h - 32) / 2);
				Identifier tex = ModrinthClient.getOrRequestThumbnail(this.hit.iconUrl, null);
				if (tex != null) {
					graphics.blit(
						GuiPipeline.TEXTURED, tex,
						thumbX, thumbY,
						0.0F, 0.0F,
						32, 32,
						ModrinthClient.THUMB_SIZE, ModrinthClient.THUMB_SIZE,
						ModrinthClient.THUMB_SIZE, ModrinthClient.THUMB_SIZE);
				} else {
					graphics.fill(thumbX, thumbY, thumbX + 32, thumbY + 32, this.hit.accentColor());
					graphics.centeredText(ModsScreen.this.font, this.hit.monogram(), thumbX + 16, thumbY + 12, COLOR_WHITE);
				}

				int tx = thumbX + 36;
				int rightEdge = x + w - 4;
				int textW = Math.max(0, rightEdge - tx);
				if (textW <= 0) {
					return;
				}

				int rx = rightEdge;
				if (this.isInstalledCached()) {
					String inst = "Installed";
					int iw = ModsScreen.this.font.width(inst);
					if (rx - iw > tx + 44) {
						rx -= iw;
						graphics.text(ModsScreen.this.font, inst, rx, y + 3, COLOR_ACTIVE_SOFT);
						rx -= 6;
					}
				}

				String dlStr = this.hit.formattedDownloads();
				int dlw = ModsScreen.this.font.width(dlStr);
				if (rx - dlw > tx + 48) {
					rx -= dlw;
					graphics.text(ModsScreen.this.font, dlStr, rx, y + 3, COLOR_LIGHT_GRAY);
					rx -= 6;
				}

				int maxTitleW = Math.max(0, rx - tx);
				if (maxTitleW > 0) {
					String titleStr = this.hit.title.isEmpty() ? this.hit.slug : this.hit.title;
					int tw = ModsScreen.this.font.width(titleStr);
					if (tw <= maxTitleW) {
						graphics.text(ModsScreen.this.font, titleStr, tx, y + 3, COLOR_WHITE);
						if (!this.hit.author.isEmpty() && maxTitleW - tw > 28) {
							String by = " by " + this.hit.author;
							graphics.text(ModsScreen.this.font, ModsScreen.this.fitText(by, maxTitleW - tw), tx + tw, y + 3, COLOR_MUTED);
						}
					} else {
						graphics.text(ModsScreen.this.font, ModsScreen.this.fitText(titleStr, maxTitleW), tx, y + 3, COLOR_WHITE);
					}
				}

				String desc = this.hit.description.replace('\r', ' ').replace('\n', ' ').trim();
				graphics.text(ModsScreen.this.font, ModsScreen.this.fitText(desc, textW), tx, y + 15, COLOR_TEXT_GRAY);

				String loaderStr = this.hit.loaderLabel();
				boolean compatLoader = this.hit.isFabricCompatible();
				int line3X = tx;
				int line3Rem = textW;
				if (!loaderStr.isEmpty() && !compatLoader && line3Rem > 42) {
					String tag = "[" + loaderStr + "]";
					int tagW = ModsScreen.this.font.width(tag);
					graphics.text(ModsScreen.this.font, tag, line3X, y + 27, COLOR_AMBER);
					line3X += tagW + 5;
					line3Rem -= tagW + 5;
				}
				if (this.hit.supportsTarget() && line3Rem > 42) {
					String mcTag = ModrinthClient.TARGET_MC_LABEL;
					int mcW = ModsScreen.this.font.width(mcTag);
					graphics.text(ModsScreen.this.font, mcTag, line3X, y + 27, COLOR_AQUA);
					line3X += mcW + 5;
					line3Rem -= mcW + 5;
					if (line3Rem > 36) {
						String cats = categorySummary(this.hit);
						if (!cats.isEmpty()) {
							graphics.text(ModsScreen.this.font, ModsScreen.this.fitText("· " + cats, line3Rem), line3X, y + 27, COLOR_MUTED);
						}
					}
				} else if (this.hit.isOutdatedMcVersion() && line3Rem > 42) {
					String mcNote = "MC " + this.hit.latestMcVersion();
					int mcW = ModsScreen.this.font.width(mcNote);
					graphics.text(ModsScreen.this.font, mcNote, line3X, y + 27, COLOR_AMBER);
					line3X += mcW + 5;
					line3Rem -= mcW + 5;
					if (line3Rem > 36) {
						String cats = categorySummary(this.hit);
						if (!cats.isEmpty()) {
							graphics.text(ModsScreen.this.font, ModsScreen.this.fitText("· " + cats, line3Rem), line3X, y + 27, COLOR_MUTED);
						}
					}
				} else if (line3Rem > 24) {
					String meta = this.hit.metaSummary();
					if (!meta.isEmpty()) {
						graphics.text(ModsScreen.this.font, ModsScreen.this.fitText(meta, line3Rem), line3X, y + 27, COLOR_MUTED);
					}
				}
			}

			@Override
			public boolean mouseClicked(final MouseButtonEvent event, final boolean doubleClick) {
				if (this.isLoadMore) {
					ModsScreen.this.playClickSound();
					ModsScreen.this.startModrinthSearch(true, false);
					return true;
				}
				if (this.hit == null) {
					return false;
				}
				ModrinthList.this.setSelected(this);
				if (doubleClick && !ModsScreen.this.mrInstalling) {
					ModsScreen.this.playClickSound();
					ModsScreen.this.openSelectedDetails();
					return true;
				}
				return super.mouseClicked(event, doubleClick);
			}

			@Override
			public Component getNarration() {
				if (this.hit == null) {
					return Component.literal(this.message == null ? "" : this.message);
				}
				return Component.translatable("narrator.select", Component.literal(this.hit.title));
			}
		}
	}

	private final class ModList extends ObjectSelectionList<ModList.Entry> {
		ModList(final Minecraft minecraft, final int width, final int height, final int y) {
			super(minecraft, width, height, y, 36);
			this.centerListVertically = false;
			this.reload(ModsScreen.this.selectedModFile, ModsScreen.this.selectedModpackKey);
		}

		void reload(final @Nullable String selectFile) {
			this.reload(selectFile, ModsScreen.this.selectedModpackKey);
		}

		void reload(final @Nullable String selectFile, final @Nullable String selectPackKey) {
			double prevScroll = this.scrollAmount();
			this.clearEntries();
			List<WebMods.InstalledMod> all = WebMods.listMods();
			List<WebMods.InstalledModpack> packs = WebMods.listModpacks();
			ModsScreen.this.prunePendingState(all, packs);
			ModsScreen.this.lastModListCount = all.size();
			ModsScreen.this.lastModListSignature = modListSignature(all, packs);

			if (all.isEmpty() && packs.isEmpty()) {
				this.addEntry(new Entry(null, null, true));
				this.setSelected(null);
				return;
			}

			String q = ModsScreen.this.installedFilterQuery.trim().toLowerCase(Locale.ROOT);
			InstalledFilter mode = ModsScreen.this.installedFilterMode;
			Entry pick = null;
			int shown = 0;

			for (WebMods.InstalledModpack pack : packs) {
				boolean pendingPackDel = ModsScreen.this.isPendingModpackRemoval(pack);
				if (!pendingPackDel && mode != InstalledFilter.ALL) {
					continue;
				}
				if (!q.isEmpty() && !matchesPackFilter(pack, q)) {
					continue;
				}
				Entry entry = new Entry(null, pack, false);
				this.addEntry(entry);
				shown++;
				if (selectPackKey != null && selectPackKey.equalsIgnoreCase(pack.key())) {
					pick = entry;
				}
			}

			for (WebMods.InstalledMod mod : all) {
				boolean pendingDel = ModsScreen.this.isPendingRemoval(mod.file);
				boolean effOn = ModsScreen.this.isEffectiveEnabled(mod);
				if (!pendingDel) {
					if (mode == InstalledFilter.ENABLED && !effOn) {
						continue;
					}
					if (mode == InstalledFilter.DISABLED && effOn) {
						continue;
					}
				}
				if (!q.isEmpty() && !matchesFilter(mod, q)) {
					continue;
				}
				Entry entry = new Entry(mod, null, false);
				this.addEntry(entry);
				shown++;
				if (pick == null && selectFile != null && selectFile.equals(mod.file)) {
					pick = entry;
				}
			}
			if (shown == 0) {
				this.addEntry(new Entry(null, null, false));
				this.setSelected(null);
				this.setScrollAmount(0.0);
				return;
			}
			this.setSelected(pick != null ? pick : this.children().get(0));
			if (prevScroll > 0.0) {
				this.setScrollAmount(Math.min(prevScroll, this.maxScrollAmount()));
			}
		}

		private boolean matchesPackFilter(final WebMods.InstalledModpack pack, final String q) {
			if ("modpack".contains(q) || "pack".equals(q)) {
				return true;
			}
			if (pack.name.toLowerCase(Locale.ROOT).contains(q)) {
				return true;
			}
			if (pack.slug.toLowerCase(Locale.ROOT).contains(q)) {
				return true;
			}
			if (pack.id.toLowerCase(Locale.ROOT).contains(q)) {
				return true;
			}
			return pack.filename.toLowerCase(Locale.ROOT).contains(q);
		}

		private boolean matchesFilter(final WebMods.InstalledMod mod, final String q) {
			if (mod.info.name.toLowerCase(Locale.ROOT).contains(q)) {
				return true;
			}
			if (mod.info.id.toLowerCase(Locale.ROOT).contains(q)) {
				return true;
			}
			if (mod.file.toLowerCase(Locale.ROOT).contains(q)) {
				return true;
			}
			if (mod.info.author.toLowerCase(Locale.ROOT).contains(q)) {
				return true;
			}
			String err = realModError(mod);
			if (err != null && ("error".contains(q) || "failed".contains(q) || err.toLowerCase(Locale.ROOT).contains(q))) {
				return true;
			}
			return mod.info.description.toLowerCase(Locale.ROOT).contains(q);
		}

		@Override
		public void setSelected(final @Nullable Entry selected) {
			if (selected != null && selected.mod == null && selected.modpack == null) {
				super.setSelected(null);
				ModsScreen.this.selectedModFile = null;
				ModsScreen.this.selectedModpackKey = null;
			} else {
				super.setSelected(selected);
				ModsScreen.this.selectedModFile = selected != null && selected.mod != null ? selected.mod.file : null;
				ModsScreen.this.selectedModpackKey = selected != null && selected.modpack != null ? selected.modpack.key() : null;
			}
			ModsScreen.this.transientStatus = null;
			ModsScreen.this.updateButtons();
		}

		@Override
		public int getRowWidth() {
			return Math.min(Math.max(200, ModsScreen.this.width - 36), 380);
		}

		final class Entry extends ObjectSelectionList.Entry<Entry> {
			final WebMods.@Nullable InstalledMod mod;
			final WebMods.@Nullable InstalledModpack modpack;
			final boolean emptyInstallList;
			private @Nullable String cachedPackSummary;
			private int cachedPackSummaryRev = Integer.MIN_VALUE;
			private boolean cachedPackSummaryPending;

			Entry(final WebMods.@Nullable InstalledMod mod, final WebMods.@Nullable InstalledModpack modpack, final boolean emptyInstallList) {
				this.mod = mod;
				this.modpack = modpack;
				this.emptyInstallList = emptyInstallList;
			}

			@Override
			public void extractContent(final GuiGraphicsExtractor graphics, final boolean hovered) {
				int mouseX = graphics.mouseX();
				int mouseY = graphics.mouseY();
				int x = this.getContentX();
				int y = this.getContentY();
				int w = this.getContentWidth();
				int h = this.getContentHeight();

				if (this.modpack != null) {
					this.extractModpackRow(graphics, x, y, w, h, hovered);
					return;
				}

				if (this.mod == null) {
					int availW = Math.max(0, w - 8);
					int centerX = x + w / 2;
					if (!this.emptyInstallList) {
						graphics.centeredText(
							ModsScreen.this.font,
							ModsScreen.this.fitText("No mods match the current filter.", availW),
							centerX,
							this.getContentYMiddle() - 4,
							COLOR_MUTED);
						return;
					}
					if (ModsScreen.this.font.width(EMPTY_HINT) <= availW) {
						graphics.centeredText(ModsScreen.this.font, EMPTY_HINT, centerX, this.getContentYMiddle() - 4, COLOR_MUTED);
					} else {
						graphics.centeredText(ModsScreen.this.font, ModsScreen.this.fitText(EMPTY_HINT_LINE_1, availW), centerX, y + 4, COLOR_MUTED);
						graphics.centeredText(ModsScreen.this.font, ModsScreen.this.fitText(EMPTY_HINT_LINE_2, availW), centerX, y + 17, COLOR_MUTED);
					}
					return;
				}

				boolean pendingDel = ModsScreen.this.isPendingRemoval(this.mod.file);
				if (pendingDel) {
					graphics.fill(x, y, x + w, y + h, 0x28FF3838);
				} else if (hovered && ModList.this.getSelected() != this) {
					graphics.fill(x, y, x + w, y + h, 0x16FFFFFF);
				}

				boolean effEnabled = !pendingDel && ModsScreen.this.isEffectiveEnabled(this.mod);
				String errMsg = pendingDel ? null : realModError(this.mod);
				int engineNote = pendingDel ? WebMods.ENGINE_ROW_NONE : WebMods.engineRowState(this.mod, effEnabled);
				if (hovered && errMsg != null) {
					ModsScreen.this.hoveredErrorTooltip = errMsg.length() > 96 ? (errMsg.substring(0, 93) + "...") : errMsg;
				}

				// Left 32x32 mod icon (pure vanilla blit, no duplicate hover overlay)
				int iconX = x + 2;
				int iconY = y + Math.max(0, (h - 32) / 2);
				Identifier iconTex = getModIcon(this.mod);
				graphics.blit(GuiPipeline.TEXTURED, iconTex, iconX, iconY, 0.0F, 0.0F, 32, 32, 32, 32);
				if (pendingDel) {
					graphics.fill(iconX, iconY, iconX + 32, iconY + 32, 0x88300808);
				} else if (!effEnabled) {
					graphics.fill(iconX, iconY, iconX + 32, iconY + 32, 0x70000000);
				}

				int textX = iconX + 36;
				int rightEdge = x + w - 6;
				int textW = Math.max(0, rightEdge - textX);
				if (textW <= 0) {
					return;
				}

				// Simple vanilla right-aligned Pending Removal / ON / OFF (or Error) state text
				String stateLabel;
				int stateColor;
				if (pendingDel) {
					stateLabel = "Pending Removal";
					stateColor = COLOR_ERROR;
				} else if (errMsg != null) {
					stateLabel = "Error";
					stateColor = COLOR_ERROR;
				} else if (!this.mod.isToggleable()) {
					stateLabel = "Unsupported";
					stateColor = COLOR_MUTED;
				} else if (engineNote == WebMods.ENGINE_ROW_ASIDE) {
					stateLabel = "Not used";
					stateColor = COLOR_MUTED;
				} else if (engineNote == WebMods.ENGINE_ROW_STARTS) {
					stateLabel = "Reload";
					stateColor = COLOR_AMBER;
				} else if (effEnabled) {
					stateLabel = "ON";
					stateColor = COLOR_SUCCESS;
				} else {
					stateLabel = "OFF";
					stateColor = engineNote == WebMods.ENGINE_ROW_STOPS ? COLOR_AMBER : COLOR_MUTED;
				}

				int stateW = ModsScreen.this.font.width(stateLabel);
				int titleRight = rightEdge;
				if (textW > stateW + 24) {
					graphics.text(ModsScreen.this.font, stateLabel, rightEdge - stateW, y + 4, stateColor);
					titleRight = rightEdge - stateW - 8;
				}

				// Line 1: Mod Name + muted version (strikethrough in soft red when pending removal)
				int maxTitleW = Math.max(0, titleRight - textX);
				if (maxTitleW > 0) {
					String name = this.mod.info.name.isEmpty() ? this.mod.file : this.mod.info.name;
					if (pendingDel) {
						String shownName = ModsScreen.this.fitText(name, maxTitleW);
						graphics.text(ModsScreen.this.font,
							Component.literal(shownName).withStyle(s -> s.withStrikethrough(true)),
							textX, y + 4, 0xFFFF9999);
					} else {
						int nameColor = effEnabled ? COLOR_WHITE : COLOR_LIGHT_GRAY;
						int nw = ModsScreen.this.font.width(name);
						if (nw <= maxTitleW) {
							graphics.text(ModsScreen.this.font, name, textX, y + 4, nameColor);
							if (!this.mod.info.version.isEmpty() && maxTitleW - nw > 28) {
								String ver = " " + this.mod.info.version;
								graphics.text(ModsScreen.this.font, ModsScreen.this.fitText(ver, maxTitleW - nw), textX + nw, y + 4, COLOR_MUTED);
							}
						} else {
							graphics.text(ModsScreen.this.font, ModsScreen.this.fitText(name, maxTitleW), textX, y + 4, nameColor);
						}
					}
				}

				// Line 2: Clean 1-line summary (or pending removal notice / concise error)
				String engineText = errMsg != null ? null : WebMods.engineRowText(this.mod, engineNote);
				String summary = pendingDel
					? "Pending removal - click Done to apply, or Undo Remove"
					: (engineText != null ? engineText : buildRowSummary(this.mod, errMsg));
				if (!summary.isEmpty()) {
					int subColor = pendingDel ? 0xFFFFAAAA : (errMsg != null ? COLOR_ERROR
						: (engineText != null && engineNote != WebMods.ENGINE_ROW_ASIDE ? COLOR_AMBER : COLOR_MUTED));
					graphics.text(ModsScreen.this.font, ModsScreen.this.fitText(summary, textW), textX, y + 17, subColor);
				}
			}

			private void extractModpackRow(
					final GuiGraphicsExtractor graphics,
					final int x,
					final int y,
					final int w,
					final int h,
					final boolean hovered) {
				WebMods.InstalledModpack pack = this.modpack;
				if (pack == null) {
					return;
				}
				boolean pendingDel = ModsScreen.this.isPendingModpackRemoval(pack);
				if (pendingDel) {
					graphics.fill(x, y, x + w, y + h, 0x28FF3838);
				} else if (hovered && ModList.this.getSelected() != this) {
					graphics.fill(x, y, x + w, y + h, 0x16FFFFFF);
				}

				int iconX = x + 2;
				int iconY = y + Math.max(0, (h - 32) / 2);
				graphics.fill(iconX, iconY, iconX + 32, iconY + 32, pendingDel ? 0xFF4A1818 : 0xFF33265A);
				graphics.outline(iconX, iconY, 32, 32, pendingDel ? 0xFFFF6666 : 0xFFAA77FF);
				graphics.centeredText(ModsScreen.this.font, "MP", iconX + 16, iconY + 12, pendingDel ? 0xFFFFAAAA : COLOR_AQUA);

				int textX = iconX + 36;
				int rightEdge = x + w - 6;
				int textW = Math.max(0, rightEdge - textX);
				if (textW <= 0) {
					return;
				}

				String stateLabel = pendingDel ? "Pending Removal" : "Modpack";
				int stateColor = pendingDel ? COLOR_ERROR : 0xFFAA77FF;
				int stateW = ModsScreen.this.font.width(stateLabel);
				int titleRight = rightEdge;
				if (textW > stateW + 24) {
					graphics.text(ModsScreen.this.font, stateLabel, rightEdge - stateW, y + 4, stateColor);
					titleRight = rightEdge - stateW - 8;
				}

				int maxTitleW = Math.max(0, titleRight - textX);
				if (maxTitleW > 0) {
					String title = pack.name.isEmpty() ? pack.key() : pack.name;
					if (pendingDel) {
						String shownName = ModsScreen.this.fitText(title, maxTitleW);
						graphics.text(ModsScreen.this.font,
							Component.literal(shownName).withStyle(s -> s.withStrikethrough(true)),
							textX, y + 4, 0xFFFF9999);
					} else {
						int nw = ModsScreen.this.font.width(title);
						if (nw <= maxTitleW) {
							graphics.text(ModsScreen.this.font, title, textX, y + 4, COLOR_WHITE);
							String verPart = !pack.version.isEmpty() ? (" " + pack.version) : "";
							if (!pack.mcVersion.isEmpty()) {
								verPart += (verPart.isEmpty() ? " MC " : " · MC ") + pack.mcVersion;
							}
							if (!verPart.isEmpty() && maxTitleW - nw > 28) {
								graphics.text(ModsScreen.this.font, ModsScreen.this.fitText(verPart, maxTitleW - nw), textX + nw, y + 4, COLOR_MUTED);
							}
						} else {
							graphics.text(ModsScreen.this.font, ModsScreen.this.fitText(title, maxTitleW), textX, y + 4, COLOR_WHITE);
						}
					}
				}

				int curRev = ModsScreen.this.pendingStateRev;
				if (this.cachedPackSummary == null || this.cachedPackSummaryRev != curRev || this.cachedPackSummaryPending != pendingDel) {
					this.cachedPackSummaryRev = curRev;
					this.cachedPackSummaryPending = pendingDel;
					if (pendingDel) {
						int excl = 0;
						int shared = 0;
						List<WebMods.InstalledMod> allMods = WebMods.listMods();
						Set<String> installedSet = new HashSet<>(allMods.size());
						for (WebMods.InstalledMod im : allMods) {
							installedSet.add(im.file);
						}
						for (String mf : pack.modFiles) {
							if (mf == null || !installedSet.contains(mf)) continue;
							if (ModsScreen.this.isPendingRemoval(mf)) {
								excl++;
							} else {
								shared++;
							}
						}
						this.cachedPackSummary = shared > 0
							? ("Pending removal - " + excl + " exclusive " + (excl == 1 ? "mod" : "mods") + " (" + shared + " shared kept) - click Done")
							: ("Pending removal - " + excl + (excl == 1 ? " mod" : " mods") + " - click Done, or Undo Remove");
					} else {
						StringBuilder sb = new StringBuilder();
						int modCount = pack.modFiles.size();
						sb.append(modCount).append(modCount == 1 ? " mod" : " mods");
						if (!pack.resourcePacks.isEmpty()) {
							sb.append(" · ").append(pack.resourcePacks.size()).append(" RP");
						}
						if (!pack.dataPacks.isEmpty()) {
							sb.append(" · ").append(pack.dataPacks.size()).append(" DP");
						}
						int shared = WebMods.getSharedModpackFileCount(pack.key());
						if (shared > 0) {
							sb.append(" · ").append(shared).append(" shared");
						}
						this.cachedPackSummary = sb.toString();
					}
				}
				graphics.text(ModsScreen.this.font, ModsScreen.this.fitText(this.cachedPackSummary, textW), textX, y + 17, pendingDel ? 0xFFFFAAAA : COLOR_MUTED);
			}

			@Override
			public boolean mouseClicked(final MouseButtonEvent event, final boolean doubleClick) {
				if (this.mod == null && this.modpack == null) {
					return false;
				}
				ModList.this.setSelected(this);
				return super.mouseClicked(event, doubleClick);
			}

			@Override
			public Component getNarration() {
				if (this.modpack != null) {
					String nm = this.modpack.name.isEmpty() ? this.modpack.key() : this.modpack.name;
					boolean pending = ModsScreen.this.isPendingModpackRemoval(this.modpack);
					return Component.translatable("narrator.select",
						Component.literal("Modpack " + nm + (pending ? " Pending Removal" : "")));
				}
				if (this.mod == null) {
					return Component.literal(this.emptyInstallList ? EMPTY_HINT : "No mods match filter");
				}
				if (ModsScreen.this.isPendingRemoval(this.mod.file)) {
					return Component.translatable("narrator.select",
						Component.literal(this.mod.info.name + " Pending Removal"));
				}
				boolean on = ModsScreen.this.isEffectiveEnabled(this.mod);
				return Component.translatable("narrator.select",
					Component.literal(this.mod.info.name + (on ? " ON" : " OFF")));
			}
		}

		private String buildRowSummary(final WebMods.InstalledMod mod, final @Nullable String errMsg) {
			if (errMsg != null) {
				return errMsg;
			}
			ModJarInspector.ModInfo info = mod.info;
			if (!info.description.isEmpty()) {
				return info.description.replace('\r', ' ').replace('\n', ' ').trim();
			}
			if (!info.author.isEmpty()) {
				return "by " + info.author;
			}
			return "";
		}
	}

	/** Parse legacy section-sign ({@code §}) formatted strings into a real MC {@link Component}. */
	static Component parseLegacyText(final String raw) {
		if (raw == null || raw.isEmpty()) {
			return Component.empty();
		}
		if (raw.indexOf('\u00A7') < 0) {
			return Component.literal(raw);
		}
		MutableComponent root = Component.empty();
		Style curStyle = Style.EMPTY;
		int len = raw.length();
		int segStart = 0;
		for (int i = 0; i < len; i++) {
			if (raw.charAt(i) == '\u00A7' && i + 1 < len) {
				if (i > segStart) {
					root.append(Component.literal(raw.substring(segStart, i)).withStyle(curStyle));
				}
				char code = Character.toLowerCase(raw.charAt(++i));
				ChatFormatting fmt = ChatFormatting.getByCode(code);
				if (fmt != null) {
					curStyle = curStyle.applyLegacyFormat(fmt);
				}
				segStart = i + 1;
			}
		}
		if (segStart < len) {
			root.append(Component.literal(raw.substring(segStart)).withStyle(curStyle));
		}
		return root;
	}

	/** Exact Minecraft 26.3 bitmap font width for plain or legacy {@code §}-formatted strings. */
	static int measureLegacyTextWidth(final Font font, final String raw) {
		if (font == null || raw == null || raw.isEmpty()) {
			return 0;
		}
		if (raw.indexOf('\u00A7') < 0) {
			return font.width(raw);
		}
		return font.width(parseLegacyText(raw));
	}

	private static final int NATIVE_CMD_STRIDE = 12;
	private static final int NATIVE_OP_FILL = 1;
	private static final int NATIVE_OP_FILL_GRAD = 2;
	private static final int NATIVE_OP_OUTLINE = 3;
	private static final int NATIVE_OP_TEXT = 4;
	private static final int NATIVE_OP_SPRITE = 5;
	private static final int NATIVE_OP_TEXTURE = 6;
	private static final int NATIVE_OP_SCISSOR_PUSH = 7;
	private static final int NATIVE_OP_SCISSOR_POP = 8;
	private static final int NATIVE_OP_POSE_PUSH = 9;
	private static final int NATIVE_OP_POSE_POP = 10;
	private static final int NATIVE_OP_POSE_TRANSLATE = 11;
	private static final int NATIVE_OP_POSE_SCALE = 12;
	private static final int NATIVE_OP_TOOLTIP = 13;
	private static final int NATIVE_OP_MENU_LIST_BG = 14;
	private static final int NATIVE_OP_ITEM = 15;
	private static final int NATIVE_OP_ITEM_DECORATIONS = 16;
	private static final int NATIVE_OP_POSE_ROTATE = 17;
	private static final int NATIVE_OP_DYN_TEX = 18;
	private static final int NATIVE_OP_LINE = 19;
	private static final int NATIVE_OP_BLEND_MODE = 20;

	private static GuiPipeline guiFillAddPipeline;
	private static GuiPipeline guiFillMulPipeline;
	private static GuiPipeline guiFillOpaquePipeline;
	private static GuiPipeline guiTexAddPipeline;
	private static GuiPipeline guiTexMulPipeline;

	private static GuiPipeline resolveNativeFillPipeline(final int mode) {
		return switch (mode) {
			case 1 -> {
				if (guiFillAddPipeline == null) {
					guiFillAddPipeline = GuiPipeline.of(() -> com.mojang.blaze3d.pipeline.RenderPipeline.builder()
						.withLocation("pipeline/webmods_gui_fill_add")
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.GLOBALS)
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.PROJECTION)
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.DYNAMIC_TRANSFORMS)
						.withVertexShader("core/gui")
						.withFragmentShader("core/gui")
						.withColorTargetState(new com.mojang.renderpearl.api.pipeline.ColorTargetState(
							com.mojang.renderpearl.api.pipeline.BlendFunction.ADDITIVE))
						.withVertexBinding(0, com.mojang.blaze3d.vertex.DefaultVertexFormat.POSITION_COLOR)
						.withPrimitiveTopology(com.mojang.renderpearl.api.pipeline.PrimitiveTopology.QUADS)
						.build());
				}
				yield guiFillAddPipeline;
			}
			case 2 -> {
				if (guiFillMulPipeline == null) {
					guiFillMulPipeline = GuiPipeline.of(() -> com.mojang.blaze3d.pipeline.RenderPipeline.builder()
						.withLocation("pipeline/webmods_gui_fill_mul")
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.GLOBALS)
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.PROJECTION)
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.DYNAMIC_TRANSFORMS)
						.withVertexShader("core/gui")
						.withFragmentShader("core/gui")
						.withColorTargetState(new com.mojang.renderpearl.api.pipeline.ColorTargetState(
							new com.mojang.renderpearl.api.pipeline.BlendFunction(
								com.mojang.renderpearl.api.pipeline.BlendFactor.DST_COLOR,
								com.mojang.renderpearl.api.pipeline.BlendFactor.ONE_MINUS_SRC_ALPHA,
								com.mojang.renderpearl.api.pipeline.BlendFactor.ZERO,
								com.mojang.renderpearl.api.pipeline.BlendFactor.ONE)))
						.withVertexBinding(0, com.mojang.blaze3d.vertex.DefaultVertexFormat.POSITION_COLOR)
						.withPrimitiveTopology(com.mojang.renderpearl.api.pipeline.PrimitiveTopology.QUADS)
						.build());
				}
				yield guiFillMulPipeline;
			}
			case 3 -> {
				if (guiFillOpaquePipeline == null) {
					guiFillOpaquePipeline = GuiPipeline.of(() -> com.mojang.blaze3d.pipeline.RenderPipeline.builder()
						.withLocation("pipeline/webmods_gui_fill_opaque")
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.GLOBALS)
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.PROJECTION)
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.DYNAMIC_TRANSFORMS)
						.withVertexShader("core/gui")
						.withFragmentShader("core/gui")
						.withColorTargetState(com.mojang.renderpearl.api.pipeline.ColorTargetState.DEFAULT)
						.withVertexBinding(0, com.mojang.blaze3d.vertex.DefaultVertexFormat.POSITION_COLOR)
						.withPrimitiveTopology(com.mojang.renderpearl.api.pipeline.PrimitiveTopology.QUADS)
						.build());
				}
				yield guiFillOpaquePipeline;
			}
			case 4 -> GuiPipeline.INVERT;
			default -> GuiPipeline.DEFAULT;
		};
	}

	private static GuiPipeline resolveNativeTexPipeline(final int mode) {
		return switch (mode) {
			case 1 -> {
				if (guiTexAddPipeline == null) {
					guiTexAddPipeline = GuiPipeline.of(() -> com.mojang.blaze3d.pipeline.RenderPipeline.builder()
						.withLocation("pipeline/webmods_gui_tex_add")
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.GLOBALS)
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.PROJECTION)
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.DYNAMIC_TRANSFORMS)
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.SAMPLER0)
						.withVertexShader("core/position_tex_color")
						.withFragmentShader("core/position_tex_color")
						.withColorTargetState(new com.mojang.renderpearl.api.pipeline.ColorTargetState(
							com.mojang.renderpearl.api.pipeline.BlendFunction.ADDITIVE))
						.withVertexBinding(0, com.mojang.blaze3d.vertex.DefaultVertexFormat.POSITION_TEX_COLOR)
						.withPrimitiveTopology(com.mojang.renderpearl.api.pipeline.PrimitiveTopology.QUADS)
						.build());
				}
				yield guiTexAddPipeline;
			}
			case 2 -> {
				if (guiTexMulPipeline == null) {
					guiTexMulPipeline = GuiPipeline.of(() -> com.mojang.blaze3d.pipeline.RenderPipeline.builder()
						.withLocation("pipeline/webmods_gui_tex_mul")
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.GLOBALS)
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.PROJECTION)
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.DYNAMIC_TRANSFORMS)
						.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.SAMPLER0)
						.withVertexShader("core/position_tex_color")
						.withFragmentShader("core/position_tex_color")
						.withColorTargetState(new com.mojang.renderpearl.api.pipeline.ColorTargetState(
							new com.mojang.renderpearl.api.pipeline.BlendFunction(
								com.mojang.renderpearl.api.pipeline.BlendFactor.DST_COLOR,
								com.mojang.renderpearl.api.pipeline.BlendFactor.ONE_MINUS_SRC_ALPHA,
								com.mojang.renderpearl.api.pipeline.BlendFactor.ZERO,
								com.mojang.renderpearl.api.pipeline.BlendFactor.ONE)))
						.withVertexBinding(0, com.mojang.blaze3d.vertex.DefaultVertexFormat.POSITION_TEX_COLOR)
						.withPrimitiveTopology(com.mojang.renderpearl.api.pipeline.PrimitiveTopology.QUADS)
						.build());
				}
				yield guiTexMulPipeline;
			}
			case 3 -> GuiPipeline.OPAQUE_TEXTURED_BACKGROUND;
			case 4 -> GuiPipeline.CROSSHAIR;
			default -> GuiPipeline.TEXTURED;
		};
	}

	private static String cmdStrAt(final @Nullable String[] packed, final int index) {
		if (packed != null) {
			return (index >= 0 && index < packed.length) ? packed[index] : "";
		}
		return WebMods.getModScreenCmdStr(index);
	}

	private static final Identifier NATIVE_MENU_LIST_BG =
		Identifier.withDefaultNamespace("textures/gui/menu_list_background.png");
	private static final Identifier NATIVE_INWORLD_MENU_LIST_BG =
		Identifier.withDefaultNamespace("textures/gui/inworld_menu_list_background.png");
	private static final Identifier NATIVE_INWORLD_HEADER_SEPARATOR =
		Identifier.withDefaultNamespace("textures/gui/inworld_header_separator.png");
	private static final Identifier NATIVE_INWORLD_FOOTER_SEPARATOR =
		Identifier.withDefaultNamespace("textures/gui/inworld_footer_separator.png");
	private static final int MAX_NATIVE_ID_CACHE = 512;
	private static final int MAX_RESOLVED_SPRITE_CACHE = 1024;
	private static final int MAX_MISSING_SPRITES = 128;
	private static final Map<String, Identifier> NATIVE_ID_CACHE = new HashMap<>();
	private static final Map<Identifier, ResolvedSprite> RESOLVED_SPRITE_CACHE = new HashMap<>();
	private static final Map<Identifier, Identifier> RESOLVED_TEX_CACHE = new HashMap<>();
	private static final Set<String> MISSING_SPRITE_IDS = new LinkedHashSet<>();
	private static @Nullable ResourceManager cachedSpriteRm;
	private static @Nullable TextureAtlasSprite cachedGuiMissingRef;
	private static boolean atlasJsonIndexed;
	private static final Map<Identifier, Identifier> ATLAS_JSON_SINGLE = new HashMap<>();
	private static final List<AtlasDirSource> ATLAS_JSON_DIRS = new ArrayList<>();

	private static final int SPRITE_KIND_GUI_ATLAS = 0;
	private static final int SPRITE_KIND_OTHER_ATLAS = 1;
	private static final int SPRITE_KIND_DIRECT_STRETCH = 2;
	private static final int SPRITE_KIND_DIRECT_TILE = 3;
	private static final int SPRITE_KIND_DIRECT_NINE_SLICE = 4;
	private static final int SPRITE_KIND_MISSING = 5;

	private static final class AtlasDirSource {
		final String source;
		final String prefix;

		AtlasDirSource(final String source, final String prefix) {
			this.source = source;
			this.prefix = prefix;
		}
	}

	private static final class ResolvedSprite {
		final int kind;
		final @Nullable Identifier atlasId;
		final Identifier targetId;
		final int srcW;
		final int srcH;
		final int imgW;
		final int imgH;
		final int left;
		final int top;
		final int right;
		final int bottom;
		final boolean stretchInner;

		ResolvedSprite(
				final int kind, final @Nullable Identifier atlasId, final Identifier targetId,
				final int srcW, final int srcH, final int imgW, final int imgH,
				final int left, final int top, final int right, final int bottom, final boolean stretchInner) {
			this.kind = kind;
			this.atlasId = atlasId;
			this.targetId = targetId;
			this.srcW = srcW;
			this.srcH = srcH;
			this.imgW = imgW;
			this.imgH = imgH;
			this.left = left;
			this.top = top;
			this.right = right;
			this.bottom = bottom;
			this.stretchInner = stretchInner;
		}
	}

	/** Invalidate cached multi-atlas &amp; ResourceManager sprite lookups (called on resource-pack reload). */
	static void invalidateNativeSpriteCache() {
		RESOLVED_SPRITE_CACHE.clear();
		RESOLVED_TEX_CACHE.clear();
		MISSING_SPRITE_IDS.clear();
		ATLAS_JSON_SINGLE.clear();
		ATLAS_JSON_DIRS.clear();
		atlasJsonIndexed = false;
		cachedSpriteRm = null;
		cachedGuiMissingRef = null;
	}

	/** Snapshot of unresolved sprite/texture IDs seen during native replay for diagnostics. */
	static List<String> getMissingNativeSpritesSnapshot() {
		return new ArrayList<>(MISSING_SPRITE_IDS);
	}

	private static void ensureSpriteCacheCurrent(final Minecraft mc) {
		ResourceManager rm = mc.getResourceManager();
		TextureAtlasSprite guiMissing = null;
		try {
			AtlasManager am = mc.getAtlasManager();
			if (am != null) {
				TextureAtlas guiAtlas = am.getAtlasOrThrow(AtlasIds.GUI);
				if (guiAtlas != null) {
					guiMissing = guiAtlas.getSprite(MissingTextureAtlasSprite.getLocation());
				}
			}
		} catch (Throwable ignored) {
		}
		if (rm != cachedSpriteRm || guiMissing != cachedGuiMissingRef) {
			invalidateNativeSpriteCache();
			cachedSpriteRm = rm;
			cachedGuiMissingRef = guiMissing;
		}
	}

	private static boolean isMissingAtlasSprite(final @Nullable TextureAtlasSprite spr) {
		if (spr == null || spr.contents() == null) {
			return true;
		}
		return MissingTextureAtlasSprite.getLocation().equals(spr.contents().name());
	}

	private static void indexAtlasJsonSources(final ResourceManager rm) {
		if (atlasJsonIndexed) {
			return;
		}
		atlasJsonIndexed = true;
		try {
			Map<Identifier, List<Resource>> stacks = rm.listResourceStacks("atlases", rid -> rid.getPath().endsWith(".json"));
			Set<String> seenDirs = new HashSet<>();
			for (List<Resource> stack : stacks.values()) {
				for (Resource res : stack) {
					try (BufferedReader reader = res.openAsReader()) {
						JsonElement rootEl = JsonParser.parseReader(reader);
						if (rootEl == null || !rootEl.isJsonObject()) {
							continue;
						}
						JsonElement srcEl = rootEl.getAsJsonObject().get("sources");
						if (srcEl == null || !srcEl.isJsonArray()) {
							continue;
						}
						JsonArray arr = srcEl.getAsJsonArray();
						for (JsonElement item : arr) {
							if (item == null || !item.isJsonObject()) {
								continue;
							}
							JsonObject o = item.getAsJsonObject();
							String type = o.has("type") && o.get("type").isJsonPrimitive() ? o.get("type").getAsString() : "";
							if ("directory".equals(type) || "minecraft:directory".equals(type)) {
								String src = o.has("source") && o.get("source").isJsonPrimitive() ? o.get("source").getAsString() : "";
								String pref = o.has("prefix") && o.get("prefix").isJsonPrimitive() ? o.get("prefix").getAsString() : "";
								while (src.startsWith("/")) src = src.substring(1);
								while (src.endsWith("/")) src = src.substring(0, src.length() - 1);
								while (pref.startsWith("/")) pref = pref.substring(1);
								if (!src.isEmpty() && seenDirs.add(src + "\t" + pref)) {
									ATLAS_JSON_DIRS.add(new AtlasDirSource(src, pref));
								}
							} else if ("single".equals(type) || "minecraft:single".equals(type)) {
								String rStr = o.has("resource") && o.get("resource").isJsonPrimitive() ? o.get("resource").getAsString() : "";
								String sStr = o.has("sprite") && o.get("sprite").isJsonPrimitive() ? o.get("sprite").getAsString() : rStr;
								Identifier rId = Identifier.tryParse(rStr);
								Identifier sId = Identifier.tryParse(sStr);
								if (rId != null && sId != null) {
									ATLAS_JSON_SINGLE.put(sId, toTexturePngIdentifier(rId));
								}
							}
						}
					} catch (Throwable ignored) {
					}
				}
			}
		} catch (Throwable ignored) {
		}
	}

	private static Identifier toTexturePngIdentifier(final Identifier raw) {
		String p = raw.getPath();
		if (!p.startsWith("textures/")) {
			p = "textures/" + p;
		}
		if (!p.endsWith(".png")) {
			p = p + ".png";
		}
		Identifier parsed = Identifier.tryBuild(raw.getNamespace(), p);
		return parsed != null ? parsed : raw;
	}

	private static @Nullable Identifier stripTexturesAndPng(final Identifier id) {
		String p = id.getPath();
		boolean changed = false;
		if (p.startsWith("textures/gui/sprites/")) {
			p = p.substring("textures/gui/sprites/".length());
			changed = true;
		} else if (p.startsWith("textures/")) {
			p = p.substring("textures/".length());
			changed = true;
		}
		if (p.endsWith(".png")) {
			p = p.substring(0, p.length() - 4);
			changed = true;
		}
		return changed && !p.isEmpty() ? Identifier.tryBuild(id.getNamespace(), p) : null;
	}

	private static int[] readPngDimensions(final Resource res) {
		try (InputStream in = res.open()) {
			byte[] hdr = new byte[24];
			int read = 0;
			while (read < 24) {
				int n = in.read(hdr, read, 24 - read);
				if (n <= 0) {
					break;
				}
				read += n;
			}
			if (read == 24
					&& (hdr[0] & 0xFF) == 0x89 && hdr[1] == 'P' && hdr[2] == 'N' && hdr[3] == 'G'
					&& hdr[12] == 'I' && hdr[13] == 'H' && hdr[14] == 'D' && hdr[15] == 'R') {
				int pw = ((hdr[16] & 0xFF) << 24) | ((hdr[17] & 0xFF) << 16) | ((hdr[18] & 0xFF) << 8) | (hdr[19] & 0xFF);
				int ph = ((hdr[20] & 0xFF) << 24) | ((hdr[21] & 0xFF) << 16) | ((hdr[22] & 0xFF) << 8) | (hdr[23] & 0xFF);
				if (pw > 0 && ph > 0 && pw <= 16384 && ph <= 16384) {
					return new int[]{pw, ph};
				}
			}
		} catch (Throwable ignored) {
		}
		return new int[]{0, 0};
	}

	private static @Nullable ResolvedSprite tryLoadDirectResourceSprite(final ResourceManager rm, final @Nullable Identifier texId) {
		if (texId == null) {
			return null;
		}
		try {
			Optional<Resource> opt = rm.getResource(texId);
			if (opt.isEmpty()) {
				return null;
			}
			Resource res = opt.get();
			int[] dims = readPngDimensions(res);
			int imgW = dims[0];
			int imgH = dims[1];
			GuiSpriteScaling scaling = null;
			try {
				Optional<GuiMetadataSection> meta = res.metadata().getSection(GuiMetadataSection.TYPE);
				if (meta.isPresent()) {
					scaling = meta.get().scaling();
				}
			} catch (Throwable ignored) {
			}
			if (scaling instanceof GuiSpriteScaling.NineSlice ns) {
				GuiSpriteScaling.NineSlice.Border b = ns.border();
				int sw = ns.width() > 0 ? ns.width() : (imgW > 0 ? imgW : 16);
				int sh = ns.height() > 0 ? ns.height() : (imgH > 0 ? imgH : 16);
				return new ResolvedSprite(
					SPRITE_KIND_DIRECT_NINE_SLICE, null, texId,
					sw, sh, imgW > 0 ? imgW : sw, imgH > 0 ? imgH : sh,
					b.left(), b.top(), b.right(), b.bottom(), ns.stretchInner());
			}
			if (scaling instanceof GuiSpriteScaling.Tile tl) {
				int tw = tl.width() > 0 ? tl.width() : (imgW > 0 ? imgW : 16);
				int th = tl.height() > 0 ? tl.height() : (imgH > 0 ? imgH : 16);
				return new ResolvedSprite(
					SPRITE_KIND_DIRECT_TILE, null, texId,
					tw, th, imgW > 0 ? imgW : tw, imgH > 0 ? imgH : th,
					0, 0, 0, 0, false);
			}
			return new ResolvedSprite(
				SPRITE_KIND_DIRECT_STRETCH, null, texId,
				imgW, imgH, imgW, imgH,
				0, 0, 0, 0, true);
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static ResolvedSprite resolveNativeSprite(final Minecraft mc, final Identifier id) {
		ensureSpriteCacheCurrent(mc);
		ResolvedSprite cached = RESOLVED_SPRITE_CACHE.get(id);
		if (cached != null) {
			return cached;
		}
		if (RESOLVED_SPRITE_CACHE.size() >= MAX_RESOLVED_SPRITE_CACHE) {
			RESOLVED_SPRITE_CACHE.clear();
		}
		Identifier stripped = stripTexturesAndPng(id);
		AtlasManager am = mc.getAtlasManager();
		TextureAtlas guiAtlas = null;
		// Tier 1: vanilla GUI atlas (native .mcmeta 9-slice/tile/stretch + animated UVs)
		if (am != null) {
			try {
				guiAtlas = am.getAtlasOrThrow(AtlasIds.GUI);
				if (guiAtlas != null) {
					if (!isMissingAtlasSprite(guiAtlas.getSprite(id))) {
						ResolvedSprite r = new ResolvedSprite(SPRITE_KIND_GUI_ATLAS, AtlasIds.GUI, id, 0, 0, 0, 0, 0, 0, 0, 0, false);
						RESOLVED_SPRITE_CACHE.put(id, r);
						return r;
					}
					if (stripped != null && !isMissingAtlasSprite(guiAtlas.getSprite(stripped))) {
						ResolvedSprite r = new ResolvedSprite(SPRITE_KIND_GUI_ATLAS, AtlasIds.GUI, stripped, 0, 0, 0, 0, 0, 0, 0, 0, false);
						RESOLVED_SPRITE_CACHE.put(id, r);
						return r;
					}
				}
			} catch (Throwable ignored) {
			}
			// Tier 2: ALL other loaded MC 26.3 atlases (BLOCKS, ITEMS, PARTICLES, MAP_DECORATIONS, PAINTINGS, custom mod atlases, etc.)
			final Identifier[] foundAtlas = new Identifier[2];
			try {
				am.forEach((atlasId, atlas) -> {
					if (foundAtlas[0] != null || atlas == null || AtlasIds.GUI.equals(atlasId)) {
						return;
					}
					if (!isMissingAtlasSprite(atlas.getSprite(id))) {
						foundAtlas[0] = atlasId;
						foundAtlas[1] = id;
					} else if (stripped != null && !isMissingAtlasSprite(atlas.getSprite(stripped))) {
						foundAtlas[0] = atlasId;
						foundAtlas[1] = stripped;
					}
				});
			} catch (Throwable ignored) {
			}
			if (foundAtlas[0] != null) {
				ResolvedSprite r = new ResolvedSprite(SPRITE_KIND_OTHER_ATLAS, foundAtlas[0], foundAtlas[1], 0, 0, 0, 0, 0, 0, 0, 0, false);
				RESOLVED_SPRITE_CACHE.put(id, r);
				return r;
			}
		}
		// Tier 3: Universal assets/*/atlases/*.json + direct ResourceManager PNG + .png.mcmeta (nine_slice / tile / stretch)
		ResourceManager rm = mc.getResourceManager();
		if (rm != null) {
			indexAtlasJsonSources(rm);
			String ns = id.getNamespace();
			String path = id.getPath();
			List<Identifier> candidates = new ArrayList<>(8);
			Identifier singleHit = ATLAS_JSON_SINGLE.get(id);
			if (singleHit != null) {
				candidates.add(singleHit);
			}
			for (int di = 0; di < ATLAS_JSON_DIRS.size(); di++) {
				AtlasDirSource ds = ATLAS_JSON_DIRS.get(di);
				if (ds.prefix.isEmpty() || path.startsWith(ds.prefix)) {
					String rest = path.substring(ds.prefix.length());
					if (!rest.isEmpty()) {
						Identifier cand = Identifier.tryBuild(ns, "textures/" + ds.source + "/" + rest + (rest.endsWith(".png") ? "" : ".png"));
						if (cand != null) {
							candidates.add(cand);
						}
					}
				}
			}
			if (path.startsWith("textures/") && path.endsWith(".png")) {
				candidates.add(id);
			}
			String noPng = path.endsWith(".png") ? path.substring(0, path.length() - 4) : path;
			Identifier c1 = Identifier.tryBuild(ns, "textures/gui/sprites/" + noPng + ".png");
			Identifier c2 = Identifier.tryBuild(ns, "textures/" + noPng + ".png");
			Identifier c3 = Identifier.tryBuild(ns, "textures/gui/" + noPng + ".png");
			if (c1 != null) candidates.add(c1);
			if (c2 != null) candidates.add(c2);
			if (c3 != null) candidates.add(c3);
			if (noPng.indexOf('/') < 0) {
				// Also check GUI atlas icons/ prefix for mods referencing bare icon names from textures/gui/sprites/icons/
				if (guiAtlas != null) {
					Identifier iconSpriteId = Identifier.tryBuild(ns, "icons/" + noPng);
					if (iconSpriteId != null && !isMissingAtlasSprite(guiAtlas.getSprite(iconSpriteId))) {
						ResolvedSprite r = new ResolvedSprite(SPRITE_KIND_GUI_ATLAS, AtlasIds.GUI, iconSpriteId, 0, 0, 0, 0, 0, 0, 0, 0, false);
						RESOLVED_SPRITE_CACHE.put(id, r);
						return r;
					}
				}
				Identifier c4 = Identifier.tryBuild(ns, "textures/gui/sprites/icons/" + noPng + ".png");
				Identifier c5 = Identifier.tryBuild(ns, "textures/icons/" + noPng + ".png");
				if (c4 != null) candidates.add(c4);
				if (c5 != null) candidates.add(c5);
			}
			for (int ci = 0; ci < candidates.size(); ci++) {
				ResolvedSprite direct = tryLoadDirectResourceSprite(rm, candidates.get(ci));
				if (direct != null) {
					RESOLVED_SPRITE_CACHE.put(id, direct);
					return direct;
				}
			}
		}
		// Tier 4: Missing — record once for __webcraftModDiagnostics() (zero silent black-holes)
		if (MISSING_SPRITE_IDS.size() < MAX_MISSING_SPRITES) {
			MISSING_SPRITE_IDS.add(id.toString());
		}
		ResolvedSprite miss = new ResolvedSprite(SPRITE_KIND_MISSING, null, id, 0, 0, 0, 0, 0, 0, 0, 0, false);
		RESOLVED_SPRITE_CACHE.put(id, miss);
		return miss;
	}

	private static void drawTiledTextureRegion(
			final GuiGraphicsExtractor graphics, final Identifier texId,
			final int dstX, final int dstY, final int dstW, final int dstH,
			final int srcU, final int srcV, final int tileW, final int tileH,
			final int imgW, final int imgH, final int tint) {
		if (dstW <= 0 || dstH <= 0 || tileW <= 0 || tileH <= 0) {
			return;
		}
		for (int oy = 0; oy < dstH; oy += tileH) {
			int ch = Math.min(tileH, dstH - oy);
			for (int ox = 0; ox < dstW; ox += tileW) {
				int cw = Math.min(tileW, dstW - ox);
				graphics.blit(GuiPipeline.TEXTURED, texId, dstX + ox, dstY + oy, (float) srcU, (float) srcV, cw, ch, cw, ch, imgW, imgH, tint);
			}
		}
	}

	private static void drawDirectNineSlice(
			final GuiGraphicsExtractor graphics, final ResolvedSprite rs,
			final int x, final int y, final int w, final int h, final int tint) {
		int sw = rs.srcW;
		int sh = rs.srcH;
		int iw = rs.imgW > 0 ? rs.imgW : sw;
		int ih = rs.imgH > 0 ? rs.imgH : sh;
		int bl = Math.min(rs.left, w / 2);
		int br = Math.min(rs.right, w - bl);
		int bt = Math.min(rs.top, h / 2);
		int bb = Math.min(rs.bottom, h - bt);
		int sMidW = Math.max(0, sw - rs.left - rs.right);
		int sMidH = Math.max(0, sh - rs.top - rs.bottom);
		int dMidW = Math.max(0, w - bl - br);
		int dMidH = Math.max(0, h - bt - bb);
		Identifier tex = rs.targetId;
		// 4 corners
		if (bl > 0 && bt > 0) {
			graphics.blit(GuiPipeline.TEXTURED, tex, x, y, 0.0F, 0.0F, bl, bt, bl, bt, iw, ih, tint);
		}
		if (br > 0 && bt > 0) {
			graphics.blit(GuiPipeline.TEXTURED, tex, x + w - br, y, (float) (sw - br), 0.0F, br, bt, br, bt, iw, ih, tint);
		}
		if (bl > 0 && bb > 0) {
			graphics.blit(GuiPipeline.TEXTURED, tex, x, y + h - bb, 0.0F, (float) (sh - bb), bl, bb, bl, bb, iw, ih, tint);
		}
		if (br > 0 && bb > 0) {
			graphics.blit(GuiPipeline.TEXTURED, tex, x + w - br, y + h - bb, (float) (sw - br), (float) (sh - bb), br, bb, br, bb, iw, ih, tint);
		}
		// Edges & center
		if (rs.stretchInner) {
			if (dMidW > 0 && bt > 0 && sMidW > 0) {
				graphics.blit(GuiPipeline.TEXTURED, tex, x + bl, y, (float) rs.left, 0.0F, dMidW, bt, sMidW, bt, iw, ih, tint);
			}
			if (dMidW > 0 && bb > 0 && sMidW > 0) {
				graphics.blit(GuiPipeline.TEXTURED, tex, x + bl, y + h - bb, (float) rs.left, (float) (sh - bb), dMidW, bb, sMidW, bb, iw, ih, tint);
			}
			if (bl > 0 && dMidH > 0 && sMidH > 0) {
				graphics.blit(GuiPipeline.TEXTURED, tex, x, y + bt, 0.0F, (float) rs.top, bl, dMidH, bl, sMidH, iw, ih, tint);
			}
			if (br > 0 && dMidH > 0 && sMidH > 0) {
				graphics.blit(GuiPipeline.TEXTURED, tex, x + w - br, y + bt, (float) (sw - br), (float) rs.top, br, dMidH, br, sMidH, iw, ih, tint);
			}
			if (dMidW > 0 && dMidH > 0 && sMidW > 0 && sMidH > 0) {
				graphics.blit(GuiPipeline.TEXTURED, tex, x + bl, y + bt, (float) rs.left, (float) rs.top, dMidW, dMidH, sMidW, sMidH, iw, ih, tint);
			}
		} else {
			if (dMidW > 0 && bt > 0 && sMidW > 0) {
				drawTiledTextureRegion(graphics, tex, x + bl, y, dMidW, bt, rs.left, 0, sMidW, bt, iw, ih, tint);
			}
			if (dMidW > 0 && bb > 0 && sMidW > 0) {
				drawTiledTextureRegion(graphics, tex, x + bl, y + h - bb, dMidW, bb, rs.left, sh - bb, sMidW, bb, iw, ih, tint);
			}
			if (bl > 0 && dMidH > 0 && sMidH > 0) {
				drawTiledTextureRegion(graphics, tex, x, y + bt, bl, dMidH, 0, rs.top, bl, sMidH, iw, ih, tint);
			}
			if (br > 0 && dMidH > 0 && sMidH > 0) {
				drawTiledTextureRegion(graphics, tex, x + w - br, y + bt, br, dMidH, sw - br, rs.top, br, sMidH, iw, ih, tint);
			}
			if (dMidW > 0 && dMidH > 0 && sMidW > 0 && sMidH > 0) {
				drawTiledTextureRegion(graphics, tex, x + bl, y + bt, dMidW, dMidH, rs.left, rs.top, sMidW, sMidH, iw, ih, tint);
			}
		}
	}

	private static void drawResolvedNativeSprite(
			final GuiGraphicsExtractor graphics, final Minecraft mc, final Identifier id,
			final int x, final int y, final int w, final int h, final int tint,
			final int texW, final int texH, final int u, final int v) {
		ResolvedSprite rs = resolveNativeSprite(mc, id);
		switch (rs.kind) {
			case SPRITE_KIND_GUI_ATLAS -> {
				if (texW > 0 && texH > 0) {
					graphics.blitSprite(GuiPipeline.TEXTURED, rs.targetId, texW, texH, u, v, x, y, w, h, tint);
				} else {
					graphics.blitSprite(GuiPipeline.TEXTURED, rs.targetId, x, y, w, h, tint);
				}
			}
			case SPRITE_KIND_OTHER_ATLAS -> {
				AtlasManager am = mc.getAtlasManager();
				TextureAtlasSprite spr = (am != null && rs.atlasId != null)
					? am.getAtlasOrThrow(rs.atlasId).getSprite(rs.targetId) : null;
				if (spr != null && !isMissingAtlasSprite(spr)) {
					if (texW > 0 && texH > 0 && (u != 0 || v != 0 || w != texW || h != texH)) {
						graphics.enableScissor(x, y, x + w, y + h);
						try {
							graphics.blitSprite(GuiPipeline.TEXTURED, spr, x - u, y - v, texW, texH, tint);
						} finally {
							graphics.disableScissor();
						}
					} else {
						graphics.blitSprite(GuiPipeline.TEXTURED, spr, x, y, w, h, tint);
					}
				}
			}
			case SPRITE_KIND_DIRECT_NINE_SLICE -> {
				if (texW > 0 && texH > 0 && (u != 0 || v != 0 || w != texW || h != texH)) {
					graphics.enableScissor(x, y, x + w, y + h);
					try {
						drawDirectNineSlice(graphics, rs, x - u, y - v, texW, texH, tint);
					} finally {
						graphics.disableScissor();
					}
				} else {
					drawDirectNineSlice(graphics, rs, x, y, w, h, tint);
				}
			}
			case SPRITE_KIND_DIRECT_TILE -> {
				drawTiledTextureRegion(graphics, rs.targetId, x, y, w, h, u, v, rs.srcW, rs.srcH, rs.imgW, rs.imgH, tint);
			}
			case SPRITE_KIND_DIRECT_STRETCH -> {
				int iw = rs.imgW > 0 ? rs.imgW : (texW > 0 ? texW : w);
				int ih = rs.imgH > 0 ? rs.imgH : (texH > 0 ? texH : h);
				if (texW > 0 && texH > 0) {
					graphics.blit(GuiPipeline.TEXTURED, rs.targetId, x, y, (float) u, (float) v, w, h, w, h, texW, texH, tint);
				} else {
					graphics.blit(GuiPipeline.TEXTURED, rs.targetId, x, y, 0.0F, 0.0F, w, h, iw, ih, iw, ih, tint);
				}
			}
			default -> {
				if (texW > 0 && texH > 0) {
					graphics.blitSprite(GuiPipeline.TEXTURED, id, texW, texH, u, v, x, y, w, h, tint);
				} else {
					graphics.blitSprite(GuiPipeline.TEXTURED, id, x, y, w, h, tint);
				}
			}
		}
	}

	private static Identifier resolveNativeTextureId(final Minecraft mc, final Identifier id) {
		ensureSpriteCacheCurrent(mc);
		Identifier cached = RESOLVED_TEX_CACHE.get(id);
		if (cached != null) {
			return cached;
		}
		if (RESOLVED_TEX_CACHE.size() >= MAX_RESOLVED_SPRITE_CACHE) {
			RESOLVED_TEX_CACHE.clear();
		}
		String p = id.getPath();
		// Skip ResourceManager check for dynamic/generated runtime textures and atlas textures
		if (p.startsWith("dynamic/") || p.startsWith("textures/atlas/")) {
			RESOLVED_TEX_CACHE.put(id, id);
			return id;
		}
		ResourceManager rm = mc.getResourceManager();
		if (rm != null) {
			if (rm.getResource(id).isPresent()) {
				RESOLVED_TEX_CACHE.put(id, id);
				return id;
			}
			if (!p.endsWith(".png") || !p.startsWith("textures/")) {
				String base = p.endsWith(".png") ? p.substring(0, p.length() - 4) : p;
				Identifier t1 = Identifier.tryBuild(id.getNamespace(), "textures/" + base + ".png");
				if (t1 != null && rm.getResource(t1).isPresent()) {
					RESOLVED_TEX_CACHE.put(id, t1);
					return t1;
				}
				Identifier t2 = Identifier.tryBuild(id.getNamespace(), "textures/gui/sprites/" + base + ".png");
				if (t2 != null && rm.getResource(t2).isPresent()) {
					RESOLVED_TEX_CACHE.put(id, t2);
					return t2;
				}
			}
			if (MISSING_SPRITE_IDS.size() < MAX_MISSING_SPRITES) {
				MISSING_SPRITE_IDS.add("tex:" + id.toString());
			}
		}
		RESOLVED_TEX_CACHE.put(id, id);
		return id;
	}

	/**
	 * Replay the JS bridge's flat stride-12 {@link Float64Array} draw command buffer onto a real
	 * Minecraft 26.3 {@link GuiGraphicsExtractor} (used by {@link ModConfigHostScreen}, in-game mod
	 * HUD overlays, and container/screen overlays such as JEI and AppleSkin).
	 *
	 * @return {@code true} if at least one {@code OP_TOOLTIP} command queued a deferred tooltip
	 */
	static boolean replayNativeDrawCommands(
			final GuiGraphicsExtractor graphics,
			final Font font,
			final int cmdCount,
			final boolean inWorld) {
		if (graphics == null || font == null || cmdCount <= 0) {
			return false;
		}
		Float64Array num = WebMods.getModScreenCmdNum();
		if (num == null) {
			return false;
		}
		int avail = num.getLength() / NATIVE_CMD_STRIDE;
		int count = Math.min(cmdCount, avail);
		if (count <= 0) {
			return false;
		}
		double[] buf = WebModsDynamicTextures.copyDoublesBulk(num, count * NATIVE_CMD_STRIDE);
		if (buf.length < count * NATIVE_CMD_STRIDE) {
			count = buf.length / NATIVE_CMD_STRIDE;
		}
		String packedRaw = WebMods.getModScreenCmdStrPacked();
		String[] packedStrs = packedRaw != null ? packedRaw.split("\0", -1) : null;
		int scissorDepth = 0;
		int poseDepth = 0;
		int activeBlendMode = 0;
		boolean emittedTooltip = false;
		try {
			for (int i = 0; i < count; i++) {
				int base = i * NATIVE_CMD_STRIDE;
				int op = (int) buf[base];
				switch (op) {
					case NATIVE_OP_FILL -> {
						int x = nativeFloorInt(buf[base + 1]);
						int y = nativeFloorInt(buf[base + 2]);
						int w = nativeRoundInt(buf[base + 3]);
						int h = nativeRoundInt(buf[base + 4]);
						if (w > 0 && h > 0) {
							int col = nativeToArgbInt(buf[base + 5]);
							if (activeBlendMode == 0) {
								graphics.fill(x, y, x + w, y + h, col);
							} else {
								graphics.fill(resolveNativeFillPipeline(activeBlendMode), x, y, x + w, y + h, col);
							}
						}
					}
					case NATIVE_OP_FILL_GRAD -> {
						int x = nativeFloorInt(buf[base + 1]);
						int y = nativeFloorInt(buf[base + 2]);
						int w = nativeRoundInt(buf[base + 3]);
						int h = nativeRoundInt(buf[base + 4]);
						if (w > 0 && h > 0) {
							graphics.fillGradient(
								x, y, x + w, y + h,
								nativeToArgbInt(buf[base + 5]),
								nativeToArgbInt(buf[base + 6]));
						}
					}
					case NATIVE_OP_OUTLINE -> {
						int x = nativeFloorInt(buf[base + 1]);
						int y = nativeFloorInt(buf[base + 2]);
						int w = nativeRoundInt(buf[base + 3]);
						int h = nativeRoundInt(buf[base + 4]);
						if (w > 0 && h > 0) {
							graphics.outline(x, y, w, h, nativeToArgbInt(buf[base + 5]));
						}
					}
					case NATIVE_OP_TEXT -> {
						String text = cmdStrAt(packedStrs, i);
						if (!text.isEmpty()) {
							int x = nativeFloorInt(buf[base + 1]);
							int y = nativeFloorInt(buf[base + 2]);
							int col = nativeToTextArgb(buf[base + 3]);
							boolean shadow = buf[base + 4] != 0.0;
							boolean centered = buf[base + 5] != 0.0;
							int maxW = nativeRoundInt(buf[base + 6]);
							drawNativeFormattedText(graphics, font, text, x, y, col, shadow, centered, maxW);
						}
					}
					case NATIVE_OP_SPRITE -> {
						int x = nativeFloorInt(buf[base + 1]);
						int y = nativeFloorInt(buf[base + 2]);
						int w = nativeRoundInt(buf[base + 3]);
						int h = nativeRoundInt(buf[base + 4]);
						if (w > 0 && h > 0) {
							Identifier id = resolveNativeCachedId(cmdStrAt(packedStrs, i));
							if (id != null) {
								double rawTint = buf[base + 5];
								int tint = rawTint == 0.0 ? -1 : nativeToArgbInt(rawTint);
								int texW = nativeRoundInt(buf[base + 6]);
								int texH = nativeRoundInt(buf[base + 7]);
								int u = nativeRoundInt(buf[base + 8]);
								int v = nativeRoundInt(buf[base + 9]);
								Minecraft mc = Minecraft.getInstance();
								if (activeBlendMode == 0 && mc != null) {
									drawResolvedNativeSprite(graphics, mc, id, x, y, w, h, tint, texW, texH, u, v);
								} else if (texW > 0 && texH > 0) {
									graphics.blitSprite(resolveNativeTexPipeline(activeBlendMode), id, texW, texH, u, v, x, y, w, h, tint);
								} else {
									graphics.blitSprite(resolveNativeTexPipeline(activeBlendMode), id, x, y, w, h, tint);
								}
							}
						}
					}
					case NATIVE_OP_TEXTURE -> {
						int x = nativeFloorInt(buf[base + 1]);
						int y = nativeFloorInt(buf[base + 2]);
						int w = nativeRoundInt(buf[base + 3]);
						int h = nativeRoundInt(buf[base + 4]);
						if (w > 0 && h > 0) {
							Identifier id = resolveNativeCachedId(cmdStrAt(packedStrs, i));
							if (id != null) {
								float u = (float) buf[base + 5];
								float v = (float) buf[base + 6];
								int regW = nativeRoundInt(buf[base + 7]);
								int regH = nativeRoundInt(buf[base + 8]);
								int texW = nativeRoundInt(buf[base + 9]);
								int texH = nativeRoundInt(buf[base + 10]);
								double rawTint = buf[base + 11];
								if (regW <= 0) regW = w;
								if (regH <= 0) regH = h;
								if (texW <= 0) texW = 256;
								if (texH <= 0) texH = 256;
								int tint = rawTint == 0.0 ? -1 : nativeToArgbInt(rawTint);
								Minecraft mc = Minecraft.getInstance();
								Identifier resolvedTex = mc != null ? resolveNativeTextureId(mc, id) : id;
								graphics.blit(resolveNativeTexPipeline(activeBlendMode), resolvedTex, x, y, u, v, w, h, regW, regH, texW, texH, tint);
							}
						}
					}
					case NATIVE_OP_SCISSOR_PUSH -> {
						int x = nativeFloorInt(buf[base + 1]);
						int y = nativeFloorInt(buf[base + 2]);
						int w = Math.max(0, nativeRoundInt(buf[base + 3]));
						int h = Math.max(0, nativeRoundInt(buf[base + 4]));
						graphics.enableScissor(x, y, x + w, y + h);
						scissorDepth++;
					}
					case NATIVE_OP_SCISSOR_POP -> {
						if (scissorDepth > 0) {
							graphics.disableScissor();
							scissorDepth--;
						}
					}
					case NATIVE_OP_POSE_PUSH -> {
						graphics.pose().pushMatrix();
						poseDepth++;
					}
					case NATIVE_OP_POSE_POP -> {
						if (poseDepth > 0) {
							graphics.pose().popMatrix();
							poseDepth--;
						}
					}
					case NATIVE_OP_POSE_TRANSLATE -> {
						double tx = buf[base + 1];
						double ty = buf[base + 2];
						if (Double.isFinite(tx) && Double.isFinite(ty)) {
							graphics.pose().translate((float) tx, (float) ty);
						}
					}
					case NATIVE_OP_POSE_SCALE -> {
						double sx = buf[base + 1];
						double sy = buf[base + 2];
						if (Double.isFinite(sx) && Double.isFinite(sy)) {
							graphics.pose().scale((float) sx, (float) sy);
						}
					}
					case NATIVE_OP_TOOLTIP -> {
						String rawTip = cmdStrAt(packedStrs, i);
						if (!rawTip.isEmpty()) {
							int tx = nativeFloorInt(buf[base + 1]);
							int ty = nativeFloorInt(buf[base + 2]);
							String[] parts = rawTip.split("\n", -1);
							List<Component> lines = new ArrayList<>(parts.length);
							Minecraft mc = Minecraft.getInstance();
							net.minecraft.core.RegistryAccess access = (mc != null && mc.level != null) ? mc.level.registryAccess() : null;
							for (String line : parts) {
								if (line.startsWith(WebModsDynamicTextures.JSON_COMPONENT_PREFIX)) {
									String rawJson = line.substring(WebModsDynamicTextures.JSON_COMPONENT_PREFIX.length());
									Component parsed = WebModsDynamicTextures.decodeComponentJsonOrNull(rawJson, access);
									lines.add(parsed != null ? parsed : parseLegacyText(rawJson));
								} else {
									lines.add(parseLegacyText(line));
								}
							}
							graphics.setComponentTooltipForNextFrame(font, lines, tx, ty);
							emittedTooltip = true;
						}
					}
					case NATIVE_OP_MENU_LIST_BG -> {
						int x = nativeFloorInt(buf[base + 1]);
						int y = nativeFloorInt(buf[base + 2]);
						int w = nativeRoundInt(buf[base + 3]);
						int h = nativeRoundInt(buf[base + 4]);
						if (w > 0 && h > 0) {
							Identifier listBg = inWorld ? NATIVE_INWORLD_MENU_LIST_BG : NATIVE_MENU_LIST_BG;
							Identifier headSep = inWorld ? NATIVE_INWORLD_HEADER_SEPARATOR : Screen.HEADER_SEPARATOR;
							Identifier footSep = inWorld ? NATIVE_INWORLD_FOOTER_SEPARATOR : Screen.FOOTER_SEPARATOR;
							graphics.blit(GuiPipeline.TEXTURED, listBg, x, y, 0.0F, 0.0F, w, h, 32, 32);
							graphics.blit(GuiPipeline.TEXTURED, headSep, x, y - 2, 0.0F, 0.0F, w, 2, 32, 2);
							graphics.blit(GuiPipeline.TEXTURED, footSep, x, y + h, 0.0F, 0.0F, w, 2, 32, 2);
						}
					}
					case NATIVE_OP_ITEM -> {
						String raw = cmdStrAt(packedStrs, i);
						if (!raw.isEmpty()) {
							int tabIdx = raw.indexOf('\t');
							String idStr = tabIdx >= 0 ? raw.substring(0, tabIdx) : raw;
							String customLabel = tabIdx >= 0 ? raw.substring(tabIdx + 1) : null;
							Identifier itemId = resolveNativeCachedId(idStr);
							if (itemId != null) {
								Item item = BuiltInRegistries.ITEM.getValue(itemId);
								if (item != null && item != Items.AIR) {
									int ix = nativeFloorInt(buf[base + 1]);
									int iy = nativeFloorInt(buf[base + 2]);
									int cnt = Math.max(1, nativeRoundInt(buf[base + 3]));
									int dmg = Math.max(0, nativeRoundInt(buf[base + 4]));
									int maxDmg = Math.max(0, nativeRoundInt(buf[base + 5]));
									int flags = nativeRoundInt(buf[base + 6]);
									boolean enchanted = (flags & 1) != 0;
									boolean drawDeco = (flags & 2) != 0;
									ItemStack stack = buildNativeOverlayItemStack(item, cnt, dmg, maxDmg, enchanted);
									if (stack != null && !stack.isEmpty()) {
										try {
											graphics.item(stack, ix, iy);
											if (drawDeco || customLabel != null || (flags == 0 && dmg == 0 && maxDmg == 0 && cnt > 1)) {
												if (customLabel != null) {
													graphics.itemDecorations(font, stack, ix, iy, customLabel);
												} else {
													graphics.itemDecorations(font, stack, ix, iy);
												}
											}
										} catch (Throwable itemErr) {
											logNativeItemErrorOnce(idStr, itemErr);
										}
									}
								}
							}
						}
					}
					case NATIVE_OP_ITEM_DECORATIONS -> {
						String raw = cmdStrAt(packedStrs, i);
						if (!raw.isEmpty()) {
							int tabIdx = raw.indexOf('\t');
							String idStr = tabIdx >= 0 ? raw.substring(0, tabIdx) : raw;
							String customLabel = tabIdx >= 0 ? raw.substring(tabIdx + 1) : null;
							Identifier itemId = resolveNativeCachedId(idStr);
							if (itemId != null) {
								Item item = BuiltInRegistries.ITEM.getValue(itemId);
								if (item != null && item != Items.AIR) {
									int ix = nativeFloorInt(buf[base + 1]);
									int iy = nativeFloorInt(buf[base + 2]);
									int cnt = Math.max(1, nativeRoundInt(buf[base + 3]));
									int dmg = Math.max(0, nativeRoundInt(buf[base + 4]));
									int maxDmg = Math.max(0, nativeRoundInt(buf[base + 5]));
									int flags = nativeRoundInt(buf[base + 6]);
									boolean enchanted = (flags & 1) != 0;
									ItemStack stack = buildNativeOverlayItemStack(item, cnt, dmg, maxDmg, enchanted);
									if (stack != null && !stack.isEmpty()) {
										try {
											if (customLabel != null) {
												graphics.itemDecorations(font, stack, ix, iy, customLabel);
											} else {
												graphics.itemDecorations(font, stack, ix, iy);
											}
										} catch (Throwable itemErr) {
											logNativeItemErrorOnce(idStr, itemErr);
										}
									}
								}
							}
						}
					}
					case NATIVE_OP_POSE_ROTATE -> {
						double rad = buf[base + 1];
						double px = buf[base + 2];
						double py = buf[base + 3];
						if (Double.isFinite(rad) && Double.isFinite(px) && Double.isFinite(py)) {
							graphics.pose().rotateAbout((float) rad, (float) px, (float) py);
						}
					}
					case NATIVE_OP_DYN_TEX -> {
						int handle = nativeRoundInt(buf[base + 1]);
						int x = nativeFloorInt(buf[base + 2]);
						int y = nativeFloorInt(buf[base + 3]);
						int w = nativeRoundInt(buf[base + 4]);
						int h = nativeRoundInt(buf[base + 5]);
						WebModsDynamicTextures.Entry entry = (w > 0 && h > 0) ? WebModsDynamicTextures.get(handle) : null;
						if (entry != null) {
							double u0 = Double.isFinite(buf[base + 6]) ? buf[base + 6] : 0.0;
							double v0 = Double.isFinite(buf[base + 7]) ? buf[base + 7] : 0.0;
							double u1 = Double.isFinite(buf[base + 8]) ? buf[base + 8] : 1.0;
							double v1 = Double.isFinite(buf[base + 9]) ? buf[base + 9] : 1.0;
							if (u0 == 0.0 && v0 == 0.0 && u1 == 0.0 && v1 == 0.0) {
								u1 = 1.0;
								v1 = 1.0;
							}
							double rawTint = buf[base + 10];
							int tint = rawTint == 0.0 ? -1 : nativeToArgbInt(rawTint);
							int cmdBlend = nativeRoundInt(buf[base + 11]);
							int effBlend = (cmdBlend >= 1 && cmdBlend <= 4) ? cmdBlend : activeBlendMode;
							if (entry.linear && tint == -1 && effBlend == 0 && entry.texture.textureView() != null) {
								com.mojang.renderpearl.api.textures.GpuSampler samp =
									com.mojang.blaze3d.systems.RenderSystem.getSamplerCache()
										.getClampToEdge(com.mojang.renderpearl.api.textures.FilterMode.LINEAR);
								graphics.blit(entry.texture.textureView(), samp, x, y, x + w, y + h,
									(float) u0, (float) u1, (float) v0, (float) v1);
							} else {
								float pxU = (float) (u0 * entry.width);
								float pxV = (float) (v0 * entry.height);
								int regW = Math.max(1, (int) Math.round((u1 - u0) * entry.width));
								int regH = Math.max(1, (int) Math.round((v1 - v0) * entry.height));
								graphics.blit(resolveNativeTexPipeline(effBlend), entry.location,
									x, y, pxU, pxV, w, h, regW, regH, entry.width, entry.height, tint);
							}
						}
					}
					case NATIVE_OP_LINE -> {
						double x1 = buf[base + 1];
						double y1 = buf[base + 2];
						double x2 = buf[base + 3];
						double y2 = buf[base + 4];
						int col = nativeToArgbInt(buf[base + 5]);
						double lineW = Double.isFinite(buf[base + 6]) && buf[base + 6] > 0.0 ? buf[base + 6] : 1.0;
						if (Double.isFinite(x1) && Double.isFinite(y1) && Double.isFinite(x2) && Double.isFinite(y2)) {
							double dx = x2 - x1;
							double dy = y2 - y1;
							double len = Math.hypot(dx, dy);
							if (len > 0.001) {
								float ang = (float) Math.atan2(dy, dx);
								int iLen = Math.max(1, (int) Math.ceil(len));
								float halfW = (float) (lineW * 0.5);
								graphics.pose().pushMatrix();
								graphics.pose().translate((float) x1, (float) y1);
								graphics.pose().rotate(ang);
								graphics.pose().translate(0.0F, -halfW);
								int iThick = Math.max(1, (int) Math.round(lineW));
								if (activeBlendMode == 0) {
									graphics.fill(0, 0, iLen, iThick, col);
								} else {
									graphics.fill(resolveNativeFillPipeline(activeBlendMode), 0, 0, iLen, iThick, col);
								}
								graphics.pose().popMatrix();
							}
						}
					}
					case NATIVE_OP_BLEND_MODE -> {
						int m = nativeRoundInt(buf[base + 1]);
						activeBlendMode = (m >= 0 && m <= 4) ? m : 0;
					}
					default -> {
					}
				}
			}
		} finally {
			activeBlendMode = 0;
			while (scissorDepth > 0) {
				graphics.disableScissor();
				scissorDepth--;
			}
			while (poseDepth > 0) {
				graphics.pose().popMatrix();
				poseDepth--;
			}
		}
		return emittedTooltip;
	}

	private static boolean loggedNativeItemError;

	private static void logNativeItemErrorOnce(final String idStr, final Throwable err) {
		if (!loggedNativeItemError) {
			loggedNativeItemError = true;
			System.err.println("[webmods] Skipped native overlay item draw (" + idStr + "): " + err);
		}
	}

	private static @Nullable ItemStack buildNativeOverlayItemStack(
			final Item item,
			final int count,
			final int damage,
			final int maxDamage,
			final boolean enchanted) {
		if (item == null || item == Items.AIR) {
			return null;
		}
		net.minecraft.core.Holder.Reference<Item> holder = item.builtInRegistryHolder();
		if (holder == null || !holder.areComponentsBound()) {
			return null;
		}
		try {
			ItemStack stack = new ItemStack(item, count);
			if (maxDamage > 0 && maxDamage != stack.getMaxDamage()) {
				stack.set(DataComponents.MAX_DAMAGE, Integer.valueOf(maxDamage));
			}
			if (damage > 0) {
				stack.set(DataComponents.DAMAGE, Integer.valueOf(damage));
			}
			if (enchanted) {
				stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
			}
			return stack;
		} catch (Throwable t) {
			return null;
		}
	}

	private static int nativeFloorInt(final double v) {
		return Double.isFinite(v) ? (int) Math.floor(v) : 0;
	}

	private static int nativeRoundInt(final double v) {
		return Double.isFinite(v) ? (int) Math.round(v) : 0;
	}

	private static int nativeToArgbInt(final double v) {
		return Double.isFinite(v) ? (int) (long) v : 0;
	}

	private static int nativeToTextArgb(final double v) {
		int c = nativeToArgbInt(v);
		if ((c & 0xFF000000) == 0 && (c & 0x00FFFFFF) != 0) {
			c |= 0xFF000000;
		}
		return c;
	}

	private static @Nullable Identifier resolveNativeCachedId(final String raw) {
		if (raw == null || raw.isEmpty()) {
			return null;
		}
		Identifier cached = NATIVE_ID_CACHE.get(raw);
		if (cached != null) {
			return cached;
		}
		Identifier parsed = Identifier.tryParse(raw);
		if (parsed != null) {
			if (NATIVE_ID_CACHE.size() >= MAX_NATIVE_ID_CACHE) {
				NATIVE_ID_CACHE.clear();
			}
			NATIVE_ID_CACHE.put(raw, parsed);
		}
		return parsed;
	}

	private static void drawNativeFormattedText(
			final GuiGraphicsExtractor graphics, final Font font, final String raw,
			final int x, final int y, final int color, final boolean shadow,
			final boolean centered, final int maxW) {
		if (raw.indexOf('\u00A7') < 0) {
			String s = raw;
			if (maxW > 0 && font.width(s) > maxW) {
				int ellW = font.width("...");
				s = maxW <= ellW
					? font.plainSubstrByWidth(s, maxW)
					: (font.plainSubstrByWidth(s, maxW - ellW) + "...");
			}
			int drawX = centered ? (x - font.width(s) / 2) : x;
			graphics.text(font, s, drawX, y, color, shadow);
			return;
		}
		Component comp = parseLegacyText(raw);
		if (maxW > 0 && font.width(comp) > maxW) {
			int ellW = font.width("...");
			FormattedText clipped = maxW <= ellW
				? font.substrByWidth(comp, maxW)
				: FormattedText.composite(font.substrByWidth(comp, maxW - ellW), Component.literal("..."));
			int drawX = centered ? (x - font.width(clipped) / 2) : x;
			graphics.text(font, Language.getInstance().getVisualOrder(clipped), drawX, y, color, shadow);
			return;
		}
		int drawX = centered ? (x - font.width(comp) / 2) : x;
		graphics.text(font, comp, drawX, y, color, shadow);
	}

	/**
	 * Real Minecraft 26.3 {@link Screen} hosting active translated Java mod config/settings screens
	 * (ModMenu, Cloth Config, YACL, AutoConfig, MidnightLib, Xaero, OptionsSubScreen, etc.).
	 *
	 * <p>Renders authentic MC 26.3 blurred panorama/world backgrounds and replays the JS bridge's
	 * flat typed-array draw buffer directly through native {@link GuiGraphicsExtractor} (real 9-slice
	 * widget sprites, real bitmap font, real GPU scissors, real tooltips, and real vanilla input).
	 */
	public static final class ModConfigHostScreen extends Screen {
		final @Nullable Screen parentScreen;
		private Component hostTitle;
		private boolean closingFromJs;
		private boolean loggedRenderError;
		private int lastSentW = -1;
		private int lastSentH = -1;
		private boolean fallbackVisible;
		private int fallbackBackX;
		private int fallbackBackY;
		private int fallbackBackW;
		private int fallbackBackH;

		public ModConfigHostScreen(final @Nullable Screen parentScreen, final @Nullable String title) {
			super(Component.literal((title == null || title.isEmpty()) ? "Mod Settings" : title));
			this.parentScreen = parentScreen;
			this.hostTitle = this.title;
		}

		void updateHostTitle(final @Nullable String title) {
			if (title != null && !title.isEmpty()) {
				this.hostTitle = Component.literal(title);
			}
		}

		void closeFromJs() {
			this.closingFromJs = true;
			WebMods.clearHudOverlayFromHost();
			if (this.minecraft != null && this.minecraft.gui != null && this.minecraft.gui.screen() == this) {
				this.minecraft.gui.setScreen(this.parentScreen);
			}
		}

		@Override
		public Component getTitle() {
			return this.hostTitle;
		}

		@Override
		protected void init() {
			super.init();
			this.syncResizeIfNeeded();
		}

		@Override
		public void resize(final int width, final int height) {
			super.resize(width, height);
			this.syncResizeIfNeeded();
		}

		private void syncResizeIfNeeded() {
			if (this.width > 0 && this.height > 0 && (this.width != this.lastSentW || this.height != this.lastSentH)) {
				this.lastSentW = this.width;
				this.lastSentH = this.height;
				WebMods.resizeModScreen(this.width, this.height);
			}
		}

		@Override
		public void removed() {
			if (!this.closingFromJs) {
				this.closingFromJs = true;
				WebMods.closeModScreenFromHost();
			}
			WebMods.clearHudOverlayFromHost();
			super.removed();
		}

		@Override
		public void onClose() {
			if (!this.closingFromJs) {
				this.closingFromJs = true;
				WebMods.closeModScreenFromHost();
			}
			WebMods.clearHudOverlayFromHost();
			if (this.minecraft != null && this.minecraft.gui != null && this.minecraft.gui.screen() == this) {
				this.minecraft.gui.setScreen(this.parentScreen);
			}
		}

		@Override
		public void mouseMoved(final double mx, final double my) {
			WebMods.dispatchModScreenMouse("move", mx, my, -1, 0.0, 0.0);
		}

		@Override
		public boolean mouseClicked(final MouseButtonEvent event, final boolean doubleClick) {
			if (this.fallbackVisible && event.button() == 1
					&& event.x() >= this.fallbackBackX && event.x() <= this.fallbackBackX + this.fallbackBackW
					&& event.y() >= this.fallbackBackY && event.y() <= this.fallbackBackY + this.fallbackBackH) {
				this.onClose();
				return true;
			}
			return WebMods.dispatchModScreenMouse("down", event.x(), event.y(), event.button(), 0.0, 0.0);
		}

		@Override
		public boolean mouseReleased(final MouseButtonEvent event) {
			return WebMods.dispatchModScreenMouse("up", event.x(), event.y(), event.button(), 0.0, 0.0);
		}

		@Override
		public boolean mouseDragged(final MouseButtonEvent event, final double dx, final double dy) {
			return WebMods.dispatchModScreenMouse("drag", event.x(), event.y(), event.button(), dx, dy);
		}

		@Override
		public boolean mouseScrolled(final double mx, final double my, final double dx, final double dy) {
			return WebMods.dispatchModScreenMouse("wheel", mx, my, 0, dx, dy);
		}

		@Override
		public boolean keyPressed(final KeyEvent event) {
			boolean consumed = WebMods.dispatchModScreenKey(
				"down", event.key(), event.keycode(), event.modifiers(), "", true);
			if (consumed) {
				return true;
			}
			if (event.isEscape()) {
				this.onClose();
				return true;
			}
			return false;
		}

		@Override
		public boolean keyReleased(final KeyEvent event) {
			return WebMods.dispatchModScreenKey(
				"up", event.key(), event.keycode(), event.modifiers(), "", true);
		}

		@Override
		public boolean charTyped(final CharacterEvent event) {
			String s = event.codepointAsString();
			if (s == null || s.isEmpty()) {
				return false;
			}
			return WebMods.dispatchModScreenKey("char", 0, 0, 0, s, true);
		}

		@Override
		public void extractRenderState(final GuiGraphicsExtractor graphics) {
			if (!WebMods.isBridgeModScreenActive()) {
				this.closeFromJs();
				return;
			}
			int mouseX = graphics.mouseX();
			int mouseY = graphics.mouseY();
			float a = graphics.deltaTracker().getGameTimeDeltaPartialTick(false);
			// Render authentic MC 26.4 blurred panorama / in-world menu background
			super.extractRenderState(graphics);

			this.syncResizeIfNeeded();
			int cmdCount = WebMods.renderModScreenNative(this.width, this.height, mouseX, mouseY, a);
			this.fallbackVisible = false;
			if (cmdCount <= 1) {
				if (cmdCount == 1) {
					boolean inWorld = this.minecraft != null && this.minecraft.level != null;
					try {
						replayNativeDrawCommands(graphics, this.font, cmdCount, inWorld);
					} catch (Throwable ignored) {
					}
				}
				this.renderEmptyConfigFallback(graphics, mouseX, mouseY);
				return;
			}
			boolean inWorld = this.minecraft != null && this.minecraft.level != null;
			try {
				replayNativeDrawCommands(graphics, this.font, cmdCount, inWorld);
			} catch (Throwable t) {
				if (!this.loggedRenderError) {
					this.loggedRenderError = true;
					System.err.println("[webmods] ModConfigHostScreen draw replay error (" + this.hostTitle.getString() + "): " + t);
				}
				this.renderEmptyConfigFallback(graphics, mouseX, mouseY);
			}
		}

		private void renderEmptyConfigFallback(final GuiGraphicsExtractor graphics, final int mouseX, final int mouseY) {
			this.fallbackVisible = true;
			int boxW = Math.min(340, Math.max(220, this.width - 40));
			int boxH = 112;
			int bx = (this.width - boxW) / 2;
			int by = (this.height - boxH) / 2;
			graphics.fill(bx, by, bx + boxW, by + boxH, 0xE014171D);
			graphics.outline(bx, by, boxW, boxH, 0xFF475063);
			graphics.centeredText(this.font, this.hostTitle, this.width / 2, by + 14, 0xFFFFFFFF);
			String err = WebMods.getLastConfigScreenError();
			String msg = (err != null && !err.isEmpty())
				? err
				: "This mod's config screen rendered no interactive controls.";
			if (this.font.width(msg) > boxW - 24) {
				msg = this.font.plainSubstrByWidth(msg, boxW - 36) + "...";
			}
			graphics.centeredText(this.font, msg, this.width / 2, by + 38, 0xFFB8C0CC);
			graphics.centeredText(this.font, "Press Esc or click Back to return.", this.width / 2, by + 56, 0xFF8A94A6);
			int btnW = 100;
			int btnH = 20;
			int btnX = (this.width - btnW) / 2;
			int btnY = by + boxH - 30;
			this.fallbackBackX = btnX;
			this.fallbackBackY = btnY;
			this.fallbackBackW = btnW;
			this.fallbackBackH = btnH;
			boolean hovered = mouseX >= btnX && mouseX <= btnX + btnW && mouseY >= btnY && mouseY <= btnY + btnH;
			graphics.fill(btnX, btnY, btnX + btnW, btnY + btnH, hovered ? 0xFF3A4966 : 0xFF283042);
			graphics.outline(btnX, btnY, btnW, btnH, hovered ? 0xFF7DA3FF : 0xFF556075);
			graphics.centeredText(this.font, CommonComponents.GUI_BACK, btnX + btnW / 2, btnY + 6, 0xFFFFFFFF);
		}
	}
}
