package io.github.p4grecomp;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;

public class VitaRecompActivity extends Activity {
    private TextView stageText,detailText;
    private ProgressBar progress;
    private Button startButton,resolveButton,exportButton;
    private boolean running,libraryReady,exporting;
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
        TextView warning=new TextView(this); warning.setText("Analisis menghasilkan source C. Saat Play dipilih, TinyCC akan mengompilasi source ke memori ARM64 dan runtime akan mencoba menjalankan module_start. Dukungan modul dinamis, sebagian HLE, dan grafis masih dalam pengembangan."); warning.setTextColor(P4gTheme.YELLOW); warning.setTextSize(13); root.addView(warning);
        startButton=new Button(this); P4gTheme.button(startButton,true); startButton.setAllCaps(false); startButton.setText("Mulai analisis & recompilasi"); startButton.setEnabled(libraryReady);
        LinearLayout.LayoutParams bp=new LinearLayout.LayoutParams(-1,dp(50)); bp.topMargin=dp(22); root.addView(startButton,bp);
        resolveButton=new Button(this); P4gTheme.button(resolveButton,false); resolveButton.setAllCaps(false);
        resolveButton.setText("Pulihkan nama import tanpa analisis ulang");
        resolveButton.setEnabled(libraryReady&&hasExistingAnalysis());
        LinearLayout.LayoutParams rbp=new LinearLayout.LayoutParams(-1,dp(48)); rbp.topMargin=dp(6); root.addView(resolveButton,rbp);
        exportButton=new Button(this); P4gTheme.button(exportButton,false); exportButton.setAllCaps(false);
        exportButton.setText("Kirim paket source hasil recompilasi");
        exportButton.setEnabled(hasExistingAnalysis());
        root.addView(exportButton,new LinearLayout.LayoutParams(-1,dp(48)));
        Button logs=new Button(this); P4gTheme.button(logs,false); logs.setAllCaps(false); logs.setText("Buka log diagnostik"); root.addView(logs,new LinearLayout.LayoutParams(-1,dp(46)));
        Button back=new Button(this); P4gTheme.button(back,false); back.setAllCaps(false); back.setText("Kembali"); root.addView(back,new LinearLayout.LayoutParams(-1,dp(46)));
        startButton.setOnClickListener(v->startAnalysis());
        resolveButton.setOnClickListener(v->resolveExistingImports());
        exportButton.setOnClickListener(v->shareAnalysisBundle());
        logs.setOnClickListener(v->startActivity(new android.content.Intent(this,VitaLogsActivity.class)));
        back.setOnClickListener(v->finish()); setContentView(root);
    }

    private void startAnalysis() {
        if(running)return;
        File executable;
        try { executable=VitaGameInstaller.mainExecutable(this); }
        catch(Exception e){showFailure("Tidak bisa membuka executable",e.toString());return;}
        if(executable==null){showFailure("Executable tidak ditemukan","Impor VPK terlebih dahulu. Paket harus memiliki eboot.bin atau kandidat ELF.");return;}
        running=true; startButton.setEnabled(false); resolveButton.setEnabled(false); progress.setProgress(0);
        new Thread(()->perform(executable),"Vita-armrecomp").start();
    }

    private void perform(File input) {
        File output=null,log=null; String stage="Persiapan";
        try {
            File analysis=VitaGameInstaller.analysisDir(this);
            output=new File(analysis,"latest");
            if(output.exists())deleteTree(output);
            if(!output.mkdirs())throw new IOException("Tidak bisa membuat folder output recompilasi.");
            log=new File(analysis,"latest.log");
            try(Writer w=new OutputStreamWriter(new FileOutputStream(log,false),StandardCharsets.UTF_8)){
                w.write("Vita ARMv7 batch static recompilation\nInput: "+input.getAbsolutePath()+"\n");
                w.write("Device: "+android.os.Build.MANUFACTURER+" "+android.os.Build.MODEL+" / "+android.os.Build.VERSION.RELEASE+"\n");
                w.write("Mode: main executable first, then all inventoried .suprx/.elf modules\n");
            }
            update(2,"Menyiapkan analisis modul","Executable utama dianalisis lebih dahulu, kemudian seluruh modul ELF dan .suprx yang terdeteksi.");
            stage="Analisis batch seluruh modul";
            VitaGameInstaller.Result inventory=VitaGameInstaller.readInstalled(this);
            File nidDb = VitaNidDatabase.ensure(this);
            if (nidDb == null) {
                VitaGameInstaller.log(this,"WARN","Vita NID database unavailable; imports will retain numeric NIDs.");
            } else {
                VitaGameInstaller.log(this,"INFO","Vita NID database ready: "+nidDb.getAbsolutePath());
            }
            VitaBatchAnalyzer.Result result=VitaBatchAnalyzer.run(
                VitaGameInstaller.gameDir(this),output,log,inventory,input,nidDb,
                (moduleLog,args)->command(moduleLog,args),
                (pct,name,detail)->update(pct,name,detail)
            );
            String summary=result.summary()+"\n\nManifest: "+new File(output,"modules.tsv").getAbsolutePath()+
                "\nOutput: "+output.getAbsolutePath()+
                "\nCatatan: source akan dikompilasi on-device saat Play; hasil analisis ini belum berarti game sudah playable.";
            writeResult(analysis,"STATUS=BATCH_SOURCE_GENERATED\n"+summary+"\n");
            VitaGameInstaller.log(this,"INFO","RECOMP_BATCH_OK modules="+result.total+
                " analyzed="+result.analyzed+" skipped="+result.skipped+" failed="+result.failed+
                " generatedBytes="+result.generatedBytes);
            update(100,"Analisis seluruh modul selesai",summary);
        } catch(Exception e) {
            String failure=stage+": "+e.getMessage();
            try {if(log!=null)append(log,"\n[ANDROID] FAILED_STAGE="+stage+"\n[ANDROID] "+e+"\n");}catch(Exception ignored){}
            VitaGameInstaller.log(this,"ERROR","RECOMP_FAILED stage="+stage+" reason="+e);
            update(-1,"Recompilasi gagal",failure+"\n\nLog: "+(log==null?"tidak tersedia":log.getAbsolutePath()));
        } finally {runOnUiThread(()->{running=false;startButton.setEnabled(libraryReady);resolveButton.setEnabled(libraryReady&&hasExistingAnalysis());if(exportButton!=null)exportButton.setEnabled(hasExistingAnalysis());});}
    }

    /**
     * Creates one private, shareable ZIP from the already-generated recomp output.
     * No VPK re-import, analysis, discovery, or emit step is run here.
     */
    private void shareAnalysisBundle() {
        if (running || exporting) return;
        exporting=true;
        exportButton.setEnabled(false);
        detailText.setText("Mengemas source C, import stubs, manifest, dan konfigurasi modul yang sudah ada…");
        new Thread(() -> {
            DiagnosticLogs.Exported bundle=null;
            String failure=null;
            try { bundle=DiagnosticLogs.exportAnalysis(getApplicationContext()); }
            catch (Exception e) { failure=String.valueOf(e.getMessage()); }
            final DiagnosticLogs.Exported result=bundle;
            final String error=failure;
            runOnUiThread(() -> {
                exporting=false;
                exportButton.setEnabled(hasExistingAnalysis());
                if (isFinishing() || isDestroyed()) return;
                if (error!=null) {
                    showFailure("Paket source gagal dibuat",error);
                    return;
                }
                Intent send=new Intent(Intent.ACTION_SEND);
                send.setType("application/zip");
                send.putExtra(Intent.EXTRA_STREAM,result.uri);
                send.putExtra(Intent.EXTRA_SUBJECT,"P4G Vita recompilation source bundle");
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                send.setClipData(android.content.ClipData.newRawUri(result.name,result.uri));
                startActivity(Intent.createChooser(send,"Kirim paket source P4G"));
                detailText.setText("Paket siap dibagikan: "+result.name+
                    "\\nBerisi source C, import stubs, konfigurasi module_start, manifest, dan imports.tsv. ELF/VPK asli tidak disertakan.");
            });
        },"P4G-source-export").start();
    }

    private boolean hasExistingAnalysis() {
        try { return new File(VitaGameInstaller.analysisDir(this),"latest/modules.tsv").isFile(); }
        catch (Exception ignored) { return false; }
    }

    private void resolveExistingImports() {
        if (running) return;
        if (!hasExistingAnalysis()) {
            showFailure("Analisis belum tersedia","Jalankan analisis sekali terlebih dahulu. Resolusi ini hanya memperbaiki nama import dari source yang sudah ada.");
            return;
        }
        File output;
        try { output = new File(VitaGameInstaller.analysisDir(this),"latest"); }
        catch (Exception e) { showFailure("Folder analisis tidak tersedia",e.toString()); return; }
        running=true; startButton.setEnabled(false); resolveButton.setEnabled(false); progress.setProgress(0);
        new Thread(()->performImportResolution(output),"Vita-import-resolution").start();
    }

    private void performImportResolution(File output) {
        try {
            File nidDb=VitaNidDatabase.ensure(this);
            if(nidDb==null)throw new IOException("Database NID Vita tidak tersedia di APK ini.");
            VitaImportResolver.Result result=VitaImportResolver.resolve(
                VitaGameInstaller.gameDir(this),output,nidDb,
                (moduleLog,args)->command(moduleLog,args),
                (pct,detail)->update(pct,"Memulihkan nama import",detail)
            );
            File latest=new File(output,"latest.log");
            append(latest,"\n[IMPORT_RESOLUTION] "+result.summary()+"\n");
            writeResult(output,"STATUS=NID_NAMES_RESOLVED\n"+result.summary()+"\n");
            VitaGameInstaller.log(this,"INFO","NID_RESOLUTION_OK modules="+result.modules+
                " failed="+result.failed+" named="+result.resolvedSymbols+
                " numeric="+result.remainingSymbols);
            update(100,"Resolusi nama import selesai",result.summary()+
                "\n\nDiscovery dan emit tidak dijalankan ulang. Source C siap diekspor untuk build privat.");
        } catch(Exception e) {
            VitaGameInstaller.log(this,"ERROR","NID_RESOLUTION_FAILED "+e);
            update(-1,"Resolusi nama import gagal",e.toString());
        } finally {
            runOnUiThread(()->{running=false;startButton.setEnabled(libraryReady);resolveButton.setEnabled(libraryReady&&hasExistingAnalysis());});
        }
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
