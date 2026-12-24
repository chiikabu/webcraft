import test from "node:test";
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import vm from "node:vm";

function runtime(side="server", host={}) {
    const ctx=vm.createContext({console: {log(){}, debug(){}, info(){}, warn(){}, error:console.error},
        TextEncoder, TextDecoder, Uint8Array, performance, URL, URLSearchParams, atob, btoa, setTimeout, clearTimeout});
    ctx.self=ctx;
    if (side==="client") ctx.window=ctx;
    for (const part of ["translator","bridge"]) {
        const url=new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-"+part+".js",import.meta.url);
        vm.runInContext(readFileSync(url,"utf8"),ctx,{filename:part+".js"});
    }
    const T=ctx.EaglerJvmTranslator;
    const rt=side==="server" ? T.getServerRuntime({host}) : T.getSharedRuntime();
    return {T, B:ctx.EaglerJvmBridge, rt, defs:rt.__bridgeCtx.nativeDefs};
}

const player={name:"Alex",uuid:"626003d8-070a-4320-a473-2e5a2a2c95a3",dim:"minecraft:overworld",
    x:10,y:70,z:30,permissionLevel:2,isOp:true,heldItem:"minecraft:wooden_axe"};
const guest={...player,name:"Visitor",uuid:"51272900-2bce-48c2-a5b7-88a893c39522",permissionLevel:0,isOp:false};
function click(B,hook,x,p=player) {
    return B.dispatchBlockAction(hook,x,64,12,0,1,x+0.5,65,12.5,p.dim,"minecraft:dirt",
        p.name,p.uuid,p.heldItem,p.permissionLevel);
}

test("client command hooks see and preserve the leading slash in the literal",()=>{
    const {B,defs}=runtime("client");
    const events=defs["net/fabricmc/fabric/api/client/message/v1/ClientSendMessageEvents"].statics;
    const seen=[];
    events.ALLOW_COMMAND.register(cmd=>{seen.push(cmd);return true;});
    events.MODIFY_COMMAND.register(cmd=>cmd==="/pick" ? "/select" : cmd);
    events.COMMAND.register(cmd=>seen.push(cmd));
    assert.equal(B.dispatchCommandSendEx("/pick"),"/select");
    assert.deepEqual(seen,["/pick","/select"]);
});

test("Fabric registration and Brigadier preserve slash-prefixed literals and check the sender",()=>{
    const {B,defs}=runtime();
    const ran=[];
    const commands=defs["net/minecraft/commands/Commands"].staticMethods;
    defs["net/fabricmc/fabric/api/command/v2/CommandRegistrationCallback"].statics.EVENT.register(dispatcher=>{
        for (const root of ["pick","/pick"]) {
            dispatcher.register(commands.literal(root).requires(s=>s.hasPermission(2)).executes(c=>{
                ran.push([root,c.getSource().getPlayer().getStringUUID()]);
                return 0;
            }));
        }
    });
    assert.deepEqual(Array.from(B.getRegisteredServerCommands()).sort(),["/pick","pick"]);
    assert.equal(B.dispatchServerCommandEx("//pick",guest).ok,false);
    assert.equal(B.dispatchServerCommandEx("/pick",player).ok,true);
    const result=B.dispatchServerCommandEx("//pick",JSON.stringify(player));
    assert.equal(result.handled,true);
    assert.equal(result.result,0);
    assert.deepEqual(ran,[["pick",player.uuid],["/pick",player.uuid]]);
});

test("server attack and use aliases carry the current hand, dimension and player",()=>{
    const {B,defs}=runtime();
    const observed=[];
    function interact(p,level,hand,target) {
        const pos=target.getBlockPos ? target.getBlockPos() : target;
        observed.push([p.getStringUUID(),level.dimension().identifier().toString(),pos.getX(),p.getItemInHand(hand)._id]);
        const result=defs["net/minecraft/world/InteractionResult"].statics;
        return p.hasPermissions(2) ? result.SUCCESS : result.PASS;
    }
    for (const name of ["AttackBlockCallback","UseBlockCallback"]) {
        defs["net/fabricmc/fabric/api/event/player/"+name].statics.EVENT.register(interact);
    }
    assert.equal(B.getServerHookBitmask() & 6,6);
    B.dispatchServerPlayerJoin(guest);
    assert.equal(B.dispatchBlockAction("serverBlockBreak",10,64,12,0,1,10.5,65,12.5,guest.dim,"minecraft:dirt",guest.name),false);
    assert.equal(click(B,"serverBlockBreak",11),true);
    const other={...player,dim:"minecraft:the_nether",heldItem:"minecraft:stick"};
    assert.equal(click(B,"serverBlockUse",12,other),true);
    assert.deepEqual(observed,[[guest.uuid,guest.dim,10,guest.heldItem],[player.uuid,player.dim,11,player.heldItem],
        [player.uuid,other.dim,12,other.heldItem]]);
});

