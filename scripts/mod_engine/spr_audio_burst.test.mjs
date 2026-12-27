import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import test from "node:test";
import vm from "node:vm";

const read = path => readFileSync(new URL("../../" + path, import.meta.url), "utf8");
const openalSrc = read("target_teavm_263/wasm-gc/minecraft-web-openal.js");
const translatorSrc = read("target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js");
const bridgeSrc = read("target_teavm_263/wasm-gc/minecraft-web-jvm-bridge.js");

function makeOpenALHarness(extraGlobals = {}) {
    const sandbox = vm.createContext({
        console, TextEncoder, TextDecoder, performance, URL, setTimeout, clearTimeout,
        atob, btoa, Uint8Array, Int8Array, Int16Array, Uint16Array, Int32Array, Float32Array,
        Float64Array, BigInt64Array, DataView, ArrayBuffer, ...extraGlobals
    });
    sandbox.self = sandbox.window = sandbox;
    new vm.Script(openalSrc, {filename: "openal.js"}).runInContext(sandbox);
    new vm.Script(translatorSrc, {filename: "jvm-translator.js"}).runInContext(sandbox);
    new vm.Script(bridgeSrc, {filename: "jvm-bridge.js"}).runInContext(sandbox);
    const rt = sandbox.EaglerJvmTranslator.createRuntime();
    sandbox.EaglerJvmBridge.install(rt);
    const binding = sandbox.WebcraftOpenAL;
    const {EXTEfx: E, AL10: A} = binding.constants;
    const prefix = "org/lwjgl/openal/";
    const call = (cls, name, descriptor, ...args) => rt.invokeStatic(prefix + cls, name, descriptor, args);
    const efx = (name, sig, ...args) => call("EXTEfx", "al" + name, sig, ...args);
    const al = (name, sig, ...args) => call("AL10", "al" + name, sig, ...args);
    const al11 = (name, sig, ...args) => call("AL11", "al" + name, sig, ...args);

    class Param {
        value = 1;
        events = [];
        cancels = [];
        cancelScheduledValues(time) {
            this.cancels.push(time);
        }
        setTargetAtTime(value, time, tau) {
            assert.ok(Number.isFinite(value) && tau > 0 && tau < 0.1);
            this.events.push({value, time, tau, cancelledBefore: this.cancels.length});
            this.value = value;
        }
    }
    class Node {
        outputs = new Set();
        disconnects = 0;
        connects = 0;
        constructor(type) { this.type = type; }
        connect(dest) {
            assert.ok(dest && !this.outputs.has(dest), "missing or duplicate connection");
            this.outputs.add(dest);
            this.connects++;
            return dest;
        }
        disconnect() {
            this.outputs.clear();
            this.disconnects++;
        }
        only() {
            assert.equal(this.outputs.size, 1);
            return [...this.outputs][0];
        }
    }
    class Context {
        currentTime = 5;
        sampleRate = 48000;
        destination = new Node("destination");
        listener = {positionX: new Param(), positionY: new Param(), positionZ: new Param()};
        nodes = [];
        buffers = [];
        constructor() {
            this.listener.positionX.value = 0;
            this.listener.positionY.value = 0;
            this.listener.positionZ.value = 0;
        }
        create(type, fields) {
            const n = Object.assign(new Node(type), fields);
            this.nodes.push(n);
            return n;
        }
        createGain() { return this.create("gain", {gain: new Param()}); }
        createPanner() { return this.create("panner", {positionX: new Param(), positionY: new Param(), positionZ: new Param()}); }
        createBiquadFilter() { return this.create("biquad", {frequency: new Param(), Q: new Param()}); }
        createConvolver() { return this.create("convolver", {buffer: null, normalize: true}); }
        createBuffer(n, length, rate) {
            const channels = [new Float32Array(length), new Float32Array(length)];
            const b = {numberOfChannels: n, length, sampleRate: rate, getChannelData: i => channels[i]};
            this.buffers.push(b);
            return b;
        }
    }

    const audio = new Context();
    binding.setContext(audio);
    const makeFilter = (type, gain = 1, hf = 1) => {
        const id = efx("GenFilters", "()I");
        efx("Filteri", "(III)V", id, E.AL_FILTER_TYPE, type);
        efx("Filterf", "(IIF)V", id, 1, gain);
        efx("Filterf", "(IIF)V", id, 2, hf);
        return id;
    };
    const makeSlot = () => {
        const b = efx("GenAuxiliaryEffectSlots", "()I");
        const fx = efx("GenEffects", "()I");
        efx("Effecti", "(III)V", fx, E.AL_EFFECT_TYPE, E.AL_EFFECT_EAXREVERB);
        efx("AuxiliaryEffectSloti", "(III)V", b, E.AL_EFFECTSLOT_EFFECT, fx);
        return {slot: b, effect: fx};
    };
    const channel = () => {
        const gain = audio.createGain(), pan = audio.createPanner();
        gain.connect(pan).connect(audio.destination);
        const id = binding.get().register(gain, pan, () => {});
        return {id, gain, pan};
    };
    const direct = (id, f) => al("Sourcei", "(III)V", id, E.AL_DIRECT_FILTER, f);
    const send = (id, b, i, f) => al11("Source3i", "(IIIII)V", id, E.AL_AUXILIARY_SEND_FILTER, b, i, f);
    return {sandbox, binding, audio, E, A, efx, al, al11, makeFilter, makeSlot, channel, direct, send};
}

