import assert from "node:assert/strict";
import test from "node:test";
import {readFileSync} from "node:fs";
import vm from "node:vm";

const context=vm.createContext({console,TextEncoder,TextDecoder,performance,setTimeout,clearTimeout,atob,btoa,URL});
context.window=context.self=context;
const source=new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js",import.meta.url);
vm.runInContext(readFileSync(source,"utf8"),context);

// Method and static field share a Wasm signature. Slot 0 is the ordinary
// accessor. Slot 1 is the getter for its live backing field.
function fixture({enumType=true,readable=true,final=true}={}) {
    const name="fixture/Axis",type="[L"+name+";",descriptor="()"+type;
    const table={strings:[name,"values",descriptor,"all",type],allocs:[],
        classes:[[0,0,enumType?0x4000:0,0,[],[1,2,9,1],[3,4,final?0x101a:0x100a,+readable]]]};
    const rt=context.EaglerJvmTranslator.createRuntime({engine:{table,keepStandIns:true}});
    const c={name,_eng:0,_engFields:new Map([["all\0"+type,0]]),cp:[
        null,{tag:9,owner:name,name:"all",descriptor:type},
        {tag:10,owner:type,name:"clone",descriptor:"()Ljava/lang/Object;"},{tag:7,name:type}
    ]};
    const md={name:"values",descriptor,accessFlags:9,
        code:{bytes:Uint8Array.from([178,0,1,182,0,2,192,0,3,176]),exceptionTable:[]}};
    const calls=[],live=rt._newObjectArray(name,2),fallback={};
    live[0]={id:1};live[1]={id:2};live.__e={};
    let field=live;
    rt._engine.attach({x_thread:()=>({}),t__L_0(slot,self){
        assert.equal(self,null);
        calls.push(slot);
        return slot===0?fallback:field;
    }});
    return {calls,rt,live,fallback,c,md,compile:()=>rt._engine.compile(c,md),clear:()=>{field=null;}};
}

test("compiled enum values return separate, correctly typed copies of the current constants",()=>{
    const f=fixture(),read=f.compile();
    const first=read(f.rt,[]),second=read.__direct(f.rt);
    assert.notStrictEqual(first,f.live);
    assert.notStrictEqual(first,second);
    assert.strictEqual(first[1],f.live[1]);
    assert.equal(first.__cls,f.live.__cls);
    assert.equal(first.__elemType,f.live.__elemType);
    assert.equal(first.__e,undefined);
    first[0]=null;
    assert.strictEqual(f.live[0],second[0]);
    f.live[0]=f.live[1];
    assert.strictEqual(read(f.rt,[])[0],first[1]);
    assert.notStrictEqual(second[0],f.live[0]);
    f.clear();
    assert.strictEqual(read(f.rt,[]),f.fallback);
    assert.deepEqual(f.calls,[1,1,1,1,0]);
});

test("unknown, changed or unavailable accessor bodies stay on the ordinary method path",()=>{
    for (const mutate of [f=>f.md.code.bytes[0]=180,f=>f.md.code.bytes[3]=184,
        f=>f.md.code.bytes[6]=0,f=>f.md.code.bytes[9]=177,f=>f.md.code.exceptionTable.push({}),
        f=>f.md.accessFlags|=32,f=>f.c.cp[1].owner="other/Axis",f=>f.c.cp[1].name="second",
        f=>f.c.cp[1].descriptor="I",f=>f.c.cp[2].name="other",f=>f.c.cp[2].owner="other/Type",
        f=>f.c.cp[2].descriptor="()I",f=>f.c.cp[3].name="[Ljava/lang/Object;",f=>f.c.cp=null]) {
        const f=fixture();
        mutate(f);
        assert.strictEqual(f.compile()(f.rt,[]),f.fallback,String(mutate));
        assert.deepEqual(f.calls,[0]);
    }
    for (const fields of [{enumType:false},{readable:false},{final:false}]) {
        const f=fixture(fields);
        assert.strictEqual(f.compile()(f.rt,[]),f.fallback);
        assert.deepEqual(f.calls,[0]);
    }
});

