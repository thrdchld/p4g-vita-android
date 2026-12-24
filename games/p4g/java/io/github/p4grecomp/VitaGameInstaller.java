package io.github.p4grecomp;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;

/**
 * Safe VPK import and Vita ELF inventory. This deliberately does not decrypt
 * SELF/NoNpDrm content or claim that finding an ELF means it can boot.
 */
final class VitaGameInstaller {
    static final long MAX_TOTAL = 32L * 1024 * 1024 * 1024;
    static final int MAX_ENTRIES = 150000;
    static final String FORMAT = "vita-vpk-inventory-v1";

    static File root(Context c) throws IOException {
        File base = Launcher.installationDir(c);
        File dir = new File(base, "vita");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Tidak bisa membuat folder game Vita.");
        return dir;
    }

    static final class Result {
        String title = "Game Vita";
        String titleId = "Tidak diketahui";
        String executable = "";
        String executableState = "NOT_FOUND";
        int elfCount;
        int moduleCount;
        long bytes;
        final List<String> modules = new ArrayList<>();
        String summary() {
            return "Judul: " + title + "\nTitle ID: " + titleId +
                "\nExecutable utama: " + (executable.isEmpty() ? "Tidak ditemukan" : executable) +
                "\nStatus executable: " + executableState +
                "\nKandidat ELF ARM: " + elfCount +
                "\nFile modul .suprx: " + moduleCount +
                "\nUkuran hasil ekstraksi: " + String.format(Locale.ROOT, "%.2f GB", bytes / 1e9);
        }
    }

    static boolean installed(Context c) {
        try { return new File(root(c), "inventory.txt").isFile(); }
        catch (Exception e) { return false; }
    }

    static String installedSummary(Context c) {
        try {
            File f = new File(root(c), "inventory.txt");
            if (!f.isFile()) return "Belum ada VPK yang diimpor.";
            byte[] b = new byte[(int)Math.min(f.length(), 65536)];
            try (InputStream in = new FileInputStream(f)) { int n=in.read(b); return n<=0 ? "Inventaris kosong." : new String(b,0,n,StandardCharsets.UTF_8); }
        } catch (Exception e) { return "Inventaris tidak dapat dibaca: " + e.getMessage(); }
    }

