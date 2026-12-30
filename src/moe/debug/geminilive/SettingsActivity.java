package moe.debug.geminilive;

import android.app.Activity;
import android.content.ComponentName;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.AdapterView;

/**
 * Settings UI. Values live in this app's SharedPreferences and are exposed to
 * the GSA hooks by SettingsProvider; changing a switch needs no root and takes
 * effect within about a second.
 */
public class SettingsActivity extends Activity {
    public static boolean isModuleLoaded() {
        return false;
    }
    private static final String LAUNCHER_ALIAS = "moe.debug.geminilive.Launcher";

    private SharedPreferences prefs;
    private Switch defaultLiveSwitch;
    private Switch autoAuthSwitch;
    private Switch autoExitSwitch;
    private Switch hideIconSwitch;
    private TextView status;
    private TextView moduleState;
    private boolean loading = true;
    private String[] labels;
    private static final String[] LANGUAGE_CODES = {"system", "en", "zh", "ja", "ko", "es", "fr", "de", "pt", "it", "ru"};
    private static final String[] LANGUAGE_NAMES = {"System default", "English", "中文", "日本語", "한국어", "Español", "Français", "Deutsch", "Português", "Italiano", "Русский"};

    private String selectedLanguage() {
        String selection = prefs.getString("ui_language", "system");
        return "system".equals(selection)
                ? getResources().getConfiguration().getLocales().get(0).getLanguage() : selection;
    }

