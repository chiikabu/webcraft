import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import test from "node:test";
import vm from "node:vm";

const ctx=vm.createContext({console,TextEncoder,TextDecoder,URL,performance,setTimeout,clearTimeout,atob,btoa});
ctx.self=ctx.window=ctx;
for (const part of ["translator","bridge"]) {
    const file=new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-"+part+".js",import.meta.url);
    vm.runInContext(readFileSync(file,"utf8"),ctx);
}
const r=ctx.EaglerJvmTranslator.getSharedRuntime();
function make(type,desc="()V",...args) {
    const obj=r.newInstance(type);
    r.invokeSpecial(obj,type,"<init>",desc,args);
    return obj;
}
const invoke=(obj,name,desc,...args)=>r.invokeVirtual(obj,name,desc,args);
const gson=make("com/google/gson/Gson");
const value="🌿\n漢字\u0000\"";
const json=JSON.stringify(value);
const append=(w,v=value)=>invoke(gson,"toJson","(Ljava/lang/Object;Ljava/lang/Appendable;)V",v,w);
const text=w=>invoke(w,"toString","()Ljava/lang/String;");
const close=w=>invoke(w,"close","()V");

test("Gson writes strings, trees, nulls and typed values to character destinations",()=>{
    const tree=r.invokeStatic("com/google/gson/JsonParser","parseString",
        "(Ljava/lang/String;)Lcom/google/gson/JsonElement;",['{"n":2}']);
    const type=r.invokeVirtual(value,"getClass","()Ljava/lang/Class;",[]);
    for(const name of ["java/io/StringWriter","java/io/CharArrayWriter","java/lang/StringBuilder","java/lang/StringBuffer"]) {
        const w=make(name);
        append(w);
        append(w,null);
        invoke(gson,"toJson","(Lcom/google/gson/JsonElement;Ljava/lang/Appendable;)V",tree,w);
        invoke(gson,"toJson","(Ljava/lang/Object;Ljava/lang/reflect/Type;Ljava/lang/Appendable;)V",value,type,w);
        assert.equal(text(w),json+'null{"n":2}'+json,name);
    }
    assert.equal(invoke(gson,"toJson","(Ljava/lang/Object;Ljava/lang/reflect/Type;)Ljava/lang/String;",value,type),json);
    assert.throws(()=>append(null),e=>e.__cls==="java/lang/NullPointerException");
});

test("Gson leaves a buffered UTF-8 file open for the caller",()=>{
    const path="gson-regression.json";
    const file=make("java/io/FileWriter","(Ljava/lang/String;)V",path);
    const w=make("java/io/BufferedWriter","(Ljava/io/Writer;)V",file);
    const read=()=>new TextDecoder().decode(r.__bridgeCtx._io.readFile(path));
    append(w);
    assert.equal(read(),"");
    invoke(w,"flush","()V");
    assert.equal(read(),json);
    append(w);
    close(w);
    assert.equal(read(),json+json);
    assert.throws(()=>append(w),e=>e.__cls==="com/google/gson/JsonIOException" &&
        r.isInstanceOf(e,"com/google/gson/JsonParseException") &&
        invoke(e,"getCause","()Ljava/lang/Throwable;").__cls==="java/io/IOException");
    assert.equal(read(),json+json);
});

test("Gson preserves append overloads and wraps only IOExceptions",()=>{
    const name="fixture/Append";
    let error;
    r.registerNativeClass(name,{superName:"java/lang/Object",interfaces:["java/lang/Appendable"],methods:{
        "append(C)Ljava/lang/Appendable;"(){throw Error("wrong overload");},
        "append(Ljava/lang/CharSequence;)Ljava/lang/Appendable;"(s){
            if(error) throw error;
            this.received=s;
            return this;
        }
    }});
    const a=r.newInstance(name,[]);
    append(a);
    assert.equal(a.received,json);
    error=r.makeException("java/io/FileNotFoundException","gone");
    assert.throws(()=>append(a),e=>e.__cls==="com/google/gson/JsonIOException" &&
        invoke(e,"getCause","()Ljava/lang/Throwable;")===error);
    error=r.makeException("java/lang/IllegalStateException","state");
    assert.throws(()=>append(a),e=>e===error);
});

