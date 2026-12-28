// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.util.Locale;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.level.GameType;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;

public class OpenToLanScreen extends Screen {
	private static final int GREY = -6250336;
	private static final int GOLD = 0xFFFFD166;
	private static final int GREEN = 0xFF55FF88;
	private static final int CYAN = 0xFF66E0FF;
	private static final int RED = -43691;
	private static final int MIN_PLAYERS = 2;
	private static final int MAX_PLAYERS = 32;

	private final Screen lastScreen;
	private EditBox passwordEdit;
	private EditBox p2pReplyEdit;
	private CycleButton<Boolean> visibilityButton;
	private CycleButton<String> modSyncButton;
	private Button startButton;
	private Button p2pButton;
	private Button copyButton;
	private Button p2pStep1CopyButton;
	private Button p2pPasteReplyButton;
	private Button p2pCopyAgainButton;
	private Button p2pNewInviteButton;
	private long copiedAt;
	private long p2pOfferCopiedAt;
	private String p2pOfferCode = "";
	private String p2pStatus = "";
	private String lastAutoReply = "";
	private boolean p2pStatusError;
	private boolean p2pBusy;
	private boolean autoCreateInvite;
	private int lastObservedPeers;
	private LanGate.LanModManifest cachedManifest;

	public OpenToLanScreen(final Screen lastScreen) {
		super(Component.translatable("lanServer.title"));
		this.lastScreen = lastScreen;
	}

	private GameType currentLocalGameMode() {
		if (this.minecraft != null && this.minecraft.gameMode != null) {
			GameType current = this.minecraft.gameMode.getPlayerMode();
			if (current != null) {
				return current;
			}
		}
		return GameType.SURVIVAL;
	}

	private boolean currentLocalHasCommands() {
		return this.minecraft != null
			&& this.minecraft.player != null
			&& this.minecraft.player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
	}