    private String[] localizedLabels() {
        String lang = selectedLanguage();
        switch (lang) {
            case "zh": return new String[]{"設定約一秒內同步到 Google。", "預設進入 Live", "Hey Google 直接啟動 Live。", "鎖屏進入 Live", "允許鎖屏時啟動 Live。", "語音退出 Gemini", "說「退出 Gemini」會停止 Live 並退出。", "隱藏桌面圖示", "仍可透過 LSPosed 開啟設定。", "中文顯示轉換", "不轉換", "繁體中文", "簡體中文", "設定已儲存。", "請在 LSPosed 啟用模組及 Google 作用域。"};
            case "ja": return new String[]{"設定は約1秒で Google に反映されます。", "Live を既定にする", "Hey Google で Live を開始します。", "ロック画面で Live", "ロック中の Live 起動を許可します。", "音声で Gemini を終了", "「Gemini を終了」で Live とアプリを終了します。", "アイコンを隠す", "LSPosed から設定を開けます。", "中国語表示の変換", "変換しない", "繁体字", "簡体字", "保存しました。", "LSPosed でモジュールと Google のスコープを有効にしてください。"};
            case "ko": return new String[]{"설정은 약 1초 후 Google 앱에 반영됩니다.", "Live 기본 실행", "Hey Google로 Live를 시작합니다.", "잠금 화면 Live", "잠금 상태에서 Live 실행을 허용합니다.", "음성으로 Gemini 종료", "Gemini 종료 명령으로 Live와 앱을 닫습니다.", "앱 아이콘 숨기기", "LSPosed에서 설정을 열 수 있습니다.", "중국어 표시 변환", "변환 안 함", "번체 중국어", "간체 중국어", "설정이 저장되었습니다.", "LSPosed에서 모듈과 Google 범위를 활성화하세요."};
            case "es": return new String[]{"Los cambios se sincronizan con Google en un segundo.", "Abrir Live por defecto", "Hey Google inicia Live.", "Live con pantalla bloqueada", "Permite abrir Live con el dispositivo bloqueado.", "Salir de Gemini por voz", "La orden cierra Live y Gemini.", "Ocultar icono", "Los ajustes siguen disponibles en LSPosed.", "Conversión de chino en pantalla", "Sin conversión", "Chino tradicional", "Chino simplificado", "Ajustes guardados.", "Activa el módulo y el ámbito de Google en LSPosed."};
            case "fr": return new String[]{"Les réglages sont synchronisés avec Google en une seconde.", "Ouvrir Live par défaut", "Hey Google lance Live.", "Live sur écran verrouillé", "Autoriser Live lorsque l’écran est verrouillé.", "Quitter Gemini par la voix", "La commande ferme Live puis Gemini.", "Masquer l’icône", "Les réglages restent accessibles dans LSPosed.", "Conversion du chinois affiché", "Aucune conversion", "Chinois traditionnel", "Chinois simplifié", "Réglages enregistrés.", "Activez le module et la portée Google dans LSPosed."};
            case "de": return new String[]{"Einstellungen werden in etwa einer Sekunde synchronisiert.", "Live standardmäßig öffnen", "Hey Google startet Live.", "Live auf dem Sperrbildschirm", "Live bei gesperrtem Gerät erlauben.", "Gemini per Sprache beenden", "Der Befehl beendet Live und Gemini.", "Symbol ausblenden", "Einstellungen bleiben über LSPosed erreichbar.", "Chinesische Anzeige umwandeln", "Keine Umwandlung", "Traditionelles Chinesisch", "Vereinfachtes Chinesisch", "Einstellungen gespeichert.", "Modul und Google-Bereich in LSPosed aktivieren."};
            case "pt": return new String[]{"As definições são sincronizadas em cerca de um segundo.", "Abrir Live por padrão", "Hey Google inicia o Live.", "Live na tela bloqueada", "Permitir Live com o dispositivo bloqueado.", "Sair do Gemini por voz", "O comando encerra o Live e o Gemini.", "Ocultar ícone", "As definições continuam acessíveis no LSPosed.", "Conversão de chinês exibido", "Sem conversão", "Chinês tradicional", "Chinês simplificado", "Definições salvas.", "Ative o módulo e o escopo do Google no LSPosed."};
            case "it": return new String[]{"Le impostazioni si sincronizzano in circa un secondo.", "Apri Live per impostazione predefinita", "Hey Google avvia Live.", "Live nella schermata di blocco", "Consenti Live con il dispositivo bloccato.", "Esci da Gemini con la voce", "Il comando chiude Live e Gemini.", "Nascondi icona", "Le impostazioni restano disponibili in LSPosed.", "Conversione del cinese visualizzato", "Nessuna conversione", "Cinese tradizionale", "Cinese semplificato", "Impostazioni salvate.", "Attiva il modulo e l’ambito Google in LSPosed."};
            case "ru": return new String[]{"Настройки синхронизируются примерно за секунду.", "Открывать Live по умолчанию", "Hey Google запускает Live.", "Live на экране блокировки", "Разрешить Live при блокировке.", "Выход из Gemini голосом", "Команда завершает Live и закрывает Gemini.", "Скрыть значок", "Настройки доступны через LSPosed.", "Преобразование китайского текста", "Без преобразования", "Традиционный китайский", "Упрощённый китайский", "Настройки сохранены.", "Включите модуль и область Google в LSPosed."};
            default: return new String[]{"Settings sync to Google in about one second.", "Open Live by default", "Hey Google starts Live.", "Live on lock screen", "Allow Live while the device is locked.", "Exit Gemini by voice", "The command stops Live and closes Gemini.", "Hide launcher icon", "Settings remain available in LSPosed.", "Chinese display conversion", "Off", "Traditional Chinese", "Simplified Chinese", "Settings saved.", "Enable the module and Google scope in LSPosed."};
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(Config.PREFS, MODE_PRIVATE);
        labels = localizedLabels();
        setContentView(buildContent());
        loadSettings();
        applyStatusBar();
    }

    private View buildContent() {
        final int pad = dp(20);
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            root.setPadding(pad, pad + insets.getSystemWindowInsetTop(),
                    pad, pad + insets.getSystemWindowInsetBottom());
            return insets;
        });

        TextView title = text("Gemini Live Tweaks", 22, true);
        title.setPadding(dp(4), dp(12), dp(4), dp(8));
        root.addView(title);

        LinearLayout stateCard = card(root);
        moduleState = text(moduleStatusText(recentlyObserved()), 14, true);
        moduleState.setPadding(0, 0, 0, dp(4));
        stateCard.addView(moduleState);

        TextView subtitle = text(
                labels[0],
                14, false);
        subtitle.setTextColor(themeColor(android.R.attr.textColorSecondary));
        subtitle.setPadding(0, dp(6), 0, dp(12));
        stateCard.addView(subtitle);

        LinearLayout features = card(root);
        defaultLiveSwitch = addSwitch(features, labels[1], labels[2]);
        autoAuthSwitch = addSwitch(features, labels[3], labels[4]);
        autoExitSwitch = addSwitch(features, labels[5], labels[6]);
        hideIconSwitch = addSwitch(features, labels[7], labels[8]);

