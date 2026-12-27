// minecraft-web by chiikabu (https://github.com/chiikabu)

(function () {
	"use strict";

	var T = window.MinecraftWeb = window.MinecraftWeb || {};
	var forced = /[?&]touch=1(?:&|$)/.test(location.search);
	if (!forced && !(navigator.maxTouchPoints > 0)) { return; }

	var HOLD_MS = 280;
	var MOVE_SLOP = 10;
	var JOY_DEADZONE = 0.2;
	var STORE_KEY = "webcraft.touch.settings.v1";

	var DEFAULT_SETTINGS = {
		mode: "dpad",       // "dpad" | "joystick"
		size: "m",          // "s" | "m" | "l"
		opacity: "m",       // "l" (40%) | "m" (65%) | "h" (85%)
		canvasTap: true,    // allow tap=use / hold=break on canvas
		extras: false       // show extra PC keys (Pick, Drop, Swap)
	};

	var SIZE_SCALES = { s: "0.84", m: "1", l: "1.18" };
	var OPACITY_VALS = { l: "0.38", m: "0.58", h: "0.78" };

	function loadSettings() {
		var out = {
			mode: DEFAULT_SETTINGS.mode,
			size: DEFAULT_SETTINGS.size,
			opacity: DEFAULT_SETTINGS.opacity,
			canvasTap: DEFAULT_SETTINGS.canvasTap,
			extras: DEFAULT_SETTINGS.extras
		};
		try {
			var raw = window.localStorage && window.localStorage.getItem(STORE_KEY);
			if (!raw) { return out; }
			var parsed = JSON.parse(raw);
			if (parsed && typeof parsed === "object") {
				if (parsed.mode === "dpad" || parsed.mode === "joystick") { out.mode = parsed.mode; }
				if (parsed.size === "s" || parsed.size === "m" || parsed.size === "l") { out.size = parsed.size; }
				if (parsed.opacity === "l" || parsed.opacity === "m" || parsed.opacity === "h") { out.opacity = parsed.opacity; }
				if (typeof parsed.canvasTap === "boolean") { out.canvasTap = parsed.canvasTap; }
				if (typeof parsed.extras === "boolean") { out.extras = parsed.extras; }
			}
		} catch (e) {}
		return out;
	}

	function saveSettings() {
		try {
			if (window.localStorage) {
				window.localStorage.setItem(STORE_KEY, JSON.stringify(settings));
			}
		} catch (e) {}
	}

	var settings = loadSettings();
	T.getTouchSettings = function () {
		return {
			mode: settings.mode,
			size: settings.size,
			opacity: settings.opacity,
			canvasTap: settings.canvasTap,
			extras: settings.extras
		};
	};

	var root, pad, joy, joyKnob, settingsPanel, settingsBtn;
	var sneakBtns = [], sprintBtn = null;
	var playing = false, shown = false, menuVisible = false;
	var cachedCanvas = null;
	var canvas = function () {
		if (cachedCanvas && cachedCanvas.isConnected) { return cachedCanvas; }
		cachedCanvas = document.getElementById("game_frame");
		return cachedCanvas;
	};
	var DIRS = ["forward", "back", "left", "right"];

	var KEYS = {
		forward: ["KeyW", "w"], left: ["KeyA", "a"], back: ["KeyS", "s"], right: ["KeyD", "d"],
		jump: ["Space", " "], sneak: ["ShiftLeft", "Shift"], sprint: ["ControlLeft", "Control"],
		inventory: ["KeyE", "e"], chat: ["KeyT", "t"], pause: ["Escape", "Escape"],
		perspective: ["F5", "F5"], drop: ["KeyQ", "q"], swap: ["KeyF", "f"]
	};
	var down = {};
	var mouseDown = {};

	function key(name, isDown) {
		var k = KEYS[name];
		if (!k || !!down[name] === isDown) { return; }
		down[name] = isDown;
		document.dispatchEvent(new KeyboardEvent(isDown ? "keydown" : "keyup", { code: k[0], key: k[1], bubbles: true, cancelable: true }));
	}
	function tapKey(name) {
		key(name, true);
		setTimeout(function () { key(name, false); }, 60);
	}

	function openChat() {
		setSettingsOpen(false);
		tapKey("chat");
		T.openKeyboard(true);
	}

	function mouse(button, isDown) {
		var c = canvas();
		if (isDown) { mouseDown[button] = true; }
		else { delete mouseDown[button]; }
		if (!c) { return; }
		var opts = { button: button, bubbles: true, cancelable: true };
		if (typeof c.getBoundingClientRect === "function") {
			var r = c.getBoundingClientRect();
			if (r && r.width > 0 && r.height > 0) {
				opts.clientX = r.left + r.width / 2;
				opts.clientY = r.top + r.height / 2;
			}
		}
		c.dispatchEvent(new MouseEvent(isDown ? "mousedown" : "mouseup", opts));
	}

	function tapMouse(button) {
		mouse(button, true);
		setTimeout(function () { mouse(button, false); }, 50);
	}

	function syncLatchUI() {
		var sn = !!down.sneak;
		for (var i = 0; i < sneakBtns.length; i++) {
			sneakBtns[i].classList.toggle("latched", sn);
			sneakBtns[i].setAttribute("aria-pressed", sn ? "true" : "false");
		}
		if (sprintBtn) {
			var sp = !!down.sprint;
			sprintBtn.classList.toggle("latched", sp);
			sprintBtn.setAttribute("aria-pressed", sp ? "true" : "false");
		}
	}

	function toggleSneak() {
		var next = !down.sneak;
		if (next && down.sprint) { key("sprint", false); }
		key("sneak", next);
		syncLatchUI();
	}

	function toggleSprint() {
		var next = !down.sprint;
		if (next && down.sneak) { key("sneak", false); }
		key("sprint", next);
		syncLatchUI();
	}

	var resetPad = function () {};
	var resetJoy = function () {};
	var resetPress = function () {};
	var resetActions = [];
	function releaseAll(includeToggles) {
		resetPad();
		resetJoy();
		resetPress();
		for (var ai = 0; ai < resetActions.length; ai++) { resetActions[ai](); }
		var ks = Object.keys(down);
		for (var i = 0; i < ks.length; i++) {
			var name = ks[i];
			if (!down[name]) { continue; }
			if (!includeToggles && (name === "sneak" || name === "sprint")) { continue; }
			key(name, false);
		}
		var ms = Object.keys(mouseDown);
		for (var mi = 0; mi < ms.length; mi++) {
			var mb = Number(ms[mi]);
			if (mouseDown[mb]) { mouse(mb, false); }
		}
		if (breaking) { mouse(0, false); breaking = false; }
		setDiagonals("none");
		syncLatchUI();
	}

	function svgNode(tag, attrs) {
		var node = document.createElementNS("http://www.w3.org/2000/svg", tag);
		Object.keys(attrs).forEach(function (name) { node.setAttribute(name, attrs[name]); });
		return node;
	}

	function pixelIcon(rects, cls) {
		var svg = svgNode("svg", { viewBox: "0 0 16 16", "aria-hidden": "true", "shape-rendering": "crispEdges" });
		if (cls) { svg.setAttribute("class", cls); }
		for (var i = 0; i < rects.length; i++) {
			var r = rects[i];
			if (typeof r === "string") {
				svg.appendChild(svgNode("path", { d: r }));
			} else {
				svg.appendChild(svgNode("rect", r));
			}
		}
		return svg;
	}

	function icon(shapes, cls) {
		var svg = svgNode("svg", { viewBox: "0 0 16 16", "aria-hidden": "true", "shape-rendering": "crispEdges" });
		if (cls) { svg.setAttribute("class", cls); }
		if (typeof shapes === "string") { svg.appendChild(svgNode("path", { d: shapes })); }
		else { shapes.forEach(function (shape) { svg.appendChild(shape); }); }
		return svg;
	}

	function btn(cls, label, glyph, alternate) {
		var b = T.el("button", { class: "tc-t " + cls, "aria-label": label, type: "button" });
		b.tabIndex = -1;
		b.appendChild(glyph);
		if (alternate) { b.appendChild(alternate); }
		return b;
	}

	function holdable(b, onDown, onUp) {
		var activeId = null;
		function release() {
			if (activeId === null) { return; }
			activeId = null;
			b.classList.remove("on");
			onUp();
		}
		b.addEventListener("pointerdown", function (e) {
			if (e.pointerType !== "touch" && !forced) { return; }
			e.preventDefault();
			e.stopPropagation();
			if (activeId !== null) { return; }
			activeId = e.pointerId;
			try { b.setPointerCapture(e.pointerId); } catch (x) {}
			b.classList.add("on");
			onDown(e);
		});
		var up = function (e) {
			if (e.pointerId !== activeId) { return; }
			e.preventDefault();
			release();
		};
		b.addEventListener("pointerup", up);
		b.addEventListener("pointercancel", up);
		b.addEventListener("lostpointercapture", up);
		resetActions.push(release);
	}

	function tappable(b, fn) {
		var activeId = null;
		function clear() {
			activeId = null;
			b.classList.remove("on");
		}
		b.addEventListener("pointerdown", function (e) {
			e.preventDefault();
			e.stopPropagation();
			activeId = e.pointerId;
			b.classList.add("on");
		});
		b.addEventListener("pointerup", function (e) {
			if (e.pointerId !== activeId) { return; }
			e.preventDefault();
			e.stopPropagation();
			clear();
			fn();
		});
		b.addEventListener("pointercancel", clear);
		resetActions.push(clear);
	}

	var upperDiagonals = [], lowerDiagonals = [];
	function setDiagonals(which) {
		var showUp = which === "up" || which === "all";
		var showDn = which === "down" || which === "all";
		for (var i = 0; i < upperDiagonals.length; i++) { upperDiagonals[i].hidden = !showUp; }
		for (var j = 0; j < lowerDiagonals.length; j++) { lowerDiagonals[j].hidden = !showDn; }
	}

	function applyDirs(want) {
		for (var di = 0; di < 4; di++) {
			var k = DIRS[di];
			key(k, !!want && want.indexOf(k) >= 0);
		}
	}

	function setSettingsOpen(open) {
		menuVisible = !!open;
		if (settingsPanel) { settingsPanel.hidden = !menuVisible; }
		if (settingsBtn) {
			settingsBtn.classList.toggle("on", menuVisible);
			settingsBtn.setAttribute("aria-expanded", menuVisible ? "true" : "false");
		}
	}

	function applySettings() {
		if (!root) { return; }
		root.setAttribute("data-move-mode", settings.mode);
		root.setAttribute("data-extras", settings.extras ? "1" : "0");
		if (root.style && typeof root.style.setProperty === "function") {
			root.style.setProperty("--tc-scale", SIZE_SCALES[settings.size] || "1");
			root.style.setProperty("--tc-alpha", OPACITY_VALS[settings.opacity] || "0.58");
		}
		if (settings.mode === "dpad") { resetJoy(); }
		else { resetPad(); }
		if (T.layoutHotbar) { T.layoutHotbar(); }
		syncSettingsPanel();
	}

	var optionButtons = [];
	function syncSettingsPanel() {
		for (var i = 0; i < optionButtons.length; i++) {
			var item = optionButtons[i];
			var on = settings[item.key] === item.val;
			item.el.classList.toggle("active", on);
			item.el.setAttribute("aria-pressed", on ? "true" : "false");
		}
	}

	function makeOptionRow(label, optKey, choices) {
		var row = T.el("div", { class: "tc-opt-row" });
		row.appendChild(T.el("span", { class: "tc-opt-label", text: label }));
		var group = T.el("div", { class: "tc-opt-group" });
		for (var i = 0; i < choices.length; i++) {
			(function (choice) {
				var b = T.el("button", { class: "tc-opt-btn", type: "button", text: choice.label });
				b.tabIndex = -1;
				tappable(b, function () {
					settings[optKey] = choice.val;
					saveSettings();
					applySettings();
				});
				optionButtons.push({ key: optKey, val: choice.val, el: b });
				group.appendChild(b);
			})(choices[i]);
		}
		row.appendChild(group);
		return row;
	}

	function buildSettingsPanel() {
		var panel = T.el("div", { class: "tc-settings", role: "dialog", "aria-label": "Touch control settings" });
		panel.hidden = true;
		panel.addEventListener("pointerdown", function (e) { e.stopPropagation(); });
		panel.appendChild(T.el("div", { class: "tc-settings-title", text: "Touch Controls" }));
		panel.appendChild(makeOptionRow("Move", "mode", [
			{ label: "D-pad", val: "dpad" },
			{ label: "Joystick", val: "joystick" }
		]));
		panel.appendChild(makeOptionRow("Size", "size", [
			{ label: "S", val: "s" },
			{ label: "M", val: "m" },
			{ label: "L", val: "l" }
		]));
		panel.appendChild(makeOptionRow("Opacity", "opacity", [
			{ label: "40%", val: "l" },
			{ label: "65%", val: "m" },
			{ label: "85%", val: "h" }
		]));
		panel.appendChild(makeOptionRow("Canvas tap", "canvasTap", [
			{ label: "On", val: true },
			{ label: "Off", val: false }
		]));
		panel.appendChild(makeOptionRow("Extra keys", "extras", [
			{ label: "Hide", val: false },
			{ label: "Show", val: true }
		]));
		return panel;
	}

	// Original pixel-style SVG glyphs (no Mojang/wiki images copied)
	function arrowGlyph(deg, isDiag) {
		var g = isDiag
			? pixelIcon(["M3 3h8v2H6.4l5.1 5.1-1.4 1.4L5 6.4V11H3z"])
			: pixelIcon(["M8 3L14 10H10.5V13H5.5V10H2z"]);
		if (deg && g.style) { g.style.transform = "rotate(" + deg + "deg)"; }
		return g;
	}
	function sneakGlyph() {
		return pixelIcon([
			{ x: 6, y: 2, width: 4, height: 3 },
			{ x: 5, y: 6, width: 6, height: 4 },
			{ x: 4, y: 10, width: 3, height: 3 },
			{ x: 9, y: 10, width: 3, height: 3 }
		]);
	}
	function sprintGlyph() {
		return pixelIcon([
			"M2 4l4 4-4 4h2.5l4-4-4-4z",
			"M8 4l4 4-4 4h2.5l4-4-4-4z"
		]);
	}
	function jumpGlyph() {
		return pixelIcon(["M8 2L14 8.5H10.2V14H5.8V8.5H2z"]);
	}
	function attackGlyph() {
		return pixelIcon([
			"M12 2h2v2l-5.5 5.5-2-2L12 2z",
			"M4.5 9.5l2 2-1 1-1.5 1.5-2-2 1.5-1.5 1-1z",
			"M5.5 7.5l3 3-1 1-3-3 1-1z"
		]);
	}
	function useGlyph() {
		return pixelIcon([
			{ x: 3, y: 3, width: 10, height: 2 },
			{ x: 3, y: 11, width: 10, height: 2 },
			{ x: 3, y: 5, width: 2, height: 6 },
			{ x: 11, y: 5, width: 2, height: 6 },
			{ x: 7, y: 5.5, width: 2, height: 5 },
			{ x: 5.5, y: 7, width: 5, height: 2 }
		]);
	}
	function pickGlyph() {
		return pixelIcon([
			"M11.5 2l2.5 2.5-2 2 1 1-1.5 1.5-4.5-4.5L8.5 3l1 1 2-2z",
			"M6.5 6.5l3 3-5 5H2v-2.5l4.5-5.5z"
		]);
	}
	function viewGlyph() {
		return pixelIcon([
			"M2 8s2.5-4 6-4 6 4 6 4-2.5 4-6 4-6-4-6-4z",
			{ x: 6, y: 6, width: 4, height: 4 }
		]);
	}
	function dropGlyph() {
		return pixelIcon([
			"M7 2h2v6h2.5L8 12 4.5 8H7V2z",
			{ x: 3, y: 12, width: 10, height: 2 }
		]);
	}
	function swapGlyph() {
		return pixelIcon([
			"M3 5h7V3l3 3-3 3V7H3V5z",
			"M13 11H6v2l-3-3 3-3v2h7v2z"
		]);
	}
	function gearGlyph() {
		return pixelIcon([
			"M6.5 1.5h3v2l1.4.6 1.4-1.4 2.1 2.1-1.4 1.4.6 1.4h2v3h-2l-.6 1.4 1.4 1.4-2.1 2.1-1.4-1.4-1.4.6v2h-3v-2l-1.4-.6-1.4 1.4-2.1-2.1 1.4-1.4-.6-1.4h-2v-3h2l.6-1.4-1.4-1.4 2.1-2.1 1.4 1.4 1.4-.6v-2z",
			{ x: 6, y: 6, width: 4, height: 4 }
		]);
	}

	function buildDpad() {
		pad = T.el("div", { class: "tc-pad", "aria-label": "Directional pad" });
		var cells = [
			["ul", "Forward left", ["forward", "left"], 0, true],
			["up", "Forward", ["forward"], 0, false],
			["ur", "Forward right", ["forward", "right"], 90, true],
			["lt", "Left", ["left"], -90, false],
			["mid", "Sneak", [], 0, false],
			["rt", "Right", ["right"], 90, false],
			["dl", "Back left", ["back", "left"], -90, true],
			["dn", "Back", ["back"], 180, false],
			["dr", "Back right", ["back", "right"], 180, true]
		];
		var nodes = cells.map(function (c) {
			var b = c[0] === "mid"
				? btn("tc-sneak", "Sneak", sneakGlyph())
				: btn("tc-dir tc-" + c[0] + (c[4] ? " tc-diag" : ""), c[1], arrowGlyph(c[3], c[4]));
			if (c[0] === "mid") { sneakBtns.push(b); }
			if (c[0] === "ul" || c[0] === "ur") { b.hidden = true; upperDiagonals.push(b); }
			if (c[0] === "dl" || c[0] === "dr") { b.hidden = true; lowerDiagonals.push(b); }
			return pad.appendChild(b);
		});
		var padFinger = null, active = -1, padRect = null;
		function cellAt(e) {
			var r = padRect || (padRect = pad.getBoundingClientRect());
			if (!r || !r.width || !r.height) { return -1; }
			var col = Math.floor((e.clientX - r.left) / (r.width / 3));
			var row = Math.floor((e.clientY - r.top) / (r.height / 3));
			if (col < 0 || col > 2 || row < 0 || row > 2) { return -1; }
			var i = row * 3 + col;
			// Only engage diagonals while sliding from forward/back or already in a diagonal corner
			if ((i === 0 || i === 2) && active !== 1 && active !== 0 && active !== 2 && active !== 3 && active !== 5) { return 1; }
			if ((i === 6 || i === 8) && active !== 7 && active !== 6 && active !== 8 && active !== 3 && active !== 5) { return 7; }
			return i;
		}
		function select(i) {
			if (i === active) { return; }
			var want = i >= 0 ? cells[i][2] : null;
			applyDirs(want);
			if (active >= 0 && active !== 4) { nodes[active].classList.remove("on"); }
			if (i >= 0 && i !== 4) { nodes[i].classList.add("on"); }
			active = i;
			if (i === 0 || i === 1 || i === 2) { setDiagonals("up"); }
			else if (i === 6 || i === 7 || i === 8) { setDiagonals("down"); }
			else { setDiagonals("none"); }
		}
		pad.addEventListener("pointerdown", function (e) {
			e.preventDefault();
			e.stopPropagation();
			if (padFinger !== null) { return; }
			padRect = pad.getBoundingClientRect();
			var i = cellAt(e);
			if (i === 4) {
				toggleSneak();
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
		return pad;
	}

	function buildJoystick() {
		joy = T.el("div", { class: "tc-joy", "aria-label": "Movement joystick" });
		var ring = T.el("div", { class: "tc-joy-ring" });
		joyKnob = T.el("div", { class: "tc-joy-knob" });
		ring.appendChild(joyKnob);
		joy.appendChild(ring);

		var joyFinger = null, joyRect = null, lastSector = -1;
		function sectorToDirs(sector) {
			// 0=E, 1=SE, 2=S, 3=SW, 4=W, 5=NW, 6=N, 7=NE
			switch (sector) {
				case 0: return ["right"];
				case 1: return ["back", "right"];
				case 2: return ["back"];
				case 3: return ["back", "left"];
				case 4: return ["left"];
				case 5: return ["forward", "left"];
				case 6: return ["forward"];
				case 7: return ["forward", "right"];
				default: return null;
			}
		}
		function updateStick(e) {
			var r = joyRect || (joyRect = joy.getBoundingClientRect());
			if (!r || !r.width || !r.height) { return; }
			var cx = r.left + r.width / 2;
			var cy = r.top + r.height / 2;
			var maxR = Math.min(r.width, r.height) * 0.36;
			var dx = e.clientX - cx;
			var dy = e.clientY - cy;
			var dist = Math.sqrt(dx * dx + dy * dy);
			var clamped = Math.min(dist, maxR);
			var ox = dist > 0 ? (dx / dist) * clamped : 0;
			var oy = dist > 0 ? (dy / dist) * clamped : 0;
			if (joyKnob.style) {
				joyKnob.style.transform = "translate(" + ox.toFixed(1) + "px, " + oy.toFixed(1) + "px)";
			}
			var norm = maxR > 0 ? dist / maxR : 0;
			var sector = -1;
			if (norm >= JOY_DEADZONE) {
				var ang = Math.atan2(dy, dx); // -PI..PI, 0=right, PI/2=down
				if (ang < 0) { ang += Math.PI * 2; }
				sector = Math.round(ang / (Math.PI / 4)) % 8;
			}
			if (sector !== lastSector) {
				lastSector = sector;
				applyDirs(sectorToDirs(sector));
			}
		}
		function clearStick() {
			joyFinger = null;
			joyRect = null;
			joy.classList.remove("on");
			if (joyKnob.style) { joyKnob.style.transform = ""; }
			if (lastSector !== -1) {
				lastSector = -1;
				applyDirs(null);
			}
		}
		joy.addEventListener("pointerdown", function (e) {
			e.preventDefault();
			e.stopPropagation();
			if (joyFinger !== null) { return; }
			joyFinger = e.pointerId;
			joyRect = joy.getBoundingClientRect();
			joy.classList.add("on");
			try { joy.setPointerCapture(e.pointerId); } catch (x) {}
			updateStick(e);
		});
		joy.addEventListener("pointermove", function (e) {
			if (e.pointerId !== joyFinger) { return; }
			e.preventDefault();
			updateStick(e);
		});
		var joyUp = function (e) {
			if (e.pointerId !== joyFinger) { return; }
			clearStick();
		};
		joy.addEventListener("pointerup", joyUp);
		joy.addEventListener("pointercancel", joyUp);
		joy.addEventListener("lostpointercapture", joyUp);
		resetJoy = clearStick;
		return joy;
	}

	function build() {
		root = T.el("div", { id: "tc-touch", "aria-label": "Phone controls" });

		// Movement cluster (D-pad or Joystick + Sprint toggle above)
		root.appendChild(buildDpad());
		root.appendChild(buildJoystick());

		sprintBtn = btn("tc-sprint", "Sprint", sprintGlyph());
		sprintBtn.setAttribute("aria-pressed", "false");
		tappable(sprintBtn, toggleSprint);
		root.appendChild(sprintBtn);

		// Right-side Bedrock action cluster
		var actions = T.el("div", { class: "tc-actions", "aria-label": "Action buttons" });
		var jump = btn("tc-jump", "Jump", jumpGlyph());
		holdable(jump, function () { key("jump", true); }, function () { key("jump", false); });
		var attack = btn("tc-attack", "Attack or break", attackGlyph());
		holdable(attack, function () { mouse(0, true); }, function () { mouse(0, false); });
		var use = btn("tc-use", "Use or place", useGlyph());
		holdable(use, function () { mouse(2, true); }, function () { mouse(2, false); });
		var sideSneak = btn("tc-side-sneak", "Sneak", sneakGlyph());
		sideSneak.setAttribute("aria-pressed", "false");
		tappable(sideSneak, toggleSneak);
		sneakBtns.push(sideSneak);
		actions.appendChild(attack);
		actions.appendChild(use);
		actions.appendChild(jump);
		actions.appendChild(sideSneak);
		root.appendChild(actions);

		// Extra PC key strip (hidden unless enabled in Touch Controls settings)
		var extras = T.el("div", { class: "tc-extras", "aria-label": "Extra keys" });
		var pick = btn("tc-small-btn tc-pick", "Pick block", pickGlyph());
		tappable(pick, function () { tapMouse(1); });
		var drop = btn("tc-small-btn tc-drop", "Drop item", dropGlyph());
		tappable(drop, function () { tapKey("drop"); });
		var swap = btn("tc-small-btn tc-swap", "Swap hand", swapGlyph());
		tappable(swap, function () { tapKey("swap"); });
		extras.appendChild(pick);
		extras.appendChild(drop);
		extras.appendChild(swap);
		root.appendChild(extras);

		// Top bar: Pause/Back, Chat, Perspective (F5), Settings
		var top = T.el("div", { class: "tc-top" });
		var pause = btn("tc-small-btn tc-esc", "Pause or back",
			icon([svgNode("rect", { x: 4, y: 3, width: 3, height: 10 }),
				svgNode("rect", { x: 9, y: 3, width: 3, height: 10 })], "tc-when-playing"),
			icon("M7 3 2 8l5 5V10h7V6H7z", "tc-when-menu"));
		tappable(pause, function () {
			if (menuVisible) { setSettingsOpen(false); return; }
			tapKey("pause");
		});
		var chat = btn("tc-small-btn", "Chat", icon("M2 3h12v8H7l-3 3v-3H2z"));
		tappable(chat, openChat);
		var view = btn("tc-small-btn", "Perspective", viewGlyph());
		tappable(view, function () { tapKey("perspective"); });
		settingsBtn = btn("tc-small-btn tc-gear", "Touch settings", gearGlyph());
		settingsBtn.setAttribute("aria-expanded", "false");
		tappable(settingsBtn, function () { setSettingsOpen(!menuVisible); });
		top.appendChild(pause);
		top.appendChild(chat);
		top.appendChild(view);
		top.appendChild(settingsBtn);
		root.appendChild(top);

		settingsPanel = buildSettingsPanel();
		root.appendChild(settingsPanel);

		var inv = btn("tc-inv", "Inventory", icon([3, 8, 13].map(function (x) {
			return svgNode("circle", { cx: x, cy: 8, r: 1.6 });
		})));
		tappable(inv, function () { setSettingsOpen(false); tapKey("inventory"); });
		root.appendChild(inv);

		var hotbar = T.el("div", { class: "tc-hotbar", "aria-label": "Hotbar" });
		hotbar.addEventListener("pointerdown", function (e) {
			e.preventDefault();
			e.stopPropagation();
			var r = hotbar.getBoundingClientRect();
			var slot = Math.max(0, Math.min(8, Math.floor((e.clientX - r.left) / (r.width / 9))));
			var code = "Digit" + (slot + 1);
			document.dispatchEvent(new KeyboardEvent("keydown", { code: code, key: String(slot + 1), bubbles: true }));
			document.dispatchEvent(new KeyboardEvent("keyup", { code: code, key: String(slot + 1), bubbles: true }));
		});
		root.appendChild(hotbar);

		var lastW = -1, lastH = -1, lastUnit = -1;
		T.layoutHotbar = function () {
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

		var rotate = T.el("div", { class: "tc-rotate" });
		rotate.appendChild(T.el("div", { class: "tc-rotate-text", text: "Turn your phone sideways to play" }));
		var dismissRotate = T.el("button", { class: "tc-btn tc-small tc-rotate-dismiss", type: "button", text: "Play anyway" });
		tappable(dismissRotate, function () {
			root.classList.add("allow-portrait");
		});
		rotate.appendChild(dismissRotate);
		root.appendChild(rotate);

		applySettings();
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
			if (menuVisible) { setSettingsOpen(false); }
			if (!settings.canvasTap) { return; }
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
			else if (!press.moved && e.type === "pointerup") { tapMouse(2); }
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
		if (playing !== value) {
			setSettingsOpen(false);
			releaseAll(true);
		}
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
		setSettingsOpen(false);
		detachGameViewWatch();
		releaseAll(true);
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
		window.addEventListener("blur", function () { releaseAll(true); });
		document.addEventListener("visibilitychange", function () { if (document.hidden) { releaseAll(true); } });
	});
})();
