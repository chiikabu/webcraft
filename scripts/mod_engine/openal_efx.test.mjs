import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import test from "node:test";
import vm from "node:vm";

const read = path => readFileSync(new URL("../../" + path, import.meta.url), "utf8");
const scripts = ["openal", "jvm-translator", "jvm-bridge", "modrinth"].map(name =>
    new vm.Script(read("target_teavm_263/wasm-gc/minecraft-web-" + name + ".js"), {filename: name + ".js"}));
const prefix = "org/lwjgl/openal/";
const java = name => read("target_teavm_263/src/main/java/" + prefix + name + ".java");
const sandbox = vm.createContext({console, TextEncoder, TextDecoder, performance, URL, setTimeout, clearTimeout,
    atob, btoa, Uint8Array, Int8Array, Int16Array, Uint16Array, Int32Array, Float32Array,
    Float64Array, BigInt64Array, DataView, ArrayBuffer});
sandbox.self = sandbox.window = sandbox;
for (const script of scripts) script.runInContext(sandbox);
const translator = sandbox.EaglerJvmTranslator, bridge = sandbox.EaglerJvmBridge;
const rt = translator.createRuntime();
bridge.install(rt);
const binding = sandbox.WebcraftOpenAL;
const {EXTEfx: E, AL10: A, ALC10: C} = binding.constants;
const call = (cls, name, descriptor, ...args) => rt.invokeStatic(prefix + cls, name, descriptor, args);
const efx = (name, sig, ...args) => call("EXTEfx", "al" + name, sig, ...args);
const al = (name, sig, ...args) => call("AL10", "al" + name, sig, ...args);
const al11 = (name, sig, ...args) => call("AL11", "al" + name, sig, ...args);
const alc = (name, sig, ...args) => call("ALC10", "alc" + name, sig, ...args);
const alcError = d => alc("GetError","(J)I",d);
const error = () => al("GetError", "()I");
const ib = "Ljava/nio/IntBuffer;", fb = "Ljava/nio/FloatBuffer;";
function buffer(kind, n) {
    const desc = kind === "Int" ? ib : fb;
    const b = rt.invokeStatic("org/lwjgl/BufferUtils", "create" + kind + "Buffer", "(I)" + desc, [n + 2]);
    rt.invokeVirtual(b, "position", "(I)" + desc, [1]);
    rt.invokeVirtual(b, "limit", "(I)" + desc, [n + 1]);
    return b;
}
const get = (b, i) => rt.invokeVirtual(b, "get", b._kind === 5 ? "(I)F" : "(I)I", [i]);

test("all public shim fields and JVM method descriptors agree before any audio allocation", () => {
    const types = {int:"I", float:"F", void:"V", long:"J", boolean:"Z", "int[]":"[I", "float[]":"[F",
        String:"Ljava/lang/String;", CharSequence:"Ljava/lang/CharSequence;", ByteBuffer:"Ljava/nio/ByteBuffer;",
        IntBuffer:ib, FloatBuffer:fb};
    for (const cls of ["EXTEfx", "AL10", "AL11", "ALC10", "ALC11", "EXTThreadLocalContext"]) {
        const src = java(cls);
        const def = rt.nativeClasses.get(prefix + cls);
        assert.ok(def, cls);
        for (const [,type,key,raw] of src.matchAll(/public static final (int|float) (\w+) = ([^;]+);/g)) {
            const v = rt.getStatic(prefix + cls, key, types[type]);
            if (type === "int") assert.equal(v, Number(raw), key);
            else assert.equal(Math.fround(v), Math.fround(Number(raw.slice(0,-1))), key);
        }
        const methods = [...src.matchAll(/public static (\w+) (\w+)\(([^)]*)\)/g)];
        for (const [,ret,name,params] of methods) {
            const args = params ? params.split(", ").map(p => types[p.split(" ")[0]]).join("") : "";
            const key = name + "(" + args + ")" + types[ret];
            assert.equal(typeof def.methods[key], "function", cls + "." + key);
        }
        if (cls === "EXTEfx") {
            assert.equal(methods.length, 69);
            assert.equal(Object.keys(E).length, 476);
        }
    }
    assert.equal(binding.active, null);
});

test("ALC10/11 share the single device, EFX 1.0 and four sends even before the user gesture", () => {
    for (const cls of ["ALC10", "ALC11"]) {
        const alc = (name, sig, ...args) => call(cls, "alc" + name, sig, ...args);
        const context = alc("GetCurrentContext", "()J");
        const d = alc("GetContextsDevice", "(J)J", context);
        assert.equal(Number(d), 1);
        for (const name of ["ALC_EXT_EFX", "alc_ext_efx", null, "unknown"])
            assert.equal(alc("IsExtensionPresent", "(JLjava/lang/CharSequence;)Z", d, name), name?.toUpperCase() === "ALC_EXT_EFX" ? 1 : 0);
        for (const [p,v] of [[0x20001,1], [0x20002,0], [0x20003,4]]) {
            assert.equal(alc("GetInteger", "(JI)I", d, p), v);
            const arr = new Int32Array([-1,7]), b = buffer("Int",1);
            alc("GetIntegerv", "(JI[I)V", d, p, arr);
            alc("GetIntegerv", "(JI" + ib + ")V", d, p, b);
            assert.deepEqual([...arr], [v,7]);
            assert.equal(get(b,1),v);
            assert.equal(b._pos,1);
        }
        alc("GetInteger", "(JI)I", d, 55555);
        assert.equal(alc("GetError", "(J)I", d), C.ALC_INVALID_ENUM);
        assert.equal(alc("GetError", "(J)I", d), 0);
    }
    assert.equal(error(),0);
});

