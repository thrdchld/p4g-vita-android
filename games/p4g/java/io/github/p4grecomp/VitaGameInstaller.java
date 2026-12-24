package io.github.p4grecomp;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** VPK-only installer. It extracts; it never decrypts SELF/NoNpDrm content. */
final class VitaGameInstaller {
    static final long MAX_TOTAL = 32L * 1024 * 1024 * 1024;
    static final long MAX_ENTRY = 4L * 1024 * 1024 * 1024;
    static final int MAX_ENTRIES = 150000;
    static final String FORMAT = "vita-vpk-inventory-v2";

    interface ProgressListener {
        void onProgress(String stage, int percent, long current, long total, String detail);
    }

    static File root(Context c) throws IOException {
        File base = Launcher.installationDir(c);
        File dir = new File(base, "vita");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Tidak bisa membuat folder game Vita.");
        return dir;
    }

    static File gameDir(Context c) throws IOException { return new File(root(c), "game"); }
    static File analysisDir(Context c) throws IOException {
        File dir = new File(root(c), "analysis");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Tidak bisa membuat folder analisis.");
        return dir;
    }
    static File logFile(Context c) throws IOException { return new File(root(c), "diagnostics.log"); }
    static File latestLog(Context c) throws IOException { return new File(analysisDir(c), "latest.log"); }

    static void log(Context c, String level, String message) {
        try {
            File f = logFile(c);
            try (Writer w = new OutputStreamWriter(new FileOutputStream(f, true), StandardCharsets.UTF_8)) {
                String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
                w.write(stamp + " [" + level + "] " + message + "\n");
            }
        } catch (Exception ignored) { }
    }

    static final class Result {
        String title = "Game Vita";
        String titleId = "Tidak diketahui";
        String executable = "";
        String executableState = "NOT_FOUND";
        int elfCount;
        int moduleCount;
        int entryCount;
        long bytes;
        final List<String> modules = new ArrayList<>();
        String summary() {
            return "Judul: " + title + "\nTitle ID: " + titleId +
                "\nExecutable utama: " + (executable.isEmpty() ? "Tidak ditemukan" : executable) +
                "\nStatus awal: " + executableState +
                "\nKandidat ELF ARM: " + elfCount +
                "\nModul .suprx: " + moduleCount +
                "\nJumlah file: " + entryCount +
                "\nUkuran ekstraksi: " + String.format(Locale.ROOT, "%.2f GB", bytes / 1e9);
        }
    }

    static boolean installed(Context c) {
        try { return new File(gameDir(c), "vita-inventory.properties").isFile(); }
        catch (Exception e) { return false; }
    }

    static Result readInstalled(Context c) {
        Result r = new Result();
        try (InputStream in = new FileInputStream(new File(gameDir(c), "vita-inventory.properties"))) {
            Properties p = new Properties(); p.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            r.title=p.getProperty("title",r.title); r.titleId=p.getProperty("titleId",r.titleId);
            r.executable=p.getProperty("executable",""); r.executableState=p.getProperty("executableState",r.executableState);
            r.elfCount=Integer.parseInt(p.getProperty("elfCount","0"));
            r.moduleCount=Integer.parseInt(p.getProperty("moduleCount","0"));
            r.entryCount=Integer.parseInt(p.getProperty("entryCount","0"));
            r.bytes=Long.parseLong(p.getProperty("bytes","0"));
            String list=p.getProperty("modules","");
            if(!list.isEmpty()) r.modules.addAll(Arrays.asList(list.split("\\n")));
        } catch(Exception ignored) { }
        return r;
    }

    static File mainExecutable(Context c) throws IOException {
        if (!installed(c)) return null;
        Result r=readInstalled(c);
        if(r.executable.isEmpty()) return null;
        File game=gameDir(c), file=new File(game,r.executable);
        String prefix=game.getCanonicalPath()+File.separator;
        return file.getCanonicalPath().startsWith(prefix) && file.isFile() ? file : null;
    }

    static String installedSummary(Context c) {
        if (!installed(c)) return "Belum ada VPK yang diimpor.";
        Result r=readInstalled(c);
        return r.summary();
    }

