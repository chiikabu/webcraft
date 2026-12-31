// minecraft-web by chiikabu (https://github.com/chiikabu)

package org.lwjgl.sdl;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import org.lwjgl.glfw.BrowserTouch;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.dom.events.Event;
import org.teavm.jso.dom.events.EventListener;
import org.teavm.jso.dom.events.KeyboardEvent;
import org.teavm.jso.dom.events.MouseEvent;
import org.teavm.jso.dom.events.WheelEvent;
import org.teavm.jso.dom.html.HTMLCanvasElement;
import org.teavm.jso.dom.html.HTMLDocument;

public final class SDLBrowser {
	static final int MOUSE_ID = 1;
	static final int KEYBOARD_ID = 1;
	static final int DISPLAY_ID = 1;
	private static final int DEFAULT_WIDTH = 854;
	private static final int DEFAULT_HEIGHT = 480;
	private static final long HANDLE_BASE = 0x5D1_0000L;

	static final int KMOD_LSHIFT = 0x0001;
	static final int KMOD_RSHIFT = 0x0002;
	static final int KMOD_LCTRL = 0x0040;
	static final int KMOD_RCTRL = 0x0080;
	static final int KMOD_LALT = 0x0100;
	static final int KMOD_RALT = 0x0200;
	static final int KMOD_LGUI = 0x0400;
	static final int KMOD_RGUI = 0x0800;
	static final int KMOD_NUM = 0x1000;
	static final int KMOD_CAPS = 0x2000;
	static final int KMOD_SHIFT = KMOD_LSHIFT | KMOD_RSHIFT;
	static final int KMOD_CTRL = KMOD_LCTRL | KMOD_RCTRL;
	static final int KMOD_ALT = KMOD_LALT | KMOD_RALT;
	static final int KMOD_GUI = KMOD_LGUI | KMOD_RGUI;

	private SDLBrowser() {
	}

	private static final class Win {
		final int id;
		final long handle;
		long createFlags;
		String title;
		boolean mouseGrab;

		Win(int id, long createFlags, String title) {
			this.id = id;
			this.handle = HANDLE_BASE + ((long) id << 4);
			this.createFlags = createFlags;
			this.title = title;
		}
	}

	private static final ArrayList<Win> windows = new ArrayList<>();
	private static int nextWindowId = 1;
	private static Win canvasWindow;

	static long createWindow(String title, long flags) {
		init();
		Win win = new Win(nextWindowId++, flags, title == null ? "" : title);
		windows.add(win);
		if ((flags & SDLVideo.SDL_WINDOW_HIDDEN) == 0 || canvasWindow == null) {
			canvasWindow = win;
		}
		if (win == canvasWindow && (flags & SDLVideo.SDL_WINDOW_HIDDEN) == 0) {
			if (dom && title != null && !title.isEmpty()) {
				setDocumentTitle(title);
			}
			if (canvas != null) {
				syncCanvasBackingStore(canvas, highPixelDensity);
			}
			recordGeometry();
		}
		return win.handle;
	}

	static boolean showWindow(long handle) {
		Win win = find(handle);
		if (win == null) {
			SDLError.set("Parameter 'window' is invalid");
			return false;
		}
		win.createFlags &= ~SDLVideo.SDL_WINDOW_HIDDEN;
		canvasWindow = win;
		if (dom && win.title != null && !win.title.isEmpty()) {
			setDocumentTitle(win.title);
		}
		if (canvas != null) {
			syncCanvasBackingStore(canvas, highPixelDensity);
		}
		recordGeometry();
		return true;
	}

	static boolean hideWindow(long handle) {
		Win win = find(handle);
		if (win == null) {
			SDLError.set("Parameter 'window' is invalid");
			return false;
		}
		win.createFlags |= SDLVideo.SDL_WINDOW_HIDDEN;
		if (win == canvasWindow) {
			canvasWindow = null;
			for (int i = windows.size() - 1; i >= 0 && canvasWindow == null; i--) {
				if ((windows.get(i).createFlags & SDLVideo.SDL_WINDOW_HIDDEN) == 0) {
					canvasWindow = windows.get(i);
				}
			}
			if (canvasWindow == null) {
				canvasWindow = win;
			}
		}
		return true;
	}

	static void destroyWindow(long handle) {
		Win win = find(handle);
		if (win == null) {
			return;
		}
		windows.remove(win);
		if (win == canvasWindow) {
			canvasWindow = null;
			for (int i = windows.size() - 1; i >= 0 && canvasWindow == null; i--) {
				if ((windows.get(i).createFlags & SDLVideo.SDL_WINDOW_HIDDEN) == 0) {
					canvasWindow = windows.get(i);
				}
			}
			if (canvasWindow == null && !windows.isEmpty()) {
				canvasWindow = windows.get(windows.size() - 1);
			}
		}
	}

	private static Win find(long handle) {
		for (int i = 0; i < windows.size(); i++) {
			Win win = windows.get(i);
			if (win.handle == handle) {
				return win;
			}
		}
		return null;
	}

	static boolean valid(long handle) {
		if (find(handle) != null) {
			return true;
		}
		SDLError.set("Parameter 'window' is invalid");
		return false;
	}

	static int windowId(long handle) {
		Win win = find(handle);
		return win == null ? 0 : win.id;
	}

	static long windowFromId(int id) {
		for (int i = 0; i < windows.size(); i++) {
			if (windows.get(i).id == id) {
				return windows.get(i).handle;
			}
		}
		return 0L;
	}

	private static int canvasWindowId() {
		return canvasWindow == null ? 0 : canvasWindow.id;
	}

	static boolean isCanvasWindow(long handle) {
		return canvasWindow != null && canvasWindow.handle == handle;
	}

	static long canvasWindowHandle() {
		return canvasWindow == null ? 0L : canvasWindow.handle;
	}

	static long windowFlags(long handle) {
		Win win = find(handle);
		if (win == null) {
			return 0L;
		}
		long flags = win.createFlags & ~(SDLVideo.SDL_WINDOW_FULLSCREEN | SDLVideo.SDL_WINDOW_MINIMIZED
			| SDLVideo.SDL_WINDOW_OCCLUDED | SDLVideo.SDL_WINDOW_INPUT_FOCUS | SDLVideo.SDL_WINDOW_MOUSE_FOCUS
			| SDLVideo.SDL_WINDOW_MOUSE_RELATIVE_MODE | SDLVideo.SDL_WINDOW_MOUSE_GRABBED);
		if (win.mouseGrab) {
			flags |= SDLVideo.SDL_WINDOW_MOUSE_GRABBED;
		}
		if (win == canvasWindow && (win.createFlags & SDLVideo.SDL_WINDOW_HIDDEN) == 0) {
			if (isFullscreen()) {
				flags |= SDLVideo.SDL_WINDOW_FULLSCREEN;
			}
			if (focused) {
				flags |= SDLVideo.SDL_WINDOW_INPUT_FOCUS;
			}
			if (mouseInside) {
				flags |= SDLVideo.SDL_WINDOW_MOUSE_FOCUS;
			}
			if (relativeMode) {
				flags |= SDLVideo.SDL_WINDOW_MOUSE_RELATIVE_MODE;
			}
			if (pageHidden) {
				flags |= SDLVideo.SDL_WINDOW_MINIMIZED | SDLVideo.SDL_WINDOW_OCCLUDED;
			}
		}
		return flags;
	}