test("OpenAL skips zero-gain aux sends and avoids mid-playback disconnects on unchanged routes", () => {
    const {binding, audio, E, efx, makeFilter, makeSlot, channel, direct, send} = makeOpenALHarness();
    const slots = Array.from({length: 4}, () => makeSlot().slot);
    const sendFilter = makeFilter(E.AL_FILTER_LOWPASS, 0, 1);
    const directFilter = makeFilter(E.AL_FILTER_LOWPASS, 1, 0.8);
    const src = channel();

    // All 4 sends with gain <= 0.001 should create zero send nodes and never disconnect gain/panner.
    const nodesBeforeZeroSends = audio.nodes.length;
    for (let i = 0; i < 4; i++) {
        efx("Filterf", "(IIF)V", sendFilter, 1, i === 0 ? 0 : 0.0005);
        send(src.id, slots[i], i, sendFilter);
    }
    assert.equal(audio.nodes.length, nodesBeforeZeroSends);
    assert.equal(src.gain.disconnects, 0);
    assert.equal(src.pan.disconnects, 0);
    assert.equal(src.pan.only(), audio.destination);

    // Repeating direct(0) when already bypass must not disconnect anything.
    direct(src.id, 0);
    assert.equal(src.gain.disconnects, 0);
    assert.equal(src.pan.disconnects, 0);

    // Activating an audible aux send wires incrementally without disconnecting gain or panner.
    efx("Filterf", "(IIF)V", sendFilter, 1, 0.45);
    efx("Filterf", "(IIF)V", sendFilter, 2, 0.7);
    send(src.id, slots[0], 0, sendFilter);
    assert.equal(src.gain.disconnects, 0);
    assert.equal(src.pan.disconnects, 0);
    assert.equal(src.pan.outputs.size, 2);

    // Attaching direct filter rewires panner once, never disconnects gain.
    direct(src.id, directFilter);
    assert.equal(src.gain.disconnects, 0);
    assert.equal(src.pan.disconnects, 1);
    assert.equal(src.pan.outputs.size, 2);

    // Activating a second audible send wires incrementally without disconnecting gain or panner.
    efx("Filterf", "(IIF)V", sendFilter, 1, 0.3);
    send(src.id, slots[1], 1, sendFilter);
    assert.equal(src.gain.disconnects, 0);
    assert.equal(src.pan.disconnects, 1);
    assert.equal(src.pan.outputs.size, 3);

    // Repeated SPR setEnvironment updates with unchanged active route never disconnect/rewire mid-sound.
    for (let tick = 0; tick < 10; tick++) {
        efx("Filterf", "(IIF)V", sendFilter, 1, 0.35 + tick * 0.01);
        send(src.id, slots[0], 0, sendFilter);
        efx("Filterf", "(IIF)V", sendFilter, 1, 0.25 + tick * 0.01);
        send(src.id, slots[1], 1, sendFilter);
        efx("Filterf", "(IIF)V", sendFilter, 1, 0);
        send(src.id, slots[2], 2, sendFilter);
        send(src.id, slots[3], 3, sendFilter);
        efx("Filterf", "(IIF)V", directFilter, 2, 0.75 - tick * 0.01);
        direct(src.id, directFilter);
    }
    assert.equal(src.gain.disconnects, 0);
    assert.equal(src.pan.disconnects, 1);
    assert.equal(src.pan.outputs.size, 3);
    binding.get().release(src.id);
});