    static Result importVpk(ContentResolver resolver, Uri uri, Context context,
                            ProgressListener listener, AtomicBoolean cancelled) throws Exception {
        File root=root(context);
        File archive=File.createTempFile("vita-vpk-", ".zip", context.getCacheDir());
        File stage=new File(root, ".staging-"+UUID.randomUUID());
        File live=new File(root,"game");
        File backup=new File(root,".previous");
        Result result=new Result();
        boolean published=false;
        try {
            long sourceSize=querySize(resolver,uri);
            report(listener,"Menyalin VPK",1,0,sourceSize,"Menyalin arsip ke penyimpanan sementara.");
            copyArchive(resolver,uri,archive,sourceSize,listener,cancelled);
            checkCancelled(cancelled);
            report(listener,"Memeriksa isi VPK",17,0,0,"Memeriksa struktur ZIP, nama file, dan kebutuhan ruang.");
            List<ZipEntry> entries=new ArrayList<>();
            Set<String> names=new HashSet<>();
            long total=0;
            try(ZipFile zip=new ZipFile(archive)) {
                Enumeration<? extends ZipEntry> all=zip.entries();
                while(all.hasMoreElements()) {
                    checkCancelled(cancelled);
                    ZipEntry e=all.nextElement();
                    if(entries.size()>=MAX_ENTRIES) throw new IOException("VPK memiliki terlalu banyak entri (batas 150.000).");
                    safeChild(stage,e.getName());
                    if(!names.add(e.getName())) throw new IOException("VPK memiliki nama entri duplikat: "+e.getName());
                    if(!e.isDirectory()) {
                        if(e.getSize()<0) throw new IOException("Ukuran entri tidak diketahui: "+e.getName());
                        if(e.getSize()>MAX_ENTRY) throw new IOException("Satu file melewati batas aman 4 GB: "+e.getName());
                        total+=e.getSize();
                        if(total>MAX_TOTAL) throw new IOException("Ukuran ekstraksi melewati batas aman 32 GB.");
                    }
                    entries.add(e);
                    if(entries.size()%256==0) report(listener,"Memeriksa isi VPK",-2,entries.size(),0,"Memeriksa "+entries.size()+" entri ZIP.");
                }
                if(entries.isEmpty()) throw new IOException("VPK kosong atau bukan arsip ZIP yang valid.");
                if(total>root.getUsableSpace()) throw new IOException("Ruang kosong tidak cukup. Dibutuhkan sekitar "+(total/1048576)+" MiB, tersedia "+(root.getUsableSpace()/1048576)+" MiB.");
                if(!stage.mkdirs()) throw new IOException("Tidak bisa membuat folder ekstraksi sementara.");
                report(listener,"Mengekstrak VPK",20,0,total,"0 dari "+entries.size()+" entri.");
                byte[] buffer=new byte[128*1024];
                long copied=0; int done=0; int lastPercent=20;
                for(ZipEntry entry:entries) {
                    checkCancelled(cancelled);
                    File out=safeChild(stage,entry.getName());
                    if(entry.isDirectory()) {
                        if(!out.isDirectory()&&!out.mkdirs()) throw new IOException("Gagal membuat folder: "+entry.getName());
                    } else {
                        File parent=out.getParentFile();
                        if(!parent.isDirectory()&&!parent.mkdirs()) throw new IOException("Gagal membuat folder: "+entry.getName());
                        try(InputStream in=zip.getInputStream(entry);
                            OutputStream dst=new BufferedOutputStream(new FileOutputStream(out))) {
                            long fileBytes=0;
                            for(int n;(n=in.read(buffer))!=-1;) {
                                checkCancelled(cancelled);
                                fileBytes+=n; copied+=n;
                                if(fileBytes>entry.getSize()||copied>total) throw new IOException("Ukuran hasil ekstraksi tidak sesuai: "+entry.getName());
                                dst.write(buffer,0,n);
                                int pct=total==0?85:20+(int)Math.min(65,(copied*65)/Math.max(1,total));
                                if(pct>lastPercent || copied% (4L*1024*1024)<n) {
                                    lastPercent=pct;
                                    report(listener,"Mengekstrak VPK",pct,copied,total,
                                        "File "+(done+1)+"/"+entries.size()+": "+entry.getName());
                                }
                            }
                            if(fileBytes!=entry.getSize()) throw new IOException("Ukuran file hasil ekstraksi tidak cocok: "+entry.getName());
                        }
                    }
                    done++;
                }
                if(copied!=total) throw new IOException("Ukuran total hasil ekstraksi tidak cocok.");
                result.bytes=copied; result.entryCount=entries.size();
                report(listener,"Memeriksa executable dan modul",-2,copied,total,"Membaca param.sfo dan memindai executable Vita.");
                inspect(stage,result);
                checkCancelled(cancelled);
                writeInventory(stage,result);
                report(listener,"Menyimpan hasil instalasi",96,copied,total,"Memindahkan folder hasil ekstraksi secara aman.");
                if(backup.exists()) deleteTree(backup);
                if(live.exists()&&!live.renameTo(backup)) throw new IOException("Tidak bisa mengamankan instalasi sebelumnya.");
                if(!stage.renameTo(live)) {
                    if(backup.exists()) backup.renameTo(live);
                    throw new IOException("Tidak bisa menerbitkan hasil ekstraksi.");
                }
                published=true;
                deleteTree(backup);
            }
            report(listener,"Selesai",100,result.bytes,result.bytes,"VPK berhasil diekstrak dan inventaris disimpan.");
            log(context,"INFO","VPK_IMPORT_OK titleId="+result.titleId+" executable="+result.executable+" state="+result.executableState+" entries="+result.entryCount+" bytes="+result.bytes);
            return result;
        } catch(Exception e) {
            log(context,"ERROR","VPK_IMPORT_FAILED "+e.getClass().getSimpleName()+": "+String.valueOf(e.getMessage()));
            if(stage.exists()) deleteTree(stage);
            throw e;
        } finally {
            archive.delete();
            if(!published && stage.exists()) deleteTree(stage);
        }
    }