	static void setTitle(long handle, String title) {
		Win win = find(handle);
		if (win != null) {
			win.title = title;
			if (win == canvasWindow && dom) {
				setDocumentTitle(title);
			}
		}
	}

	static String title(long handle) {
		Win win = find(handle);
		return win == null ? "" : win.title;
	}

	static void setMouseGrab(long handle, boolean grab) {
		Win win = find(handle);
		if (win != null) {
			win.mouseGrab = grab;
		}
	}

	static boolean mouseGrab(long handle) {
		Win win = find(handle);
		return win != null && win.mouseGrab;
	}

	static void requestSize(long handle, int width, int height) {
		if (isCanvasWindow(handle) && (width != cssWidth() || height != cssHeight())) {
			SDLEventQueue.pushWindow(SDLEvents.SDL_EVENT_WINDOW_RESIZED, canvasWindowId(), cssWidth(), cssHeight());
		}
	}

	private static HTMLCanvasElement canvas;
	private static boolean dom;
	private static boolean installed;
	private static boolean active;
	private static boolean highPixelDensity = true;
	private static JSObject touchControls;

	private static boolean focused = true;
	private static boolean mouseInside;
	private static boolean pageHidden;

	private static int reportedWidth;
	private static int reportedHeight;
	private static int reportedPixelWidth;
	private static int reportedPixelHeight;
	private static float reportedDensity = 1.0F;
	private static boolean resizeDirty;
	private static int resizeFrames;
	private static boolean aspectRepairLogged;

	static int cssWidth() {
		return canvas == null ? DEFAULT_WIDTH : Math.max(1, canvas.getClientWidth());
	}

	static int cssHeight() {
		return canvas == null ? DEFAULT_HEIGHT : Math.max(1, canvas.getClientHeight());
	}

	public static int pixelWidth() {
		return canvas == null ? DEFAULT_WIDTH : Math.max(1, canvas.getWidth());
	}

	public static int pixelHeight() {
		return canvas == null ? DEFAULT_HEIGHT : Math.max(1, canvas.getHeight());
	}

	static float pixelDensity() {
		return (float) pixelWidth() / cssWidth();
	}

	static int screenWidth() {
		return canvas == null ? DEFAULT_WIDTH : Math.max(1, screenWidth0());
	}

	static int screenHeight() {
		return canvas == null ? DEFAULT_HEIGHT : Math.max(1, screenHeight0());
	}

	static float screenDensity() {
		return canvas == null ? 1.0F : (float) Math.max(1.0E-3, devicePixelRatio());
	}

	static float refreshRate() {
		return 60.0F;
	}

	private static void recordGeometry() {
		if (canvas != null && (canvas.getClientWidth() <= 0 || canvas.getClientHeight() <= 0)) {
			resizeDirty = true;
			return;
		}
		reportedWidth = cssWidth();
		reportedHeight = cssHeight();
		reportedPixelWidth = pixelWidth();
		reportedPixelHeight = pixelHeight();
		reportedDensity = pixelDensity();
		resizeDirty = false;
	}

	static void reconcileGeometry() {
		// Backing dimensions don't trigger layout. Sample CSS and the pixel budget less often.
		if (active && canvas != null && (resizeDirty || ++resizeFrames >= 30
				|| canvas.getWidth() != reportedPixelWidth || canvas.getHeight() != reportedPixelHeight)) {
			checkResize();
		}
	}

	private static boolean aspectMismatch(int width, int height, int pixelWidth, int pixelHeight) {
		double densityX = (double) pixelWidth / width;
		double densityY = (double) pixelHeight / height;
		return Math.abs(densityX - densityY) * Math.min(width, height) > 2.0;
	}

	private static void checkResize() {
		if (canvas == null) {
			return;
		}
		resizeFrames = 0;
		int width = canvas.getClientWidth();
		int height = canvas.getClientHeight();
		if (width <= 0 || height <= 0) {
			resizeDirty = true;
			return;
		}
		int oldWidth = canvas.getWidth();
		int oldHeight = canvas.getHeight();
		syncCanvasBackingStore(canvas, highPixelDensity);
		int pixelWidth = pixelWidth();
		int pixelHeight = pixelHeight();
		if (!aspectRepairLogged && oldWidth > 0 && oldHeight > 0
				&& aspectMismatch(width, height, oldWidth, oldHeight)
				&& !aspectMismatch(width, height, pixelWidth, pixelHeight)) {
			aspectRepairLogged = true;
			warnAspectRepair(width, height, oldWidth, oldHeight, pixelWidth, pixelHeight);
		}
		float density = (float) pixelWidth / width;
		int id = canvasWindowId();
		if (!active || id == 0) {
			recordGeometry();
			return;
		}
		// The queue can fill between any two pushes. Retry only the undelivered changes.
		resizeDirty = false;
		if ((width == reportedWidth && height == reportedHeight)
				|| SDLEventQueue.pushWindow(SDLEvents.SDL_EVENT_WINDOW_RESIZED, id, width, height)) {
			reportedWidth = width;
			reportedHeight = height;
		} else {
			resizeDirty = true;
		}
		if ((pixelWidth == reportedPixelWidth && pixelHeight == reportedPixelHeight)
				|| SDLEventQueue.pushWindow(SDLEvents.SDL_EVENT_WINDOW_PIXEL_SIZE_CHANGED, id, pixelWidth, pixelHeight)) {
			reportedPixelWidth = pixelWidth;
			reportedPixelHeight = pixelHeight;
		} else {
			resizeDirty = true;
		}
		if (density == reportedDensity
				|| SDLEventQueue.pushWindow(SDLEvents.SDL_EVENT_WINDOW_DISPLAY_SCALE_CHANGED, id, 0, 0)) {
			reportedDensity = density;
		} else {
			resizeDirty = true;
		}
		mouseX = clamp(mouseX, width);
		mouseY = clamp(mouseY, height);
	}

	public static HTMLCanvasElement replaceCanvas() {
		HTMLCanvasElement old = canvas != null ? canvas : findCanvas();
		if (old == null) {
			return null;
		}
		HTMLCanvasElement fresh = cloneAndReplace(old);
		canvas = fresh;
		applyCursor(fresh, 0, -1);
		if (installed) {
			installCanvasListeners(fresh);
		}
		System.out.println("[sdl-web] canvas element replaced");
		checkResize();
		return fresh;
	}

	public static void setHighPixelDensity(boolean highDensity) {
		highPixelDensity = highDensity;
		checkResize();
	}

	public static HTMLCanvasElement canvas() {
		return canvas;
	}

	static void init() {
		ensureInstalled();
		if (touchControls == null && canvas != null) {
			touchControls = BrowserTouch.install(canvas, SDLBrowser::onTouchInput);
			BrowserTouch.mode(touchControls, relativeMode);
		}
		if (!active) {
			active = true;
			recordGeometry();
		}
	}

