import test from "node:test";
import assert from "node:assert/strict";
import {createHash} from "node:crypto";
import {mkdirSync,mkdtempSync,renameSync,rmSync,symlinkSync,writeFileSync} from "node:fs";
// Evidence manifests use forward slashes, including on Windows.
import {join} from "node:path/posix";
import {resolve} from "node:path";
import {distribution,evidencePath} from "./evidence.mjs";
import {auditLine,sessionGuard,checkedPack,reviewSelection,selectReviews,siteVerdict,summarize} from "./campaign.mjs";
import {assessBatch} from "./compatibility.mjs";

test("a long-lived audit rejects a same-size code edit, addition, removal or changed corpus",()=>{
    mkdirSync("build",{recursive:true});
    const root=mkdtempSync(join("build","audit-"));
    try {
        for (const name of ["action_evidence.mjs","campaign.mjs","corpus-26.3.lock.json"])
            writeFileSync(join(root,name),"1234");
        const check=sessionGuard(root);
        writeFileSync(join(root,"campaign.test.mjs"),"new test");
        writeFileSync(join(root,"review.json"),"new evidence");
        check();
        for (const name of ["action_evidence.mjs","corpus-26.3.lock.json"]) {
            writeFileSync(join(root,name),"1243");
            assert.throws(check,/Restart the audit/);
            writeFileSync(join(root,name),"1234");
            check();
        }
        const mod=join(root,"new.mjs");
        writeFileSync(mod,"hello");
        assert.throws(check,/Restart the audit/);
        const current=sessionGuard(root);
        renameSync(mod,join(root,"moved.mjs"));
        assert.throws(current,/Restart the audit/);
        const renamed=sessionGuard(root);
        rmSync(join(root,"moved.mjs"));
        assert.throws(renamed,/Restart the audit/);
        check();
    } finally {rmSync(root,{recursive:true,force:true});}
});

test("a short audit retains every nonzero unresolved count and the one-build denominator",()=>{
    assert.equal(auditLine({bestVerified:30,targets:500,remaining:465},[
        {build:"a",summary:{verified:7,partial:0,failed:1,blocked:1}},
        {build:"b",summary:{verified:5,partial:2,failed:0,blocked:0}}
    ]),"30/500 verified, 465 needed | a 7 verified 1 failed 1 blocked | b 5 verified 2 partial");
});

test("request exactly the reviewed packs on one site in the supplied order",()=>{
    const reports=[{build:"a"},{build:"b"}];
    assert.deepEqual(reviewSelection(["b","a"],reports),[1,0]);
    assert.throws(()=>reviewSelection(["../a"],reports),/Invalid/);
    assert.throws(()=>reviewSelection(["a","a"],reports),/duplicate/);
    assert.throws(()=>reviewSelection(["a","c"],reports),/No review/);
});

test("a combined audit needs the exact packet and one audited decision per target",()=>{
    const build="trial-market",evidence="build/pack-"+build+"/market.json";
    const packet={build,files:{[evidence]:"digest"},site:{sha256:"same"},targets:{}};
    const review={...structuredClone(packet),targets:{a:{},b:{}}};
    const attempt={build,status:"review",flags:[],slugs:["a","b"],evidence};
    const report={build,results:[
        {slug:"b",status:"partial",review:{evidence,audited:true}},
        {slug:"c",status:"untested"},
        {slug:"a",status:"verified",review:{evidence,audited:true}}]};
    assert.equal(checkedPack(report,review,attempt,packet),report);
    for (const edit of [
        r=>r.attempt=null,r=>r.attempt.flags.push("runtime"),r=>r.attempt.status="failed",
        r=>r.attempt.build="wrong",r=>r.attempt.slugs.push("c"),r=>r.attempt.slugs.push("a"),
        r=>r.packet.files[evidence]="other",r=>r.review.site.sha256="other",
        r=>delete r.review.targets.b,r=>r.review.targets.c={},
        r=>r.report.results[2].review.audited=false,r=>r.report.results[0].review.evidence="another",
        r=>r.report.results.pop(),r=>r.report.results[0].slug="a"
    ]) {
        const r=structuredClone({report,review,attempt,packet});
        edit(r);
        assert.throws(()=>checkedPack(r.report,r.review,r.attempt,r.packet),undefined,String(edit));
    }
});

