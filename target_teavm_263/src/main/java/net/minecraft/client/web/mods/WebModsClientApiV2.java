package net.minecraft.client.web.mods;

import com.mojang.brigadier.CommandDispatcher;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.minecraft.client.CameraType;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.client.gui.screens.options.controls.ControlsScreen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.web.WebWorkerServer;
import net.minecraft.commands.SuggestionBox;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ParticleStatus;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.attribute.EnvironmentAttribute;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;
import org.joml.Vector4fc;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

/**
 * Contract v2 bidirectional client write-backs exposed on {@code window.EaglerMods},
 * plus client-side Brigadier command tree synchronization and edge-safe input overrides.
 */
final class WebModsClientApiV2 {

	private static final int MAX_CUSTOM_PAYLOAD_BYTES = DiscardedPayload.WEB_MAX_PAYLOAD_SIZE;

	private static int inputOverrideMask;
	private static int inputOverrideValue;
	private static int prevInputOverrideValue;

	private static int lastClientCommandEpoch = Integer.MIN_VALUE;
	private static ClientPacketListener lastBoundListener;
	private static SuggestionBox lastBoundSuggestionBox;
	private static final Set<String> boundClientCommands = new HashSet<>();

	private WebModsClientApiV2() {
	}

	static void install() {
		jsInstallClientApiV2(
			WebModsClientApiV2::setSelectedHotbarSlot,
			WebModsClientApiV2::handleContainerInput,
			WebModsClientApiV2::getOptionTagged,
			WebModsClientApiV2::setOptionTagged,
			WebModsClientApiV2::saveOptions,
			WebModsClientApiV2::setCameraType,
			WebModsClientApiV2::setSmoothCamera,
			WebModsClientApiV2::closeScreen,
			WebModsClientApiV2::openVanillaScreen,
			WebModsClientApiV2::swingHand,
			WebModsClientApiV2::attackEntity,
			WebModsClientApiV2::interactEntity,
			WebModsClientApiV2::useItem,
			WebModsClientApiV2::dropItem,
			WebModsClientApiV2::setInputOverride,
			WebModsClientApiV2::scheduleRebuildChunk,
			WebModsClientApiV2::registerDynamicTexture,
			WebModsClientApiV2::updateDynamicTexture,
			WebModsClientApiV2::releaseDynamicTexture,
			WebModsClientApiV2::sendCustomPayload,
			WebModsClientApiV2::sendChatComponentJson);
	}

	static boolean hasActiveInputOverride() {
		return inputOverrideMask != 0;
	}