	static void quit() {
		stopTextInput();
		active = false;
		relativeMode = false;
		setGameInput(canvas, false);
		if (pointerLocked) {
			exitPointerLock();
		}
		if (touchControls != null) {
			BrowserTouch.destroy(touchControls);
			touchControls = null;
		}
		SDLEventQueue.clear();
		java.util.Arrays.fill(keyDown, (byte) 0);
		java.util.Arrays.fill(touchDown, (byte) 0);
		for (int i = 0; i < 512; i++) {
			keyboardState.put(i, (byte) 0);
		}
		buttonMask = 0;
	}

	static boolean isActive() {
		return active;
	}

	private static HTMLCanvasElement findCanvas() {
		HTMLDocument document = org.teavm.jso.browser.Window.current().getDocument();
		return (HTMLCanvasElement) document.getElementById("game_frame");
	}

	private static boolean documentListenersInstalled;

	private static void ensureInstalled() {
		if (installed) {
			return;
		}
		installed = true;
		dom = hasDocument();
		if (!dom) {
			System.out.println("[sdl-web] no document; running headless at " + DEFAULT_WIDTH + "x" + DEFAULT_HEIGHT);
			return;
		}
		if (canvas == null) {
			canvas = findCanvas();
		}
		if (canvas == null) {
			System.out.println("[sdl-web] no #game_frame canvas; running headless at " + DEFAULT_WIDTH + "x" + DEFAULT_HEIGHT);
			return;
		}
		syncCanvasBackingStore(canvas, highPixelDensity);
		if (!documentListenersInstalled) {
			documentListenersInstalled = true;
			installDocumentListeners(org.teavm.jso.browser.Window.current().getDocument());
		}
		installCanvasListeners(canvas);
		focused = documentHasFocus();
		pageHidden = documentHidden();
		documentFullscreen = isDocumentFullscreen();
		recordGeometry();
		requestLayoutMap();
	}

	private static void installDocumentListeners(HTMLDocument document) {
		document.addEventListener("keydown", (EventListener<KeyboardEvent>) SDLBrowser::onKeyDown);
		document.addEventListener("keyup", (EventListener<KeyboardEvent>) SDLBrowser::onKeyUp);
		document.addEventListener("paste", (EventListener<Event>) SDLBrowser::onPaste);
		document.addEventListener("mouseup", (EventListener<MouseEvent>) SDLBrowser::onMouseUp);
		document.addEventListener("pointerlockchange", event -> onPointerLockChange());
		document.addEventListener("fullscreenchange", event -> onFullscreenChange());
		document.addEventListener("webkitfullscreenchange", event -> onFullscreenChange());
		document.addEventListener("visibilitychange", event -> onVisibilityChange());
		org.teavm.jso.browser.Window.current().addEventListener("pageshow", event -> onVisibilityChange());
		org.teavm.jso.browser.Window.current().addEventListener("blur", event -> onFocus(false));
		org.teavm.jso.browser.Window.current().addEventListener("focus", event -> onFocus(true));
		org.teavm.jso.browser.Window.current().addEventListener("resize", event -> checkResize());
	}

	private static void installCanvasListeners(HTMLCanvasElement target) {
		BrowserTouch.destroy(touchControls);
		touchControls = BrowserTouch.install(target, SDLBrowser::onTouchInput);
		BrowserTouch.mode(touchControls, relativeMode);
		target.addEventListener("mousemove", (EventListener<MouseEvent>) SDLBrowser::onMouseMove);
		target.addEventListener("mousedown", (EventListener<MouseEvent>) SDLBrowser::onMouseDown);
		target.addEventListener("wheel", (EventListener<WheelEvent>) SDLBrowser::onWheel);
		target.addEventListener("contextmenu", event -> event.preventDefault());
		target.addEventListener("auxclick", event -> event.preventDefault());
		target.addEventListener("mouseenter", event -> onMouseEnter(true));
		target.addEventListener("mouseleave", event -> onMouseEnter(false));
		target.addEventListener("click", event -> {
			if (active && relativeMode && !pointerLocked) {
				requestPointerLock(target);
			}
		});
		observeResize(target, SDLBrowser::checkResize);
	}

	private static final byte[] keyDown = new byte[SDLKeymap.SCANCODE_COUNT];
	private static final byte[] touchDown = new byte[SDLKeymap.SCANCODE_COUNT];
	private static final ByteBuffer keyboardState = ByteBuffer.allocate(SDLKeymap.SCANCODE_COUNT);
	private static boolean shiftHeld;
	private static boolean ctrlHeld;
	private static boolean altHeld;
	private static boolean metaHeld;
	private static boolean capsLock;
	private static boolean numLock;
	private static int modOverride = -1;
	private static int pendingPaste = -1;
	private static int pendingPasteMods;
	private static boolean textInputActive;
	private static JSObject textField;
	private static int textAreaX;
	private static int textAreaY;
	private static int textAreaH;

	static ByteBuffer keyboardState() {
		return keyboardState;
	}

	private static void setKey(byte[] source, int scancode, boolean down) {
		if (scancode <= 0 || scancode >= SDLKeymap.SCANCODE_COUNT) {
			return;
		}
		source[scancode] = (byte) (down ? 1 : 0);
		keyboardState.put(scancode, (byte) (keyDown[scancode] | touchDown[scancode]));
	}

	private static boolean held(int scancode) {
		return (keyDown[scancode] | touchDown[scancode]) != 0;
	}

	static int modState() {
		if (modOverride >= 0) {
			return modOverride;
		}
		int mods = 0;
		mods |= side(SDLKeymap.SC_LSHIFT, SDLKeymap.SC_RSHIFT, shiftHeld, KMOD_LSHIFT, KMOD_RSHIFT);
		mods |= side(SDLKeymap.SC_LCTRL, SDLKeymap.SC_RCTRL, ctrlHeld, KMOD_LCTRL, KMOD_RCTRL);
		mods |= side(SDLKeymap.SC_LALT, SDLKeymap.SC_RALT, altHeld, KMOD_LALT, KMOD_RALT);
		mods |= side(SDLKeymap.SC_LGUI, SDLKeymap.SC_RGUI, metaHeld, KMOD_LGUI, KMOD_RGUI);
		if (capsLock) {
			mods |= KMOD_CAPS;
		}
		if (numLock) {
			mods |= KMOD_NUM;
		}
		return mods;
	}

	private static int side(int left, int right, boolean domHeld, int leftBit, int rightBit) {
		int mods = (held(left) ? leftBit : 0) | (held(right) ? rightBit : 0);
		return mods == 0 && domHeld ? leftBit : mods;
	}

	static void setModState(int mods) {
		modOverride = mods;
	}

	private static void syncModifiers(boolean shift, boolean ctrl, boolean alt, boolean meta) {
		modOverride = -1;
		shiftHeld = shift;
		ctrlHeld = ctrl;
		altHeld = alt;
		metaHeld = meta;
		if (!shift) {
			releaseStale(SDLKeymap.SC_LSHIFT);
			releaseStale(SDLKeymap.SC_RSHIFT);
		}
		if (!ctrl) {
			releaseStale(SDLKeymap.SC_LCTRL);
			releaseStale(SDLKeymap.SC_RCTRL);
		}
		if (!alt) {
			releaseStale(SDLKeymap.SC_LALT);
			releaseStale(SDLKeymap.SC_RALT);
		}
		if (!meta) {
			releaseStale(SDLKeymap.SC_LGUI);
			releaseStale(SDLKeymap.SC_RGUI);
		}
	}

