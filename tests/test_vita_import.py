#!/usr/bin/env python3
"""Exercise the real Java VPK installer with synthetic, non-game test archives."""
from __future__ import annotations
import pathlib
import struct
import subprocess
import tempfile
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[1]

STUBS = {
    "android/net/Uri.java": r'''package android.net;
public final class Uri {
    public final String path;
    private Uri(String p) { path=p; }
    public static Uri parse(String p) { return new Uri(p); }
}''',
    "android/database/Cursor.java": r'''package android.database;
public interface Cursor extends java.io.Closeable {
    boolean moveToFirst(); int getColumnIndex(String name); boolean isNull(int index);
    long getLong(int index); void close();
}''',
    "android/provider/OpenableColumns.java": r'''package android.provider;
public final class OpenableColumns { public static final String SIZE="_size"; }''',
    "android/content/Context.java": r'''package android.content;
public class Context {
    private final java.io.File base;
    public Context(java.io.File b) { base=b; }
    public java.io.File getExternalFilesDir(String type) { return base; }
    public java.io.File getCacheDir() { java.io.File f=new java.io.File(base,"cache"); f.mkdirs(); return f; }
}''',
    "android/content/ContentResolver.java": r'''package android.content;
public class ContentResolver {
    public java.io.InputStream openInputStream(android.net.Uri uri) throws java.io.IOException {
        return new java.io.FileInputStream(uri.path);
    }
    public android.database.Cursor query(android.net.Uri uri,String[] projection,String selection,
            String[] args,String sort) {
        final long size=new java.io.File(uri.path).length();
        return new android.database.Cursor() {
            public boolean moveToFirst(){return true;}
            public int getColumnIndex(String name){return name.equals(android.provider.OpenableColumns.SIZE)?0:-1;}
            public boolean isNull(int index){return false;}
            public long getLong(int index){return size;}
            public void close(){}
        };
    }
}''',
    "io/github/p4grecomp/Launcher.java": r'''package io.github.p4grecomp;
final class Launcher {
    static java.io.File installationDir(android.content.Context c) { return c.getExternalFilesDir(null); }
}''',
    "io/github/p4grecomp/VitaInstallerTest.java": r'''package io.github.p4grecomp;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
public final class VitaInstallerTest {
    public static void main(String[] args) throws Exception {
        File base=new File(args[0]); base.mkdirs();
        android.content.Context context=new android.content.Context(base);
        android.content.ContentResolver resolver=new android.content.ContentResolver();
        List<String> stages=new ArrayList<>();
        VitaGameInstaller.Result result=VitaGameInstaller.importVpk(resolver,
            android.net.Uri.parse(args[1]),context,
            (stage,pct,current,total,detail)->stages.add(stage+":"+pct),new AtomicBoolean(false));
        check("Persona 4 Synthetic".equals(result.title),"TITLE parse: "+result.title);
        check("PCSE00001".equals(result.titleId),"TITLE_ID parse: "+result.titleId);
        check("eboot.bin".equals(result.executable),"eboot detection: "+result.executable);
        check("ELF32_ARM_CANDIDATE".equals(result.executableState),"ELF state: "+result.executableState);
        check(result.elfCount==1,"ELF inventory: "+result.elfCount);
        check(result.moduleCount==1,"SUPRX inventory: "+result.moduleCount);
        check(VitaGameInstaller.mainExecutable(context)!=null,"main executable file missing");
        check(VitaGameInstaller.installed(context),"inventory was not committed");
        check(stages.stream().anyMatch(s->s.startsWith("Mengekstrak VPK:")),"extract progress missing");
        check(stages.stream().anyMatch(s->s.equals("Selesai:100")),"completion progress missing");

        boolean rejected=false;
        try { VitaGameInstaller.importVpk(resolver,android.net.Uri.parse(args[2]),context,null,new AtomicBoolean(false)); }
        catch(java.io.IOException expected) { rejected=true; }
        check(rejected,"path traversal archive was accepted");
        check("PCSE00001".equals(VitaGameInstaller.readInstalled(context).titleId),
              "failed import replaced the previous game");
        check(VitaGameInstaller.mainExecutable(context)!=null,"failed import damaged the previous game");

        boolean cancelled=false;
        try { VitaGameInstaller.importVpk(resolver,android.net.Uri.parse(args[1]),context,null,new AtomicBoolean(true)); }
        catch(java.io.IOException expected) { cancelled=true; }
        check(cancelled,"pre-cancelled import did not stop");
        check("PCSE00001".equals(VitaGameInstaller.readInstalled(context).titleId),
              "cancelled import replaced the previous game");
        System.out.println("PASS: VPK extraction, SFO, ELF/SUPRX inventory, progress, traversal rejection, rollback and cancellation");
    }
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
}''',
}

def make_sfo() -> bytes:
    title=b"Persona 4 Synthetic\0"
    title_id=b"PCSE00001\0"
    keys=b"TITLE\0TITLE_ID\0"
    key_title=0
    key_id=len(b"TITLE\0")
    data_title=0
    data_id=len(title)
    index=(
        struct.pack("<HHIII",key_title,0x0204,len(title),len(title),data_title)+
        struct.pack("<HHIII",key_id,0x0204,len(title_id),len(title_id),data_id)
    )
    key_offset=20+len(index)
    data_offset=key_offset+len(keys)
    header=b"\0PSF"+struct.pack("<IIII",0x00000101,key_offset,data_offset,2)
    return header+index+keys+title+title_id

def make_elf() -> bytes:
    data=bytearray(52)
    data[:4]=b"\x7fELF"
    data[4:7]=bytes((1,1,1))
    struct.pack_into("<H",data,18,40)
    return bytes(data)

def main() -> int:
    with tempfile.TemporaryDirectory(prefix="vita-vpk-test-") as td:
        temp=pathlib.Path(td)
        valid=temp/"valid.vpk"
        with zipfile.ZipFile(valid,"w",zipfile.ZIP_DEFLATED) as z:
            z.writestr("sce_sys/param.sfo",make_sfo())
            z.writestr("eboot.bin",make_elf())
            z.writestr("sce_module/test.suprx",b"SYNTHETIC MODULE")
        malicious=temp/"malicious.vpk"
        with zipfile.ZipFile(malicious,"w",zipfile.ZIP_DEFLATED) as z:
            z.writestr("../escape.txt",b"must not escape staging directory")
        sources=[]
        for name,content in STUBS.items():
            path=temp/"src"/name
            path.parent.mkdir(parents=True,exist_ok=True)
            path.write_text(content,encoding="utf-8")
            sources.append(str(path))
        sources += [
            str(ROOT/"games/p4g/java/io/github/p4grecomp/VitaGameInstaller.java"),
            str(temp/"src/io/github/p4grecomp/VitaInstallerTest.java"),
        ]
        classes=temp/"classes";classes.mkdir()
        subprocess.run(["javac","-encoding","UTF-8","--release","8","-d",str(classes),*sources],check=True)
        subprocess.run(["java","-cp",str(classes),"io.github.p4grecomp.VitaInstallerTest",
                        str(temp/"appdata"),str(valid),str(malicious)],check=True)
    return 0

if __name__=="__main__":
    raise SystemExit(main())
