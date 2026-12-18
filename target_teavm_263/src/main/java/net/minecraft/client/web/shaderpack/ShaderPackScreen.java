// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web.shaderpack;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.webgpu.WebGpuBackend;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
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
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.web.mods.ModrinthClient;
import net.minecraft.client.web.mods.ModrinthProjectScreen;
import net.minecraft.client.web.mods.WebMods;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.CommonColors;
import org.jspecify.annotations.Nullable;
import org.teavm.jso.JSBody;

/**
 * Authentic Minecraft 26.3 Shader Packs selection &amp; Modrinth browser screen built on vanilla
 * {@link HeaderAndFooterLayout}, {@link MenuTabBar}, and {@link ObjectSelectionList}.
 */
public class ShaderPackScreen extends Screen {
	private static final Component TITLE = Component.literal("Shader Packs");
	private static final Component OFF_LABEL = Component.literal("Off (Vanilla)");
	private static final Component INSTALLED_SEARCH_HINT =
		Component.literal("Search shader packs...").withStyle(EditBox.SEARCH_HINT_STYLE);
	private static final Component MODRINTH_SEARCH_HINT =
		Component.literal("Search Modrinth shaders...").withStyle(EditBox.SEARCH_HINT_STYLE);
	private static final String EMPTY_HINT =
		"No shader packs installed - switch to Browse Modrinth or drop a .zip";

	// Verified 9x8 RGBA vanilla sprite present in site/assets_index.json.gz
	private static final Identifier CHECKMARK_SPRITE =
		Identifier.withDefaultNamespace("icon/checkmark");

	private static final Float[] RENDER_SCALES = { 1.0F, 0.85F, 0.75F, 0.67F, 0.50F };

	private static final int TAB_INSTALLED = 0;
	private static final int TAB_MODRINTH = 1;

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
	private static final int COLOR_ACTIVE = 0xFFFFFF55;
	private static final int COLOR_AQUA = 0xFF55FFFF;
	private static final int COLOR_AMBER = 0xFFFFAA00;
	private static final int COLOR_ERROR = CommonColors.SOFT_RED;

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

