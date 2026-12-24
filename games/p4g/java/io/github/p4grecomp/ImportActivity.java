package io.github.p4grecomp;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Dedicated VPK extraction screen with real byte-based progress. */
public class ImportActivity extends Activity {
    static final String EXTRA_URI="uri", EXTRA_NAME="name", EXTRA_UPDATE_URI="update_uri", EXTRA_UPDATE_NAME="update_name";
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final AtomicBoolean cancelled=new AtomicBoolean(false);
    private ProgressBar progress;
    private TextView stageText,detailText,percentText;
    private Button cancelButton;
    private volatile boolean finished;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);Lang.load(this);P4gTheme.apply(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24),dp(24),dp(24),dp(24));root.setBackgroundColor(P4gTheme.BACKGROUND);
        TextView title=new TextView(this);title.setText("IMPOR GAME VITA");P4gTheme.headline(title);title.setTextSize(25);root.addView(title);
        TextView file=new TextView(this);file.setText(getIntent().getStringExtra(EXTRA_NAME));file.setTextColor(P4gTheme.MUTED);file.setTextSize(13);file.setPadding(0,dp(6),0,dp(20));root.addView(file);
        stageText=new TextView(this);stageText.setText("Menyiapkan…");stageText.setTextColor(P4gTheme.TEXT);stageText.setTextSize(18);root.addView(stageText);
        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);progress.setMax(100);progress.setProgress(0);
        LinearLayout.LayoutParams pp=new LinearLayout.LayoutParams(-1,dp(12));pp.topMargin=dp(12);pp.bottomMargin=dp(8);root.addView(progress,pp);
        percentText=new TextView(this);percentText.setText("0%");percentText.setTextColor(P4gTheme.YELLOW);percentText.setTextSize(20);percentText.setGravity(Gravity.END);root.addView(percentText);
        detailText=new TextView(this);detailText.setTextColor(P4gTheme.MUTED);detailText.setTextSize(14);detailText.setPadding(0,dp(14),0,dp(20));root.addView(detailText);
        TextView note=new TextView(this);note.setText("Jangan tutup aplikasi selama proses berlangsung. VPK akan diperiksa sebelum hasil ekstraksi menggantikan instalasi sebelumnya.");note.setTextColor(P4gTheme.MUTED);note.setTextSize(13);root.addView(note);
        cancelButton=new Button(this);P4gTheme.button(cancelButton,false);cancelButton.setText("Batalkan");cancelButton.setAllCaps(false);
        LinearLayout.LayoutParams bp=new LinearLayout.LayoutParams(-1,dp(48));bp.topMargin=dp(24);root.addView(cancelButton,bp);
        cancelButton.setOnClickListener(v->cancelImport());
        setContentView(root);
        String value=getIntent().getStringExtra(EXTRA_URI);
        if(value==null||value.isEmpty()){finishFailure("File VPK tidak dipilih.");return;}
        startImport(Uri.parse(value));
    }

    private void startImport(Uri uri) {
        new Thread(()->{
            VitaGameInstaller.Result result=null;String error=null;
            try {
                result=VitaGameInstaller.importVpk(getContentResolver(),uri,this,(stage,pct,current,total,detail)->ui.post(()->{
                    if(isFinishing()||isDestroyed())return;
                    stageText.setText(stage);
                    if(pct<0){progress.setIndeterminate(true);percentText.setText("…");}
                    else{progress.setIndeterminate(false);progress.setProgress(pct);percentText.setText(pct+"%");}
                    detailText.setText(detail+"\n"+bytes(current)+(total>0?" / "+bytes(total):""));
                }),cancelled);
            } catch(Exception e) {error=e.getClass().getSimpleName()+": "+String.valueOf(e.getMessage());}
            final VitaGameInstaller.Result done=result;final String failure=error;
            ui.post(()->{
                if(isFinishing()||isDestroyed())return;
                finished=true;cancelButton.setEnabled(false);
                if(failure!=null){VitaGameInstaller.log(this,"ERROR","ImportActivity: "+failure);finishFailure(failure);return;}
                stageText.setText("Impor selesai");progress.setIndeterminate(false);progress.setProgress(100);percentText.setText("100%");
                detailText.setText(done.summary()+"\n\nVPK sudah diekstrak. Tahap berikutnya adalah analisis dan recompilasi executable.");
                cancelButton.setText("Kembali");cancelButton.setEnabled(true);cancelButton.setOnClickListener(v->{setResult(RESULT_OK);finish();});
            });
        },"Vita-VPK-import").start();
    }

    private String bytes(long n){if(n<1048576)return String.format(java.util.Locale.US,"%.1f KiB",n/1024.0);if(n<1073741824)return String.format(java.util.Locale.US,"%.1f MiB",n/1048576.0);return String.format(java.util.Locale.US,"%.2f GiB",n/1073741824.0);}
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private void cancelImport(){if(finished){setResult(RESULT_OK);finish();return;}cancelled.set(true);cancelButton.setEnabled(false);stageText.setText("Membatalkan…");detailText.setText("Membersihkan file sementara. Instalasi sebelumnya tetap dipertahankan.");}
    private void finishFailure(String msg){
        finished=true;stageText.setText("Impor gagal");percentText.setText("GAGAL");detailText.setText(msg);
        cancelButton.setText("Kembali");cancelButton.setEnabled(true);cancelButton.setOnClickListener(v->{setResult(RESULT_CANCELED);finish();});
    }
    @Override public void onBackPressed(){cancelImport();}
}
