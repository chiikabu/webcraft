// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.PlayerFaceExtractor;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.web.mods.WebMods;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.PlayerSkin;
import org.jspecify.annotations.Nullable;

public class ProfileScreen extends Screen {
	private static final Component TITLE = Component.literal("Profile");
	private static final Component USERNAME_LABEL = Component.literal("Username");
	private static final Component UPLOAD = Component.literal("Upload Skin...");
	private static final Component LINK = Component.literal("Link Microsoft Account");
	private static final Component TAB_OFFLINE = Component.literal("Offline");
	private static final Component TAB_MICROSOFT = Component.literal("Microsoft");

	private static final int WHITE = -1;
	private static final int GREY = 0xFFA0A0A0;
	private static final int LIGHT_GREY = 0xFFD0D0D0;
	private static final int GOLD = 0xFFFFFF55;
	private static final int SKY = 0xFF7AD7F0;
	private static final int RED = 0xFFFF5555;
	private static final int GREEN = 0xFF55FF55;
	private static final int MUTED_GREEN = 0xFF9EE89E;
	private static final int SHIELD_BG = 0xCC16301A;
	private static final int SHIELD_BORDER = 0xFF3E8E4E;

	private static final int TAB_Y = 24;
	private static final int BODY_Y = 50;
	private static final int TILE = 26;
	private static final int FACE = 18;
	private static final int TILE_GAP = 4;
	private static final int ROW_H = 30;

	private final Screen lastScreen;
	private @Nullable EditBox nameEdit;
	private @Nullable Button modelButton;
	private @Nullable Button removeUploadButton;
	private @Nullable SkinGridList skinGrid;
	private int skinIndex = WebProfile.skinIndex();
	private boolean slim = WebProfile.slim();
	private boolean custom = WebProfile.hasCustomSkin();
	private boolean microsoftTab = WebProfile.microsoftMode();
	private String profileStatus = "Only import trusted profiles. Mods can run on import.";
	private int profileStatusColor = GREY;
	private @Nullable String hoveredSkinName;
	private @Nullable PlayerSkin hoveredSkinPreview;

	public ProfileScreen(final Screen lastScreen) {
		super(TITLE);
		this.lastScreen = lastScreen;
	}