	private static void releaseStale(int scancode) {
		if (keyDown[scancode] != 0) {
			setKey(keyDown, scancode, false);
			if (touchDown[scancode] == 0) {
				SDLEventQueue.pushKey(false, canvasWindowId(), scancode, SDLKeymap.keycode(scancode), modState(), false);
			}
		}
	}

	private static void onKeyDown(KeyboardEvent event) {
		if (!active) {
			return;
		}
		int scancode = SDLKeymap.scancode(event.getCode());
		if (scancode == SDLKeymap.SC_ESCAPE && now() - syntheticEscapeAt < 400) {
			// Already handed the game an Esc when the browser released the pointer lock.
			event.preventDefault();
			return;
		}
		if (scancode == SDLKeymap.SC_ESCAPE) {
			realEscapeAt = now();
		}
		if (relativeMode && !pointerLocked && canvas != null && scancode != SDLKeymap.SC_ESCAPE && isTrustedEvent(event)) {
			// Entering a world asks for the lock long after the click that started it, so the
			// browser refuses. A key press is a fresh user gesture: grab the cursor on it
			// (e.g. the first W press), not only on a click.
			requestPointerLock(canvas);
		}
		boolean shift = event.isShiftKey();
		boolean ctrl = event.isCtrlKey();
		boolean alt = event.isAltKey();
		boolean meta = event.isMetaKey();
		boolean altGraph = event.getModifierState("AltGraph");
		capsLock = event.getModifierState("CapsLock");
		numLock = event.getModifierState("NumLock");
		syncModifiers(shift, ctrl, alt, meta);
		String printed = event.getKey();
		if (!shift && !ctrl && !alt && !meta && !altGraph && SDLKeymap.learn(scancode, printed)) {
			SDLEventQueue.pushSimple(SDLEvents.SDL_EVENT_KEYMAP_CHANGED);
		}
		setKey(keyDown, scancode, true);
		int mods = modState();
		int keycode = scancode != 0 ? SDLKeymap.keycode(scancode) : singleCodepoint(printed);
		boolean shortcut = ctrl || meta;
		if (shortcut && !alt && keycode == 'v') {
			pendingPaste = scancode;
			pendingPasteMods = mods;
			return;
		}
		// The native editor needs the default action for printable and dead keys.
		// Keep the physical key event, but let DOM input supply its text exactly once.
		boolean nativeText = textField != null && isTarget(event, textField);
		if (swallows(event, scancode) && !(nativeText && (singleCodepoint(printed) >= 32 || "Dead".equals(printed)))) {
			event.preventDefault();
		}
		SDLEventQueue.pushKey(true, canvasWindowId(), scancode, keycode, mods, event.isRepeat());
		if (textInputActive && !nativeText && (!shortcut || altGraph) && !event.isComposing()) {
			int codepoint = singleCodepoint(printed);
			if (codepoint >= 32 && codepoint != 127) {
				SDLEventQueue.pushText(canvasWindowId(), printed);
			}
		}
	}

	private static void onKeyUp(KeyboardEvent event) {
		if (!active) {
			return;
		}
		int scancode = SDLKeymap.scancode(event.getCode());
		capsLock = event.getModifierState("CapsLock");
		numLock = event.getModifierState("NumLock");
		boolean wasDown = scancode > 0 && keyDown[scancode] != 0;
		setKey(keyDown, scancode, false);
		syncModifiers(event.isShiftKey(), event.isCtrlKey(), event.isAltKey(), event.isMetaKey());
		if (scancode == pendingPaste) {
			pendingPaste = -1;
		}
		if (swallows(event, scancode)) {
			event.preventDefault();
		}
		if ((wasDown || scancode == 0) && (scancode == 0 || touchDown[scancode] == 0)) {
			SDLEventQueue.pushKey(false, canvasWindowId(), scancode, SDLKeymap.keycode(scancode), modState(), false);
		}
	}

	private static void onPaste(Event event) {
		clipboard = readPasteText(event);
		if (!active || pendingPaste < 0) {
			return;
		}
		if (textField != null && isTarget(event, textField)) {
			// Minecraft handles Ctrl+V using the clipboard captured above.
			event.preventDefault();
		}
		int scancode = pendingPaste;
		pendingPaste = -1;
		boolean shortcut = (pendingPasteMods & (KMOD_CTRL | KMOD_GUI)) != 0;
		boolean extra = (pendingPasteMods & (KMOD_SHIFT | KMOD_ALT)) != 0;
		if (!clipboard.isEmpty() && shortcut && !extra) {
			SDLEventQueue.pushKey(true, canvasWindowId(), scancode, SDLKeymap.keycode(scancode), pendingPasteMods, false);
		}
	}

	private static boolean swallows(KeyboardEvent event, int scancode) {
		if (event.isCtrlKey() || event.isMetaKey() || event.isAltKey()) {
			return false;
		}
		return scancode == SDLKeymap.SC_SPACE || scancode == SDLKeymap.SC_TAB || scancode == SDLKeymap.SC_BACKSPACE
			|| scancode == SDLKeymap.SC_APOSTROPHE || scancode == SDLKeymap.SC_SLASH
			|| (scancode >= SDLKeymap.SC_HOME && scancode <= SDLKeymap.SC_UP && scancode != SDLKeymap.SC_DELETE)
			|| (scancode >= SDLKeymap.SC_F1 && scancode <= SDLKeymap.SC_F12);
	}

	private static int singleCodepoint(String text) {
		if (text == null || text.isEmpty() || text.codePointCount(0, text.length()) != 1) {
			return 0;
		}
		return text.codePointAt(0);
	}

	static void startTextInput() {
		textInputActive = true;
		if (dom && canvas != null) {
			textField = setTextInput(SDLBrowser::onTextInput);
			positionTextInput(textAreaX, textAreaY, textAreaH);
		}
	}

	static void stopTextInput() {
		if (textField != null) {
			clearTextInput();
			textField = null;
		}
		textInputActive = false;
	}

	@JSFunctor
	private interface TextSink extends JSObject {
		void send(String text, boolean editing);
	}

	@JSBody(params = {"sink"}, script = "var web = window.MinecraftWeb;"
		+ " return web && web.setTextInput ? web.setTextInput(sink) : null;")
	private static native JSObject setTextInput(TextSink sink);

	// Never pass null to a @JSFunctor parameter: TeaVM WASM-GC calls asFunction(null) and traps.
	@JSBody(script = "var web = window.MinecraftWeb;"
		+ " if (web && web.setTextInput) { web.setTextInput(null); }")
	private static native void clearTextInput();

	private static void onTextInput(String text, boolean editing) {
		if (!active || !textInputActive) {
			return;
		}
		if (editing) {
			SDLEventQueue.pushEditing(canvasWindowId(), text, -1, 0);
		} else {
			// KeyboardHandler.textInput clears preedit and sends each Unicode code point to charTyped.
			SDLEventQueue.pushText(canvasWindowId(), text);
		}
	}

	static boolean textInputActive() {
		return textInputActive;
	}

	static void setTextInputArea(int x, int y, int w, int h, int cursor) {
		textAreaX = x;
		textAreaY = y;
		textAreaH = h;
		if (textField != null) {
			positionTextInput(x, y, h);
		}
	}