test("scalar, array and positioned NIO operations cover every EFX object family", () => {
    for (const [kind,ip,iv,fp] of [
        ["Effect", E.AL_EFFECT_TYPE, E.AL_EFFECT_REVERB, E.AL_REVERB_GAIN],
        ["Filter", E.AL_FILTER_TYPE, E.AL_FILTER_LOWPASS, E.AL_LOWPASS_GAINHF],
        ["AuxiliaryEffectSlot", E.AL_EFFECTSLOT_AUXILIARY_SEND_AUTO, 0, E.AL_EFFECTSLOT_GAIN]
    ]) {
        const gen = "Gen" + kind + "s", del = "Delete" + kind + "s", is = id => efx("Is" + kind,"(I)Z",id);
        const id = efx(gen,"()I");
        assert.equal(is(id),1);
        efx(kind + "i","(III)V",id,ip,iv);
        efx(kind + "f","(IIF)V",id,fp,0.25);
        assert.equal(efx("Get" + kind + "i","(II)I",id,ip),iv);
        assert.equal(efx("Get" + kind + "f","(II)F",id,fp),0.25);
        for (const nio of [false,true]) {
            const ids = nio ? buffer("Int",2) : new Int32Array(2);
            const sig = "(" + (nio ? ib : "[I") + ")V";
            efx(gen,sig,ids);
            const other = nio ? get(ids,2) : ids[1];
            assert.equal(is(other),1);
            for (const [suffix,p,value,b,desc] of [
                ["i",ip,iv,nio ? buffer("Int",1) : [iv],nio ? ib : "[I"],
                ["f",fp,0.75,nio ? buffer("Float",1) : [0.75],nio ? fb : "[F"]
            ]) {
                if (nio) rt.invokeVirtual(b,"put","(I" + suffix.toUpperCase() + ")" + desc,[1,value]);
                const signature = "(II" + desc + ")V";
                efx(kind + suffix + "v",signature,other,p,b);
                for (const v of ["","v"]) {
                    if (nio) rt.invokeVirtual(b,"put","(I" + suffix.toUpperCase() + ")" + desc,[1,-1]);
                    else b[0] = -1;
                    efx("Get" + kind + suffix + v,signature,other,p,b);
                    assert.equal(nio ? get(b,1) : b[0],value);
                    if (nio) assert.equal(b._pos,1);
                }
            }
            efx(del,sig,ids);
            assert.equal(is(other),0);
        }
        efx(del,"(I)V",id);
        assert.equal(is(id),0);
        assert.equal(error(),0);
    }
});

const effect = type => {
    const id = efx("GenEffects","()I");
    efx("Effecti","(III)V",id,E.AL_EFFECT_TYPE,type);
    return id;
};
const filter = (type, gain = 1, frequency = 1) => {
    const id = efx("GenFilters","()I");
    efx("Filteri","(III)V",id,E.AL_FILTER_TYPE,type);
    efx("Filterf","(IIF)V",id,1,gain);
    efx("Filterf","(IIF)V",id,2,frequency);
    return id;
};
const slot = () => efx("GenAuxiliaryEffectSlots","()I");
const apply = (bus,fx) => efx("AuxiliaryEffectSloti","(III)V",bus,E.AL_EFFECTSLOT_EFFECT,fx);
const direct = (id,f) => al("Sourcei","(III)V",id,E.AL_DIRECT_FILTER,f);
const send = (id,b,i,f) => al11("Source3i","(IIIII)V",id,E.AL_AUXILIARY_SEND_FILTER,b,i,f);
const sendTuple = id => {
    const a = new Int32Array(3);
    al("GetSourceiv","(II[I)V",id,E.AL_AUXILIARY_SEND_FILTER,a);
    return [...a];
};

