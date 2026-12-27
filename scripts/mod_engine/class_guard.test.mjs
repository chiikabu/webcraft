import assert from "node:assert/strict";
import {execFileSync} from "node:child_process";
import {readFileSync} from "node:fs";
import test from "node:test";
import {fileURLToPath} from "node:url";
import vm from "node:vm";

const root = fileURLToPath(new URL("../../", import.meta.url));
const source = readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js", import.meta.url), "utf8");
const guard = source.slice(source.indexOf("const CLASS_GUARD_WASM="), source.indexOf("function remap262ClassBytes("));
const marker = 'const CLASS_GUARD_WASM="";';
assert.ok(guard.startsWith(marker));

function scanner(code, wasm = WebAssembly) {
    return vm.runInNewContext(code + "\ncreateClassGuard()", {atob, WebAssembly: wasm});
}

// Independent oracle for the old bytesContainAscii OR chains, including the
// conditions on the intermediary and SRG tables.
const common = ("com/mojang/blaze3d/ com.mojang.blaze3d. class_ BlockPathTypes ResourceLocation GuiGraphics " +
    "itemgroup keybinding EntityModelLayerRegistry TooltipComponentCallback ParticleFactoryRegistry LootTableEvents " +
    "screenhandler ServerEntityWorldChangeEvents ClientCommandManager FabricServerConfigurationNetworkHandler " +
    "AbstractPackResources CompositePackResources MetadataSectionSerializer ItemTransform FastColor LightTexture " +
    "BlockAndTintGetter criterion HolderSetCodec InteractionMap RenderType SimpleCraftingRecipeSerializer ModConfigEvents").split(" ");
const legacy = ("method_ field_ comp_ registerKeyBinding modifyEntries playS2C playC2S configurationS2C " +
    "configurationC2S createModelData AFTER_ENTITY_CHANGE_WORLD AFTER_PLAYER_CHANGE_WORLD afterChangeWorld").split(" ");
const srg = ["m_", "f_"];
function check(scan) {
    const cases = ["", "m", "x", "xx", "class", "GuiGraphic", "M_", "RenderType_f_", "m_ItemTransform", "field_ f_"];
    for (const word of [...common,...legacy,...srg]) {
        cases.push(word, word.slice(0,-1), "\x80\xFF\0" + word, word + "\0", word + "m_", "f_" + word);
    }
    for (const n of [65535, 65536, 65537, 70000]) {
        cases.push("x".repeat(n - 6) + "class_", "method_" + "x".repeat(n - 9) + "f_");
    }
    for (const s of cases) {
        const raw = Buffer.from("m_" + s + "f_", "latin1").subarray(2, 2 + s.length);
        for (const mask of [1,3,5,7]) {
            const hit = words => words.some(word => raw.includes(word));
            const expected = (mask & 4) && hit(srg) ? 4 : hit(common) || ((mask & 2) && hit(legacy)) ? 1 : 0;
            assert.equal(scan(raw, mask), expected, "mask " + mask + " input " + JSON.stringify(s.slice(-60)));
        }
    }
}

test("remap marker guard matches the legacy precheck in JS and on Wasm failure", () => {
    check(scanner(guard));
    check(scanner(guard.replace(marker, 'const CLASS_GUARD_WASM="AAAA";')));
});

test("staged Rust scanner matches JS for offsets, prefix collisions, mapping modes and oversize classes", t => {
    const staged = execFileSync(process.env.PYTHON || (process.platform === "win32" ? "python" : "python3"),
        ["-B", "-c", "import sys; sys.path.insert(0, 'scripts'); from class_guard import inject_class_guard; " +
            "print(inject_class_guard(sys.stdin.read()))"], {cwd:root, encoding:"utf8", input:guard});
    if (staged.includes(marker)) {
        assert.notEqual(process.env.WEBCRAFT_CLASS_GUARD, "1");
        t.diagnostic("Optional Rust scanner unavailable or disabled. Verified staged JavaScript fallback.");
        check(scanner(staged));
        return;
    }
    let calls = 0;
    const wasm = {
        Module: WebAssembly.Module,
        Instance: class {
            constructor(mod) {
                const e = new WebAssembly.Instance(mod).exports;
                this.exports = {...e, scan(n, mask) { ++calls; return e.scan(n, mask); }};
            }
        }
    };
    const scan = scanner(staged, wasm);
    check(scan);
    assert.ok(calls > 500, "the Rust scanner ran on the equivalence corpus");
    const before = calls;
    scan(Buffer.alloc(65536), 1);
    scan(Buffer.alloc(65537), 1);
    assert.equal(calls, before + 1, "only the 64 KiB class fits the Wasm scratch buffer");
});
