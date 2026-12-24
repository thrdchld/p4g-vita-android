package io.github.p4grecomp;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;

public class VitaLogsActivity extends Activity {
    private TextView output;
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state); Lang.load(this); P4gTheme.apply(this);
        LinearLayout root=new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16),dp(16),dp(16),dp(16)); root.setBackgroundColor(P4gTheme.BACKGROUND);
        TextView title=new TextView(this); title.setText("LOG DIAGNOSTIK VITA"); P4gTheme.headline(title); title.setTextSize(22); root.addView(title);
        LinearLayout actions=new LinearLayout(this); actions.setGravity(Gravity.CENTER_VERTICAL);
        Button refresh=button("Refresh",false),export=button("Ekspor log",true),clear=button("Hapus log",false);
        actions.addView(refresh,new LinearLayout.LayoutParams(0,dp(44),1));
        actions.addView(export,new LinearLayout.LayoutParams(0,dp(44),1));
        actions.addView(clear,new LinearLayout.LayoutParams(0,dp(44),1)); root.addView(actions);
        Button exportSources=button("Ekspor source C dan import stubs",false);
        LinearLayout.LayoutParams sourceParams=new LinearLayout.LayoutParams(-1,dp(42)); sourceParams.topMargin=dp(6); root.addView(exportSources,sourceParams);
        ScrollView scroll=new ScrollView(this); output=new TextView(this); output.setTextColor(P4gTheme.TEXT); output.setTextSize(11);
        output.setTypeface(android.graphics.Typeface.MONOSPACE); output.setPadding(dp(8),dp(8),dp(8),dp(8)); scroll.addView(output);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        Button back=button("Kembali",false); root.addView(back,new LinearLayout.LayoutParams(-1,dp(44)));
        refresh.setOnClickListener(v->loadLogs()); export.setOnClickListener(v->exportLogs()); clear.setOnClickListener(v->confirmClear());
        exportSources.setOnClickListener(v->exportSources());
        back.setOnClickListener(v->finish()); setContentView(root); loadLogs();
    }
    private Button button(String text,boolean primary){Button b=new Button(this);P4gTheme.button(b,primary);b.setAllCaps(false);b.setText(text);return b;}
    private void loadLogs(){
        StringBuilder b=new StringBuilder();
        try{b.append(read(VitaGameInstaller.logFile(this),"LOG APLIKASI"));}catch(Exception e){b.append("Log aplikasi belum tersedia: ").append(e).append("\n");}
        try{b.append(read(VitaGameInstaller.latestLog(this),"LOG RECOMPILASI TERAKHIR"));}catch(Exception e){b.append("Log recompilasi belum tersedia: ").append(e).append("\n");}
        if(b.length()==0)b.append("Belum ada log. Jalankan impor atau analisis terlebih dahulu.");
        output.setText(b.toString());
    }
    private String read(File f,String heading)throws IOException{
        if(!f.isFile())return "\n--- "+heading+" ---\nBelum tersedia.\n";
        try(RandomAccessFile in=new RandomAccessFile(f,"r")){
            long start=Math.max(0,in.length()-512L*1024);in.seek(start);
            if(start>0)while(in.getFilePointer()<in.length()&&in.read()!='\n'){}
            byte[] data=new byte[(int)(in.length()-in.getFilePointer())];in.readFully(data);
            return "\n--- "+heading+" ---\n"+(start>0?"[Menampilkan 512 KiB terakhir]\n":"")+new String(data,StandardCharsets.UTF_8)+"\n";
        }
    }
    private void exportLogs(){
        try{
            DiagnosticLogs.Exported e=DiagnosticLogs.export(this);
            Intent share=new Intent(Intent.ACTION_SEND);share.setType("text/plain");share.putExtra(Intent.EXTRA_STREAM,e.uri);
            share.putExtra(Intent.EXTRA_SUBJECT,"P4G Vita diagnostics");share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(share,"Bagikan log diagnostik"));
            Toast.makeText(this,"Log disimpan di Downloads/"+e.name,Toast.LENGTH_LONG).show();
        }catch(Exception e){new P4gDialog.Builder(this).setTitle("Ekspor log gagal").setMessage(String.valueOf(e.getMessage())).setPositiveButton("OK",null).show();}
    }
    private void exportSources(){
        try{
            DiagnosticLogs.Exported e=DiagnosticLogs.exportAnalysis(this);
            Intent share=new Intent(Intent.ACTION_SEND);share.setType("application/zip");share.putExtra(Intent.EXTRA_STREAM,e.uri);
            share.putExtra(Intent.EXTRA_SUBJECT,"P4G Vita generated recompilation sources");share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(share,"Bagikan source hasil recompilasi"));
            Toast.makeText(this,"Source disimpan di Downloads/"+e.name,Toast.LENGTH_LONG).show();
        }catch(Exception e){new P4gDialog.Builder(this).setTitle("Ekspor source gagal").setMessage(String.valueOf(e.getMessage())).setPositiveButton("OK",null).show();}
    }
    private void confirmClear(){
        new P4gDialog.Builder(this).setTitle("Hapus log diagnostik?")
            .setMessage("Menghapus log impor dan recompilasi. File game serta source C tidak dihapus.")
            .setNegativeButton("Batal",null).setPositiveButton("Hapus",(d,w)->{
                try{VitaGameInstaller.logFile(this).delete();VitaGameInstaller.latestLog(this).delete();loadLogs();}
                catch(Exception e){Toast.makeText(this,String.valueOf(e),Toast.LENGTH_LONG).show();}
            }).show();
    }
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
}