test("headless sources retain valid routes, reject bad names, enums, vectors and values atomically", () => {
    const ids = new Int32Array(2);
    al("GenSources","([I)V",ids);
    const [id, other] = ids, f = filter(E.AL_FILTER_LOWPASS), b = slot(), fx = effect(E.AL_EFFECT_EAXREVERB);
    apply(b,fx);
    direct(id,f);
    assert.equal(al11("GetSourcei","(II)I",id,0x20005),f);
    al("Sourcei","(III)V",id,0x20006,b);
    assert.deepEqual(sendTuple(id),[b,0,0]);
    for (let i=0; i<4; i++) {
        al("Sourceiv","(II[I)V",id,0x20006,[b,i,f]);
        assert.equal(al("GetSourcei","(II)I",id,0x20006),b);
        assert.deepEqual(sendTuple(id),[b,i,f]);
    }
    assert.equal(error(),0);
    for (const [run,code] of [
        [() => send(id,b,-1,f), A.AL_INVALID_VALUE],
        [() => send(id,b,4,f), A.AL_INVALID_VALUE],
        [() => send(id,999999,0,f), A.AL_INVALID_NAME],
        [() => send(id,b,0,fx), A.AL_INVALID_NAME],
        [() => direct(id,999999), A.AL_INVALID_NAME],
        [() => direct(999999,f), A.AL_INVALID_NAME],
        [() => apply(b,999999), A.AL_INVALID_NAME],
        [() => al("Sourceiv","(II[I)V",id,0x20006,[b,1]), A.AL_INVALID_VALUE],
        [() => al("Sourcef","(IIF)V",id,A.AL_GAIN,NaN), A.AL_INVALID_VALUE],
        [() => al("Sourcei","(III)V",id,42,1), A.AL_INVALID_ENUM],
        [() => efx("Filterf","(IIF)V",f,E.AL_LOWPASS_GAINHF,1.1), A.AL_INVALID_VALUE],
        [() => efx("Filteri","(III)V",f,E.AL_FILTER_TYPE,4), A.AL_INVALID_VALUE],
        [() => efx("Effectf","(IIF)V",fx,E.AL_EAXREVERB_DECAY_TIME,0), A.AL_INVALID_VALUE],
        [() => efx("Effectf","(IIF)V",fx,90,0), A.AL_INVALID_ENUM],
        [() => efx("Effectfv","(II[F)V",fx,E.AL_EAXREVERB_REFLECTIONS_PAN,[0,0]), A.AL_INVALID_VALUE],
        [() => efx("AuxiliaryEffectSlotf","(IIF)V",b,2,-1), A.AL_INVALID_VALUE],
        [() => al("DeleteSources","([I)V",[other,999999]), A.AL_INVALID_NAME]
    ]) {
        run();
        assert.equal(error(),code);
        assert.equal(error(),0);
        assert.deepEqual(sendTuple(id),[b,3,f]);
    }
    direct(id,999999);
    send(id,b,5,0);
    assert.equal(error(),A.AL_INVALID_NAME);
    assert.equal(error(),0);
    assert.equal(al("IsSource","(I)Z",other),1);
    efx("DeleteAuxiliaryEffectSlots","(I)V",b);
    assert.deepEqual(sendTuple(id),[0,3,0]);
    al("DeleteSources","([I)V",ids);
    efx("DeleteFilters","(I)V",f);
    efx("DeleteEffects","(I)V",fx);
    assert.equal(error(),0);
});

class Param {
    value = 1;
    events = [];
    setTargetAtTime(value,time,tau) {
        assert.ok(Number.isFinite(value) && time === 5 && tau > 0 && tau < 0.1);
        this.events.push(value);
        this.value = value;
    }
}
class Node {
    outputs = new Set();
    disconnects = 0;
    constructor(type) { this.type = type; }
    connect(dest) {
        assert.ok(dest && !this.outputs.has(dest), "missing or duplicate connection");
        this.outputs.add(dest);
        return dest;
    }
    disconnect() { this.outputs.clear(); this.disconnects++; }
    only() { assert.equal(this.outputs.size,1); return [...this.outputs][0]; }
}
class Context {
    currentTime = 5;
    sampleRate = 48000;
    destination = new Node("destination");
    nodes = [];
    buffers = [];
    create(type, fields) {
        const n = Object.assign(new Node(type),fields);
        this.nodes.push(n);
        return n;
    }
    createGain() { return this.create("gain",{gain:new Param()}); }
    createPanner() { return this.create("panner",{positionX:new Param(),positionY:new Param(),positionZ:new Param()}); }
    createBiquadFilter() { return this.create("biquad",{frequency:new Param(),Q:new Param()}); }
    createConvolver() { return this.create("convolver",{buffer:null,normalize:true}); }
    createBuffer(n,length,rate) {
        assert.equal(n,2);
        assert.ok(length > 0 && length <= 4 * rate);
        const channels = [new Float32Array(length),new Float32Array(length)];
        const b = {numberOfChannels:n,length,sampleRate:rate,getChannelData:i => channels[i]};
        this.buffers.push(b);
        return b;
    }
}
const audio = new Context();
function channel(control = () => {}) {
    const gain = audio.createGain(), pan = audio.createPanner();
    gain.connect(pan).connect(audio.destination);
    const id = binding.get().register(gain,pan,control);
    return {gain,pan,id};
}
function disconnected(nodes) {
    for (const n of nodes) {
        assert.equal(n.outputs.size,0,n.type);
        assert.ok(n.disconnects > 0,n.type);
    }
}

test("a context arriving after EFX initialization builds deferred stereo buses, with no dry-path DSP", () => {
    const b = slot(), fx = effect(E.AL_EFFECT_REVERB);
    apply(b,fx);
    assert.equal(audio.nodes.length,0);
    binding.setContext(audio);
    assert.equal(audio.nodes.length,2);
    const [conv,wet] = audio.nodes;
    assert.equal(conv.only(),wet);
    assert.equal(wet.only(),audio.destination);
    assert.equal(conv.buffer.numberOfChannels,2);
    const {id,gain,pan} = channel();
    assert.equal(gain.only(),pan);
    assert.equal(pan.only(),audio.destination);
    assert.equal(audio.nodes.length,4);
    binding.get().release(id);
    efx("DeleteAuxiliaryEffectSlots","(I)V",b);
    efx("DeleteEffects","(I)V",fx);
    disconnected([conv,wet]);
    assert.equal(error(),0);
});