test("primitive fastutil map consumers visit queued changes and iterator removal drains the map",()=>{
    const {rt}=runtime();
    const pkg="it/unimi/dsi/fastutil/ints/", map=pkg+"Int2ObjectOpenHashMap";
    const queued=rt.newInstance(map);
    rt.invokeSpecial(queued,map,"<init>","()V",[]);
    rt.invokeVirtual(queued,"put","(ILjava/lang/Object;)Ljava/lang/Object;",[1082,"stone"]);
    const edits=[];
    rt.invokeVirtual(queued,"forEach","(L"+pkg+"IntObjectBiConsumer;)V",[(k,v)=>edits.push([k,v])]);
    assert.deepEqual(edits,[[1082,"stone"]]);
    const it=rt.invokeStatic(pkg+"Int2ObjectMaps","fastIterator",
        "(L"+pkg+"Int2ObjectMap;)Lit/unimi/dsi/fastutil/objects/ObjectIterator;",[queued]);
    const entry=rt.invokeVirtual(it,"next","()Ljava/lang/Object;",[]);
    assert.equal(rt.invokeVirtual(entry,"getIntKey","()I",[]),1082);
    rt.invokeVirtual(it,"remove","()V",[]);
    assert.equal(rt.invokeVirtual(queued,"size","()I",[]),0);
});

test("MessageFormat attributed runs preserve literal text and reordered component arguments",()=>{
    const {rt}=runtime();
    const mf="java/text/MessageFormat", aci="java/text/AttributedCharacterIterator";
    const field=rt.getStatic(mf+"$Field","ARGUMENT","L"+mf+"$Field;");
    const fmt=rt.newInstance(mf);
    rt.invokeSpecial(fmt,mf,"<init>","(Ljava/lang/String;)V",["At {1} ({0}) {1}"]);
    const it=rt.invokeVirtual(fmt,"formatToCharacterIterator","(Ljava/lang/Object;)L"+aci+";",[[null,null]]);
    const call=(name,desc,args=[])=>rt.invokeInterface(it,aci,name,desc,args);
    const end=call("getEndIndex","()I");
    let text="";
    for (let index=0;index<end;) {
        const ch=call("setIndex","(I)C",[index]);
        const arg=call("getAttribute","(L"+aci+"$Attribute;)Ljava/lang/Object;",[field]);
        if (arg==null) {
            text+=String.fromCharCode(ch);
            index++;
        } else {
            text+=["2","(11, 64, 12)"][rt.invokeVirtual(arg,"intValue","()I",[])];
            const limit=call("getRunLimit","()I");
            assert.ok(limit>index);
            index=limit;
        }
    }
    assert.equal(text,"At (11, 64, 12) (2) (11, 64, 12)");
    assert.equal(call("setIndex","(I)C",[end]),65535);
    assert.equal(call("getRunStart","()I"),end);
    assert.equal(call("setIndex","(I)C",[4]),"u".charCodeAt(0));
    assert.equal(call("getRunStart","()I"),3);
    const keys=call("getAllAttributeKeys","()Ljava/util/Set;");
    assert.equal(call("getRunLimit","(Ljava/util/Set;)I",[keys]),7);
    const copy=call("clone","()Ljava/lang/Object;");
    call("first","()C");
    assert.equal(rt.invokeVirtual(copy,"getIndex","()I",[]),4);
});

