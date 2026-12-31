// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.mojang.blaze3d.platform.NativeImage;
import java.util.Base64;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.SkinTextureDownloader;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.core.ClientAsset;
import net.minecraft.core.UUIDUtil;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.PlayerModelType;
import net.minecraft.world.entity.player.PlayerSkin;
import org.jspecify.annotations.Nullable;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;

public final class WebProfile {
	public static final int MAX_NAME = 16;

	private static final String KEY_NAME = "minecraft_web:username";
	private static final String KEY_SKIN = "minecraft_web:skin";
	private static final String KEY_SLIM = "minecraft_web:skin.slim";
	private static final String KEY_PNG = "minecraft_web:skin.png";
	private static final String KEY_MODE = "minecraft_web:playMode";

	private static final int DEFAULT_SKIN = 6;

	private record ConsoleSkinEntry(String id, String displayName, boolean defaultSlim) {}

	private static final ConsoleSkinEntry[] CONSOLE_SKINS = {
		new ConsoleSkinEntry("tennis_steve", "Tennis Steve", false),
		new ConsoleSkinEntry("tuxedo_steve", "Tuxedo Steve", false),
		new ConsoleSkinEntry("athlete_steve", "Athlete Steve", false),
		new ConsoleSkinEntry("scottish_steve", "Scottish Steve", false),
		new ConsoleSkinEntry("prisoner_steve", "Prisoner Steve", false),
		new ConsoleSkinEntry("cyclist_steve", "Cyclist Steve", false),
		new ConsoleSkinEntry("boxer_steve", "Boxer Steve", false),
		new ConsoleSkinEntry("developer_steve", "Developer Steve", false),
		new ConsoleSkinEntry("tennis_alex", "Tennis Alex", true),
		new ConsoleSkinEntry("tuxedo_alex", "Tuxedo Alex", true),
		new ConsoleSkinEntry("athlete_alex", "Athlete Alex", true),
		new ConsoleSkinEntry("swedish_alex", "Swedish Alex", true),
		new ConsoleSkinEntry("prisoner_alex", "Prisoner Alex", true),
		new ConsoleSkinEntry("cyclist_alex", "Cyclist Alex", true),
		new ConsoleSkinEntry("boxer_alex", "Boxer Alex", true),
		new ConsoleSkinEntry("developer_alex", "Developer Alex", true)
	};

	private static final PlayerSkin[] CONSOLE_WIDE = buildConsoleSkins(PlayerModelType.WIDE);
	private static final PlayerSkin[] CONSOLE_SLIM = buildConsoleSkins(PlayerModelType.SLIM);

	private static PlayerSkin[] buildConsoleSkins(final PlayerModelType model) {
		PlayerSkin[] out = new PlayerSkin[CONSOLE_SKINS.length];
		for (int i = 0; i < CONSOLE_SKINS.length; i++) {
			Identifier tex = Identifier.withDefaultNamespace("entity/player/console/" + CONSOLE_SKINS[i].id());
			out[i] = new PlayerSkin(new ClientAsset.ResourceTexture(tex), null, null, model, true);
		}
		return out;
	}

	private static String username = "Player";
	private static int skinIndex = DEFAULT_SKIN;
	private static boolean slim;
	private static boolean microsoftMode;
	private static boolean modeChosen;
	@Nullable
	private static String customPng;
	@Nullable
	private static Runnable customSkinListener;
	@Nullable
	private static PlayerSkin customSkin;
	@Nullable
	private static String customSkinPng;
	private static boolean customSkinSlim;
	private static boolean customSkinTexLoaded;
	private static final Identifier CUSTOM_SKIN_ID = Identifier.fromNamespaceAndPath("minecraft_web", "skins/custom");

	private WebProfile() {
	}

	public static void load() {
		WebAccountVault.init();
		String stored = get(KEY_NAME, "");
		username = stored.isEmpty() ? "Player" + (1000 + (int)(Math.random() * 9000)) : sanitize(stored);
		skinIndex = parseIndex(get(KEY_SKIN, ""), DEFAULT_SKIN);
		slim = "1".equals(get(KEY_SLIM, "0"));
		String png = get(KEY_PNG, "");
		customPng = png.isEmpty() ? null : png;
		if (stored.isEmpty()) {
			set(KEY_NAME, username);
		}
		String mode = get(KEY_MODE, "");
		modeChosen = !mode.isEmpty();
		microsoftMode = "1".equals(mode) || (mode.isEmpty() && (WebAccountVault.hasSession() || WebRelayAuth.hasStoredAccount()));
		WebAccountVault.restore(WebProfile::syncActiveSession);
		System.out.println("[26.3-web] profile: username=" + username
			+ ", skin=" + (customPng != null ? "custom" : skinDisplayName(skinIndex))
			+ ", model=" + (slim ? "slim" : "wide")
			+ ", mode=" + (microsoftMode ? "microsoft" : "offline")
			+ ", vault=" + (WebAccountVault.isProtected() ? "protected" : "fallback"));
	}

