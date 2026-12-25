import test from "node:test";
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import vm from "node:vm";

const ctx=vm.createContext({console,TextEncoder,TextDecoder,performance,URL,setTimeout,clearTimeout,atob,btoa});
ctx.self=ctx.window=ctx;
for (const part of ["translator","bridge"]) {
    const file=new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-"+part+".js",import.meta.url);
    vm.runInContext(readFileSync(file,"utf8"),ctx);
}
const r=ctx.EaglerJvmTranslator.getSharedRuntime();

test("literal Java formats, adjacent strings, escapes, line breaks and fallback conversions",()=>{
    for (const [format,args,expected] of [
        ["",[],""],["literal",["unused"],"literal"],["%s%s",["ab","cd"],"abcd"],
        ["%%s <%s> %n%s",["雪","a$b"],"%s <雪> \na$b"],
        ["%s%%%s",["%","%n"],"%%%n"],["%s %s",["a",null],"a null"],
        ["%s %2$s %<S %1$.2s",["one","two"],"one two TWO on"],
        ["%s %5s%4.2s",["one","two","abcd"],"one   two  ab"]
    ]) assert.equal(r.__javaFormat(format,args),expected,format);
    assert.throws(()=>r.__javaFormat("%s%s",["one"]),e=>e.__cls==="java/util/MissingFormatArgumentException");
});

test("validate the entire format before invoking Java and preserve live argument reads",()=>{
    let calls=0;
    const args=r._newObjectArray("java/lang/Object",2);
    const type="fixture/UpdatingArgument";
    r.registerNativeClass(type,{superName:"java/lang/Object",methods:{
        "toString()Ljava/lang/String;"(){calls++;args[1]="updated";return "first";}
    }});
    args[0]=r.newInstance(type,[]);
    args[1]="old";
    const format=f=>r.invokeStatic("java/lang/String","format",
        "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;",[f,args]);
    for (const malformed of ["%s %q","%s%","%s%?","%s%9Q"])
        assert.throws(()=>format(malformed),e=>e.__cls==="java/util/UnknownFormatConversionException",malformed);
    assert.equal(calls,0);
    assert.equal(args[1],"old");
    assert.equal(format("%s %s"),"first updated");
    assert.equal(calls,1);
});

test("format sinks receive fixed pieces, padding and lines in order",()=>{
    const parts=[];
    const sink={
        fixed:(s,start,end)=>parts.push(s.slice(start,end)),
        text:(s,spaces,right)=>parts.push([s,spaces,right]),
        line:()=>parts.push("line")
    };
    assert.throws(()=>r.__javaFormat("start %s%q",["abc"],null,sink));
    assert.deepEqual(parts,[]);
    assert.equal(r.__javaFormat("start",[],null,sink),"");
    assert.equal(r.__javaFormat(" %4s%n%-4s!",["xx","ab"],null,sink),"");
    assert.deepEqual(parts,["start"," ",["xx",2,false],"line",["ab",2,true],"!"]);
});

test("Tiny class mappings affect following members even with a cached owner",()=>{
    const desc="([[Lsample/Before;Lsample.Other;)Lsample/Before;";
    assert.equal(r.resolveClassName("sample/Before"),"sample/Before");
    assert.equal(r.resolveClassName("[[Lsample/Before;"),"[[Lsample/Before;");
    assert.equal(r.canonicalizeDescriptor(desc),"([[Lsample/Before;Lsample/Other;)Lsample/Before;");
    const data="v1\tfrom\tto\nCLASS\tsample/Before\tsample/After\nMETHOD\tsample/Before\t()V\tfoo\tbar";
    r.loadTinyMappings(data,"from","to");
    assert.equal(r.resolveMemberAlias("sample/After","foo","()V"),"bar");
    assert.equal(r.canonicalizeDescriptor(desc),"([[Lsample/After;Lsample/Other;)Lsample/After;");
    assert.equal(r.resolveClassName("[[Lsample/Before;"),"[[Lsample/After;");
    r.registerAlias("sample/After","sample/Last");
    assert.equal(r.canonicalizeDescriptor(desc),"([[Lsample/Last;Lsample/Other;)Lsample/Last;");
    r._invalidateCaches(false);
    assert.equal(r.resolveClassName("sample/Before"),"sample/Last");
    assert.equal(r.canonicalizeDescriptor("([[I)V"),"([[I)V");
});