test("all three biquads smooth frequency and output gain, preserve filter snapshots and bypass cleanly", () => {
    binding.setContext(audio);
    const s = channel(), other = channel();
    for (const [type,expected] of [[1,"lowpass"], [2,"highpass"], [3,"bandpass"]]) {
        const id = filter(type,0.4,1);
        direct(s.id,id);
        const node = s.pan.only(), out = node.only();
        assert.equal(node.type,expected);
        assert.equal(out.only(),audio.destination);
        assert.equal(out.gain.events.at(-1),0.4);
        const open = node.frequency.events.at(-1);
        if (type === 1) assert.equal(open,20000);
        if (type === 2) assert.equal(open,20);
        direct(other.id,id);
        efx("Filterf","(IIF)V",id,2,0.25);
        efx("Filterf","(IIF)V",id,1,0.7);
        direct(s.id,id);
        assert.equal(s.pan.only(),node);
        const changed = node.frequency.events.at(-1);
        assert.ok(changed >= 20 && changed <= 0.49 * audio.sampleRate);
        assert.ok(type === 1 ? changed < open : changed > open);
        assert.equal(out.gain.events.at(-1),0.7);
        assert.equal(other.pan.only().frequency.value,open);
        if (type === 3) {
            efx("Filterf","(IIF)V",id,E.AL_BANDPASS_GAINHF,0.25);
            direct(s.id,id);
            assert.ok(node.frequency.value < changed);
        }
        direct(s.id,0);
        assert.equal(s.pan.only(),audio.destination);
        disconnected([node,out]);
        efx("DeleteFilters","(I)V",id);
        assert.equal(other.pan.only(),audio.destination);
    }
    binding.get().release(s.id);
    binding.get().release(other.id);
    assert.equal(error(),0);
});

test("shared reverb and EAX buses coalesce changes, regenerate deterministic stereo responses and honor slot gain", async () => {
    binding.setContext(audio);
    for (const type of [E.AL_EFFECT_REVERB,E.AL_EFFECT_EAXREVERB]) {
        const fx = effect(type), b = slot(), b2 = slot();
        const prefix = type === 1 ? "AL_REVERB_" : "AL_EAXREVERB_";
        const set = (key,v) => efx("Effectf","(IIF)V",fx,E[prefix + key],v);
        const start = audio.nodes.length, count = audio.buffers.length;
        set("DECAY_TIME",0.3);
        apply(b,fx);
        apply(b2,fx);
        const [conv,wet,second] = audio.nodes.slice(start);
        assert.equal(conv.buffer,second.buffer);
        assert.equal(audio.buffers.length,count+1);
        efx("AuxiliaryEffectSlotf","(IIF)V",b,2,0.6);
        assert.equal(wet.gain.events.at(-1),0.6);
        const original = conv.buffer;
        assert.notDeepEqual(original.getChannelData(0),original.getChannelData(1));
        for (const [key,v] of Object.entries({
            DECAY_TIME:0.45, GAIN:0.9, GAINHF:0.7, DENSITY:0.4, DIFFUSION:0.5, REFLECTIONS_DELAY:0.05,
            LATE_REVERB_DELAY:0.07, REFLECTIONS_GAIN:0.5, LATE_REVERB_GAIN:0.8, AIR_ABSORPTION_GAINHF:0.905
        })) {
            const old = conv.buffer;
            set(key,v);
            await Promise.resolve();
            assert.notEqual(old,conv.buffer,key);
            assert.notDeepEqual(old.getChannelData(0),conv.buffer.getChannelData(0),key);
            assert.equal(conv.buffer,second.buffer);
            assert.ok(conv.buffer.getChannelData(1).every(Number.isFinite));
        }
        const n = audio.buffers.length;
        for (let i=0;i<10;i++) set("GAIN",i/10);
        set("DECAY_TIME",20);
        apply(b,fx);
        assert.equal(conv.buffer.length,4*audio.sampleRate);
        await Promise.resolve();
        assert.equal(audio.buffers.length,n+1);
        assert.equal(conv.buffer,second.buffer);
        if (type === E.AL_EFFECT_EAXREVERB) {
            const dest = buffer("Float",3);
            efx("Effectfv","(II[F)V",fx,E.AL_EAXREVERB_REFLECTIONS_PAN,[0.25,-0.5,0]);
            efx("GetEffectfv","(II" + fb + ")V",fx,E.AL_EAXREVERB_REFLECTIONS_PAN,dest);
            assert.deepEqual([1,2,3].map(i=>get(dest,i)),[0.25,-0.5,0]);
            assert.equal(dest._pos,1);
        }
        const identical = effect(type);
        efx("Effectf","(IIF)V",identical,E[prefix+"DECAY_TIME"],0.3);
        apply(b,identical);
        assert.deepEqual(original.getChannelData(0),conv.buffer.getChannelData(0));
        apply(b,0);
        assert.equal(conv.buffer,null);
        efx("DeleteAuxiliaryEffectSlots","([I)V",[b,b2]);
        efx("DeleteEffects","([I)V",[fx,identical]);
        disconnected(audio.nodes.slice(start));
        assert.equal(error(),0);
    }
});