test("OpenAL gates smooth/tune with epsilon, cancels prior automation, sets Q directly, and skips static listenerMoved", () => {
    const {binding, audio, E, A, efx, al, makeFilter, channel, direct} = makeOpenALHarness();
    const f = makeFilter(E.AL_FILTER_LOWPASS, 0.5, 0.5);
    const src = channel();
    direct(src.id, f);
    const biquad = src.pan.only();
    const outGain = biquad.only();

    // Q is set directly without scheduling AudioParam automation events.
    assert.equal(biquad.Q.value, -3);
    assert.equal(biquad.Q.events.length, 0);
    assert.equal(outGain.gain.events.length, 1);
    assert.equal(biquad.frequency.events.length, 1);

    // Sub-epsilon deltas skip setTargetAtTime and cancelScheduledValues.
    efx("Filterf", "(IIF)V", f, 1, 0.5004);
    efx("Filterf", "(IIF)V", f, 2, 0.50005);
    direct(src.id, f);
    assert.equal(outGain.gain.events.length, 1);
    assert.equal(outGain.gain.cancels.length, 0);
    assert.equal(biquad.frequency.events.length, 1);
    assert.equal(biquad.frequency.cancels.length, 0);
    assert.equal(biquad.Q.events.length, 0);

    // Meaningful delta calls cancelScheduledValues before setTargetAtTime.
    audio.currentTime = 6.25;
    efx("Filterf", "(IIF)V", f, 1, 0.8);
    efx("Filterf", "(IIF)V", f, 2, 0.25);
    direct(src.id, f);
    assert.equal(outGain.gain.cancels.length, 1);
    assert.equal(outGain.gain.cancels[0], 6.25);
    assert.equal(outGain.gain.events.length, 2);
    assert.equal(outGain.gain.events[1].cancelledBefore, 1);
    assert.equal(biquad.frequency.cancels.length, 1);
    assert.equal(biquad.frequency.events.length, 2);
    assert.equal(biquad.frequency.events[1].cancelledBefore, 1);
    assert.equal(biquad.Q.events.length, 0);

    // Exact zero mute is never dropped even from a tiny prior gain.
    efx("Filterf", "(IIF)V", f, 1, 0.0005);
    direct(src.id, f);
    efx("Filterf", "(IIF)V", f, 1, 0);
    direct(src.id, f);
    assert.equal(outGain.gain.value, 0);

    // listenerMoved skips redundant retunes when listener hasn't moved materially.
    al("Source3f", "(IIFFF)V", src.id, A.AL_POSITION, 12, 0, 0);
    al("Sourcef", "(IIF)V", src.id, E.AL_AIR_ABSORPTION_FACTOR, 3);
    audio.listener.positionX.value = 1;
    binding.get().listenerMoved();
    const freqEventsAfterMove = biquad.frequency.events.length;
    audio.listener.positionX.value = 1.004;
    binding.get().listenerMoved();
    binding.get().listenerMoved();
    assert.equal(biquad.frequency.events.length, freqEventsAfterMove);

    // Moving materially (> 0.01 blocks) triggers retune back to the filter's base cutoff (hf=0.25 -> ~632.46 Hz).
    audio.listener.positionX.value = 12;
    binding.get().listenerMoved();
    assert.equal(biquad.frequency.events.length, freqEventsAfterMove + 1);
    assert.ok(Math.abs(biquad.frequency.value - 20 * Math.pow(1000, 0.5)) < 1e-6);
    binding.get().release(src.id);
});

