// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.web.mods.ModrinthClient;
import net.minecraft.client.web.mods.WebMods;
import net.minecraft.client.web.mods.ModrinthProjectScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.CommonColors;
import org.jspecify.annotations.Nullable;

/**
 * Authentic Minecraft 26.3 Modrinth Resource Packs browser screen built on vanilla
 * {@link HeaderAndFooterLayout} and {@link ObjectSelectionList}, mirroring the Modrinth
 * browse experience in {@code ModsScreen} and {@code ShaderPackScreen}.
 */
public class ModrinthResourcePackScreen extends Screen {
	private static final Component TITLE = Component.literal("Modrinth Resource Packs");
	private static final Component SEARCH_HINT =
		Component.literal("Search Modrinth resource packs or paste URL...").withStyle(EditBox.SEARCH_HINT_STYLE);

	private static final int HEADER_H = 52;
	private static final int FOOTER_H = 48;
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

	private enum VersionFilter {
		ANY("All MC", "any"),
		MC_263("MC 26.3", "26.3"),
		MC_26X("MC 26.x", "26.x");

		final String label;
		final String mcVersion;

		VersionFilter(final String label, final String mcVersion) {
			this.label = label;
			this.mcVersion = mcVersion;
		}
	}

	private enum BrowseCategory {
		ALL("", "Category"),
		VANILLA_LIKE("vanilla-like", "Vanilla+"),
		SIMPLISTIC("simplistic", "Simple"),
		REALISTIC("realistic", "Realistic"),
		COMBAT("combat", "Combat"),
		TWEAKS("tweaks", "Tweaks"),
		GUI("gui", "GUI"),
		UTILITY("utility", "Utility"),
		THEMED("themed", "Themed"),
		RES_16X("16x", "16x"),
		RES_32X("32x", "32x"),
		RES_64X("64x", "64x");

		final String key;
		final String label;

		BrowseCategory(final String key, final String label) {
			this.key = key;
			this.label = label;
		}
	}