const planning = {corpus:"lock",results:["one","two","three"].map((slug,i)=>
    ({project:"project-"+i,slug,rank:i+1,plan:"passed"}))};

function pack(build,bytes,verdicts) {
    const site = bytes && {sha256:bytes.repeat(64)};
    const results = planning.results.map((t,i)=>({...t,...(verdicts[i]
        ? {review:{evidence:build},status:verdicts[i]} : {status:"untested"})}));
    return {report:{corpus:"lock",build,results},site};
}

test("only complete reviews of byte-identical sites contribute to one tally",()=>{
    const separate = [pack("a","1",["verified"]),pack("b","2",[null,"verified"])];
    const together = pack("c","1",[null,null,"verified"]);
    assert.equal(summarize(planning,separate).summary.bestVerified,1);
    const all = summarize(planning,[...separate,together]);
    assert.equal(all.summary.targetsWithReviews,3);
    assert.equal(all.summary.bestVerified,2);
    assert.equal(all.summary.remaining,1);
    assert.deepEqual(all.distributions[0].builds,["a","c"]);
    assert.deepEqual(all.results[1].runs.map(r=>r.build),["b"]);
    assert.equal(summarize(planning,[pack("a",undefined,["verified"]),
        pack("b",undefined,[null,"verified"])]).summary.bestVerified,1);
});

test("partial evidence never gets stitched together or promoted over a conflicting result",()=>{
    const a = pack("a","a",["partial","verified","verified"]);
    const b = pack("b","a",["partial","failed","blocked"]);
    a.report.results[0].clientInit="passed";
    b.report.results[0].serverInit="passed";
    for (const order of [[a,b],[b,a]]) {
        const all = summarize(planning,order);
        assert.equal(all.summary.bestVerified,0);
        const [dist] = all.distributions;
        assert.equal(dist.failed,1);
        assert.equal(dist.partial,1);
        assert.equal(dist.blocked,1);
        assert.equal(all.results[0].runs.length,2);
    }
});

test("duplicate labels, malformed fingerprints and foreign plans fail closed",()=>{
    const a = pack("a","a",[]);
    assert.throws(()=>summarize(planning,[a,a]),/duplicate build/);
    assert.throws(()=>summarize(planning,[pack("b","z",[])]),/digest/);
    a.report.results[0].rank++;
    assert.throws(()=>summarize(planning,[a]),/target/);
    a.report.corpus="foreign";
    assert.throws(()=>summarize(planning,[a]),/corpus/);
});

test("site columns stay on one run even when another has more passing stages",()=>{
    const a={status:"verified",gameplay:"passed",multiMod:"passed",build:"a"};
    const b={status:"partial",worldEntry:"passed",build:"b"};
    for (const runs of [[a,b],[b,a]]) {
        const verdict=siteVerdict({plan:"passed",runs});
        assert.equal(verdict.build,"b");
        assert.equal(verdict.status,"partial");
        assert.equal(verdict.worldEntry,"passed");
        assert.equal(verdict.multiMod,"untested");
        assert.equal(verdict.gameplay,"untested");
    }
    assert.equal(siteVerdict({plan:"passed",runs:[]}).status,"untested");
    assert.equal(siteVerdict({plan:"failed",runs:[]}).status,"failed");
});