    private static void copyArchive(ContentResolver resolver,Uri uri,File out,long total,
                                    ProgressListener listener,AtomicBoolean cancelled)throws Exception {
        try(InputStream in=resolver.openInputStream(uri);
            OutputStream dst=new BufferedOutputStream(new FileOutputStream(out))) {
            if(in==null) throw new IOException("File VPK tidak dapat dibuka.");
            byte[] b=new byte[128*1024]; long nread=0; int last=1;
            for(int n;(n=in.read(b))!=-1;) {
                checkCancelled(cancelled); nread+=n;
                if(nread>MAX_TOTAL) throw new IOException("Ukuran arsip VPK melewati batas 32 GB.");
                dst.write(b,0,n);
                int pct=total>0?1+(int)Math.min(14,nread*14/total):-2;
                if(pct!=last || total<=0 && nread%(4L*1024*1024)<n) {
                    last=pct;report(listener,"Menyalin VPK",pct,nread,total,
                        "Menyalin "+formatBytes(nread)+(total>0?" / "+formatBytes(total):" · ukuran file belum tersedia"));
                }
            }
            dst.flush();
        }
        if(total>0&&out.length()!=total) throw new IOException("Ukuran VPK berubah saat dibaca.");
    }

    private static long querySize(ContentResolver resolver,Uri uri) {
        try(Cursor c=resolver.query(uri,new String[]{OpenableColumns.SIZE},null,null,null)) {
            if(c!=null&&c.moveToFirst()) { int i=c.getColumnIndex(OpenableColumns.SIZE); if(i>=0&&!c.isNull(i))return c.getLong(i); }
        } catch(Exception ignored) { }
        return -1;
    }