test("java.text.BreakIterator line/word/character/sentence iteration terminates at DONE",()=>{
    const BI="java/text/BreakIterator",SCI="java/text/StringCharacterIterator";
    const loc=r.invokeStatic("java/util/Locale","forLanguageTag","(Ljava/lang/String;)Ljava/util/Locale;",["en-US"]);
    const splitAll=(bi,text)=>{
        r.invokeVirtual(bi,"setText","(Ljava/lang/String;)V",[text]);
        const out=[];
        let start=r.invokeVirtual(bi,"first","()I",[]);
        let guard=0;
        for(let end=r.invokeVirtual(bi,"next","()I",[]);end!==-1;start=end,end=r.invokeVirtual(bi,"next","()I",[])){
            assert.ok(++guard<=text.length+2,"BreakIterator.next() must terminate");
            out.push(text.slice(start,end));
        }
        return out;
    };
    const lineBi=r.invokeStatic(BI,"getLineInstance","(Ljava/util/Locale;)Ljava/text/BreakIterator;",[loc]);
    assert.equal(r.getStatic(BI,"DONE","I"),-1);
    assert.deepEqual(splitAll(lineBi,""),[]);
    assert.equal(r.invokeVirtual(lineBi,"current","()I",[]),0);
    assert.equal(r.invokeVirtual(lineBi,"previous","()I",[]),-1);

    const tip="Transfers _Rotational Force_ between adjacent _Cogwheels_ and _Shafts_.";
    assert.deepEqual(splitAll(lineBi,tip),["Transfers ","_Rotational ","Force_ ","between ","adjacent ","_Cogwheels_ ","and ","_Shafts_."]);
    assert.equal(r.invokeVirtual(lineBi,"current","()I",[]),tip.length);
    assert.equal(r.invokeVirtual(lineBi,"previous","()I",[]),tip.indexOf("_Shafts_."));
    assert.equal(r.invokeVirtual(lineBi,"following","(I)I",[0]),10);
    assert.equal(r.invokeVirtual(lineBi,"preceding","(I)I",[10]),0);
    assert.equal(r.invokeVirtual(lineBi,"isBoundary","(I)Z",[10]),1);
    assert.equal(r.invokeVirtual(lineBi,"isBoundary","(I)Z",[5]),0);
    assert.equal(r.invokeVirtual(lineBi,"current","()I",[]),10);

    assert.deepEqual(splitAll(lineBi,"high-speed auto-crafter"),["high-","speed ","auto-","crafter"]);
    assert.deepEqual(splitAll(lineBi,"line1\nline2\r\nline3"),["line1\n","line2\r\n","line3"]);
    const ja=r.invokeStatic("java/util/Locale","forLanguageTag","(Ljava/lang/String;)Ljava/util/Locale;",["ja-JP"]);
    const cjkBi=r.invokeStatic(BI,"getLineInstance","(Ljava/util/Locale;)Ljava/text/BreakIterator;",[ja]);
    const cjkParts=splitAll(cjkBi,"歯車を回転。");
    assert.equal(cjkParts.join(""),"歯車を回転。");
    assert.ok(cjkParts.length>=4 && cjkParts[cjkParts.length-1].endsWith("。"));

    const sci=r.newInstance(SCI,[]);
    r.invokeSpecial(sci,SCI,"<init>","(Ljava/lang/String;III)V",["xxHello worldyy",2,13,2]);
    r.invokeVirtual(lineBi,"setText","(Ljava/text/CharacterIterator;)V",[sci]);
    assert.equal(r.invokeVirtual(lineBi,"first","()I",[]),2);
    assert.equal(r.invokeVirtual(lineBi,"next","()I",[]),8);
    assert.equal(r.invokeVirtual(lineBi,"next","()I",[]),13);
    assert.equal(r.invokeVirtual(lineBi,"next","()I",[]),-1);

    const wordBi=r.invokeStatic(BI,"getWordInstance","(Ljava/util/Locale;)Ljava/text/BreakIterator;",[loc]);
    assert.equal(splitAll(wordBi,"Hello, world!").join(""),"Hello, world!");
    const charBi=r.invokeStatic(BI,"getCharacterInstance","(Ljava/util/Locale;)Ljava/text/BreakIterator;",[loc]);
    assert.equal(splitAll(charBi,"a😀b").length,3);
    const sentBi=r.invokeStatic(BI,"getSentenceInstance","(Ljava/util/Locale;)Ljava/text/BreakIterator;",[loc]);
    assert.equal(splitAll(sentBi,"One. Two!").join(""),"One. Two!");
});