	private final Screen lastScreen;
	private HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, HEADER_H, FOOTER_H);

	private @Nullable EditBox searchBox;
	private @Nullable CycleButton<BrowseCategory> categoryButton;
	private @Nullable CycleButton<VersionFilter> versionButton;
	private @Nullable CycleButton<SortMode> sortButton;
	private @Nullable ModrinthList modrinthList;
	private @Nullable Button mrInstallButton;
	private @Nullable Button mrDetailsButton;
	private @Nullable Button mrRefreshButton;
	private boolean offerReload;
	private @Nullable Button mrBackButton;

	private String searchQuery = "";
	private String lastSearchedQuery = "";
	private BrowseCategory category = BrowseCategory.ALL;
	private VersionFilter versionFilter = VersionFilter.ANY;
	private SortMode sortMode = SortMode.DOWNLOADS;
	private boolean userPinnedSort;
	private int activeSearchGen;
	private final List<ModrinthClient.ProjectHit> browseHits = new ArrayList<>();
	private int browseTotalHits;
	private int browseNextOffset;
	private boolean browseHasMore;
	private boolean browseLoading;
	private boolean browseLoadingMore;
	private boolean browseLoadMoreFailed;
	private boolean browseInitialized;
	private String browseFallbackNote = "";
	private String browseStatus = "";
	private int browseStatusColor = COLOR_MUTED;
	private int searchDebounceTicks = -1;
	private boolean mrInstalling;
	private int mrProgressLoaded;
	private int mrProgressTotal;

	public ModrinthResourcePackScreen(final Screen lastScreen) {
		super(TITLE);
		this.lastScreen = lastScreen;
	}

	@Override
	protected void init() {
		this.layout = new HeaderAndFooterLayout(this, HEADER_H, FOOTER_H);
		this.searchBox = null;
		this.categoryButton = null;
		this.versionButton = null;
		this.sortButton = null;
		this.modrinthList = null;
		this.mrInstallButton = null;
		this.mrDetailsButton = null;
		this.mrRefreshButton = null;
		this.mrBackButton = null;

		int barW = this.toolbarWidth();
		int gap = 4;
		int catW = Math.min(68, Math.max(48, barW / 6));
		int verW = Math.min(58, Math.max(44, barW / 7));
		int sortW = Math.min(72, Math.max(52, barW / 6));
		int searchW = Math.max(88, barW - catW - verW - sortW - gap * 3);

		LinearLayout toolbar = this.layout.addToHeader(
			LinearLayout.horizontal().spacing(gap),
			s -> s.paddingTop(24).alignVerticallyMiddle());
		this.searchBox = toolbar.addChild(
			new EditBox(this.font, 0, 0, searchW, 20, Component.literal("Search Resource Packs")));
		this.searchBox.setMaxLength(160);
		this.searchBox.setValue(this.searchQuery);
		this.searchBox.setHint(SEARCH_HINT);
		this.searchBox.setResponder(this::onSearchInputChanged);

		this.categoryButton = toolbar.addChild(
			CycleButton.<BrowseCategory>builder(c -> Component.literal(c.label), this.category)
				.withValues(BrowseCategory.values())
				.displayOnlyValue()
				.create(0, 0, catW, 20, Component.literal("Category"), (b, val) -> {
					this.category = val;
					this.startModrinthSearch(false, false);
				}));

		this.versionButton = toolbar.addChild(
			CycleButton.<VersionFilter>builder(v -> Component.literal(v.label), this.versionFilter)
				.withValues(VersionFilter.values())
				.displayOnlyValue()
				.create(0, 0, verW, 20, Component.literal("Version"), (b, val) -> {
					this.versionFilter = val;
					this.startModrinthSearch(false, false);
				}));

		this.sortButton = toolbar.addChild(
			CycleButton.<SortMode>builder(m -> Component.literal(m.label), this.sortMode)
				.withValues(SortMode.values())
				.displayOnlyValue()
				.create(0, 0, sortW, 20, Component.literal("Sort"), (b, val) -> {
					this.sortMode = val;
					this.userPinnedSort = true;
					this.startModrinthSearch(false, false);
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
				if (this.offerReload) {
					WebMods.reloadNow();
					return;
				}
				ModrinthClient.clearFailedThumbnails();
				this.startModrinthSearch(false, true);
			}).width(bw).build());
		this.mrBackButton = footer.addChild(
			Button.builder(CommonComponents.GUI_BACK, b -> this.onClose())
				.width(bw).build());

		this.layout.visitWidgets(this::addRenderableWidget);
		this.repositionElements();

		if (!this.browseInitialized || !this.searchQuery.trim().equals(this.lastSearchedQuery)) {
			this.browseInitialized = true;
			this.startModrinthSearch(false, false);
		} else {
			this.modrinthList.rebuildFromState();
		}
		this.updateModrinthButtons();
	}

	private int toolbarWidth() {
		return Math.min(Math.max(220, this.width - 36), 440);
	}

	@Override
	protected void repositionElements() {
		int barW = this.toolbarWidth();
		int gap = 4;
		if (this.searchBox != null && this.categoryButton != null && this.versionButton != null && this.sortButton != null) {
			int catW = Math.min(68, Math.max(48, barW / 6));
			int verW = Math.min(58, Math.max(44, barW / 7));
			int sortW = Math.min(72, Math.max(52, barW / 6));
			int searchW = Math.max(88, barW - catW - verW - sortW - gap * 3);
			this.categoryButton.setWidth(catW);
			this.versionButton.setWidth(verW);
			this.sortButton.setWidth(sortW);
			this.searchBox.setWidth(searchW);
		}
		int bw = Math.min(92, Math.max(58, (this.width - 40) / 4));
		if (this.mrInstallButton != null) this.mrInstallButton.setWidth(bw);
		if (this.mrDetailsButton != null) this.mrDetailsButton.setWidth(bw);
		if (this.mrRefreshButton != null) this.mrRefreshButton.setWidth(bw);
		if (this.mrBackButton != null) this.mrBackButton.setWidth(bw);

		this.layout.arrangeElements();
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
	protected void setInitialFocus() {
		if (this.searchBox != null) {
			this.setInitialFocus(this.searchBox);
		}
	}

	@Override
	public void added() {
		super.added();
		this.updateModrinthButtons();
	}

	@Override
	public void removed() {
		ModrinthClient.cancelPendingThumbnails();
		super.removed();
	}

	@Override
	public void tick() {
		super.tick();
		if (this.searchDebounceTicks > 0) {
			this.searchDebounceTicks--;
			if (this.searchDebounceTicks == 0) {
				this.searchDebounceTicks = -1;
				this.startModrinthSearch(false, false);
			}
		}
	}

	@Override
	public boolean mouseClicked(final MouseButtonEvent event, final boolean doubleClick) {
		if (event.button() == 1) {
			for (GuiEventListener child : this.children()) {
				if (child instanceof CycleButton<?> cb && cb.visible && cb.active && cb.isMouseOver(event.x(), event.y())) {
					if (this.minecraft != null) {
						cb.playDownSound(this.minecraft.getSoundManager());
					}
					cb.mouseScrolled(event.x(), event.y(), 0.0, 1.0);
					return true;
				}
			}
		}
		return super.mouseClicked(event, doubleClick);
	}

	@Override
	public boolean keyPressed(final KeyEvent event) {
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
			this.startModrinthSearch(false, false);
			return true;
		}
		if (event.isConfirmation() && !this.mrInstalling && !ModrinthClient.isInstallInProgress()
				&& (this.searchBox == null || this.getFocused() != this.searchBox)
				&& this.selectedHit() != null) {
			this.openSelectedDetails();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public void onClose() {
		this.minecraft.gui.setScreen(this.lastScreen);
	}

	@Override
	public void extractRenderState(final GuiGraphicsExtractor graphics, final int mouseX, final int mouseY, final float a) {
		super.extractRenderState(graphics, mouseX, mouseY, a);

		int panelW = this.toolbarWidth();
		graphics.centeredText(this.font, fitText(TITLE.getString(), panelW), this.width / 2, 8, COLOR_WHITE);

		int maxStatusW = Math.max(80, Math.min(this.width - 20, 440));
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
		} else {
			String msg = !this.browseStatus.isEmpty() ? this.browseStatus : this.browseFallbackNote;
			int color = !this.browseStatus.isEmpty() ? this.browseStatusColor : COLOR_AMBER;
			if (!msg.isEmpty()) {
				int footerY = this.height - 41;
				String fitted = fitText(msg, maxStatusW);
				graphics.centeredText(this.font, fitted, this.width / 2, footerY, color);
				if (!fitted.equals(msg) && mouseY >= footerY - 2 && mouseY <= footerY + 11) {
					int halfW = Math.min(maxStatusW, this.font.width(fitted)) / 2 + 4;
					if (mouseX >= this.width / 2 - halfW && mouseX <= this.width / 2 + halfW) {
						graphics.setTooltipForNextFrame(this.font, Component.literal(msg).withColor(color), mouseX, mouseY);
					}
				}
			}
		}
	}

	private void playClickSound() {
		if (this.minecraft != null) {
			this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
		}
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
		this.startModrinthSearch(false, false);
	}

	private void startModrinthSearch(final boolean loadMore, final boolean forceRefresh) {
		if (loadMore && (this.browseLoading || this.browseLoadingMore || !this.browseHasMore)) {
			return;
		}
		String query = this.searchQuery.trim();
		int offset = loadMore ? Math.max(this.browseNextOffset, this.browseHits.size()) : 0;
		int gen = ModrinthClient.nextSearchGeneration();
		this.activeSearchGen = gen;
		this.searchDebounceTicks = -1;
		this.browseLoadMoreFailed = false;

		if (loadMore) {
			this.browseLoadingMore = true;
			this.browseStatus = "Loading more resource packs...";
			this.browseStatusColor = COLOR_MUTED;
			if (this.modrinthList != null) {
				this.modrinthList.rebuildFromState();
			}
		} else {
			ModrinthClient.cancelPendingThumbnails();
			this.lastSearchedQuery = query;
			this.browseLoading = true;
			this.browseLoadingMore = false;
			this.browseHits.clear();
			this.browseTotalHits = 0;
			this.browseNextOffset = 0;
			this.browseHasMore = false;
			this.browseFallbackNote = "";
			this.browseStatus = query.isEmpty()
				? "Loading Modrinth resource packs..."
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
			"resourcepack",
			this.versionFilter.mcVersion,
			"",
			this.category.key,
			this.sortMode.key,
			offset,
			PAGE_SIZE,
			forceRefresh,
			res -> {
				if (gen != this.activeSearchGen) {
					return;
				}
				this.browseLoading = false;
				this.browseLoadingMore = false;
				if (!loadMore) {
					this.browseHits.clear();
					this.browseHits.addAll(res.hits);
					this.browseFallbackNote = res.fallbackNote;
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
				this.browseNextOffset = Math.max(res.nextOffset, this.browseHits.size());
				this.browseHasMore = res.hasMore() && !res.hits.isEmpty();

				if (this.browseHits.isEmpty()) {
					this.browseStatus = query.isEmpty()
						? "No resource packs found"
						: ("No resource packs matched \"" + query + "\"");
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
		if (hit.supports263()) {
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
		if (hit == null) {
			return "";
		}
		return hit.latestMcVersion();
	}

	private static String categorySummary(final ModrinthClient.ProjectHit hit) {
		StringBuilder sb = new StringBuilder();
		int added = 0;
		for (String cat : hit.categories) {
			if ("minecraft".equalsIgnoreCase(cat) || "fabric".equalsIgnoreCase(cat)
					|| "quilt".equalsIgnoreCase(cat) || "forge".equalsIgnoreCase(cat)
					|| "neoforge".equalsIgnoreCase(cat)) {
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
		if (this.mrInstalling || ModrinthClient.isInstallInProgress() || hit == null) {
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
				this.browseStatus = ok ? msg : (msg == null || msg.isEmpty() ? ("Install failed for " + title) : msg);
				this.browseStatusColor = !ok ? COLOR_ERROR : ModrinthClient.entityFeaturesNeedReload() ? COLOR_AMBER : COLOR_ACTIVE_SOFT;
				this.updateModrinthButtons();
			});
	}

	private void updateModrinthButtons() {
		ModrinthClient.ProjectHit hit = this.selectedHit();
		boolean busyInstall = this.mrInstalling || ModrinthClient.isInstallInProgress();
		if (this.mrInstallButton != null) {
			if (busyInstall) {
				this.mrInstallButton.setMessage(Component.literal("Installing..."));
				this.mrInstallButton.active = false;
			} else if (hit != null) {
				String installedFile = ModrinthClient.findInstalledResourcePackFile(hit);
				this.mrInstallButton.setMessage(Component.literal(installedFile != null ? "Reinstall" : "Install"));
				this.mrInstallButton.active = true;
			} else {
				this.mrInstallButton.setMessage(Component.literal("Install"));
				this.mrInstallButton.active = false;
			}
		}
		if (this.mrDetailsButton != null) {
			this.mrDetailsButton.active = hit != null && !busyInstall;
		}
		if (this.mrRefreshButton != null) {
			this.offerReload = ModrinthClient.entityFeaturesNeedReload();
			this.mrRefreshButton.setMessage(Component.literal(this.offerReload ? "Reload Mods" : "Refresh"));
			this.mrRefreshButton.active = !this.browseLoading && !busyInstall;
		}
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

	private final class ModrinthList extends ObjectSelectionList<ModrinthList.Entry> {
		ModrinthList(final Minecraft minecraft, final int width, final int height, final int y) {
			super(minecraft, width, height, y, 44);
			this.centerListVertically = false;
		}

		void rebuildFromState() {
			ModrinthClient.ProjectHit keep = ModrinthResourcePackScreen.this.selectedHit();
			String keepId = keep != null ? keep.id : null;
			this.clearEntries();
			if (ModrinthResourcePackScreen.this.browseLoading && ModrinthResourcePackScreen.this.browseHits.isEmpty()) {
				String msg = ModrinthResourcePackScreen.this.browseStatus.isEmpty()
					? "Loading Modrinth resource packs..."
					: ModrinthResourcePackScreen.this.browseStatus;
				this.addEntry(new Entry(null, msg, COLOR_MUTED, false));
				this.setSelected(null);
				return;
			}
			if (ModrinthResourcePackScreen.this.browseHits.isEmpty()) {
				String msg = ModrinthResourcePackScreen.this.browseStatus.isEmpty()
					? "No resource packs found"
					: ModrinthResourcePackScreen.this.browseStatus;
				this.addEntry(new Entry(null, msg, ModrinthResourcePackScreen.this.browseStatusColor, false));
				this.setSelected(null);
				return;
			}
			Entry reselect = null;
			for (ModrinthClient.ProjectHit hit : ModrinthResourcePackScreen.this.browseHits) {
				Entry e = new Entry(hit, null, COLOR_WHITE, false);
				this.addEntry(e);
				if (keepId != null && keepId.equals(hit.id)) {
					reselect = e;
				}
			}
			if (ModrinthResourcePackScreen.this.browseHasMore) {
				String moreText = ModrinthResourcePackScreen.this.browseLoadingMore
					? "Loading more resource packs..."
					: (ModrinthResourcePackScreen.this.browseLoadMoreFailed
						? "Failed to load more - click to retry"
						: ("Load More (" + ModrinthResourcePackScreen.this.browseHits.size() + " / "
							+ ModrinthClient.formatCount(ModrinthResourcePackScreen.this.browseTotalHits) + ")"));
				int color = ModrinthResourcePackScreen.this.browseLoadMoreFailed ? COLOR_AMBER : COLOR_AQUA;
				this.addEntry(new Entry(null, moreText, color, true));
			}
			this.setSelected(reselect != null ? reselect : this.children().get(0));
		}

		@Override
		public boolean mouseScrolled(final double mouseX, final double mouseY, final double scrollX, final double scrollY) {
			boolean handled = super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
			if (scrollY < 0.0 && ModrinthResourcePackScreen.this.browseHasMore
					&& !ModrinthResourcePackScreen.this.browseLoading
					&& !ModrinthResourcePackScreen.this.browseLoadingMore
					&& !ModrinthResourcePackScreen.this.browseLoadMoreFailed) {
				int maxScroll = this.maxScrollAmount();
				if (maxScroll > 0 && this.scrollAmount() >= maxScroll - 28.0) {
					ModrinthResourcePackScreen.this.startModrinthSearch(true, false);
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
			ModrinthResourcePackScreen.this.updateModrinthButtons();
		}

		@Override
		public int getRowWidth() {
			return ModrinthResourcePackScreen.this.toolbarWidth();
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
						ModrinthResourcePackScreen.this.font,
						ModrinthResourcePackScreen.this.fitText(this.message == null ? "" : this.message, Math.max(0, w - 8)),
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
					graphics.centeredText(ModrinthResourcePackScreen.this.font, this.hit.monogram(), thumbX + 16, thumbY + 12, COLOR_WHITE);
				}

				int tx = thumbX + 36;
				int rightEdge = x + w - 4;
				int textW = Math.max(0, rightEdge - tx);
				if (textW <= 0) {
					return;
				}

				int rx = rightEdge;
				String installedFile = ModrinthClient.findInstalledResourcePackFile(this.hit);
				if (installedFile != null) {
					boolean active = WebPacks.isResourcePackSelected(installedFile);
					String badge = active ? "Active" : "Installed";
					int bw = ModrinthResourcePackScreen.this.font.width(badge);
					if (rx - bw > tx + 44) {
						rx -= bw;
						graphics.text(ModrinthResourcePackScreen.this.font, badge, rx, y + 3, active ? COLOR_ACTIVE : COLOR_ACTIVE_SOFT);
						rx -= 6;
					}
				}

				String dlStr = this.hit.formattedDownloads();
				int dlw = ModrinthResourcePackScreen.this.font.width(dlStr);
				if (rx - dlw > tx + 48) {
					rx -= dlw;
					graphics.text(ModrinthResourcePackScreen.this.font, dlStr, rx, y + 3, COLOR_LIGHT_GRAY);
					rx -= 6;
				}

				int maxTitleW = Math.max(0, rx - tx);
				if (maxTitleW > 0) {
					String titleStr = this.hit.title.isEmpty() ? this.hit.slug : this.hit.title;
					int tw = ModrinthResourcePackScreen.this.font.width(titleStr);
					if (tw <= maxTitleW) {
						graphics.text(ModrinthResourcePackScreen.this.font, titleStr, tx, y + 3, COLOR_WHITE);
						if (!this.hit.author.isEmpty() && maxTitleW - tw > 28) {
							String by = " by " + this.hit.author;
							graphics.text(ModrinthResourcePackScreen.this.font, ModrinthResourcePackScreen.this.fitText(by, maxTitleW - tw), tx + tw, y + 3, COLOR_MUTED);
						}
					} else {
						graphics.text(ModrinthResourcePackScreen.this.font, ModrinthResourcePackScreen.this.fitText(titleStr, maxTitleW), tx, y + 3, COLOR_WHITE);
					}
				}

				String desc = this.hit.description.replace('\r', ' ').replace('\n', ' ').trim();
				graphics.text(ModrinthResourcePackScreen.this.font, ModrinthResourcePackScreen.this.fitText(desc, textW), tx, y + 15, COLOR_TEXT_GRAY);

				String cats = categorySummary(this.hit);
				if (isOutdatedForCurrentMc(this.hit)) {
					String latest = latestSupportedMc(this.hit);
					String mcNote = latest.isEmpty() ? "Older MC" : ("MC " + latest);
					int mcW = ModrinthResourcePackScreen.this.font.width(mcNote);
					graphics.text(ModrinthResourcePackScreen.this.font, mcNote, tx, y + 27, COLOR_AMBER);
					int remW = textW - mcW - 6;
					if (remW > 36 && !cats.isEmpty()) {
						graphics.text(ModrinthResourcePackScreen.this.font, ModrinthResourcePackScreen.this.fitText("· " + cats, remW), tx + mcW + 5, y + 27, COLOR_MUTED);
					}
				} else {
					String meta = !cats.isEmpty() ? cats : this.hit.metaSummary();
					if (!meta.isEmpty()) {
						graphics.text(ModrinthResourcePackScreen.this.font, ModrinthResourcePackScreen.this.fitText(meta, textW), tx, y + 27, COLOR_MUTED);
					}
				}
			}

			@Override
			public boolean mouseClicked(final MouseButtonEvent event, final boolean doubleClick) {
				if (this.isLoadMore) {
					ModrinthResourcePackScreen.this.playClickSound();
					ModrinthResourcePackScreen.this.startModrinthSearch(true, false);
					return true;
				}
				if (this.hit == null) {
					return false;
				}
				ModrinthList.this.setSelected(this);
				if (doubleClick && !ModrinthResourcePackScreen.this.mrInstalling && !ModrinthClient.isInstallInProgress()) {
					ModrinthResourcePackScreen.this.playClickSound();
					ModrinthResourcePackScreen.this.openSelectedDetails();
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