test("OpenAL caps convolver IR length to 2s on constrained/low-end devices and keeps 4s on desktop", () => {
    const lowEnd = makeOpenALHarness({navigator: {hardwareConcurrency: 4, deviceMemory: 4, userAgent: "Chrome"}});
    const fxLow = lowEnd.efx("GenEffects", "()I");
    const slotLow = lowEnd.efx("GenAuxiliaryEffectSlots", "()I");
    lowEnd.efx("Effecti", "(III)V", fxLow, lowEnd.E.AL_EFFECT_TYPE, lowEnd.E.AL_EFFECT_EAXREVERB);
    lowEnd.efx("Effectf", "(IIF)V", fxLow, lowEnd.E.AL_EAXREVERB_DECAY_TIME, 20);
    lowEnd.efx("AuxiliaryEffectSloti", "(III)V", slotLow, lowEnd.E.AL_EFFECTSLOT_EFFECT, fxLow);
    assert.equal(lowEnd.audio.buffers.at(-1).length, 2 * lowEnd.audio.sampleRate);

    const desktop = makeOpenALHarness({navigator: {hardwareConcurrency: 12, deviceMemory: 16, userAgent: "Chrome"}});
    const fxHi = desktop.efx("GenEffects", "()I");
    const slotHi = desktop.efx("GenAuxiliaryEffectSlots", "()I");
    desktop.efx("Effecti", "(III)V", fxHi, desktop.E.AL_EFFECT_TYPE, desktop.E.AL_EFFECT_EAXREVERB);
    desktop.efx("Effectf", "(IIF)V", fxHi, desktop.E.AL_EAXREVERB_DECAY_TIME, 20);
    desktop.efx("AuxiliaryEffectSloti", "(III)V", slotHi, desktop.E.AL_EFFECTSLOT_EFFECT, fxHi);
    assert.equal(desktop.audio.buffers.at(-1).length, 4 * desktop.audio.sampleRate);
});

function makeTranslatorProbe() {
    const ctx = vm.createContext({
        console, TextDecoder, TextEncoder, performance, setTimeout, clearTimeout, Uint8Array
    });
    ctx.self = ctx.window = ctx;
    const exposed = translatorSrc.replace(
        "const api={\n/** The method",
        "const api={engineSoundPhysics,compileJvmMethod,soundPhysicsBudget,\n/** The method"
    );
    new vm.Script(exposed, {filename: "jvm-translator.js"}).runInContext(ctx);
    return {ctx, T: ctx.EaglerJvmTranslator};
}