        LinearLayout displayCard = card(root);
        displayCard.addView(text(labels[9], 16, true));
        String mode = prefs.getString(Config.KEY_CHINESE_MODE, "off");
        String[] modes = {"off", "traditional", "simplified"};
        Spinner conversion = addDropdown(displayCard, new String[]{labels[10], labels[11], labels[12]},
                "traditional".equals(mode) ? 1 : "simplified".equals(mode) ? 2 : 0);
        conversion.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                String next = modes[position];
                if (!next.equals(prefs.getString(Config.KEY_CHINESE_MODE, "off")))
                    prefs.edit().putString(Config.KEY_CHINESE_MODE, next).apply();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        TextView languageTitle = text(languageTitle(), 16, true);
        languageTitle.setPadding(0, dp(16), 0, 0);
        displayCard.addView(languageTitle);
        String choice = prefs.getString("ui_language", "system");
        int languageIndex = 0;
        for (int i = 0; i < LANGUAGE_CODES.length; i++) if (LANGUAGE_CODES[i].equals(choice)) languageIndex = i;
        Spinner languages = addDropdown(displayCard, LANGUAGE_NAMES, languageIndex);
        languages.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                String next = LANGUAGE_CODES[position];
                if (!next.equals(prefs.getString("ui_language", "system"))) {
                    prefs.edit().putString("ui_language", next).apply();
                    recreate();
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });

        status = text("正在读取配置…", 13, false);
        status.setTextColor(themeColor(android.R.attr.textColorSecondary));
        status.setPadding(0, dp(16), 0, 0);
        root.addView(status);

        TextView note = text(labels[14],
                12, false);
        note.setTextColor(themeColor(android.R.attr.textColorSecondary));
        note.setPadding(0, dp(12), 0, 0);
        root.addView(note);

        return scroll;
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(isDarkMode() ? Color.rgb(48, 47, 54) : Color.rgb(245, 243, 250));
        bg.setCornerRadius(dp(20));
        card.setBackground(bg);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, dp(8), 0, dp(8));
        parent.addView(card, params);
        return card;
    }

    private Spinner addDropdown(LinearLayout parent, String[] choices, int selected) {
        Spinner spinner = new Spinner(this, Spinner.MODE_DROPDOWN);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, choices);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setSelection(selected);
        spinner.setContentDescription(choices[selected]);
        parent.addView(spinner, new LinearLayout.LayoutParams(-1, dp(52)));
        return spinner;
    }

    private String languageTitle() {
        switch (selectedLanguage()) {
            case "zh": return "介面語言";
            case "ja": return "表示言語";
            case "ko": return "표시 언어";
            case "es": return "Idioma de la interfaz";
            case "fr": return "Langue de l’interface";
            case "de": return "Anzeigesprache";
            case "pt": return "Idioma da interface";
            case "it": return "Lingua dell’interfaccia";
            case "ru": return "Язык интерфейса";
            default: return "Display language";
        }
    }

    private Switch addSwitch(LinearLayout parent, String title, String summary) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));

        LinearLayout textColumn = new LinearLayout(this);
        textColumn.setOrientation(LinearLayout.VERTICAL);
        textColumn.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView titleView = text(title, 16, true);
        TextView summaryView = text(summary, 13, false);
        summaryView.setTextColor(themeColor(android.R.attr.textColorSecondary));
        summaryView.setPadding(0, dp(2), dp(8), 0);
        textColumn.addView(titleView);
        textColumn.addView(summaryView);

        Switch toggle = new Switch(this);
        toggle.setChecked(true);
        toggle.setOnCheckedChangeListener((buttonView, isChecked) -> saveSettings());
        row.addView(textColumn);
        row.addView(toggle);
        parent.addView(row);

        View divider = new View(this);
        divider.setBackgroundColor(isDarkMode() ? 0x33FFFFFF : 0x1F000000);
        parent.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        return toggle;
    }

    private TextView text(String value, int sizeSp, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(themeColor(android.R.attr.textColorPrimary));
        if (bold) {
            view.setTypeface(null, Typeface.BOLD);
        }
        return view;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    private boolean isDarkMode() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    private boolean recentlyObserved() {
        long seen = prefs.getLong("google_hook_seen", 0L);
        long age = android.os.SystemClock.elapsedRealtime() - seen;
        return seen > 0 && age >= 0 && age < 120000L;
    }

    @Override protected void onResume() {
        super.onResume();
        if (moduleState != null) moduleState.setText(moduleStatusText(recentlyObserved()));
    }

    private String moduleStatusText(boolean observed) {
        switch (selectedLanguage()) {
            case "zh": return observed ? "模組狀態：最近已在 Google 載入" : "模組狀態：尚未確認；請開啟 Gemini 後再檢查";
            case "ja": return observed ? "状態：Google で最近読み込み済み" : "状態：未確認。Gemini を開いて再確認してください";
            case "ko": return observed ? "상태: Google에서 최근 로드됨" : "상태: 확인되지 않음. Gemini를 열고 다시 확인하세요";
            case "es": return observed ? "Estado: cargado recientemente en Google" : "Estado: sin confirmar; abre Gemini y vuelve a comprobar";
            case "fr": return observed ? "État : chargé récemment dans Google" : "État : non confirmé ; ouvrez Gemini puis vérifiez";
            case "de": return observed ? "Status: kürzlich in Google geladen" : "Status: unbestätigt; Gemini öffnen und erneut prüfen";
            case "pt": return observed ? "Estado: carregado recentemente no Google" : "Estado: não confirmado; abra o Gemini e verifique novamente";
            case "it": return observed ? "Stato: caricato di recente in Google" : "Stato: non confermato; apri Gemini e ricontrolla";
            case "ru": return observed ? "Состояние: недавно загружен в Google" : "Состояние: не подтверждено; откройте Gemini и проверьте снова";
            default: return observed ? "Status: recently loaded in Google" : "Status: not confirmed; open Gemini and check again";
        }
    }

    private int themeColor(int attr) {
        TypedValue value = new TypedValue();
        getTheme().resolveAttribute(attr, value, true);
        return value.resourceId != 0 ? getColor(value.resourceId) : value.data;
    }

    private void applyStatusBar() {
        int flags = isDarkMode() ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (!isDarkMode() && Build.VERSION.SDK_INT >= 26) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    private void loadSettings() {
        boolean defaultLive = prefs.getBoolean(
                Config.KEY_DEFAULT_LIVE, Config.DEFAULT_ENABLED);
        boolean autoAuth = prefs.getBoolean(
                Config.KEY_AUTO_AUTH, Config.DEFAULT_ENABLED);
        boolean autoExit = prefs.getBoolean(
                Config.KEY_AUTO_EXIT, Config.DEFAULT_ENABLED);
        boolean hideIcon = prefs.getBoolean(Config.KEY_HIDE_ICON, true);

        loading = true;
        defaultLiveSwitch.setChecked(defaultLive);
        autoAuthSwitch.setChecked(autoAuth);
        autoExitSwitch.setChecked(autoExit);
        hideIconSwitch.setChecked(hideIcon);
        loading = false;

        applyIconVisibility(hideIcon);
        updateStatus(hideIcon, false);
    }

    private void saveSettings() {
        if (loading) {
            return;
        }
        boolean hideIcon = hideIconSwitch.isChecked();
        prefs.edit()
                .putBoolean(Config.KEY_DEFAULT_LIVE, defaultLiveSwitch.isChecked())
                .putBoolean(Config.KEY_AUTO_AUTH, autoAuthSwitch.isChecked())
                .putBoolean(Config.KEY_AUTO_EXIT, autoExitSwitch.isChecked())
                .putBoolean(Config.KEY_HIDE_ICON, hideIcon)
                .apply();
        applyIconVisibility(hideIcon);
        updateStatus(hideIcon, true);
    }

    private void applyIconVisibility(boolean hide) {
        ComponentName alias = new ComponentName(getPackageName(), LAUNCHER_ALIAS);
        int state = hide
                ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                : PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        getPackageManager().setComponentEnabledSetting(
                alias, state, PackageManager.DONT_KILL_APP);
    }

    private void updateStatus(boolean hideIcon, boolean saved) {
        status.setText(saved ? labels[13] : "");
    }
}
