package tv.simple.recorder;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Point;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.text.method.DigitsKeyListener;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * Настройки: язык, тема, место сохранения, частота кадров, разрешение, битрейт, область записи
 * и плавающий значок.
 */
public class SettingsActivity extends BaseActivity {
    private static final int REQ_PICK_FOLDER = 2001;
    private static final int REQ_OVERLAY = 2002;

    /** Готовые разрешения {длинная сторона, короткая сторона}. */
    private static final int[][] RES_PRESETS = {
            {3840, 2160}, {2560, 1440}, {1920, 1080}, {1280, 720}, {854, 480}};
    /** Готовые битрейты, Мбит/с. */
    private static final int[] BITRATE_PRESETS_MBPS = {2, 4, 8, 12, 16, 25, 40, 60};

    private LinearLayout rows;
    private View rowOverlay;
    private View rowLanguage;
    private View rowTheme;
    private View rowLocation;
    private View rowFps;
    private View rowResolution;
    private View rowBitrate;
    private View rowAudio;
    private View rowHide;
    private View rowAppSecure;
    private View rowArea;
    private View rowZone;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        rows = findViewById(R.id.rows);

        rowLanguage = addRow(R.string.set_language, v -> chooseLanguage());
        rowTheme = addRow(R.string.set_theme, v -> chooseTheme());
        rowLocation = addRow(R.string.set_location, v -> chooseLocation());
        rowFps = addRow(R.string.set_fps, v -> chooseFps());
        rowResolution = addRow(R.string.set_resolution, v -> chooseResolution());
        rowBitrate = addRow(R.string.set_bitrate, v -> chooseBitrate());
        rowAudio = addRow(R.string.set_audio, v -> chooseAudio());
        rowArea = addRow(R.string.set_area, v -> chooseArea());
        rowZone = addRow(R.string.set_zone_adjust, v -> openZonePicker());
        rowOverlay = addRow(R.string.set_overlay, v -> chooseOverlay());
        rowHide = addRow(R.string.set_hide, v -> chooseHide());
        rowAppSecure = addRow(R.string.set_app_secure, v -> chooseAppSecure());

        rowLanguage.requestFocus();
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private View addRow(int titleRes, View.OnClickListener listener) {
        View row = LayoutInflater.from(this).inflate(R.layout.item_setting, rows, false);
        ((TextView) row.findViewById(R.id.row_title)).setText(titleRes);
        row.setOnClickListener(listener);
        attachFocusScale(row, 1.02f);
        rows.addView(row);
        return row;
    }

    private void setValue(View row, String value) {
        ((TextView) row.findViewById(R.id.row_value)).setText(value);
    }

    private void refresh() {
        setValue(rowLanguage, Prefs.LANG_RU.equals(Prefs.getLanguage(this)) ? "Русский" : "English");
        setValue(rowTheme, getString(Prefs.isDark(this) ? R.string.theme_dark : R.string.theme_light));
        setValue(rowLocation, locationLabel());
        setValue(rowFps, getString(R.string.fps_value, Prefs.getFps(this)));
        setValue(rowResolution, resolutionLabel());
        setValue(rowBitrate, bitrateLabel());
        setValue(rowAudio, audioLabel(Prefs.getAudioMode(this)));
        setValue(rowOverlay, overlayLabel());
        setValue(rowHide, hideLabel());
        setValue(rowAppSecure, getString(Prefs.isAppSecure(this) ? R.string.prot_on : R.string.prot_off));

        boolean zoneMode = Prefs.isZoneMode(this);
        setValue(rowArea, getString(zoneMode ? R.string.area_zone : R.string.area_full));
        rowZone.setVisibility(zoneMode ? View.VISIBLE : View.GONE);
        if (zoneMode) {
            RectF zone = Prefs.getZone(this);
            Point screen = realSize();
            setValue(rowZone, getString(R.string.zone_summary,
                    Math.round(zone.width() * screen.x), Math.round(zone.height() * screen.y)));
        }
    }

    @SuppressWarnings("deprecation")
    private Point realSize() {
        Point size = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        return size;
    }

    private String locationLabel() {
        String location = Prefs.getLocation(this);
        if (Prefs.LOC_CUSTOM.equals(location)) {
            String label = Prefs.getTreeLabel(this);
            return label.isEmpty() ? getString(R.string.loc_pick) : label;
        }
        if (Prefs.LOC_DOWNLOAD.equals(location)) {
            return getString(R.string.loc_download);
        }
        return location;
    }

