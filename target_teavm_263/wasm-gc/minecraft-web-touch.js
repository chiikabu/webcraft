// minecraft-web by chiikabu (https://github.com/chiikabu)

(function () {
	"use strict";

	var T = window.MinecraftWeb = window.MinecraftWeb || {};
	var forced = /[?&]touch=1(?:&|$)/.test(location.search);
	if (!forced && !(navigator.maxTouchPoints > 0)) { return; }

	var HOLD_MS = 280;
	var MOVE_SLOP = 10;

	var root, pad, playing = false, shown = false;
	var cachedCanvas = null;
	var canvas = function () {
		if (cachedCanvas && cachedCanvas.isConnected) { return cachedCanvas; }
		cachedCanvas = document.getElementById("game_frame");
		return cachedCanvas;
	};
	var DIRS = ["forward", "back", "left", "right"];

	var KEYS = {
		forward: ["KeyW", "w"], left: ["KeyA", "a"], back: ["KeyS", "s"], right: ["KeyD", "d"],
		jump: ["Space", " "], sneak: ["ShiftLeft", "Shift"], inventory: ["KeyE", "e"],
		chat: ["KeyT", "t"],
		pause: ["Escape", "Escape"]
	};
	var down = {};

	function key(name, isDown) {
		var k = KEYS[name];
		if (!k || !!down[name] === isDown) { return; }
		down[name] = isDown;
		document.dispatchEvent(new KeyboardEvent(isDown ? "keydown" : "keyup", { code: k[0], key: k[1], bubbles: true, cancelable: true }));
	}
	function tapKey(name) { key(name, true); setTimeout(function () { key(name, false); }, 60); }

	function openChat() {
		tapKey("chat");
		T.openKeyboard(true);
	}

	function mouse(button, isDown) {
		var c = canvas();
		if (c) { c.dispatchEvent(new MouseEvent(isDown ? "mousedown" : "mouseup", { button: button, bubbles: true, cancelable: true })); }
	}

	var resetPad = function () {};
	var resetPress = function () {};
	function releaseAll() {
		resetPad();
		resetPress();
		var ks = Object.keys(down);
		for (var i = 0; i < ks.length; i++) {
			var name = ks[i];
			if (down[name] && name !== "sneak") { key(name, false); }
		}
		if (breaking) { mouse(0, false); breaking = false; }
		setDiagonals(false);
	}

	function svgNode(tag, attrs) {
		var node = document.createElementNS("http://www.w3.org/2000/svg", tag);
		Object.keys(attrs).forEach(function (name) { node.setAttribute(name, attrs[name]); });
		return node;
	}

	function icon(shapes, cls) {
		var svg = svgNode("svg", { viewBox: "0 0 16 16", "aria-hidden": "true" });
		if (cls) { svg.setAttribute("class", cls); }
		if (typeof shapes === "string") { svg.appendChild(svgNode("path", { d: shapes })); }
		else { shapes.forEach(function (shape) { svg.appendChild(shape); }); }
		return svg;
	}

	function btn(cls, label, glyph, alternate) {
		var b = T.el("button", { class: "tc-t " + cls, "aria-label": label, type: "button" });
		b.appendChild(glyph);
		if (alternate) { b.appendChild(alternate); }
		return b;
	}

	function holdable(b, onDown, onUp) {
		b.addEventListener("pointerdown", function (e) {
			e.preventDefault();
			try { b.setPointerCapture(e.pointerId); } catch (x) {}
			b.classList.add("on");
			onDown(e);
		});
		var up = function (e) {
			if (!b.classList.contains("on")) { return; }
			b.classList.remove("on");
			onUp(e);
		};
		b.addEventListener("pointerup", up);
		b.addEventListener("pointercancel", up);
		b.addEventListener("lostpointercapture", up);
	}

	function tappable(b, fn) {
		b.addEventListener("pointerdown", function (e) { e.preventDefault(); b.classList.add("on"); });
		b.addEventListener("pointerup", function (e) { e.preventDefault(); b.classList.remove("on"); fn(); });
		b.addEventListener("pointercancel", function () { b.classList.remove("on"); });
	}

	var diagonals = [];
	function setDiagonals(on) {
		for (var i = 0; i < diagonals.length; i++) { diagonals[i].hidden = !on; }
	}

	function build() {
		root = T.el("div", { id: "tc-touch", "aria-label": "Phone controls" });

		pad = T.el("div", { class: "tc-pad" });
		var cells = [
			["ul", "Forward left", ["forward", "left"], -45], ["up", "Forward", ["forward"], 0], ["ur", "Forward right", ["forward", "right"], 45],
			["lt", "Left", ["left"], -90], ["mid", "Sneak", [], 0], ["rt", "Right", ["right"], 90],
			null, ["dn", "Back", ["back"], 180], null
		];
		var nodes = cells.map(function (c) {
			if (!c) { return pad.appendChild(T.el("span")); }
			var b = c[0] === "mid"
				? btn("tc-sneak", "Sneak", icon([svgNode("rect", { x: 4, y: 4, width: 8, height: 8, rx: 1 })]))
				: btn("tc-dir tc-" + c[0], c[1], icon("M8 3 14 11H2z"));
			if (c[0] !== "mid") { b.firstChild.style.transform = "rotate(" + c[3] + "deg)"; }
			if (c[0] === "ul" || c[0] === "ur") { b.hidden = true; diagonals.push(b); }
			b.tabIndex = -1;
			return pad.appendChild(b);
		});
		var padFinger = null, active = -1, padRect = null;
		function cellAt(e) {
			var r = padRect || (padRect = pad.getBoundingClientRect());
			var col = Math.floor((e.clientX - r.left) / (r.width / 3));
			var row = Math.floor((e.clientY - r.top) / (r.height / 3));
			if (col < 0 || col > 2 || row < 0 || row > 2) { return -1; }
			var i = row * 3 + col;
			if (!cells[i]) { return -1; }
			if ((i === 0 || i === 2) && active !== 1 && active !== 0 && active !== 2) { return 1; }
			return i;
		}
		function select(i) {
			if (i === active) { return; }
			var want = i >= 0 ? cells[i][2] : null;
			for (var di = 0; di < 4; di++) {
				var k = DIRS[di];
				key(k, !!want && want.indexOf(k) >= 0);
			}
			if (active >= 0) { nodes[active].classList.remove("on"); }
			if (i >= 0 && i !== 4) { nodes[i].classList.add("on"); }
			active = i;
			setDiagonals(i === 0 || i === 1 || i === 2);
		}
		pad.addEventListener("pointerdown", function (e) {
			e.preventDefault();
			if (padFinger !== null) { return; }
			padRect = pad.getBoundingClientRect();
			var i = cellAt(e);
			if (i === 4) {
				key("sneak", !down.sneak);
				nodes[4].classList.toggle("latched", !!down.sneak);
				return;
			}
			padFinger = e.pointerId;
			try { pad.setPointerCapture(e.pointerId); } catch (x) {}
			select(i);
		});
		pad.addEventListener("pointermove", function (e) {
			if (e.pointerId !== padFinger) { return; }
			e.preventDefault();
			var i = cellAt(e);
			select(i === 4 ? -1 : i);
		});
		var padUp = function (e) {
			if (e.pointerId !== padFinger) { return; }
			padFinger = null;
			padRect = null;
			select(-1);
		};
		pad.addEventListener("pointerup", padUp);
		pad.addEventListener("pointercancel", padUp);
		pad.addEventListener("lostpointercapture", padUp);
		resetPad = function () { padFinger = null; padRect = null; select(-1); };
		root.appendChild(pad);

		var jump = btn("tc-jump", "Jump", icon("M8 2 14 9H10v5H6V9H2z"));
		holdable(jump, function () { key("jump", true); }, function () { key("jump", false); });
		root.appendChild(jump);

		var top = T.el("div", { class: "tc-top" });
		var pause = btn("tc-small-btn tc-esc", "Pause or back",
			icon([svgNode("rect", { x: 4, y: 3, width: 3, height: 10 }),
				svgNode("rect", { x: 9, y: 3, width: 3, height: 10 })], "tc-when-playing"),
			icon("M7 3 2 8l5 5V10h7V6H7z", "tc-when-menu"));
		tappable(pause, function () { tapKey("pause"); });
		var chat = btn("tc-small-btn", "Chat", icon("M2 3h12v8H7l-3 3v-3H2z"));
		tappable(chat, openChat);
		top.appendChild(pause);
		top.appendChild(chat);
		root.appendChild(top);

		var inv = btn("tc-inv", "Inventory", icon([3, 8, 13].map(function (x) {
			return svgNode("circle", { cx: x, cy: 8, r: 1.6 });
		})));
		tappable(inv, function () { tapKey("inventory"); });
		root.appendChild(inv);

		var hotbar = T.el("div", { class: "tc-hotbar", "aria-label": "Hotbar" });
		hotbar.addEventListener("pointerdown", function (e) {
			e.preventDefault();
			var r = hotbar.getBoundingClientRect();
			var slot = Math.max(0, Math.min(8, Math.floor((e.clientX - r.left) / (r.width / 9))));
			var code = "Digit" + (slot + 1);
			document.dispatchEvent(new KeyboardEvent("keydown", { code: code, key: String(slot + 1), bubbles: true }));
			document.dispatchEvent(new KeyboardEvent("keyup", { code: code, key: String(slot + 1), bubbles: true }));
		});
		root.appendChild(hotbar);
		var lastW = -1, lastH = -1, lastUnit = -1;
		T.layoutHotbar = function () {
			padRect = null;
			var c = canvas();
			if (!c) { return; }
			var w = c.clientWidth, h = c.clientHeight;
			var unit = T.guiUnit(w, h);
			if (w === lastW && h === lastH && unit === lastUnit) { return; }
			lastW = w; lastH = h; lastUnit = unit;
			hotbar.style.width = (182 * unit) + "px";
			hotbar.style.height = (22 * unit) + "px";
			inv.style.left = "calc(50% + " + (91 * unit + 6) + "px)";
			inv.style.height = inv.style.width = Math.max(30, 22 * unit) + "px";
		};
		window.addEventListener("resize", T.layoutHotbar);
		window.addEventListener("orientationchange", T.layoutHotbar);
		document.addEventListener("fullscreenchange", T.layoutHotbar);
		document.addEventListener("webkitfullscreenchange", T.layoutHotbar);
		T.layoutHotbar();

		var kb = btn("tc-small-btn tc-kb", "Keyboard", icon("M1 4h14v8H1zM3 6v1h1V6zm2 0v1h1V6zm2 0v1h1V6zm2 0v1h1V6zm2 0v1h1V6zM4 9v1h8V9z"));
		tappable(kb, function () { T.openKeyboard(false); });
		root.appendChild(kb);

		var rotate = T.el("div", { class: "tc-rotate", text: "Turn your phone sideways to play" });
		root.appendChild(rotate);

		document.body.appendChild(root);
		setPlaying(playing);
	}

	var breaking = false;
	var gameViewAttached = false;
	var gameViewDown = null, gameViewMove = null, gameViewEnd = null;
	var CAPTURE_PASSIVE = { capture: true, passive: true };
	function attachGameViewWatch() {
		if (gameViewAttached) { return; }
		gameViewAttached = true;
		var press = null;
		gameViewDown = function (e) {
			if (!playing || !shown || e.pointerType !== "touch" || e.target !== canvas()) { return; }
			if (press) { return; }
			press = { id: e.pointerId, x: e.clientX, y: e.clientY, moved: false };
			press.timer = setTimeout(function () {
				if (press && !press.moved) { breaking = true; mouse(0, true); }
			}, HOLD_MS);
		};
		gameViewMove = function (e) {
			if (!press || e.pointerId !== press.id) { return; }
			if (Math.abs(e.clientX - press.x) + Math.abs(e.clientY - press.y) > MOVE_SLOP) { press.moved = true; }
		};
		gameViewEnd = function (e) {
			if (!press || e.pointerId !== press.id) { return; }
			clearTimeout(press.timer);
			if (breaking) { mouse(0, false); breaking = false; }
			else if (!press.moved && e.type === "pointerup") { mouse(2, true); setTimeout(function () { mouse(2, false); }, 50); }
			press = null;
		};
		resetPress = function () {
			if (!press) { return; }
			clearTimeout(press.timer);
			press = null;
		};
		document.addEventListener("pointerdown", gameViewDown, CAPTURE_PASSIVE);
		document.addEventListener("pointermove", gameViewMove, CAPTURE_PASSIVE);
		document.addEventListener("pointerup", gameViewEnd, CAPTURE_PASSIVE);
		document.addEventListener("pointercancel", gameViewEnd, CAPTURE_PASSIVE);
	}
	function detachGameViewWatch() {
		if (!gameViewAttached) { return; }
		gameViewAttached = false;
		resetPress();
		if (gameViewDown) { document.removeEventListener("pointerdown", gameViewDown, CAPTURE_PASSIVE); gameViewDown = null; }
		if (gameViewMove) { document.removeEventListener("pointermove", gameViewMove, CAPTURE_PASSIVE); gameViewMove = null; }
		if (gameViewEnd) {
			document.removeEventListener("pointerup", gameViewEnd, CAPTURE_PASSIVE);
			document.removeEventListener("pointercancel", gameViewEnd, CAPTURE_PASSIVE);
			gameViewEnd = null;
		}
	}

	function setPlaying(value) {
		if (playing !== value) { releaseAll(); }
		playing = value;
		T.touchPlaying = shown && value;
		if (root) { root.classList.toggle("playing", value); }
		T.emit && T.emit("touchmode", value);
	}

	function followEngineMode() {
		var forward = document.querySelector('[aria-label="Touch controls"] > button[aria-label="Forward"]');
		if (!forward) { return false; }
		var read = function () { setPlaying(forward.style.display !== "none"); };
		new MutationObserver(read).observe(forward, { attributes: true, attributeFilter: ["style"] });
		read();
		return true;
	}

	var onFirstTouch = null;
	var onMouseHide = null;
	var modeFollowStarted = false;

	function hide() {
		if (!shown || forced) { return; }
		shown = false;
		detachGameViewWatch();
		releaseAll();
		T.touchPlaying = false;
		window.__minecraftTouchActive = false;
		document.documentElement.classList.remove("tc-touch-on");
		if (onMouseHide) {
			document.removeEventListener("pointerdown", onMouseHide, true);
			onMouseHide = null;
		}
		if (!onFirstTouch) {
			onFirstTouch = function (e) { if (e.pointerType === "touch") { show(); } };
			document.addEventListener("pointerdown", onFirstTouch, true);
		}
	}

	function show() {
		if (shown) { return; }
		shown = true;
		window.__minecraftTouchActive = true;
		if (document.pointerLockElement && document.exitPointerLock) {
			try { document.exitPointerLock(); } catch (e) {}
		}
		if (onFirstTouch) {
			document.removeEventListener("pointerdown", onFirstTouch, true);
			onFirstTouch = null;
		}
		if (!forced && !onMouseHide) {
			onMouseHide = function (e) { if (e.pointerType === "mouse") { hide(); } };
			document.addEventListener("pointerdown", onMouseHide, true);
		}
		document.documentElement.classList.add("tc-touch-on");
		if (!root) { build(); }
		attachGameViewWatch();
		T.touchPlaying = shown && playing;
		if (!modeFollowStarted) {
			modeFollowStarted = true;
			if (!followEngineMode()) {
				var following = false;
				var onFallbackStatus = function () { if (!following) { setPlaying(!!T.inWorld && T.screen === "-"); } };
				if (T.on) { T.on("status", onFallbackStatus); }
				var tries = 0, timer = setInterval(function () {
					if (followEngineMode()) {
						following = true;
						clearInterval(timer);
						if (T.off) { T.off("status", onFallbackStatus); }
					} else if (++tries > 120) {
						clearInterval(timer);
					}
				}, 500);
			}
		}
	}

	T.ready(function () {
		if (forced) { show(); }
		else {
			onFirstTouch = function (e) { if (e.pointerType === "touch") { show(); } };
			document.addEventListener("pointerdown", onFirstTouch, true);
		}
		window.addEventListener("blur", releaseAll);
		document.addEventListener("visibilitychange", function () { if (document.hidden) { releaseAll(); } });
	});
})();