    private static void report(ProgressListener l,String stage,int pct,long current,long total,String detail) {
        if(l!=null) l.onProgress(stage,pct<0?pct:Math.max(0,Math.min(100,pct)),current,total,detail);
    }
    private static void checkCancelled(AtomicBoolean c)throws IOException {
        if(Thread.currentThread().isInterrupted()||(c!=null&&c.get())) throw new IOException("Import dibatalkan pengguna.");
    }
    private static String formatBytes(long n) {
        if(n<1024)return n+" B"; if(n<1048576)return String.format(Locale.US,"%.1f KiB",n/1024.0);
        if(n<1073741824)return String.format(Locale.US,"%.1f MiB",n/1048576.0);
        return String.format(Locale.US,"%.2f GiB",n/1073741824.0);
    }

    private static File safeChild(File root,String entry)throws IOException {
        if(entry==null||entry.isEmpty()||entry.startsWith("/")||entry.indexOf('\\')>=0||entry.indexOf('\0')>=0)
            throw new IOException("Path entri VPK tidak aman.");
        String clean=entry.endsWith("/")?entry.substring(0,entry.length()-1):entry;
        String[] parts=clean.split("/",-1);
        for(String part:parts) if(part.isEmpty()||part.equals(".")||part.equals("..")||part.indexOf(':')>=0)
            throw new IOException("Path traversal terdeteksi di VPK: "+entry);
        File f=new File(root,clean);
        String prefix=root.getCanonicalPath()+File.separator;
        if(!f.getCanonicalPath().startsWith(prefix)) throw new IOException("Entri VPK keluar dari folder game.");
        return f;
    }

    private static void inspect(File game,Result r)throws Exception {
        File sfo=find(game,"param.sfo",8);
        if(sfo!=null) parseSfo(sfo,r);
        File eboot=new File(game,"eboot.bin");
        if(!eboot.isFile()) eboot=find(game,"eboot.bin",12);
        scan(game,game,0,r);
        if(eboot!=null&&eboot.isFile()) {
            r.executable=relative(game,eboot);
            r.executableState=elfState(eboot);
        } else {
            for(String m:r.modules) if(m.toLowerCase(Locale.ROOT).endsWith(".elf")) {
                r.executable=m;r.executableState=elfState(new File(game,m));break;
            }
        }
    }

    private static void scan(File root,File dir,int depth,Result r)throws Exception {
        if(depth>14)return;
        File[] files=dir.listFiles();if(files==null)throw new IOException("Tidak bisa membaca hasil ekstraksi.");
        for(File f:files) {
            if(f.isDirectory()) scan(root,f,depth+1,r);
            else {
                String n=f.getName().toLowerCase(Locale.ROOT);
                if(n.endsWith(".suprx")) {r.moduleCount++;if(r.modules.size()<2000)r.modules.add(relative(root,f));}
                if(isArmElf(f)) {r.elfCount++;String rel=relative(root,f);if(r.modules.size()<2000&&!r.modules.contains(rel))r.modules.add(rel);}
            }
        }
    }