    // ------------------------------------------------------------------ выбор

    private void choose(int titleRes, String[] items, int checked, IntConsumer onPick) {
        showChoice(titleRes, items, checked, onPick);
    }

    private void chooseLanguage() {
        int checked = Prefs.LANG_RU.equals(Prefs.getLanguage(this)) ? 0 : 1;
        choose(R.string.set_language, new String[]{"Русский", "English"}, checked, which -> {
            Prefs.setLanguage(this, which == 0 ? Prefs.LANG_RU : Prefs.LANG_EN);
            applyConfigChanges();
            refresh();
        });
    }

    private void chooseTheme() {
        int checked = Prefs.isDark(this) ? 0 : 1;
        String[] items = {getString(R.string.theme_dark), getString(R.string.theme_light)};
        choose(R.string.set_theme, items, checked, which -> {
            Prefs.setTheme(this, which == 0 ? Prefs.THEME_DARK : Prefs.THEME_LIGHT);
            applyConfigChanges();
            refresh();
        });
    }

    private void chooseLocation() {
        String current = Prefs.getLocation(this);
        int checked;
        switch (current) {
            case Prefs.LOC_DOWNLOAD:
                checked = 0;
                break;
            case Prefs.LOC_MOVIES:
                checked = 1;
                break;
            case Prefs.LOC_DCIM:
                checked = 2;
                break;
            default:
                checked = 3;
                break;
        }
        String customLabel = Prefs.LOC_CUSTOM.equals(current) && !Prefs.getTreeLabel(this).isEmpty()
                ? Prefs.getTreeLabel(this)
                : getString(R.string.loc_pick);
        String[] items = {getString(R.string.loc_download), Prefs.LOC_MOVIES, Prefs.LOC_DCIM,
                customLabel};
        choose(R.string.set_location, items, checked, which -> {
            switch (which) {
                case 0:
                    Prefs.setPresetLocation(this, Prefs.LOC_DOWNLOAD);
                    break;
                case 1:
                    Prefs.setPresetLocation(this, Prefs.LOC_MOVIES);
                    break;
                case 2:
                    Prefs.setPresetLocation(this, Prefs.LOC_DCIM);
                    break;
                default:
                    pickFolder();
                    return;
            }
            refresh();
        });
    }

