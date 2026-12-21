import {strict as assert} from "node:assert";
import {copyFileSync,mkdtempSync,readFileSync,readdirSync,rmSync,writeFileSync} from "node:fs";
import {execFileSync,spawnSync} from "node:child_process";
import {createHash} from "node:crypto";
import {join} from "node:path";
import {tmpdir} from "node:os";
import test from "node:test";
import {emitter,inspectClass,scanJar,summary} from "./translation_scan.mjs";

const python = process.env.PYTHON || (process.platform === "win32" ? "python" : "python3");

function classBytes() {
    return Buffer.from([
        "cafebabe000000450008","01000141","070001","010010"+Buffer.from("java/lang/Object").toString("hex"),
        "070003","010006616e73776572","010003282949","010004436f6465",
        "002100020004000000000001","0009000500060001","00070000000f0001000000000003102aac00000000","0000"
    ].join(""),"hex");
}

test("the staged emitter produces a compiled method from Java 25 bytecode without invoking it",()=>{
    const source=readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js",
        import.meta.url),"utf8");
    const api=emitter(source);
    // public class A { public static int answer() { return 42; } }
    // A minimal class file with no constructor and one Code attribute.
    const bytes=classBytes();
    const {counts,failures}=inspectClass(api,bytes,"A.class");
    assert.deepEqual(failures,[]);
    assert.equal(counts.parsed,1);
    assert.equal(counts.bodies,1);
    assert.equal(counts.compiled,1);
    assert.equal(counts.emittedBytes,3);
    const invalid=inspectClass(api,bytes.subarray(0,8),"broken.class");
    assert.equal(invalid.counts.parsed,0);
    assert.equal(invalid.counts.errors,1);
    assert.equal(invalid.failures[0].file,"broken.class");
    assert.throws(()=>emitter("unknown build"),/unminified/);
});

test("distinguish compiler errors, methods with no Code, native and abstract declarations",()=>{
    const body=name=>({name,descriptor:"()V",code:{bytes:Uint8Array.of(0xb1)}});
    const methods=[{accessFlags:0x400},{accessFlags:0x101},{name:"invalid",descriptor:"()V"},
        body("bad"),body("good")];
    const calls=[];
    const api={parse:()=>({methods}),compile:(cls,m)=>{
        calls.push(m.name);
        if (m.name==="bad") throw Error("unsupported");
    }};
    const result=inspectClass(api,null,"Test.class");
    assert.deepEqual(calls,["bad","good"]);
    assert.deepEqual(result.counts,{classes:1,parsed:1,bodies:2,compiled:1,bytes:2,emittedBytes:1,
        native:1,abstract:1,noCode:1,errors:2});
    assert.deepEqual(result.failures.map(f=>f.method),["invalid()V","bad()V"]);
    const clean=inspectClass({...api,parse:()=>({methods:[body("good")]})},null,"ok").counts;
    const empty=scanJar({classDirectory:()=>({entries:[]}),compiledFnMeta:new Map()},null).counts;
    const broken=inspectClass({parse(){throw Error("bad magic");}},null,"bad").counts;
    const total=summary([result.counts,clean,empty,broken]);
    assert.equal(total.files,4);
    assert.equal(total.withErrors,2);
    assert.equal(total.cleanWithBodies,1);
    assert.equal(total.withBodies,2);
    assert.equal(total.noBodies,1);
    assert.equal(total.withNative,1);
    assert.equal(total.compiled,2);
    assert.equal(total.bodies,3);
});

test("nested failures retain their archive paths and stay out of direct counts",()=>{
    const compiledFnMeta=new Map([["a",1]]);
    const api={classDirectory:()=>({entries:new Map([["direct.class",1],["META-INF/jars/lib.jar",2],
        ["assets/a/file.jar",3],["META-INF/versions/21/b.class",4]])}),
        extractZipEntry:(dir,i)=>i,parse:()=>({methods:[]}),compiledFnMeta};
    const scan=scanJar(api,null,i=>{
        assert.equal(i,2);
        return {sha256:"abc",failures:[{file:"sub.class",reason:"broken input"}]};
    });
    assert.deepEqual(scan.nested,[{file:"META-INF/jars/lib.jar",sha256:"abc"}]);
    assert.deepEqual(scan.failures,[{file:"META-INF/jars/lib.jar!/sub.class",reason:"broken input"}]);
    assert.equal(scan.counts.classes,2);
    assert.equal(scan.counts.errors,0);
    assert.equal(compiledFnMeta.size,0);
});

