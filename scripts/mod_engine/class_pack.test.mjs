import assert from "node:assert/strict";
import {execFileSync} from "node:child_process";
import {test} from "node:test";
import {fileURLToPath} from "node:url";
import {gzipSync} from "node:zlib";
import {reader,stagedParts,verify} from "./check_class_pack.mjs";

test("read debug and compressed engine declarations without executing page code",()=>{
    const expected={sizes:{classes:123},wasm:"wasm-gc/classes263m.wasm?v=abc"};
    const prefix="window.__minecraftEngineParts";
    assert.deepEqual(stagedParts(prefix+" = "+JSON.stringify(expected)+";"),expected);
    assert.deepEqual(stagedParts(prefix+'={sizes:{classes:123},wasm:"wasm-gc/classes263m.wasm?v=abc"},fail()'),expected);
    assert.throws(()=>stagedParts(prefix+'={sizes:fail()};'));
    assert.throws(()=>stagedParts(prefix+'=null;'),/Missing engine parts/);
});

const api=reader();
const python = process.env.PYTHON || (process.platform === "win32" ? "python" : "python3");
const cwd=fileURLToPath(new URL(".",import.meta.url));
const script=String.raw`
import io, sys, zipfile, struct
sys.path.insert(0,".")
from class_pack import pack
f=io.BytesIO()
# Exercise two-slot constants, NUL in modified UTF-8, a long run, a class
# with a two-byte dictionary index, and a compressed ordinary ZIP entry.
def string(b):
    return b"\x01"+struct.pack(">H",len(b))+b
rows=[string(b"example/Test"),b"\x07\0\x01",string(b"java/lang/Object"),b"\x07\0\x03",
      b"\x05"+bytes(8),b"\x06"+bytes(8),string(b"A\xc0\x80B")]
rows += [b"\x03"+bytes(4)]*24
rows += [string(("constant-%d"%i).encode()) for i in range(250)]
rows.append(string(b"Z"*300))
c=struct.pack(">IHHH",0xcafebabe,0,69,len(rows)+3)+b"".join(rows)+struct.pack(">7H",33,2,4,0,0,0,0)
with zipfile.ZipFile(f,"w") as z:
    z.writestr("example/Test.class",c)
    z.writestr("port/example/Test.class",c,compress_type=8)
    z.writestr("port/classes.json",b"{}")
    z.writestr("metadata/empty","")
    z.writestr("data/test/nuage-\u00e9.json",b"42")
original=f.getvalue()
staged=pack(original)
assert pack(original)==staged
sys.stdout.buffer.write(struct.pack("<I",len(original))+original+staged)`;

const output=execFileSync(python,["-I","-c",script],{cwd});
const boundary=4+output.readUInt32LE();
const zip=output.subarray(4,boundary);
const bytes=output.subarray(boundary);

test("staging preserves every class, literal, file name, empty file and lazy Mixin read",()=>{
    const result=verify(api,zip,bytes);
    assert.equal(result.entries,5);
    assert.equal(result.classes,2);
    assert.equal(result.dictionary,254);
    // Only ZIP compresses one of the fixture classes internally. Compare
    // both downloads with the gzip wrapper applied by the staging script.
    assert.ok(bytes.length<result.bytes);
    assert.ok(gzipSync(bytes).length<gzipSync(zip).length);
    const dir=api.classDirectory(bytes);
    const meta=dir.entries.get("example/Test.class");
    const data=api.materializeLazyBuffer({classPack:dir,meta});
    assert.equal(data[0],202);
    data[0]=1;
    assert.equal(api.extractZipEntry(dir,meta,false)[0],202);
});

test("invalid directory lengths, missing constants and truncated streams fail",()=>{
    const copy=()=>Buffer.from(bytes);
    for(const n of [0,4,11,12,26,bytes.length-1]) assert.throws(()=>api.classDirectory(bytes.subarray(0,n)));
    for(const offset of [4,8,14,18,22,26]) {
        const input=copy();
        input.writeUInt32LE(0xffffffff,offset);
        assert.throws(()=>api.classDirectory(input));
    }
    const broken=copy();
    broken[api.classDirectory(bytes).offsets[0]]=2;
    assert.throws(()=>api.classDirectory(broken),/constant/);
    const extra=Buffer.concat([bytes,Buffer.from([0])]);
    assert.throws(()=>api.classDirectory(extra),/size/);
});

test("out-of-range references and truncated or overflowing tokens fail",()=>{
    for (const values of [[0],[255,127],[254,127],[128,128,128,128,16],[128,128,128,128,128,0]]) {
        const input=Buffer.from(bytes);
        const dir=api.classDirectory(input);
        const meta=dir.entries.get("example/Test.class");
        input.set(values,meta.opStart);
        assert.throws(()=>api.extractZipEntry(dir,meta,false),/class pack/i);
    }
    const dir=api.classDirectory(bytes);
    const entry=dir.entries.get("example/Test.class");
    assert.throws(()=>api.extractZipEntry(dir,{...entry,opEnd:entry.opStart+1}),/class pack/i);
    assert.throws(()=>api.materializeLazyBuffer({classPack:dir,meta:{...entry,uncompSize:10}}),/overflow/);
});