test("a real channel ID drives gain, pitch, spatial position and distance on the original graph", () => {
    binding.setContext(audio);
    const calls = [];
    const {id,gain,pan} = channel((p,x) => calls.push([p,x]));
    al("Sourcef","(IIF)V",id,A.AL_GAIN,0.4);
    al11("Sourcef","(IIF)V",id,A.AL_PITCH,0.9);
    al("Sourcef","(IIF)V",id,A.AL_REFERENCE_DISTANCE,2);
    al11("Sourcef","(IIF)V",id,A.AL_MAX_DISTANCE,16);
    assert.equal(gain.gain.value,0.4);
    assert.equal(pan.refDistance,2);
    assert.equal(al("GetSourcef","(II)F",id,A.AL_MAX_DISTANCE),16);
    assert.equal(al("GetSourcef","(II)F",id,A.AL_PITCH),Math.fround(0.9));
    assert.deepEqual(calls,[[A.AL_GAIN,0.4],[A.AL_PITCH,0.9]]);
    al11("Source3f","(IIFFF)V",id,A.AL_POSITION,2,4,8);
    assert.deepEqual([pan.positionX.value,pan.positionY.value,pan.positionZ.value],[2,4,8]);
    al("Sourcefv","(II[F)V",id,A.AL_POSITION,[1,3,5]);
    const xyz = [buffer("Float",1),buffer("Float",1),buffer("Float",1)];
    al("GetSource3f","(II" + fb.repeat(3) + ")V",id,A.AL_POSITION,...xyz);
    assert.deepEqual(xyz.map(v=>get(v,1)),[1,3,5]);
    al11("Sourcei","(III)V",id,A.AL_SOURCE_RELATIVE,1);
    assert.equal(gain.only(),audio.destination);
    assert.equal(al("GetSourcei","(II)I",id,A.AL_SOURCE_RELATIVE),1);
    binding.get().channel(id,A.AL_SOURCE_RELATIVE,0,0,0);
    assert.equal(gain.only(),pan);
    binding.get().channel(id,A.AL_PLAYING,0,0,0);
    assert.equal(al("GetSourcei","(II)I",id,A.AL_SOURCE_STATE),A.AL_PLAYING);
    binding.get().release(id);
    assert.equal(al("IsSource","(I)Z",id),0);
    assert.equal(error(),0);
});

test("four independent sends share slot convolvers and tear down on stop, natural end, or deletion", () => {
    binding.setContext(audio);
    const fx = effect(E.AL_EFFECT_EAXREVERB), f = filter(E.AL_FILTER_LOWPASS,0.5,0.6);
    const slots = Array.from({length:4},slot);
    const start = audio.nodes.length;
    slots.forEach(b=>apply(b,fx));
    const buses = audio.nodes.slice(start).filter(n=>n.type === "convolver");
    assert.equal(buses.length,4);
    const shared = channel();
    send(shared.id,slots[0],0,0);
    assert.equal(shared.pan.outputs.size,2);
    for (const end of ["stop","natural","delete"]) {
        const begin = audio.nodes.length;
        const {id,pan,gain} = channel();
        direct(id,f);
        for (let i=0;i<4;i++) {
            if (i%2) send(id,slots[i],i,f);
            else al11("Sourceiv","(II[I)V",id,0x20006,[slots[i],i,f]);
            assert.deepEqual(sendTuple(id),[slots[i],i,f]);
        }
        const owned = audio.nodes.slice(begin);
        assert.equal(gain.only(),pan);
        assert.equal(pan.outputs.size,5);
        assert.equal(owned.length,12);
        const targets = [...pan.outputs].map(n=>{
            assert.equal(n.type,"lowpass");
            assert.equal(n.only().gain.value,0.5);
            return n.only().only();
        });
        assert.deepEqual(new Set(targets),new Set([audio.destination,...buses]));
        al("Sourcei","(III)V",id,A.AL_SOURCE_RELATIVE,1);
        assert.equal(gain.outputs.size,5);
        assert.equal(pan.outputs.size,0);
        send(id,0,3,0);
        assert.equal(gain.outputs.size,4);
        if (end === "stop") al11("SourceStop","(I)V",id);
        if (end === "natural") binding.get().release(id);
        if (end === "delete") al("DeleteSources","(I)V",id);
        disconnected(owned);
        if (end === "stop") binding.get().release(id);
        assert.equal(shared.pan.outputs.size,2);
        for (const bus of buses) assert.equal(bus.only().only(),audio.destination);
    }
    const other = [...shared.pan.outputs].find(n=>n.type==="gain");
    assert.equal(other.only(),buses[0]);
    efx("DeleteAuxiliaryEffectSlots","([I)V",slots);
    assert.equal(shared.pan.only(),audio.destination);
    binding.get().release(shared.id);
    disconnected(audio.nodes.slice(start));
    efx("DeleteFilters","(I)V",f);
    efx("DeleteEffects","(I)V",fx);
    assert.equal(error(),0);
});