test("site audit keeps every matching digest and rejects stale evidence under that path",()=>{
    const site={root:"build/a",sha256:"a".repeat(64),files:1};
    const a={review:{build:"run",site}};
    const b={review:{build:"also",site:{...site,root:"build/b"}}};
    const c={review:{build:"old",site:{...site,root:"build/c",sha256:"b".repeat(64)}}};
    const d={review:{build:"legacy"}};
    const records=[c,b,d,a];
    assert.deepEqual(selectReviews(records,site),[b,a]);
    assert.deepEqual(selectReviews(records),records);
    assert.deepEqual(selectReviews([c,d],site),[]);
    assert.throws(()=>selectReviews([a],{...site,sha256:"b".repeat(64)}),/changed/);
    assert.throws(()=>selectReviews([{review:{files:{"build/a/engine":"hash"}}}],site),/changed/);
    assert.throws(()=>selectReviews([{review:{site:{sha256:"bad"}}}],site),/digest/);
    assert.throws(()=>selectReviews(records,{...site,files:0}),/distribution/);
});

test("distribution includes all relative paths and bytes and rejects links",t=>{
    mkdirSync("build",{recursive:true});
    const dir = mkdtempSync("build/test-evidence-");
    t.after(()=>rmSync(dir,{recursive:true,force:true}));
    const a=join(dir,"a"), b=join(dir,"b");
    for (const folder of [a,b]) {
        mkdirSync(join(folder,"sub"),{recursive:true});
        writeFileSync(join(folder,"game.js"),"script");
        writeFileSync(join(folder,"sub","asset.bin"),Buffer.alloc(550000,1));
    }
    const first = distribution(a);
    assert.equal(first.files,2);
    assert.equal(first.sha256,distribution(b).sha256);
    writeFileSync(join(b,"sub","asset.bin"),Buffer.alloc(550001,1));
    assert.notEqual(first.sha256,distribution(b).sha256);
    renameSync(join(a,"sub"),join(a,"assets"));
    assert.notEqual(first.sha256,distribution(a).sha256);
    assert.throws(()=>evidencePath("build/../private"),/Invalid/);
    try {
        symlinkSync("assets",join(a,"linked"),"dir");
    } catch (error) {
        if (process.platform !== "win32" || error.code !== "EPERM") throw error;
        // Node exposes directory junctions through the same isSymbolicLink()
        // predicate, even without the Windows symlink privilege.
        try {
            symlinkSync(resolve(a,"assets"),join(a,"linked"),"junction");
        } catch (junctionError) {
            if (junctionError.code !== "EPERM") throw junctionError;
            t.diagnostic("SKIP symlink checks (Windows EPERM creating directory link)");
            return;
        }
    }
    assert.throws(()=>distribution(a),/Non-regular/);
    assert.throws(()=>evidencePath(join(a,"linked","asset.bin")),/Symbolic/);
});

test("one batch checks each manifest against a common site and the next batch rehashes it",t=>{
    mkdirSync("build",{recursive:true});
    const root=mkdtempSync("build/test-batch-");
    t.after(()=>rmSync(root,{recursive:true,force:true}));
    mkdirSync(join(root,"wasm-gc"));
    const files={};
    for (const key of ["minecraft-web-jvm-translator.js","wasm-gc/classes263m.wasm"]) {
        const path=join(root,key);
        writeFileSync(path,key);
        files[path]=createHash("sha256").update(key).digest("hex");
    }
    const [plan]=assessBatch([{}]);
    const site=distribution(root);
    const input=(build,more={})=>({build,"verify-evidence":true,
        reviews:{build,corpus:plan.corpus,targets:{},files,site,...more}});
    const [a,b]=assessBatch([input("first"),input("second")]);
    assert.equal(a.build,"first");
    assert.equal(b.build,"second");
    assert.notEqual(a.results[0],b.results[0]);
    const other={...site,sha256:"0".repeat(64)};
    assert.throws(()=>assessBatch([input("first"),input("second",{site:other})]),/distribution changed/);
    const wrong={...files,[Object.keys(files)[0]]:"0".repeat(64)};
    assert.throws(()=>assessBatch([input("first"),input("second",{files:wrong})]),/Evidence changed/);
    writeFileSync(join(root,"asset"),"new asset");
    assert.throws(()=>assessBatch([input("third")]),/distribution changed/);
});