	public static boolean microsoftMode() {
		return microsoftMode;
	}

	public static boolean isSessionProtected() {
		return microsoftMode
			&& (WebAccountVault.hasSession() || WebRelayAuth.state() == WebRelayAuth.LINKED)
			&& WebAccountVault.isProtected();
	}

	public static void setMicrosoftMode(final boolean microsoft) {
		modeChosen = true;
		microsoftMode = microsoft;
		set(KEY_MODE, microsoft ? "1" : "0");
		syncActiveSession();
	}

	// A restore may complete before construction, or after a tab selection.
	static void syncActiveSession() {
		if (!modeChosen && WebAccountVault.hasSession()) {
			microsoftMode = true;
		}
		applySession(activeName());
	}

	static String activeName() {
		if (microsoftMode) {
			String name = WebAccountVault.hasSession() ? WebAccountVault.linkedName() : "";
			if (name.isEmpty() && WebRelayAuth.state() == WebRelayAuth.LINKED) name = WebRelayAuth.linkedName();
			if (!name.isEmpty()) return name;
		}
		return username;
	}

	static User activeUser(String name) {
		String sentinel = microsoftMode && (WebAccountVault.hasSession() || WebRelayAuth.state() == WebRelayAuth.LINKED)
			? WebAccountVault.sessionSentinel() : "";
		return new User(name, uuid(), sentinel, java.util.Optional.empty(), java.util.Optional.empty());
	}

	public static void install() {
		TitleScreen.profileScreen = ProfileScreen::new;
		RelaysScreen.install();
		WebLanDiscovery.install();
		installSkinInput(WebProfile::acceptUpload);
	}

	public static String username() {
		return username;
	}

	public static UUID uuid() {
		if (microsoftMode) {
			UUID vaulted = WebAccountVault.linkedUuid();
			if (vaulted != null) {
				return vaulted;
			}
			UUID linked = WebRelayAuth.linkedUuid();
			if (linked != null) {
				return linked;
			}
		}
		return UUIDUtil.createOfflinePlayerUUID(username);
	}

	public static int skinIndex() {
		return skinIndex;
	}

	public static boolean slim() {
		return slim;
	}

	public static boolean hasCustomSkin() {
		return customPng != null;
	}

	static @Nullable String customSkinPng() {
		return customPng;
	}

	static void restoreCustomSkin(@Nullable final String dataUrl) {
		if (dataUrl == null || dataUrl.isEmpty()) {
			clearCustomSkin();
			return;
		}
		customPng = dataUrl;
		set(KEY_PNG, dataUrl);
		customSkinPng = null;
		customSkin = null;
		applySkin();
	}

	public static int defaultSkinCount() {
		return DefaultPlayerSkin.CHARACTERS.length;
	}

	public static int consoleSkinCount() {
		return CONSOLE_SKINS.length;
	}

	public static int skinCount() {
		return DefaultPlayerSkin.CHARACTERS.length + CONSOLE_SKINS.length;
	}

	public static boolean isConsoleSkin(final int index) {
		return index >= DefaultPlayerSkin.CHARACTERS.length && index < skinCount();
	}

	public static boolean consoleDefaultSlim(final int index) {
		int consoleIdx = index - DefaultPlayerSkin.CHARACTERS.length;
		return consoleIdx >= 0 && consoleIdx < CONSOLE_SKINS.length && CONSOLE_SKINS[consoleIdx].defaultSlim();
	}

	public static String skinDisplayName(final int index) {
		int i = Math.floorMod(index, skinCount());
		if (i < DefaultPlayerSkin.CHARACTERS.length) {
			String raw = DefaultPlayerSkin.CHARACTERS[i];
			return raw.isEmpty() ? raw : Character.toUpperCase(raw.charAt(0)) + raw.substring(1);
		}
		return CONSOLE_SKINS[i - DefaultPlayerSkin.CHARACTERS.length].displayName();
	}