test("standalone mixin callbacks keep the same receiver and source across position and play", () => {
    binding.setContext(audio);
    const got = [];
    const off = ["audioInit","audioPosition","audioPlay"].map(name => rt.registerHook("test",name,ev=>{
        got.push([name,ev._ctorReceiver,ev.value]);
    }));
    bridge.dispatchAudioInit();
    const s = channel();
    const attenuation = rt.registerHook("test","audioAttenuation",ev => { ev.returnValue = ev.value / 2; });
    binding.get().channel(s.id,A.AL_MAX_DISTANCE,24,0,0);
    assert.equal(s.pan.maxDistance,12);
    attenuation();
    binding.get().channel(s.id,A.AL_POSITION,3,7,2);
    binding.get().channel(s.id,A.AL_PLAYING,0,0,0);
    assert.deepEqual(got.map(r=>r[0]),["audioInit","audioPosition","audioPlay"]);
    assert.equal(got[1][1],got[2][1]);
    assert.equal(got[1][2].x,3);
    const peer = got[2][1];
    assert.equal(rt.getField(peer,"com/mojang/blaze3d/audio/Channel","source","I"),s.id);
    assert.equal(rt.invokeVirtual(peer,"getSource","()I",[]),s.id);
    binding.get().release(s.id);
    off.forEach(f=>f());
});

test("Sound Physics is client-only and installable by either slug and by Modrinth project ID", () => {
    const modrinth = sandbox.MinecraftWebModrinth;
    const src = read("target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js");
    assert.match(src.match(/const ENGINE_CLIENT_ONLY_IDS=new Set\(\[([\s\S]+?)\]\)/)[1],/"sound_physics_remastered"/);
    for (const id of ["sound_physics_remastered","sound-physics-remastered","qyVF9oeo"]) {
        assert.equal(translator.isImpossibleModId(id),false);
        assert.equal(modrinth.isImpossibleMod(id,"qyVF9oeo"),false);
    }
    assert.equal(modrinth.isImpossibleMod("sodium","AANobbMI"),true);
    assert.equal(translator.isImpossibleModId("sodium"),true);
});

test("distance attenuation follows auto flags, listener movement and the slot's room rolloff", async () => {
    binding.setContext(audio);
    audio.listener = {positionX:{value:0},positionY:{value:0},positionZ:{value:0}};
    const s = channel(), b = slot(), f = filter(1), fx = effect(E.AL_EFFECT_REVERB);
    apply(b,fx);
    direct(s.id,f);
    const dry = s.pan.only();
    send(s.id,b,0,f);
    const wet = [...s.pan.outputs].find(node=>node!==dry);
    al("Source3f","(IIFFF)V",s.id,A.AL_POSITION,10,0,0);
    al("Sourcef","(IIF)V",s.id,E.AL_AIR_ABSORPTION_FACTOR,2);
    assert.ok(dry.frequency.value < 20000);
    assert.equal(dry.frequency.value,wet.frequency.value);
    al("Sourcei","(III)V",s.id,E.AL_DIRECT_FILTER_GAINHF_AUTO,0);
    assert.equal(dry.frequency.value,20000);
    assert.ok(wet.frequency.value < 20000);
    efx("Effectf","(IIF)V",fx,E.AL_REVERB_ROOM_ROLLOFF_FACTOR,1);
    await Promise.resolve();
    assert.equal(wet.only().gain.value,0.1);
    efx("AuxiliaryEffectSloti","(III)V",b,E.AL_EFFECTSLOT_AUXILIARY_SEND_AUTO,0);
    assert.equal(wet.only().gain.value,1);
    audio.listener.positionX.value = 10;
    binding.get().listenerMoved();
    assert.equal(wet.frequency.value,20000);
    binding.get().release(s.id);
    efx("DeleteEffects","(I)V",fx);
    efx("DeleteFilters","(I)V",f);
    efx("DeleteAuxiliaryEffectSlots","(I)V",b);
    delete audio.listener;
    assert.equal(error(),0);
});

test("compiled mod engine registers OpenAL before its early return, sharing the TeaVM device", () => {
    const table = {strings:[],classes:[],allocs:[]};
    const engine = translator.createRuntime({engine:{table,keepStandIns:true,classBytes:()=>null,ported:{}}});
    bridge.install(engine);
    const f = engine.invokeStatic(prefix+"EXTEfx","alGenFilters","()I",[]);
    assert.equal(efx("IsFilter","(I)Z",f),1);
    const id = al("GenSources","()I");
    engine.invokeStatic(prefix+"AL11","alSourcei","(III)V",[id,E.AL_DIRECT_FILTER,f]);
    assert.equal(al("GetSourcei","(II)I",id,E.AL_DIRECT_FILTER),f);
    al("DeleteSources","(I)V",id);
    efx("DeleteFilters","(I)V",f);
    assert.equal(error(),0);
});

test("ChannelAccessor and a direct source shadow share lazy registration before an audio gesture", () => {
    const ctx = vm.createContext({console,TextEncoder,TextDecoder,performance,URL,setTimeout,clearTimeout,atob,btoa});
    ctx.self = ctx.window = ctx;
    const src = read("target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js");
    vm.runInContext(src.replace("function override(c,md){","globalThis.override=override; function override(c,md){"),ctx);
    const name = "com/mojang/blaze3d/audio/Channel";
    const table = {strings:[name,"getSource","()I","source","I"],classes:[[0,-1,1,0,[],[1,2,1,3],[3,4,2,3]]],allocs:[]};
    const r = ctx.EaglerJvmTranslator.createRuntime({engine:{table,ported:{},classBytes:()=>null}});
    r._engine.attach({x_thread:()=>({}),t__I_0:(slot,obj)=>{
        if (slot===0 && !obj.ended && !obj.source) obj.source=binding.get().register(null,null,()=>{});
        return obj.source;
    }});
    const c = r._resolveClassNoInit(name);
    const getter = c.methodDefs["getSource()I"];
    getter.annotations = [{internalName:"org/spongepowered/asm/mixin/gen/Accessor",values:{target:"source:I"}}];
    ctx.override(c,getter);
    const receiver = r._engine.imports.wrap(0,{source:0});
    const id = r.getField(receiver,name,"source","I");
    assert.equal(al("IsSource","(I)Z",id),1);
    assert.equal(r.invokeVirtual(receiver,"getSource","()I",[]),id);
    al("Sourcef","(IIF)V",id,E.AL_AIR_ABSORPTION_FACTOR,1);
    assert.equal(error(),0);
    binding.get().release(id);
    receiver.__e.ended=true;
    receiver.__e.source=0;
    assert.equal(r.getField(receiver,name,"source","I"),0);
});

