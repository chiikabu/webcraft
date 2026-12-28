// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web.mods;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.CommonColors;
import org.jspecify.annotations.Nullable;

/**
 * Authentic Minecraft 26.3 Modrinth project details &amp; version picker screen built on vanilla
 * {@link HeaderAndFooterLayout} and {@link ObjectSelectionList}.
 */
public class ModrinthProjectScreen extends Screen {
	private static final int COLOR_WHITE = CommonColors.WHITE;
	private static final int COLOR_TEXT_GRAY = CommonColors.TEXT_GRAY;
	private static final int COLOR_LIGHT_GRAY = CommonColors.LIGHT_GRAY;
	private static final int COLOR_MUTED = CommonColors.GRAY;
	private static final int COLOR_SUCCESS = 0xFF55FF55;
	private static final int COLOR_ACTIVE_SOFT = 0xFF7CE88C;
	private static final int COLOR_AQUA = 0xFF55FFFF;
	private static final int COLOR_AMBER = 0xFFFFAA00;
	private static final int COLOR_ERROR = CommonColors.SOFT_RED;

	private static final int HEADER_H = 88;
	private static final int FOOTER_H = 48;

	private enum ViewMode {
		VERSIONS("Versions"),
		CONTENTS("Contents"),
		DESCRIPTION("Description");

		final String label;

		ViewMode(final String label) {
			this.label = label;
		}
	}