	@JSBody(params = {"x", "y", "height"}, script = "var web = window.MinecraftWeb;"
		+ " if (web && web.positionTextInput) { web.positionTextInput(x, y, height); }")
	private static native void positionTextInput(int x, int y, int height);

	static void resetKeyboard() {
		for (int scancode = 1; scancode < SDLKeymap.SCANCODE_COUNT; scancode++) {
			if (held(scancode)) {
				keyDown[scancode] = 0;
				touchDown[scancode] = 0;
				keyboardState.put(scancode, (byte) 0);
				SDLEventQueue.pushKey(false, canvasWindowId(), scancode, SDLKeymap.keycode(scancode), modState(), false);
			}
		}
		pendingPaste = -1;
		shiftHeld = ctrlHeld = altHeld = metaHeld = false;
	}

	private static void requestLayoutMap() {
		readLayoutMap((code, key) -> {
			int scancode = SDLKeymap.scancode(code);
			if (SDLKeymap.learn(scancode, key) && active) {
				SDLEventQueue.pushSimple(SDLEvents.SDL_EVENT_KEYMAP_CHANGED);
			}
		});
	}

	@JSFunctor
	private interface LayoutEntry extends JSObject {
		void entry(String code, String key);
	}

	@JSBody(params = {"sink"}, script = "try { if (navigator.keyboard && navigator.keyboard.getLayoutMap) {"
		+ " navigator.keyboard.getLayoutMap().then(function (map) { map.forEach(function (key, code) { sink(code, key); }); },"
		+ " function () {}); } } catch (e) {}")
	private static native void readLayoutMap(LayoutEntry sink);

	private static float mouseX;
	private static float mouseY;
	private static int buttonMask;
	private static boolean relativeMode;
	private static boolean pointerLocked;
	private static double wheelRemainderX;
	private static double wheelRemainderY;

	private static float clamp(float value, int extent) {
		return value < 0 ? 0 : (value > extent ? extent : value);
	}

	static int mouseState(FloatBuffer x, FloatBuffer y) {
		if (x != null) {
			x.put(x.position(), mouseX);
		}
		if (y != null) {
			y.put(y.position(), mouseY);
		}
		return buttonMask;
	}

	static boolean warpMouse(float x, float y) {
		if (!Float.isFinite(x) || !Float.isFinite(y)) {
			return false;
		}
		mouseX = x;
		mouseY = y;
		return true;
	}

	static boolean relativeMode() {
		return relativeMode;
	}

	static void setRelativeMode(boolean enabled) {
		relativeMode = enabled;
		setGameInput(canvas, enabled);
		if (touchControls != null) {
			BrowserTouch.mode(touchControls, enabled);
		}
		if (canvas == null) {
			return;
		}
		if (enabled) {
			if (!pointerLocked) {
				double sinceEscape = now() - realEscapeAt;
				if (sinceEscape < ESC_RELOCK_DELAY_MS) {
					// Esc is probably still held: a lock now would be cancelled at once. Grab after it.
					deferJs(() -> retryLockAfterEscape(), (int) (ESC_RELOCK_DELAY_MS - sinceEscape));
				} else {
					requestPointerLock(canvas);
				}
			}
		} else if (pointerLocked) {
			exitPointerLock();
		}
		applyCursor(canvas, 0, -1);
	}

	private static void syncMouseModifiers(MouseEvent event) {
		syncModifiers(event.getShiftKey(), event.getCtrlKey(), event.getAltKey(), event.getMetaKey());
	}

	private static final float SPIKE_FLOOR = 250f;
	private static final float SPIKE_RATIO = 8f;
	private static final float SPIKE_BASE = 10f;
	private static int skipLockedMoves;
	private static float recentMotion;
	private static boolean droppedLast;

	static boolean isMotionSpike(float dx, float dy) {
		if (!Float.isFinite(dx) || !Float.isFinite(dy)) {
			return true;
		}
		if (skipLockedMoves > 0) {
			skipLockedMoves--;
			return true;
		}
		float magnitude = Math.max(Math.abs(dx), Math.abs(dy));
		if (!droppedLast && magnitude > SPIKE_FLOOR && magnitude > SPIKE_RATIO * (recentMotion + SPIKE_BASE)) {
			droppedLast = true;
			return true;
		}
		droppedLast = false;
		recentMotion = recentMotion * 0.7f + magnitude * 0.3f;
		return false;
	}

	// TeaVM's integer MouseEvent getters lose non-finite offsets during conversion.
	@JSBody(params = {"event"}, script = "return event.offsetX;")
	private static native float offsetX(MouseEvent event);

	@JSBody(params = {"event"}, script = "return event.offsetY;")
	private static native float offsetY(MouseEvent event);

	private static void onMouseMove(MouseEvent event) {
		if (!active) {
			return;
		}
		float dx = (float) event.getMovementX();
		float dy = (float) event.getMovementY();
		if (pointerLocked) {
			if (isMotionSpike(dx, dy)) {
				return;
			}
			mouseX = clamp(mouseX + dx, reportedWidth > 0 ? reportedWidth : cssWidth());
			mouseY = clamp(mouseY + dy, reportedHeight > 0 ? reportedHeight : cssHeight());
		} else if (!Float.isFinite(dx) || !Float.isFinite(dy) || !warpMouse(offsetX(event), offsetY(event))) {
			return;
		}
		SDLEventQueue.pushMotion(canvasWindowId(), buttonMask, mouseX, mouseY, dx, dy);
	}

	private static int sdlButton(int domButton) {
		return domButton >= 0 && domButton <= 4 ? domButton + 1 : 0;
	}

	private static void onMouseDown(MouseEvent event) {
		if (!active) {
			return;
		}
		event.preventDefault();
		syncMouseModifiers(event);
		int button = sdlButton(event.getButton());
		if (button == 0) {
			return;
		}
		if (!pointerLocked) {
			warpMouse(offsetX(event), offsetY(event));
		}
		buttonMask |= 1 << (button - 1);
		SDLEventQueue.pushButton(true, canvasWindowId(), button, Math.max(1, event.getDetail()), mouseX, mouseY);
	}

	private static void onMouseUp(MouseEvent event) {
		if (!active) {
			return;
		}
		int button = sdlButton(event.getButton());
		int bit = button == 0 ? 0 : 1 << (button - 1);
		if ((buttonMask & bit) == 0) {
			return;
		}
		boolean onCanvas = isTarget(event, canvas);
		if (onCanvas) {
			event.preventDefault();
			if (!pointerLocked) {
				warpMouse(offsetX(event), offsetY(event));
			}
		}
		syncMouseModifiers(event);
		buttonMask &= ~bit;
		SDLEventQueue.pushButton(false, canvasWindowId(), button, Math.max(1, event.getDetail()), mouseX, mouseY);
	}