test("wrap() does not freeze ordinal=0/name=null on uninitialized engine enum constants",()=>{
    const name="fixture/Dir";
    const table={strings:[name,"java/lang/Enum","<init>","(Ljava/lang/String;I)V"],allocs:[],
        classes:[[0,1,0x4031,0,[],[2,3,2,3],[]]]};
    const rt=context.EaglerJvmTranslator.createRuntime({engine:{table,keepStandIns:true}});
    const state=new Map();
    const rawA={}, rawB={};
    state.set(rawA,{name:null,ordinal:0});     // uninitialized (entering redirected <init>)
    state.set(rawB,{name:"UP",ordinal:1});     // already initialized
    const exports={
        x_thread:()=>({}),
        x_name:x=>state.get(x).name,
        x_ordinal:x=>state.get(x).ordinal,
        x_js:()=>null
    };
    const imports={};
    rt._engine.install(imports);
    rt._engine.attach(exports);
    const wrappedA=imports.webeng.wrap(0,rawA);
    const wrappedB=imports.webeng.wrap(0,rawB);
    // Simulate engine web$own$<init> completing Enum.<init>("NORTH", 2) on rawA.
    state.set(rawA,{name:"NORTH",ordinal:2});
    assert.equal(wrappedA._ordinal,2);
    assert.equal(wrappedA._enumName,"NORTH");
    assert.equal(wrappedB._ordinal,1);
    assert.equal(wrappedB._enumName,"UP");
});

test("attach() disables StateHolder.$assertionsDisabled when writable in engine table",()=>{
    const sh="net/minecraft/world/level/block/state/StateHolder";
    const table={strings:[sh,"$assertionsDisabled","Z"],allocs:[],
        classes:[[0,-1,0x421,0,[],[],[1,2,0x1018,3]]]};
    const rt=context.EaglerJvmTranslator.createRuntime({engine:{table,keepStandIns:true}});
    let written=null;
    rt._engine.attach({
        x_thread:()=>({}),
        t_I_V_0(slot,self,val){ written={slot,self,val}; }
    });
    assert.deepEqual(written,{slot:0,self:null,val:1});
});

test("LinkedTransferQueue implements TransferQueue/BlockingQueue operations",()=>{
    const rt=context.EaglerJvmTranslator.getSharedRuntime();
    const q=rt.newInstance("java/util/concurrent/LinkedTransferQueue");
    rt.invokeSpecial(q,"java/util/concurrent/LinkedTransferQueue","<init>","()V",[]);
    assert.equal(rt.isInstanceOf(q,"java/util/concurrent/TransferQueue"),true);
    assert.equal(rt.isInstanceOf(q,"java/util/concurrent/BlockingQueue"),true);
    assert.equal(rt.invokeVirtual(q,"hasWaitingConsumer","()Z",[]),0);
    assert.equal(rt.invokeVirtual(q,"getWaitingConsumerCount","()I",[]),0);
    assert.equal(rt.invokeVirtual(q,"tryTransfer","(Ljava/lang/Object;)Z",["a"]),0);
    rt.invokeVirtual(q,"transfer","(Ljava/lang/Object;)V",["a"]);
    rt.invokeVirtual(q,"offer","(Ljava/lang/Object;)Z",["b"]);
    assert.equal(rt.invokeVirtual(q,"poll","()Ljava/lang/Object;",[]),"a");
    assert.equal(rt.invokeVirtual(q,"take","()Ljava/lang/Object;",[]),"b");
    assert.equal(rt.invokeVirtual(q,"poll","()Ljava/lang/Object;",[]),null);
    assert.throws(()=>rt.invokeVirtual(q,"transfer","(Ljava/lang/Object;)V",[null]),e=>e.__cls==="java/lang/NullPointerException");
});