test("BlockSoundConfigBase.getBlockDefinitionValue memoizes per config instance and clears on invalidateCaches", () => {
    const {T} = makeTranslatorProbe();
    const hooks = new Map();
    const configBase = "com/sonicether/soundphysics/config/blocksound/BlockSoundConfigBase";
    const getValKey = "getBlockDefinitionValue(Lnet/minecraft/world/level/block/state/BlockState;)F";
    const invKey = "invalidateCaches()V";

    let rawLookups = 0;
    let rawInvalidations = 0;
    const fakeCls = {
        name: configBase,
        cp: [null],
        methodDefs: {
            [getValKey]: {
                name: "getBlockDefinitionValue",
                descriptor: "(Lnet/minecraft/world/level/block/state/BlockState;)F",
                accessFlags: 1,
                code: {bytes: Uint8Array.from([0x0b, 0xae]), maxLocals: 2, maxStack: 1, exceptionTable: []}
            },
            [invKey]: {
                name: "invalidateCaches",
                descriptor: "()V",
                accessFlags: 2,
                code: {bytes: Uint8Array.from([0xb1]), maxLocals: 1, maxStack: 0, exceptionTable: []}
            }
        }
    };
    const origValues = new Map();
    const rt = {
        _classExists: () => true,
        loadClass(name) {
            assert.equal(name, configBase);
            return fakeCls;
        },
        _engine: {
            compileSplit() { throw new Error("unexpected split"); }
        }
    };
    // Intercept compileJvmMethod indirectly by giving methodDefs an _unsplit hook.
    fakeCls.methodDefs[getValKey]._unsplit = true;
    fakeCls.methodDefs[invKey]._unsplit = true;
    rt._engine.compileSplit = (cls, md) => {
        if (md.name === "getBlockDefinitionValue") {
            return (_r, args) => {
                rawLookups++;
                return origValues.get(args[0].kind + ":" + args[1].id);
            };
        }
        return () => { rawInvalidations++; };
    };

    T.engineSoundPhysics(rt, {answer: (owner, key, fn) => hooks.set(owner + "." + key, fn)});
    const getVal = hooks.get(configBase + "." + getValKey);
    const invalidate = hooks.get(configBase + "." + invKey);
    assert.equal(typeof getVal, "function");
    assert.equal(typeof invalidate, "function");

    const occlusionCfg = {kind: "occlusion"};
    const reflectivityCfg = {kind: "reflectivity"};
    const amethyst = {id: "amethyst_block"};
    const calcite = {id: "calcite"};
    origValues.set("occlusion:amethyst_block", 0.9);
    origValues.set("reflectivity:amethyst_block", 2.5);
    origValues.set("occlusion:calcite", 0.8);

    // First lookup computes and caches; subsequent lookups hit cache without re-scanning tags.
    assert.equal(getVal(rt, occlusionCfg, amethyst), 0.9);
    assert.equal(getVal(rt, occlusionCfg, amethyst), 0.9);
    assert.equal(getVal(rt, occlusionCfg, amethyst), 0.9);
    assert.equal(rawLookups, 1);

    // Separate config instance keeps its own cache for the same BlockState.
    assert.equal(getVal(rt, reflectivityCfg, amethyst), 2.5);
    assert.equal(getVal(rt, reflectivityCfg, amethyst), 2.5);
    assert.equal(rawLookups, 2);

    // Different BlockState misses once then hits.
    assert.equal(getVal(rt, occlusionCfg, calcite), 0.8);
    assert.equal(getVal(rt, occlusionCfg, calcite), 0.8);
    assert.equal(rawLookups, 3);

    // Invalidating occlusionCfg clears only occlusionCfg's cache.
    origValues.set("occlusion:amethyst_block", 1.25);
    invalidate(rt, occlusionCfg);
    assert.equal(rawInvalidations, 1);
    assert.equal(getVal(rt, occlusionCfg, amethyst), 1.25);
    assert.equal(rawLookups, 4);
    assert.equal(getVal(rt, reflectivityCfg, amethyst), 2.5);
    assert.equal(rawLookups, 4);
});