test("annotation proxy equals, hashCode, and toString dispatch typed descriptors against compiled implementations",()=>{
    const {rt}=runtime();
    const annName="test/SampleAnn";
    const implName="test/AutoSampleAnn";
    const methods=[
        {name:"value",descriptor:"()I",accessFlags:0x0401},
        {name:"flag",descriptor:"()Z",accessFlags:0x0401},
        {name:"big",descriptor:"()J",accessFlags:0x0401},
        {name:"ratio",descriptor:"()F",accessFlags:0x0401},
        {name:"scale",descriptor:"()D",accessFlags:0x0401},
        {name:"tags",descriptor:"()[Ljava/lang/String;",accessFlags:0x0401},
        {name:"nums",descriptor:"()[I",accessFlags:0x0401}
    ];
    rt.definedClasses.set(annName,{
        name:annName,superName:"java/lang/Object",interfaces:["java/lang/annotation/Annotation"],
        isInterface:true,isNative:false,isStub:false,initState:2,
        staticFields:Object.create(null),fields:Object.create(null),
        methods:Object.create(null),methodDefs:Object.create(null),
        parsed:{accessFlags:0x2601,methods}
    });
    const makeImplClass=(clsName)=>{
        const mMap=Object.create(null);
        mMap["annotationType()Ljava/lang/Class;"]=function(){return rt.getClassObject(annName);};
        mMap["value()I"]=function(){return this._v|0;};
        mMap["flag()Z"]=function(){return this._f?1:0;};
        mMap["big()J"]=function(){return this._b;};
        mMap["ratio()F"]=function(){return Math.fround(this._r);};
        mMap["scale()D"]=function(){return this._s;};
        mMap["tags()[Ljava/lang/String;"]=function(){return this._t;};
        mMap["nums()[I"]=function(){return this._n;};
        rt.definedClasses.set(clsName,{
            name:clsName,superName:"java/lang/Object",interfaces:[annName],
            isInterface:false,isNative:false,isStub:false,initState:2,
            staticFields:Object.create(null),fields:Object.create(null),
            methods:mMap,methodDefs:Object.create(null),parsed:null
        });
    };
    makeImplClass(implName);
    const makeArr=(desc,vals)=>{const a=rt.createArray(desc,vals.length);for(let i=0;i<vals.length;i++)a[i]=vals[i];return a;};
    const proxy=rt._createAnnotationProxy({
        internalName:annName,visible:true,
        values:{value:2,flag:true,big:0x100000002n,ratio:Number.NaN,scale:-0.0,tags:["a","b"],nums:[3,4]}
    });
    const matching={
        __cls:implName,_v:2,_f:true,_b:0x100000002n,_r:Number.NaN,_s:-0.0,
        _t:makeArr("[Ljava/lang/String;",["a","b"]),_n:makeArr("[I",[3,4])
    };
    const diffInt={...matching,_v:3};
    const diffZero={...matching,_s:0.0};
    const diffArr={...matching,_n:makeArr("[I",[3,5])};
    assert.equal(rt.invokeVirtual(proxy,"equals","(Ljava/lang/Object;)Z",[matching]),1);
    assert.equal(rt.invokeVirtual(proxy,"equals","(Ljava/lang/Object;)Z",[diffInt]),0);
    assert.equal(rt.invokeVirtual(proxy,"equals","(Ljava/lang/Object;)Z",[diffZero]),0);
    assert.equal(rt.invokeVirtual(proxy,"equals","(Ljava/lang/Object;)Z",[diffArr]),0);
    const strHash=(s)=>{let h=0;for(let i=0;i<s.length;i++)h=(Math.imul(31,h)+s.charCodeAt(i))|0;return h;};
    const tagsHash=(Math.imul(31,(Math.imul(31,1)+strHash("a"))|0)+strHash("b"))|0;
    const numsHash=(Math.imul(31,(Math.imul(31,1)+3)|0)+4)|0;
    const expectedHash=(
        ((Math.imul(127,strHash("value"))^2)|0)+
        ((Math.imul(127,strHash("flag"))^1231)|0)+
        ((Math.imul(127,strHash("big"))^(2^1))|0)+
        ((Math.imul(127,strHash("ratio"))^0x7fc00000)|0)+
        ((Math.imul(127,strHash("scale"))^(-2147483648))|0)+
        ((Math.imul(127,strHash("tags"))^tagsHash)|0)+
        ((Math.imul(127,strHash("nums"))^numsHash)|0)
    )|0;
    assert.equal(rt.invokeVirtual(proxy,"hashCode","()I",[]),expectedHash);
    const text=rt.invokeVirtual(proxy,"toString","()Ljava/lang/String;",[]);
    assert.match(text,/flag=true/);
    assert.match(text,/tags=\[a, b\]/);
    assert.match(text,/nums=\[3, 4\]/);
});