test("library cleanup cancels pending updates and disconnects dry, send and wet nodes", async () => {
    binding.setContext(audio);
    const start = audio.nodes.length;
    const src = channel(), fx = effect(E.AL_EFFECT_REVERB), b = slot();
    apply(b,fx);
    send(src.id,b,3,filter(1));
    efx("Effectf","(IIF)V",fx,E.AL_REVERB_GAIN,0.3);
    const n = audio.buffers.length;
    binding.close();
    await Promise.resolve();
    assert.equal(binding.active,null);
    assert.equal(audio.buffers.length,n);
    disconnected(audio.nodes.slice(start));
});

// Compile the handler's Args.set(1, buffer) call. Its nested MemoryStack
// frame is already gone by the time the restored Library invokes ALC10.
function modifiedAttributes() {
    const owner = "org/spongepowered/asm/mixin/injection/invoke/arg/Args";
    const cls = {name:"com/mojang/blaze3d/audio/Library",
        cp:[null,{tag:10,owner,name:"set",descriptor:"(ILjava/lang/Object;)V"}]};
    const set = rt.compileMethod(cls,{name:"modifyContext",descriptor:"(L"+owner+";"+ib+")V",accessFlags:9,
        code:{bytes:Uint8Array.from([0x2a,0x04,0x2b,0xb6,0,1,0xb1]),maxLocals:2,maxStack:3,exceptionTable:[]}});
    const args = {__cls:owner,_values:[null,null]};
    const buf = buffer("Int",6);
    const values = Int32Array.of(0x199a,1,E.ALC_MAX_AUXILIARY_SENDS,4,0,0);
    rt._buffers.store(buf,1,values,0,6);
    buf.__e = {}; // Engine-backed view, so closing the frame invalidates its storage.
    set(rt,[args,buf]);
    assert.equal(buf._pos,1);
    rt._buffers.store(buf,1,values.fill(-1),0,6);
    assert.deepEqual(Array.from({length:6},(_,i)=>get(args._values[1],i)),[0x199a,1,0x20003,4,0,0]);
    return args._values[1];
}

