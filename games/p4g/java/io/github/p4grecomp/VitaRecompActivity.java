package io.github.p4grecomp;

import android.app.Activity;
import android.os.Bundle;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;

public class VitaRecompActivity extends Activity {
    private TextView stageText,detailText;
    private ProgressBar progress;
    private Button startButton;
    private boolean running,libraryReady;
    private static native int runCommand(String[] args,String logPath);

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state); Lang.load(this); P4gTheme.apply(this);
        try { System.loadLibrary("vita_recomp_cli"); libraryReady=true; }
        catch(Throwable e) { VitaGameInstaller.log(this,"ERROR","Native recompiler load failed: "+e); }
        LinearLayout root=new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(22),dp(22),dp(22),dp(22)); root.setBackgroundColor(P4gTheme.BACKGROUND);
        TextView title=new TextView(this); title.setText("ANALISIS & RECOMPILASI"); P4gTheme.headline(title); title.setTextSize(24); root.addView(title);
        TextView game=new TextView(this); game.setText(VitaGameInstaller.installedSummary(this)); game.setTextColor(P4gTheme.MUTED); game.setTextSize(13); game.setPadding(0,dp(8),0,dp(16)); root.addView(game);
        stageText=new TextView(this); stageText.setText(libraryReady?"Siap menjalankan armrecomp":"Backend recompilasi tidak tersedia"); stageText.setTextColor(P4gTheme.TEXT); stageText.setTextSize(18); root.addView(stageText);
        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal); progress.setMax(100); progress.setProgress(0);
        LinearLayout.LayoutParams pp=new LinearLayout.LayoutParams(-1,dp(12)); pp.topMargin=dp(12); pp.bottomMargin=dp(10); root.addView(progress,pp);
        detailText=new TextView(this); detailText.setTextColor(P4gTheme.MUTED); detailText.setTextSize(14); detailText.setPadding(0,dp(6),0,dp(16));
        detailText.setText(libraryReady?"Pipeline: info → ekstraksi SELF jika tidak terenkripsi → coverage → discovery → emit C."
            :"APK belum memuat libvita_recomp_cli.so. Bangun ulang APK dari workflow Vita launcher."); root.addView(detailText);
        TextView warning=new TextView(this); warning.setText("Hasil tahap ini adalah source C dan laporan. Source belum dikompilasi menjadi library game, belum menjalankan module_start, dan belum membuktikan game bisa dimainkan."); warning.setTextColor(P4gTheme.YELLOW); warning.setTextSize(13); root.addView(warning);
        startButton=new Button(this); P4gTheme.button(startButton,true); startButton.setAllCaps(false); startButton.setText("Mulai analisis & recompilasi"); startButton.setEnabled(libraryReady);
        LinearLayout.LayoutParams bp=new LinearLayout.LayoutParams(-1,dp(50)); bp.topMargin=dp(22); root.addView(startButton,bp);
        Button logs=new Button(this); P4gTheme.button(logs,false); logs.setAllCaps(false); logs.setText("Buka log diagnostik"); root.addView(logs,new LinearLayout.LayoutParams(-1,dp(46)));
        Button back=new Button(this); P4gTheme.button(back,false); back.setAllCaps(false); back.setText("Kembali"); root.addView(back,new LinearLayout.LayoutParams(-1,dp(46)));
        startButton.setOnClickListener(v->startAnalysis());
        logs.setOnClickListener(v->startActivity(new android.content.Intent(this,VitaLogsActivity.class)));
        back.setOnClickListener(v->finish()); setContentView(root);
    }

    private void startAnalysis() {
        if(running)return;
        File executable;
        try { executable=VitaGameInstaller.mainExecutable(this); }
        catch(Exception e){showFailure("Tidak bisa membuka executable",e.toString());return;}
        if(executable==null){showFailure("Executable tidak ditemukan","Impor VPK terlebih dahulu. Paket harus memiliki eboot.bin atau kandidat ELF.");return;}
        running=true; startButton.setEnabled(false); progress.setProgress(0);
        new Thread(()->perform(executable),"Vita-armrecomp").start();
    }

    private void perform(File input) {
        File output=null,log=null; String stage="Persiapan";
        try {
            File analysis=VitaGameInstaller.analysisDir(this); output=new File(analysis,"latest");
            if(output.exists())deleteTree(output);
            if(!output.mkdirs())throw new IOException("Tidak bisa membuat folder output recompilasi.");
            log=new File(analysis,"latest.log");
            try(Writer w=new OutputStreamWriter(new FileOutputStream(log,false),StandardCharsets.UTF_8)){
                w.write("Vita ARMv7 static recompilation\nInput: "+input.getAbsolutePath()+"\n");
                w.write("Device: "+android.os.Build.MANUFACTURER+" "+android.os.Build.MODEL+" / "+android.os.Build.VERSION.RELEASE+"\n");
            }
            update(3,"Memeriksa file",input.getName());
            stage="Identifikasi format";
            update(-2,stage,"armrecomp sedang membaca header dan struktur executable.");
            int rc=command(log,"info",input.getAbsolutePath());
            if(rc!=0)throw new RecompFailure(rc,tail(log));
            update(12,stage,"Format executable berhasil diidentifikasi.");
            String info=read(log); File elf=input;
            if(info.contains("PFS-encrypted"))throw new RecompFailure(1,"File terdeteksi sebagai PFS-encrypted. Recompiler tidak membuka atau melewati enkripsi ini.");
            if(info.contains("SELF (SCE")) {
                if(info.contains("ENCRYPTED"))throw new RecompFailure(1,"Executable berupa SELF dengan segmen terenkripsi. Aplikasi tidak melakukan dekripsi. Recompiler membutuhkan executable ELF yang dapat diakses secara sah.");
                stage="Ekstraksi SELF tanpa enkripsi"; elf=new File(output,"eboot.elf");
                update(-2,stage,"Mengekstrak segmen SELF yang tidak terenkripsi.");
                rc=command(log,"extract",input.getAbsolutePath(),elf.getAbsolutePath());
                if(rc!=0)throw new RecompFailure(rc,tail(log));
                update(24,stage,"ELF hasil ekstraksi siap dianalisis.");
            } else if(!info.contains("plain ELF32")&&!info.contains("velf")) {
                throw new RecompFailure(1,"Format executable tidak dikenali armrecomp. Lihat bagian info pada log.");
            }
            stage="Decode coverage"; update(-2,stage,"Mengukur decoder ARM dan Thumb-2 pada segmen executable.");
            rc=command(log,"cover",elf.getAbsolutePath()); if(rc!=0)throw new RecompFailure(rc,tail(log));
            update(40,stage,"Laporan coverage selesai ditulis.");
            stage="Analisis modul dan import"; update(-2,stage,"Membaca metadata modul dan firmware import.");
            rc=command(log,"funcs",elf.getAbsolutePath()); if(rc!=0)throw new RecompFailure(rc,tail(log));
            update(56,stage,"Metadata modul dan daftar import selesai.");
            stage="Function discovery"; update(-2,stage,"Menemukan fungsi dari entry point, export, call target, dan pointer.");
            rc=command(log,"discover",elf.getAbsolutePath()); if(rc!=0)throw new RecompFailure(rc,tail(log));
            update(72,stage,"Function discovery selesai.");
            stage="Emit source C"; update(-2,stage,"Menerjemahkan instruksi yang didukung; instruksi lain dicatat sebagai runtime trap.");
            File generated=new File(output,"recomp_funcs.c");
            rc=command(log,"emit",elf.getAbsolutePath(),generated.getAbsolutePath(),"0");
            if(rc!=0)throw new RecompFailure(rc,tail(log));
            if(!generated.isFile()||generated.length()==0)throw new RecompFailure(1,"armrecomp selesai tetapi source C kosong atau tidak terbentuk.");
            long bytes=generated.length();
            writeResult(analysis,"STATUS=SOURCE_GENERATED\nINPUT="+input.getName()+"\nELF="+elf.getName()+"\nGENERATED_C_BYTES="+bytes+"\n");
            VitaGameInstaller.log(this,"INFO","RECOMP_SOURCE_GENERATED input="+input.getName()+" bytes="+bytes);
            update(100,"Recompilasi statis selesai","Source C: "+bytes+" bytes\nImport stubs: "+new File(output,"recomp_funcs_imports").getAbsolutePath()+"\nOutput: "+output.getAbsolutePath()+"\nBelum dikompilasi atau dijalankan.");
        } catch(Exception e) {
            String failure=stage+": "+e.getMessage();
            try {if(log!=null)append(log,"\n[ANDROID] FAILED_STAGE="+stage+"\n[ANDROID] "+e+"\n");}catch(Exception ignored){}
            VitaGameInstaller.log(this,"ERROR","RECOMP_FAILED stage="+stage+" reason="+e);
            update(-1,"Recompilasi gagal pada: "+stage,failure+"\n\nLog: "+(log==null?"tidak tersedia":log.getAbsolutePath()));
        } finally {runOnUiThread(()->{running=false;startButton.setEnabled(libraryReady);});}
    }

    private int command(File log,String... args)throws Exception {
        int rc=runCommand(args,log.getAbsolutePath()); append(log,"\n[ANDROID] command_exit="+rc+"\n"); return rc;
    }
    private String read(File f)throws IOException {
        byte[] b=new byte[(int)Math.min(f.length(),2*1024*1024)];
        try(InputStream in=new FileInputStream(f)){int n=in.read(b);return n<=0?"":new String(b,0,n,StandardCharsets.UTF_8);}
    }
    private String tail(File f){
        try(RandomAccessFile in=new RandomAccessFile(f,"r")){
            long start=Math.max(0,in.length()-9000);in.seek(start);
            byte[] b=new byte[(int)(in.length()-start)];in.readFully(b);
            return new String(b,StandardCharsets.UTF_8);
        }catch(Exception e){return "Log tidak dapat dibaca: "+e;}
    }
    private void append(File f,String s)throws IOException{try(Writer w=new OutputStreamWriter(new FileOutputStream(f,true),StandardCharsets.UTF_8)){w.write(s);}}
    private void writeResult(File dir,String s)throws IOException{try(Writer w=new OutputStreamWriter(new FileOutputStream(new File(dir,"last-result.txt")),StandardCharsets.UTF_8)){w.write(s);}}
    private void deleteTree(File f)throws IOException{if(!f.exists())return;File[] a=f.listFiles();if(a!=null)for(File x:a)deleteTree(x);if(!f.delete())throw new IOException("Gagal menghapus output lama: "+f.getName());}
    private void update(int pct,String stage,String detail){runOnUiThread(()->{if(isFinishing()||isDestroyed())return;stageText.setText(stage);detailText.setText(detail);if(pct==-2){progress.setIndeterminate(true);}else{progress.setIndeterminate(false);if(pct>=0)progress.setProgress(pct);else stageText.setTextColor(0xFFFF6B6B);}});}
    private void showFailure(String title,String message){new P4gDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("OK",null).show();}
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private static final class RecompFailure extends Exception{RecompFailure(int rc,String detail){super("armrecomp exit code "+rc+"\n"+detail);}}
}