test("legacy WCP1 literal and reference runs still expand lazily",()=>{
    // One file named x. Twenty literal bytes, one UTF-8 constant and a tail.
    const path=Buffer.from("x");
    const raw=Buffer.alloc(20,7);
    const record=Buffer.from([1,0,1,65]);
    const tail=Buffer.from([0,42]);
    const header=Buffer.alloc(30);
    header.set([87,67,80,1]);
    header.writeUInt32LE(1,4);
    header.writeUInt32LE(1,8);
    header.writeUInt16LE(path.length,12);
    header.writeUInt32LE(raw.length+record.length+tail.length,14);
    header.writeUInt32LE(tail.length,18);
    header.writeUInt32LE(2,22);
    header.writeUInt32LE(raw.length,26);
    const legacy=Buffer.concat([header,path,record,Buffer.from([40,1]),raw,tail]);
    const dir=api.classDirectory(legacy);
    const meta=dir.entries.get("x");
    const data=api.materializeLazyBuffer({classPack:dir,meta});
    assert.deepEqual(Buffer.from(data),Buffer.concat([raw,record,tail]));
    for (const values of [[0],[3],[42],[128,128]]) {
        const copy=Buffer.from(legacy);
        copy.set(values,meta.opStart);
        assert.throws(()=>api.extractZipEntry(api.classDirectory(copy),meta,false),/class pack/i);
    }
});

// Include every tag, both possible operand widths for bootstrap indices,
// far forward and backward references, and near-maximum-length constants.
// These fixtures exercise the binary codec without executing the classes.
const wide=String.raw`
import io, sys, zipfile, struct
sys.path.insert(0,".")
from class_pack import pack
def s(b):
    return b"\1"+struct.pack(">H",len(b))+b
def ref(tag,*indices):
    return bytes([tag])+struct.pack(">"+"H"*len(indices),*indices)
rows=[s(b"regular"),ref(7,16600),ref(8,1)]
rows += [bytes([i])+bytes(range(4 if i<5 else 8)) for i in range(3,7)]
rows += [ref(i,2,1) for i in (9,10,11,12)]
rows += [b"\x0f\x06\x00\x0a",ref(16,1),ref(17,0,12),ref(18,300,12)]
rows += [ref(19,1),ref(20,1)]
rows += [s(b"com/example/repeated/"+b"x"*60+str(i).encode()) for i in range(17000)]
rows += [ref(7,1),ref(7,17010),s(b"z"*65535),s(b"z"*65534+b"f"),s(b"")]
data=struct.pack(">IHHH",0xcafebabe,0,69,len(rows)+3)+b"".join(rows)+b"tail"
f=io.BytesIO()
with zipfile.ZipFile(f,"w") as z:
    z.writestr("test/\u00e9/a.class",data)
    z.writestr("test/\u00e9/b",b"foo")
    z.writestr("test/\u00f1",b"")
    z.writestr("test/plain","bar")
    z.writestr("test/plain-prefix","baz")
    z.writestr("test/tiny.class",bytes.fromhex("cafebabe000000450001"))
original=f.getvalue()
sys.stdout.buffer.write(struct.pack("<I",len(original))+original+pack(original))`;
const wideResult=execFileSync(python,["-I","-c",wide],{cwd,maxBuffer:8*1024*1024});
const cut=4+wideResult.readUInt32LE();
const widePack=wideResult.subarray(cut);

test("WCP2 reconstructs all tags, long constants, 3-byte references and Unicode paths",()=>{
    const dir=api.classDirectory(widePack);
    assert.equal(dir.entries.get("test/é/a.class").method,2);
    assert.equal(dir.entries.get("test/tiny.class").method,0);
    assert.ok(dir.offsets.some(n=>widePack[n]===255));
    const result=verify(api,wideResult.subarray(4,cut),widePack);
    assert.equal(result.entries,6);
    assert.equal(result.classes,2);
    assert.ok(result.dictionary>16384);
});

test("WCP2 rejects broken path and dictionary prefixes and chained references",()=>{
    const {offsets}=api.classDirectory(widePack);
    const i=offsets.findIndex(p=>widePack[p]>1);
    assert.ok(i>=8192);
    const p=offsets[i];
    assert.ok(widePack[offsets[i+1]]>1);
    for (const [at,bytes] of [[30,[1]], [p,[0]], [p,[255]], [p+1,[255,255]], [p+3,[0]], [offsets[i+1]+3,[1]]]) {
        const changed=Buffer.from(widePack);
        changed.set(bytes,at);
        assert.throws(()=>api.classDirectory(changed),/class pack/i);
    }
});

test("WCP2 bounds constant slots, headers, operands and far references",()=>{
    for (const [stream,offset,values] of [
        ["opStart",0,[1]], ["opStart",0,[13]], ["opStart",0,[14]], ["opStart",0,[128,0]],
        ["litStart",0,[0]], ["litStart",8,[0,1]], ["litStart",10,[0]],
        ["litStart",10,[255,255,255]], ["litStart",10,[255,255,0]], ["litStart",10,[255,255,4]]
    ]) {
        const input=Buffer.from(widePack);
        const dir=api.classDirectory(input);
        const entry=dir.entries.get("test/é/a.class");
        input.set(values,entry[stream]+offset);
        assert.throws(()=>api.extractZipEntry(dir,entry,false),/class pack/i);
    }
    const dir=api.classDirectory(widePack);
    const entry=dir.entries.get("test/é/a.class");
    for (const litEnd of [entry.litStart+9,entry.litStart+11,entry.litEnd-1])
        assert.throws(()=>api.extractZipEntry(dir,{...entry,litEnd},false),/class pack/i);
});