test("restored Library.init and Sound Physics setupEFX share deferred WebAudio through cleanup", () => {
    binding.close();
    binding.setContext(null);
    const d = alc("OpenDevice","(Ljava/lang/CharSequence;)J",null);
    assert.ok(Number(d)>0);
    assert.equal(alcError(d),0);
    for (const key of [C.ALC_DEVICE_SPECIFIER,binding.constants.ALC11.ALC_ALL_DEVICES_SPECIFIER])
        assert.equal(alc("GetString","(JI)Ljava/lang/String;",d,key),"WebAudio");
    const caps = call("ALC","createCapabilities","(J)L"+prefix+"ALCCapabilities;",d);
    assert.equal(rt.getField(caps,prefix+"ALCCapabilities","OpenALC11","Z"),1);
    assert.equal(rt.getField(caps,prefix+"ALCCapabilities","ALC_SOFT_HRTF","Z"),0);
    assert.equal(alc("GetInteger","(JI)I",d,0x1994),0);
    const ctx = alc("CreateContext","(J"+ib+")J",d,modifiedAttributes());
    assert.ok(Number(ctx)>0);
    assert.equal(alcError(d),0);
    assert.equal(alc("MakeContextCurrent","(J)Z",ctx),1);
    const n = alc("GetInteger","(JI)I",d,C.ALC_ATTRIBUTES_SIZE), attrs = buffer("Int",n);
    alc("GetIntegerv","(JI"+ib+")V",d,C.ALC_ALL_ATTRIBUTES,attrs);
    assert.equal(attrs._pos,1);
    assert.deepEqual(Array.from({length:n},(_,i)=>get(attrs,i+1)),
        [C.ALC_FREQUENCY,48000,0x1010,96,0x1011,12,E.ALC_MAX_AUXILIARY_SENDS,4,0]);
    const alCaps = call("AL","createCapabilities","(L"+prefix+"ALCCapabilities;)L"+prefix+"ALCapabilities;",caps);
    for (const key of ["AL_EXT_source_distance_model","AL_EXT_LINEAR_DISTANCE"]) {
        assert.equal(rt.getField(alCaps,prefix+"ALCapabilities",key,"Z"),1);
        assert.equal(al("IsExtensionPresent","(Ljava/lang/CharSequence;)Z",key),1);
    }
    al("Enable","(I)V",0x200);
    assert.equal(al("IsEnabled","(I)Z",0x200),1);
    assert.equal(error(),0);
    assert.equal(alc("GetCurrentContext","()J"),ctx);
    assert.equal(alc("GetContextsDevice","(J)J",ctx),d);
    assert.equal(alc("IsExtensionPresent","(JLjava/lang/CharSequence;)Z",d,"ALC_EXT_EFX"),1);
    assert.equal(alc("GetInteger","(JI)I",d,E.ALC_MAX_AUXILIARY_SENDS),4);
    const slots = Array.from({length:4},slot);
    const filters = Array.from({length:5},()=>filter(E.AL_FILTER_LOWPASS,0.5,0.75));
    for (const b of slots) {
        efx("AuxiliaryEffectSloti","(III)V",b,E.AL_EFFECTSLOT_AUXILIARY_SEND_AUTO,1);
        const fx = effect(E.AL_EFFECT_EAXREVERB);
        efx("Effectf","(IIF)V",fx,E.AL_EAXREVERB_DECAY_TIME,1.25);
        apply(b,fx);
    }
    assert.equal(error(),0);
    assert.equal(binding.context,null);
    const start = audio.nodes.length;
    binding.setContext(audio);
    assert.equal(audio.nodes.slice(start).filter(node=>node.type==="convolver").length,4);
    const control = [];
    const {id,pan} = channel(p=>control.push(p));
    assert.equal(al("GetSourcei","(II)I",id,A.AL_SOURCE_RELATIVE),0);
    al("Sourcei","(III)V",id,A.AL_DISTANCE_MODEL,binding.constants.AL11.AL_LINEAR_DISTANCE);
    al("Sourcef","(IIF)V",id,A.AL_MAX_DISTANCE,16);
    al("DistanceModel","(I)V",A.AL_NONE);
    assert.equal(al("GetInteger","(I)I",A.AL_DISTANCE_MODEL),A.AL_NONE);
    assert.equal(pan.distanceModel,"linear");
    assert.equal(al("GetSourcef","(II)F",id,A.AL_MAX_DISTANCE),16);
    al("Disable","(I)V",0x200);
    assert.equal(pan.rolloffFactor,0);
    al("Enable","(I)V",0x200);
    assert.equal(pan.rolloffFactor,1);
    slots.forEach((b,i)=>send(id,b,i,filters[i]));
    direct(id,filters[4]);
    al11("Sourcef","(IIF)V",id,E.AL_AIR_ABSORPTION_FACTOR,1);
    assert.equal(pan.outputs.size,5);
    assert.equal(error(),0);
    assert.equal(alcError(d),0);
    alc("DestroyContext","(J)V",ctx);
    assert.deepEqual(control,[A.AL_STOPPED]);
    assert.equal(Number(alc("GetCurrentContext","()J")),0);
    disconnected(audio.nodes.slice(start));
    assert.equal(alc("CloseDevice","(J)Z",d),1);
    assert.equal(Number(alc("GetCurrentContext","()J")),0);
    assert.equal(error(),0);
    assert.equal(binding.active,null);
    assert.equal(binding.context,audio);
});

test("ALC rejects invalid devices, attributes and stale contexts independently of AL errors", () => {
    binding.close();
    assert.equal(Number(alc("OpenDevice","(Ljava/lang/CharSequence;)J","missing")),0);
    const d = alc("OpenDevice","(Ljava/nio/ByteBuffer;)J",null);
    assert.equal(alcError(d),0);
    assert.equal(Number(alc("CreateContext","(J[I)J",0n,null)),0);
    assert.equal(alcError(0n),C.ALC_INVALID_DEVICE);
    assert.equal(Number(alc("CreateContext","(J[I)J",d,[E.ALC_MAX_AUXILIARY_SENDS,2])),0);
    assert.equal(alcError(d),C.ALC_INVALID_VALUE);
    const ctx = alc("CreateContext","(J[I)J",d,[E.ALC_MAX_AUXILIARY_SENDS,2,0]);
    assert.equal(alc("MakeContextCurrent","(J)Z",ctx),1);
    assert.equal(alc("GetInteger","(JI)I",d,E.ALC_MAX_AUXILIARY_SENDS),2);
    const id = al("GenSources","()I");
    send(id,slot(),2,0);
    assert.equal(error(),A.AL_INVALID_VALUE);
    assert.equal(alcError(d),0);
    assert.equal(alc("CloseDevice","(J)Z",d),0);
    assert.equal(alcError(d),C.ALC_INVALID_DEVICE);
    assert.equal(alc("MakeContextCurrent","(J)Z",0n),1);
    assert.equal(Number(alc("GetCurrentContext","()J")),0);
    assert.equal(alcError(d),0);
    alc("DestroyContext","(J)V",ctx);
    const fresh = alc("CreateContext","(J"+ib+")J",d,null);
    assert.equal(alc("MakeContextCurrent","(J)Z",fresh),1);
    assert.equal(alc("MakeContextCurrent","(J)Z",ctx),0);
    assert.equal(alcError(d),C.ALC_INVALID_CONTEXT);
    assert.equal(alc("GetCurrentContext","()J"),fresh);
    alc("DestroyContext","(J)V",fresh);
    assert.equal(alc("CloseDevice","(J)Z",d),1);
    assert.equal(error(),A.AL_NO_ERROR);
});
