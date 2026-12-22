// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import org.teavm.jso.JSBody;

/**
 * TeaVM bridge to {@code window.WebcraftUpdater} (minecraft-web-updater.js), which checks for a newer
 * version. Drives the main menu corner update indicator and shows the update prompt, a screen of the
 * game ({@link WebUpdateScreen}).
 */
public final class WebUpdater {
	private static boolean checkTriggered;
	private static int frameSkip;

	private WebUpdater() {
	}

	@JSBody(script = ""
		+ "try {"
		+ "  var v = String(window.__webcraftVersion || '').trim();"
		+ "  if (!v && window.WebcraftUpdater) { v = String(window.WebcraftUpdater.currentVersion || '').trim(); }"
		+ "  if (v) { return v; }"
		+ "  var meta = document.querySelector('meta[name=\"webcraft-version\"]');"
		+ "  v = meta ? String(meta.content || '').trim() : '';"
		+ "  if (v) { window.__webcraftVersion = v; }"
		+ "  return v;"
		+ "} catch (e) { return ''; }")
	public static native String currentVersion();

	@JSBody(script = "return !!window.__webcraftUpdateAvailable;")
	public static native boolean isUpdateAvailable();

	@JSBody(script = "return window.__webcraftUpdateVersion ? String(window.__webcraftUpdateVersion) : '';")
	public static native String availableVersion();

	@JSBody(script = "if (window.WebcraftUpdater && typeof window.WebcraftUpdater.checkNow === 'function') { try { window.WebcraftUpdater.checkNow(false); } catch (e) {} }")
	private static native void jsCheckNow();

	/** True once after the page's update check asked for the prompt. */
	@JSBody(script = ""
		+ "try {"
		+ "  var u = window.WebcraftUpdater;"
		+ "  return !!(u && typeof u.takePromptRequest === 'function' && u.takePromptRequest());"
		+ "} catch (e) { return false; }")
	private static native boolean jsTakePromptRequest();

	@JSBody(script = ""
		+ "try {"
		+ "  var u = window.WebcraftUpdater, st = u && u.getStatus ? u.getStatus() : null;"
		+ "  return st && st.releaseDate ? String(st.releaseDate) : '';"
		+ "} catch (e) { return ''; }")
	public static native String releaseDate();

	/** True for a build that is one downloaded file: updating means downloading the new file. */
	@JSBody(script = ""
		+ "try {"
		+ "  var u = window.WebcraftUpdater, st = u && u.getStatus ? u.getStatus() : null;"
		+ "  return !!(st && st.isOffline);"
		+ "} catch (e) { return false; }")
	public static native boolean isOffline();

	/** What a started update is doing; empty before. */
	@JSBody(script = ""
		+ "try {"
		+ "  var u = window.WebcraftUpdater, st = u && u.getStatus ? u.getStatus() : null;"
		+ "  return st && st.note ? String(st.note) : '';"
		+ "} catch (e) { return ''; }")
	public static native String statusNote();

	/**
	 * What changed since the running version, one entry a line: {@code #} in front of a version's
	 * heading, {@code -} in front of a change.
	 */
	@JSBody(script = ""
		+ "try {"
		+ "  var u = window.WebcraftUpdater, st = u && u.getStatus ? u.getStatus() : null, out = [];"
		+ "  var rels = st && st.releases ? st.releases : [];"
		+ "  for (var i = 0; i < rels.length && out.length < 400; i++) {"
		+ "    var r = rels[i];"
		+ "    if (!r) { continue; }"
		+ "    out.push('#v' + String(r.version || '') + (r.date ? ' (' + String(r.date) + ')' : ''));"
		+ "    var c = r.changes || [];"
		+ "    for (var j = 0; j < c.length && out.length < 400; j++) {"
		+ "      out.push('-' + String(c[j]).replace(/[\\r\\n]+/g, ' '));"
		+ "    }"
		+ "  }"
		+ "  return out.join('\\n');"
		+ "} catch (e) { return ''; }")
	public static native String changelog();

	@JSBody(script = "if (window.WebcraftUpdater && typeof window.WebcraftUpdater.ignoreUpdate === 'function') { try { window.WebcraftUpdater.ignoreUpdate(); } catch (e) {} }")
	public static native void ignoreUpdate();

	@JSBody(script = "if (window.WebcraftUpdater && typeof window.WebcraftUpdater.applyUpdate === 'function') { try { window.WebcraftUpdater.applyUpdate(); } catch (e) {} }")
	public static native void applyUpdate();

	/** Shows the update screen over the screen that is up. */
	public static void openPrompt() {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null || minecraft.gui == null || !isUpdateAvailable()) {
			return;
		}
		Screen now = minecraft.gui.screen();
		if (now instanceof WebUpdateScreen) {
			return;
		}
		minecraft.gui.setScreen(new WebUpdateScreen(now));
	}

	/**
	 * Each frame: the page's check asks for the prompt once when it finds a newer version; it is shown
	 * when the title screen is up, never over a world or a loading screen.
	 */
	public static void onFrame(final Minecraft minecraft) {
		if (minecraft == null || minecraft.gui == null || (++frameSkip & 15) != 0) {
			return;
		}
		if (!(minecraft.gui.screen() instanceof TitleScreen) || minecraft.gui.overlay() != null
				|| net.minecraft.client.web.mods.WebMods.engineStartPending()) {
			// Not over a world this start goes on to open.
			return;
		}
		if (jsTakePromptRequest()) {
			openPrompt();
		}
	}

	public static void triggerCheckOnce() {
		if (!checkTriggered) {
			checkTriggered = true;
			jsCheckNow();
		}
	}
}