	static void clearInputOverride() {
		if (inputOverrideMask == 0) {
			return;
		}
		int oldMask = inputOverrideMask;
		inputOverrideMask = 0;
		inputOverrideValue = 0;
		prevInputOverrideValue = 0;
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.options != null) {
			releaseMaskedKeys(mc.options, oldMask);
		}
	}

	static void applyInputOverrideTick(final Minecraft mc) {
		if (inputOverrideMask == 0 || mc == null || mc.options == null) {
			return;
		}
		if (mc.level == null || mc.player == null) {
			clearInputOverride();
			return;
		}
		Screen scr = mc.gui != null ? mc.gui.screen() : null;
		if (scr != null && !(scr instanceof ModsScreen.ModConfigHostScreen)) {
			clearInputOverride();
			return;
		}
		Options opt = mc.options;
		int m = inputOverrideMask;
		int v = inputOverrideValue;
		int rising = m & v & ~prevInputOverrideValue;
		if ((m & (1 << 0)) != 0) opt.keyUp.setDown((v & (1 << 0)) != 0);
		if ((m & (1 << 1)) != 0) opt.keyDown.setDown((v & (1 << 1)) != 0);
		if ((m & (1 << 2)) != 0) opt.keyLeft.setDown((v & (1 << 2)) != 0);
		if ((m & (1 << 3)) != 0) opt.keyRight.setDown((v & (1 << 3)) != 0);
		if ((m & (1 << 4)) != 0) opt.keyJump.setDown((v & (1 << 4)) != 0);
		if ((m & (1 << 5)) != 0) opt.keyShift.setDown((v & (1 << 5)) != 0);
		if ((m & (1 << 6)) != 0) opt.keySprint.setDown((v & (1 << 6)) != 0);
		if ((m & (1 << 7)) != 0) {
			boolean down = (v & (1 << 7)) != 0;
			opt.keyAttack.setDown(down);
			if ((rising & (1 << 7)) != 0) {
				KeyMapping.click(opt.keyAttack.getDefaultKey());
			}
		}
		if ((m & (1 << 8)) != 0) {
			boolean down = (v & (1 << 8)) != 0;
			opt.keyUse.setDown(down);
			if ((rising & (1 << 8)) != 0) {
				KeyMapping.click(opt.keyUse.getDefaultKey());
			}
		}
		prevInputOverrideValue = v & m;
	}

	private static void releaseMaskedKeys(final Options opt, final int mask) {
		if ((mask & (1 << 0)) != 0) opt.keyUp.setDown(false);
		if ((mask & (1 << 1)) != 0) opt.keyDown.setDown(false);
		if ((mask & (1 << 2)) != 0) opt.keyLeft.setDown(false);
		if ((mask & (1 << 3)) != 0) opt.keyRight.setDown(false);
		if ((mask & (1 << 4)) != 0) opt.keyJump.setDown(false);
		if ((mask & (1 << 5)) != 0) opt.keyShift.setDown(false);
		if ((mask & (1 << 6)) != 0) opt.keySprint.setDown(false);
		if ((mask & (1 << 7)) != 0) opt.keyAttack.setDown(false);
		if ((mask & (1 << 8)) != 0) opt.keyUse.setDown(false);
	}

	static void onWorldLeave() {
		clearInputOverride();
		lastBoundListener = null;
		lastBoundSuggestionBox = null;
		boundClientCommands.clear();
	}

	static void onModsUnloaded() {
		clearInputOverride();
		WebModsDynamicTextures.releaseAll();
		lastClientCommandEpoch = Integer.MIN_VALUE;
		lastBoundListener = null;
		lastBoundSuggestionBox = null;
		boundClientCommands.clear();
	}

	static void syncClientCommandsIfNeeded(final ClientPacketListener listener, final boolean force) {
		if (listener == null) {
			return;
		}
		SuggestionBox box = listener.commandSuggestions();
		SuggestionContext ctx = listener.getSuggestionsProvider();
		if (box == null || box == SuggestionBox.EMPTY || ctx == null) {
			return;
		}
		int epoch = jsGetClientCommandEpoch();
		if (!force && listener == lastBoundListener && box == lastBoundSuggestionBox && epoch == lastClientCommandEpoch) {
			return;
		}
		if (listener != lastBoundListener || box != lastBoundSuggestionBox || force) {
			boundClientCommands.clear();
		}
		lastBoundListener = listener;
		lastBoundSuggestionBox = box;
		lastClientCommandEpoch = epoch;
		String treeJson = jsGetClientCommandTreeJson();
		if (treeJson == null || treeJson.isEmpty() || "[]".equals(treeJson)) {
			return;
		}
		try {
			CommandDispatcher<SuggestionContext> dispatcher = box.parse("", ctx).parseResults().getContext().getDispatcher();
			if (dispatcher == null) {
				return;
			}
			WebWorkerServer.<SuggestionContext>bindModCommandsToDispatcher(
				dispatcher,
				treeJson,
				"",
				boundClientCommands,
				src -> 4,
				() -> {
					List<String> names = new ArrayList<>();
					for (PlayerInfo pi : listener.getOnlinePlayers()) {
						if (pi != null && pi.getProfile() != null && pi.getProfile().name() != null) {
							names.add(pi.getProfile().name());
						}
					}
					return names;
				},
				(rawCmd, src) -> {
					String out = WebMods.dispatchClientBrigadierCommand(rawCmd);
					return out == null ? 1 : 0;
				});
		} catch (Throwable t) {
			System.err.println("[webmods] client command tree bind failed: " + t.getMessage());
		}
	}

	private static boolean setSelectedHotbarSlot(final int slot) {
		if (slot < 0 || slot > 8) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null || mc.player.getInventory() == null) {
			return false;
		}
		mc.player.getInventory().setSelectedSlot(slot);
		return true;
	}

	private static boolean handleContainerInput(final int containerId, final int slot, final int button, final int clickTypeOrd) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gameMode == null || mc.player == null) {
			return false;
		}
		ContainerInput[] vals = ContainerInput.values();
		if (clickTypeOrd < 0 || clickTypeOrd >= vals.length) {
			return false;
		}
		try {
			mc.gameMode.handleContainerInput(containerId, slot, button, vals[clickTypeOrd], mc.player);
			return true;
		} catch (Throwable t) {
			System.err.println("[webmods] handleContainerInput failed: " + t.getMessage());
			return false;
		}
	}

	private static String getOptionTagged(final String key) {
		if (key == null || key.isEmpty()) {
			return null;
		}
		if (key.startsWith("envattr:")) {
			// Passed on as a string: the page strips one tag, and the value's own tag says how to read it.
			String value = envAttrTagged(key.substring(8));
			return value == null ? null : "s:" + value;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.options == null) {
			return null;
		}
		Options o = mc.options;
		return switch (key) {
			case "fov" -> "i:" + o.fov().get();
			case "gamma" -> "d:" + o.gamma().get();
			case "renderDistance" -> "i:" + o.renderDistance().get();
			case "simulationDistance" -> "i:" + o.simulationDistance().get();
			case "guiScale" -> "i:" + o.guiScale().get();
			case "framerateLimit" -> "i:" + o.framerateLimit().get();
			case "sensitivity" -> "d:" + o.sensitivity().get();
			case "bobView" -> boolTag(o.bobView().get());
			case "entityDistanceScaling" -> "d:" + o.entityDistanceScaling().get();
			case "biomeBlendRadius" -> "i:" + o.biomeBlendRadius().get();
			case "mouseWheelSensitivity" -> "d:" + o.mouseWheelSensitivity().get();
			case "fovEffectScale" -> "d:" + o.fovEffectScale().get();
			case "screenEffectScale" -> "d:" + o.screenEffectScale().get();
			case "darknessEffectScale" -> "d:" + o.darknessEffectScale().get();
			case "damageTiltStrength" -> "d:" + o.damageTiltStrength().get();
			case "entityShadows" -> boolTag(o.entityShadows().get());
			case "forceUnicodeFont" -> boolTag(o.forceUnicodeFont().get());
			case "chatColors" -> boolTag(o.chatColors().get());
			case "chatLinks" -> boolTag(o.chatLinks().get());
			case "fullscreen" -> boolTag(o.fullscreen().get());
			case "toggleCrouch" -> boolTag(o.toggleCrouch().get());
			case "toggleSprint" -> boolTag(o.toggleSprint().get());
			case "invertMouseX" -> boolTag(o.invertMouseX().get());
			case "invertMouseY" -> boolTag(o.invertMouseY().get());
			case "operatorItemsTab" -> boolTag(o.operatorItemsTab().get());
			case "showSubtitles" -> boolTag(o.showSubtitles().get());
			case "autoJump" -> boolTag(o.autoJump().get());
			case "discreteMouseScroll" -> boolTag(o.discreteMouseScroll().get());
			case "particles" -> "s:" + o.particles().get().name();
			case "hideGui" -> boolTag(mc.gui != null && mc.gui.hud != null && mc.gui.hud.isHidden());
			case "reducedDebugInfo" -> boolTag(o.reducedDebugInfo().get());
			case "smoothCamera" -> boolTag(o.smoothCamera);
			case "cameraType" -> "i:" + o.getCameraType().ordinal();
			// the game's clipboard (what the player pasted in or the game copied), for translated mods' KeyboardHandler
			case "clipboard" -> mc.keyboardHandler == null ? null : "s:" + mc.keyboardHandler.getClipboard();
			default -> null;
		};
	}

	private static boolean setOptionTagged(final String key, final String tagged) {
		if (key == null || key.isEmpty() || tagged == null || tagged.length() < 2 || tagged.charAt(1) != ':') {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.options == null) {
			return false;
		}
		Options o = mc.options;
		String raw = tagged.substring(2);
		try {
			switch (key) {
				case "fov" -> o.fov().set(clampInt(parseInt(raw), 30, 110));
				case "gamma" -> o.gamma().set(clampDouble(parseDouble(raw), 0.0, 16.0));
				case "renderDistance" -> o.renderDistance().set(clampInt(parseInt(raw), 2, 32));
				case "simulationDistance" -> o.simulationDistance().set(clampInt(parseInt(raw), 5, 32));
				case "guiScale" -> o.guiScale().set(clampInt(parseInt(raw), 0, 8));
				case "framerateLimit" -> o.framerateLimit().set(clampInt(parseInt(raw), 10, 260));
				case "sensitivity" -> o.sensitivity().set(clampDouble(parseDouble(raw), 0.0, 1.0));
				case "bobView" -> o.bobView().set(parseBool(raw));
				case "entityDistanceScaling" -> o.entityDistanceScaling().set(clampDouble(parseDouble(raw), 0.5, 5.0));
				case "biomeBlendRadius" -> o.biomeBlendRadius().set(clampInt(parseInt(raw), 0, 7));
				case "mouseWheelSensitivity" -> o.mouseWheelSensitivity().set(clampDouble(parseDouble(raw), 0.01, 10.0));
				case "fovEffectScale" -> o.fovEffectScale().set(clampDouble(parseDouble(raw), 0.0, 1.0));
				case "screenEffectScale" -> o.screenEffectScale().set(clampDouble(parseDouble(raw), 0.0, 1.0));
				case "darknessEffectScale" -> o.darknessEffectScale().set(clampDouble(parseDouble(raw), 0.0, 1.0));
				case "damageTiltStrength" -> o.damageTiltStrength().set(clampDouble(parseDouble(raw), 0.0, 1.0));
				case "entityShadows" -> o.entityShadows().set(parseBool(raw));
				case "forceUnicodeFont" -> o.forceUnicodeFont().set(parseBool(raw));
				case "chatColors" -> o.chatColors().set(parseBool(raw));
				case "chatLinks" -> o.chatLinks().set(parseBool(raw));
				case "fullscreen" -> o.fullscreen().set(parseBool(raw));
				case "toggleCrouch" -> o.toggleCrouch().set(parseBool(raw));
				case "toggleSprint" -> o.toggleSprint().set(parseBool(raw));
				case "invertMouseX" -> o.invertMouseX().set(parseBool(raw));
				case "invertMouseY" -> o.invertMouseY().set(parseBool(raw));
				case "operatorItemsTab" -> o.operatorItemsTab().set(parseBool(raw));
				case "showSubtitles" -> o.showSubtitles().set(parseBool(raw));
				case "autoJump" -> o.autoJump().set(parseBool(raw));
				case "discreteMouseScroll" -> o.discreteMouseScroll().set(parseBool(raw));
				case "particles" -> {
					ParticleStatus ps = parseParticleStatus(raw);
					if (ps == null) return false;
					o.particles().set(ps);
				}
				case "hideGui" -> {
					if (mc.gui == null || mc.gui.hud == null) return false;
					boolean want = parseBool(raw);
					if (mc.gui.hud.isHidden() != want) {
						mc.gui.hud.toggle();
					}
				}
				case "reducedDebugInfo" -> o.reducedDebugInfo().set(parseBool(raw));
				case "smoothCamera" -> o.smoothCamera = parseBool(raw);
				case "cameraType" -> setCameraType(parseInt(raw));
				case "clipboard" -> {
					if (tagged.charAt(0) != 's' || mc.keyboardHandler == null) return false;
					mc.keyboardHandler.setClipboard(raw);
				}
				default -> {
					return false;
				}
			}
			return true;
		} catch (Throwable t) {
			return false;
		}
	}

	private static void saveOptions() {
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.options != null) {
			try {
				mc.options.save();
			} catch (Throwable t) {
				System.err.println("[webmods] saveOptions failed: " + t.getMessage());
			}
		}
	}

	private static void setCameraType(final int ord) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.options == null) {
			return;
		}
		CameraType[] vals = CameraType.values();
		if (ord >= 0 && ord < vals.length) {
			mc.options.setCameraType(vals[ord]);
		}
	}

	private static void setSmoothCamera(final boolean enabled) {
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.options != null) {
			mc.options.smoothCamera = enabled;
		}
	}

	private static void closeScreen() {
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.gui != null) {
			mc.gui.setScreen(null);
		}
	}

	private static boolean openVanillaScreen(final String name, final String arg) {
		if (name == null || name.isEmpty()) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gui == null) {
			return false;
		}
		Screen parent = mc.gui.screen();
		String key = name.trim().toLowerCase(Locale.ROOT);
		Screen target = switch (key) {
			case "title" -> new TitleScreen();
			case "pause" -> mc.level != null ? new PauseScreen(true) : null;
			case "options" -> new OptionsScreen(parent, mc.options);
			case "video" -> new VideoSettingsScreen(parent, mc, mc.options);
			case "controls" -> new ControlsScreen(parent, mc.options);
			case "chat" -> mc.level != null ? new ChatScreen(arg != null ? arg : "", false) : null;
			case "inventory" -> mc.player != null ? new InventoryScreen(mc.player) : null;
			case "mods" -> new ModsScreen(parent, mc.options);
			default -> null;
		};
		if (target == null) {
			return false;
		}
		mc.gui.setScreen(target);
		return true;
	}

	private static void swingHand(final int handOrd) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null) {
			return;
		}
		InteractionHand hand = handOrd == 1 ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
		mc.player.swing(hand, SwingAnimation.DEFAULT, true);
	}

	private static boolean attackEntity(final int entityId) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null || mc.player == null || mc.gameMode == null) {
			return false;
		}
		Entity e = mc.level.getEntity(entityId);
		if (e == null || e == mc.player) {
			return false;
		}
		mc.gameMode.attack(mc.player, e);
		mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		return true;
	}

	private static boolean interactEntity(final int entityId, final int handOrd) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null || mc.player == null || mc.gameMode == null) {
			return false;
		}
		Entity e = mc.level.getEntity(entityId);
		if (e == null || e == mc.player) {
			return false;
		}
		InteractionHand hand = handOrd == 1 ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
		EntityHitResult hit = new EntityHitResult(e, e.position());
		return mc.gameMode.interact(mc.player, e, hit, hand).consumesAction();
	}

	private static boolean useItem(final int handOrd) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null || mc.gameMode == null) {
			return false;
		}
		InteractionHand hand = handOrd == 1 ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
		return mc.gameMode.useItem(mc.player, hand).consumesAction();
	}

	private static boolean dropItem(final boolean entireStack) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null || mc.getConnection() == null) {
			return false;
		}
		if (!mc.player.canDropItems()) {
			return false;
		}
		ServerboundPlayerActionPacket.Action act = entireStack
			? ServerboundPlayerActionPacket.Action.DROP_ALL_ITEMS
			: ServerboundPlayerActionPacket.Action.DROP_ITEM;
		mc.getConnection().send(new ServerboundPlayerActionPacket(act, BlockPos.ZERO, Direction.DOWN));
		mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		return true;
	}

	private static void setInputOverride(final int maskBits, final int valueBits) {
		int cleanMask = maskBits & 0x1FF;
		int cleared = inputOverrideMask & ~cleanMask;
		if (cleared != 0) {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.options != null) {
				releaseMaskedKeys(mc.options, cleared);
			}
		}
		inputOverrideMask = cleanMask;
		inputOverrideValue = valueBits & cleanMask;
		prevInputOverrideValue &= cleanMask;
		if (cleanMask != 0) {
			WebMods.ensureClientTickHookActive();
		}
	}

	private static void scheduleRebuildChunk(final int cx, final int cy, final int cz, final boolean important) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return;
		}
		if (cy == -9999) {
			int minY = mc.level.getMinSectionY();
			int maxY = mc.level.getMaxSectionY();
			for (int sy = minY; sy <= maxY; sy++) {
				mc.level.setSectionDirtyWithNeighbors(cx, sy, cz);
			}
		} else {
			mc.level.setSectionDirtyWithNeighbors(cx, cy, cz);
		}
	}

	private static int registerDynamicTexture(final String texId, final int w, final int h,
			final Int8Array rgba, final boolean linear) {
		return WebModsDynamicTextures.registerJs(texId, w, h, rgba, linear);
	}

	private static boolean updateDynamicTexture(final int handle, final int x, final int y,
			final int w, final int h, final Int8Array rgba) {
		if (rgba == null) {
			return false;
		}
		return WebModsDynamicTextures.updateJs(handle, x, y, w, h, rgba);
	}

	private static void releaseDynamicTexture(final int handle) {
		WebModsDynamicTextures.release(handle);
	}

	private static boolean sendCustomPayload(final String channelId, final Int8Array data) {
		if (channelId == null || channelId.isEmpty()) {
			return false;
		}
		Identifier loc = Identifier.tryParse(channelId);
		if (loc == null) {
			return false;
		}
		// Never forge vanilla reserved payloads (e.g. minecraft:brand) through DiscardedPayload.
		if ("minecraft".equals(loc.getNamespace()) && "brand".equals(loc.getPath())) {
			return false;
		}
		byte[] bytes = data != null ? data.copyToJavaArray() : DiscardedPayload.EMPTY;
		if (bytes.length > MAX_CUSTOM_PAYLOAD_BYTES) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.getConnection() == null) {
			return false;
		}
		try {
			mc.getConnection().send(new ServerboundCustomPayloadPacket(new DiscardedPayload(loc, bytes)));
			return true;
		} catch (Throwable t) {
			System.err.println("[webmods] sendCustomPayload failed for " + channelId + ": " + t.getMessage());
			return false;
		}
	}

	private static void sendChatComponentJson(final String json, final boolean overlay) {
		if (json == null || json.isEmpty()) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gui == null) {
			return;
		}
		RegistryAccess access = mc.level != null ? mc.level.registryAccess() : null;
		Component comp = WebModsDynamicTextures.decodeComponentJsonOrNull(json, access);
		if (comp == null) {
			comp = Component.literal(json);
		}
		if (overlay) {
			if (mc.gui.hud != null) {
				mc.gui.hud.setOverlayMessage(comp, false);
			}
		} else if (mc.gui.chatListener() != null) {
			mc.gui.chatListener().handleSystemMessage(comp, false);
		}
	}

	private static String boolTag(final boolean b) {
		return b ? "b:1" : "b:0";
	}

	// "envattr:<id>" or "envattr:<id>@x,y,z": the client level's live environment attribute value (its
	// timelines, dimension and biome layers), tagged f:<float bits>, b:0|1, v3:/v4:<float bits,...> or
	// e:<enum constant name>; null for other value types and when no level is loaded.
	private static String envAttrTagged(final String spec) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		int at = spec.indexOf('@');
		Identifier id = Identifier.tryParse(at < 0 ? spec : spec.substring(0, at));
		if (id == null) {
			return null;
		}
		EnvironmentAttribute<?> attr = BuiltInRegistries.ENVIRONMENT_ATTRIBUTE.getValue(id);
		if (attr == null) {
			return null;
		}
		Object value;
		if (at < 0) {
			value = mc.level.environmentAttributes().getDimensionValue(attr);
		} else {
			String[] p = spec.substring(at + 1).split(",");
			if (p.length != 3) {
				return null;
			}
			try {
				value = mc.level.environmentAttributes().getValue(attr,
					new Vec3(Double.parseDouble(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2])));
			} catch (NumberFormatException e) {
				return null;
			}
		}
		if (value instanceof Float f) {
			return "f:" + Float.floatToRawIntBits(f);
		}
		if (value instanceof Boolean b) {
			return boolTag(b);
		}
		if (value instanceof Vector4fc v) {
			return "v4:" + Float.floatToRawIntBits(v.x()) + "," + Float.floatToRawIntBits(v.y()) + ","
				+ Float.floatToRawIntBits(v.z()) + "," + Float.floatToRawIntBits(v.w());
		}
		if (value instanceof Vector3fc v) {
			return "v3:" + Float.floatToRawIntBits(v.x()) + "," + Float.floatToRawIntBits(v.y()) + ","
				+ Float.floatToRawIntBits(v.z());
		}
		if (value instanceof Enum<?> e) {
			return "e:" + e.name();
		}
		return null;
	}

	private static boolean parseBool(final String s) {
		return "1".equals(s) || "true".equalsIgnoreCase(s);
	}

	private static int parseInt(final String s) {
		return (int) Math.round(Double.parseDouble(s));
	}

	private static double parseDouble(final String s) {
		double d = Double.parseDouble(s);
		if (!Double.isFinite(d)) {
			throw new IllegalArgumentException("non-finite double");
		}
		return d;
	}

	private static int clampInt(final int v, final int lo, final int hi) {
		return v < lo ? lo : (v > hi ? hi : v);
	}

	private static double clampDouble(final double v, final double lo, final double hi) {
		return v < lo ? lo : (v > hi ? hi : v);
	}

	private static ParticleStatus parseParticleStatus(final String raw) {
		if ("0".equals(raw) || "ALL".equalsIgnoreCase(raw)) return ParticleStatus.ALL;
		if ("1".equals(raw) || "DECREASED".equalsIgnoreCase(raw)) return ParticleStatus.DECREASED;
		if ("2".equals(raw) || "MINIMAL".equalsIgnoreCase(raw)) return ParticleStatus.MINIMAL;
		return null;
	}

	@JSFunctor
	private interface IntToBoolFn extends JSObject {
		boolean call(int a);
	}

	@JSFunctor
	private interface Int4ToBoolFn extends JSObject {
		boolean call(int a, int b, int c, int d);
	}

	@JSFunctor
	private interface StrToStrFn extends JSObject {
		String call(String a);
	}

	@JSFunctor
	private interface Str2ToBoolFn extends JSObject {
		boolean call(String a, String b);
	}

	@JSFunctor
	private interface VoidFn extends JSObject {
		void call();
	}

	@JSFunctor
	private interface IntToVoidFn extends JSObject {
		void call(int a);
	}

	@JSFunctor
	private interface BoolToVoidFn extends JSObject {
		void call(boolean a);
	}

	@JSFunctor
	private interface BoolToBoolFn extends JSObject {
		boolean call(boolean a);
	}

	@JSFunctor
	private interface Int2ToBoolFn extends JSObject {
		boolean call(int a, int b);
	}

	@JSFunctor
	private interface Int2ToVoidFn extends JSObject {
		void call(int a, int b);
	}

	@JSFunctor
	private interface ChunkRebuildFn extends JSObject {
		void call(int cx, int cy, int cz, boolean important);
	}

	@JSFunctor
	private interface RegDynTexFn extends JSObject {
		int call(String texId, int w, int h, Int8Array rgba, boolean linear);
	}

	@JSFunctor
	private interface UpdDynTexFn extends JSObject {
		boolean call(int handle, int x, int y, int w, int h, Int8Array rgba);
	}

	@JSFunctor
	private interface SendPayloadFn extends JSObject {
		boolean call(String channelId, Int8Array data);
	}

	@JSFunctor
	private interface SendChatJsonFn extends JSObject {
		void call(String json, boolean overlay);
	}

	@JSBody(
		params = {
			"fnSetHotbar", "fnContainerInput", "fnGetOpt", "fnSetOpt", "fnSaveOpts",
			"fnSetCamType", "fnSetSmoothCam", "fnCloseScreen", "fnOpenVanillaScreen",
			"fnSwingHand", "fnAttackEntity", "fnInteractEntity", "fnUseItem", "fnDropItem",
			"fnSetInputOverride", "fnRebuildChunk", "fnRegDynTex", "fnUpdDynTex",
			"fnRelDynTex", "fnSendPayload", "fnSendChatJson"
		},
		script = ""
		+ "var api = window.EaglerMods;"
		+ "if (!api) { return; }"
		+ "function toInt8View(u) {"
		+ "  if (!u) { return null; }"
		+ "  if (u instanceof Int8Array) { return u; }"
		+ "  if (u.buffer && typeof u.byteLength === 'number') {"
		+ "    return new Int8Array(u.buffer, u.byteOffset | 0, u.byteLength | 0);"
		+ "  }"
		+ "  if (u instanceof ArrayBuffer) { return new Int8Array(u); }"
		+ "  return null;"
		+ "}"
		+ "api.setSelectedHotbarSlot = function(slot) {"
		+ "  return !!fnSetHotbar(slot | 0);"
		+ "};"
		+ "api.handleContainerInput = function(cid, slot, btn, clickTypeOrd) {"
		+ "  return !!fnContainerInput(cid | 0, slot | 0, btn | 0, clickTypeOrd | 0);"
		+ "};"
		+ "api.getOption = function(key) {"
		+ "  var t = fnGetOpt(key == null ? '' : String(key));"
		+ "  if (t == null || t.length < 2 || t.charAt(1) !== ':') { return null; }"
		+ "  var kind = t.charAt(0);"
		+ "  var raw = t.substring(2);"
		+ "  if (kind === 'b') { return raw === '1'; }"
		+ "  if (kind === 'i') { return parseInt(raw, 10); }"
		+ "  if (kind === 'd') { return parseFloat(raw); }"
		+ "  return raw;"
		+ "};"
		+ "api.setOption = function(key, val) {"
		+ "  var tagged;"
		+ "  if (typeof val === 'boolean') { tagged = val ? 'b:1' : 'b:0'; }"
		+ "  else if (typeof val === 'number') { if (!isFinite(val)) { return false; } tagged = 'd:' + String(val); }"
		+ "  else if (typeof val === 'string') { tagged = 's:' + val; }"
		+ "  else { return false; }"
		+ "  return !!fnSetOpt(key == null ? '' : String(key), tagged);"
		+ "};"
		+ "api.saveOptions = function() { fnSaveOpts(); };"
		+ "api.setCameraType = function(ord) { fnSetCamType(ord | 0); };"
		+ "api.setSmoothCamera = function(en) { fnSetSmoothCam(!!en); };"
		+ "api.closeScreen = function() { fnCloseScreen(); };"
		+ "api.openVanillaScreen = function(name, arg) {"
		+ "  return !!fnOpenVanillaScreen(name == null ? '' : String(name), arg == null ? '' : String(arg));"
		+ "};"
		+ "api.swingHand = function(handOrd) { fnSwingHand(handOrd | 0); };"
		+ "api.attackEntity = function(eid) { return !!fnAttackEntity(eid | 0); };"
		+ "api.interactEntity = function(eid, handOrd) { return !!fnInteractEntity(eid | 0, handOrd | 0); };"
		+ "api.useItem = function(handOrd) { return !!fnUseItem(handOrd | 0); };"
		+ "api.dropItem = function(all) { return !!fnDropItem(!!all); };"
		+ "api.setInputOverride = function(mask, val) { fnSetInputOverride(mask | 0, val | 0); };"
		+ "api.scheduleRebuildChunk = function(cx, cy, cz, imp) { fnRebuildChunk(cx | 0, cy | 0, cz | 0, !!imp); };"
		+ "api.registerDynamicTexture = function(texId, w, h, rgba, lin) {"
		+ "  return fnRegDynTex(texId == null ? '' : String(texId), w | 0, h | 0, toInt8View(rgba), !!lin) | 0;"
		+ "};"
		+ "api.updateDynamicTexture = function(h, x, y, w, ht, rgba) {"
		+ "  var v = toInt8View(rgba);"
		+ "  if (!v) { return false; }"
		+ "  return !!fnUpdDynTex(h | 0, x | 0, y | 0, w | 0, ht | 0, v);"
		+ "};"
		+ "api.releaseDynamicTexture = function(h) { fnRelDynTex(h | 0); };"
		+ "api.sendCustomPayload = function(ch, data) {"
		+ "  return !!fnSendPayload(ch == null ? '' : String(ch), toInt8View(data));"
		+ "};"
		+ "api.sendChatComponentJson = function(json, overlay) {"
		+ "  fnSendChatJson(json == null ? '' : String(json), !!overlay);"
		+ "};")
	private static native void jsInstallClientApiV2(
		IntToBoolFn fnSetHotbar, Int4ToBoolFn fnContainerInput,
		StrToStrFn fnGetOpt, Str2ToBoolFn fnSetOpt, VoidFn fnSaveOpts,
		IntToVoidFn fnSetCamType, BoolToVoidFn fnSetSmoothCam,
		VoidFn fnCloseScreen, Str2ToBoolFn fnOpenVanillaScreen,
		IntToVoidFn fnSwingHand, IntToBoolFn fnAttackEntity, Int2ToBoolFn fnInteractEntity,
		IntToBoolFn fnUseItem, BoolToBoolFn fnDropItem,
		Int2ToVoidFn fnSetInputOverride, ChunkRebuildFn fnRebuildChunk,
		RegDynTexFn fnRegDynTex, UpdDynTexFn fnUpdDynTex, IntToVoidFn fnRelDynTex,
		SendPayloadFn fnSendPayload, SendChatJsonFn fnSendChatJson);

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.getClientCommandEpoch === 'function') { return b.getClientCommandEpoch() | 0; }"
		+ "return 0;")
	private static native int jsGetClientCommandEpoch();

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.getRegisteredClientCommandTreeJson === 'function') {"
		+ "  try { var s = b.getRegisteredClientCommandTreeJson(); return typeof s === 'string' ? s : ''; }"
		+ "  catch (e) { console.warn('[webmods] getRegisteredClientCommandTreeJson failed:', e); }"
		+ "}"
		+ "return '';")
	private static native String jsGetClientCommandTreeJson();
}