    private void pickFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_PICK_FOLDER);
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(this, R.string.err_no_folder_picker, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_OVERLAY) {
            if (!OverlayController.canDraw(this)) {
                Prefs.setOverlayEnabled(this, false);
                Toast.makeText(this, R.string.err_overlay_denied, Toast.LENGTH_LONG).show();
            } else {
                BubbleService.start(this);
            }
            refresh();
            return;
        }
        if (requestCode != REQ_PICK_FOLDER || resultCode != RESULT_OK || data == null
                || data.getData() == null) {
            return;
        }
        Uri tree = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(tree,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException e) {
            // Без постоянного доступа запись всё равно сработает, пока выдан временный.
        }
        Prefs.setCustomLocation(this, tree.toString(), folderLabel(tree));
        refresh();
    }

    /** Из «primary:Movies/Screen» делает «Movies/Screen». */
    private static String folderLabel(Uri tree) {
        String id = tree.getLastPathSegment();
        if (id == null) {
            return "";
        }
        int colon = id.indexOf(':');
        String path = colon >= 0 ? id.substring(colon + 1) : id;
        return path.isEmpty() ? id : path;
    }

    private void chooseFps() {
        int[] options = Prefs.FPS_OPTIONS;
        String[] items = new String[options.length];
        int checked = 0;
        for (int i = 0; i < options.length; i++) {
            items[i] = getString(R.string.fps_value, options[i]);
            if (options[i] == Prefs.getFps(this)) {
                checked = i;
            }
        }
        choose(R.string.set_fps, items, checked, which -> {
            Prefs.setFps(this, options[which]);
            refresh();
        });
    }

    // ------------------------------------------------------------------- звук

    private String audioLabel(String mode) {
        switch (mode) {
            case Prefs.AUDIO_DEVICE:
                return getString(R.string.audio_device);
            case Prefs.AUDIO_MIC:
                return getString(R.string.audio_mic);
            case Prefs.AUDIO_MIXED:
                return getString(R.string.audio_mixed);
            default:
                return getString(R.string.audio_none);
        }
    }

    /** Звук устройства и смешанный режим есть только на Android 10 и новее. */
    private void chooseAudio() {
        final List<String> modes = new ArrayList<>();
        modes.add(Prefs.AUDIO_NONE);
        if (Prefs.deviceAudioSupported()) {
            modes.add(Prefs.AUDIO_DEVICE);
        }
        modes.add(Prefs.AUDIO_MIC);
        if (Prefs.deviceAudioSupported()) {
            modes.add(Prefs.AUDIO_MIXED);
        }
        String[] items = new String[modes.size()];
        for (int i = 0; i < items.length; i++) {
            items[i] = audioLabel(modes.get(i));
        }
        int checked = Math.max(0, modes.indexOf(Prefs.getAudioMode(this)));
        choose(R.string.set_audio, items, checked, which -> {
            Prefs.setAudioMode(this, modes.get(which));
            refresh();
        });
    }

    // ------------------------------------------------------- разрешение и битрейт

    private String presetLabel(int[] size) {
        return getString(R.string.res_preset, size[1], size[0], size[1]);
    }

    /** Номер готового разрешения, совпадающего с текущим, или -1. */
    private int presetIndex() {
        if (Prefs.isResolutionAuto(this)) {
            return -1;
        }
        int[] cur = Prefs.getMaxSize(this);
        for (int i = 0; i < RES_PRESETS.length; i++) {
            if (RES_PRESETS[i][0] == cur[0] && RES_PRESETS[i][1] == cur[1]) {
                return i;
            }
        }
        return -1;
    }

    private String resolutionLabel() {
        if (Prefs.isResolutionAuto(this)) {
            return getString(R.string.res_auto);
        }
        int index = presetIndex();
        if (index >= 0) {
            return presetLabel(RES_PRESETS[index]);
        }
        int[] cur = Prefs.getMaxSize(this);
        return getString(R.string.res_value, cur[0], cur[1]);
    }

    private void chooseResolution() {
        final boolean auto = Prefs.isResolutionAuto(this);
        final int preset = presetIndex();
        final boolean custom = !auto && preset < 0;
        int[] cur = Prefs.getMaxSize(this);

        String[] items = new String[RES_PRESETS.length + 2];
        items[0] = getString(R.string.res_auto);
        for (int i = 0; i < RES_PRESETS.length; i++) {
            items[i + 1] = presetLabel(RES_PRESETS[i]);
        }
        final int last = items.length - 1;
        items[last] = custom
                ? getString(R.string.opt_custom_value, getString(R.string.res_value, cur[0], cur[1]))
                : getString(R.string.opt_custom);
        int checked = auto ? 0 : custom ? last : preset + 1;

        choose(R.string.set_resolution, items, checked, which -> {
            if (which == 0) {
                Prefs.setResolutionAuto(this);
            } else if (which == last) {
                showSizeDialog();
                return;
            } else {
                Prefs.setMaxSize(this, RES_PRESETS[which - 1][0], RES_PRESETS[which - 1][1]);
            }
            refresh();
        });
    }

    /** Свои ширина и высота. Применяются, только если оба числа в допустимых пределах. */
    private void showSizeDialog() {
        int[] cur = Prefs.getMaxSize(this);
        LinearLayout box = dialogBox();
        final EditText width = addField(box, R.string.dlg_width, String.valueOf(cur[0]), false);
        final EditText height = addField(box, R.string.dlg_height, String.valueOf(cur[1]), false);
        addNote(box, R.string.dlg_res_note);
        showInputDialog(R.string.set_resolution, box, width, () -> {
            Integer w = parseInt(width.getText().toString());
            Integer h = parseInt(height.getText().toString());
            if (w == null || h == null) {
                Toast.makeText(this, R.string.err_bad_value, Toast.LENGTH_LONG).show();
                return false;
            }
            if (w < Prefs.SIZE_MIN || w > Prefs.SIZE_MAX || h < Prefs.SIZE_MIN || h > Prefs.SIZE_MAX) {
                Toast.makeText(this, getString(R.string.err_res_range,
                        Prefs.SIZE_MIN, Prefs.SIZE_MAX), Toast.LENGTH_LONG).show();
                return false;
            }
            Prefs.setMaxSize(this, w, h);
            return true;
        });
    }

    private static Integer parseInt(String text) {
        try {
            return Integer.valueOf(text.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Килобиты в «Мбит/с» без лишних нулей: 12000 → «12», 7500 → «7.5». */
    private static String mbps(int kbps) {
        return new BigDecimal(kbps).movePointLeft(3).stripTrailingZeros().toPlainString();
    }

    private String bitrateLabel() {
        int kbps = Prefs.getBitrateKbps(this);
        return kbps <= 0 ? getString(R.string.bitrate_auto)
                : getString(R.string.bitrate_value, mbps(kbps));
    }

    private void chooseBitrate() {
        final int kbps = Prefs.getBitrateKbps(this);
        int preset = -1;
        for (int i = 0; i < BITRATE_PRESETS_MBPS.length; i++) {
            if (BITRATE_PRESETS_MBPS[i] * 1000 == kbps) {
                preset = i;
            }
        }
        final boolean custom = kbps > 0 && preset < 0;

        String[] items = new String[BITRATE_PRESETS_MBPS.length + 2];
        items[0] = getString(R.string.bitrate_auto);
        for (int i = 0; i < BITRATE_PRESETS_MBPS.length; i++) {
            items[i + 1] = getString(R.string.bitrate_value, String.valueOf(BITRATE_PRESETS_MBPS[i]));
        }
        final int last = items.length - 1;
        items[last] = custom
                ? getString(R.string.opt_custom_value, getString(R.string.bitrate_value, mbps(kbps)))
                : getString(R.string.opt_custom);
        int checked = kbps <= 0 ? 0 : custom ? last : preset + 1;

        choose(R.string.set_bitrate, items, checked, which -> {
            if (which == 0) {
                Prefs.setBitrateKbps(this, 0);
            } else if (which == last) {
                showBitrateDialog();
                return;
            } else {
                Prefs.setBitrateKbps(this, BITRATE_PRESETS_MBPS[which - 1] * 1000);
            }
            refresh();
        });
    }

    /** Свой битрейт в Мбит/с, можно дробный: «7.5» или «7,5». */
    private void showBitrateDialog() {
        int kbps = Prefs.getBitrateKbps(this);
        LinearLayout box = dialogBox();
        final EditText field = addField(box, R.string.dlg_bitrate_hint,
                kbps > 0 ? mbps(kbps) : "12", true);
        addNote(box, R.string.dlg_bitrate_note);
        showInputDialog(R.string.set_bitrate, box, field, () -> {
            Double value = null;
            try {
                value = Double.valueOf(field.getText().toString().trim().replace(',', '.'));
            } catch (NumberFormatException ignored) {
                // сообщим ниже
            }
            if (value == null || value.isNaN() || value.isInfinite()) {
                Toast.makeText(this, R.string.err_bad_value, Toast.LENGTH_LONG).show();
                return false;
            }
            long result = Math.round(value * 1000.0);
            if (result < Prefs.BITRATE_MIN_KBPS || result > Prefs.BITRATE_MAX_KBPS) {
                Toast.makeText(this, getString(R.string.err_bitrate_range,
                        mbps(Prefs.BITRATE_MIN_KBPS), mbps(Prefs.BITRATE_MAX_KBPS)),
                        Toast.LENGTH_LONG).show();
                return false;
            }
            Prefs.setBitrateKbps(this, (int) result);
            return true;
        });
    }

    // ---------------------------------------------------- окно ввода своих значений

    /** Условие закрытия окна: true — значения верны и сохранены. */
    private interface Apply {
        boolean run();
    }

    private LinearLayout dialogBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        return box;
    }

    /** Подпись и числовое поле. */
    private EditText addField(LinearLayout box, int labelRes, String initial, boolean decimal) {
        TextView label = new TextView(this);
        label.setText(labelRes);
        label.setPadding(0, Math.round(8 * getResources().getDisplayMetrics().density), 0, 0);
        box.addView(label, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        EditText field = new EditText(this);
        // Своя маска ввода: и точка, и запятая на любой клавиатуре, а раскладка остаётся цифровой.
        field.setKeyListener(DigitsKeyListener.getInstance(decimal ? "0123456789.," : "0123456789"));
        field.setRawInputType(decimal
                ? InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL
                : InputType.TYPE_CLASS_NUMBER);
        field.setSingleLine(true);
        field.setText(initial);
        field.setSelection(field.getText().length());
        box.addView(field, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return field;
    }

    private void addNote(LinearLayout box, int textRes) {
        TextView note = new TextView(this);
        note.setText(textRes);
        note.setTextSize(13f);
        note.setAlpha(0.75f);
        note.setPadding(0, Math.round(12 * getResources().getDisplayMetrics().density), 0, 0);
        box.addView(note, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /** Окно с кнопками «OK» и «Отмена». При неверном вводе «OK» не закрывает окно. */
    private void showInputDialog(int titleRes, View content, EditText first, Apply apply) {
        // Прокрутка: на низком экране или с клавиатурой кнопки «OK» и «Отмена» не должны пропадать.
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(titleRes)
                .setView(scroll)
                .setPositiveButton(R.string.ok, null)
                .setNegativeButton(R.string.cancel, null)
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                if (apply.run()) {
                    dialog.dismiss();
                    refresh();
                }
            });
            first.requestFocus();
        });
        protect(dialog);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dialog.show();
    }

    private void chooseArea() {
        int checked = Prefs.isZoneMode(this) ? 1 : 0;
        String[] items = {getString(R.string.area_full), getString(R.string.area_zone)};
        choose(R.string.set_area, items, checked, which -> {
            Prefs.setZoneMode(this, which == 1);
            refresh();
            if (which == 1) {
                openZonePicker();
            }
        });
    }

    private void openZonePicker() {
        startActivity(new Intent(this, RegionPickerActivity.class));
    }

    // ------------------------------------------------------------ плавающий таймер

    private String overlayLabel() {
        if (!Prefs.isOverlayEnabled(this)) {
            return getString(R.string.overlay_off);
        }
        return getString(OverlayController.canDraw(this)
                ? R.string.overlay_on : R.string.overlay_need_permission);
    }

    /** Чёрный экран вместо окон приложения в записи и на скриншотах (как у WhatsApp). */
    private void chooseAppSecure() {
        int checked = Prefs.isAppSecure(this) ? 0 : 1;
        String[] items = {getString(R.string.app_secure_on), getString(R.string.app_secure_off)};
        choose(R.string.set_app_secure, items, checked, which -> {
            Prefs.setAppSecure(this, which == 0);
            applyProtection();
            refresh();
        });
    }

    private static final String[] HIDE_MODES = {
            Prefs.HIDE_SAFE, Prefs.HIDE_EXACT, Prefs.HIDE_COPY, Prefs.HIDE_BLACK};

    private String hideLabel() {
        switch (Prefs.getHideMode(this)) {
            case Prefs.HIDE_EXACT:
                return getString(R.string.hide_exact_short);
            case Prefs.HIDE_COPY:
                return getString(R.string.hide_copy_short);
            case Prefs.HIDE_BLACK:
                return getString(R.string.hide_black_short);
            default:
                return getString(R.string.hide_safe_short);
        }
    }

    /** Как прятать значок в видео: четыре режима (см. {@link Prefs#getHideMode}). */
    private void chooseHide() {
        String current = Prefs.getHideMode(this);
        int checked = 0;
        for (int i = 0; i < HIDE_MODES.length; i++) {
            if (HIDE_MODES[i].equals(current)) {
                checked = i;
            }
        }
        String[] items = {getString(R.string.hide_safe), getString(R.string.hide_exact),
                getString(R.string.hide_copy), getString(R.string.hide_black)};
        choose(R.string.set_hide, items, checked, which -> {
            Prefs.setHideMode(this, HIDE_MODES[which]);
            refresh();
        });
    }

    private void chooseOverlay() {
        int checked = Prefs.isOverlayEnabled(this) ? 0 : 1;
        String[] items = {getString(R.string.overlay_on), getString(R.string.overlay_off)};
        choose(R.string.set_overlay, items, checked, which -> {
            if (which == 1) {
                Prefs.setOverlayEnabled(this, false);
                BubbleService.stop(this);
                refresh();
                return;
            }
            Prefs.setOverlayEnabled(this, true);
            BubbleService.start(this);
            refresh();
            if (!OverlayController.canDraw(this)
                    && !OverlayController.requestPermission(this, REQ_OVERLAY)) {
                // На этом устройстве такого экрана нет, таймер недоступен.
                Prefs.setOverlayEnabled(this, false);
                refresh();
                Toast.makeText(this, R.string.err_no_overlay, Toast.LENGTH_LONG).show();
            }
        });
    }
}