test("attach() overrides TextureUtil.readResource(InputStream) to bypass missing TeaVM Channels",()=>{
    const tu="com/mojang/blaze3d/platform/TextureUtil";
    const desc="(Ljava/io/InputStream;)Ljava/nio/ByteBuffer;";
    const table={strings:[tu,"readResource",desc],allocs:[],
        classes:[[0,-1,0x21,0,[],[1,2,9,1],[]]]};
    const rt=context.EaglerJvmTranslator.createRuntime({engine:{table,keepStandIns:true}});
    let wasmCalled=false;
    rt._engine.attach({
        x_thread:()=>({}),
        t_L_L_0(){ wasmCalled=true; throw new Error("WASM Channels.newChannel should not run"); }
    });
    const allocs=[];
    rt.registerNativeClass("org/lwjgl/system/MemoryUtil",{
        staticMethods:{
            "memAlloc(I)Ljava/nio/ByteBuffer;"(cap){
                const buf={__cls:"java/nio/ByteBuffer",data:new Uint8Array(cap),pos:0,lim:cap};
                allocs.push(buf);
                return buf;
            }
        }
    });
    rt.registerNativeClass("java/nio/ByteBuffer",{
        methods:{
            "put([B)Ljava/nio/ByteBuffer;"(arr){
                for(let i=0;i<arr.length;i++)this.data[this.pos++]=arr[i]&255;
                return this;
            },
            "flip()Ljava/nio/Buffer;"(){ this.lim=this.pos; this.pos=0; return this; }
        }
    });
    const payload=Uint8Array.from([0x89,0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a,1,2,3]);
    let cursor=0;
    const stream={__cls:"java/io/InputStream"};
    rt.registerNativeClass("java/io/InputStream",{
        methods:{
            "read([BII)I"(dst,off,len){
                if(cursor>=payload.length)return -1;
                const take=Math.min(4,len,payload.length-cursor);
                for(let i=0;i<take;i++)dst[off+i]=(payload[cursor++]<<24)>>24;
                return take;
            }
        }
    });
    const c={name:tu,_eng:0};
    const md={name:"readResource",descriptor:desc,accessFlags:9,code:null};
    const fn=rt._engine.compile(c,md);
    assert.ok(fn!==null);
    const out=fn(rt,[stream]);
    assert.equal(wasmCalled,false);
    assert.equal(allocs.length,1);
    assert.equal(out.pos,0);
    assert.equal(out.lim,payload.length);
    assert.deepEqual(Array.from(out.data.slice(0,out.lim)),Array.from(payload));
    // Empty stream returns a valid flipped 0-limit buffer.
    const empty=fn(rt,[stream]);
    assert.equal(empty.pos,0);
    assert.equal(empty.lim,0);
    // Null input throws NullPointerException.
    assert.throws(()=>fn(rt,[null]),e=>e.__cls==="java/lang/NullPointerException");
});