test("JsonParser engine fallback calls original parseReader(Reader) without recursing through parseString",()=>{
    const engCtx=vm.createContext({
        console,TextEncoder,TextDecoder,URL,performance,setTimeout,clearTimeout,atob,btoa,
        Uint8Array,Int8Array,Int16Array,Uint16Array,Int32Array,Float32Array,Float64Array,
        BigInt64Array,DataView,ArrayBuffer,
    });
    engCtx.self=engCtx.window=engCtx;
    for (const part of ["translator","bridge"]) {
        const file=new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-"+part+".js",import.meta.url);
        vm.runInContext(readFileSync(file,"utf8"),engCtx);
    }
    const em=engCtx.EaglerJvmTranslator.engineMods({
        side:"client",
        table:{allocs:[],strings:["net/minecraft/util/StrictJsonParser","java/lang/Object"],classes:[[0,1,33,0,[],[],[]]]},
        jars:[],
    });
    const rt=em.runtime;
    em.attach(new Proxy({},{
        get(_t,prop){
            if(prop==="x_fsMount"||prop==="x_initializeClass")return undefined;
            if(prop==="x_thread"||prop==="x_peerClass"||prop==="x_classOf")return()=>({});
            if(prop==="x_peer")return v=>({_v:v});
            return()=>0;
        },
    }));
    em.load();

    let strictCalls=0;
    const sjpCls=rt._resolveClassNoInit("net/minecraft/util/StrictJsonParser");
    sjpCls.methods["parse(Ljava/lang/String;)Lcom/google/gson/JsonElement;"]=function(raw){
        strictCalls++;
        const s=typeof raw==="string"?raw:rt.asJsString(raw);
        try{return rt._jsToGsonEl(JSON.parse(s));}
        catch(e){throw rt.makeException("com/google/gson/JsonSyntaxException",String(e.message||e));}
    };

    // Register minimal JsonReader so parseReader(Reader) -> new JsonReader(reader) preserves _reader.
    rt.registerNativeClass("com/google/gson/stream/JsonReader",{
        engine:true,
        methods:{
            "<init>(Ljava/io/Reader;)V"(reader){this._reader=reader;},
        },
    });

    // Mark native JsonParser fallbackOnly so defineClass registers a real JVM-bytecode JsonParser
    // whose parseString(String) delegates to parseReader(new StringReader(s)), matching Gson bytecode.
    const nativeJp=rt.nativeClasses.get("com/google/gson/JsonParser");
    if(nativeJp)nativeJp.fallbackOnly=true;

    let lenientReaderCalls=0;
    const jpCls=rt.defineClass({
        name:"com/google/gson/JsonParser",
        superName:"java/lang/Object",
        interfaces:[],
        accessFlags:0x0011,
        fields:[],
        cp:[
            null,
            {tag:7,name:"java/io/StringReader"},
            {tag:10,owner:"java/io/StringReader",name:"<init>",descriptor:"(Ljava/lang/String;)V"},
            {tag:10,owner:"com/google/gson/JsonParser",name:"parseReader",descriptor:"(Ljava/io/Reader;)Lcom/google/gson/JsonElement;"},
            {tag:7,name:"com/google/gson/stream/JsonReader"},
            {tag:10,owner:"com/google/gson/stream/JsonReader",name:"<init>",descriptor:"(Ljava/io/Reader;)V"},
            {tag:10,owner:"com/google/gson/JsonParser",name:"parseReader",descriptor:"(Lcom/google/gson/stream/JsonReader;)Lcom/google/gson/JsonElement;"},
            {tag:10,owner:"com/google/gson/JsonParser",name:"parseString",descriptor:"(Ljava/lang/String;)Lcom/google/gson/JsonElement;"},
        ],
        methods:[
            {name:"<init>",descriptor:"()V",accessFlags:1,code:{bytes:Uint8Array.from([0x2a,0xb7,0,0,0xb1]),maxLocals:1,maxStack:1,exceptionTable:[]}},
            // parseString(String): return parseReader(new StringReader(s));
            {name:"parseString",descriptor:"(Ljava/lang/String;)Lcom/google/gson/JsonElement;",accessFlags:9,
                code:{bytes:Uint8Array.from([0xbb,0,1,0x59,0x2a,0xb7,0,2,0xb8,0,3,0xb0]),maxLocals:1,maxStack:3,exceptionTable:[]}},
            // parseReader(Reader): return parseReader(new JsonReader(r));
            {name:"parseReader",descriptor:"(Ljava/io/Reader;)Lcom/google/gson/JsonElement;",accessFlags:9,
                code:{bytes:Uint8Array.from([0xbb,0,4,0x59,0x2a,0xb7,0,5,0xb8,0,6,0xb0]),maxLocals:1,maxStack:3,exceptionTable:[]}},
            // parse(String): return parseString(s);
            {name:"parse",descriptor:"(Ljava/lang/String;)Lcom/google/gson/JsonElement;",accessFlags:1,
                code:{bytes:Uint8Array.from([0x2b,0xb8,0,7,0xb0]),maxLocals:2,maxStack:1,exceptionTable:[]}},
            // parse(Reader): return parseReader(r);
            {name:"parse",descriptor:"(Ljava/io/Reader;)Lcom/google/gson/JsonElement;",accessFlags:1,
                code:{bytes:Uint8Array.from([0x2b,0xb8,0,3,0xb0]),maxLocals:2,maxStack:1,exceptionTable:[]}},
            // parseReader(JsonReader): handled below as compiled stub simulating Gson's lenient Streams.parse
            {name:"parseReader",descriptor:"(Lcom/google/gson/stream/JsonReader;)Lcom/google/gson/JsonElement;",accessFlags:9,code:null},
        ],
        bootstrapMethods:[],
        annotations:[],
    },false);
    jpCls.methods["<init>()V"]=function(){};
    jpCls.methods["parseReader(Lcom/google/gson/stream/JsonReader;)Lcom/google/gson/JsonElement;"]=function(jr){
        lenientReaderCalls++;
        const raw=rt._readAllJavaReader(jr._reader);
        const fail={};
        const parsed=rt._parseLenientJsonJs(raw,true,fail);
        if(parsed===fail)throw rt.makeException("com/google/gson/JsonSyntaxException","Malformed lenient JSON");
        return rt._jsToGsonEl(parsed);
    };

    // Strict JSON takes the WASM StrictJsonParser fast path without invoking fallback.
    const strictEl=rt.invokeStatic("com/google/gson/JsonParser","parseString","(Ljava/lang/String;)Lcom/google/gson/JsonElement;",['{"ok":1}']);
    assert.equal(strictCalls,1);
    assert.equal(lenientReaderCalls,0);
    assert.equal(strictEl.__cls,"com/google/gson/JsonObject");
    assert.equal(strictEl._props.ok._val,1);

    // Lenient JSON5 (comments + unquoted keys, e.g. Spatial GUI presets.json5) fails StrictJsonParser
    // and must fall back cleanly to original parseReader(Reader) instead of recursing via parseString.
    const json5="// Spatial GUI presets\n{\n  presets: {\n    default: {},\n    instant: { enableCloseAnimation: false, transitionSkipPercentage: 100 }\n  }\n}\n";
    const mkReader=text=>{
        const sr=rt.newInstance("java/io/StringReader");
        rt.invokeSpecial(sr,"java/io/StringReader","<init>","(Ljava/lang/String;)V",[text]);
        return sr;
    };
    const jpInst=rt.newInstance("com/google/gson/JsonParser");
    const calls=[
        ()=>rt.invokeStatic("com/google/gson/JsonParser","parseString","(Ljava/lang/String;)Lcom/google/gson/JsonElement;",[json5]),
        ()=>rt.invokeStatic("com/google/gson/JsonParser","parseReader","(Ljava/io/Reader;)Lcom/google/gson/JsonElement;",[mkReader(json5)]),
        ()=>rt.invokeVirtual(jpInst,"parse","(Ljava/lang/String;)Lcom/google/gson/JsonElement;",[json5]),
        ()=>rt.invokeVirtual(jpInst,"parse","(Ljava/io/Reader;)Lcom/google/gson/JsonElement;",[mkReader(json5)]),
    ];
    for (const call of calls) {
        const el=call();
        assert.equal(el.__cls,"com/google/gson/JsonObject");
        const instant=el._props.presets._props.instant._props;
        assert.equal(instant.enableCloseAnimation._val,false);
        assert.equal(instant.transitionSkipPercentage._val,100);
    }
    assert.equal(lenientReaderCalls,4);

    // Malformed JSON must throw JsonSyntaxException rather than overflowing the call stack.
    assert.throws(
        ()=>rt.invokeStatic("com/google/gson/JsonParser","parseString","(Ljava/lang/String;)Lcom/google/gson/JsonElement;",['{"unclosed": ']),
        e=>e&&e.__cls==="com/google/gson/JsonSyntaxException",
    );
});
