// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.io.ByteArrayOutputStream;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.browser.Window;
import org.teavm.jso.typedarrays.Int8Array;

public class LanJoinScreen extends Screen {
	private static final int GREY = -6250336;
	private static final int GREEN = 0xFF55FF88;
	private static final int GOLD = 0xFFFFD166;
	private static final int RED = -43691;
	private static final int MANIFEST_PROBE_TIMEOUT_MS = 3500;
	private static final int MAX_PROBE_BUFFER_BYTES = LanGate.MAX_MANIFEST_BYTES + 64;

	private final Screen lastScreen;
	private final String worldName;
	private final String address;
	private EditBox codeEdit;
	private EditBox passwordEdit;
	private EditBox p2pAnswerBox;
	private Button pasteCodeButton;
	private Button joinButton;
	private Button copyAnswerButton;
	private String error = "";
	private String p2pAnswer = "";
	private String p2pStatus = "";
	private String lastAutoInvite = "";
	private boolean p2pWaiting;
	private boolean p2pConnectedLaunched;
	private long answerCopiedAt;

	public LanJoinScreen(final Screen lastScreen, final String worldName, final String address) {
		this(lastScreen, worldName, address, "");
	}

	public LanJoinScreen(final Screen lastScreen, final String worldName, final String address, final String initialError) {
		super(Component.literal(address == null || address.isEmpty() ? "Join with Code" : cleanWorldTitle(worldName)));
		this.lastScreen = lastScreen;
		this.worldName = cleanWorldTitle(worldName);
		this.address = address == null ? "" : address;
		this.error = initialError == null ? "" : initialError;
	}

	/**
	 * Connects to a LAN world, first probing for an in-band Terraria-style LAN Mod Manifest when
	 * targeting a relayed or Direct P2P LAN host. Opens {@link LanModConfirmScreen} BEFORE entering
	 * the world if client mods need downloading/enabling or consent.
	 */
	public static void connect(final Screen parent, final String name, final String address, final String password) {
		String cleanName = cleanWorldTitle(name);
		String safeAddr = address == null ? "" : address.trim();
		String safePass = password == null ? "" : password;
		if (safeAddr.isEmpty()) {
			return;
		}
		ServerAddress parsed = ServerAddress.parseString(safeAddr);
		boolean isP2p = LanServers.isP2pAddress(parsed.getHost(), parsed.getPort());
		boolean isRelayLan = LanServers.LOOPBACK.equals(parsed.getHost()) && !WebRelayAuth.relaySocketUrl().isEmpty();
		if (!isP2p && !isRelayLan) {
			connectDirect(parent, cleanName, safeAddr, safePass);
			return;
		}
		Minecraft.getInstance().gui.setScreen(new ManifestProbeScreen(
			parent, cleanName, safeAddr, parsed.getHost(), parsed.getPort(), safePass, isP2p));
	}

	/** Connects directly to {@code address} without re-probing the LAN mod manifest. */
	public static void connectDirect(final Screen parent, final String name, final String address, final String password) {
		String cleanName = cleanWorldTitle(name);
		LanServers.usePassword(address, password);
		ServerData data = new ServerData(cleanName.isEmpty() ? "LAN World" : cleanName, address, ServerData.Type.OTHER);
		ConnectScreen.startConnecting(parent, Minecraft.getInstance(), ServerAddress.parseString(address), data, false, null);
	}

	public static void closeP2pGuest() {
		closeP2pGuestJs();
	}

	private static String cleanWorldTitle(final String raw) {
		String s = raw == null ? "" : raw.trim();
		if (s.endsWith(" (password)")) {
			s = s.substring(0, s.length() - 11).trim();
		}
		if (s.endsWith(LanServers.LOCKED_SUFFIX)) {
			s = s.substring(0, s.length() - LanServers.LOCKED_SUFFIX.length()).trim();
		}
		if (s.endsWith(LanServers.MODDED_SUFFIX)) {
			s = s.substring(0, s.length() - LanServers.MODDED_SUFFIX.length()).trim();
		}
		return s;
	}

	private boolean byCode() {
		return this.address.isEmpty();
	}