	public static PlayerSkin skinFor(final int index, final boolean slimArms) {
		int i = Math.floorMod(index, skinCount());
		if (i < DefaultPlayerSkin.CHARACTERS.length) {
			return DefaultPlayerSkin.builtin((slimArms ? 0 : DefaultPlayerSkin.CHARACTERS.length) + i);
		}
		int consoleIdx = i - DefaultPlayerSkin.CHARACTERS.length;
		return slimArms ? CONSOLE_SLIM[consoleIdx] : CONSOLE_WIDE[consoleIdx];
	}

	public static PlayerSkin skin() {
		if (customPng != null) {
			if (!customPng.equals(customSkinPng)) {
				Minecraft mc = Minecraft.getInstance();
				if (mc != null && mc.getTextureManager() != null) {
					customSkinTexLoaded = uploadCustomSkinTexture(customPng);
					customSkinPng = customPng;
					customSkin = customSkinTexLoaded ? buildCustomSkin(slim) : null;
					customSkinSlim = slim;
				}
			} else if (customSkinTexLoaded && (customSkin == null || customSkinSlim != slim)) {
				customSkin = buildCustomSkin(slim);
				customSkinSlim = slim;
			}
			if (customSkin != null) {
				return customSkin;
			}
		}
		return skinFor(skinIndex, slim);
	}

	private static PlayerSkin buildCustomSkin(final boolean slimArms) {
		return new PlayerSkin(
			new ClientAsset.ResourceTexture(CUSTOM_SKIN_ID, CUSTOM_SKIN_ID),
			null,
			null,
			slimArms ? PlayerModelType.SLIM : PlayerModelType.WIDE,
			false);
	}

	public static void applySkin() {
		DefaultPlayerSkin.setLocalSkin(uuid(), skin());
	}

	public static void save(final String name, final int skin, final boolean slimArms) {
		String typed = filterName(name);
		if (!typed.isEmpty()) {
			username = typed;
		}
		skinIndex = Math.floorMod(skin, skinCount());
		slim = slimArms;
		set(KEY_NAME, username);
		set(KEY_SKIN, Integer.toString(skinIndex));
		set(KEY_SLIM, slim ? "1" : "0");

		if (!microsoftMode) {
			applySession(username);
		}
		applySkin();
	}