    private static String elfState(File f) {
        try(RandomAccessFile in=new RandomAccessFile(f,"r")) {
            if(f.length()<4)return "FILE_TOO_SMALL";
            byte[] h=new byte[20];in.readFully(h);
            if(h[0]==0x7f&&h[1]=='E'&&h[2]=='L'&&h[3]=='F') {
                if(h[4]!=1||h[5]!=1)return "UNSUPPORTED_ELF_CLASS_OR_ENDIAN";
                int machine=(h[18]&255)|((h[19]&255)<<8);
                return machine==40?"ELF32_ARM_CANDIDATE":"UNSUPPORTED_MACHINE_"+machine;
            }
            if(h[0]=='S'&&h[1]=='C'&&h[2]=='E')return "VITA_SELF_CONTAINER";
            return "NON_ELF_CONTAINER_OR_UNKNOWN";
        } catch(Exception e){return "READ_ERROR";}
    }
    private static boolean isArmElf(File f) {
        try(RandomAccessFile in=new RandomAccessFile(f,"r")) {
            if(f.length()<52)return false;byte[] h=new byte[52];in.readFully(h);
            return h[0]==0x7f&&h[1]=='E'&&h[2]=='L'&&h[3]=='F'&&h[4]==1&&h[5]==1&&
                (((h[18]&255)|((h[19]&255)<<8))==40);
        } catch(Exception e){return false;}
    }
    private static File find(File dir,String name,int depth) {
        if(depth<0)return null;File[] fs=dir.listFiles();if(fs==null)return null;
        for(File f:fs){if(f.isFile()&&f.getName().equalsIgnoreCase(name))return f;
            if(f.isDirectory()&&depth>0){File hit=find(f,name,depth-1);if(hit!=null)return hit;}}
        return null;
    }
    private static void parseSfo(File file,Result r)throws Exception {
        if(file.length()>4L*1024*1024)throw new IOException("param.sfo terlalu besar.");
        byte[] b=new byte[(int)file.length()];
        try(InputStream in=new FileInputStream(file)){int off=0,n;while(off<b.length&&(n=in.read(b,off,b.length-off))>0)off+=n;if(off!=b.length)throw new EOFException("param.sfo terpotong.");}
        if(b.length<20||b[0]!=0||b[1]!='P'||b[2]!='S'||b[3]!='F')return;
        long keyOff=u32(b,8),dataOff=u32(b,12),count=u32(b,16);
        if(count>4096||keyOff<20||dataOff<keyOff||dataOff>b.length)return;
        for(int i=0;i<count;i++){
            int p=20+i*16;if(p+16>b.length)break;
            long ko=u16(b,p),len=u32(b,p+4),doff=u32(b,p+12);
            int fmt=(int)u16(b,p+2);long ks=keyOff+ko,ds=dataOff+doff;
            if(ks<0||ks>=dataOff||ds<0||len<=0||ds+len>b.length)continue;
            int ke=(int)ks;while(ke<dataOff&&b[ke]!=0)ke++;
            String key=new String(b,(int)ks,ke-(int)ks,StandardCharsets.US_ASCII);
            if(fmt==0x0204){int end=(int)ds;while(end<ds+len&&b[end]!=0)end++;
                String value=new String(b,(int)ds,end-(int)ds,StandardCharsets.UTF_8);
                if(key.equals("TITLE")&&!value.isEmpty())r.title=value;
                if(key.equals("TITLE_ID")&&!value.isEmpty())r.titleId=value;}
        }
    }
    private static long u16(byte[]b,int p){return(b[p]&255L)|((b[p+1]&255L)<<8);}
    private static long u32(byte[]b,int p){return(b[p]&255L)|((b[p+1]&255L)<<8)|((b[p+2]&255L)<<16)|((b[p+3]&255L)<<24);}
    private static String relative(File root,File f)throws IOException{return root.toPath().relativize(f.toPath()).toString().replace(File.separatorChar,'/');}
    private static void writeInventory(File game,Result r)throws IOException {
        Properties p=new Properties();p.setProperty("format",FORMAT);p.setProperty("title",r.title);p.setProperty("titleId",r.titleId);
        p.setProperty("executable",r.executable);p.setProperty("executableState",r.executableState);
        p.setProperty("elfCount",String.valueOf(r.elfCount));p.setProperty("moduleCount",String.valueOf(r.moduleCount));
        p.setProperty("entryCount",String.valueOf(r.entryCount));p.setProperty("bytes",String.valueOf(r.bytes));
        p.setProperty("modules",String.join("\n",r.modules));
        try(Writer w=new OutputStreamWriter(new FileOutputStream(new File(game,"vita-inventory.properties")),StandardCharsets.UTF_8)){p.store(w,"Vita VPK inventory");}
        try(Writer w=new OutputStreamWriter(new FileOutputStream(new File(game,"vita-inventory.txt")),StandardCharsets.UTF_8)){
            w.write(FORMAT+"\n"+r.summary()+"\n\nDaftar modul:\n");for(String m:r.modules)w.write(m+"\n");
        }
    }
    private static void deleteTree(File f)throws IOException {
        if(!f.exists())return;File[] fs=f.listFiles();if(fs!=null)for(File x:fs)deleteTree(x);
        if(!f.delete())throw new IOException("Tidak bisa membersihkan file sementara: "+f.getName());
    }
}