	private final Screen lastScreen;
	private final Options options;
	private HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, HEADER_H, FOOTER_H_INSTALLED);

	// Vanilla MenuTabBar navigation
	private int activeTab = TAB_INSTALLED;
	private boolean initializingTabs;
	private @Nullable MenuTabBar tabNavigationBar;
	private @Nullable Tab installedTabDef;
	private @Nullable Tab modrinthTabDef;

	// Installed tab state
	private String installedFilterQuery = "";
	private @Nullable EditBox installedSearchBox;
	private @Nullable CycleButton<Float> renderScaleButton;
	private @Nullable PackList packList;
	private @Nullable Button addPackButton;
	private @Nullable Button optionsButton;
	private @Nullable Button removeButton;
	private @Nullable Button applyButton;
	private @Nullable Button doneButton;
	private @Nullable String transientInstalledStatus;
	private boolean reloading;

	// Modrinth Browse tab state
	private @Nullable EditBox searchBox;
	private @Nullable CycleButton<SortMode> sortButton;
	private @Nullable ModrinthList modrinthList;
	private @Nullable Button mrInstallButton;
	private @Nullable Button mrDetailsButton;
	private @Nullable Button mrRefreshButton;
	private @Nullable Button mrDoneButton;

	private String searchQuery = "";
	private String lastSearchedQuery = "";
	private SortMode sortMode = SortMode.DOWNLOADS;
	private boolean userPinnedSort;
	private int activeSearchGen;
	private final List<ModrinthClient.ProjectHit> browseHits = new ArrayList<>();
	private int browseTotalHits;
	private boolean browseHasMore;
	private boolean browseLoading;
	private boolean browseLoadingMore;
	private boolean browseLoadMoreFailed;
	private boolean browseInitialized;
	private String browseStatus = "";
	private int browseStatusColor = COLOR_MUTED;
	private int searchDebounceTicks = -1;
	private boolean mrInstalling;
	private int mrProgressLoaded;
	private int mrProgressTotal;

	public ShaderPackScreen(final Screen lastScreen, final Options options) {
		super(TITLE);
		this.lastScreen = lastScreen;
		this.options = options;
	}

	@Override
	protected void init() {
		int footerH = this.activeTab == TAB_INSTALLED ? FOOTER_H_INSTALLED : FOOTER_H_MODRINTH;
		this.layout = new HeaderAndFooterLayout(this, HEADER_H, footerH);

		this.installedSearchBox = null;
		this.renderScaleButton = null;
		this.packList = null;
		this.addPackButton = null;
		this.optionsButton = null;
		this.removeButton = null;
		this.applyButton = null;
		this.doneButton = null;
		this.searchBox = null;
		this.sortButton = null;
		this.modrinthList = null;
		this.mrInstallButton = null;
		this.mrDetailsButton = null;
		this.mrRefreshButton = null;
		this.mrDoneButton = null;

		int installedCount = ShaderPacks.list().size();
		this.installedTabDef = new StubTab(Component.literal("Shader Packs (" + installedCount + ")"));
		this.modrinthTabDef = new StubTab(Component.literal("Browse Modrinth"));
		TabManager tabManager = new TabManager(
			w -> {},
			w -> {},
			tab -> this.onTabSelected(tab),
			tab -> {});
		this.tabNavigationBar = MenuTabBar.builder(tabManager, this.width)
			.addTabs(this.installedTabDef, this.modrinthTabDef)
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
		int barW = this.toolbarWidth();
		int scaleW = Math.min(110, Math.max(82, barW / 3));
		int gap = 6;
		int searchW = Math.max(100, barW - scaleW - gap);

		LinearLayout toolbar = this.layout.addToHeader(
			LinearLayout.horizontal().spacing(gap),
			s -> s.paddingTop(24).alignVerticallyMiddle());
		this.installedSearchBox = toolbar.addChild(
			new EditBox(this.font, 0, 0, searchW, 20, Component.literal("Search Shader Packs")));
		this.installedSearchBox.setMaxLength(100);
		this.installedSearchBox.setValue(this.installedFilterQuery);
		this.installedSearchBox.setHint(INSTALLED_SEARCH_HINT);
		this.installedSearchBox.setResponder(this::onInstalledFilterChanged);

		float currentScale = nearestScalePreset(ShaderPacks.renderScale());
		this.renderScaleButton = toolbar.addChild(
			CycleButton.<Float>builder(v -> Component.literal(Math.round(v * 100.0F) + "%"), currentScale)
				.withValues(RENDER_SCALES)
				.create(0, 0, scaleW, 20, Component.literal("Scale"), (b, val) -> {
					this.transientInstalledStatus = null;
					ShaderPacks.setRenderScale(val);
				}));

		this.packList = this.layout.addToContents(
			new PackList(this.minecraft, this.width, this.layout.getContentHeight(), this.layout.getHeaderHeight()));

		int btnGap = 8;
		int bw3 = Math.min(100, Math.max(64, (this.width - 32) / 3));
		int totalRowW = bw3 * 3 + btnGap * 2;
		int bw2 = (totalRowW - btnGap) / 2;

		LinearLayout footer = this.layout.addToFooter(
			LinearLayout.vertical().spacing(4),
			s -> s.paddingTop(14).alignHorizontallyCenter());
		footer.defaultCellSetting().alignHorizontallyCenter();

		LinearLayout row1 = footer.addChild(LinearLayout.horizontal().spacing(btnGap));
		this.addPackButton = row1.addChild(
			Button.builder(Component.literal("Add Pack..."), b -> ShaderPacks.choosePack(this::refreshInstalled))
				.width(bw3).build());
		this.optionsButton = row1.addChild(
			Button.builder(Component.literal("Shader Options..."), b -> this.openOptions())
				.width(bw3).build());
		this.removeButton = row1.addChild(
			Button.builder(Component.literal("Remove"), b -> this.removeSelected())
				.width(bw3).build());

		LinearLayout row2 = footer.addChild(LinearLayout.horizontal().spacing(btnGap));
		this.applyButton = row2.addChild(
			Button.builder(Component.literal("Apply"), b -> this.onApplyClicked())
				.width(bw2).build());
		this.doneButton = row2.addChild(
			Button.builder(CommonComponents.GUI_DONE, b -> this.onDone())
				.width(bw2).build());

		this.updateSelectionState();
	}

	private void initModrinthTab() {
		int barW = this.toolbarWidth();
		int sortW = Math.min(118, Math.max(82, barW / 3));
		int gap = 6;
		int searchW = Math.max(100, barW - sortW - gap);

		LinearLayout toolbar = this.layout.addToHeader(
			LinearLayout.horizontal().spacing(gap),
			s -> s.paddingTop(24).alignVerticallyMiddle());
		this.searchBox = toolbar.addChild(
			new EditBox(this.font, 0, 0, searchW, 20, Component.literal("Search Shaders")));
		this.searchBox.setMaxLength(120);
		this.searchBox.setValue(this.searchQuery);
		this.searchBox.setHint(MODRINTH_SEARCH_HINT);
		this.searchBox.setResponder(this::onSearchInputChanged);

		this.sortButton = toolbar.addChild(
			CycleButton.<SortMode>builder(m -> Component.literal(m.label), this.sortMode)
				.withValues(SortMode.values())
				.create(0, 0, sortW, 20, Component.literal("Sort"), (b, val) -> {
					this.sortMode = val;
					this.userPinnedSort = true;
					this.startModrinthSearch(false);
				}));

		this.modrinthList = this.layout.addToContents(
			new ModrinthList(this.minecraft, this.width, this.layout.getContentHeight(), this.layout.getHeaderHeight()));

		int btnGap = 8;
		int bw = Math.min(92, Math.max(58, (this.width - 40) / 4));
		LinearLayout footer = this.layout.addToFooter(
			LinearLayout.horizontal().spacing(btnGap),
			s -> s.paddingTop(18).alignHorizontallyCenter());

		this.mrInstallButton = footer.addChild(
			Button.builder(Component.literal("Install"), b -> this.quickInstallSelected(this.selectedHit()))
				.width(bw).build());
		this.mrDetailsButton = footer.addChild(
			Button.builder(Component.literal("Details..."), b -> this.openSelectedDetails())
				.width(bw).build());
		this.mrRefreshButton = footer.addChild(
			Button.builder(Component.literal("Refresh"), b -> {
				ModrinthClient.clearFailedThumbnails();
				this.startModrinthSearch(false);
			}).width(bw).build());
		this.mrDoneButton = footer.addChild(
			Button.builder(CommonComponents.GUI_DONE, b -> this.onDone())
				.width(bw).build());

		if (!this.browseInitialized || !this.searchQuery.trim().equals(this.lastSearchedQuery)) {
			this.browseInitialized = true;
			this.startModrinthSearch(false);
		} else {
			this.modrinthList.rebuildFromState();
		}
		this.updateModrinthButtons();
	}

	private int toolbarWidth() {
		return Math.min(Math.max(200, this.width - 36), 380);
	}

	private static float nearestScalePreset(final float value) {
		float best = RENDER_SCALES[0];
		float bestDiff = Math.abs(best - value);
		for (float preset : RENDER_SCALES) {
			float diff = Math.abs(preset - value);
			if (diff < bestDiff) {
				bestDiff = diff;
				best = preset;
			}
		}
		return best;
	}

	@Override
	protected void repositionElements() {
		if (this.tabNavigationBar != null) {
			this.tabNavigationBar.arrangeElements(this.width);
		}
		int barW = this.toolbarWidth();
		if (this.installedSearchBox != null && this.renderScaleButton != null) {
			int scaleW = Math.min(110, Math.max(82, barW / 3));
			this.renderScaleButton.setWidth(scaleW);
			this.installedSearchBox.setWidth(Math.max(100, barW - scaleW - 6));
		}
		if (this.searchBox != null && this.sortButton != null) {
			int sortW = Math.min(118, Math.max(82, barW / 3));
			this.sortButton.setWidth(sortW);
			this.searchBox.setWidth(Math.max(100, barW - sortW - 6));
		}
		int bw3 = Math.min(100, Math.max(64, (this.width - 32) / 3));
		int totalRowW = bw3 * 3 + 16;
		int bw2 = (totalRowW - 8) / 2;
		if (this.addPackButton != null) this.addPackButton.setWidth(bw3);
		if (this.optionsButton != null) this.optionsButton.setWidth(bw3);
		if (this.removeButton != null) this.removeButton.setWidth(bw3);
		if (this.applyButton != null) this.applyButton.setWidth(bw2);
		if (this.doneButton != null) this.doneButton.setWidth(bw2);

		int bw4 = Math.min(92, Math.max(58, (this.width - 40) / 4));
		if (this.mrInstallButton != null) this.mrInstallButton.setWidth(bw4);
		if (this.mrDetailsButton != null) this.mrDetailsButton.setWidth(bw4);
		if (this.mrRefreshButton != null) this.mrRefreshButton.setWidth(bw4);
		if (this.mrDoneButton != null) this.mrDoneButton.setWidth(bw4);

		this.layout.arrangeElements();
		if (this.packList != null) {
			this.packList.updateSize(this.width, this.layout);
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
		if (this.activeTab == TAB_MODRINTH && this.searchBox != null) {
			this.setInitialFocus(this.searchBox);
		}
	}

	private void onTabSelected(final Tab tab) {
		if (this.initializingTabs) {
			return;
		}
		int next = tab == this.modrinthTabDef ? TAB_MODRINTH : TAB_INSTALLED;
		this.switchTab(next);
	}

	private void switchTab(final int tab) {
		if (this.activeTab == tab) {
			return;
		}
		this.activeTab = tab;
		this.rebuildWidgets();
	}

	private void updateTabLabels() {
		if (this.tabNavigationBar == null) {
			return;
		}
		int count = ShaderPacks.list().size();
		Component label = Component.literal("Shader Packs (" + count + ")");
		if (!this.tabNavigationBar.children().isEmpty()
				&& this.tabNavigationBar.children().get(0) instanceof TabButton btn) {
			btn.setMessage(label);
		}
	}

	@Override
	public void added() {
		super.added();
		this.updateTabLabels();
		if (this.activeTab == TAB_INSTALLED) {
			if (this.packList != null) {
				this.packList.reload(this.pickedFile());
			}
			this.updateSelectionState();
		} else {
			this.updateModrinthButtons();
		}
	}

	@Override
	public void tick() {
		super.tick();
		if (this.activeTab == TAB_MODRINTH && this.searchDebounceTicks > 0) {
			this.searchDebounceTicks--;
			if (this.searchDebounceTicks == 0) {
				this.searchDebounceTicks = -1;
				this.startModrinthSearch(false);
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
					&& this.packList != null && this.getFocused() == this.packList) {
				PackList.Entry sel = this.packList.getSelected();
				if (sel != null && !sel.isHint) {
					this.playClickSound();
					this.applyPickedPack();
					return true;
				}
			}
		} else if (this.activeTab == TAB_MODRINTH) {
			if (event.hasControlDown() && event.key() == InputConstants.KEY_F && this.searchBox != null) {
				this.setFocused(this.searchBox);
				return true;
			}
			if (event.isEscape() && this.searchBox != null
					&& this.getFocused() == this.searchBox && !this.searchQuery.isEmpty()) {
				this.clearSearch();
				return true;
			}
			if (this.searchBox != null && this.getFocused() == this.searchBox && event.isConfirmation()) {
				this.searchDebounceTicks = -1;
				this.startModrinthSearch(false);
				return true;
			}
			if (event.isConfirmation() && !this.mrInstalling
					&& (this.searchBox == null || this.getFocused() != this.searchBox)
					&& this.selectedHit() != null) {
				this.openSelectedDetails();
				return true;
			}
		}
		return super.keyPressed(event);
	}

	@Override
	protected void extractMenuBackground(final GuiGraphicsExtractor graphics) {
		int tabBottom = this.tabNavigationBar != null ? this.tabNavigationBar.getRectangle().bottom() : 24;
		graphics.blit(RenderPipelines.GUI_TEXTURED, CreateWorldScreen.TAB_HEADER_BACKGROUND, 0, 0, 0.0F, 0.0F, this.width, tabBottom, 16, 16);
		this.extractMenuBackground(graphics, 0, tabBottom, this.width, this.height);
	}

	@Override
	public void extractRenderState(final GuiGraphicsExtractor graphics, final int mouseX, final int mouseY, final float a) {
		super.extractRenderState(graphics, mouseX, mouseY, a);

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
		} else {
			if (this.mrInstalling) {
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
				graphics.centeredText(this.font, fitText(this.browseStatus, maxStatusW), this.width / 2, this.height - 45, this.browseStatusColor);
			} else if (!this.browseStatus.isEmpty()) {
				graphics.centeredText(this.font, fitText(this.browseStatus, maxStatusW), this.width / 2, this.height - 41, this.browseStatusColor);
			}
		}
	}

	private void playClickSound() {
		if (this.minecraft != null) {
			this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
		}
	}

	private void onInstalledFilterChanged(final String value) {
		String next = value == null ? "" : value;
		if (next.equals(this.installedFilterQuery)) {
			return;
		}
		this.installedFilterQuery = next;
		if (this.packList != null) {
			this.packList.reload(this.pickedFile());
		}
		this.updateSelectionState();
	}

	private @Nullable String pickedFile() {
		return this.packList != null && this.packList.getSelected() != null && !this.packList.getSelected().isHint
			? this.packList.getSelected().file : ShaderPacks.selected();
	}

	private static boolean canSwitchToWebGpu() {
		return !WebGpuBackend.live() && WebGpuBackend.override() >= 0 && hasWebGpuJs();
	}

	private boolean needsBackendReload() {
		String picked = this.pickedFile();
		if (WebGpuBackend.live()) {
			return picked != null && !ShaderPacks.webgpuShadersEnabled();
		}
		return picked == null && canSwitchToWebGpu();
	}

	private boolean selectionDiffersFromActive() {
		String picked = this.pickedFile();
		String active = ShaderPacks.selected();
		return picked == null ? active != null : !picked.equals(active);
	}

	private void updateSelectionState() {
		String picked = this.pickedFile();
		boolean differs = this.selectionDiffersFromActive();
		boolean needsReload = this.needsBackendReload();

		if (this.optionsButton != null) {
			this.optionsButton.active = picked != null && !this.reloading;
		}
		if (this.removeButton != null) {
			this.removeButton.active = picked != null && !this.reloading;
		}
		if (this.renderScaleButton != null) {
			this.renderScaleButton.setValue(nearestScalePreset(ShaderPacks.renderScale()));
			this.renderScaleButton.active = !this.reloading;
		}
		if (this.applyButton != null) {
			if (this.reloading) {
				this.applyButton.setMessage(Component.literal("Reloading..."));
				this.applyButton.active = false;
			} else if (needsReload) {
				this.applyButton.setMessage(Component.literal("Apply & Reload").withColor(COLOR_AMBER));
				this.applyButton.active = true;
			} else if (differs) {
				this.applyButton.setMessage(Component.literal("Apply").withColor(COLOR_ACTIVE_SOFT));
				this.applyButton.active = true;
			} else {
				this.applyButton.setMessage(Component.literal("Apply"));
				this.applyButton.active = false;
			}
		}
	}

	private void openOptions() {
		String picked = this.pickedFile();
		if (picked == null) {
			return;
		}
		ShaderOptionsScreen screen = ShaderOptionsScreen.open(this, this.options, picked);
		if (screen != null) {
			this.minecraft.gui.setScreen(screen);
		}
	}

	private @Nullable Component statusText() {
		if (this.reloading) {
			return Component.literal("Reloading...").withColor(COLOR_AMBER);
		}
		if (this.transientInstalledStatus != null) {
			return Component.literal(this.transientInstalledStatus).withColor(COLOR_ACTIVE_SOFT);
		}
		String picked = this.pickedFile();
		if (WebGpuBackend.live() && picked != null && !ShaderPacks.webgpuShadersEnabled()) {
			return Component.literal("Reload required to enable shaders").withColor(COLOR_AMBER);
		}
		String selected = ShaderPacks.selected();
		if (selected != null) {
			String s = ShaderPacks.status();
			if (!s.isEmpty() && !"Active".equals(s)) {
				return Component.literal(stripZip(selected) + " · " + s).withColor(COLOR_LIGHT_GRAY);
			}
		}
		return null;
	}

	private void refreshInstalled() {
		this.transientInstalledStatus = null;
		if (this.packList != null) {
			this.packList.reload(this.pickedFile());
		}
		this.updateTabLabels();
		this.updateSelectionState();
	}

	private void removeSelected() {
		if (this.reloading) {
			return;
		}
		String file = this.pickedFile();
		if (file == null) {
			return;
		}
		ShaderPacks.remove(file);
		if (this.packList != null) {
			this.packList.reload(null);
		}
		this.transientInstalledStatus = null;
		this.updateTabLabels();
		this.updateSelectionState();
	}

	private void onApplyClicked() {
		if (this.reloading) {
			return;
		}
		if (this.needsBackendReload()) {
			this.onApplyAndReload();
			return;
		}
		this.applyPickedPack();
	}

	private void applyPickedPack() {
		if (this.reloading) {
			return;
		}
		if (this.needsBackendReload()) {
			this.onApplyAndReload();
			return;
		}
		if (this.packList != null && this.packList.getSelected() != null && !this.packList.getSelected().isHint) {
			String file = this.packList.getSelected().file;
			ShaderPacks.select(file);
			this.transientInstalledStatus = null;
			this.updateSelectionState();
		}
	}

	private void onApplyAndReload() {
		if (this.reloading) {
			return;
		}
		this.reloading = true;
		if (this.packList != null && this.packList.getSelected() != null && !this.packList.getSelected().isHint) {
			ShaderPacks.select(this.packList.getSelected().file);
		}
		this.updateSelectionState();
		WebMods.reloadNow();
	}

	private void onDone() {
		if (this.activeTab == TAB_INSTALLED && this.packList != null
				&& this.packList.getSelected() != null && !this.packList.getSelected().isHint) {
			ShaderPacks.select(this.packList.getSelected().file);
		}
		this.minecraft.gui.setScreen(this.lastScreen);
	}

	@Override
	public void onClose() {
		this.onDone();
	}

	private void onSearchInputChanged(final String value) {
		String next = value == null ? "" : value;
		if (next.equals(this.searchQuery)) {
			return;
		}
		boolean wasEmpty = this.searchQuery.trim().isEmpty();
		String nextTrimmed = next.trim();
		boolean nowEmpty = nextTrimmed.isEmpty();
		this.searchQuery = next;
		if (!this.userPinnedSort) {
			if (wasEmpty && !nowEmpty && this.sortMode == SortMode.DOWNLOADS) {
				this.sortMode = SortMode.RELEVANCE;
				if (this.sortButton != null) {
					this.sortButton.setValue(this.sortMode);
				}
			} else if (!wasEmpty && nowEmpty && this.sortMode == SortMode.RELEVANCE) {
				this.sortMode = SortMode.DOWNLOADS;
				if (this.sortButton != null) {
					this.sortButton.setValue(this.sortMode);
				}
			}
		}
		if (nowEmpty) {
			this.userPinnedSort = false;
		}
		if (nextTrimmed.equals(this.lastSearchedQuery)) {
			this.searchDebounceTicks = -1;
		} else {
			this.searchDebounceTicks = 6;
		}
	}

	private void clearSearch() {
		if (this.searchQuery.isEmpty() && this.lastSearchedQuery.isEmpty()) {
			return;
		}
		this.searchQuery = "";
		this.userPinnedSort = false;
		if (this.sortMode == SortMode.RELEVANCE) {
			this.sortMode = SortMode.DOWNLOADS;
			if (this.sortButton != null) {
				this.sortButton.setValue(this.sortMode);
			}
		}
		if (this.searchBox != null) {
			this.searchBox.setValue("");
		}
		this.searchDebounceTicks = -1;
		this.startModrinthSearch(false);
	}

	private void startModrinthSearch(final boolean loadMore) {
		if (loadMore && (this.browseLoading || this.browseLoadingMore || !this.browseHasMore)) {
			return;
		}
		String query = this.searchQuery.trim();
		int offset = loadMore ? this.browseHits.size() : 0;
		int gen = ModrinthClient.nextSearchGeneration();
		this.activeSearchGen = gen;
		this.searchDebounceTicks = -1;
		this.browseLoadMoreFailed = false;

		if (loadMore) {
			this.browseLoadingMore = true;
			this.browseStatus = "Loading more shaders...";
			this.browseStatusColor = COLOR_MUTED;
			if (this.modrinthList != null) {
				this.modrinthList.rebuildFromState();
			}
		} else {
			this.lastSearchedQuery = query;
			this.browseLoading = true;
			this.browseLoadingMore = false;
			this.browseHits.clear();
			this.browseTotalHits = 0;
			this.browseHasMore = false;
			this.browseStatus = query.isEmpty()
				? "Loading Modrinth shaders..."
				: ("Searching Modrinth for \"" + query + "\"...");
			this.browseStatusColor = COLOR_MUTED;
			if (this.modrinthList != null) {
				this.modrinthList.setScrollAmount(0.0);
				this.modrinthList.rebuildFromState();
			}
		}
		this.updateModrinthButtons();

		ModrinthClient.search(
			gen,
			query,
			"shader",
			"any",
			this.sortMode.key,
			offset,
			PAGE_SIZE,
			res -> {
				if (gen != this.activeSearchGen) {
					return;
				}
				this.browseLoading = false;
				this.browseLoadingMore = false;
				if (!loadMore) {
					this.browseHits.clear();
					this.browseHits.addAll(res.hits);
				} else {
					Set<String> seen = new HashSet<>(this.browseHits.size() * 2 + 8);
					for (ModrinthClient.ProjectHit existing : this.browseHits) {
						if (existing.id != null && !existing.id.isEmpty()) {
							seen.add(existing.id);
						}
					}
					for (ModrinthClient.ProjectHit hit : res.hits) {
						if (hit.id == null || hit.id.isEmpty() || seen.add(hit.id)) {
							this.browseHits.add(hit);
						}
					}
				}
				this.browseTotalHits = res.totalHits;
				this.browseHasMore = res.hasMore() && !res.hits.isEmpty();

				if (this.browseHits.isEmpty()) {
					this.browseStatus = query.isEmpty()
						? "No shaders found"
						: ("No shaders matched \"" + query + "\"");
					this.browseStatusColor = COLOR_AMBER;
				} else {
					this.browseStatus = "";
					this.browseStatusColor = COLOR_MUTED;
				}
				if (this.modrinthList != null) {
					if (!loadMore) {
						this.modrinthList.setScrollAmount(0.0);
					}
					this.modrinthList.rebuildFromState();
				}
				this.updateTabLabels();
				this.updateModrinthButtons();
			},
			err -> {
				if (gen != this.activeSearchGen) {
					return;
				}
				this.browseLoading = false;
				this.browseLoadingMore = false;
				if (loadMore) {
					this.browseLoadMoreFailed = true;
				}
				this.browseStatus = err;
				this.browseStatusColor = COLOR_ERROR;
				if (this.modrinthList != null) {
					this.modrinthList.rebuildFromState();
				}
				this.updateTabLabels();
				this.updateModrinthButtons();
			});
	}

	private static boolean isCurrentMcVersion(final @Nullable String ver) {
		if (ver == null || ver.isEmpty()) {
			return false;
		}
		return "26.3".equals(ver) || ver.startsWith("26.3.") || ver.startsWith("26.3-");
	}

	private static boolean isOutdatedForCurrentMc(final ModrinthClient.@Nullable ProjectHit hit) {
		if (hit == null || hit.gameVersions == null || hit.gameVersions.isEmpty()) {
			return false;
		}
		for (String v : hit.gameVersions) {
			if (isCurrentMcVersion(v)) {
				return false;
			}
		}
		return true;
	}

	private static String latestSupportedMc(final ModrinthClient.@Nullable ProjectHit hit) {
		if (hit == null || hit.gameVersions == null || hit.gameVersions.isEmpty()) {
			return "";
		}
		return hit.gameVersions.get(hit.gameVersions.size() - 1);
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
			String clean = cat.replace('-', ' ').replace('_', ' ');
			if (!clean.isEmpty()) {
				sb.append(Character.toUpperCase(clean.charAt(0))).append(clean.substring(1));
				if (++added >= 3) {
					break;
				}
			}
		}
		return sb.toString();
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

	private void quickInstallSelected(final ModrinthClient.@Nullable ProjectHit hit) {
		if (this.mrInstalling || hit == null) {
			return;
		}
		this.mrInstalling = true;
		this.mrProgressLoaded = 0;
		this.mrProgressTotal = 0;
		String title = hit.title.isEmpty() ? hit.slug : hit.title;
		this.browseStatus = "Fetching " + title + "...";
		this.browseStatusColor = COLOR_AQUA;
		this.updateModrinthButtons();

		ModrinthClient.quickInstall(
			hit,
			(label, step, totalSteps, loaded, total) -> {
				this.mrProgressLoaded = loaded;
				this.mrProgressTotal = total;
				if (step == 0) {
					this.browseStatus = label;
				} else if (total > 0) {
					int pct = (int) Math.min(100L, (loaded * 100L) / total);
					this.browseStatus = "Downloading " + label + " (" + pct + "% - " + formatBytes(loaded) + ")";
				} else {
					this.browseStatus = "Downloading " + label + " (" + formatBytes(loaded) + ")";
				}
			},
			(ok, msg) -> {
				this.mrInstalling = false;
				this.mrProgressLoaded = 0;
				this.mrProgressTotal = 0;
				this.browseStatus = ok ? ("Installed " + title) : msg;
				this.browseStatusColor = ok ? COLOR_ACTIVE_SOFT : COLOR_ERROR;
				this.updateTabLabels();
				this.updateModrinthButtons();
			});
	}

	private void updateModrinthButtons() {
		ModrinthClient.ProjectHit hit = this.selectedHit();
		if (this.mrInstallButton != null) {
			if (this.mrInstalling) {
				this.mrInstallButton.setMessage(Component.literal("Installing..."));
				this.mrInstallButton.active = false;
			} else if (hit != null) {
				String installedFile = ModrinthClient.findInstalledShaderFile(hit);
				this.mrInstallButton.setMessage(Component.literal(installedFile != null ? "Reinstall" : "Install"));
				this.mrInstallButton.active = true;
			} else {
				this.mrInstallButton.setMessage(Component.literal("Install"));
				this.mrInstallButton.active = false;
			}
		}
		if (this.mrDetailsButton != null) {
			this.mrDetailsButton.active = hit != null && !this.mrInstalling;
		}
		if (this.mrRefreshButton != null) {
			this.mrRefreshButton.active = !this.browseLoading && !this.mrInstalling;
		}
	}

	private static String stripZip(final String file) {
		return file.endsWith(".zip") ? file.substring(0, file.length() - 4) : file;
	}

	private String fitText(final String text, final int maxWidth) {
		if (text == null || text.isEmpty() || maxWidth <= 0) {
			return "";
		}
		if (this.font.width(text) <= maxWidth) {
			return text;
		}
		String ellipsis = "...";
		int ew = this.font.width(ellipsis);
		if (maxWidth <= ew) {
			return "";
		}
		return this.font.plainSubstrByWidth(text, maxWidth - ew) + ellipsis;
	}

	private static String formatBytes(final int bytes) {
		if (bytes >= 1024 * 1024) {
			int tenths = (bytes * 10) / (1024 * 1024);
			return (tenths / 10) + "." + (tenths % 10) + " MB";
		}
		return Math.max(1, bytes / 1024) + " KB";
	}

	@JSBody(script = "return !!(typeof navigator !== 'undefined' && navigator.gpu && navigator.gpu.requestAdapter);")
	private static native boolean hasWebGpuJs();

	private static final class StubTab implements Tab {
		private final Component title;
		private final FrameLayout emptyLayout = new FrameLayout();

		StubTab(final Component title) {
			this.title = title;
		}

		@Override
		public Component getTabTitle() {
			return this.title;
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

	private final class PackList extends ObjectSelectionList<PackList.Entry> {
		PackList(final Minecraft minecraft, final int width, final int height, final int y) {
			super(minecraft, width, height, y, 26);
			this.centerListVertically = false;
			this.reload(ShaderPacks.selected());
		}

		void reload(final @Nullable String keepSelection) {
			this.clearEntries();
			String current = ShaderPacks.selected();
			String q = ShaderPackScreen.this.installedFilterQuery.trim().toLowerCase(Locale.ROOT);
			Entry pick = null;
			Entry activeEntry = null;

			if (q.isEmpty() || "off".contains(q) || "vanilla".contains(q) || "none".contains(q)) {
				Entry off = new Entry(null, false);
				this.addEntry(off);
				if (current == null) {
					activeEntry = off;
				}
				if (keepSelection == null) {
					pick = off;
				}
			}

			List<String> packs = ShaderPacks.list();
			for (String name : packs) {
				String clean = stripZip(name);
				if (!q.isEmpty() && !clean.toLowerCase(Locale.ROOT).contains(q) && !name.toLowerCase(Locale.ROOT).contains(q)) {
					continue;
				}
				Entry e = new Entry(name, false);
				this.addEntry(e);
				if (name.equals(current)) {
					activeEntry = e;
				}
				if (keepSelection != null && name.equals(keepSelection)) {
					pick = e;
				}
			}
			if (packs.isEmpty() && q.isEmpty()) {
				this.addEntry(new Entry(null, true));
			} else if (this.children().isEmpty()) {
				this.addEntry(new Entry("No shader packs match \"" + ShaderPackScreen.this.installedFilterQuery.trim() + "\"", true));
			}
			Entry chosen = pick != null ? pick : (activeEntry != null ? activeEntry : null);
			if (chosen == null && !this.children().isEmpty() && !this.children().get(0).isHint) {
				chosen = this.children().get(0);
			}
			this.setSelected(chosen);
		}

		@Override
		public void setSelected(final @Nullable Entry selected) {
			if (selected != null && selected.isHint) {
				return;
			}
			super.setSelected(selected);
			ShaderPackScreen.this.updateSelectionState();
		}

		@Override
		public int getRowWidth() {
			return Math.min(Math.max(200, ShaderPackScreen.this.width - 36), 380);
		}

		final class Entry extends ObjectSelectionList.Entry<Entry> {
			final @Nullable String file;
			final boolean isHint;
			private final Component label;

			Entry(final @Nullable String file, final boolean isHint) {
				this.file = isHint ? null : file;
				this.isHint = isHint;
				if (isHint) {
					this.label = Component.literal(file != null ? file : EMPTY_HINT);
				} else {
					this.label = file == null ? OFF_LABEL : Component.literal(stripZip(file));
				}
			}

			@Override
			public void extractContent(final GuiGraphicsExtractor graphics, final int mouseX, final int mouseY, final boolean hovered, final float a) {
				int x = this.getContentX();
				int y = this.getContentY();
				int w = this.getContentWidth();
				int h = this.getContentHeight();
				int cy = this.getContentYMiddle();

				if (this.isHint) {
					String hint = ShaderPackScreen.this.fitText(this.label.getString(), Math.max(40, w - 8));
					graphics.centeredText(ShaderPackScreen.this.font, hint, x + w / 2, cy - 4, COLOR_MUTED);
					return;
				}

				boolean isSelected = PackList.this.getSelected() == this;
				if (hovered && !isSelected) {
					graphics.fill(x, y, x + w, y + h, 0x16FFFFFF);
				}

				boolean active = this.file == null
					? ShaderPacks.selected() == null
					: this.file.equals(ShaderPacks.selected());

				if (active) {
					graphics.blitSprite(RenderPipelines.GUI_TEXTURED, CHECKMARK_SPRITE, x + 6, cy - 4, 9, 8);
				}

				int textX = x + 22;
				int rightEdge = x + w - 6;

				if (active) {
					String badge = "Active";
					int bw = ShaderPackScreen.this.font.width(badge);
					if (rightEdge - bw > textX + 24) {
						rightEdge -= bw;
						graphics.text(ShaderPackScreen.this.font, badge, rightEdge, cy - 4, COLOR_ACTIVE);
						rightEdge -= 6;
					}
				}

				int maxNameW = Math.max(24, rightEdge - textX);
				String displayName = this.file == null ? OFF_LABEL.getString() : stripZip(this.file);
				graphics.text(
					ShaderPackScreen.this.font,
					ShaderPackScreen.this.fitText(displayName, maxNameW),
					textX,
					cy - 4,
					active ? COLOR_ACTIVE : COLOR_WHITE);
			}

			@Override
			public boolean mouseClicked(final MouseButtonEvent event, final boolean doubleClick) {
				if (this.isHint) {
					return false;
				}
				ShaderPackScreen.this.transientInstalledStatus = null;
				PackList.this.setSelected(this);
				return super.mouseClicked(event, doubleClick);
			}

			@Override
			public Component getNarration() {
				return Component.translatable("narrator.select", this.label);
			}
		}
	}

	private final class ModrinthList extends ObjectSelectionList<ModrinthList.Entry> {
		ModrinthList(final Minecraft minecraft, final int width, final int height, final int y) {
			super(minecraft, width, height, y, 44);
			this.centerListVertically = false;
		}

		void rebuildFromState() {
			ModrinthClient.ProjectHit keep = ShaderPackScreen.this.selectedHit();
			String keepId = keep != null ? keep.id : null;
			this.clearEntries();
			if (ShaderPackScreen.this.browseLoading && ShaderPackScreen.this.browseHits.isEmpty()) {
				String msg = ShaderPackScreen.this.browseStatus.isEmpty() ? "Loading Modrinth shaders..." : ShaderPackScreen.this.browseStatus;
				this.addEntry(new Entry(null, msg, COLOR_MUTED, false));
				this.setSelected(null);
				return;
			}
			if (ShaderPackScreen.this.browseHits.isEmpty()) {
				String msg = ShaderPackScreen.this.browseStatus.isEmpty() ? "No shaders found" : ShaderPackScreen.this.browseStatus;
				this.addEntry(new Entry(null, msg, ShaderPackScreen.this.browseStatusColor, false));
				this.setSelected(null);
				return;
			}
			Entry reselect = null;
			for (ModrinthClient.ProjectHit hit : ShaderPackScreen.this.browseHits) {
				Entry e = new Entry(hit, null, COLOR_WHITE, false);
				this.addEntry(e);
				if (keepId != null && keepId.equals(hit.id)) {
					reselect = e;
				}
			}
			if (ShaderPackScreen.this.browseHasMore) {
				String moreText = ShaderPackScreen.this.browseLoadingMore
					? "Loading more shaders..."
					: ("Load More (" + ShaderPackScreen.this.browseHits.size() + " / "
						+ ModrinthClient.formatCount(ShaderPackScreen.this.browseTotalHits) + ")");
				this.addEntry(new Entry(null, moreText, COLOR_AQUA, true));
			}
			this.setSelected(reselect != null ? reselect : this.children().get(0));
		}

		@Override
		public boolean mouseScrolled(final double mouseX, final double mouseY, final double scrollX, final double scrollY) {
			boolean handled = super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
			if (scrollY < 0.0 && ShaderPackScreen.this.browseHasMore
					&& !ShaderPackScreen.this.browseLoading
					&& !ShaderPackScreen.this.browseLoadingMore
					&& !ShaderPackScreen.this.browseLoadMoreFailed) {
				int maxScroll = this.maxScrollAmount();
				if (maxScroll > 0 && this.scrollAmount() >= maxScroll - 28.0) {
					ShaderPackScreen.this.startModrinthSearch(true);
				}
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
			ShaderPackScreen.this.updateModrinthButtons();
		}

		@Override
		public int getRowWidth() {
			return Math.min(Math.max(200, ShaderPackScreen.this.width - 36), 380);
		}

		final class Entry extends ObjectSelectionList.Entry<Entry> {
			final ModrinthClient.@Nullable ProjectHit hit;
			final @Nullable String message;
			final int messageColor;
			final boolean isLoadMore;

			Entry(final ModrinthClient.@Nullable ProjectHit hit, final @Nullable String message, final int messageColor, final boolean isLoadMore) {
				this.hit = hit;
				this.message = message;
				this.messageColor = messageColor;
				this.isLoadMore = isLoadMore;
			}

			@Override
			public void extractContent(final GuiGraphicsExtractor graphics, final int mouseX, final int mouseY, final boolean hovered, final float a) {
				int x = this.getContentX();
				int y = this.getContentY();
				int w = this.getContentWidth();
				int h = this.getContentHeight();

				if (this.hit == null) {
					if (this.isLoadMore && hovered) {
						graphics.fill(x, y + 2, x + w, y + h - 2, 0x22FFFFFF);
					}
					graphics.centeredText(
						ShaderPackScreen.this.font,
						ShaderPackScreen.this.fitText(this.message == null ? "" : this.message, Math.max(0, w - 8)),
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
						RenderPipelines.GUI_TEXTURED, tex,
						thumbX, thumbY,
						0.0F, 0.0F,
						32, 32,
						ModrinthClient.THUMB_SIZE, ModrinthClient.THUMB_SIZE,
						ModrinthClient.THUMB_SIZE, ModrinthClient.THUMB_SIZE);
				} else {
					graphics.fill(thumbX, thumbY, thumbX + 32, thumbY + 32, this.hit.accentColor());
					graphics.centeredText(ShaderPackScreen.this.font, this.hit.monogram(), thumbX + 16, thumbY + 12, COLOR_WHITE);
				}

				int tx = thumbX + 36;
				int rightEdge = x + w - 4;
				int textW = Math.max(0, rightEdge - tx);
				if (textW <= 0) {
					return;
				}

				int rx = rightEdge;
				String installedFile = ModrinthClient.findInstalledShaderFile(this.hit);
				if (installedFile != null) {
					boolean active = installedFile.equals(ShaderPacks.selected());
					String badge = active ? "Active" : "Installed";
					int bw = ShaderPackScreen.this.font.width(badge);
					if (rx - bw > tx + 44) {
						rx -= bw;
						graphics.text(ShaderPackScreen.this.font, badge, rx, y + 3, active ? COLOR_ACTIVE : COLOR_ACTIVE_SOFT);
						rx -= 6;
					}
				}

				String dlStr = this.hit.formattedDownloads();
				int dlw = ShaderPackScreen.this.font.width(dlStr);
				if (rx - dlw > tx + 48) {
					rx -= dlw;
					graphics.text(ShaderPackScreen.this.font, dlStr, rx, y + 3, COLOR_LIGHT_GRAY);
					rx -= 6;
				}

				int maxTitleW = Math.max(0, rx - tx);
				if (maxTitleW > 0) {
					String titleStr = this.hit.title.isEmpty() ? this.hit.slug : this.hit.title;
					int tw = ShaderPackScreen.this.font.width(titleStr);
					if (tw <= maxTitleW) {
						graphics.text(ShaderPackScreen.this.font, titleStr, tx, y + 3, COLOR_WHITE);
						if (!this.hit.author.isEmpty() && maxTitleW - tw > 28) {
							String by = " by " + this.hit.author;
							graphics.text(ShaderPackScreen.this.font, ShaderPackScreen.this.fitText(by, maxTitleW - tw), tx + tw, y + 3, COLOR_MUTED);
						}
					} else {
						graphics.text(ShaderPackScreen.this.font, ShaderPackScreen.this.fitText(titleStr, maxTitleW), tx, y + 3, COLOR_WHITE);
					}
				}

				String desc = this.hit.description.replace('\r', ' ').replace('\n', ' ').trim();
				graphics.text(ShaderPackScreen.this.font, ShaderPackScreen.this.fitText(desc, textW), tx, y + 15, COLOR_TEXT_GRAY);

				if (isOutdatedForCurrentMc(this.hit)) {
					String latest = latestSupportedMc(this.hit);
					String mcNote = latest.isEmpty() ? "Older MC" : ("MC " + latest);
					int mcW = ShaderPackScreen.this.font.width(mcNote);
					graphics.text(ShaderPackScreen.this.font, mcNote, tx, y + 27, COLOR_AMBER);
					int remW = textW - mcW - 6;
					if (remW > 36) {
						String cats = categorySummary(this.hit);
						if (!cats.isEmpty()) {
							graphics.text(ShaderPackScreen.this.font, ShaderPackScreen.this.fitText("· " + cats, remW), tx + mcW + 5, y + 27, COLOR_MUTED);
						}
					}
				} else {
					String meta = this.hit.metaSummary();
					if (!meta.isEmpty()) {
						graphics.text(ShaderPackScreen.this.font, ShaderPackScreen.this.fitText(meta, textW), tx, y + 27, COLOR_MUTED);
					}
				}
			}

			@Override
			public boolean mouseClicked(final MouseButtonEvent event, final boolean doubleClick) {
				if (this.isLoadMore) {
					ShaderPackScreen.this.playClickSound();
					ShaderPackScreen.this.startModrinthSearch(true);
					return true;
				}
				if (this.hit == null) {
					return false;
				}
				ModrinthList.this.setSelected(this);
				if (doubleClick && !ShaderPackScreen.this.mrInstalling) {
					ShaderPackScreen.this.playClickSound();
					ShaderPackScreen.this.openSelectedDetails();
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
}