	@Override
	protected void init() {
		this.nameEdit = null;
		this.modelButton = null;
		this.removeUploadButton = null;
		this.skinGrid = null;

		this.addRenderableWidget(
			Button.builder(TAB_OFFLINE, button -> this.selectTab(false))
				.bounds(this.width / 2 - 100, TAB_Y, 98, 20).build()
		).active = this.microsoftTab;
		this.addRenderableWidget(
			Button.builder(TAB_MICROSOFT, button -> this.selectTab(true))
				.bounds(this.width / 2 + 2, TAB_Y, 98, 20).build()
		).active = !this.microsoftTab;

		if (this.microsoftTab) {
			this.addAccountButtons();
		} else {
			this.addOfflineBody();
		}

		int footerWidth = Math.min(286, this.width - 16);
		int x = (this.width - footerWidth) / 2;
		int y = this.height - 26;
		int w = (footerWidth - 8) / 3;
		this.addRenderableWidget(Button.builder(Component.literal("Export .epk"), button -> this.exportProfile())
			.bounds(x, y, w, 20).build());
		this.addRenderableWidget(Button.builder(Component.literal("Import .epk"), button -> WebProfilePack.chooseProfileFile(this::onImport))
			.bounds(x + w + 4, y, w, 20).build());
		this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, button -> this.onClose())
			.bounds(x + 2 * w + 8, y, footerWidth - 2 * w - 8, 20).build());

		WebRelayAuth.setListener(this::rebuild);
		WebAccountVault.setListener(this::rebuild);
		WebProfile.setCustomSkinListener(() -> {
			this.custom = true;
			this.rebuild();
		});
	}

	private void exportProfile() {
		this.saveOfflineEdits();
		WebProfilePack.ExportResult result = WebProfilePack.exportCurrentProfile();
		this.profileStatus = result.message();
		this.profileStatusColor = result.ok() ? GREEN : RED;
		this.rebuild();
	}

	private void onImport(WebProfilePack.ImportResult result) {
		this.profileStatus = result.message();
		this.profileStatusColor = result.ok() ? GREEN : RED;
		if (!result.ok()) return;
		this.skinIndex = WebProfile.skinIndex();
		this.slim = WebProfile.slim();
		this.custom = WebProfile.hasCustomSkin();
		if (this.nameEdit != null) this.nameEdit.setValue(WebProfile.username());
		this.rebuild();
		if (result.needsReload() && this.minecraft.gui.screen() == this) {
			this.minecraft.gui.setScreen(new ConfirmScreen(
				confirmed -> {
					if (confirmed) WebMods.reloadNow();
					else this.minecraft.gui.setScreen(this);
				},
				Component.literal("Reload to apply imported mods?"),
				Component.literal("Some imported mods will start the next time Webcraft loads."),
				Component.literal("Reload Now"), Component.literal("Later")));
		}
	}

	private void selectTab(final boolean microsoft) {
		if (this.microsoftTab == microsoft) {
			return;
		}
		if (!this.microsoftTab && this.nameEdit != null) {
			WebProfile.save(this.nameEdit.getValue(), this.skinIndex, this.slim);
		}
		this.microsoftTab = microsoft;
		WebProfile.setMicrosoftMode(microsoft);
		this.rebuild();
	}

	private void addOfflineBody() {
		int rowW = Math.min(260, Math.max(180, this.width - 24));
		int labelW = this.font.width(USERNAME_LABEL) + 8;
		int editW = Math.max(110, rowW - labelW);
		int editX = this.width / 2 - rowW / 2 + labelW;
		this.nameEdit = new EditBox(this.font, editX, BODY_Y, editW, 18, USERNAME_LABEL);
		this.nameEdit.setMaxLength(WebProfile.MAX_NAME);
		this.nameEdit.setValue(WebProfile.username());
		this.nameEdit.setResponder(value -> {
			String clean = WebProfile.filterName(value);
			if (!clean.equals(value)) {
				this.nameEdit.setValue(clean);
			}
		});
		this.addRenderableWidget(this.nameEdit);

		int listTop = BODY_Y + 36;
		int actionRowY = this.height - 50;
		int listH = Math.max(1, actionRowY - 18 - listTop);
		this.skinGrid = new SkinGridList(this.minecraft, this.width, listH, listTop);
		this.addRenderableWidget(this.skinGrid);

		int availW = Math.min(286, Math.max(204, this.width - 16));
		int gap = 4;
		int removeW = 54;
		int uploadW = 84;
		int modelW = Math.max(96, availW - removeW - uploadW - gap * 2);
		int startX = this.width / 2 - (modelW + uploadW + removeW + gap * 2) / 2;

		this.modelButton = this.addRenderableWidget(
			Button.builder(this.modelLabel(), button -> {
				this.slim = !this.slim;
				this.modelButton.setMessage(this.modelLabel());
			}).bounds(startX, actionRowY, modelW, 20).build()
		);
		this.addRenderableWidget(
			Button.builder(UPLOAD, button -> WebProfile.chooseSkinFile())
				.bounds(startX + modelW + gap, actionRowY, uploadW, 20).build()
		);
		this.removeUploadButton = this.addRenderableWidget(
			Button.builder(Component.literal("Remove"), button -> {
				WebProfile.clearCustomSkin();
				this.custom = false;
				this.rebuild();
			}).bounds(startX + modelW + gap + uploadW + gap, actionRowY, removeW, 20).build()
		);
		this.removeUploadButton.active = this.custom || WebProfile.hasCustomSkin();
	}

	private boolean isMicrosoftLinked() {
		return WebAccountVault.hasSession() || WebRelayAuth.state() == WebRelayAuth.LINKED;
	}

	private boolean isMicrosoftPending() {
		return WebAccountVault.directLinkState() == WebAccountVault.DIRECT_PENDING
			|| WebRelayAuth.state() == WebRelayAuth.PENDING;
	}

	private String activeLinkedName() {
		String vaultName = WebAccountVault.linkedName();
		return !vaultName.isEmpty() ? vaultName : WebRelayAuth.linkedName();
	}

	private void startMicrosoftLink() {
		boolean hasRelay = !WebRelayAuth.relayUrl().isEmpty();
		// Normal browsers lack DirectSockets and cannot pass CORS on Xbox/Mojang endpoints,
		// so use the configured Relay directly when DirectSockets is unavailable (avoids a
		// wasted CORS error and prevents trapping the user mid-login on partial-CORS hosts).
		if (hasRelay && !WebAccountVault.isDirectSocketsAvailable()) {
			WebAccountVault.cancelDirectLink();
			WebRelayAuth.startLink();
			this.rebuild();
			return;
		}
		// Try direct relayless Microsoft auth first; fall back to Relay automatically if browser CORS blocks it and a Relay is set.
		WebAccountVault.startDirectLink(hasRelay ? () -> {
			WebAccountVault.cancelDirectLink();
			WebRelayAuth.startLink();
			this.rebuild();
		} : null);
	}

	private void addAccountButtons() {
		int y = BODY_Y + 12;
		if (this.isMicrosoftPending()) {
			this.addRenderableWidget(
				Button.builder(Component.literal("Open Microsoft Login"), button -> this.openVerificationUri())
					.bounds(this.width / 2 - 100, y, 136, 20).build()
			);
			this.addRenderableWidget(
				Button.builder(CommonComponents.GUI_CANCEL, button -> {
					WebAccountVault.cancelDirectLink();
					WebRelayAuth.cancel();
					this.rebuild();
				}).bounds(this.width / 2 + 40, y, 60, 20).build()
			);
		} else if (this.isMicrosoftLinked()) {
			this.addRenderableWidget(
				Button.builder(Component.literal("Unlink Account"), button -> {
					WebAccountVault.signOut();
					WebRelayAuth.unlink();
					WebProfile.applySession(WebProfile.username());
					this.rebuild();
				}).bounds(this.width / 2 - 100, y, 200, 20).build()
			);
		} else {
			this.addRenderableWidget(
				Button.builder(LINK, button -> this.startMicrosoftLink()).bounds(this.width / 2 - 100, y, 200, 20).build()
			);
		}
	}

	private void openVerificationUri() {
		boolean direct = WebAccountVault.directLinkState() == WebAccountVault.DIRECT_PENDING;
		String uri = direct
			? WebAccountVault.directVerificationUriComplete()
			: WebRelayAuth.verificationUriComplete();
		String code = direct ? WebAccountVault.directUserCode() : WebRelayAuth.userCode();
		if (!code.isEmpty() && this.minecraft != null) {
			this.minecraft.keyboardHandler.setClipboard(code);
		}
		if (!uri.isEmpty()) {
			// Open synchronously during the button click so browser userActivation is preserved
			// (Blaze3D.openUri dispatches on an async pool and can be blocked by popup blockers).
			if (!WebMain.openUri(java.net.URI.create(uri))) {
				com.mojang.blaze3d.Blaze3D.openUri(java.net.URI.create(uri));
			}
		}
	}

	@Override
	public void tick() {
		super.tick();
		WebAccountVault.tickDirectLink();
		WebRelayAuth.tick();
	}

	private Component modelLabel() {
		return Component.literal(this.slim ? "Model: Slim (Alex)" : "Model: Classic (Steve)");
	}

	private PlayerSkin activeSelectedSkin() {
		if (this.custom && WebProfile.hasCustomSkin()) {
			return WebProfile.skin();
		}
		return WebProfile.skinFor(this.skinIndex, this.slim);
	}

	private String activeSelectedLabel() {
		if (this.custom && WebProfile.hasCustomSkin()) {
			return "Uploaded Skin";
		}
		return skinSubtitle(this.skinIndex);
	}

	private static String skinSubtitle(final int index) {
		String name = WebProfile.skinDisplayName(index);
		return WebProfile.isConsoleSkin(index) ? name + " (Console Edition)" : name + " (Default)";
	}

	private void selectSkinItem(final SkinItem item) {
		if (item.isCustom) {
			this.custom = true;
		} else {
			this.custom = false;
			this.skinIndex = item.skinIndex;
			if (WebProfile.isConsoleSkin(item.skinIndex)) {
				this.slim = WebProfile.consoleDefaultSlim(item.skinIndex);
				if (this.modelButton != null) {
					this.modelButton.setMessage(this.modelLabel());
				}
			}
		}
		if (this.removeUploadButton != null) {
			this.removeUploadButton.active = this.custom || WebProfile.hasCustomSkin();
		}
		AbstractWidget.playButtonClickSound(this.minecraft.getSoundManager());
	}

	private void rebuild() {
		if (this.minecraft != null) {
			this.minecraft.execute(this::rebuildNow);
		} else {
			this.rebuildNow();
		}
	}

	private void rebuildNow() {
		if (this.minecraft != null && this.minecraft.gui.screen() != this) {
			return;
		}
		String name = this.nameEdit != null ? this.nameEdit.getValue() : WebProfile.username();
		this.rebuildWidgets();
		if (this.nameEdit != null) {
			this.nameEdit.setValue(name);
		}
	}

	@Override
	protected void setInitialFocus() {
		if (this.nameEdit != null) {
			this.setInitialFocus(this.nameEdit);
		}
	}

	@Override
	public boolean keyPressed(final KeyEvent event) {
		if (this.nameEdit != null && this.getFocused() == this.nameEdit && event.isConfirmation()) {
			this.onClose();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public void resize(final int width, final int height) {
		String name = this.nameEdit != null ? this.nameEdit.getValue() : WebProfile.username();
		this.init(width, height);
		if (this.nameEdit != null) {
			this.nameEdit.setValue(name);
		}
	}

	private void saveOfflineEdits() {
		if (!this.microsoftTab && this.nameEdit != null) {
			WebProfile.save(this.nameEdit.getValue(), this.skinIndex, this.slim);
			if (!this.custom && WebProfile.hasCustomSkin()) {
				WebProfile.clearCustomSkin();
			}
		}
	}

	@Override
	public void onClose() {
		this.saveOfflineEdits();
		WebProfile.setMicrosoftMode(this.microsoftTab);
		this.minecraft.gui.setScreen(this.lastScreen);
	}

	@Override
	public void removed() {
		WebProfile.setCustomSkinListener(null);
		WebRelayAuth.setListener(null);
		WebAccountVault.setListener(null);
	}

	private String activeAccountError() {
		String relayErr = WebAccountVault.scrub(WebRelayAuth.error());
		if (!relayErr.isEmpty()) {
			return relayErr;
		}
		return WebAccountVault.directError();
	}

	private Component accountStatus() {
		String error = this.activeAccountError();
		if (!error.isEmpty()) {
			return Component.literal(error);
		}
		if (WebAccountVault.directLinkState() == WebAccountVault.DIRECT_PENDING) {
			return Component.literal("Enter code " + WebAccountVault.directUserCode() + " at " + WebAccountVault.directVerificationUri());
		}
		if (WebRelayAuth.state() == WebRelayAuth.PENDING) {
			return Component.literal("Enter code " + WebRelayAuth.userCode() + " at " + WebRelayAuth.verificationUri());
		}
		if (this.isMicrosoftLinked()) {
			String name = this.activeLinkedName();
			return Component.literal(name.isEmpty() ? "Linked" : ("Linked as " + name));
		}
		return Component.literal("Not linked");
	}

	private int statusColor() {
		return this.activeAccountError().isEmpty() ? GREY : RED;
	}

	@Override
	public void extractRenderState(final GuiGraphicsExtractor graphics, final int mouseX, final int mouseY, final float a) {
		this.hoveredSkinName = null;
		this.hoveredSkinPreview = null;
		super.extractRenderState(graphics, mouseX, mouseY, a);
		graphics.centeredText(this.font, this.title, this.width / 2, 10, WHITE);
		String status = this.profileStatus;
		if (this.font.width(status) > this.width - 16 && status.endsWith("Singleplayer > Import World.")) {
			status = "World save. Use Singleplayer > Import World.";
		}
		graphics.centeredText(this.font, this.font.plainSubstrByWidth(status, this.width - 16),
			this.width / 2, this.height - 63, this.profileStatusColor);
		if (this.microsoftTab) {
			graphics.text(this.font, Component.literal("Account"), this.width / 2 - 100 + 1, BODY_Y, GREY);
			if (this.height >= 169 && this.isMicrosoftLinked() && WebAccountVault.isProtected()) {
				String badge = "Session Protected";
				int bw = this.font.width(badge) + 14;
				int bx = this.width / 2 - bw / 2;
				int by = BODY_Y + 38;
				graphics.fill(bx, by, bx + bw, by + 14, SHIELD_BG);
				graphics.outline(bx, by, bw, 14, SHIELD_BORDER);
				graphics.centeredText(this.font, Component.literal(badge), this.width / 2, by + 3, GREEN);
				if (this.height >= 185) {
					graphics.centeredText(
						this.font,
						Component.literal(WebAccountVault.protectionSummary()),
						this.width / 2,
						by + 18,
						MUTED_GREEN
					);
				}
			}
			graphics.centeredText(this.font, this.accountStatus(), this.width / 2, this.height - 44, this.statusColor());
		} else {
			int rowW = Math.min(260, Math.max(180, this.width - 24));
			int leftX = this.width / 2 - rowW / 2;
			graphics.text(this.font, USERNAME_LABEL, leftX, BODY_Y + 5, GREY);

			String displayLabel = this.hoveredSkinName != null ? this.hoveredSkinName : this.activeSelectedLabel();
			PlayerSkin previewSkin = this.hoveredSkinPreview != null ? this.hoveredSkinPreview : this.activeSelectedSkin();
			int labelColor = this.hoveredSkinName != null ? SKY : LIGHT_GREY;

			String prefix = "Skin: ";
			int totalW = 14 + this.font.width(prefix) + this.font.width(displayLabel);
			int sx = Math.max(8, (this.width - totalW) / 2);
			int sy = BODY_Y + 23;
			if (previewSkin != null) {
				PlayerFaceExtractor.extractRenderState(graphics, previewSkin, sx, sy - 1, 10);
			}
			graphics.text(this.font, prefix, sx + 14, sy, GREY);
			graphics.text(this.font, displayLabel, sx + 14 + this.font.width(prefix), sy, labelColor);
		}
	}

	private record SkinItem(boolean isCustom, int skinIndex, String label, Supplier<PlayerSkin> skinSupplier) {
		boolean isSelected(final ProfileScreen screen) {
			return this.isCustom ? screen.custom : !screen.custom && screen.skinIndex == this.skinIndex;
		}
	}

	private final class SkinGridList extends ObjectSelectionList<SkinGridList.RowEntry> {
		SkinGridList(final Minecraft minecraft, final int width, final int height, final int y) {
			super(minecraft, width, height, y, ROW_H);
			this.populate();
		}

		@Override
		public int getRowWidth() {
			return Math.min(Math.max(200, ProfileScreen.this.width - 36), 316);
		}

		@Override
		public void setSelected(final @Nullable RowEntry selected) {
			// Individual tiles highlight selection; keep full-row selection box disabled.
			super.setSelected(null);
		}

		private int columnsFor(final int cap) {
			int usable = Math.max(TILE, this.getRowWidth() - 12);
			int cols = Math.max(4, (usable + TILE_GAP) / (TILE + TILE_GAP));
			return Math.min(cols, cap);
		}

		private void addChunkedRows(final List<SkinItem> items, final int maxCols) {
			int cols = this.columnsFor(maxCols);
			for (int i = 0; i < items.size(); i += cols) {
				int end = Math.min(items.size(), i + cols);
				this.addEntry(new RowEntry(null, new ArrayList<>(items.subList(i, end))));
			}
		}

		private void populate() {
			this.clearEntries();

			if (ProfileScreen.this.custom || WebProfile.hasCustomSkin()) {
				this.addEntry(new RowEntry("Uploaded Skin", null));
				List<SkinItem> uploaded = new ArrayList<>(1);
				uploaded.add(new SkinItem(true, -1, "Uploaded Skin", WebProfile::skin));
				this.addEntry(new RowEntry(null, uploaded));
			}

			int defaultCount = WebProfile.defaultSkinCount();
			this.addEntry(new RowEntry("Default Skins (" + defaultCount + ")", null));
			List<SkinItem> defaults = new ArrayList<>(defaultCount);
			for (int i = 0; i < defaultCount; i++) {
				final int idx = i;
				defaults.add(new SkinItem(
					false,
					idx,
					skinSubtitle(idx),
					() -> WebProfile.skinFor(idx, ProfileScreen.this.slim)
				));
			}
			this.addChunkedRows(defaults, 9);

			int consoleCount = WebProfile.consoleSkinCount();
			this.addEntry(new RowEntry("Console Edition (" + consoleCount + ")", null));
			List<SkinItem> console = new ArrayList<>(consoleCount);
			for (int i = 0; i < consoleCount; i++) {
				final int idx = defaultCount + i;
				console.add(new SkinItem(
					false,
					idx,
					skinSubtitle(idx),
					() -> WebProfile.skinFor(idx, WebProfile.consoleDefaultSlim(idx))
				));
			}
			this.addChunkedRows(console, 8);
		}

		final class RowEntry extends ObjectSelectionList.Entry<RowEntry> {
			private final @Nullable String sectionTitle;
			private final @Nullable List<SkinItem> items;

			RowEntry(final @Nullable String sectionTitle, final @Nullable List<SkinItem> items) {
				this.sectionTitle = sectionTitle;
				this.items = items;
			}

			private int startX() {
				if (this.items == null || this.items.isEmpty()) {
					return this.getContentX();
				}
				int totalW = this.items.size() * (TILE + TILE_GAP) - TILE_GAP;
				return this.getContentX() + (this.getContentWidth() - totalW) / 2;
			}

			@Override
			public void extractContent(final GuiGraphicsExtractor graphics, final int mouseX, final int mouseY, final boolean hovered, final float a) {
				int x = this.getContentX();
				int y = this.getContentY();
				int w = this.getContentWidth();
				int h = this.getContentHeight();

				if (this.sectionTitle != null) {
					int textY = y + h - 12;
					int titleW = ProfileScreen.this.font.width(this.sectionTitle);
					int cx = x + w / 2;
					int lineY = textY + 4;
					int leftLineEnd = cx - titleW / 2 - 6;
					int rightLineStart = cx + titleW / 2 + 6;
					if (leftLineEnd > x + 4) {
						graphics.fill(x + 4, lineY, leftLineEnd, lineY + 1, 0x55AAAAAA);
					}
					if (rightLineStart < x + w - 4) {
						graphics.fill(rightLineStart, lineY, x + w - 4, lineY + 1, 0x55AAAAAA);
					}
					graphics.centeredText(ProfileScreen.this.font, this.sectionTitle, cx, textY, GOLD);
					return;
				}

				if (this.items == null || this.items.isEmpty()) {
					return;
				}

				boolean pointerInList = mouseY >= SkinGridList.this.getY() && mouseY < SkinGridList.this.getBottom();
				int sx = this.startX();
				int ty = y + (h - TILE) / 2;

				for (int i = 0; i < this.items.size(); i++) {
					SkinItem item = this.items.get(i);
					int tx = sx + i * (TILE + TILE_GAP);
					boolean selected = item.isSelected(ProfileScreen.this);
					boolean tileHovered = pointerInList
						&& mouseX >= tx && mouseX < tx + TILE
						&& mouseY >= ty && mouseY < ty + TILE;

					PlayerSkin skin = item.skinSupplier().get();
					if (tileHovered) {
						ProfileScreen.this.hoveredSkinName = item.label();
						ProfileScreen.this.hoveredSkinPreview = skin;
					}

					int bg = selected ? 0xFF3E3A1E : (tileHovered ? 0xFF424242 : 0xFF222222);
					int border = selected ? GOLD : (tileHovered ? WHITE : 0xFF5A5A5A);
					graphics.fill(tx, ty, tx + TILE, ty + TILE, bg);
					graphics.outline(tx, ty, TILE, TILE, border);
					if (selected) {
						graphics.outline(tx + 1, ty + 1, TILE - 2, TILE - 2, 0xAAFFF080);
					}

					if (skin != null) {
						PlayerFaceExtractor.extractRenderState(
							graphics,
							skin,
							tx + (TILE - FACE) / 2,
							ty + (TILE - FACE) / 2,
							FACE
						);
					}
				}
			}

			@Override
			public boolean mouseClicked(final MouseButtonEvent event, final boolean doubleClick) {
				if (this.items == null || this.items.isEmpty() || event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
					return false;
				}
				int mx = (int) event.x();
				int my = (int) event.y();
				int sx = this.startX();
				int ty = this.getContentY() + (this.getContentHeight() - TILE) / 2;
				if (my < ty || my >= ty + TILE) {
					return false;
				}
				for (int i = 0; i < this.items.size(); i++) {
					int tx = sx + i * (TILE + TILE_GAP);
					if (mx >= tx && mx < tx + TILE) {
						ProfileScreen.this.selectSkinItem(this.items.get(i));
						return true;
					}
				}
				return false;
			}

			@Override
			public Component getNarration() {
				if (this.sectionTitle != null) {
					return Component.literal(this.sectionTitle);
				}
				return Component.literal("Skin row");
			}
		}
	}
}