	public static void applySession(final String name) {
		String session = filterName(name);
		if (session.isEmpty()) {
			session = username;
		}
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft != null && minecraft.level == null) {
			minecraft.setUser(activeUser(session));
		}
	}

	public static void applyLinkedSkin(final String dataUrl, final boolean slimArms) {
		slim = slimArms;
		set(KEY_SLIM, slim ? "1" : "0");
		acceptUpload(dataUrl);
	}

	public static void clearCustomSkin() {
		customPng = null;
		customSkin = null;
		customSkinPng = null;
		if (customSkinTexLoaded) {
			customSkinTexLoaded = false;
			try {
				Minecraft mc = Minecraft.getInstance();
				if (mc != null && mc.getTextureManager() != null) {
					mc.getTextureManager().release(CUSTOM_SKIN_ID);
				}
			} catch (Throwable ignored) {
			}
		}
		remove(KEY_PNG);
		applySkin();
	}

	public static void chooseSkinFile() {
		clickSkinPicker();
	}

	public static void setCustomSkinListener(@Nullable final Runnable listener) {
		customSkinListener = listener;
	}

	private static void acceptUpload(final String dataUrl) {
		customPng = dataUrl;
		set(KEY_PNG, dataUrl);
		Runnable applyAndNotify = () -> {
			applySkin();
			if (customSkinListener != null) {
				customSkinListener.run();
			}
		};
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			// Defer GPU texture upload and widget rebuild to the main render loop so async
			// WebSocket/FileReader callbacks never mutate WebGL/WebGPU state mid-frame.
			mc.execute(applyAndNotify);
		} else {
			applyAndNotify.run();
		}
	}

	private static net.minecraft.client.renderer.texture.@Nullable TextureResources customSkinResources;

	private static boolean uploadCustomSkinTexture(final String dataUrl) {
		NativeImage image = null;
		try {
			image = NativeImage.read(decodeDataUrl(dataUrl));
			image = SkinTextureDownloader.processLegacySkin(image, "custom skin upload");
			TextureResources res = TextureResources.from2dImage(() -> "minecraft_web custom skin", image);
			image.close();
			image = null;
			TextureResources prev = customSkinResources;
			customSkinResources = res;
			Minecraft.getInstance().getTextureManager().registerProvider(CUSTOM_SKIN_ID, new ExternalTextureProvider(res));
			if (prev != null) {
				prev.close();
			}
			return true;
		} catch (Throwable e) {
			if (image != null) {
				try {
					image.close();
				} catch (Throwable ignored) {
				}
			}
			System.out.println("[26.3-web] custom skin rejected, falling back to the default: " + WebAccountVault.scrub(String.valueOf(e)));
			return false;
		}
	}

	/**
	 * Drops characters a Java Edition name cannot hold and caps the length. Never invents a name:
	 * the profile text box filters through this while the player types, so an empty box must stay
	 * empty (a fallback here put "Player" back into a cleared box, ahead of whatever was typed next).
	 */
	public static String filterName(final String raw) {
		if (raw == null) {
			return "";
		}
		StringBuilder out = new StringBuilder(MAX_NAME);
		for (int i = 0; i < raw.length() && out.length() < MAX_NAME; i++) {
			char c = raw.charAt(i);
			if (c == '_' || (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
				out.append(c);
			}
		}
		return out.toString();
	}

	/** {@link #filterName} with a usable fallback, for stored values that must never be empty. */
	public static String sanitize(final String raw) {
		String out = filterName(raw);
		return out.isEmpty() ? "Player" : out;
	}

	private static int parseIndex(final String raw, final int fallback) {
		try {
			int i = Integer.parseInt(raw);
			return i >= 0 && i < skinCount() ? i : fallback;
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	public static byte[] faceIcon() {
		try {
			byte[] png;
			if (customPng != null) {
				png = decodeDataUrl(customPng);
			} else {
				Identifier path = skin().body().texturePath();
				try (java.io.InputStream in = Minecraft.getInstance().getResourceManager().open(path)) {
					png = in.readAllBytes();
				}
			}
			return FaceIcon.fromSkinPng(png);
		} catch (Throwable e) {
			System.out.println("[26.3-web] LAN icon: no face from the current skin (" + e + ")");
			return new byte[0];
		}
	}

	static byte[] decodeDataUrl(final String dataUrl) {
		int comma = dataUrl.indexOf(',');
		return Base64.getDecoder().decode(comma < 0 ? dataUrl : dataUrl.substring(comma + 1));
	}

	@JSFunctor
	private interface SkinHandler extends JSObject {
		void skin(String dataUrl);
	}

	@JSBody(params = { "k", "d" }, script = "try { var v = window.localStorage.getItem(k);"
		+ " return v === null || v === undefined ? d : v; } catch (e) { return d; }")
	private static native String get(String k, String d);

	@JSBody(params = { "k", "v" }, script = "try { window.localStorage.setItem(k, v); } catch (e) {}")
	private static native void set(String k, String v);

	@JSBody(params = { "k" }, script = "try { window.localStorage.removeItem(k); } catch (e) {}")
	private static native void remove(String k);

	@JSBody(params = { "onSkin" }, script = ""
		+ "if (document.getElementById('minecraft-skin-file')) { return; }"
		+ "var input = document.createElement('input');"
		+ "input.type = 'file'; input.accept = 'image/png,.png';"
		+ "input.id = 'minecraft-skin-file'; input.style.display = 'none';"
		+ "input.onchange = function() {"
		+ "  var f = input.files && input.files[0];"
		+ "  input.value = '';"
		+ "  if (!f || f.size > 4194304) { return; }"
		+ "  var fr = new FileReader();"
		+ "  fr.onload = function() {"
		+ "    var img = new Image();"
		+ "    img.onload = function() {"
		+ "      if (img.width === 64 && img.height === 64) { onSkin(fr.result); }"
		+ "      else { console.info('[26.3-web] skin must be 64x64, got ' + img.width + 'x' + img.height); }"
		+ "    };"
		+ "    img.onerror = function() { console.info('[26.3-web] not a readable PNG'); };"
		+ "    img.src = fr.result;"
		+ "  };"
		+ "  fr.readAsDataURL(f);"
		+ "};"
		+ "document.body.appendChild(input);")
	private static native void installSkinInput(SkinHandler onSkin);

	@JSBody(params = {}, script = ""
		+ "var i = document.getElementById('minecraft-skin-file');"
		+ "if (!i) { console.error('[26.3-web] skin file input missing'); return; }"
		+ "if (navigator.userActivation && !navigator.userActivation.isActive) {"
		+ "  console.error('[26.3-web] the browser will not open a file dialog here: no user activation');"
		+ "}"
		+ "i.click();")
	private static native void clickSkinPicker();
}