	private final Screen lastScreen;
	private final ModrinthClient.ProjectHit hit;
	private HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, HEADER_H, FOOTER_H);

	private ModrinthClient.@Nullable ProjectDetail detail;
	private List<ModrinthClient.ProjectVersion> versions = new ArrayList<>();
	private final Map<String, ModrinthClient.ModpackSummary> modpackSummaries = new HashMap<>();
	private ViewMode viewMode = ViewMode.VERSIONS;

	private boolean loadingVersions;
	private boolean loadingPackSummary;
	private boolean fabricOnly;
	private boolean installing;
	private int progressLoaded;
	private int progressTotal;
	private String statusMessage = "";
	private int statusColor = COLOR_MUTED;
	private String depPreviewText = "";
	private String depPreviewVersionId = "";
	private String selectedVersionId = "";
	private String packSummaryError = "";
	private boolean loadedInitial;
	private int versionsGeneration;
	private boolean cachedInstalled;
	private int cachedInstallRev = Integer.MIN_VALUE;

	private @Nullable VersionList versionList;
	private @Nullable ModpackContentsList contentsList;
	private @Nullable DescriptionList descriptionList;
	private @Nullable Button installButton;
	private @Nullable CycleButton<Boolean> loaderFilterButton;
	private @Nullable CycleButton<ViewMode> viewModeButton;
	private @Nullable Button backButton;

	public ModrinthProjectScreen(final Screen lastScreen, final ModrinthClient.ProjectHit hit) {
		super(Component.literal(hit.title.isEmpty() ? hit.slug : hit.title));
		this.lastScreen = lastScreen;
		this.hit = hit;
		this.fabricOnly = "mod".equals(hit.projectType) || "modpack".equals(hit.projectType);
	}

	private boolean isModpack() {
		return "modpack".equals(this.hit.projectType);
	}

	private boolean isInstalledCached() {
		int rev = ModrinthClient.installRevision();
		if (this.cachedInstallRev != rev) {
			this.cachedInstallRev = rev;
			this.cachedInstalled = ModrinthClient.isInstalled(this.hit);
		}
		return this.cachedInstalled;
	}

	@Override
	protected void init() {
		this.layout = new HeaderAndFooterLayout(this, HEADER_H, FOOTER_H);
		this.versionList = null;
		this.contentsList = null;
		this.descriptionList = null;
		this.installButton = null;
		this.loaderFilterButton = null;
		this.viewModeButton = null;
		this.backButton = null;

		if (!this.isModpack() && this.viewMode == ViewMode.CONTENTS) {
			this.viewMode = ViewMode.VERSIONS;
		}

		if (this.viewMode == ViewMode.VERSIONS) {
			this.versionList = this.layout.addToContents(
				new VersionList(this.minecraft, this.width, this.layout.getContentHeight(), this.layout.getHeaderHeight()));
		} else if (this.viewMode == ViewMode.CONTENTS) {
			this.contentsList = this.layout.addToContents(
				new ModpackContentsList(this.minecraft, this.width, this.layout.getContentHeight(), this.layout.getHeaderHeight()));
		} else {
			this.descriptionList = this.layout.addToContents(
				new DescriptionList(this.minecraft, this.width, this.layout.getContentHeight(), this.layout.getHeaderHeight()));
		}

		boolean showLoaderBtn = "mod".equals(this.hit.projectType) || this.isModpack();
		ViewMode[] allowedViews = this.isModpack()
			? new ViewMode[] { ViewMode.VERSIONS, ViewMode.CONTENTS, ViewMode.DESCRIPTION }
			: new ViewMode[] { ViewMode.VERSIONS, ViewMode.DESCRIPTION };
		int btnGap = 8;
		LinearLayout footer = this.layout.addToFooter(
			LinearLayout.horizontal().spacing(btnGap),
			s -> s.paddingTop(18).alignHorizontallyCenter());

		if (showLoaderBtn) {
			int bw = Math.min(96, Math.max(58, (this.width - 40) / 4));
			this.installButton = footer.addChild(
				Button.builder(Component.literal("Install"), b -> this.onInstallButtonClicked())
					.width(bw).build());
			this.loaderFilterButton = footer.addChild(
				CycleButton.<Boolean>builder(v -> Component.literal(v ? "Compat" : "All"), this.fabricOnly)
					.withValues(Boolean.TRUE, Boolean.FALSE)
					.create(0, 0, bw, 20, Component.literal("Loader"), (b, val) -> {
						if (this.installing) {
							b.setValue(this.fabricOnly);
							return;
						}
						this.fabricOnly = val;
						this.loadVersions();
					}));
			this.viewModeButton = footer.addChild(
				CycleButton.<ViewMode>builder(v -> Component.literal(v.label), this.viewMode)
					.withValues(allowedViews)
					.displayOnlyValue()
					.create(0, 0, bw, 20, Component.literal("View"), (b, val) -> {
						this.viewMode = val;
						this.rebuildWidgets();
					}));
			this.backButton = footer.addChild(
				Button.builder(CommonComponents.GUI_BACK, b -> this.onClose())
					.width(bw).build());
		} else {
			int bw = Math.min(106, Math.max(66, (this.width - 32) / 3));
			this.installButton = footer.addChild(
				Button.builder(Component.literal("Install"), b -> this.onInstallButtonClicked())
					.width(bw).build());
			this.viewModeButton = footer.addChild(
				CycleButton.<ViewMode>builder(v -> Component.literal(v.label), this.viewMode)
					.withValues(allowedViews)
					.displayOnlyValue()
					.create(0, 0, bw, 20, Component.literal("View"), (b, val) -> {
						this.viewMode = val;
						this.rebuildWidgets();
					}));
			this.backButton = footer.addChild(
				Button.builder(CommonComponents.GUI_BACK, b -> this.onClose())
					.width(bw).build());
		}

		this.layout.visitWidgets(this::addRenderableWidget);
		this.repositionElements();

		if (!this.loadedInitial) {
			this.loadedInitial = true;
			this.fetchProjectDetails();
			this.loadVersions();
		} else if (this.versionList != null) {
			if (this.loadingVersions) {
				this.versionList.showMessage("Loading versions from Modrinth...");
			} else {
				this.versionList.populate(this.versions, this.selectedVersionId.isEmpty() ? null : this.selectedVersionId);
			}
		} else if (this.contentsList != null) {
			this.contentsList.rebuild();
		}
		this.updateButtons();
	}

	@Override
	protected void repositionElements() {
		boolean showLoaderBtn = this.loaderFilterButton != null;
		int bw = showLoaderBtn
			? Math.min(96, Math.max(58, (this.width - 40) / 4))
			: Math.min(106, Math.max(66, (this.width - 32) / 3));
		if (this.installButton != null) this.installButton.setWidth(bw);
		if (this.loaderFilterButton != null) this.loaderFilterButton.setWidth(bw);
		if (this.viewModeButton != null) this.viewModeButton.setWidth(bw);
		if (this.backButton != null) this.backButton.setWidth(bw);

		this.layout.arrangeElements();
		if (this.versionList != null) {
			this.versionList.updateSize(this.width, this.layout);
		}
		if (this.contentsList != null) {
			this.contentsList.updateSize(this.width, this.layout);
			this.contentsList.rebuild();
		}
		if (this.descriptionList != null) {
			this.descriptionList.updateSize(this.width, this.layout);
			this.descriptionList.rebuild();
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
		ViewMode prev = this.viewMode;
		if (event.button() == 1) {
			for (GuiEventListener child : this.children()) {
				if (child instanceof CycleButton<?> cb && cb.isVisible() && cb.active && cb.isMouseOver(event.x(), event.y())) {
					if (this.minecraft != null) {
						cb.playDownSound(this.minecraft.getSoundManager());
					}
					cb.mouseScrolled(event.x(), event.y(), 0.0, 1.0);
					if (this.viewMode != prev) {
						this.setDragging(false);
					}
					return true;
				}
			}
		}
		boolean handled = super.mouseClicked(event, doubleClick);
		if (this.viewMode != prev) {
			this.setDragging(false);
		}
		return handled;
	}

	private void fetchProjectDetails() {
		ModrinthClient.fetchProject(
			this.hit.id,
			d -> {
				this.detail = d;
				if (this.descriptionList != null) {
					this.descriptionList.rebuild();
				}
			},
			err -> {
			});
	}

	private void loadVersions() {
		final int gen = ++this.versionsGeneration;
		this.loadingVersions = true;
		this.versions = new ArrayList<>();
		this.depPreviewText = "";
		this.depPreviewVersionId = "";
		this.statusMessage = "Loading versions...";
		this.statusColor = COLOR_MUTED;
		if (this.versionList != null) {
			this.versionList.showMessage("Loading versions from Modrinth...");
		}
		this.updateButtons();

		String loader = this.fabricOnly ? "compatible" : "";
		ModrinthClient.fetchVersions(
			this.hit.id,
			loader,
			list -> {
				if (gen != this.versionsGeneration) {
					return;
				}
				this.loadingVersions = false;
				if (list.isEmpty() && this.fabricOnly) {
					this.fabricOnly = false;
					if (this.loaderFilterButton != null) {
						this.loaderFilterButton.setValue(Boolean.FALSE);
					}
					this.loadVersions();
					return;
				}
				this.versions = list;
				if (this.versionList != null) {
					this.versionList.populate(list, this.selectedVersionId.isEmpty() ? null : this.selectedVersionId);
				} else if (!list.isEmpty() && this.selectedVersionId.isEmpty()) {
					ModrinthClient.ProjectVersion def = pickPreferredVersion(list);
					if (def != null) {
						this.selectedVersionId = def.id;
					}
				}
				if (list.isEmpty()) {
					this.statusMessage = "No downloadable files found";
					this.statusColor = COLOR_AMBER;
				} else {
					this.updateSelectedVersionStatus();
				}
				this.updateDepPreview();
				if (this.contentsList != null) {
					this.contentsList.rebuild();
				}
				this.updateButtons();
			},
			err -> {
				if (gen != this.versionsGeneration) {
					return;
				}
				this.loadingVersions = false;
				this.statusMessage = err;
				this.statusColor = COLOR_ERROR;
				if (this.versionList != null) {
					this.versionList.showMessage(err);
				}
				this.updateButtons();
			});
	}

	private static ModrinthClient.@Nullable ProjectVersion pickPreferredVersion(final List<ModrinthClient.ProjectVersion> list) {
		if (list == null || list.isEmpty()) {
			return null;
		}
		for (ModrinthClient.ProjectVersion v : list) {
			if (v != null && v.supports263()) {
				return v;
			}
		}
		return list.get(0);
	}

	private void updateDepPreview() {
		ModrinthClient.ProjectVersion sel = this.selectedVersion();
		if (sel == null) {
			this.depPreviewText = "";
			this.depPreviewVersionId = "";
			this.loadingPackSummary = false;
			this.packSummaryError = "";
			return;
		}
		this.selectedVersionId = sel.id;
		if (sel.id.equals(this.depPreviewVersionId)) {
			return;
		}
		this.depPreviewVersionId = sel.id;
		if (this.isModpack()) {
			this.packSummaryError = "";
			ModrinthClient.ModpackSummary cached = this.modpackSummaries.get(sel.id);
			if (cached != null) {
				this.loadingPackSummary = false;
				this.depPreviewText = cached.shortStats();
				if (this.contentsList != null) {
					this.contentsList.rebuild();
				}
				return;
			}
			this.loadingPackSummary = true;
			this.depPreviewText = "Inspecting .mrpack...";
			if (this.contentsList != null) {
				this.contentsList.rebuild();
			}
			final String expectedId = sel.id;
			ModrinthClient.inspectModpack(sel.fileUrl, sel.sha1, sel.sha512, sel.filename, sel.fileSize,
				summary -> {
					this.modpackSummaries.put(expectedId, summary);
					if (!expectedId.equals(this.depPreviewVersionId)) {
						return;
					}
					this.loadingPackSummary = false;
					this.packSummaryError = "";
					this.depPreviewText = summary.shortStats();
					if (this.contentsList != null) {
						this.contentsList.rebuild();
					}
				},
				err -> {
					if (!expectedId.equals(this.depPreviewVersionId)) {
						return;
					}
					this.loadingPackSummary = false;
					this.depPreviewVersionId = "";
					this.packSummaryError = err;
					this.depPreviewText = "";
					if (this.contentsList != null) {
						this.contentsList.rebuild();
					}
				});
			return;
		}
		if (sel.requiredDepIds.isEmpty()) {
			this.depPreviewText = sel.requiredDepCount > 0
				? (sel.requiredDepCount + " required dep(s)")
				: "";
			return;
		}
		final String expectedId = sel.id;
		this.depPreviewText = "";
		ModrinthClient.fetchProjectNames(sel.requiredDepIds, names -> {
			if (!expectedId.equals(this.depPreviewVersionId)) {
				return;
			}
			if (names.isEmpty()) {
				this.depPreviewText = sel.requiredDepCount + " required dep(s)";
				return;
			}
			StringBuilder sb = new StringBuilder("Requires: ");
			for (int i = 0; i < Math.min(3, names.size()); i++) {
				if (i > 0) {
					sb.append(", ");
				}
				sb.append(names.get(i));
			}
			if (names.size() > 3) {
				sb.append(" +").append(names.size() - 3);
			}
			this.depPreviewText = sb.toString();
		});
	}

	private ModrinthClient.@Nullable ProjectVersion selectedVersion() {
		if (this.versionList != null && this.versionList.getSelected() != null) {
			return this.versionList.getSelected().version;
		}
		if (!this.selectedVersionId.isEmpty()) {
			for (ModrinthClient.ProjectVersion v : this.versions) {
				if (this.selectedVersionId.equals(v.id)) {
					return v;
				}
			}
		}
		return pickPreferredVersion(this.versions);
	}

	private void updateSelectedVersionStatus() {
		if (this.installing) {
			return;
		}
		this.statusMessage = "";
		this.statusColor = COLOR_MUTED;
	}

	private void onInstallButtonClicked() {
		if (this.installing) {
			return;
		}
		this.installSelected();
	}

	private void installSelected() {
		if (this.installing || ModrinthClient.isInstallInProgress()) {
			return;
		}
		ModrinthClient.ProjectVersion v = this.selectedVersion();
		if (v == null || v.fileUrl.isEmpty()) {
			return;
		}
		String title = this.hit.title.isEmpty() ? this.hit.slug : this.hit.title;
		this.installing = true;
		this.progressLoaded = 0;
		this.progressTotal = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, v.fileSize));
		this.statusMessage = "Downloading " + v.filename + "...";
		this.statusColor = COLOR_AQUA;
		this.updateButtons();

		String clientSide = (this.detail != null && !this.detail.clientSide.isEmpty()) ? this.detail.clientSide : this.hit.clientSide;
		String serverSide = (this.detail != null && !this.detail.serverSide.isEmpty()) ? this.detail.serverSide : this.hit.serverSide;
		ModrinthClient.downloadAndInstall(
			this.hit.id,
			this.hit.slug,
			title,
			this.hit.projectType,
			clientSide,
			serverSide,
			v,
			(label, step, totalSteps, loaded, total) -> {
				this.progressLoaded = loaded;
				this.progressTotal = total;
				String stepTag = totalSteps > 1 ? ("[" + step + "/" + totalSteps + "] ") : "";
				if (step == 0) {
					this.statusMessage = label;
				} else if (total > 0) {
					int pct = (int) Math.min(100L, (loaded * 100L) / total);
					this.statusMessage = stepTag + "Downloading " + label + " (" + pct + "% - "
						+ formatBytes(loaded) + " / " + formatBytes(total) + ")";
				} else {
					this.statusMessage = stepTag + "Downloading " + label + " (" + formatBytes(loaded) + ")";
				}
			},
			(ok, msg) -> {
				this.installing = false;
				this.progressLoaded = 0;
				this.progressTotal = 0;
				if (ok && "shader".equals(this.hit.projectType)) {
					this.statusMessage = "Installed " + title;
					this.statusColor = COLOR_ACTIVE_SOFT;
				} else {
					this.statusMessage = msg;
					this.statusColor = ok ? COLOR_ACTIVE_SOFT : COLOR_ERROR;
				}
				this.updateButtons();
			});
	}

	private void updateButtons() {
		ModrinthClient.ProjectVersion sel = this.selectedVersion();
		boolean busyInstall = this.installing || ModrinthClient.isInstallInProgress();
		if (this.installButton != null) {
			if (busyInstall) {
				this.installButton.setMessage(Component.literal("Installing..."));
				this.installButton.active = false;
			} else {
				this.installButton.setMessage(Component.literal(this.isInstalledCached() ? "Reinstall" : "Install"));
				this.installButton.active = sel != null;
			}
		}
		if (this.loaderFilterButton != null) {
			this.loaderFilterButton.active = !busyInstall && !this.loadingVersions && this.viewMode == ViewMode.VERSIONS;
		}
	}

	private void playClickSound() {
		if (this.minecraft != null) {
			this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK));
		}
	}

	@Override
	public boolean keyPressed(final KeyEvent event) {
		if (event.isConfirmation() && !this.installing && !ModrinthClient.isInstallInProgress()
				&& this.viewMode == ViewMode.VERSIONS && this.versionList != null
				&& this.getFocused() == this.versionList && this.selectedVersion() != null) {
			this.playClickSound();
			this.onInstallButtonClicked();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public void onClose() {
		this.minecraft.gui.setScreen(this.lastScreen);
	}

	@Override
	public void extractRenderState(final GuiGraphicsExtractor graphics) {
		int mouseX = graphics.mouseX();
		int mouseY = graphics.mouseY();
		super.extractRenderState(graphics);

		int panelW = Math.min(Math.max(200, this.width - 36), 380);
		int panelL = (this.width - panelW) / 2;
		int panelR = panelL + panelW;

		graphics.centeredText(this.font, fitText(this.title.getString(), panelW), this.width / 2, 7, COLOR_WHITE);

		int thumbSize = 44;
		int thumbX = panelL + 2;
		int thumbY = 23;
		String iconUrl = (this.detail != null && !this.detail.iconUrl.isEmpty()) ? this.detail.iconUrl : this.hit.iconUrl;
		Identifier tex = ModrinthClient.getOrRequestThumbnail(iconUrl, null);
		if (tex != null) {
			graphics.blit(
				GuiPipeline.TEXTURED, tex,
				thumbX, thumbY,
				0.0F, 0.0F,
				thumbSize, thumbSize,
				ModrinthClient.THUMB_SIZE, ModrinthClient.THUMB_SIZE,
				ModrinthClient.THUMB_SIZE, ModrinthClient.THUMB_SIZE);
		} else {
			graphics.fill(thumbX, thumbY, thumbX + thumbSize, thumbY + thumbSize, this.hit.accentColor());
			graphics.centeredText(this.font, this.hit.monogram(), thumbX + thumbSize / 2, thumbY + thumbSize / 2 - 4, COLOR_WHITE);
		}

		int tx = thumbX + thumbSize + 10;
		int tw = Math.max(40, panelR - tx - 2);

		int rightX = panelR - 2;
		if (this.isInstalledCached()) {
			String inst = "Installed";
			int iw = this.font.width(inst);
			if (rightX - iw > tx + 32) {
				rightX -= iw;
				graphics.text(this.font, inst, rightX, thumbY, COLOR_ACTIVE_SOFT);
				rightX -= 6;
			}
		}
		String typeLabel = cleanProjectType(this.hit.projectType);
		int tlw = this.font.width(typeLabel);
		if (rightX - tlw > tx + 32) {
			rightX -= tlw;
			graphics.text(this.font, typeLabel, rightX, thumbY, this.hit.typeBadgeColor());
			rightX -= 6;
		}

		String authorLine = this.hit.author.isEmpty() ? this.hit.slug : ("by " + this.hit.author);
		int authorMaxW = Math.max(20, rightX - tx);
		graphics.text(this.font, fitText(authorLine, authorMaxW), tx, thumbY, COLOR_LIGHT_GRAY);

		long downloads = this.detail != null ? this.detail.downloads : this.hit.downloads;
		long followers = this.detail != null ? this.detail.followers : this.hit.follows;
		StringBuilder stats = new StringBuilder();
		stats.append(ModrinthClient.formatCount(downloads)).append(" downloads");
		if (followers > 0L) {
			stats.append(" · ").append(ModrinthClient.formatCount(followers)).append(" followers");
		}
		if (this.detail != null && !this.detail.license.isEmpty()) {
			stats.append(" · ").append(this.detail.license);
		}
		graphics.text(this.font, fitText(stats.toString(), tw), tx, thumbY + 12, COLOR_AQUA);

		String desc = (this.detail != null && !this.detail.description.isEmpty())
			? this.detail.description
			: this.hit.description;
		List<String> lines = wrapLines(desc, tw, 2);
		for (int i = 0; i < lines.size(); i++) {
			graphics.text(this.font, lines.get(i), tx, thumbY + 24 + i * 10, COLOR_TEXT_GRAY);
		}

		String sectionLabel = this.viewMode == ViewMode.VERSIONS ? "Versions"
			: (this.viewMode == ViewMode.CONTENTS ? "Pack Contents" : "Description");
		graphics.text(this.font, sectionLabel, panelL + 2, HEADER_H - 12, COLOR_LIGHT_GRAY);
		if (this.viewMode == ViewMode.VERSIONS || this.viewMode == ViewMode.CONTENTS) {
			if (!this.depPreviewText.isEmpty()) {
				int leftEnd = panelL + 2 + this.font.width(sectionLabel) + 8;
				int availW = Math.max(40, panelR - leftEnd - 2);
				String depStr = fitText(this.depPreviewText, availW);
				graphics.text(this.font, depStr, panelR - this.font.width(depStr) - 2, HEADER_H - 12, COLOR_AQUA);
			} else if (this.viewMode == ViewMode.VERSIONS) {
				String vCount = this.loadingVersions
					? "Loading..."
					: (this.versions.size() + (this.fabricOnly ? " compatible" : " files"));
				int vcw = this.font.width(vCount);
				graphics.text(this.font, vCount, panelR - vcw - 2, HEADER_H - 12, COLOR_MUTED);
			}
		}

		int maxStatusW = Math.max(80, Math.min(this.width - 20, 420));
		if (this.installing) {
			int barW = Math.min(maxStatusW - 24, 280);
			int barX = (this.width - barW) / 2;
			int barY = this.height - 34;
			graphics.fill(barX, barY, barX + barW, barY + 4, 0xFF1A1A1A);
			graphics.outline(barX, barY, barW, 4, 0xFF606060);
			if (this.progressTotal > 0) {
				int fillW = (int) Math.min(barW - 2, ((long) this.progressLoaded * (barW - 2)) / this.progressTotal);
				if (fillW > 0) {
					graphics.fill(barX + 1, barY + 1, barX + 1 + fillW, barY + 3, COLOR_SUCCESS);
				}
			} else {
				int span = Math.max(1, barW - 38);
				int pulse = (int) ((System.currentTimeMillis() / 12L) % span);
				int segW = Math.min(barW - 2, 36);
				graphics.fill(barX + 1 + pulse, barY + 1, Math.min(barX + barW - 1, barX + 1 + pulse + segW), barY + 3, COLOR_SUCCESS);
			}
			graphics.centeredText(this.font, fitText(this.statusMessage, maxStatusW), this.width / 2, this.height - 45, this.statusColor);
		} else if (!this.statusMessage.isEmpty()) {
			int footerY = this.height - 41;
			String fitted = fitText(this.statusMessage, maxStatusW);
			graphics.centeredText(this.font, fitted, this.width / 2, footerY, this.statusColor);
			if (!fitted.equals(this.statusMessage) && mouseY >= footerY - 2 && mouseY <= footerY + 11) {
				int halfW = Math.min(maxStatusW, this.font.width(fitted)) / 2 + 4;
				if (mouseX >= this.width / 2 - halfW && mouseX <= this.width / 2 + halfW) {
					graphics.setTooltipForNextFrame(this.font, Component.literal(this.statusMessage).withColor(this.statusColor), mouseX, mouseY);
				}
			}
		}
	}

	private static String cleanProjectType(final String projectType) {
		if ("modpack".equals(projectType)) {
			return "Modpack";
		}
		if ("shader".equals(projectType)) {
			return "Shader";
		}
		if ("resourcepack".equals(projectType)) {
			return "Resource Pack";
		}
		if ("datapack".equals(projectType)) {
			return "Data Pack";
		}
		return "Mod";
	}

	private static String cleanChannelName(final String versionType) {
		if ("beta".equalsIgnoreCase(versionType)) {
			return "Beta";
		}
		if ("alpha".equalsIgnoreCase(versionType)) {
			return "Alpha";
		}
		return "Release";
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

	private List<String> wrapLines(final String text, final int maxWidth, final int maxLines) {
		List<String> out = new ArrayList<>();
		if (text == null || text.isEmpty() || maxWidth <= 16 || maxLines <= 0) {
			return out;
		}
		String rem = text.replace('\r', ' ').replace('\n', ' ').trim();
		while (!rem.isEmpty() && out.size() < maxLines) {
			if (this.font.width(rem) <= maxWidth) {
				out.add(rem);
				break;
			}
			if (out.size() == maxLines - 1) {
				out.add(fitText(rem, maxWidth));
				break;
			}
			String chunk = this.font.plainSubstrByWidth(rem, maxWidth);
			int splitAt = chunk.lastIndexOf(' ');
			if (splitAt > 4) {
				chunk = chunk.substring(0, splitAt);
			}
			if (chunk.isEmpty()) {
				chunk = rem.substring(0, 1);
			}
			out.add(chunk.trim());
			rem = rem.substring(chunk.length()).trim();
		}
		return out;
	}

	private List<String> wrapMarkdownBody(final String raw, final int maxWidth) {
		List<String> out = new ArrayList<>();
		if (raw == null || raw.isEmpty() || maxWidth <= 24) {
			return out;
		}
		String[] paragraphs = raw.replace("\r\n", "\n").replace('\r', '\n').split("\n");
		boolean prevBlank = true;
		for (String para : paragraphs) {
			String cleaned = stripMarkdownLine(para);
			if (cleaned.isEmpty()) {
				if (!prevBlank) {
					out.add("");
					prevBlank = true;
				}
				continue;
			}
			prevBlank = false;
			String rem = cleaned;
			while (!rem.isEmpty()) {
				if (this.font.width(rem) <= maxWidth) {
					out.add(rem);
					break;
				}
				String chunk = this.font.plainSubstrByWidth(rem, maxWidth);
				int splitAt = chunk.lastIndexOf(' ');
				if (splitAt > 4) {
					chunk = chunk.substring(0, splitAt);
				}
				if (chunk.isEmpty()) {
					chunk = rem.substring(0, 1);
				}
				out.add(chunk.trim());
				rem = rem.substring(chunk.length()).trim();
			}
		}
		return out;
	}

	private static String stripMarkdownLine(final String line) {
		String s = line.trim();
		if (s.isEmpty() || s.startsWith("![") || s.startsWith("<img") || s.startsWith("<iframe") || s.startsWith("---")) {
			return "";
		}
		StringBuilder sb = new StringBuilder(s.length());
		boolean inTag = false;
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '<') {
				inTag = true;
				continue;
			}
			if (c == '>') {
				inTag = false;
				continue;
			}
			if (!inTag) {
				sb.append(c);
			}
		}
		String t = sb.toString().trim();
		while (t.startsWith("#")) {
			t = t.substring(1).trim();
		}
		int lb;
		while ((lb = t.indexOf('[')) >= 0) {
			int rb = t.indexOf("](", lb + 1);
			if (rb < 0) {
				break;
			}
			int rp = t.indexOf(')', rb + 2);
			if (rp < 0) {
				break;
			}
			t = t.substring(0, lb) + t.substring(lb + 1, rb) + t.substring(rp + 1);
		}
		t = t.replace("**", "").replace("__", "").replace("`", "");
		return t.trim();
	}

	private static String formatBytes(final long bytes) {
		if (bytes >= 1024L * 1024L) {
			long tenths = (bytes * 10L) / (1024L * 1024L);
			return (tenths / 10L) + "." + (tenths % 10L) + " MB";
		}
		return Math.max(1L, bytes / 1024L) + " KB";
	}

	private final class ModpackContentsList extends ObjectSelectionList<ModpackContentsList.RowEntry> {
		ModpackContentsList(final Minecraft minecraft, final int width, final int height, final int y) {
			super(minecraft, width, height, y, 15);
			this.centerListVertically = false;
		}

		void rebuild() {
			this.clearEntries();
			ModrinthClient.ProjectVersion sel = ModrinthProjectScreen.this.selectedVersion();
			if (sel == null) {
				this.addEntry(new RowEntry(ModrinthProjectScreen.this.loadingVersions
					? "Loading modpack versions..." : "Select a modpack version first.", COLOR_MUTED));
				this.setSelected(null);
				return;
			}
			ModrinthClient.ModpackSummary sum = ModrinthProjectScreen.this.modpackSummaries.get(sel.id);
			if (sum == null) {
				if (ModrinthProjectScreen.this.loadingPackSummary) {
					this.addEntry(new RowEntry("Inspecting " + sel.filename + "...", COLOR_AQUA));
				} else if (!ModrinthProjectScreen.this.packSummaryError.isEmpty()) {
					this.addEntry(new RowEntry("Could not inspect .mrpack: " + ModrinthProjectScreen.this.packSummaryError, COLOR_ERROR));
				} else {
					this.addEntry(new RowEntry("No manifest preview available.", COLOR_MUTED));
				}
				this.setSelected(null);
				return;
			}
			StringBuilder meta = new StringBuilder();
			if (!sum.mcVersion.isEmpty()) {
				meta.append("MC ").append(sum.mcVersion);
			}
			if (!sum.loader.isEmpty() && !"unknown".equalsIgnoreCase(sum.loader)) {
				if (meta.length() > 0) meta.append(" · ");
				meta.append(sum.loader);
			}
			if (sum.totalDownloadBytes > 0L) {
				if (meta.length() > 0) meta.append(" · ");
				meta.append(formatBytes(sum.totalDownloadBytes)).append(" download");
			}
			if (meta.length() > 0) {
				this.addEntry(new RowEntry(meta.toString(), COLOR_AQUA));
			}
			String counts = sum.shortStats();
			if (!counts.isEmpty()) {
				this.addEntry(new RowEntry(counts, COLOR_LIGHT_GRAY));
			}
			if (sum.skippedServerOnlyCount > 0) {
				this.addEntry(new RowEntry(sum.skippedServerOnlyCount + " server-only file(s) skipped automatically", COLOR_MUTED));
			}
			if (!sum.modNames.isEmpty()) {
				this.addEntry(new RowEntry("Included Mods (" + sum.modCount + "):", COLOR_WHITE));
				for (int i = 0; i < sum.modNames.size(); i++) {
					this.addEntry(new RowEntry("  " + (i + 1) + ". " + sum.modNames.get(i), COLOR_TEXT_GRAY));
				}
				if (sum.modCount > sum.modNames.size()) {
					this.addEntry(new RowEntry("  ... +" + (sum.modCount - sum.modNames.size()) + " more", COLOR_MUTED));
				}
			} else {
				this.addEntry(new RowEntry("No JAR mods listed (overrides/packs only).", COLOR_MUTED));
			}
			this.setSelected(null);
		}

		@Override
		public int getRowWidth() {
			return Math.min(Math.max(200, ModrinthProjectScreen.this.width - 36), 380);
		}

		final class RowEntry extends ObjectSelectionList.Entry<RowEntry> {
			final String text;
			final int color;

			RowEntry(final String text, final int color) {
				this.text = text;
				this.color = color;
			}

			@Override
			public void extractContent(final GuiGraphicsExtractor graphics, final boolean hovered) {
				int mouseX = graphics.mouseX();
				int mouseY = graphics.mouseY();
				if (!this.text.isEmpty()) {
					graphics.text(ModrinthProjectScreen.this.font,
						ModrinthProjectScreen.this.fitText(this.text, this.getContentWidth() - 8),
						this.getContentX() + 4, this.getContentY() + 2, this.color);
				}
			}

			@Override
			public Component getNarration() {
				return Component.literal(this.text);
			}
		}
	}

	private final class DescriptionList extends ObjectSelectionList<DescriptionList.LineEntry> {
		DescriptionList(final Minecraft minecraft, final int width, final int height, final int y) {
			super(minecraft, width, height, y, 13);
			this.centerListVertically = false;
		}

		void rebuild() {
			this.clearEntries();
			int maxW = Math.max(60, this.getRowWidth() - 12);
			String source = "";
			if (ModrinthProjectScreen.this.detail != null && !ModrinthProjectScreen.this.detail.body.isEmpty()) {
				source = ModrinthProjectScreen.this.detail.body;
			} else if (ModrinthProjectScreen.this.detail != null && !ModrinthProjectScreen.this.detail.description.isEmpty()) {
				source = ModrinthProjectScreen.this.detail.description;
			} else if (!ModrinthProjectScreen.this.hit.description.isEmpty()) {
				source = ModrinthProjectScreen.this.hit.description;
			}
			List<String> lines = ModrinthProjectScreen.this.wrapMarkdownBody(source, maxW);
			if (lines.isEmpty()) {
				this.addEntry(new LineEntry("No description available.", COLOR_MUTED));
			} else {
				for (String l : lines) {
					this.addEntry(new LineEntry(l, COLOR_TEXT_GRAY));
				}
			}
			this.setSelected(null);
		}

		@Override
		public int getRowWidth() {
			return Math.min(Math.max(200, ModrinthProjectScreen.this.width - 36), 380);
		}

		final class LineEntry extends ObjectSelectionList.Entry<LineEntry> {
			final String text;
			final int color;

			LineEntry(final String text, final int color) {
				this.text = text;
				this.color = color;
			}

			@Override
			public void extractContent(final GuiGraphicsExtractor graphics, final boolean hovered) {
				int mouseX = graphics.mouseX();
				int mouseY = graphics.mouseY();
				if (!this.text.isEmpty()) {
					graphics.text(ModrinthProjectScreen.this.font, this.text, this.getContentX() + 4, this.getContentY() + 1, this.color);
				}
			}

			@Override
			public Component getNarration() {
				return Component.literal(this.text);
			}
		}
	}

	private final class VersionList extends ObjectSelectionList<VersionList.Entry> {
		VersionList(final Minecraft minecraft, final int width, final int height, final int y) {
			super(minecraft, width, height, y, 32);
			this.centerListVertically = false;
		}

		void showMessage(final String msg) {
			this.clearEntries();
			this.addEntry(new Entry(null, msg));
			this.setSelected(null);
		}

		void populate(final List<ModrinthClient.ProjectVersion> list, final @Nullable String keepId) {
			this.clearEntries();
			if (list.isEmpty()) {
				this.addEntry(new Entry(null, "No downloadable versions available."));
				this.setSelected(null);
				return;
			}
			Entry pick = null;
			Entry best263 = null;
			for (ModrinthClient.ProjectVersion v : list) {
				Entry e = new Entry(v, null);
				this.addEntry(e);
				if (keepId != null && keepId.equals(v.id)) {
					pick = e;
				}
				if (best263 == null && v.supports263()) {
					best263 = e;
				}
			}
			this.setSelected(pick != null ? pick : (best263 != null ? best263 : this.children().get(0)));
		}

		@Override
		public void setSelected(final @Nullable Entry selected) {
			if (selected != null && selected.version == null) {
				super.setSelected(null);
			} else {
				super.setSelected(selected);
			}
			ModrinthProjectScreen.this.updateDepPreview();
			if (!ModrinthProjectScreen.this.loadingVersions && !ModrinthProjectScreen.this.versions.isEmpty()) {
				ModrinthProjectScreen.this.updateSelectedVersionStatus();
			}
			ModrinthProjectScreen.this.updateButtons();
		}

		@Override
		public int getRowWidth() {
			return Math.min(Math.max(200, ModrinthProjectScreen.this.width - 36), 380);
		}

		final class Entry extends ObjectSelectionList.Entry<Entry> {
			final ModrinthClient.@Nullable ProjectVersion version;
			final @Nullable String message;

			Entry(final ModrinthClient.@Nullable ProjectVersion version, final @Nullable String message) {
				this.version = version;
				this.message = message;
			}

			@Override
			public void extractContent(final GuiGraphicsExtractor graphics, final boolean hovered) {
				int mouseX = graphics.mouseX();
				int mouseY = graphics.mouseY();
				int x = this.getContentX();
				int y = this.getContentY();
				int w = this.getContentWidth();

				if (this.version == null) {
					graphics.centeredText(
						ModrinthProjectScreen.this.font,
						ModrinthProjectScreen.this.fitText(this.message == null ? "" : this.message, w - 8),
						x + w / 2,
						this.getContentYMiddle() - 4,
						COLOR_MUTED);
					return;
				}

				if (hovered && VersionList.this.getSelected() != this) {
					graphics.fill(x, y, x + w, y + this.getContentHeight(), 0x16FFFFFF);
				}

				String channel = cleanChannelName(this.version.versionType);
				int chW = ModrinthProjectScreen.this.font.width(channel);
				graphics.text(ModrinthProjectScreen.this.font, channel, x + 4, y + 3, this.version.channelColor());

				String rightInfo = buildRightMeta(this.version);
				int rightW = ModrinthProjectScreen.this.font.width(rightInfo);
				int rightX = x + w - rightW - 4;
				boolean is263 = this.version.supports263();
				boolean isOutdated = this.version.isOutdatedMcVersion();
				int rightColor = is263 ? COLOR_AQUA : (isOutdated ? COLOR_AMBER : COLOR_MUTED);
				graphics.text(ModrinthProjectScreen.this.font, rightInfo, rightX, y + 3, rightColor);

				int labelX = x + chW + 10;
				String label = this.version.name.isEmpty() ? this.version.versionNumber : this.version.name;
				int maxLabelW = Math.max(24, rightX - labelX - 6);
				graphics.text(ModrinthProjectScreen.this.font, ModrinthProjectScreen.this.fitText(label, maxLabelW),
					labelX, y + 3, COLOR_WHITE);

				String sub = buildSubMeta(this.version);
				graphics.text(ModrinthProjectScreen.this.font, ModrinthProjectScreen.this.fitText(sub, w - 8),
					x + 4, y + 16, COLOR_MUTED);
			}

			@Override
			public boolean mouseClicked(final MouseButtonEvent event, final boolean doubleClick) {
				if (this.version == null) {
					return false;
				}
				VersionList.this.setSelected(this);
				if (doubleClick && !ModrinthProjectScreen.this.installing) {
					ModrinthProjectScreen.this.playClickSound();
					ModrinthProjectScreen.this.installSelected();
					return true;
				}
				return super.mouseClicked(event, doubleClick);
			}

			@Override
			public Component getNarration() {
				if (this.version == null) {
					return Component.literal(this.message == null ? "" : this.message);
				}
				return Component.translatable("narrator.select", Component.literal(this.version.name));
			}
		}

		private String buildRightMeta(final ModrinthClient.ProjectVersion v) {
			String mc = v.mcVersionsShort();
			String size = v.formattedSize();
			String mcTag = mc.isEmpty() ? "" : ("MC " + mc);
			if (!mcTag.isEmpty() && !size.isEmpty()) {
				return mcTag + " · " + size;
			}
			if (!mcTag.isEmpty()) {
				return mcTag;
			}
			return size;
		}

		private String buildSubMeta(final ModrinthClient.ProjectVersion v) {
			StringBuilder sb = new StringBuilder();
			if (!v.filename.isEmpty()) {
				sb.append(v.filename);
			}
			if (!v.loaders.isEmpty()) {
				if (sb.length() > 0) {
					sb.append(" · ");
				}
				for (int i = 0; i < Math.min(4, v.loaders.size()); i++) {
					if (i > 0) {
						sb.append(", ");
					}
					sb.append(v.loaders.get(i));
				}
			}
			if (v.requiredDepCount > 0) {
				if (sb.length() > 0) {
					sb.append(" · ");
				}
				sb.append(v.requiredDepCount).append(v.requiredDepCount == 1 ? " dep" : " deps");
			}
			if (v.datePublished.length() >= 10) {
				if (sb.length() > 0) {
					sb.append(" · ");
				}
				sb.append(v.datePublished.substring(0, 10));
			}
			return sb.toString();
		}

		private boolean has263(final List<String> gameVersions) {
			for (String gv : gameVersions) {
				if (gv != null && ("26.3".equals(gv) || gv.startsWith("26.3.") || gv.startsWith("26.3-"))) {
					return true;
				}
			}
			return false;
		}
	}
}