	private static void onWheel(WheelEvent event) {
		event.preventDefault();
		if (!active) {
			return;
		}
		double unit = event.getDeltaMode() == 0 ? 100.0 : (event.getDeltaMode() == 1 ? 3.0 : 1.0);
		double x = event.getDeltaX() / unit;
		double y = -event.getDeltaY() / unit;
		wheelRemainderX += x;
		wheelRemainderY += y;
		int ix = (int) wheelRemainderX;
		int iy = (int) wheelRemainderY;
		wheelRemainderX -= ix;
		wheelRemainderY -= iy;
		SDLEventQueue.pushWheel(canvasWindowId(), (float) x, (float) y, mouseX, mouseY, ix, iy);
	}

	private static void onMouseEnter(boolean entered) {
		mouseInside = entered;
		if (active && canvasWindowId() != 0) {
			SDLEventQueue.pushWindow(entered ? SDLEvents.SDL_EVENT_WINDOW_MOUSE_ENTER : SDLEvents.SDL_EVENT_WINDOW_MOUSE_LEAVE,
				canvasWindowId(), 0, 0);
		}
	}

	private static void onPointerLockChange() {
		boolean wasLocked = pointerLocked;
		pointerLocked = canvas != null && isPointerLocked(canvas);
		// A gameplay key can request capture and also open an inventory.
		// Chrome may grant that request after the screen released the mouse.
		// Drop the stale grant without synthesizing another Escape on release.
		if (pointerLocked && !relativeMode) {
			pointerLocked = false;
			exitPointerLock();
			return;
		}
		if (pointerLocked && !wasLocked) {
			skipLockedMoves = 1;
			recentMotion = 0f;
			droppedLast = false;
		} else if (wasLocked && !pointerLocked && relativeMode && active && !isTouchInputActive() && now() - realEscapeAt > ESC_GRACE_MS) {
			// The browser dropped the lock while the game still wants it captured: almost always
			// the user pressing Esc, which the browser keeps for itself and never sends to the page.
			// Hand the game that Esc so it opens the pause menu now, instead of needing a second press.
			pushSyntheticEscape();
		}
	}

	// Time of the last synthetic Esc, so a browser that also delivers the real Esc keydown
	// doesn't open and immediately close the pause menu.
	private static double syntheticEscapeAt = -1e9;

	// Time of the last real Esc the game received (e.g. closing chat or the pause menu). The game
	// re-grabs the cursor right away, while Esc is still held, and Chrome cancels that lock as a
	// user exit. That loss is not a new Esc: the game already got this one. So a lock lost within
	// ESC_GRACE_MS of a real Esc is ignored, and re-grabbing waits ESC_RELOCK_DELAY_MS after it.
	private static double realEscapeAt = -1e9;
	private static final double ESC_GRACE_MS = 600;
	private static final double ESC_RELOCK_DELAY_MS = 350;

	@JSBody(params = {"cb", "ms"}, script = "setTimeout(function () { cb(); }, ms);")
	private static native void deferJs(Callback cb, int ms);

	private static void retryLockAfterEscape() {
		if (active && relativeMode && !pointerLocked && canvas != null) {
			requestPointerLock(canvas);
		}
	}

	private static void pushSyntheticEscape() {
		syntheticEscapeAt = now();
		int id = canvasWindowId();
		int keycode = SDLKeymap.keycode(SDLKeymap.SC_ESCAPE);
		SDLEventQueue.pushKey(true, id, SDLKeymap.SC_ESCAPE, keycode, modState(), false);
		SDLEventQueue.pushKey(false, id, SDLKeymap.SC_ESCAPE, keycode, modState(), false);
	}

	@JSBody(script = "return performance.now();")
	private static native double now();

	private static void onTouchInput(int kind, double x, double y) {
		if (!active) {
			return;
		}
		int id = canvasWindowId();
		if (kind == 0) {
			int scancode = SDLKeymap.scancodeForGlfwKey((int) x);
			if (scancode == 0) {
				return;
			}
			boolean down = y != 0;
			setKey(touchDown, scancode, down);
			if (keyDown[scancode] == 0) {
				SDLEventQueue.pushKey(down, id, scancode, SDLKeymap.keycode(scancode), modState(), false);
			}
		} else if (kind == 1) {
			int button = (int) x == 1 ? 3 : 1;
			boolean down = y != 0;
			int bit = 1 << (button - 1);
			buttonMask = down ? buttonMask | bit : buttonMask & ~bit;
			SDLEventQueue.pushButton(down, id, button, 1, mouseX, mouseY);
		} else if (kind == 4) {
			SDLEventQueue.pushText(id, new String(Character.toChars((int) x)));
		} else {
			boolean relative = kind == 3;
			float dx = relative ? (float) x : (float) x - mouseX;
			float dy = relative ? (float) y : (float) y - mouseY;
			if (!Float.isFinite(dx) || !Float.isFinite(dy)) {
				return;
			}
			mouseX = relative ? clamp(mouseX + dx, reportedWidth > 0 ? reportedWidth : cssWidth()) : (float) x;
			mouseY = relative ? clamp(mouseY + dy, reportedHeight > 0 ? reportedHeight : cssHeight()) : (float) y;
			SDLEventQueue.pushMotion(id, buttonMask, mouseX, mouseY, dx, dy);
		}
	}

	private static final String[] CSS_CURSORS = {
		"default", "text", "wait", "crosshair", "progress", "nwse-resize", "nesw-resize", "ew-resize",
		"ns-resize", "move", "not-allowed", "pointer", "nw-resize", "n-resize", "ne-resize", "e-resize",
		"se-resize", "s-resize", "sw-resize", "w-resize",
	};

	static long systemCursor(int id) {
		if (id < 0 || id >= CSS_CURSORS.length) {
			SDLError.set("Parameter 'id' is invalid");
			return 0L;
		}
		return id + 1L;
	}

	static boolean setCursor(long cursor) {
		// Keep SDL's zero-handle refresh, but never truncate a foreign pointer
		// into a valid browser handle (or zero).
		if (cursor < 0L || cursor > Integer.MAX_VALUE) {
			return false;
		}
		return applyCursor(canvas, (int) cursor, -1);
	}

	static long cursor() {
		return cursorHandle();
	}

	static void showCursor(boolean visible) {
		applyCursor(canvas, 0, visible ? 1 : 0);
	}

	// Legacy GLFW callers select a CSS system cursor.
	public static void setCanvasCursor(HTMLCanvasElement target, String cursor) {
		for (int i = 0; i < CSS_CURSORS.length; i++) {
			if (CSS_CURSORS[i].equals(cursor)) {
				applyCursor(target, i + 1, -1);
				return;
			}
		}
		applyCursor(target, 1, -1);
	}

	// Handle 0 and visibility -1 preserve the corresponding shared value.
	// Before the mod bridge loads, SDL can paint system cursors on its own.
	private static boolean applyCursor(HTMLCanvasElement target, int handle, int visibility) {
		if (!updateCursor(target, handle, visibility)) {
			return false;
		}
		if (target != null && !hasCursorBridge()) {
			int index = cursorHandle() - 1;
			String css = !cursorVisible() ? "none"
				: (index >= 0 && index < CSS_CURSORS.length ? CSS_CURSORS[index] : "default");
			paintSystemCursor(target, css);
		}
		return true;
	}

	private static boolean fullscreenWanted;
	private static boolean fullscreenPending;
	private static boolean documentFullscreen;

