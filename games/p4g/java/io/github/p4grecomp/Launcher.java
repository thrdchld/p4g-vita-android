package io.github.p4grecomp;

import android.app.Activity;
import android.app.ProgressDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.system.Os;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileReader;
import java.io.FileOutputStream;
import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Routes to preparation or the main menu after checking the actual files. */
public class Launcher extends Activity {
    static final String DATA = "Persona 4 Golden";
    static final boolean DEFAULT_LANDSCAPE = true;

    static final class Option {
        final String key, pt, en;
        final String[] values, labelsPt, labelsEn;
        int pick;
        final int defaultPick;

        Option(String key, String pt, String en, String[] values, String[] labelsPt, String[] labelsEn, int pick) {
            this.key = key;
            this.pt = pt;
            this.en = en;
            this.values = values;
            this.labelsPt = labelsPt;
            this.labelsEn = labelsEn;
            this.pick = pick;
            this.defaultPick = pick;
        }

        void select(String value) {
            pick = defaultPick;
            for (int i = 0; i < values.length; i++) if (values[i].equals(value)) pick = i;
        }
    }

    final List<Option> options = new ArrayList<>();
    final Map<String, Boolean> drawerStates = new LinkedHashMap<>();
    final Map<String, String> config = new LinkedHashMap<>();
    TextView status;
    Button play;
    boolean preparingVita;
    static final int PICK_ZIP = 1, PICK_FOLDER = 2, PICK_GAME = 3, PICK_KEYS = 4, PREPARE = 6, PICK_CPK = 7,
            PICK_DRIVER = 8, PICK_UPDATE = 9;

    String t(String portuguese, String english) { return Lang.t(portuguese, english); }

    String label(Option o) { return t(o.labelsPt[o.pick], o.labelsEn[o.pick]); }

    static File dataDir() { return new File(Environment.getExternalStorageDirectory(), DATA); }

    static File installationDir(Context context) {
        File dir = context.getExternalFilesDir(null);
        if (dir == null) throw new IllegalStateException("App storage is unavailable. Try again after storage is mounted.");
        return dir;
    }

    static final class Api30Helper {
        static boolean isExternalStorageManager() {
            return Environment.isExternalStorageManager();
        }

        static int[] safeArea(WindowInsets insets) {
            android.graphics.Insets safe = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            return new int[] {safe.left, safe.top, safe.right, safe.bottom};
        }
    }

    boolean hasAccess() {
        // VPK import uses ACTION_OPEN_DOCUMENT and app-specific storage; broad file access is not required.
        return true;
    }

    // ---- source game file (needed only while installing the local game data) ----

    SharedPreferences prefs() { return getSharedPreferences("game", MODE_PRIVATE); }

    String gameUri() { return prefs().getString("uri", null); }

    String gameName() { return prefs().getString("name", ""); }

    String updateUri() { return prefs().getString("update_uri", null); }

    String updateName() { return prefs().getString("update_name", ""); }

    static File keysFile(Context c, String name) { return new File(new File(c.getFilesDir(), "keys"), name); }

    boolean hasKeys() { return keysFile(this, "prod.keys").length() > 0; }

    boolean gameReadable() {
        try (ParcelFileDescriptor f = getContentResolver().openFileDescriptor(Uri.parse(gameUri()), "r")) {
            return f != null;
        } catch (Exception e) {
            return false;
        }
    }

    boolean updateReadable() {
        if (updateUri() == null) return true;
        try (ParcelFileDescriptor f = getContentResolver().openFileDescriptor(Uri.parse(updateUri()), "r")) {
            return f != null;
        } catch (Exception e) {
            return false;
        }
    }

    boolean directMode() { return prefs().getBoolean("direct_mode", false); }

    void addStorageMode(LinearLayout layout) {
        String[] modes = {t("Instalar em Android/data", "Install in Android/data"),
                t("Rodar pelo NSP/XCI", "Run from NSP/XCI")};
        addRow(layout, t("Modo de preparação", "Setup mode"), modes[directMode() ? 1 : 0], v ->
                new P4gDialog.Builder(this).setTitle(t("Modo de preparação", "Setup mode"))
                        .setSingleChoiceItems(modes, directMode() ? 1 : 0, (dialog, index) -> {
                            dialog.dismiss();
                            boolean direct = index == 1;
                            if (direct == directMode()) return;
                            prefs().edit().putBoolean("direct_mode", direct).apply();
                            installedCheck = new InstalledGameFiles.RecentCheck();
                            refresh();
                        }).setNegativeButton(t("Cancelar", "Cancel"), null).show());
    }

    boolean launchedGame;
    volatile InstalledGameFiles.RecentCheck installedCheck = new InstalledGameFiles.RecentCheck();

    void recoverDirectUpdate() {
        new P4gDialog.Builder(this)
                .setTitle(t("Atualização não encontrada", "Update not found"))
                .setMessage(t("Selecione novamente o NSP da atualização ou prepare apenas o jogo base.",
                        "Select the update NSP again or prepare just the base game."))
                .setPositiveButton(t("Selecionar novamente", "Select again"), (d, w) -> pick(PICK_UPDATE, "*/*", false))
                .setNeutralButton(t("Usar só o jogo base", "Use base game only"), (d, w) -> {
                    prefs().edit().remove("update_uri").remove("update_name").remove("direct_ready").apply();
                    if (hasAccess() && hasKeys() && gameUri() != null && gameReadable()) prepare();
                    else refresh();
                })
                .setNegativeButton(t("Cancelar", "Cancel"), null).show();
    }