test("the CLI rechecks archive hashes and rejects a damaged cache even on a warm pass",t=>{
    const cwd=mkdtempSync(join(tmpdir(),"webcraft-census-"));
    t.after(()=>rmSync(cwd,{force:true,recursive:true}));
    copyFileSync(new URL("translation_scan.mjs",import.meta.url),join(cwd,"run.mjs"));
    copyFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js",import.meta.url),
        join(cwd,"translator.js"));
    const bytes=execFileSync(python,["-I","-c",`
import io, sys, zipfile
out=io.BytesIO()
with zipfile.ZipFile(out,"w") as z: z.writestr("data/item.json",b"{}")
sys.stdout.buffer.write(out.getvalue())`]);
    const hash=algorithm=>createHash(algorithm).update(bytes).digest("hex");
    const file={slug:"test",sha1:hash("sha1"),sha256:hash("sha256")};
    writeFileSync(join(cwd,file.sha1+".jar"),bytes);
    writeFileSync(join(cwd,"corpus-26.3.lock.json"),JSON.stringify({
        targets:{one:{slug:"test",versions:["v"]}},files:{v:file}}));
    const run=()=>spawnSync(process.execPath,["run.mjs","--root",".","--cache","cache",
        "--out","report.json","--translator","translator.js"],{cwd,encoding:"utf8"});
    function success(hits) {
        const r=run();
        assert.equal(r.status,0,r.stderr);
        const stats=JSON.parse(r.stdout.trim().split("\n").at(-1));
        assert.equal(stats.hits,hits);
        assert.equal(stats.bundled.noBodies,1);
        return readFileSync(join(cwd,"report.json"));
    }
    const cold=success(0);
    assert.deepEqual(success(1),cold);
    writeFileSync(join(cwd,file.sha1+".jar"),"incorrect");
    const wrong=run();
    assert.equal(wrong.status,1);
    assert.match(wrong.stderr,/digest mismatch/);
    writeFileSync(join(cwd,file.sha1+".jar"),bytes);
    const cache=join(cwd,"cache"),entry=join(cache,readdirSync(cache)[0],file.sha256+".json");
    const record=JSON.parse(readFileSync(entry));
    record.total.bodies++;
    writeFileSync(entry,JSON.stringify(record));
    const damaged=run();
    assert.equal(damaged.status,1);
    assert.match(damaged.stderr,/Invalid cache/);
    writeFileSync(join(cwd,"translator.js"),"\n",{flag:"a"});
    assert.notDeepEqual(success(0),cold);
});

test("parallel scans share nested work, preserve failure order and propagate worker errors",t=>{
    const cwd=mkdtempSync(join(tmpdir(),"webcraft-census-"));
    t.after(()=>rmSync(cwd,{force:true,recursive:true}));
    copyFileSync(new URL("translation_scan.mjs",import.meta.url),join(cwd,"run.mjs"));
    copyFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js",import.meta.url),
        join(cwd,"translator.js"));
    execFileSync(python,["-I","-c",`
import io, zipfile
def make(entries):
    out=io.BytesIO()
    with zipfile.ZipFile(out,"w",zipfile.ZIP_DEFLATED) as z:
        for name,data in entries: z.writestr(name,data)
    return out.getvalue()
a=bytes.fromhex("${classBytes().toString("hex")}")
child=make([("A.class",a),("bad.class",b"!")])
for name in ["b","a"]:
    entries=[("first.class",b"!"),("META-INF/jars/one.jar",child),
             (name+".class",a),("second.class",b"!"),("META-INF/jars/two.jar",child)]
    with open(name+".zip","wb") as f: f.write(make(entries+[(str(i)+".class",b"!") for i in range(20)]))
`],{cwd});
    const files={},targets={};
    for (const slug of ["b","a"]) {
        const bytes=readFileSync(join(cwd,slug+".zip"));
        const hash=name=>createHash(name).update(bytes).digest("hex");
        const f=files[slug]={slug,sha1:hash("sha1"),sha256:hash("sha256")};
        writeFileSync(join(cwd,f.sha1+".jar"),bytes);
        targets[slug]={slug,versions:[slug]};
    }
    writeFileSync(join(cwd,"corpus-26.3.lock.json"),JSON.stringify({targets,files}));
    const run=(jobs,cache)=>spawnSync(process.execPath,["--stack-size=4000","run.mjs","--jobs",String(jobs),
        "--root",".","--cache",cache,"--out","report.json","--translator","translator.js"],
        {cwd,encoding:"utf8",timeout:30000});
    const check=(jobs,cache,compiled,hits)=>{
        const r=run(jobs,cache);
        assert.equal(r.status,1,r.stderr||r.error);
        assert.equal(r.stderr,"");
        const stats=JSON.parse(r.stdout.trim().split("\n").at(-1));
        assert.equal(stats.compiled,compiled);
        assert.equal(stats.hits,hits);
        return readFileSync(join(cwd,"report.json"),"utf8");
    };
    const single=check(1,"serial",3,0);
    assert.equal(check(2,"parallel",3,0),single);
    assert.equal(check(2,"parallel",0,2),single);
    const {archives,warnings,all,graphErrors}=JSON.parse(single);
    assert.deepEqual(warnings.map(w=>w.slug),["a","b"]);
    assert.equal(all.compiled,6);
    assert.equal(all.errors,48);
    assert.equal(graphErrors,2);
    assert.equal(archives.a.failures.length,16);
    assert.deepEqual(archives.a.failures.slice(0,5).map(r=>r.file),
        ["first.class","META-INF/jars/one.jar!/bad.class","second.class","META-INF/jars/two.jar!/bad.class","0.class"]);
    assert.match(run(0,"serial").stderr,/--jobs/);
    assert.match(run(1.5,"serial").stderr,/--jobs/);
    writeFileSync(join(cwd,"translator.js"),"bad worker input");
    const broken=run(2,"parallel");
    assert.equal(broken.status,1);
    assert.match(broken.stderr,/unminified staged translator/);
});