test("SoundPhysics.calculateOcclusion collapses to 1 center ray under burst budget exhaustion", () => {
    const {ctx, T} = makeTranslatorProbe();
    let flushFrame = null;
    ctx.requestAnimationFrame = cb => { flushFrame = cb; };

    const rt = T.createRuntime();
    const sp = "com/sonicether/soundphysics/SoundPhysics";
    const cfg = "com/sonicether/soundphysics/config/SoundPhysicsConfig";
    const entry = "de/maxhenkel/sound_physics_remastered/configbuilder/entry/ConfigEntry";
    let rayCalls = 0;

    // Minimal bytecode matching SPR SoundPhysics.calculateOcclusion's strictOcclusion check:
    //   if (config.strictOcclusion.get().booleanValue()) return runOcclusion();
    //   else { runOcclusion() x 9; return 9.0; }
    const cp = [
        null,
        {tag: 9, owner: cfg, name: "strictOcclusion", descriptor: "L" + entry + ";"},
        {tag: 11, owner: entry, name: "get", descriptor: "()Ljava/lang/Object;"},
        {tag: 7, name: "java/lang/Boolean"},
        {tag: 10, owner: "java/lang/Boolean", name: "booleanValue", descriptor: "()Z"},
        {tag: 10, owner: sp, name: "runOcclusion", descriptor: "()D"},
    ];
    // pc 0: aload_0
    // pc 1: getfield #1 (strictOcclusion)
    // pc 4: invokeinterface #2 (get) 1 0
    // pc 9: checkcast #3 (Boolean)
    // pc 12: invokevirtual #4 (booleanValue)
    // pc 15: ifeq +7 (pc 22)
    // pc 18: invokestatic #5 (runOcclusion)
    // pc 21: dreturn
    // pc 22: iconst_0; istore_1 (loop i = 0..8 -> 9 calls)
    // pc 24: iload_1; bipush 9; if_icmpge +13 (pc 40)
    // pc 30: invokestatic #5; pop2; iinc 1 1; goto -13 (pc 24)
    // pc 40: dconst_1; dreturn
    const bytes = Uint8Array.from([
        0x2a,
        0xb4, 0x00, 0x01,
        0xb9, 0x00, 0x02, 0x01, 0x00,
        0xc0, 0x00, 0x03,
        0xb6, 0x00, 0x04,
        0x99, 0x00, 0x07,
        0xb8, 0x00, 0x05,
        0xaf,
        0x03, 0x3c,
        0x1b, 0x10, 0x09, 0xa2, 0x00, 0x0d,
        0xb8, 0x00, 0x05, 0x58, 0x84, 0x01, 0x01, 0xa7, 0xff, 0xf3,
        0x0f, 0xaf
    ]);
    rt.registerNativeClass(sp, {
        staticMethods: {
            "runOcclusion()D"() {
                rayCalls++;
                return 0.5;
            }
        }
    });
    const fakeBool = {__cls: "java/lang/Boolean", _boolValue: false, value: 0};
    rt.registerNativeClass(entry, {
        methods: {
            "get()Ljava/lang/Object;"() { return fakeBool; }
        }
    });
    const configObj = {__cls: cfg, strictOcclusion: {__cls: entry}};
    const calc = T.compileJvmMethod(rt, {name: sp, cp}, {
        name: "calculateOcclusion",
        descriptor: "(L" + cfg + ";)D",
        accessFlags: 9,
        code: {bytes, maxLocals: 2, maxStack: 2, exceptionTable: []}
    });

    // First 2 sounds in the frame keep full 9-ray occlusion; burst sounds 3..6 collapse to 1 ray.
    const counts = [];
    for (let s = 0; s < 6; s++) {
        const before = rayCalls;
        calc(rt, [configObj]);
        T.soundPhysicsBudget(rt, "environmentEvaluationRayCount", 32);
        counts.push(rayCalls - before);
    }
    assert.deepEqual(counts, [9, 9, 1, 1, 1, 1]);
    assert.equal(T.soundPhysicsBudget(rt, "maxOcclusionRays", 16), 4);

    // Next animation frame resets the budget and restores full 9-ray occlusion.
    assert.equal(typeof flushFrame, "function");
    flushFrame();
    const beforeNext = rayCalls;
    calc(rt, [configObj]);
    assert.equal(rayCalls - beforeNext, 9);
    assert.equal(T.soundPhysicsBudget(rt, "maxOcclusionRays", 16), 8);
});
