package tv.simple.recorder;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.RectF;

import java.util.Locale;

/** Все настройки приложения в одном месте. */
final class Prefs {
    static final String LANG_RU = "ru";
    static final String LANG_EN = "en";

    static final String THEME_DARK = "dark";
    static final String THEME_LIGHT = "light";

    static final String LOC_DOWNLOAD = "Download";
    static final String LOC_MOVIES = "Movies";
    static final String LOC_DCIM = "DCIM";
    static final String LOC_CUSTOM = "custom";

    static final String AREA_FULL = "full";
    static final String AREA_ZONE = "zone";

    static final int[] FPS_OPTIONS = {15, 24, 30, 60, 120};
    static final int DEFAULT_FPS = 60;

    /** Что писать в звуковую дорожку. */
    static final String AUDIO_NONE = "none";
    static final String AUDIO_DEVICE = "device";
    static final String AUDIO_MIC = "mic";
    static final String AUDIO_MIXED = "mixed";

    /**
     * Как скрывать значок в видео. SAFE: окно значка защищено от записи (FLAG_SECURE), а его
     * место рендерер закрашивает копией соседнего участка. EXACT: значок вычитается из кадра,
     * при сомнении копия. COPY: только копия, окно не защищено. BLACK: только защита окна,
     * на месте значка чёрный прямоугольник, кадр не обрабатывается.
     */
    static final String HIDE_SAFE = "safe";
    static final String HIDE_EXACT = "exact";
    static final String HIDE_COPY = "copy";
    static final String HIDE_BLACK = "black";

    private static final String FILE = "tv_recorder_prefs";
    private static final String K_LANG = "lang";
    private static final String K_THEME = "theme";
    private static final String K_LOCATION = "location";
    private static final String K_TREE_URI = "tree_uri";
    private static final String K_TREE_LABEL = "tree_label";
    private static final String K_FPS = "fps";
    private static final String K_AREA = "area";
    private static final String K_ZONE_L = "zone_l";
    private static final String K_ZONE_T = "zone_t";
    private static final String K_ZONE_R = "zone_r";
    private static final String K_ZONE_B = "zone_b";
    private static final String K_NOTIF_ASKED = "notif_asked";
    private static final String K_RES_LONG = "res_long";
    private static final String K_RES_SHORT = "res_short";
    private static final String K_BITRATE_KBPS = "bitrate_kbps";
    private static final String K_AUDIO = "audio";
    private static final String K_HIDE_MODE = "hide_mode";
    private static final String K_OVERLAY = "overlay";
    private static final String K_APP_SECURE = "app_secure";
    private static final String K_OVERLAY_ASKED = "overlay_asked";
    private static final String K_OVERLAY_X = "overlay_x";
    private static final String K_OVERLAY_Y = "overlay_y";

    private Prefs() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    // ---- Язык ----
    static String getLanguage(Context c) {
        String def = "ru".equals(Locale.getDefault().getLanguage()) ? LANG_RU : LANG_EN;
        return sp(c).getString(K_LANG, def);
    }

    static void setLanguage(Context c, String lang) {
        sp(c).edit().putString(K_LANG, lang).apply();
    }

    // ---- Тема ----
    static String getTheme(Context c) {
        return sp(c).getString(K_THEME, THEME_DARK);
    }

    static boolean isDark(Context c) {
        return !THEME_LIGHT.equals(getTheme(c));
    }

    static void setTheme(Context c, String theme) {
        sp(c).edit().putString(K_THEME, theme).apply();
    }

    // ---- Место сохранения ----
    static String getLocation(Context c) {
        String loc = sp(c).getString(K_LOCATION, LOC_DOWNLOAD);
        if (LOC_CUSTOM.equals(loc) && getTreeUri(c) == null) {
            return LOC_DOWNLOAD;
        }
        return loc;
    }

    static void setPresetLocation(Context c, String loc) {
        sp(c).edit().putString(K_LOCATION, loc).apply();
    }

    static void setCustomLocation(Context c, String treeUri, String label) {
        sp(c).edit()
                .putString(K_LOCATION, LOC_CUSTOM)
                .putString(K_TREE_URI, treeUri)
                .putString(K_TREE_LABEL, label)
                .apply();
    }

    static String getTreeUri(Context c) {
        return sp(c).getString(K_TREE_URI, null);
    }