    static Result importVpk(ContentResolver resolver, Uri uri, Context context) throws Exception {
        File root = root(context);
        File stage = new File(root, ".staging-" + UUID.randomUUID());
        File live = new File(root, "game");
        File backup = new File(root, ".previous");
        if (!stage.mkdirs()) throw new IOException("Tidak bisa membuat folder sementara.");
        Result result = new Result();
        try {
            int count = 0;
            byte[] buffer = new byte[128 * 1024];
            try (InputStream raw = resolver.openInputStream(uri)) {
                if (raw == null) throw new IOException("File VPK tidak dapat dibuka.");
                try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(raw))) {
                    for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                        if (++count > MAX_ENTRIES) throw new IOException("VPK memiliki terlalu banyak entri.");
                        String name = entry.getName();
                        File out = safeChild(stage, name);
                        if (entry.isDirectory()) {
                            if (!out.isDirectory() && !out.mkdirs()) throw new IOException("Gagal membuat folder: " + name);
                        } else {
                            File parent = out.getParentFile();
                            if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Gagal membuat folder: " + name);
                            long copied = 0;
                            try (OutputStream dst = new BufferedOutputStream(new FileOutputStream(out))) {
                                for (int n; (n = zip.read(buffer)) != -1;) {
                                    copied += n; result.bytes += n;
                                    if (result.bytes > MAX_TOTAL) throw new IOException("Ukuran ekstraksi melewati batas aman 32 GB.");
                                    dst.write(buffer, 0, n);
                                }
                            }
                            if (entry.getSize() >= 0 && copied != entry.getSize())
                                throw new IOException("Ukuran entri ZIP tidak cocok: " + name);
                        }
                        zip.closeEntry();
                    }
                }
            }
            if (count == 0) throw new IOException("VPK kosong atau bukan arsip ZIP yang valid.");
            inspect(stage, result);
            writeInventory(stage, result);
            if (backup.exists()) deleteTree(backup);
            if (live.exists() && !live.renameTo(backup)) throw new IOException("Tidak bisa mengamankan instalasi sebelumnya.");
            if (!stage.renameTo(live)) {
                if (backup.exists()) backup.renameTo(live);
                throw new IOException("Tidak bisa menerbitkan hasil ekstraksi.");
            }
            deleteTree(backup);
            writeSummary(new File(root, "inventory.txt"), result);
            return result;
        } catch (Exception e) {
            deleteTree(stage);
            throw e;
        }
    }

    private static File safeChild(File root, String entry) throws IOException {
        if (entry == null || entry.isEmpty() || entry.startsWith("/") || entry.indexOf('\\') >= 0 || entry.indexOf('\0') >= 0)
            throw new IOException("Path entri VPK tidak aman.");
        for (String part : entry.split("/", -1))
            if (part.equals("..") || part.equals(".") || part.isEmpty() && !entry.endsWith("/"))
                throw new IOException("Path traversal terdeteksi di VPK: " + entry);
        File f = new File(root, entry);
        String prefix = root.getCanonicalPath() + File.separator;
        if (!f.getCanonicalPath().startsWith(prefix)) throw new IOException("Entri VPK keluar dari folder game.");
        return f;
    }

    private static void inspect(File game, Result r) throws Exception {
        File sfo = find(game, "param.sfo", 8);
        if (sfo != null) parseSfo(sfo, r);
        File eboot = new File(game, "eboot.bin");
        if (eboot.isFile()) {
            r.executable = relative(game, eboot);
            r.executableState = elfState(eboot);
        }
        scan(game, game, 0, r);
        if (r.executable.isEmpty()) {
            for (String candidate : r.modules) if (candidate.toLowerCase(Locale.ROOT).endsWith(".elf")) {
                r.executable = candidate; r.executableState = elfState(new File(game, candidate)); break;
            }
        }
        if (r.executable.isEmpty()) r.executableState = "NOT_FOUND";
    }

    private static void scan(File root, File dir, int depth, Result r) throws Exception {
        if (depth > 12) return;
        File[] files = dir.listFiles();
        if (files == null) throw new IOException("Tidak bisa membaca hasil ekstraksi.");
        for (File f : files) {
            if (f.isDirectory()) scan(root, f, depth + 1, r);
            else {
                String n = f.getName().toLowerCase(Locale.ROOT);
                if (n.endsWith(".suprx")) { r.moduleCount++; if (r.modules.size() < 1000) r.modules.add(relative(root,f)); }
                if (isArmElf(f)) { r.elfCount++; if (r.modules.size() < 1000 && !r.modules.contains(relative(root,f))) r.modules.add(relative(root,f)); }
            }
        }
    }

    private static String elfState(File f) {
        try {
            if (f.length() < 52) return "TOO_SMALL";
            try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
                byte[] h = new byte[52]; in.readFully(h);
                if (h[0] != 0x7f || h[1] != 'E' || h[2] != 'L' || h[3] != 'F') return "NOT_ELF_OR_SELF_ENCRYPTED";
                if (h[4] != 1 || h[5] != 1) return "UNSUPPORTED_ELF_CLASS_OR_ENDIAN";
                int machine = (h[18]&255) | ((h[19]&255)<<8);
                return machine == 40 ? "ELF32_ARM_CANDIDATE" : "UNSUPPORTED_MACHINE_" + machine;
            }
        } catch (Exception e) { return "READ_ERROR"; }
    }

    private static boolean isArmElf(File f) {
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            if (f.length() < 52) return false;
            byte[] h=new byte[52]; in.readFully(h);
            return h[0]==0x7f && h[1]=='E' && h[2]=='L' && h[3]=='F' && h[4]==1 && h[5]==1 &&
                ((h[18]&255)|((h[19]&255)<<8))==40;
        } catch(Exception e) { return false; }
    }

    private static File find(File dir, String name, int depth) {
        if (depth < 0) return null;
        File[] fs=dir.listFiles(); if(fs==null)return null;
        for(File f:fs) {
            if(f.isFile() && f.getName().equalsIgnoreCase(name)) return f;
            if(f.isDirectory() && depth>0) { File hit=find(f,name,depth-1); if(hit!=null)return hit; }
        }
        return null;
    }

    private static void parseSfo(File file, Result r) throws Exception {
        byte[] b = new byte[(int)Math.min(file.length(), 4*1024*1024)];
        try(InputStream in=new FileInputStream(file)){int off=0,n;while(off<b.length&&(n=in.read(b,off,b.length-off))>0)off+=n;if(off!=b.length)b=Arrays.copyOf(b,off);}
        if(b.length<20 || b[0]!=0 || b[1]!='P' || b[2]!='S' || b[3]!='F') return;
        int keyOff=u32(b,8), dataOff=u32(b,12), count=u32(b,16);
        if(count>4096 || keyOff<20 || dataOff<keyOff || dataOff>b.length) return;
        for(int i=0;i<count;i++){
            int p=20+i*16;if(p+16>b.length)break;
            int ko=u16(b,p), fmt=u16(b,p+2), len=u32(b,p+4), doff=u32(b,p+12);
            int ks=keyOff+ko, ds=dataOff+doff;
            if(ks<0||ks>=dataOff||ds<0||len<0||ds+len>b.length)continue;
            int ke=ks;while(ke<dataOff&&b[ke]!=0)ke++;
            String key=new String(b,ks,ke-ks,StandardCharsets.US_ASCII);
            if(fmt==0x0204 && len>0){
                int end=ds;while(end<ds+len&&b[end]!=0)end++;
                String val=new String(b,ds,end-ds,StandardCharsets.UTF_8);
                if(key.equals("TITLE")&&!val.isEmpty())r.title=val;
                if(key.equals("TITLE_ID")&&!val.isEmpty())r.titleId=val;
            }
        }
    }
    private static int u16(byte[] b,int p){return (b[p]&255)|((b[p+1]&255)<<8);}
    private static int u32(byte[] b,int p){return (b[p]&255)|((b[p+1]&255)<<8)|((b[p+2]&255)<<16)|((b[p+3]&255)<<24);}
    private static String relative(File root,File f)throws IOException{return root.toPath().relativize(f.toPath()).toString().replace(File.separatorChar,'/');}
    private static void writeInventory(File game,Result r)throws IOException{
        try(Writer w=new OutputStreamWriter(new FileOutputStream(new File(game,"vita-inventory.txt")),StandardCharsets.UTF_8)){
            w.write(FORMAT+"\n"+r.summary()+"\n\nDaftar modul:\n");for(String m:r.modules)w.write(m+"\n");
        }
    }
    private static void writeSummary(File file,Result r)throws IOException{
        File tmp=new File(file.getParentFile(),".inventory.tmp");
        try(Writer w=new OutputStreamWriter(new FileOutputStream(tmp),StandardCharsets.UTF_8)){w.write(FORMAT+"\n"+r.summary()+"\n");}
        if(!tmp.renameTo(file))throw new IOException("Gagal menyimpan inventaris VPK.");
    }
    private static void deleteTree(File f)throws IOException{
        if(!f.exists())return;File[] fs=f.listFiles();if(fs!=null)for(File x:fs)deleteTree(x);
        if(!f.delete())throw new IOException("Tidak bisa membersihkan file sementara: "+f.getName());
    }
}
