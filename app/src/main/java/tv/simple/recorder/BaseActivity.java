package tv.simple.recorder;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.IntConsumer;

/** Общая база экранов: язык, тема и анимация фокуса для пульта. */
abstract class BaseActivity extends Activity {
    private String createdLang;
    private String createdTheme;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        createdLang = Prefs.getLanguage(this);
        createdTheme = Prefs.getTheme(this);
        setTheme(Prefs.isDark(this) ? R.style.AppTheme_Dark : R.style.AppTheme_Light);
        super.onCreate(savedInstanceState);
        applyProtection();
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyProtection();
        applyConfigChanges();
    }

    /**
     * Защита экрана приложения (настройка): окно получает FLAG_SECURE, и запись экрана и
     * скриншоты видят вместо него чёрный экран. Вызывается и при смене настройки.
     */
    protected void applyProtection() {
        Window window = getWindow();
        if (Prefs.isAppSecure(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    /** Защищает и окна диалогов: они отдельные окна и сами по себе в записи были бы видны. */
    protected void protect(Dialog dialog) {
        Window window = dialog.getWindow();
        if (window != null && Prefs.isAppSecure(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    /**
     * Окно выбора из списка в стиле приложения. Стандартный список AlertDialog плохо считает
     * высоту для пунктов в несколько строк и обрезает их, поэтому окно собрано вручную: каждый
     * пункт показан целиком, а если все не помещаются, список прокручивается (его высота
     * ограничена 60 % экрана, так что заголовок и «Отмена» всегда на месте).
     */
    protected void showChoice(int titleRes, String[] items, int checked, IntConsumer onPick) {
        final float d = getResources().getDisplayMetrics().density;
        final int screenW = getResources().getDisplayMetrics().widthPixels;
        final int screenH = getResources().getDisplayMetrics().heightPixels;
        final int textColor = themeColor(R.attr.appText);
        final int accent = themeColor(R.attr.appAccent);
        final int match = ViewGroup.LayoutParams.MATCH_PARENT;
        final int wrap = ViewGroup.LayoutParams.WRAP_CONTENT;

        final Dialog dialog = new Dialog(this, R.style.ChoiceDialog);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_dialog);
        card.setPadding(Math.round(16 * d), Math.round(20 * d), Math.round(16 * d), Math.round(8 * d));

        TextView title = new TextView(this);
        title.setText(titleRes);
        title.setTextColor(textColor);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(Math.round(8 * d), 0, Math.round(8 * d), Math.round(12 * d));
        card.addView(title, new LinearLayout.LayoutParams(match, wrap));

        final int maxListHeight = Math.round(screenH * 0.6f);
        final ScrollView scroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int size = MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED
                        ? maxListHeight : Math.min(MeasureSpec.getSize(heightSpec), maxListHeight);
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(size, MeasureSpec.AT_MOST));
            }
        };
        scroll.setClipToPadding(false);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, new ViewGroup.LayoutParams(match, wrap));

        View selected = null;
        for (int i = 0; i < items.length; i++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(Math.round(56 * d));
            row.setPadding(Math.round(12 * d), Math.round(8 * d), Math.round(12 * d), Math.round(8 * d));
            row.setBackgroundResource(R.drawable.bg_choice_row);
            row.setClickable(true);
            row.setFocusable(true);

            View radio = new View(this);
            radio.setBackgroundResource(i == checked ? R.drawable.radio_on : R.drawable.radio_off);
            row.addView(radio, new LinearLayout.LayoutParams(Math.round(22 * d), Math.round(22 * d)));

            TextView text = new TextView(this);
            text.setText(items[i]);
            text.setTextColor(textColor);
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, wrap, 1f);
            textParams.leftMargin = Math.round(14 * d);
            row.addView(text, textParams);

            final int index = i;
            row.setOnClickListener(v -> {
                dialog.dismiss();
                onPick.accept(index);
            });
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(match, wrap);
            rowParams.bottomMargin = Math.round(4 * d);
            list.addView(row, rowParams);
            if (i == checked) {
                selected = row;
            }
        }
        card.addView(scroll, new LinearLayout.LayoutParams(match, wrap));

        TextView cancel = new TextView(this);
        cancel.setText(R.string.cancel);
        cancel.setTextColor(accent);
        cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        cancel.setTypeface(Typeface.DEFAULT_BOLD);
        cancel.setGravity(Gravity.CENTER);
        cancel.setMinimumHeight(Math.round(48 * d));
        cancel.setPadding(Math.round(24 * d), 0, Math.round(24 * d), 0);
        cancel.setBackgroundResource(R.drawable.bg_choice_row);
        cancel.setClickable(true);
        cancel.setFocusable(true);
        cancel.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(wrap, wrap);
        cancelParams.gravity = Gravity.END;
        cancelParams.topMargin = Math.round(8 * d);
        card.addView(cancel, cancelParams);

        dialog.setContentView(card, new ViewGroup.LayoutParams(match, wrap));
        dialog.setCanceledOnTouchOutside(true);
        Window window = dialog.getWindow();
        if (window != null) {
            int width = Math.min(screenW - Math.round(32 * d), Math.round(520 * d));
            window.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
        }
        protect(dialog);

        final View focus = selected;
        dialog.setOnShowListener(d2 -> {
            if (focus != null) {
                focus.requestFocus();
                // Выбранный пункт показываем в верхней трети списка, даже когда он далеко.
                scroll.post(() -> scroll.scrollTo(0, Math.max(0, focus.getTop() - scroll.getHeight() / 3)));
            }
        });
        dialog.show();
    }

    /** Если язык или тема поменялись (например, в настройках), пересоздаёт экран. */
    protected void applyConfigChanges() {
        if (!Prefs.getLanguage(this).equals(createdLang)
                || !Prefs.getTheme(this).equals(createdTheme)) {
            recreate();
        }
    }

    protected int themeColor(int attr) {
        return themeColor(this, attr);
    }

    static int themeColor(Context context, int attr) {
        TypedValue tv = new TypedValue();
        Resources.Theme theme = context.getTheme();
        theme.resolveAttribute(attr, tv, true);
        return tv.data;
    }

    /** Плавно увеличивает элемент, когда на нём фокус пульта. */
    protected static void attachFocusScale(View view, final float scale) {
        view.setOnFocusChangeListener((v, hasFocus) -> v.animate()
                .scaleX(hasFocus ? scale : 1f)
                .scaleY(hasFocus ? scale : 1f)
                .setDuration(120)
                .start());
    }
}