	private static void onFocus(boolean gained) {
		focused = gained;
		if (!active) {
			return;
		}
		if (gained && pageHidden && !documentHidden()) {
			// Ensure returning from an external auth tab/popup never leaves Window iconified.
			onVisibilityChange();
		}
		if (!gained) {
			resetKeyboard();
			for (int button = 1; button <= 5; button++) {
				int bit = 1 << (button - 1);
				if ((buttonMask & bit) != 0) {
					SDLEventQueue.pushButton(false, canvasWindowId(), button, 1, mouseX, mouseY);
				}
			}
			buttonMask = 0;
		}
		if (canvasWindowId() != 0) {
			SDLEventQueue.pushWindow(gained ? SDLEvents.SDL_EVENT_WINDOW_FOCUS_GAINED : SDLEvents.SDL_EVENT_WINDOW_FOCUS_LOST,
				canvasWindowId(), 0, 0);
		}
	}

	private static void onVisibilityChange() {
		boolean hidden = documentHidden();
		if (hidden == pageHidden) {
			return;
		}
		pageHidden = hidden;
		if (active && canvasWindowId() != 0) {
			SDLEventQueue.pushWindow(hidden ? SDLEvents.SDL_EVENT_WINDOW_MINIMIZED : SDLEvents.SDL_EVENT_WINDOW_RESTORED,
				canvasWindowId(), 0, 0);
			if (!hidden) {
				checkResize();
			}
		}
	}

	static boolean isFullscreen() {
		return documentFullscreen || (fullscreenPending && fullscreenWanted);
	}

	static boolean setFullscreen(boolean fullscreen) {
		fullscreenWanted = fullscreen;
		if (canvas == null) {
			fullscreenPending = false;
			if (fullscreen) {
				SDLError.set("Fullscreen is not available without a canvas");
				return false;
			}
			return true;
		}
		if (fullscreen) {
			if (documentFullscreen) {
				return true;
			}
			if (!requestFullscreen(canvas, SDLBrowser::onFullscreenRefused)) {
				fullscreenWanted = false;
				SDLError.set("The Fullscreen API is not available in this browser");
				return false;
			}
			fullscreenPending = true;
			return true;
		}
		fullscreenPending = false;
		if (documentFullscreen) {
			exitFullscreen();
		}
		return true;
	}

	private static void onFullscreenRefused(String reason) {
		if (!fullscreenPending) {
			return;
		}
		fullscreenPending = false;
		fullscreenWanted = false;
		SDLLog.log(SDLLog.SDL_LOG_CATEGORY_VIDEO, SDLLog.SDL_LOG_PRIORITY_WARN, "Fullscreen request refused: " + reason);
		if (active && canvasWindowId() != 0) {
			SDLEventQueue.pushWindow(SDLEvents.SDL_EVENT_WINDOW_LEAVE_FULLSCREEN, canvasWindowId(), 0, 0);
		}
	}

	private static void onFullscreenChange() {
		boolean next = isDocumentFullscreen();
		if (next == documentFullscreen && !fullscreenPending) {
			return;
		}
		documentFullscreen = next;
		fullscreenPending = false;
		if (!documentFullscreen) {
			fullscreenWanted = false;
		}
		if (active && canvasWindowId() != 0) {
			SDLEventQueue.pushWindow(documentFullscreen ? SDLEvents.SDL_EVENT_WINDOW_ENTER_FULLSCREEN
				: SDLEvents.SDL_EVENT_WINDOW_LEAVE_FULLSCREEN, canvasWindowId(), 0, 0);
		}
		checkResize();
	}

	private static String clipboard = "";

	static String clipboard() {
		return clipboard;
	}

	static boolean setClipboard(String text) {
		clipboard = text == null ? "" : text;
		if (dom) {
			writeSystemClipboard(clipboard);
		}
		return true;
	}

	private static boolean unloadArmed;

	public static void setUnloadPrompt(boolean armed) {
		if (armed != unloadArmed && hasDocument()) {
			unloadArmed = armed;
			armUnloadPrompt(armed);
		}
	}

	@JSFunctor
	interface Callback extends JSObject {
		void run();
	}

	@JSFunctor
	interface Refusal extends JSObject {
		void refused(String reason);
	}

	@JSBody(script = "return typeof document !== 'undefined';")
	private static native boolean hasDocument();

	@JSBody(script = "return typeof document.hasFocus === 'function' ? document.hasFocus() : true;")
	private static native boolean documentHasFocus();

	@JSBody(script = "return !!document.hidden;")
	private static native boolean documentHidden();

	@JSBody(script = "return (window.screen && screen.width) | 0;")
	private static native int screenWidth0();

	@JSBody(script = "return (window.screen && screen.height) | 0;")
	private static native int screenHeight0();

	@JSBody(script = "return window.devicePixelRatio || 1;")
	private static native double devicePixelRatio();

	@JSBody(params = {"event", "target"}, script = "return !!target && event.target === target;")
	private static native boolean isTarget(Event event, JSObject target);

	@JSBody(params = {"old"}, script = "var c = old.cloneNode(false); c.width = old.width; c.height = old.height;"
		+ " old.parentNode.replaceChild(c, old); return c;")
	public static native HTMLCanvasElement cloneAndReplace(HTMLCanvasElement old);

	@JSBody(params = {"canvas", "callback"}, script = "if (!canvas) return;"
		+ " window.__minecraftSdlCheckResize = callback;"
		+ " if (typeof ResizeObserver === 'function') { new ResizeObserver(function () { callback(); }).observe(canvas); }"
		+ " if (window.matchMedia && !window.__sdlDprWatch) {"
		+ "  window.__sdlDprWatch = true;"
		+ "  var watch = function () {"
		+ "   var mq = matchMedia('(resolution: ' + (window.devicePixelRatio || 1) + 'dppx)');"
		+ "   var onChange = function () { mq.removeEventListener('change', onChange); callback(); watch(); };"
		+ "   if (mq.addEventListener) mq.addEventListener('change', onChange);"
		+ "  };"
		+ "  watch();"
		+ " }")
	private static native void observeResize(HTMLCanvasElement canvas, Callback callback);

	@JSBody(params = {"title"}, script = "document.title = title;")
	public static native void setDocumentTitle(String title);

	@JSBody(script = "var root = typeof document !== 'undefined' ? document.documentElement : null;"
		+ " if ((typeof window !== 'undefined' && window.__minecraftTouchActive)"
		+ "  || (root && root.classList && root.classList.contains('tc-touch-on'))) { return true; }"
		+ " if (typeof window !== 'undefined' && window.matchMedia && typeof navigator !== 'undefined'"
		+ "  && navigator.maxTouchPoints > 0 && window.matchMedia('(pointer: coarse)').matches"
		+ "  && !window.matchMedia('(any-pointer: fine)').matches) { return true; }"
		+ " return false;")
	public static native boolean isTouchInputActive();

	@JSBody(params = {"event"}, script = "return !event || event.isTrusted !== false;")
	private static native boolean isTrustedEvent(Event event);

	public static void requestPointerLock(HTMLCanvasElement canvas) {
		if (isTouchInputActive()) {
			return;
		}
		requestPointerLock0(canvas);
	}