test("org/lwjgl/stb/STBImage decodes via NativeImage into 1/2/3/4 channels with flip and error handling",()=>{
    const rt=context.EaglerJvmTranslator.createRuntime();
    let closed=0,freed=0,nfreed=0;
    // 2x2 ABGR image: row0=[gray 0x40, red (200,0,0,255)], row1=[gray 0xC0, green (0,100,0,128)]
    const abgr=Int32Array.from([
        (255<<24)|(0x40<<16)|(0x40<<8)|0x40,
        (255<<24)|(0<<16)|(0<<8)|200,
        (255<<24)|(0xC0<<16)|(0xC0<<8)|0xC0,
        (128<<24)|(0<<16)|(100<<8)|0
    ]);
    abgr.__cls="[I";abgr.__elemType="I";
    rt.registerNativeClass("com/mojang/blaze3d/platform/NativeImage",{
        methods:{
            "getWidth()I"(){return 2;},
            "getHeight()I"(){return 2;},
            "getPixelsABGR()[I"(){return abgr;},
            "close()V"(){closed++;}
        },
        staticMethods:{
            "read(Ljava/nio/ByteBuffer;)Lcom/mojang/blaze3d/platform/NativeImage;"(b){
                if(b._bad)throw rt.makeException("java/io/IOException","bad png");
                return {__cls:"com/mojang/blaze3d/platform/NativeImage"};
            }
        }
    });
    rt.registerNativeClass("org/lwjgl/system/MemoryUtil",{
        staticMethods:{
            "memAlloc(I)Ljava/nio/ByteBuffer;"(cap){return{__cls:"java/nio/ByteBuffer",data:new Uint8Array(cap),pos:0,lim:cap};},
            "memFree(Ljava/nio/ByteBuffer;)V"(){freed++;},
            "nmemFree(J)V"(){nfreed++;}
        }
    });
    rt.registerNativeClass("java/nio/ByteBuffer",{
        methods:{
            "put([B)Ljava/nio/ByteBuffer;"(arr){for(let i=0;i<arr.length;i++)this.data[this.pos++]=arr[i]&255;return this;},
            "flip()Ljava/nio/Buffer;"(){this.lim=this.pos;this.pos=0;return this;}
        }
    });
    const mkIntBuf=()=>({__cls:"java/nio/IntBuffer",v:new Int32Array(1)});
    rt.registerNativeClass("java/nio/IntBuffer",{
        methods:{"put(II)Ljava/nio/IntBuffer;"(idx,val){this.v[idx]=val|0;return this;}}
    });
    const stb="org/lwjgl/stb/STBImage";
    const loadD="(Ljava/nio/ByteBuffer;Ljava/nio/IntBuffer;Ljava/nio/IntBuffer;Ljava/nio/IntBuffer;I)Ljava/nio/ByteBuffer;";
    const x=mkIntBuf(),y=mkIntBuf(),comp=mkIntBuf();
    const okBuf={__cls:"java/nio/ByteBuffer"};
    // 1-channel LUMINANCE (used by Flywheel NoiseTextures.readLuminance)
    const lum=rt.invokeStatic(stb,"stbi_load_from_memory",loadD,[okBuf,x,y,comp,1]);
    assert.equal(x.v[0],2);assert.equal(y.v[0],2);assert.equal(comp.v[0],4);
    assert.equal(lum.lim,4);
    assert.deepEqual(Array.from(lum.data),[0x40,(200*77)>>8,0xC0,(100*150)>>8]);
    assert.equal(rt.invokeStatic(stb,"stbi_failure_reason","()Ljava/lang/String;",[]),null);
    // Vertical flip + 4-channel RGBA
    rt.invokeStatic(stb,"stbi_set_flip_vertically_on_load","(Z)V",[1]);
    const rgba=rt.invokeStatic(stb,"stbi_load_from_memory",loadD,[okBuf,x,y,comp,4]);
    rt.invokeStatic(stb,"stbi_set_flip_vertically_on_load","(Z)V",[0]);
    assert.equal(rgba.lim,16);
    assert.deepEqual(Array.from(rgba.data.slice(0,8)),[0xC0,0xC0,0xC0,255,0,100,0,128]);
    // stbi_info_from_memory
    const ix=mkIntBuf(),iy=mkIntBuf(),ic=mkIntBuf();
    assert.equal(rt.invokeStatic(stb,"stbi_info_from_memory","(Ljava/nio/ByteBuffer;Ljava/nio/IntBuffer;Ljava/nio/IntBuffer;Ljava/nio/IntBuffer;)Z",[okBuf,ix,iy,ic]),1);
    assert.deepEqual([ix.v[0],iy.v[0],ic.v[0]],[2,2,4]);
    // Error returns null and sets failure reason
    assert.equal(rt.invokeStatic(stb,"stbi_load_from_memory",loadD,[{__cls:"java/nio/ByteBuffer",_bad:true},x,y,comp,1]),null);
    assert.ok(String(rt.invokeStatic(stb,"stbi_failure_reason","()Ljava/lang/String;",[])).includes("bad png"));
    // Free helpers
    rt.invokeStatic(stb,"stbi_image_free","(Ljava/nio/ByteBuffer;)V",[lum]);
    rt.invokeStatic(stb,"nstbi_image_free","(J)V",[1234n]);
    assert.equal(closed,3);assert.equal(freed,1);assert.equal(nfreed,1);
});
