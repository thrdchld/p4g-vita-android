package io.github.p4grecomp;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.widget.*;
import java.io.File;

/** Imports exactly one user-facing format: a Vita VPK archive. */
public class ImportActivity extends Activity {
    static final String EXTRA_URI="uri", EXTRA_NAME="name", EXTRA_UPDATE_URI="update_uri", EXTRA_UPDATE_NAME="update_name";
    private final Handler ui=new Handler(Looper.getMainLooper());
    private TextView status;
    private volatile boolean finished;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state); Lang.load(this); P4gTheme.apply(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN|WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(28),dp(28),dp(28),dp(28));root.setBackgroundColor(P4gTheme.BACKGROUND);
        TextView title=new TextView(this);title.setText("Vita VPK · Import & Analysis");P4gTheme.headline(title);title.setTextSize(24);root.addView(title);
        ProgressBar progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);progress.setIndeterminate(true);
        root.addView(progress,new LinearLayout.LayoutParams(-1,dp(20)));
        status=new TextView(this);status.setTextColor(android.graphics.Color.WHITE);status.setTextSize(15);
        status.setPadding(0,dp(18),0,dp(12));status.setText("Memvalidasi dan mengekstrak VPK…");root.addView(status);
        setContentView(root);
        String value=getIntent().getStringExtra(EXTRA_URI);
        if(value==null||value.isEmpty()){fail("File VPK tidak dipilih.");return;}
        Uri uri=Uri.parse(value);
        new Thread(()->{
            String result=null,error=null;
            try {
                VitaGameInstaller.Result r=VitaGameInstaller.importVpk(getContentResolver(),uri,this);
                result=r.summary();
            } catch(Exception e){error=e.getMessage()==null?e.toString():e.getMessage();}
            final String summary=result, failure=error;
            ui.post(()->{
                if(isFinishing()||isDestroyed())return;
                if(failure!=null){fail(failure);return;}
                status.setText(summary+"\n\nVPK berhasil diekstrak dan inventaris dibuat. Ini belum membuktikan modul dapat direkompilasi atau dijalankan.");
                new P4gDialog.Builder(this).setTitle("Analisis VPK selesai").setMessage(status.getText().toString())
                    .setPositiveButton("Kembali", (d,w)->{setResult(RESULT_OK);finish();}).setOnCancelListener(d->{setResult(RESULT_OK);finish();}).show();
            });
        },"Vita-VPK-import").start();
    }
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private void fail(String msg){
        if(finished)return;finished=true;
        new P4gDialog.Builder(this).setTitle("VPK gagal diproses").setMessage(msg)
            .setPositiveButton("OK",(d,w)->{setResult(RESULT_CANCELED);finish();})
            .setOnCancelListener(d->{setResult(RESULT_CANCELED);finish();}).show();
    }
}
