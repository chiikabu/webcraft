package net.minecraft.client.web;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.web.engine.FileExports;
import org.teavm.runtime.fs.VirtualFileSystemProvider;
import org.teavm.runtime.fs.memory.InMemoryVirtualFileSystem;

/** JDK round trip through the game's in-memory filesystem and real save tracker.
 *  A Map stands in for the asynchronous IndexedDB piece sink. */
public final class RootFileCheck {
    private static final String PATH = "/test-data.dat";
    private static final String DIR = "/config";
    private static final String SCHEMATIC = "/schematics/builds/house.litematic";
    private static final String DB = "/_game-data";
    private static final class Store implements WebSaves.PieceSink {
        final Map<String,byte[]> values = new HashMap<>();
        public void put(String k, byte[] b, int n) { values.put(k,Arrays.copyOf(b,n)); }
        public void remove(String k) { values.remove(k); }
    }
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
    public static void main(String[] args) throws Exception {
        VirtualFileSystemProvider.setInstance(new InMemoryVirtualFileSystem());
        check(!WebSaves.mirrored(PATH),"plain game");
        check(WebSaves.mirrored(SCHEMATIC),"plain game schematics");
        FileExports.x_fsMount();
        WebSaves.splitRoots(false,true);
        WebSaves.installFsTracker();
        check(WebSaves.mirrored(PATH) && WebSaves.isCandidateRoot("/Other_3.nbt"),"page data");
        check(!WebSaves.mirrored("/saves/world/a.dat"),"world remains owned by worker");
        check(WebSaves.mirrored(DIR+PATH),"configuration remains mirrored");
        check(WebSaves.mirrored(SCHEMATIC) && WebSaves.isCandidateRoot(SCHEMATIC),"page owns schematics");
        check(WebSaves.pieceIndex(DB+PATH)==0 && PATH.equals(WebSaves.piecePath(DB+PATH)),"whole root value");
        check(WebSaves.pieceIndex(DIR+PATH)==-1,"legacy config key");
        for (String invalid : new String[]{"/.hidden.dat","/../file.dat","/test.jar","/log.txt","/tmp/foo.dat",
                "/auth-vault.dat","/MS_TOKEN.dat","/launcher_accounts.nbt","/key\\name.dat","/foo\nbar.dat",
                "/foo\u0001.dat","/_modjar/archive/m.dat","/some.dat/part","/config/tmp.dat","/saves/a.dat"}) {
            check(WebSaves.logicalPath(DB+invalid)==null, "restore path " + invalid);
            check(WebSaves.piecePath(DB+invalid)==null, "whole path " + invalid);
            check(WebSaves.piecePath("\u0001"+DB+invalid+"\u00010")==null, "piece path " + invalid);
        }
        byte[] data = new byte[WebSaves.PIECE+5];
        data[0]=64;
        data[data.length-1]=72;
        byte[] config = {1,2,3};
        WebSaves.writeFile(PATH,data);
        WebSaves.writeFile(DIR+PATH,config);
        WebSaves.writeFile(SCHEMATIC,data);
        WebSaves.writeFile("/scratch.tmp",config);
        WebSaves.writeFile("/other.dat/ignored.nbt",config);
        Map<String,long[]> tree = new HashMap<>();
        WebSaves.walk(DIR,tree);
        check(tree.size()==2 && tree.containsKey(PATH) && tree.containsKey(DIR+PATH),"shallow scan " + tree.keySet());
        Store db = new Store();
        check(WebSaves.mirror(PATH,db) && WebSaves.mirror(DIR+PATH,db),"mirror");
        check(db.values.size()==3 && db.values.containsKey("\u0001"+DB+PATH+"\u00011"),"idb keys");
        check(WebSaves.mirror(SCHEMATIC,db),"mirror schematics");
        check(VirtualFileSystemProvider.getInstance().getFile(SCHEMATIC).delete(),"delete schematic");
        check(VirtualFileSystemProvider.getInstance().getFile(PATH).delete(),"delete virtual file");
        for (var entry : db.values.entrySet()) {
            var path = WebSaves.piecePath(entry.getKey());
            WebSaves.writePiece(path,WebSaves.pieceIndex(entry.getKey()),entry.getValue());
        }
        check(Arrays.equals(data,WebSaves.readFile(PATH)),"root restored");
        check(Arrays.equals(config,WebSaves.readFile(DIR+PATH)),"config restored");
        check(Arrays.equals(data,WebSaves.readFile(SCHEMATIC)),"schematic restored");
        WebSaves.forget(SCHEMATIC,db);
        WebSaves.writeFile(PATH,config);
        check(WebSaves.mirror(PATH,db) && db.values.size()==2,"shrink");
        WebSaves.forget(PATH,db);
        check(db.values.size()==1 && db.values.containsKey(WebSaves.pieceKey(DIR+PATH,0)),"forget only root file");
        WebSaves.splitRoots(true,false);
        check(!WebSaves.mirrored(SCHEMATIC),"worker cannot persist page schematics");
        check(!WebSaves.mirrored(PATH) && !WebSaves.isCandidateRoot(PATH),"worker cannot persist page data");
        check(WebSaves.logicalPath(DB+PATH)==null && WebSaves.mirrored("/saves/x/test.dat"),"worker restore");
        System.out.println("Root file names, filtering, page ownership, piece restore, shrinking and deletion passed");
    }
}