	@Override
	protected void init() {
		int left = this.width / 2 - 120;
		int boxW = 240;
		int y = this.height / 2 - 54;
		if (this.byCode()) {
			this.codeEdit = new EditBox(this.font, left, y, boxW - 60, 20, Component.literal("Code"));
			this.codeEdit.setMaxLength(16384);
			this.codeEdit.setHint(Component.literal("Paste join code or invite").withColor(GREY));
			this.codeEdit.setResponder(value -> {
				if (this.p2pWaiting) {
					return;
				}
				String trimmed = value == null ? "" : value.trim();
				if (trimmed.isEmpty()) {
					this.lastAutoInvite = "";
					return;
				}
				if (trimmed.equals(this.lastAutoInvite)) {
					return;
				}
				if (looksLikeP2pOffer(trimmed)) {
					this.lastAutoInvite = trimmed;
					this.startP2pGuestHandshake(trimmed);
				}
			});
			this.addRenderableWidget(this.codeEdit);
			this.pasteCodeButton = this.addRenderableWidget(Button.builder(Component.literal("Paste"), button -> this.pasteAndJoin())
				.bounds(left + boxW - 56, y, 56, 20).build());
			y += 24;
		}
		this.passwordEdit = new EditBox(this.font, left, y, boxW, 20, Component.literal("Password"));
		this.passwordEdit.setMaxLength(64);
		this.passwordEdit.setHint(Component.literal(this.byCode() ? "Password (optional)" : "Password").withColor(GREY));
		this.addRenderableWidget(this.passwordEdit);

		int replyY = this.byCode() ? (this.height / 2 - 30) : (y + 24);
		this.copyAnswerButton = this.addRenderableWidget(Button.builder(Component.literal("Copy Reply Code"), button -> {
			if (!this.p2pAnswer.isEmpty()) {
				this.copyToClipboard(this.p2pAnswer);
				this.answerCopiedAt = System.currentTimeMillis();
			}
		}).bounds(left, replyY, boxW, 20).build());
		this.copyAnswerButton.setVisible(!this.p2pAnswer.isEmpty());

		this.p2pAnswerBox = new EditBox(this.font, left, replyY + 24, boxW, 20, Component.literal("Reply Code"));
		this.p2pAnswerBox.setMaxLength(16384);
		this.p2pAnswerBox.setEditable(false);
		this.p2pAnswerBox.setValue(this.p2pAnswer);
		this.p2pAnswerBox.setVisible(!this.p2pAnswer.isEmpty());
		this.addRenderableWidget(this.p2pAnswerBox);

		int btnY = this.height / 2 + 34;
		this.joinButton = this.addRenderableWidget(Button.builder(Component.translatable("selectServer.select"), button -> this.join())
			.bounds(left, btnY, 118, 20).build());
		this.addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, button -> this.onClose())
			.bounds(left + 122, btnY, 118, 20).build());
		this.syncWidgetVisibility();
	}

	private void syncWidgetVisibility() {
		boolean showReply = !this.p2pAnswer.isEmpty();
		if (this.copyAnswerButton != null) {
			this.copyAnswerButton.setVisible(showReply);
		}
		if (this.p2pAnswerBox != null) {
			this.p2pAnswerBox.setVisible(showReply);
		}
		if (this.passwordEdit != null && this.byCode()) {
			this.passwordEdit.setVisible(!showReply);
		}
		if (this.joinButton != null) {
			this.joinButton.active = !this.p2pWaiting;
		}
		if (this.pasteCodeButton != null) {
			this.pasteCodeButton.active = !this.p2pWaiting;
		}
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

	private void pasteAndJoin() {
		if (this.p2pWaiting) {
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
				this.error = "Clipboard empty — press Ctrl+V in the box";
				if (this.codeEdit != null) {
					this.setFocused(this.codeEdit);
				}
				return;
			}
			this.error = "";
			if (this.codeEdit != null) {
				this.lastAutoInvite = text;
				this.codeEdit.setValue(text);
			}
			if (looksLikeP2pOffer(text)) {
				this.startP2pGuestHandshake(text);
			} else {
				this.join();
			}
		});
	}

	@Override
	protected void setInitialFocus() {
		this.setInitialFocus(this.byCode() ? this.codeEdit : this.passwordEdit);
	}

	private void join() {
		this.error = "";
		String target = this.address;
		if (this.byCode()) {
			String rawCode = this.codeEdit.getValue() == null ? "" : this.codeEdit.getValue().trim();
			if (looksLikeP2pOffer(rawCode)) {
				this.startP2pGuestHandshake(rawCode);
				return;
			}
			int[] decoded = LanServers.decodeCode(rawCode);
			if (decoded == null) {
				this.error = "Invalid code — paste a 6-letter join code or friend's invite";
				return;
			}
			if (decoded[0] > 0) {
				if (decoded[0] > WebRelays.builtins()) {
					this.error = "That world is on a relay you don't have";
					return;
				}
				String relay = RelayStore.builtin(decoded[0]);
				if (!relay.equals(WebRelays.current())) {
					WebRelays.select(relay);
				}
			} else if (WebRelayAuth.relaySocketUrl().isEmpty()) {
				this.error = "No relay configured — paste a friend's invite code or add a relay";
				return;
			}
			target = LanServers.address(decoded[1]);
		}
		if (LanServers.isP2pAddress(target) && !"open".equals(p2pGuestStateJs())) {
			this.error = "Direct link closed — ask the host for a fresh invite";
			return;
		}
		if (LanServers.isP2pAddress(target)) {
			this.p2pConnectedLaunched = true;
		}
		connect(this.lastScreen, this.worldName, target, this.passwordEdit.getValue());
	}

	private static boolean looksLikeP2pOffer(final String raw) {
		if (raw == null) {
			return false;
		}
		if (p2pIsInviteCodeJs(raw)) {
			return true;
		}
		String clean = raw.replaceAll("\\s+", "");
		if (clean.length() < 12) {
			return false;
		}
		String up = clean.substring(0, Math.min(6, clean.length())).toUpperCase(Locale.ROOT);
		return up.startsWith("P2PO") || up.startsWith("P2P1");
	}

	private static String friendlyJoinError(final String raw) {
		if (raw == null || raw.isEmpty()) {
			return "Could not connect — ask the host for a new invite";
		}
		String low = raw.toLowerCase(Locale.ROOT);
		if (low.contains("ice")) {
			return "Could not connect directly (firewall/NAT). Try a Relay LAN code.";
		}
		if (low.contains("prefix") || low.contains("base64") || low.contains("invalid") || low.contains("malformed") || low.contains("range")) {
			return "Invalid invite code — ask the host to copy it again";
		}
		return raw;
	}

	private void startP2pGuestHandshake(final String offerCode) {
		if (!isP2pSupportedJs()) {
			this.error = "Direct connect is unavailable in this browser";
			return;
		}
		this.error = "";
		this.p2pWaiting = true;
		this.p2pConnectedLaunched = false;
		this.p2pAnswer = "";
		this.p2pStatus = "Preparing reply code...";
		this.syncWidgetVisibility();
		guestAcceptOfferJs(offerCode, (answerCode, err) -> {
			if (err != null && !err.isEmpty()) {
				this.p2pWaiting = false;
				this.p2pStatus = "";
				this.error = friendlyJoinError(err);
				this.syncWidgetVisibility();
				return;
			}
			this.p2pAnswer = answerCode == null ? "" : answerCode;
			this.p2pStatus = "Code copied — send to host (joining automatically...)";
			if (this.p2pAnswerBox != null) {
				this.p2pAnswerBox.setValue(this.p2pAnswer);
			}
			if (!this.p2pAnswer.isEmpty()) {
				this.copyToClipboard(this.p2pAnswer);
				this.answerCopiedAt = System.currentTimeMillis();
			}
			this.syncWidgetVisibility();
		});
	}

	@Override
	public boolean keyPressed(final KeyEvent event) {
		if (event.isConfirmation() && !this.p2pWaiting) {
			this.join();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public void onClose() {
		if ((this.p2pWaiting || LanServers.isP2pAddress(this.address)) && !this.p2pConnectedLaunched) {
			closeP2pGuestJs();
		}
		this.minecraft.gui.setScreen(this.lastScreen);
	}

	@Override
	public void extractRenderState(final GuiGraphicsExtractor graphics) {
		if (this.p2pWaiting && !this.p2pConnectedLaunched) {
			String st = p2pGuestStateJs();
			if ("open".equals(st)) {
				this.p2pConnectedLaunched = true;
				this.p2pWaiting = false;
				this.p2pStatus = "Connected! Joining world...";
				connect(this.lastScreen, "Direct LAN World", LanServers.P2P_ADDRESS, this.passwordEdit.getValue());
				return;
			}
			if ("error".equals(st) || "closed".equals(st)) {
				this.p2pWaiting = false;
				String err = p2pGuestErrorJs();
				this.error = friendlyJoinError(err);
				this.p2pStatus = "";
				this.p2pAnswer = "";
				this.syncWidgetVisibility();
			}
		}
		if (this.copyAnswerButton != null && this.copyAnswerButton.isVisible()) {
			this.copyAnswerButton.setMessage(Component.literal(
				System.currentTimeMillis() - this.answerCopiedAt < 1500 ? "Copied!" : "Copy Again"));
		}

		super.extractRenderState(graphics);
		graphics.centeredText(this.font, this.title, this.width / 2, this.height / 2 - 78, -1);
		if (this.byCode() && this.p2pAnswer.isEmpty()) {
			graphics.centeredText(this.font, Component.literal("Paste any join code or direct invite"),
				this.width / 2, this.height / 2 - 66, GREY);
		}
		if (!this.p2pStatus.isEmpty()) {
			graphics.centeredText(this.font, Component.literal(this.fit(this.p2pStatus, this.width - 24)), this.width / 2, this.height / 2 + 18,
				this.p2pConnectedLaunched ? GREEN : GOLD);
		}
		if (!this.error.isEmpty()) {
			graphics.centeredText(this.font, Component.literal(this.fit(this.error, this.width - 24)), this.width / 2, this.height / 2 + 60, RED);
		}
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

	/**
	 * Lightweight pre-connect probe screen that fetches the host's in-band LAN Mod Manifest
	 * ({@code CAP_MOD_QUERY}) over WISP relay or Direct P2P BEFORE opening {@link ConnectScreen}.
	 */
	private static final class ManifestProbeScreen extends Screen {
		private final Screen parent;
		private final String worldName;
		private final String address;
		private final String host;
		private final int port;
		private final String password;
		private final boolean p2p;
		private final ByteArrayOutputStream received = new ByteArrayOutputStream(512);
		private final LanGate.VarIntFrameUnwrapper frameUnwrapper = new LanGate.VarIntFrameUnwrapper(MAX_PROBE_BUFFER_BYTES);
		private boolean finished;
		private int timeoutHandle = -1;
		private int relayStreamId = -1;
		private JSObject p2pHandle;

		ManifestProbeScreen(
				final Screen parent,
				final String worldName,
				final String address,
				final String host,
				final int port,
				final String password,
				final boolean p2p) {
			super(Component.literal("Checking LAN World..."));
			this.parent = parent;
			this.worldName = worldName;
			this.address = address;
			this.host = host;
			this.port = port;
			this.password = password;
			this.p2p = p2p;
		}

		@Override
		protected void init() {
			this.addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> this.cancelProbe())
				.bounds(this.width / 2 - 75, this.height / 2 + 24, 150, 20).build());
			this.startProbe();
		}

		private void startProbe() {
			if (this.finished) {
				return;
			}
			this.timeoutHandle = Window.setTimeout(() -> {
				if (!this.finished) {
					// Legacy host or no manifest reply within timeout: fall back cleanly to vanilla connect.
					this.finishToDirect();
				}
			}, MANIFEST_PROBE_TIMEOUT_MS);

			final byte[] queryPacket = LanGate.encodeModManifestRequest(this.host, this.port, LanGate.hash(this.password));
			if (this.p2p) {
				this.p2pHandle = attachP2pGuestJs((kind, data, reason) -> {
					if (this.finished) {
						return;
					}
					if (kind == 0) {
						if (this.p2pHandle != null) {
							p2pGuestSendJs(this.p2pHandle, Int8Array.copyFromJavaArray(queryPacket));
						}
					} else if (kind == 1 && data != null) {
						this.onProbeBytes(data.copyToJavaArray());
					} else {
						this.finishToDirect();
					}
				});
				if (this.p2pHandle == null) {
					this.finishToDirect();
				}
				return;
			}

			final int streamId = WebRelayRpc.allocateStreamId();
			this.relayStreamId = streamId;
			final WispTransitSession session = new WispTransitSession(
				new WispTransitSession.Socket() {
					@Override
					public void send(final byte[] frame) {
						WebRelayRpc.sendBinary(streamId, frame);
					}

					@Override
					public void close() {
						WebRelayRpc.forgetBinaryStream(streamId);
					}
				},
				new WispTransitSession.Sink() {
					@Override
					public void data(final byte[] mcBytes) {
						ManifestProbeScreen.this.onProbeBytes(mcBytes);
					}

					@Override
					public void closed(final int reason) {
						WebRelayRpc.forgetBinaryStream(streamId);
						if (!ManifestProbeScreen.this.finished) {
							ManifestProbeScreen.this.finishToDirect();
						}
					}
				},
				streamId, this.host, this.port);

			WebRelayRpc.registerBinaryStream(streamId, (kind, data, reason) -> {
				if (this.finished) {
					return;
				}
				switch (kind) {
					case WebRelayRpc.BINARY_OPENED -> {
						session.start();
						session.send(queryPacket);
					}
					case WebRelayRpc.BINARY_FRAME -> {
						if (data != null) {
							session.onFrame(data.copyToJavaArray());
						}
					}
					case WebRelayRpc.BINARY_CLOSED -> {
						if (!this.finished) {
							this.finishToDirect();
						}
					}
					default -> {
					}
				}
			});
		}

		private void onProbeBytes(final byte[] rawChunk) {
			if (this.finished || rawChunk == null || rawChunk.length == 0) {
				return;
			}
			final byte[] chunk;
			try {
				chunk = this.frameUnwrapper.feed(rawChunk);
			} catch (IllegalStateException e) {
				this.finishToDirect();
				return;
			}
			if (chunk.length == 0) {
				return;
			}
			if (this.received.size() + chunk.length > MAX_PROBE_BUFFER_BYTES) {
				this.finishToDirect();
				return;
			}
			this.received.write(chunk, 0, chunk.length);
			byte[] acc = this.received.toByteArray();
			if (!LanGate.isManifestResponsePrefix(acc, 0, acc.length)) {
				// Non-manifest response (e.g., legacy host without mod manifest support).
				this.finishToDirect();
				return;
			}
			int expected = LanGate.expectedManifestResponseBytes(acc);
			if (expected == -2) {
				this.finishToDirect();
				return;
			}
			if (expected < 0 || acc.length < expected) {
				return;
			}
			LanGate.LanModManifest manifest = LanGate.decodeModManifestResponse(acc);
			this.cleanupTransport(false);
			this.finished = true;
			if (manifest == null) {
				connectDirect(this.parent, this.worldName, this.address, this.password);
				return;
			}
			if (manifest.hasError()) {
				String err = manifest.error;
				if ("need_password".equals(err) || "wrong_password".equals(err)) {
					String msg = !manifest.message.isEmpty() ? manifest.message
						: ("need_password".equals(err) ? "This world needs a password" : "Wrong password");
					if (this.p2p && !"open".equals(p2pGuestStateJs())) {
						closeP2pGuestJs();
						this.minecraft.gui.setScreen(new LanJoinScreen(this.parent, "", "", msg + " (ask host for a new invite)"));
						return;
					}
					this.minecraft.gui.setScreen(new LanJoinScreen(this.parent, this.worldName, this.address, msg));
					return;
				}
				connectDirect(this.parent, this.worldName, this.address, this.password);
				return;
			}
			if (!LanModConfirmScreen.needsConfirmation(manifest)) {
				LanServers.endLanModSession(0L);
				if (manifest.modded && !manifest.sha256Prefix.isEmpty()) {
					LanServers.useManifestHash(this.address, manifest.sha256Prefix);
				}
				connectDirect(this.parent, this.worldName, this.address, this.password);
				return;
			}
			String title = this.worldName.isEmpty() ? manifest.worldName : this.worldName;
			this.minecraft.gui.setScreen(new LanModConfirmScreen(this.parent, title, this.address, this.password, manifest));
		}

		private void finishToDirect() {
			if (this.finished) {
				return;
			}
			this.finished = true;
			this.cleanupTransport(false);
			LanGate.LanModManifest vanilla = LanGate.LanModManifest.empty(this.worldName);
			if (LanModConfirmScreen.needsConfirmation(vanilla)) {
				this.minecraft.gui.setScreen(new LanModConfirmScreen(this.parent, this.worldName, this.address, this.password, vanilla));
				return;
			}
			LanServers.endLanModSession(0L);
			connectDirect(this.parent, this.worldName, this.address, this.password);
		}

		private void cancelProbe() {
			if (this.finished) {
				return;
			}
			this.finished = true;
			this.cleanupTransport(true);
			this.minecraft.gui.setScreen(this.parent);
		}

		private void cleanupTransport(final boolean closeP2p) {
			if (this.timeoutHandle >= 0) {
				Window.clearTimeout(this.timeoutHandle);
				this.timeoutHandle = -1;
			}
			if (this.relayStreamId >= 0) {
				WebRelayRpc.forgetBinaryStream(this.relayStreamId);
				this.relayStreamId = -1;
			}
			if (this.p2pHandle != null) {
				p2pGuestDetachJs(this.p2pHandle);
				this.p2pHandle = null;
			}
			if (closeP2p && this.p2p) {
				closeP2pGuestJs();
			}
		}

		@Override
		public void onClose() {
			this.cancelProbe();
		}

		@Override
		public void extractRenderState(final GuiGraphicsExtractor graphics) {
			super.extractRenderState(graphics);
			graphics.centeredText(this.font, Component.literal("Checking LAN world mods..."),
				this.width / 2, this.height / 2 - 12, -1);
			if (!this.worldName.isEmpty()) {
				graphics.centeredText(this.font, Component.literal(this.worldName),
					this.width / 2, this.height / 2 + 2, GREY);
			}
		}
	}

	@JSFunctor
	private interface OfferCallback extends JSObject {
		void done(String answerCode, String error);
	}

	@JSFunctor
	private interface P2pProbeEvents extends JSObject {
		void event(int kind, Int8Array data, String reason);
	}

	@JSFunctor
	private interface ClipboardResult extends JSObject {
		void done(String text, String error);
	}

	@JSBody(script = "return !!(globalThis.__minecraftP2pLan && globalThis.__minecraftP2pLan.isSupported());")
	private static native boolean isP2pSupportedJs();

	@JSBody(params = { "raw" }, script = "return !!(globalThis.__minecraftP2pLan && typeof globalThis.__minecraftP2pLan.isInviteCode === 'function' && globalThis.__minecraftP2pLan.isInviteCode(raw));")
	private static native boolean p2pIsInviteCodeJs(String raw);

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

	@JSBody(params = { "offer", "cb" }, script = ""
		+ "if (!globalThis.__minecraftP2pLan) { cb('', 'P2P runtime unavailable'); return; }"
		+ "globalThis.__minecraftP2pLan.guestAcceptOffer(offer, function(ans, err) { cb(ans || '', err || ''); });")
	private static native void guestAcceptOfferJs(String offer, OfferCallback cb);

	@JSBody(script = "return (globalThis.__minecraftP2pLan && globalThis.__minecraftP2pLan.guestState()) || 'idle';")
	private static native String p2pGuestStateJs();

	@JSBody(script = "return (globalThis.__minecraftP2pLan && globalThis.__minecraftP2pLan.guestError()) || '';")
	private static native String p2pGuestErrorJs();

	@JSBody(script = "if (globalThis.__minecraftP2pLan) { globalThis.__minecraftP2pLan.closeGuest(); }")
	private static native void closeP2pGuestJs();

	@JSBody(params = { "cb" }, script = ""
		+ "if (!globalThis.__minecraftP2pLan) { return null; }"
		+ "return globalThis.__minecraftP2pLan.attachGuestTransport(cb);")
	private static native JSObject attachP2pGuestJs(P2pProbeEvents cb);

	@JSBody(params = { "handle", "bytes" }, script = "if (handle) { handle.send(bytes); }")
	private static native void p2pGuestSendJs(JSObject handle, Int8Array bytes);

	@JSBody(params = { "handle" }, script = "if (handle) { handle.close(); }")
	private static native void p2pGuestDetachJs(JSObject handle);
}