	@JSBody(params = {"canvas"}, script = "if (canvas && canvas.isConnected && canvas.requestPointerLock) { try {"
		+ " var plain = function () { try { var q = canvas.requestPointerLock(); if (q && q.catch) { q.catch(function () {}); } } catch (e) {} };"
		+ " var p = canvas.requestPointerLock({ unadjustedMovement: true });"
		+ " if (p && p.catch) { p.catch(function (e) { if (e && e.name === 'NotSupportedError') { plain(); } }); } } catch (e) {} }")
	private static native void requestPointerLock0(HTMLCanvasElement canvas);

	@JSBody(script = "if (document.exitPointerLock) { try { document.exitPointerLock(); } catch (e) {} }")
	public static native void exitPointerLock();

	@JSBody(params = {"canvas"}, script = "return !!canvas && document.pointerLockElement === canvas;")
	public static native boolean isPointerLocked(HTMLCanvasElement canvas);

	@JSBody(params = {"canvas", "refused"}, script = "if (!canvas) return false;"
		+ " var root = typeof document !== 'undefined' ? document.documentElement : null;"
		+ " var target = (root && (root.requestFullscreen || root.webkitRequestFullscreen)) ? root : canvas;"
		+ " var req = target && (target.requestFullscreen || target.webkitRequestFullscreen);"
		+ " if (!req) return false;"
		+ " try { var p = req.call(target);"
		+ "  if (p && p.then) { p.then(null, function (e) { refused(String(e && e.message || e)); }); } }"
		+ " catch (e) { refused(String(e && e.message || e)); }"
		+ " return true;")
	private static native boolean requestFullscreen(HTMLCanvasElement canvas, Refusal refused);

	public static void requestFullscreen(HTMLCanvasElement canvas) {
		requestFullscreen(canvas, reason -> { });
	}

	@JSBody(script = "var exit = document.exitFullscreen || document.webkitExitFullscreen;"
		+ " if ((document.fullscreenElement || document.webkitFullscreenElement) && exit) { try {"
		+ " var p = exit.call(document); if (p && p.catch) { p.catch(function () {}); } } catch (e) {} }")
	public static native void exitFullscreen();

	@JSBody(script = "return !!(document.fullscreenElement || document.webkitFullscreenElement);")
	public static native boolean isDocumentFullscreen();

	@JSBody(params = {"w", "h", "oldW", "oldH", "newW", "newH"}, script =
		"console.warn('[sdl-web] repaired canvas aspect css=' + w + 'x' + h + ' backing=' + oldW + 'x' + oldH + ' -> ' + newW + 'x' + newH);")
	private static native void warnAspectRepair(int w, int h, int oldW, int oldH, int newW, int newH);

	@JSBody(params = {"canvas", "highDensity"}, script = "if (!canvas || canvas.clientWidth <= 0 || canvas.clientHeight <= 0) return;"
		+ " var r = highDensity ? (window.devicePixelRatio || 1) : 1;"
		+ " if (highDensity && typeof window.__minecraftWebPixelRatio === 'function') { r = window.__minecraftWebPixelRatio(canvas) || r; }"
		+ " else if (r > 2 && window.matchMedia && matchMedia('(pointer: coarse)').matches) { r = 2; }"
		+ " var w = Math.max(1, Math.round(canvas.clientWidth * r) | 0), h = Math.max(1, Math.round(canvas.clientHeight * r) | 0);"
		+ " if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }")
	public static native void syncCanvasBackingStore(HTMLCanvasElement canvas, boolean highDensity);

	@JSBody(script = "var p = (navigator.userAgentData && navigator.userAgentData.platform) || navigator.platform || '';"
		+ " return /mac/i.test(p) && !(navigator.maxTouchPoints > 1);")
	public static native boolean isMacHost();

	@JSBody(params = {"canvas", "handle", "visibility"}, script = "var c = window.__mcWebCursor;"
		+ "if (c && c.update) return c.update(handle, visibility, canvas);"
		+ "if (handle < 0 || handle > 20) return false;"
		+ "if (!c) c = window.__mcWebCursor = { handle: 1, visible: true };"
		+ "if (handle) c.handle = handle;"
		+ "if (visibility >= 0) c.visible = !!visibility;"
		+ "return true;")
	private static native boolean updateCursor(HTMLCanvasElement canvas, int handle, int visibility);

	@JSBody(script = "var c = window.__mcWebCursor; return !!(c && c.update);")
	private static native boolean hasCursorBridge();

	@JSBody(script = "var c = window.__mcWebCursor; return c ? c.handle : 1;")
	private static native int cursorHandle();

	@JSBody(script = "var c = window.__mcWebCursor; return !c || c.visible;")
	static native boolean cursorVisible();

	@JSBody(params = {"canvas", "cursor"}, script = "canvas.style.cursor = cursor;")
	private static native void paintSystemCursor(HTMLCanvasElement canvas, String cursor);

	@JSBody(params = {"event"}, script = "return (event.clipboardData && event.clipboardData.getData('text/plain')) || '';")
	public static native String readPasteText(Event event);

	@JSBody(params = {"armed"}, script = "window.__minecraftUnloadArmed = !!armed;"
		+ "if (!window.__minecraftUnloadHooked) {"
		+ "  window.__minecraftUnloadHooked = true;"
		+ "  window.addEventListener('beforeunload', function (e) {"
		+ "    if (window.__minecraftUnloadArmed) { e.preventDefault(); e.returnValue = ''; }"
		+ "  });"
		+ "}")
	public static native void armUnloadPrompt(boolean armed);

	@JSBody(params = {"canvas", "enabled"}, script = "if (typeof window !== 'undefined' && window.MinecraftWeb"
		+ " && window.MinecraftWeb.setGameInput) { window.MinecraftWeb.setGameInput(canvas, enabled); }")
	public static native void setGameInput(HTMLCanvasElement canvas, boolean enabled);

	@JSBody(params = {"text"}, script = "if (!navigator.clipboard) {"
		+ "  console.info('[sdl-web] no navigator.clipboard (insecure origin?); system clipboard not written');"
		+ "  return;"
		+ "}"
		+ "try { navigator.clipboard.writeText(text).catch(function (e) {"
		+ "  console.info('[sdl-web] clipboard write refused: ' + e);"
		+ "}); } catch (e) { console.info('[sdl-web] clipboard write threw: ' + e); }")
	public static native void writeSystemClipboard(String text);

	@JSBody(params = {"url"}, script = "try {"
		+ " var activeGesture = !!(navigator.userActivation && navigator.userActivation.isActive);"
		+ " var w = window.open(url, '_blank', 'noopener,noreferrer');"
		+ " if (w) { try { w.opener = null; } catch (e) {} return true; }"
		+ " if (activeGesture) { return true; }"
		+ " var a = document.createElement('a');"
		+ " a.href = url; a.target = '_blank'; a.rel = 'noopener noreferrer'; a.style.display = 'none';"
		+ " (document.body || document.documentElement).appendChild(a); a.click();"
		+ " if (a.parentNode) { a.parentNode.removeChild(a); }"
		+ " return true;"
		+ " } catch (e) {} return false;")
	static native boolean openWindow(String url);

	@JSBody(params = {"error", "title", "message"}, script = "if (error) { console.error('[' + title + '] ' + message); }"
		+ " else { console.warn('[' + title + '] ' + message); }")
	static native void consoleMessage(boolean error, String title, String message);
}