    static String getTreeLabel(Context c) {
        return sp(c).getString(K_TREE_LABEL, "");
    }

    // ---- Частота кадров ----
    static int getFps(Context c) {
        int fps = sp(c).getInt(K_FPS, DEFAULT_FPS);
        for (int option : FPS_OPTIONS) {
            if (option == fps) {
                return fps;
            }
        }
        return DEFAULT_FPS;
    }

    static void setFps(Context c, int fps) {
        sp(c).edit().putInt(K_FPS, fps).apply();
    }

    // ---- Разрешение на уведомления (Android 13+) ----
    static boolean wasNotificationsAsked(Context c) {
        return sp(c).getBoolean(K_NOTIF_ASKED, false);
    }

    static void setNotificationsAsked(Context c) {
        sp(c).edit().putBoolean(K_NOTIF_ASKED, true).apply();
    }

    // ---- Плавающий таймер ----
    /** Выключен по умолчанию; работает, только если выдано разрешение «Поверх других окон». */
    static boolean isOverlayEnabled(Context c) {
        return sp(c).getBoolean(K_OVERLAY, false);
    }

    static void setOverlayEnabled(Context c, boolean enabled) {
        sp(c).edit().putBoolean(K_OVERLAY, enabled).apply();
    }

    static boolean wasOverlayAsked(Context c) {
        return sp(c).getBoolean(K_OVERLAY_ASKED, false);
    }

    static void setOverlayAsked(Context c) {
        sp(c).edit().putBoolean(K_OVERLAY_ASKED, true).apply();
    }

    /** Сохранённое место плашки в пикселях {x, y} или null, если её ещё не двигали. */
    static int[] getOverlayPos(Context c) {
        SharedPreferences p = sp(c);
        if (!p.contains(K_OVERLAY_X) || !p.contains(K_OVERLAY_Y)) {
            return null;
        }
        return new int[]{p.getInt(K_OVERLAY_X, 0), p.getInt(K_OVERLAY_Y, 0)};
    }

    static void setOverlayPos(Context c, int x, int y) {
        sp(c).edit().putInt(K_OVERLAY_X, x).putInt(K_OVERLAY_Y, y).apply();
    }

    // ---- Разрешение и битрейт ----
    /** Разрешение «Авто»: не больше 1920 × 1080. */
    static final int AUTO_LONG = 1920;
    static final int AUTO_SHORT = 1080;
    static final int SIZE_MIN = 160;
    static final int SIZE_MAX = 7680;
    static final int BITRATE_MIN_KBPS = 100;
    static final int BITRATE_MAX_KBPS = 200_000;

    static boolean isResolutionAuto(Context c) {
        return sp(c).getInt(K_RES_LONG, 0) <= 0;
    }

    /**
     * Наибольший размер видео {длинная сторона, короткая сторона}. Видео вписывается в него с
     * сохранением пропорций экрана и не увеличивается. Не зависит от ориентации экрана.
     */
    static int[] getMaxSize(Context c) {
        SharedPreferences p = sp(c);
        int l = p.getInt(K_RES_LONG, 0);
        int s = p.getInt(K_RES_SHORT, 0);
        if (l <= 0 || s <= 0) {
            return new int[]{AUTO_LONG, AUTO_SHORT};
        }
        return new int[]{Math.max(l, s), Math.min(l, s)};
    }

    static void setMaxSize(Context c, int a, int b) {
        sp(c).edit().putInt(K_RES_LONG, Math.max(a, b)).putInt(K_RES_SHORT, Math.min(a, b)).apply();
    }

    static void setResolutionAuto(Context c) {
        sp(c).edit().remove(K_RES_LONG).remove(K_RES_SHORT).apply();
    }

    /** Битрейт в кбит/с; 0 — подбирается автоматически по размеру и частоте кадров. */
    static int getBitrateKbps(Context c) {
        return Math.max(0, sp(c).getInt(K_BITRATE_KBPS, 0));
    }

    static void setBitrateKbps(Context c, int kbps) {
        sp(c).edit().putInt(K_BITRATE_KBPS, Math.max(0, kbps)).apply();
    }

    // ---- Звук ----
    /** Звук приложений (запись «изнутри») есть только с Android 10. */
    static boolean deviceAudioSupported() {
        return android.os.Build.VERSION.SDK_INT >= 29;
    }