// Optional local integration fixture. Never download or check the mod into the repository.
const jar=process.env.WORLDEDIT_JAR;
for (const side of ["client","server"]) {
    test("WorldEdit 7.4.6 and nested Fabric entrypoints on "+side,(t)=>{
        if (!jar) return t.skip("Set WORLDEDIT_JAR for local WorldEdit integration");
        const inventory=[],chat=[],blocks=new Map();
        const key=(dim,x,y,z)=>[dim,x,y,z].join(",");
        const host={
            getPlayersJson(){return JSON.stringify([player,guest]);},
            givePlayerItem(...args){inventory.push(args);return true;},
            sendPlayerMessage(name,message){chat.push([name,message]);},
            getBlockStateStr(...pos){return blocks.get(key(...pos))??"minecraft:dirt";},
            setBlockStateStr(dim,x,y,z,state){blocks.set(key(dim,x,y,z),state);return true;}
        };
        const {B,T,rt}=runtime(side,host);
        const report=T.loadJar("worldedit-mod-7.4.6.jar",readFileSync(jar),{side,runtime:rt});
        assert.equal(report.ok,true,JSON.stringify(report.errors));
        assert.equal(report.errors.length,0);
        assert.ok(report.entrypointsRun.includes("main:com.sk89q.worldedit.fabric.internal.FabricWorldEdit"));
        assert.ok(report.entrypointsRun.some(e=>e.endsWith(".FabricCUIPacketRegistration")));
        if (side==="client") {
            assert.ok(report.entrypointsRun.some(e=>e.endsWith(".FabricClientCUIPacketRegistration")));
            assert.equal(B.dispatchCommandSendEx("/wand"),"/wand");
            for (const hook of ["blockBreak","blockUse"]) assert.equal(click(B,hook,11),false);
            return;
        }
        assert.equal(B.dispatchServerStart({host,allowCommands:true}),true);
        B.dispatchServerPlayerJoin(player);
        B.dispatchServerTick(1,{allowCommands:true});
        const roots=B.getRegisteredServerCommands();
        for (const root of ["/wand","/pos1","/pos2","/set","worldedit"]) assert.ok(roots.includes(root),root);
        assert.ok(JSON.parse(B.getRegisteredServerCommandTreeJson()).some(node=>node.name==="/set"));
        function command(input) {
            const result=B.dispatchServerCommandEx(input,player);
            assert.ok(result.ok && result.handled,input+" "+result.error);
        }
        const said=pattern=>assert.ok(chat.some(([name,text])=>name===player.name && pattern.test(text)),JSON.stringify(chat));
        assert.equal(B.dispatchServerCommandEx("//wand",guest).ok,false);
        command("//wand");
        assert.deepEqual(inventory,[[player.name,"minecraft:wooden_axe",1]]);
        command("//pos1");
        command("//pos2");
        command("//set stone");
        assert.equal(host.getBlockStateStr(player.dim,10,70,30),"minecraft:stone");
        command("/worldedit version");
        said(/WorldEdit version 7\.4\.6/);
        assert.equal(click(B,"serverBlockBreak",11,guest),false);
        assert.equal(click(B,"serverBlockBreak",11,{...player,heldItem:"minecraft:stick"}),false);
        assert.equal(click(B,"serverBlockBreak",11),true);
        assert.equal(click(B,"serverBlockUse",12),true);
        said(/First position set to \(11, 64, 12\)/);
        said(/Second position set to \(12, 64, 12\)/);
        command("//set stone");
        said(/2 blocks affected/);
        for (const x of [11,12]) assert.equal(host.getBlockStateStr(player.dim,x,64,12),"minecraft:stone");
        assert.equal(blocks.size,3);
        const beforeGen=chat.length;
        command("//sphere stone 2");
        said(/160 blocks have been created/);
        command("//cyl stone 2 2");
        said(/64 blocks have been created/);
        command("//hcyl stone 2 2");
        said(/32 blocks have been created/);
        command("//copy");
        command("//paste");
        command("//undo");
        command("//redo");
        command("//replace dirt stone");
        command("//walls stone");
        command("//help");
        assert.ok(!chat.slice(beforeGen).some(([,text])=>/Please report this error|NoSuchMethodError/.test(text)),JSON.stringify(chat.slice(beforeGen)));
        B.dispatchServerStop();
    });
}