	@Override
	protected void init() {
		int left = this.width / 2 - 155;
		int right = this.width / 2 + 5;
		int topY = Math.max(22, Math.min(this.height / 4 - 24, 34));
		int y = topY;

		// Ensure concrete defaults so clicking start always sends valid values.
		GameType hostMode = this.currentLocalGameMode();
		if (WebWorkerLifecycle.lanGameType < 0) {
			WebWorkerLifecycle.lanGameType = hostMode.getId();
		}
		if (WebWorkerLifecycle.lanCommands < 0) {
			WebWorkerLifecycle.lanCommands = this.currentLocalHasCommands() ? 1 : 0;
		}
		this.cachedManifest = WebWorkerLifecycle.buildCurrentLanManifest();
		if (WebWorkerLifecycle.lanP2pActive && this.p2pOfferCode.isEmpty()) {
			this.p2pOfferCode = p2pPendingOfferCodeJs();
		}
		this.lastObservedPeers = WebWorkerLifecycle.lanP2pActive ? p2pHostPeerCountJs() : 0;

		GameType guestMode = GameType.byId(WebWorkerLifecycle.lanGameType);
		this.addRenderableWidget(CycleButton.builder(GameType::getShortDisplayName, guestMode)
			.withValues(GameType.SURVIVAL, GameType.SPECTATOR, GameType.CREATIVE, GameType.ADVENTURE)
			.create(left, y, 150, 20, Component.literal("Guest Mode"), (b, v) -> {
				WebWorkerLifecycle.lanGameType = v.getId();
				WebWorkerLifecycle.requestLanSettings();
			}));
		this.addRenderableWidget(CycleButton.onOffBuilder(WebWorkerLifecycle.lanCommands > 0)
			.create(right, y, 150, 20, Component.translatable("selectWorld.allowCommands"), (b, v) -> {
				WebWorkerLifecycle.lanCommands = v ? 1 : 0;
				WebWorkerLifecycle.requestLanSettings();
			}));

		y += 23;
		this.addRenderableWidget(CycleButton.builder(GameType::getShortDisplayName, hostMode)
			.withValues(GameType.SURVIVAL, GameType.CREATIVE, GameType.ADVENTURE, GameType.SPECTATOR)
			.create(left, y, 150, 20, Component.literal("Your Mode"), (b, v) -> {
				WebWorkerLifecycle.requestHostSelfGameMode(v.getId());
			}));
		this.addRenderableWidget(new MaxPlayersSlider(right, y, 150, 20));

		y += 23;
		this.visibilityButton = this.addRenderableWidget(CycleButton.<Boolean>builder(
				priv -> Component.literal(priv ? "Private" : "Public"), WebWorkerLifecycle.lanPrivate)
			.withValues(Boolean.FALSE, Boolean.TRUE)
			.create(left, y, 150, 20, Component.literal("Visibility"), (b, v) -> WebWorkerLifecycle.lanPrivate = v));
		this.modSyncButton = this.addRenderableWidget(CycleButton.<String>builder(
				OpenToLanScreen::modSyncLabel, LanGate.normalizeSyncMode(WebWorkerLifecycle.lanModSyncMode))
			.withValues(LanGate.SYNC_REQUIRED, LanGate.SYNC_OPTIONAL, LanGate.SYNC_SERVER_ONLY)
			.create(right, y, 150, 20, Component.literal("Mod Sync"), (b, v) -> {
				WebWorkerLifecycle.lanModSyncMode = v;
				this.cachedManifest = WebWorkerLifecycle.buildCurrentLanManifest();
				WebWorkerLifecycle.requestLanModManifestUpdate();
			}));

		y += 23;
		this.passwordEdit = new EditBox(this.font, left, y, 310, 20, Component.literal("Password"));
		this.passwordEdit.setMaxLength(64);
		this.passwordEdit.setHint(Component.literal("Password (optional)").withColor(GREY));
		this.passwordEdit.setValue(WebWorkerLifecycle.lanPassword);
		this.passwordEdit.setResponder(value -> {
			WebWorkerLifecycle.lanPassword = value;
			WebWorkerLifecycle.requestLanSettings();
		});
		this.addRenderableWidget(this.passwordEdit);

		// Relay Code OR Guided 2-Click Direct Invite region
		int shareY = y + 38;
		this.copyButton = this.addRenderableWidget(Button.builder(Component.literal("Copy"), button -> {
			String code = worldCode();
			if (!code.isEmpty()) {
				this.copyToClipboard(code);
				this.copiedAt = System.currentTimeMillis();
			}
		}).bounds(this.width / 2 + 60, shareY, 50, 20).build());

		// Step 1 (no active pending invite yet): single prominent Copy Invite button
		this.p2pStep1CopyButton = this.addRenderableWidget(Button.builder(Component.literal("Copy Invite"), b -> this.generateP2pInvite())
			.bounds(this.width / 2 - 95, shareY, 190, 20).build());

		// Step 2 (invite created & copied): 1-click Paste Friend's Code + Copy Invite + New + auto-accept Ctrl+V box
		this.p2pPasteReplyButton = this.addRenderableWidget(Button.builder(Component.literal("Paste Friend's Code"), b -> this.pasteFriendReply())
			.bounds(left, shareY, 156, 20).build());
		this.p2pCopyAgainButton = this.addRenderableWidget(Button.builder(Component.literal("Copy Invite"), b -> {
			if (!this.p2pOfferCode.isEmpty()) {
				this.copyToClipboard(this.p2pOfferCode);
				this.p2pOfferCopiedAt = System.currentTimeMillis();
				this.p2pStatus = "Invite copied! Send to your friend.";
				this.p2pStatusError = false;
			}
		}).bounds(left + 160, shareY, 96, 20).build());
		this.p2pNewInviteButton = this.addRenderableWidget(Button.builder(Component.literal("New"), b -> this.generateP2pInvite())
			.bounds(left + 260, shareY, 50, 20).build());

		int replyBoxY = shareY + 23;
		this.p2pReplyEdit = new EditBox(this.font, left, replyBoxY, 310, 20, Component.literal("Friend's Code"));
		this.p2pReplyEdit.setMaxLength(16384);
		this.p2pReplyEdit.setHint(Component.literal("Or paste friend's code here (Ctrl+V)").withColor(GREY));
		this.p2pReplyEdit.setResponder(value -> {
			if (this.p2pBusy || !WebWorkerLifecycle.lanP2pActive || this.p2pOfferCode.isEmpty()) {
				return;
			}
			String trimmed = value == null ? "" : value.trim();
			if (trimmed.isEmpty()) {
				this.lastAutoReply = "";
				return;
			}
			if (trimmed.equals(this.lastAutoReply)) {
				return;
			}
			if (looksLikeP2pReply(trimmed)) {
				this.lastAutoReply = trimmed;
				this.acceptP2pReply(trimmed);
			}
		});
		this.addRenderableWidget(this.p2pReplyEdit);

		int footerY = this.height - 28;
		boolean hasRelay = this.hasRelayConfigured();
		if (hasRelay) {
			this.startButton = this.addRenderableWidget(Button.builder(Component.translatable("lanServer.start"), button -> this.toggleRelayLan())
				.bounds(left, footerY, 114, 20).build());
			this.p2pButton = this.addRenderableWidget(Button.builder(Component.literal("Direct Invite"), button -> this.toggleP2pLan())
				.bounds(left + 118, footerY, 108, 20).build());
		} else {
			this.startButton = this.addRenderableWidget(Button.builder(Component.translatable("lanServer.start"), button -> this.toggleRelayLan())
				.bounds(left, footerY, 114, 20).build());
			this.startButton.setVisible(false);
			this.p2pButton = this.addRenderableWidget(Button.builder(Component.literal("Host World"), button -> this.toggleP2pLan())
				.bounds(left, footerY, 222, 20).build());
		}
		this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, button -> this.onClose())
			.bounds(left + 230, footerY, 80, 20).build());
	}

	private static Component modSyncLabel(final String mode) {
		if (LanGate.SYNC_OPTIONAL.equals(mode)) {
			return Component.literal("Optional");
		}
		if (LanGate.SYNC_SERVER_ONLY.equals(mode)) {
			return Component.literal("Server-Only");
		}
		return Component.literal("Required");
	}

	private boolean hasRelayConfigured() {
		String socket = WebRelayAuth.relaySocketUrl();
		return socket != null && !socket.isEmpty();
	}

	private void copyToClipboard(final String text) {
		if (text == null || text.isEmpty()) {
			return;
		}
		if (this.minecraft != null && this.minecraft.keyboardHandler != null) {
			this.minecraft.keyboardHandler.setClipboard(text);
		}
		writeClipboardJs(text);
	}

	private static boolean looksLikeP2pReply(final String raw) {
		if (raw == null) {
			return false;
		}
		if (p2pIsReplyCodeJs(raw)) {
			return true;
		}
		String clean = raw.replaceAll("\\s+", "");
		if (clean.length() < 12) {
			return false;
		}
		String head = clean.substring(0, Math.min(6, clean.length())).toUpperCase(Locale.ROOT);
		return head.startsWith("P2PA") || head.startsWith("P2PR");
	}

	private void toggleRelayLan() {
		if (WebWorkerLifecycle.lanStatus() == WebLifecycleMsg.HOST_BOUND && !WebWorkerLifecycle.lanP2pActive) {
			WebWorkerLifecycle.requestLanClose();
		} else if (!this.hasRelayConfigured()) {
			this.toggleP2pLan();
		} else {
			this.autoCreateInvite = false;
			this.p2pOfferCode = "";
			this.p2pStatus = "";
			this.p2pStatusError = false;
			WebWorkerLifecycle.requestLanOpen(WebRelays.unmask(WebRelayAuth.relaySocketUrl()));
		}
	}

	private void toggleP2pLan() {
		if (WebWorkerLifecycle.lanP2pActive && WebWorkerLifecycle.lanStatus() == WebLifecycleMsg.HOST_BOUND) {
			this.autoCreateInvite = false;
			this.p2pOfferCode = "";
			this.p2pStatus = "";
			this.p2pStatusError = false;
			this.lastAutoReply = "";
			WebWorkerLifecycle.requestLanClose();
			return;
		}
		if (!WebWorkerLifecycle.isP2pSupportedJs()) {
			this.p2pStatus = "Direct hosting is unavailable in this browser";
			this.p2pStatusError = true;
			return;
		}
		this.p2pOfferCode = "";
		this.lastAutoReply = "";
		this.p2pStatus = "Creating invite...";
		this.p2pStatusError = false;
		this.autoCreateInvite = true;
		WebWorkerLifecycle.requestLanP2pOpen();
	}

	private void generateP2pInvite() {
		if (this.p2pBusy || !WebWorkerLifecycle.lanP2pActive) {
			return;
		}
		this.autoCreateInvite = false;
		this.p2pBusy = true;
		this.lastAutoReply = "";
		if (this.p2pReplyEdit != null) {
			this.p2pReplyEdit.setValue("");
		}
		this.p2pStatus = "Creating invite...";
		this.p2pStatusError = false;
		p2pCreateOfferJs((offer, err) -> {
			this.p2pBusy = false;
			if (err != null && !err.isEmpty()) {
				this.p2pStatus = friendlyHostError(err);
				this.p2pStatusError = true;
				return;
			}
			this.p2pOfferCode = offer == null ? "" : offer;
			if (!this.p2pOfferCode.isEmpty()) {
				this.copyToClipboard(this.p2pOfferCode);
				this.p2pOfferCopiedAt = System.currentTimeMillis();
				this.p2pStatus = "Invite copied! Send to friend, then paste their code.";
				this.p2pStatusError = false;
			}
		});
	}

	private void pasteFriendReply() {
		if (this.p2pBusy || !WebWorkerLifecycle.lanP2pActive) {
			return;
		}
		String typed = this.p2pReplyEdit != null && this.p2pReplyEdit.getValue() != null
			? this.p2pReplyEdit.getValue().trim() : "";
		if (!typed.isEmpty() && looksLikeP2pReply(typed)) {
			this.acceptP2pReply(typed);
			return;
		}
		readClipboardJs((clip, err) -> {
			String text = clip == null ? "" : clip.trim();
			if (text.isEmpty() && this.minecraft != null && this.minecraft.keyboardHandler != null) {
				String fallback = this.minecraft.keyboardHandler.getClipboard();
				if (fallback != null) {
					text = fallback.trim();
				}
			}
			if (text.isEmpty()) {
				this.p2pStatus = "Clipboard empty — press Ctrl+V in the box below";
				this.p2pStatusError = true;
				if (this.p2pReplyEdit != null) {
					this.setFocused(this.p2pReplyEdit);
				}
				return;
			}
			if (text.equals(this.p2pOfferCode)) {
				this.p2pStatus = "That's your own invite — copy your friend's reply code first";
				this.p2pStatusError = true;
				return;
			}
			if (this.p2pReplyEdit != null) {
				this.lastAutoReply = text;
				this.p2pReplyEdit.setValue(text);
			}
			this.acceptP2pReply(text);
		});
	}

	private void acceptP2pReply(final String rawReply) {
		if (this.p2pBusy || !WebWorkerLifecycle.lanP2pActive) {
			return;
		}
		String ans = rawReply == null ? "" : rawReply.trim();
		if (ans.isEmpty()) {
			return;
		}
		if (ans.equals(this.p2pOfferCode)) {
			this.p2pStatus = "That's your own invite — paste your friend's reply code";
			this.p2pStatusError = true;
			return;
		}
		this.p2pBusy = true;
		this.p2pStatus = "Connecting to friend...";
		this.p2pStatusError = false;
		p2pAcceptAnswerJs(ans, (ok, err) -> {
			this.p2pBusy = false;
			if (ok) {
				if (this.p2pReplyEdit != null) {
					this.p2pReplyEdit.setValue("");
				}
				this.lastAutoReply = "";
				this.p2pOfferCode = "";
				this.p2pStatus = "Friend accepted! Joining your world...";
				this.p2pStatusError = false;
			} else {
				this.p2pStatus = friendlyHostError(err);
				this.p2pStatusError = true;
			}
		});
	}

	private static String friendlyHostError(final String raw) {
		if (raw == null || raw.isEmpty()) {
			return "Invalid friend code — ask them to copy it again";
		}
		String low = raw.toLowerCase(Locale.ROOT);
		if (low.contains("prefix") || low.contains("base64") || low.contains("invalid") || low.contains("malformed") || low.contains("range")) {
			return "Invalid friend code — make sure you copied their reply";
		}
		if (low.contains("generate")) {
			return "Click Copy Invite first to create an invite";
		}
		if (low.contains("maximum")) {
			return "World is full (max direct players reached)";
		}
		return raw;
	}

	private static String worldCode() {
		if (WebWorkerLifecycle.lanP2pActive) {
			return "";
		}
		int port = WebWorkerLifecycle.lanPort();
		return port <= 0 ? "" : LanServers.encodeCode(RelayStore.builtinIndex(WebRelays.current()), port);
	}

	@Override
	public boolean keyPressed(final net.minecraft.client.input.KeyEvent event) {
		if (event.isConfirmation() && this.p2pReplyEdit != null && this.p2pReplyEdit.isVisible()
				&& this.p2pReplyEdit.isFocused() && !this.p2pBusy) {
			String val = this.p2pReplyEdit.getValue();
			if (val != null && !val.trim().isEmpty()) {
				this.acceptP2pReply(val.trim());
				return true;
			}
		}
		return super.keyPressed(event);
	}

	@Override
	public void onClose() {
		this.minecraft.gui.setScreen(this.lastScreen);
	}

	@Override
	public void extractRenderState(final GuiGraphicsExtractor graphics) {
		byte state = WebWorkerLifecycle.lanStatus();
		boolean open = state == WebLifecycleMsg.HOST_BOUND;
		boolean opening = state == WebLifecycleMsg.HOST_OPENING;
		boolean p2pOpen = open && WebWorkerLifecycle.lanP2pActive;
		boolean relayOpen = open && !WebWorkerLifecycle.lanP2pActive;
		boolean hasRelay = this.hasRelayConfigured();

		if (p2pOpen) {
			int peers = p2pHostPeerCountJs();
			String livePending = p2pPendingOfferCodeJs();
			if (!this.p2pOfferCode.isEmpty() && livePending.isEmpty() && !this.p2pBusy) {
				this.p2pOfferCode = "";
				this.lastAutoReply = "";
				if (this.p2pReplyEdit != null) {
					this.p2pReplyEdit.setValue("");
				}
				if (peers > this.lastObservedPeers) {
					this.p2pStatus = "Friend connected! (" + peers + " online)";
					this.p2pStatusError = false;
				}
			} else if (peers > this.lastObservedPeers) {
				this.p2pStatus = "Friend connected! (" + peers + " online)";
				this.p2pStatusError = false;
			}
			this.lastObservedPeers = peers;
			if (this.autoCreateInvite && !this.p2pBusy && this.p2pOfferCode.isEmpty()) {
				this.generateP2pInvite();
			}
		}

		this.startButton.setVisible(hasRelay);
		this.startButton.setMessage(relayOpen ? Component.literal("Stop LAN")
			: opening && !WebWorkerLifecycle.lanP2pActive ? Component.literal("Opening...")
			: Component.literal("Start LAN"));
		this.startButton.active = hasRelay && !opening && !p2pOpen && (relayOpen || WebWorkerLifecycle.active());

		this.p2pButton.setMessage(p2pOpen ? Component.literal("Stop Hosting")
			: opening && WebWorkerLifecycle.lanP2pActive ? Component.literal("Starting...")
			: hasRelay ? Component.literal("Direct Invite") : Component.literal("Host World"));
		this.p2pButton.active = !opening && !relayOpen && WebWorkerLifecycle.isP2pSupportedJs() && (p2pOpen || WebWorkerLifecycle.active());

		this.visibilityButton.active = !open && !opening && hasRelay;
		if (this.modSyncButton != null) {
			this.modSyncButton.active = this.cachedManifest != null && this.cachedManifest.modded;
		}

		String code = relayOpen ? worldCode() : "";
		this.copyButton.setVisible(!code.isEmpty());
		this.copyButton.setMessage(Component.literal(System.currentTimeMillis() - this.copiedAt < 1500 ? "Copied!" : "Copy"));

		boolean hasPendingInvite = p2pOpen && !this.p2pOfferCode.isEmpty();
		boolean showStep1 = p2pOpen && !hasPendingInvite;
		int peersNow = p2pOpen ? this.lastObservedPeers : 0;

		this.p2pStep1CopyButton.setVisible(showStep1);
		this.p2pStep1CopyButton.active = showStep1 && !this.p2pBusy;
		this.p2pStep1CopyButton.setMessage(Component.literal(
			this.p2pBusy ? "Creating Invite..."
			: peersNow > 0 ? "Invite Another Friend" : "Copy Invite"));

		this.p2pPasteReplyButton.setVisible(hasPendingInvite);
		this.p2pPasteReplyButton.active = hasPendingInvite && !this.p2pBusy;
		this.p2pCopyAgainButton.setVisible(hasPendingInvite);
		this.p2pCopyAgainButton.active = hasPendingInvite && !this.p2pBusy;
		this.p2pCopyAgainButton.setMessage(Component.literal(
			System.currentTimeMillis() - this.p2pOfferCopiedAt < 1500 ? "Copied!" : "Copy Invite"));
		this.p2pNewInviteButton.setVisible(hasPendingInvite);
		this.p2pNewInviteButton.active = hasPendingInvite && !this.p2pBusy;
		this.p2pReplyEdit.setVisible(hasPendingInvite);

		super.extractRenderState(graphics);
		int center = this.width / 2;
		graphics.centeredText(this.font, this.title, center, Math.max(8, this.passwordEdit.getY() - 84), -1);

		int modLineY = this.passwordEdit.getY() + 24;
		this.renderModSummary(graphics, center, modLineY);

		int shareY = this.copyButton.getY();
		if (!code.isEmpty()) {
			graphics.text(this.font, Component.literal("Code: " + code), center - 110, shareY + 6, -1);
		} else if (p2pOpen) {
			int statusY = hasPendingInvite ? (shareY + 47) : (shareY + 26);
			String msg;
			int color;
			if (!this.p2pStatus.isEmpty()) {
				msg = this.p2pStatus;
				color = this.p2pStatusError ? RED : (this.p2pBusy ? GOLD : GREEN);
			} else if (peersNow > 0) {
				msg = "Direct hosting active · " + peersNow + (peersNow == 1 ? " friend online" : " friends online");
				color = GREEN;
			} else {
				msg = "Click Copy Invite and send it to your friend";
				color = GREY;
			}
			graphics.centeredText(this.font, Component.literal(fit(msg, this.width - 28)), center, statusY, color);
		} else if (state == WebLifecycleMsg.HOST_ERROR) {
			graphics.centeredText(this.font, Component.literal(fit(WebWorkerLifecycle.lanMessage(), this.width - 28)), center, shareY + 6, RED);
		} else if (!this.p2pStatus.isEmpty() && this.p2pStatusError) {
			graphics.centeredText(this.font, Component.literal(fit(this.p2pStatus, this.width - 28)), center, shareY + 6, RED);
		}
	}

	private void renderModSummary(final GuiGraphicsExtractor graphics, final int center, final int y) {
		LanGate.LanModManifest m = this.cachedManifest;
		if (m == null || !m.modded) {
			graphics.centeredText(this.font, Component.literal("Mods: Vanilla (client-only mods stay local)"), center, y, GREY);
			return;
		}
		int synced = 0;
		int serverOnly = 0;
		for (LanGate.LanModItem it : m.mods) {
			if (it.serverOnly) {
				serverOnly++;
			} else if (it.clientRequired) {
				synced++;
			}
		}
		String text;
		int color;
		if (m.hasModpack()) {
			String mpName = m.modpackName.isEmpty() ? m.modpackSlug : m.modpackName;
			text = "Modpack: " + mpName + " (" + m.mods.size() + " mods) · Sync: " + m.syncMode;
			color = GOLD;
		} else if (synced == 0 && serverOnly > 0) {
			text = "Server-Only Mods: " + serverOnly + " (host-only, no guest download)";
			color = CYAN;
		} else {
			text = "Modded LAN: " + synced + " guest mod" + (synced == 1 ? "" : "s")
				+ (serverOnly > 0 ? ", " + serverOnly + " server-only" : "")
				+ " · Sync: " + m.syncMode;
			color = GOLD;
		}
		graphics.centeredText(this.font, Component.literal(fit(text, this.width - 28)), center, y, color);
	}

	private String fit(final String text, final int maxWidth) {
		if (text == null || text.isEmpty() || maxWidth <= 12) {
			return "";
		}
		if (this.font.width(text) <= maxWidth) {
			return text;
		}
		String ellipsis = "...";
		return this.font.plainSubstrByWidth(text, Math.max(0, maxWidth - this.font.width(ellipsis))) + ellipsis;
	}

	@JSFunctor
	private interface OfferResult extends JSObject {
		void done(String offerCode, String error);
	}

	@JSFunctor
	private interface AnswerResult extends JSObject {
		void done(boolean ok, String error);
	}

	@JSFunctor
	private interface ClipboardResult extends JSObject {
		void done(String text, String error);
	}

	@JSBody(params = { "cb" }, script = ""
		+ "if (!globalThis.__minecraftP2pLan) { cb('', 'Direct hosting unavailable'); return; }"
		+ "globalThis.__minecraftP2pLan.createOffer(function(code, err) { cb(code || '', err || ''); });")
	private static native void p2pCreateOfferJs(OfferResult cb);

	@JSBody(params = { "answer", "cb" }, script = ""
		+ "if (!globalThis.__minecraftP2pLan) { cb(false, 'Direct hosting unavailable'); return; }"
		+ "globalThis.__minecraftP2pLan.acceptAnswer(answer, function(ok, err) { cb(!!ok, err || ''); });")
	private static native void p2pAcceptAnswerJs(String answer, AnswerResult cb);

	@JSBody(script = "return (globalThis.__minecraftP2pLan && globalThis.__minecraftP2pLan.hostPeerCount()) | 0;")
	private static native int p2pHostPeerCountJs();

	@JSBody(script = "return (globalThis.__minecraftP2pLan && typeof globalThis.__minecraftP2pLan.pendingOfferCode === 'function') ? String(globalThis.__minecraftP2pLan.pendingOfferCode() || '') : '';")
	private static native String p2pPendingOfferCodeJs();

	@JSBody(params = { "raw" }, script = "return !!(globalThis.__minecraftP2pLan && typeof globalThis.__minecraftP2pLan.isReplyCode === 'function' && globalThis.__minecraftP2pLan.isReplyCode(raw));")
	private static native boolean p2pIsReplyCodeJs(String raw);

	@JSBody(params = { "text" }, script = ""
		+ "try {"
		+ "  if (typeof navigator !== 'undefined' && navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {"
		+ "    navigator.clipboard.writeText(String(text || '')).catch(function() {});"
		+ "  }"
		+ "} catch (e) {}")
	private static native void writeClipboardJs(String text);

	@JSBody(params = { "cb" }, script = ""
		+ "try {"
		+ "  if (typeof navigator !== 'undefined' && navigator.clipboard && typeof navigator.clipboard.readText === 'function') {"
		+ "    navigator.clipboard.readText().then(function(t) { cb(String(t || ''), ''); }, function(e) { cb('', String(e || 'denied')); });"
		+ "    return;"
		+ "  }"
		+ "} catch (e) {}"
		+ "cb('', 'unavailable');")
	private static native void readClipboardJs(ClipboardResult cb);

	private static final class MaxPlayersSlider extends AbstractSliderButton {
		MaxPlayersSlider(final int x, final int y, final int width, final int height) {
			super(x, y, width, height, CommonComponents.EMPTY, toValue(WebWorkerLifecycle.lanMaxPlayers));
			this.updateMessage();
		}

		private static double toValue(final int players) {
			int clamped = Math.max(MIN_PLAYERS, Math.min(MAX_PLAYERS, players));
			return (clamped - MIN_PLAYERS) / (double)(MAX_PLAYERS - MIN_PLAYERS);
		}

		private int players() {
			return MIN_PLAYERS + (int)Math.round(this.value * (MAX_PLAYERS - MIN_PLAYERS));
		}

		@Override
		protected void updateMessage() {
			this.setMessage(Component.literal("Max Players: " + this.players()));
		}

		@Override
		protected void applyValue() {
			WebWorkerLifecycle.lanMaxPlayers = this.players();
			WebWorkerLifecycle.requestLanSettings();
		}
	}
}