    boolean installedReady() throws IOException {
        File installed = installationDir(this);
        InstalledGameFiles.migrate(dataDir(), installed);
        return installedCheck.ready(installed);
    }

    String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last == null ? "" : last.substring(last.lastIndexOf('/') + 1);
    }

    void pick(int request, String type, boolean multiple) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(type);
        if (multiple) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, request);
    }

    void onGamePicked(Uri uri) {
        String name = displayName(uri);
        if (name == null || !name.toLowerCase(Locale.ROOT).endsWith(".vpk")) {
            tell("Format tidak didukung", "Pilih satu file game Vita berformat .vpk. ELF dan format lain tidak perlu dipilih manual.");
            return;
        }
        try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (Exception ignored) { }
        prefs().edit().putString("uri", uri.toString()).putString("name", name).apply();
    }

    void onUpdatePicked(Uri uri) {
        String name = displayName(uri);
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".nsp")) {
            tell(t("Arquivo inválido", "Not an update file"),
                    t("Escolha a atualização do P4G em formato .nsp.",
                            "Choose the P4G update in .nsp format."));
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        prefs().edit().putString("update_uri", uri.toString()).putString("update_name", name).remove("direct_ready").apply();
    }

    // prod.keys (and title.keys, when the dump needs it): copied into the app's own storage, never shared or logged.
    void onKeysPicked(Intent data) {
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null)
            for (int k = 0; k < clip.getItemCount(); k++) uris.add(clip.getItemAt(k).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        boolean prod = false;
        for (Uri uri : uris) {
            String name = displayName(uri).toLowerCase(Locale.ROOT);
            String target = name.contains("title") ? "title.keys" : "prod.keys";
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                byte[] buf = new byte[1 << 20];
                int n = 0, r;
                while (in != null && n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
                String text = new String(buf, 0, n, "UTF-8");
                if (target.equals("prod.keys") && !text.contains("header_key") && !text.contains("master_key_00")) continue;
                File f = keysFile(this, target);
                f.getParentFile().mkdirs();
                try (OutputStream out = new FileOutputStream(f)) {
                    out.write(buf, 0, n);
                }
                prod |= target.equals("prod.keys");
            } catch (Exception ignored) {
            }
        }
        if (!prod && !hasKeys())
            tell(t("Chaves inválidas", "Not a keys file"),
                    t("Esse arquivo não contém as chaves (header_key). Escolha o prod.keys do seu console.",
                            "That file has no keys (header_key). Choose your console's prod.keys."));
    }

    void prepare() {
        Intent i = new Intent(this, ImportActivity.class);
        i.putExtra(ImportActivity.EXTRA_URI, gameUri());
        i.putExtra(ImportActivity.EXTRA_NAME, gameName());
        i.putExtra(ImportActivity.EXTRA_UPDATE_URI, updateUri());
        i.putExtra(ImportActivity.EXTRA_UPDATE_NAME, updateName());
        i.putExtra("direct_mode", directMode());
        startActivityForResult(i, PREPARE);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) {
            Bundle drawers = state.getBundle("drawers");
            if (drawers != null)
                for (String key : drawers.keySet()) drawerStates.put(key, drawers.getBoolean(key));
        }
        Lang.load(this);
        applyLauncherOrientation();
        P4gTheme.apply(this);
        if (launcherLandscape()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        // Vita menu: no Switch/NX settings are exposed.\n        build(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Intent intent = getIntent();
        if (intent.hasExtra("game_error") || (launchedGame && !intent.getBooleanExtra("returned_to_menu", false)))
            installedCheck = new InstalledGameFiles.RecentCheck();
        launchedGame = false;
        intent.removeExtra("returned_to_menu");
        refresh();
        showGameError(intent);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    void showGameError(Intent intent) {
        String error = intent.getStringExtra("game_error");
        if (error != null) {
            intent.removeExtra("game_error");
            tell(t("Não foi possível abrir o jogo", "Could not open the game"), error);
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        Bundle drawers = new Bundle();
        for (Map.Entry<String, Boolean> entry : drawerStates.entrySet())
            drawers.putBoolean(entry.getKey(), entry.getValue());
        state.putBundle("drawers", drawers);
    }

    boolean readyForPlay;
    boolean launcherLandscape() {
        return getSharedPreferences("launcher", MODE_PRIVATE)
                .getBoolean("landscape", DEFAULT_LANDSCAPE);
    }

    void applyLauncherOrientation() {
        boolean landscape = launcherLandscape();
        setRequestedOrientation(landscape ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
    }
    int refreshGeneration;

    @Override protected void onDestroy() {
        if (modManager != null) modManager.dismiss();
        if (driverSelector != null) driverSelector.dismiss();
        super.onDestroy();
    }

    private LinearLayout settingsGroup(LinearLayout root, String key, String title, String subtitle, boolean open) {
        if (drawerStates.containsKey(key)) open = drawerStates.get(key);
        drawerStates.put(key, open);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable background = new android.graphics.drawable.GradientDrawable();
        background.setColor(P4gTheme.PANEL);
        background.setCornerRadius(dp(3));
        card.setBackground(background);
        LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(-1, -2);
        spacing.bottomMargin = dp(8);
        root.addView(card, spacing);
        Button header = new Button(this);
        P4gTheme.button(header, false);
        compactButton(header);
        header.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        header.setTextSize(18);
        P4gTheme.menuHeader(header, key, open);
        card.addView(header, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(10), dp(4), dp(10), dp(8));
        TextView hint = new TextView(this);
        hint.setText(subtitle);
        hint.setTextColor(P4gTheme.MUTED);
        hint.setTextSize(12);
        hint.setPadding(0, 0, 0, dp(4));
        hint.setVisibility(subtitle.isEmpty() ? View.GONE : View.VISIBLE);
        body.addView(hint);
        card.addView(body, new LinearLayout.LayoutParams(-1, -2));
        // Preserve expansion across refreshes and Activity recreation during this visit.
        body.setVisibility(open ? View.VISIBLE : View.GONE);
        header.setText((open ? "−  " : "+  ") + title);
        header.setContentDescription(title + (open ? ", collapse" : ", expand"));
        header.setOnClickListener(v -> {
            boolean expanded = body.getVisibility() != View.VISIBLE;
            drawerStates.put(key, expanded);
            body.setVisibility(expanded ? View.VISIBLE : View.GONE);
            P4gTheme.menuHeader(header, key, expanded);
            header.setText((expanded ? "−  " : "+  ") + title);
            header.setContentDescription(title + (expanded ? ", collapse" : ", expand"));
        });
        return body;
    }

    private void addLauncherSettings(LinearLayout parent) {
        LinearLayout launcherSettings = settingsGroup(parent, "launcher", t("Configurações do launcher", "Launcher settings"),
                t("Idioma e orientação", "Language and orientation"), false);
        addRow(launcherSettings, t("Idioma do launcher", "Launcher language"),
                Lang.currentName(), v -> showLanguagePicker());

        addRow(launcherSettings, t("Orientação do launcher", "Launcher orientation"),
                getSharedPreferences("launcher", MODE_PRIVATE).getBoolean("landscape", DEFAULT_LANDSCAPE)
                        ? t("Horizontal", "Landscape") : t("Vertical", "Portrait"), v -> {
                    SharedPreferences settings = getSharedPreferences("launcher", MODE_PRIVATE);
                    settings.edit().putBoolean("landscape",
                            !settings.getBoolean("landscape", DEFAULT_LANDSCAPE)).apply();
                    applyLauncherOrientation();
                });
        addRow(launcherSettings, t("Redefinir configurações", "Reset settings"),
                t("Redefinir", "Reset"), v -> new P4gDialog.Builder(this)
                        .setMessage(t("Redefinir o idioma e a orientação do launcher?",
                                "Reset the launcher language and orientation?"))
                        .setNegativeButton(t("Cancelar", "Cancel"), null)
                        .setPositiveButton(t("Redefinir", "Reset"), (dialog, which) -> {
                            getSharedPreferences("launcher", MODE_PRIVATE).edit().remove("language").remove("landscape").apply();
                            Lang.load(this);
                            applyLauncherOrientation();
                            build(readyForPlay);
                            refresh();
                        }).show());
    }

    void build(boolean ready) {
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(P4gTheme.BACKGROUND);root.setPadding(dp(20),dp(16),dp(20),dp(16));
        TextView title=new TextView(this);title.setText("PERSONA 4 GOLDEN");P4gTheme.headline(title);title.setTextSize(29);root.addView(title);
        TextView version=new TextView(this);version.setText("VITA ARMv7 RECOMPILATION · EXPERIMENTAL");version.setTextColor(P4gTheme.MUTED);version.setTextSize(11);version.setPadding(0,dp(4),0,dp(12));root.addView(version);
        status=new TextView(this);status.setTextColor(P4gTheme.MUTED);status.setTextSize(13);
        status.setText(VitaGameInstaller.installed(this)?"Paket game sudah diimpor.":"Belum ada game Vita yang dipilih.");root.addView(status);

        P4gTheme.section(root,t("Pacote do jogo","Game package"));
        addRow(root,"File game (.vpk)",gameUri()==null?t("Não selecionado","Not selected"):gameName(),v->pick(PICK_GAME,"*/*",false));
        Button importButton=new Button(this);P4gTheme.button(importButton,true);importButton.setAllCaps(false);
        importButton.setText(t("Importar VPK","Import VPK"));importButton.setEnabled(gameUri()!=null&&gameReadable());
        LinearLayout.LayoutParams ip=new LinearLayout.LayoutParams(-1,dp(50));ip.topMargin=dp(8);root.addView(importButton,ip);
        importButton.setOnClickListener(v->{if(gameUri()==null||!gameReadable()){pick(PICK_GAME,"*/*",false);return;}prepare();});

        P4gTheme.section(root,t("Jogo instalado","Installed game"));
        TextView inventory=new TextView(this);inventory.setText(VitaGameInstaller.installedSummary(this));
        inventory.setTextColor(P4gTheme.TEXT);inventory.setTextSize(13);inventory.setPadding(dp(10),dp(10),dp(10),dp(10));
        inventory.setBackgroundColor(P4gTheme.PANEL);root.addView(inventory,new LinearLayout.LayoutParams(-1,-2));
        boolean hasExecutable=false, vitaRuntimeReady=false;
        try{
            hasExecutable=VitaGameInstaller.mainExecutable(this)!=null;
            File analysisLatest=new File(VitaGameInstaller.analysisDir(this),"latest");
            File analyzedElf=new File(analysisLatest,"eboot.elf");
            File analyzedBin=new File(analysisLatest,"eboot.bin");
            File generatedSource=new File(analysisLatest,"recomp_funcs.c");
            File moduleConfig=new File(analysisLatest,"vita_module_config.h");
            File importStubs=new File(analysisLatest,"recomp_funcs_imports");
            File nativeHost=new File(getApplicationInfo().nativeLibraryDir,"libp4g.so");
            vitaRuntimeReady=VitaGameInstaller.installed(this)
                    &&(analyzedElf.isFile()||analyzedBin.isFile())
                    &&generatedSource.isFile()&&moduleConfig.isFile()
                    &&importStubs.isDirectory()&&nativeHost.isFile();
        }catch(Exception ignored){}
        Button recomp=new Button(this);P4gTheme.button(recomp,true);recomp.setAllCaps(false);
        recomp.setText(t("Analizar y recompilar","Analyze & recompile"));recomp.setEnabled(hasExecutable);
        LinearLayout.LayoutParams rp=new LinearLayout.LayoutParams(-1,dp(52));rp.topMargin=dp(14);root.addView(recomp,rp);
        recomp.setOnClickListener(v->startActivity(new Intent(this,VitaRecompActivity.class)));
        Button playVita=new Button(this);P4gTheme.button(playVita,vitaRuntimeReady);playVita.setAllCaps(false);
        playVita.setText(t("Iniciar Persona 4 Golden","Play Persona 4 Golden"));playVita.setEnabled(vitaRuntimeReady);
        LinearLayout.LayoutParams vp=new LinearLayout.LayoutParams(-1,dp(50));vp.topMargin=dp(6);root.addView(playVita,vp);
        playVita.setOnClickListener(v->prepareVitaAndLaunch());
        Button logs=new Button(this);P4gTheme.button(logs,false);logs.setAllCaps(false);logs.setText(t("Registros de diagnóstico","Diagnostic logs"));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,dp(46));lp.topMargin=dp(6);root.addView(logs,lp);
        logs.setOnClickListener(v->startActivity(new Intent(this,VitaLogsActivity.class)));
        TextView limitation=new TextView(this);
        limitation.setText(vitaRuntimeReady
            ? t("Runtime ARM64 terpasang. Boot awal masih eksperimental; periksa log untuk instruksi atau fungsi Vita yang belum didukung.",
                 "ARM64 runtime is installed. Initial boot is experimental; check logs for unsupported Vita instructions or functions.")
            : t("Analisis menghasilkan source C. Tombol Play aktif setelah runtime hasil kompilasi dipasang bersama ELF hasil analisis.",
                 "Analysis generates C source. Play becomes available after a compiled runtime is installed with the analyzed ELF."));
        limitation.setTextColor(P4gTheme.YELLOW);limitation.setTextSize(12);limitation.setPadding(0,dp(14),0,dp(10));root.addView(limitation);
        addLauncherSettings(root);
        ScrollView scroll=new ScrollView(this);scroll.setBackgroundColor(P4gTheme.BACKGROUND);scroll.setFillViewport(true);scroll.addView(root);
        setContentView(scroll);applySafeAreaInsets(scroll);
    }

    boolean installingShaders;

    private void prepareVitaAndLaunch() {
        if (preparingVita || isFinishing() || isDestroyed()) return;
        preparingVita = true;
        ProgressDialog progress = ProgressDialog.show(this, "",
                t("Menyiapkan source dan compiler Vita...", "Preparing Vita sources and compiler..."),
                true, false);
        Thread worker = new Thread(() -> {
            Exception failure = null;
            try {
                File latest = new File(VitaGameInstaller.analysisDir(this), "latest");
                VitaRecompSourceSplitter.ensureSplit(latest, 1000);
                VitaTccAssets.install(this);
            } catch (Exception error) {
                failure = error;
            }
            final Exception result = failure;
            runOnUiThread(() -> {
                if (progress.isShowing()) progress.dismiss();
                preparingVita = false;
                if (isFinishing() || isDestroyed()) return;
                if (result != null) {
                    tell(t("Persiapan runtime gagal", "Vita runtime preparation failed"),
                            String.valueOf(result.getMessage()));
                    return;
                }
                startActivity(new Intent(this, GameActivity.class));
            });
        }, "p4g-vita-preparation");
        worker.start();
    }

    static String optionGroup(String key) {
        if (key.equals("NX_TRACE_PERF")) return "logs";
        if (key.equals("NX_SHOW_FPS") || key.startsWith("NX_OVERLAY_")) return "overlay";
        if (key.equals("NX_GAMEPAD_LAYOUT") || key.startsWith("NX_TOUCH_") || key.equals("NX_STICK_SENSITIVITY") || key.equals("NX_CAMERA_SENSITIVITY")) return "controls";
        return "quick";
    }

    static boolean isOverlayToggle(String key) {
        return key.equals("NX_SHOW_FPS") || key.equals("NX_OVERLAY_CPU") ||
                key.equals("NX_OVERLAY_GPU") || key.equals("NX_OVERLAY_RAM");
    }

    static String[] presetValues(String preset) {
        if ("performance".equals(preset)) return new String[] {"480p", "30", "1"};
        if ("quality".equals(preset)) return new String[] {"1080p", "30", "16"};
        return new String[] {"720p", "30", "4"};
    }

    private void applyPreset(String preset) {
        String[] keys = {"RESOLUTION", "NX_FPS_CAP", "NX_MAX_ANISO"};
        String[] values = presetValues(preset);
        for (Option option : options)
            for (int i = 0; i < keys.length; i++)
                if (keys[i].equals(option.key)) option.select(values[i]);
        if (save()) {
            updateButtons(getWindow().getDecorView());
            Toast.makeText(this, t("Predefinição aplicada", "Preset applied"), Toast.LENGTH_SHORT).show();
        }
    }

    private void addResetRow(LinearLayout parent, String group) {
        addRow(parent, t("Redefinir configurações", "Reset settings"), t("Redefinir", "Reset"),
                v -> new P4gDialog.Builder(this)
                        .setMessage(t("Redefinir as configurações desta seção para o padrão?",
                                "Reset this section's settings to defaults?"))
                        .setNegativeButton(t("Cancelar", "Cancel"), null)
                        .setPositiveButton(t("Redefinir", "Reset"), (dialog, which) -> {
                            for (Option o : options) if (optionGroup(o.key).equals(group)) o.pick = o.defaultPick;
                            save();
                            updateButtons(getWindow().getDecorView());
                        }).show());
    }

    private void showLanguagePicker() {
        new P4gDialog.Builder(this)
                .setTitle(t("Idioma do launcher", "Launcher language"))
                .setSingleChoiceItems(Lang.names(), Lang.currentIndex(), (dialog, which) -> {
                    Lang.select(this, which);
                    dialog.dismiss();
                    build(readyForPlay);
                    refresh();
                })
                .setNegativeButton(t("Cancelar", "Cancel"), null)
                .show();
    }

    private void showProfile(int slot) {
        SharedPreferences profile = getSharedPreferences("profile_" + slot, MODE_PRIVATE);
        String title = t("Perfil ", "Profile ") + slot;
        new P4gDialog.Builder(this).setTitle(title)
                .setItems(new String[] {t("Carregar", "Load"), t("Salvar configuração atual", "Save current settings")}, (dialog, action) -> {
                    if (action == 0) {
                        if (!profile.getBoolean("saved", false)) {
                            tell(title, t("Este perfil ainda está vazio.", "This profile is empty."));
                            return;
                        }
                        for (Option o : options) {
                            String value = profile.getString(o.key, o.values[o.defaultPick]);
                            o.select(value);
                        }
                        save();
                        updateButtons(getWindow().getDecorView());
                    } else {
                        new P4gDialog.Builder(this).setTitle(title)
                                .setMessage(t("Salvar as opções atuais neste perfil? Substitui o perfil anterior.",
                                        "Save current options here? This replaces the previous profile."))
                                .setNegativeButton(t("Cancelar", "Cancel"), null)
                                .setPositiveButton(t("Salvar", "Save"), (confirm, which) -> {
                                    SharedPreferences.Editor edit = profile.edit().clear().putBoolean("saved", true);
                                    for (Option o : options) edit.putString(o.key, o.values[o.pick]);
                                    if (!edit.commit()) tell(title, t("Não foi possível salvar.", "Could not save."));
                                    else Toast.makeText(this, t("Perfil salvo", "Profile saved"), Toast.LENGTH_SHORT).show();
                                }).show();
                    }
                }).show();
    }

    void installShadersAndPlay() {
        if (!hasAccess()) { askAccess(); return; }
        // Cache readiness was checked off the UI thread by refresh(). Missing stages
        // are compiled by the renderer on first use, never installed from APK assets.
        launchAfterShaderInstall();
    }

    void launchAfterShaderInstall() {
        if (importingSaves || importingCpk || importingDriver || (modManager != null && modManager.busy())
                || (driverSelector != null && driverSelector.busy())) return;
        if (!readyForPlay) { refresh(); return; }
        try { SaveFiles.recover(); }
        catch (IOException e) { tell(t("Falha ao recuperar os saves", "Save recovery failed"), String.valueOf(e.getMessage())); return; }
        if (!save()) return;
        Intent i = new Intent(this, GameActivity.class);
        i.putExtra(ImportActivity.EXTRA_NAME, gameName());
        if (directMode()) {
            i.putExtra(ImportActivity.EXTRA_URI, gameUri());
            i.putExtra(ImportActivity.EXTRA_UPDATE_URI, updateUri());
            i.putExtra(ImportActivity.EXTRA_UPDATE_NAME, updateName());
        }
        launchedGame = true;
        startActivity(i);
    }

    void refresh() {
        if (installingShaders || importingSaves || isFinishing() || isDestroyed()) return;
        readyForPlay=false;
        build(false);
    }

    void updateButtons(View v) {
        if (v instanceof CheckBox && v.getTag() instanceof Option) {
            Option o = (Option) v.getTag();
            ((CheckBox) v).setChecked("1".equals(o.values[o.pick]));
        } else if (v instanceof Button && v.getTag() instanceof Option) {
            Option o = (Option) v.getTag();
            ((Button) v).setText(label((Option) v.getTag()));
        } else if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int k = 0; k < g.getChildCount(); k++) updateButtons(g.getChildAt(k));
        }
    }

    void tell(String title, String message) {
        new P4gDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("OK", null).show();
    }

    void openExternal(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            tell(t("Não foi possível abrir o link", "Could not open link"), url);
        }
    }

    void askImport() {
        new P4gDialog.Builder(this)
                .setTitle(t("Importar saves", "Import saves"))
                .setMessage(t("Escolha um arquivo ZIP ou uma pasta com saves do Persona 4 Golden. "
                                + "Seus saves atuais serão copiados antes da importação.",
                        "Pick a ZIP file or a folder with Persona 4 Golden saves (for example, a ZIP exported earlier). Your current saves "
                                + "are copied aside first."))
                .setPositiveButton(t("Arquivo ZIP", "ZIP file"), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.setType("*/*");
                        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"application/zip",
                                "application/x-zip-compressed", "application/octet-stream"});
                        startActivityForResult(i, PICK_ZIP);
                    }
                })
                .setNeutralButton(t("Pasta", "Folder"), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER);
                    }
                })
                .setNegativeButton(t("Cancelar", "Cancel"), null)
                .show();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PREPARE) {
            refresh();
            return;
        }
        if (request == PICK_DRIVER) {
            if (result == RESULT_OK && data != null && data.getData() != null) importDriver(data.getData());
            else showDrivers();
            return;
        }
        if (result != RESULT_OK || data == null) return;
        if (request == PICK_KEYS) {
            onKeysPicked(data);
            refresh();
            return;
        }
        if (data.getData() == null) return;
        if (request == PICK_GAME) {
            onGamePicked(data.getData());
            refresh();
            return;
        }
        if (request == PICK_UPDATE) {
            onUpdatePicked(data.getData());
            refresh();
            return;
        }
        if (request == PICK_CPK) {
            importCpk(data.getData());
            return;
        }
        if (request == PICK_ZIP || request == PICK_FOLDER) importSaves(request, data.getData());
    }

    boolean importingSaves;
    void importSaves(int request, Uri uri) {
        if (importingSaves) return;
        importingSaves = true;
        play.setEnabled(false);
        status.setText("Importing saves...");
        new Thread(() -> {
            SaveFiles.Result imported = null;
            String failure = null;
            try {
                imported = request == PICK_ZIP ? SaveFiles.importZip(getContentResolver(), uri)
                    : SaveFiles.importTree(getContentResolver(), uri);
            } catch (Exception e) { failure = String.valueOf(e.getMessage()); }
            final SaveFiles.Result result = imported;
            final String error = failure;
            runOnUiThread(() -> {
                importingSaves = false;
                if (isFinishing() || isDestroyed()) return;
                refresh();
                if (error != null) tell("Import failed", error);
                else if (result == null) tell("No saves found",
                    "Choose the folder or ZIP containing the P4G data0001.bin and data0001.binslot files. Include system.bin and system.binslot if they are in your backup.");
                else tell("Saves imported", result.files + " files imported. Select Load Game in P4G." +
                    (result.backup == null ? "" : "\n\nPrevious saves backed up to: user/" + result.backup));
            });
        }, "P4G-save-import").start();
    }

    private boolean importingDriver;
    private DriverSelector driverSelector;

    private void addDriverRow(LinearLayout root) {
        addRow(root, t("Driver gráfico", "GPU driver"), t("Selecionar", "Select"), v -> showDrivers());
    }

    private void showDrivers() {
        if (importingDriver) return;
        if (driverSelector == null) driverSelector = new DriverSelector(this);
        driverSelector.show();
    }

    private void importDriver(Uri uri) {
        if (importingDriver) return;
        importingDriver = true;
        String name = displayName(uri);
        Context app = getApplicationContext();
        Toast.makeText(this, t("Importando driver…", "Importing driver…"), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                CustomDrivers.install(app, uri, name);
                runOnUiThread(() -> finishDriverImport(null));
            } catch (Exception e) {
                String message = e.getMessage() == null ? e.toString() : e.getMessage();
                runOnUiThread(() -> finishDriverImport(message));
            }
        }, "P4G-driver-import").start();
    }

    private void finishDriverImport(String error) {
        importingDriver = false;
        if (isFinishing() || isDestroyed()) return;
        if (error != null) {
            new P4gDialog.Builder(this).setTitle("Driver import failed").setMessage(error)
                    .setPositiveButton("Back", (d, w) -> showDrivers()).show();
        } else {
            Toast.makeText(this, "Driver imported and selected.", Toast.LENGTH_SHORT).show();
            showDrivers();
        }
    }

    private boolean exportingLogs;

    private void addLogsRow(LinearLayout root) {
        addRow(root, "Logs", t("Exportar", "Export"), v -> exportLogs());
    }

    private void exportLogs() {
        if (exportingLogs) return;
        exportingLogs = true;
        Context app = getApplicationContext();
        Toast.makeText(this, t("Exportando logs…", "Exporting logs…"), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            DiagnosticLogs.Exported exported = null;
            String error = null;
            try {
                exported = DiagnosticLogs.export(app);
            } catch (Exception e) {
                error = String.valueOf(e.getMessage());
            }
            final DiagnosticLogs.Exported file = exported;
            final String failure = error;
            runOnUiThread(() -> {
                exportingLogs = false;
                if (isFinishing() || isDestroyed()) return;
                if (failure != null) tell(t("Não foi possível exportar os logs", "Could not export logs"), failure);
                else new P4gDialog.Builder(this)
                        .setTitle(t("Logs exportados", "Logs exported"))
                        .setMessage(Lang.f("Salvos em Downloads/%s.", "Saved to Downloads/%s.", file.name))
                        .setPositiveButton(t("Compartilhar", "Share"), (dialog, which) -> shareLogs(file))
                        .setNegativeButton(t("Fechar", "Close"), null)
                        .show();
            });
        }, "P4G-log-export").start();
    }

    private void shareLogs(DiagnosticLogs.Exported file) {
        Intent share = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, file.uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        share.setClipData(ClipData.newRawUri(file.name, file.uri));
        startActivity(Intent.createChooser(share, t("Compartilhar logs", "Share logs")));
    }

    void exportSaves() {
        try {
            java.io.File out = SaveFiles.export();
            // Listed at once by the file pickers and the Files app (written straight to disk, it would wait for a scan).
            if (out != null) android.media.MediaScannerConnection.scanFile(this, new String[] {out.getPath()}, null, null);
            if (out == null) tell(t("Nenhum save", "No saves"), t("Ainda não há saves.", "There are no saves yet."));
            else tell(t("Saves exportados", "Saves exported"),
                    Lang.f("Salvos em Downloads/%s. Use o botão Importar para restaurá-los.",
                            "Saved to Download/%s. The Import button takes it back as is.", out.getName()));
        } catch (Exception e) {
            tell(t("Não foi possível exportar", "Export failed"), String.valueOf(e.getMessage()));
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == 100) refresh();
    }

    void askAccess() {
        if (Build.VERSION.SDK_INT < 30) {
            requestPermissions(new String[] {android.Manifest.permission.READ_EXTERNAL_STORAGE,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 100);
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
        }
    }

    // config.txt: KEY=value lines, in order.
    static Map<String, String> readConfig(File f) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!f.canRead()) return out;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            for (String line; (line = r.readLine()) != null; ) {
                line = line.trim();
                int eq = line.indexOf('=');
                if (eq > 0) out.put(line.substring(0, eq), line.substring(eq + 1));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static boolean writeConfig(File f, Map<String, String> config) {
        File temp = null;
        try {
            temp = File.createTempFile("config-", ".tmp", f.getAbsoluteFile().getParentFile());
            try (FileOutputStream stream = new FileOutputStream(temp);
                 BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8))) {
                for (Map.Entry<String, String> e : config.entrySet()) {
                    writer.write(e.getKey() + "=" + e.getValue());
                    writer.write('\n');
                }
                writer.flush();
                stream.getFD().sync();
            }
            Files.move(temp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (temp != null) temp.delete();
        }
    }

    void load() {
        config.clear();
        config.putAll(readConfig(new File(dataDir(), "config.txt")));
    }

    static void putResolution(Map<String, String> target, String resolution) {
        target.put("RESOLUTION", resolution);
        if ("360p".equals(resolution) || "480p".equals(resolution)) {
            String dimensions = "360p".equals(resolution) ? "640x360" : "854x480";
            target.put("NX_HANDHELD", "1");
            target.put("resolution", dimensions);
            target.put("NX_RENDER_RES", dimensions);
            target.put("NX_RES", resolution);
        } else if ("1080p".equals(resolution)) {
            target.put("NX_HANDHELD", "0");
            target.put("resolution", "1920x1080");
            target.put("NX_RENDER_RES", "1920x1080");
            target.put("NX_RES", "1080p");
        } else {
            target.put("NX_HANDHELD", "1");
            target.put("resolution", "1280x720");
            target.put("NX_RENDER_RES", "1280x720");
            target.put("NX_RES", "720p");
        }
    }

    static void removeRetiredSettings(Map<String, String> settings) {
        for (String key : new String[] {"RENDER_SCALE", "NX_ANISO_MAX", "NX_OVERLAY_FRAME_TIME", "language",
                "GRAPHICS", "NX_FSR", "NX_HUD_1080", "NX_SHADOWS", "NX_MALI_LOW_SHADOWS", "NX_DISABLE_BLOOM",
                "NX_VIBRATION", "NX_TOUCH_HIDE", "NX_PIPE_PREWARM", "NX_PIPE_PREWARM_LOAD", "NX_AFFINITY",
                "NX_P4G_MOTION_BLUR", "NX_LOD_BIAS"}) settings.remove(key);
    }

    boolean save() {
        if (!hasAccess()) { askAccess(); return false; }
        dataDir().mkdirs();
        if (!dataDir().isDirectory()) {
            tell(t("Erro", "Error"), t("Não foi possível abrir a pasta de configurações.", "Could not open the settings folder."));
            return false;
        }
        load();
        for (Option o : options) config.put(o.key, o.values[o.pick]);
        putResolution(config, config.get("RESOLUTION"));
        removeRetiredSettings(config);
        if (writeConfig(new File(dataDir(), "config.txt"), config)) return true;
        tell(t("Erro ao salvar", "Could not save"), t("Verifique o espaço livre e a permissão de armazenamento.",
                "Check free space and storage permission."));
        load();
        for (Option o : options) o.select(config.get(o.key));
        updateButtons(getWindow().getDecorView());
        return false;
    }

    int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private boolean importingCpk;
    private ModManager modManager;

    private void addModsRow(LinearLayout root) {
        addRow(root, t("Mods e traduções", "Mods and translations"), t("Gerenciar", "Manage"), v -> {
            if (!hasAccess()) { askAccess(); return; }
            if (importingCpk) return;
            if (modManager == null) modManager = new ModManager(this);
            modManager.show();
        });
    }

    void importCpk(Uri uri) {
        if (importingCpk) return;
        String name = displayName(uri);
        if (name == null || name.length() <= 4 || !name.toLowerCase(Locale.ROOT).endsWith(".cpk")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            tell(t("Erro ao importar CPK", "Could not import CPK"),
                    t("Selecione um arquivo .cpk com o nome original.",
                            "Select a .cpk file with its original filename."));
            return;
        }
        installCpk(uri, name);
    }

    private void installCpk(Uri uri, String target) {
        if (importingCpk) return;
        importingCpk = true;
        Toast.makeText(this, t("Importando CPK…", "Importing CPK…"), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String error = null;
            String installed = null;
            try {
                installed = copyCpk(uri, target);
            } catch (Exception e) {
                error = String.valueOf(e.getMessage());
            }
            final String failure = error;
            final String installedPath = installed;
            runOnUiThread(() -> {
                importingCpk = false;
                if (isFinishing() || isDestroyed()) return;
                if (failure == null) {
                    tell(t("CPK instalado", "CPK installed"), installedPath
                            + (installedPath.startsWith("mods/_translation/")
                                ? "\nEnable translation in Mods and translations to apply it."
                                : t("\nSerá aplicado quando o jogo for aberto novamente.", "\nApplied the next time you open the game.")));
                } else {
                    tell(t("Erro ao importar CPK", "Could not import CPK"), failure);
                }
            });
        }, "P4G-cpk-import").start();
    }

    private String copyCpk(Uri uri, String target) throws IOException {
        synchronized (ModFiles.class) {
            // Preserve the original RomFS filename, including language archives such as data_e.cpk.
            File romfs = ModFiles.translationRomfs(dataDir());
            if (!romfs.isDirectory() && !romfs.mkdirs()) throw new IOException("Could not create the mod folder.");
            File staged = File.createTempFile(".import-", ".tmp", romfs);
            try {
                InputStream stream = getContentResolver().openInputStream(uri);
                if (stream == null) throw new IOException("Could not open the selected file.");
                try (DataInputStream in = new DataInputStream(stream);
                     FileOutputStream out = new FileOutputStream(staged)) {
                    int magic = in.readInt();
                    if (magic != 0x43504B20) throw new IOException("The selected file is not a CRI CPK archive.");
                    out.write(new byte[] {'C', 'P', 'K', ' '});
                    SaveFiles.copy(in, out);
                    out.getFD().sync();
                }
                Files.move(staged.toPath(), new File(romfs, target).toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return dataDir().toPath().relativize(new File(romfs, target).toPath()).toString().replace(File.separatorChar, '/');
            } finally {
                if (staged.exists() && !staged.delete()) Log.w("P4G-Launch", "Could not remove staged CPK");
            }
        }
    }

    void addRow(LinearLayout root, String label, String button, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(2), 0, dp(2));
        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(Color.WHITE);
        name.setTextSize(16);
        row.addView(name, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        Button b = new Button(this);
        P4gTheme.button(b, false);
        compactButton(b);
        b.setAllCaps(false);
        b.setMinWidth(dp(110));
        b.setMaxWidth(dp(160));
        b.setText(button);
        b.setOnClickListener(click);
        row.addView(b);
        root.addView(row);
    }

    private void compactButton(Button button) {
        button.setTextSize(13);
        button.setMinHeight(dp(42));
        button.setMinimumHeight(dp(42));
        button.setPadding(dp(12), dp(6), dp(12), dp(6));
    }

    private void applySafeAreaInsets(View view) {
        if (launcherLandscape()) return;
        view.setOnApplyWindowInsetsListener((target, insets) -> {
            int[] safe;
            if (Build.VERSION.SDK_INT >= 30) {
                safe = Api30Helper.safeArea(insets);
            } else {
                safe = new int[] {
                        insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom()
                };
            }
            target.setPadding(safe[0], safe[1], safe[2], safe[3]);
            return insets;
        });
        view.requestApplyInsets();
    }
}