    /**
     * По умолчанию пишется звук устройства, а где он недоступен (Android 8–9), записи идут без
     * звука. Сохранённый выбор, который устройство не поддерживает, заменяется на ближайший.
     */
    static String getAudioMode(Context c) {
        String def = deviceAudioSupported() ? AUDIO_DEVICE : AUDIO_NONE;
        String mode = sp(c).getString(K_AUDIO, def);
        if (!deviceAudioSupported()) {
            if (AUDIO_DEVICE.equals(mode)) {
                return AUDIO_NONE;
            }
            if (AUDIO_MIXED.equals(mode)) {
                return AUDIO_MIC;
            }
        }
        if (AUDIO_NONE.equals(mode) || AUDIO_DEVICE.equals(mode) || AUDIO_MIC.equals(mode)
                || AUDIO_MIXED.equals(mode)) {
            return mode;
        }
        return def;
    }

    static void setAudioMode(Context c, String mode) {
        sp(c).edit().putString(K_AUDIO, mode).apply();
    }

    /** Нужен ли выбранному режиму доступ к микрофону (то есть разрешение RECORD_AUDIO). */
    static boolean audioNeedsPermission(Context c) {
        return !AUDIO_NONE.equals(getAudioMode(c));
    }

    // ---- Скрытие значка в видео ----
    /**
     * По умолчанию «надёжно»: система не отдаёт записи пиксели окна значка (FLAG_SECURE), поэтому
     * значок в видео остаться не может. Если замена места не сработала, будет чёрный
     * прямоугольник, а не значок.
     */
    static String getHideMode(Context c) {
        String mode = sp(c).getString(K_HIDE_MODE, HIDE_SAFE);
        if (HIDE_EXACT.equals(mode) || HIDE_COPY.equals(mode) || HIDE_BLACK.equals(mode)) {
            return mode;
        }
        return HIDE_SAFE;
    }

    static void setHideMode(Context c, String mode) {
        sp(c).edit().putString(K_HIDE_MODE, mode).apply();
    }

    static boolean isExactHide(Context c) {
        return HIDE_EXACT.equals(getHideMode(c));
    }

    /** Окно значка защищено от записи (FLAG_SECURE) в этом режиме. */
    static boolean isSecureMode(String mode) {
        return HIDE_SAFE.equals(mode) || HIDE_BLACK.equals(mode);
    }

    // ---- Защита экрана самого приложения ----
    /**
     * Выключена по умолчанию. Если включена, все окна приложения получают FLAG_SECURE: в записи
     * и на скриншотах на их месте чёрный экран (так делают WhatsApp и банковские приложения).
     */
    static boolean isAppSecure(Context c) {
        return sp(c).getBoolean(K_APP_SECURE, false);
    }

    static void setAppSecure(Context c, boolean secure) {
        sp(c).edit().putBoolean(K_APP_SECURE, secure).apply();
    }

    // ---- Область записи ----
    static boolean isZoneMode(Context c) {
        return AREA_ZONE.equals(sp(c).getString(K_AREA, AREA_FULL));
    }

    static void setZoneMode(Context c, boolean zone) {
        sp(c).edit().putString(K_AREA, zone ? AREA_ZONE : AREA_FULL).apply();
    }

    /** Зона хранится в долях экрана (0..1), поэтому не зависит от разрешения. */
    static RectF getZone(Context c) {
        SharedPreferences p = sp(c);
        RectF z = new RectF(
                p.getFloat(K_ZONE_L, 0.25f),
                p.getFloat(K_ZONE_T, 0.25f),
                p.getFloat(K_ZONE_R, 0.75f),
                p.getFloat(K_ZONE_B, 0.75f));
        boolean valid = z.left >= 0f && z.top >= 0f && z.right <= 1f && z.bottom <= 1f
                && z.width() >= 0.05f && z.height() >= 0.05f;
        return valid ? z : new RectF(0.25f, 0.25f, 0.75f, 0.75f);
    }

    static void setZone(Context c, RectF z) {
        sp(c).edit()
                .putFloat(K_ZONE_L, z.left)
                .putFloat(K_ZONE_T, z.top)
                .putFloat(K_ZONE_R, z.right)
                .putFloat(K_ZONE_B, z.bottom)
                .apply();
    }
}
