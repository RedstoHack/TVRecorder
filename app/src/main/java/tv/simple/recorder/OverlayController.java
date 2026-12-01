package tv.simple.recorder;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.RectF;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Iterator;

/**
 * Плавающий значок поверх всех приложений.
 * <ul>
 *   <li>Готов к записи: серая точка. Нажатие раскрывает «Запись» и «Скрыть».</li>
 *   <li>Запись и пауза: красная точка или жёлтая пауза и таймер. Нажатие раскрывает «Пауза» и «Стоп».</li>
 * </ul>
 * Значок можно перетаскивать. Он всегда полупрозрачный (и в покое, и при касании), чтобы не
 * заслонять экран.
 * <p>
 * Как значок не попадает в видео. Android не умеет «показывать окно на экране, но не в записи»
 * без чёрного прямоугольника (так работает FLAG_SECURE). Этот способ включается в настройках
 * ({@link Prefs#getHideMode}): по умолчанию флаг защищает окно, а рендерер закрашивает чёрное
 * место копией соседнего участка. В режимах «точное» и «копия» окно обычное, а его
 * положение сообщается в {@link RecorderState#mask}: при записи {@link RegionRenderer}
 * заменяет этот прямоугольник в видео копией соседнего участка кадра. Область точно по окну
 * значка с запасом в несколько dp, а после движения или раскрытия кнопок короткое время
 * закрывает ещё и прежнее место, чтобы край значка не успел попасть в кадр.
 */
final class OverlayController {
    private static final String TAG = "OverlayController";
    private static final long COLLAPSE_MS = 4000;

    /** Прозрачность значка: всегда одна и та же, он не становится ярче при касании. */
    private static final float ALPHA = 0.35f;

    /** Сколько после перетаскивания положение значка считается неустоявшимся. */
    private static final long DRAG_SETTLE_MS = 250;

    /** Запас вокруг значка в видео, dp. Чем он меньше, тем меньше заменяемый участок кадра. */
    private static final float MASK_MARGIN_DP = 3f;
    /**
     * Сколько после любого изменения (перетаскивание, раскрытие, сворачивание кнопок) область
     * в видео остаётся такой, чтобы закрывать и старое, и новое место значка: кадр, уже
     * снятый системой, ещё может показывать значок по-старому.
     */
    private static final long MASK_TRAIL_MS = 150;
    /** Сколько область остаётся в видео после того, как значок убрали. */
    private static final long MASK_CLEAR_MS = 400;

    enum Mode {IDLE, RECORDING, PAUSED, SAVING}

    interface Listener {
        void onRecord();

        void onTogglePause();

        void onStop();

        void onClose();
    }

    private final Context service;
    private final Context ui;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final WindowManager windowManager;

    private WindowManager.LayoutParams params;
    private View root;
    private ImageView dot;
    private TextView time;
    private View controls;
    private ImageButton recordButton;
    private ImageButton closeButton;
    private ImageButton pauseButton;
    private ImageButton stopButton;

    private Mode mode = Mode.IDLE;
    private boolean expanded;
    private boolean touching;
    /** Режим скрытия значка в видео (см. {@link Prefs#getHideMode}). */
    private String hideMode = Prefs.HIDE_SAFE;
    /** На окне значка сейчас стоит FLAG_SECURE. */
    private boolean flagSecure;
    private float downX;
    private float downY;
    private int startX;
    private int startY;
    private boolean moved;

    /** Размер, который значок займёт после ближайшей раскладки (пока окно ещё не подросло). */
    private int expectedW;
    private int expectedH;

    /** Где значок был за последние {@link #MASK_TRAIL_MS} (последняя запись: где он сейчас). */
    private static final class Trail {
        final long at;
        final RectF rect;

        Trail(long at, RectF rect) {
            this.at = at;
            this.rect = rect;
        }
    }

    private final ArrayList<Trail> trail = new ArrayList<>();

    // Снимок значка для точного скрытия в видео (см. RecorderState.IconFrame).
    private Bitmap snapshot;
    private Bitmap snapshotPrev;
    private long snapshotVersion;
    private String snapshotSig;
    private long contentChangedNs;
    private long unsteadyUntilNs;
    private final ViewTreeObserver.OnPreDrawListener preDraw = () -> {
        captureIcon();
        return true;
    };
    private final Runnable republish = this::publishIcon;

    private final Runnable collapse = () -> setExpanded(false);
    private final Runnable settle = this::publishMask;

    /**
     * @param service сервис значка (для WindowManager)
     * @param ui      контекст с выбранным в приложении языком (для строк и разметки)
     */
    OverlayController(Context service, Context ui, Listener listener) {
        this.service = service;
        this.ui = ui;
        this.listener = listener;
        this.windowManager = service.getSystemService(WindowManager.class);
    }

    /** Есть ли разрешение «Поверх других окон». */
    static boolean canDraw(Context context) {
        return Settings.canDrawOverlays(context);
    }

    /**
     * Открывает системный экран с разрешением «Поверх других окон».
     *
     * @return false, если на устройстве такого экрана нет (так бывает на части ТВ)
     */
    @SuppressWarnings("deprecation")
    static boolean requestPermission(Activity activity, int requestCode) {
        Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + activity.getPackageName()));
        try {
            activity.startActivityForResult(intent, requestCode);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    /** Показывает значок. false, если окно создать не удалось. */
    boolean show() {
        if (root != null) {
            return true;
        }
        if (!canDraw(service) || windowManager == null) {
            return false;
        }
        try {
            root = LayoutInflater.from(ui).inflate(R.layout.overlay_bubble, null);
            dot = root.findViewById(R.id.ov_dot);
            time = root.findViewById(R.id.ov_time);
            controls = root.findViewById(R.id.ov_controls);
            recordButton = root.findViewById(R.id.ov_record);
            closeButton = root.findViewById(R.id.ov_close);
            pauseButton = root.findViewById(R.id.ov_pause);
            stopButton = root.findViewById(R.id.ov_stop);

            recordButton.setOnClickListener(v -> {
                setExpanded(false);
                listener.onRecord();
            });
            closeButton.setOnClickListener(v -> listener.onClose());
            pauseButton.setOnClickListener(v -> {
                listener.onTogglePause();
                scheduleCollapse();
            });
            stopButton.setOnClickListener(v -> listener.onStop());
            root.setOnTouchListener(this::onTouch);
            root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                // Окно приняло новый размер: оценка больше не нужна.
                expectedW = 0;
                expectedH = 0;
                if (r - l != or - ol || b - t != ob - ot) {
                    applyClamped();
                } else {
                    publishMask();
                }
            });
            applyMode(Mode.IDLE, 0);

            DisplayMetrics dm = service.getResources().getDisplayMetrics();
            params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.START;
            hideMode = Prefs.getHideMode(service);
            flagSecure = Prefs.isSecureMode(hideMode);
            if (flagSecure) {
                params.flags |= WindowManager.LayoutParams.FLAG_SECURE;
            }
            int[] saved = Prefs.getOverlayPos(service);
            params.x = saved != null ? saved[0] : Math.round(24 * dm.density);
            params.y = saved != null ? saved[1] : Math.round(24 * dm.density);
            measureExpected();
            clamp(expectedW > 0 ? expectedW : Math.round(160 * dm.density),
                    expectedH > 0 ? expectedH : Math.round(48 * dm.density));

            // Область для закрашивания известна ещё до появления окна: первый кадр уже чистый.
            publishMask();
            root.setAlpha(ALPHA);
            windowManager.addView(root, params);
            root.getViewTreeObserver().addOnPreDrawListener(preDraw);
            return true;
        } catch (RuntimeException e) {
            // Нет разрешения, окно запрещено прошивкой и т. п.
            Log.w(TAG, "Cannot show the overlay", e);
            root = null;
            RecorderState.mask = null;
            RecorderState.icon = null;
            return false;
        }
    }

    void hide() {
        handler.removeCallbacks(collapse);
        handler.removeCallbacks(settle);
        handler.removeCallbacks(republish);
        if (root == null) {
            return;
        }
        try {
            root.getViewTreeObserver().removeOnPreDrawListener(preDraw);
        } catch (RuntimeException ignored) {
            // наблюдатель уже недействителен
        }
        RecorderState.icon = null;
        snapshot = null;
        snapshotPrev = null;
        snapshotSig = null;
        try {
            windowManager.removeView(root);
        } catch (RuntimeException e) {
            Log.w(TAG, "removeView failed", e);
        }
        root = null;
        trail.clear();
        // Окно убирается не мгновенно: ещё пару кадров закрашиваем его место.
        handler.postDelayed(() -> {
            if (root == null) {
                RecorderState.mask = null;
            }
        }, MASK_CLEAR_MS);
    }

    /** Обновляет вид под состояние записи. Вызывается примерно дважды в секунду. */
    void update(Mode newMode, long elapsedMs) {
        if (root == null) {
            return;
        }
        syncHideMode();
        applyMode(newMode, elapsedMs);
        publishIcon();
        // Заодно подстраховываемся на случай поворота экрана и смены размера окна.
        publishMask();
    }

    private void applyMode(Mode newMode, long elapsedMs) {
        boolean changed = newMode != mode || controls.getTag() == null;
        mode = newMode;
        controls.setTag(Boolean.TRUE);
        switch (newMode) {
            case RECORDING:
            case PAUSED:
                time.setText(RecorderState.format(elapsedMs));
                break;
            case SAVING:
                time.setText(R.string.bubble_saving);
                break;
            default:
                time.setText(R.string.bubble_idle);
                break;
        }
        if (!changed) {
            return;
        }
        int dotRes = newMode == Mode.RECORDING ? R.drawable.ic_overlay_dot
                : newMode == Mode.PAUSED ? R.drawable.ic_overlay_paused
                : R.drawable.ic_overlay_idle;
        dot.setImageResource(dotRes);
        boolean idle = newMode == Mode.IDLE;
        boolean active = newMode == Mode.RECORDING || newMode == Mode.PAUSED;
        recordButton.setVisibility(idle ? View.VISIBLE : View.GONE);
        closeButton.setVisibility(idle ? View.VISIBLE : View.GONE);
        pauseButton.setVisibility(active ? View.VISIBLE : View.GONE);
        stopButton.setVisibility(active ? View.VISIBLE : View.GONE);
        boolean paused = newMode == Mode.PAUSED;
        pauseButton.setImageResource(paused ? R.drawable.ic_play : R.drawable.ic_pause);
        pauseButton.setContentDescription(
                ui.getString(paused ? R.string.notif_resume : R.string.notif_pause));
        refreshControls();
    }

    // ------------------------------------------------------------------ касания

    private boolean onTouch(View view, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getRawX();
                downY = event.getRawY();
                startX = params.x;
                startY = params.y;
                moved = false;
                touching = true;
                publishIcon();
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = event.getRawX() - downX;
                float dy = event.getRawY() - downY;
                int slop = ViewConfiguration.get(ui).getScaledTouchSlop();
                if (!moved && Math.hypot(dx, dy) > slop) {
                    moved = true;
                }
                if (moved) {
                    params.x = startX + Math.round(dx);
                    params.y = startY + Math.round(dy);
                    applyClamped();
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                touching = false;
                if (moved) {
                    Prefs.setOverlayPos(service, params.x, params.y);
                } else {
                    setExpanded(!expanded);
                }
                publishIcon();
                // Когда окно встанет на новое место, сообщаем его настоящее положение.
                handler.removeCallbacks(republish);
                handler.postDelayed(republish, DRAG_SETTLE_MS + 50);
                return true;
            case MotionEvent.ACTION_CANCEL:
                touching = false;
                publishIcon();
                return true;
            default:
                return false;
        }
    }

    private void setExpanded(boolean value) {
        if (root == null) {
            return;
        }
        expanded = value;
        publishIcon();
        refreshControls();
        handler.removeCallbacks(collapse);
        if (value) {
            scheduleCollapse();
        }
    }

    /** Кнопки видны, если значок раскрыт и идёт не сохранение файла. */
    private void refreshControls() {
        controls.setVisibility(expanded && mode != Mode.SAVING ? View.VISIBLE : View.GONE);
        // Окно подрастёт или уменьшится только после раскладки, а область в видео нужна уже сейчас.
        measureExpected();
        publishMask();
    }

    private void scheduleCollapse() {
        handler.removeCallbacks(collapse);
        handler.postDelayed(collapse, COLLAPSE_MS);
    }

    // ------------------------------------------------------- режим скрытия в видео

    /**
     * Применяет выбранный в настройках режим скрытия: включает или снимает защиту окна
     * (FLAG_SECURE) и решает, что публиковать рендереру (область подмены, снимок значка).
     * Вызывается примерно дважды в секунду, так что переключатель действует сразу.
     */
    private void syncHideMode() {
        if (root == null || params == null) {
            return;
        }
        String want = Prefs.getHideMode(service);
        if (want.equals(hideMode)) {
            return;
        }
        hideMode = want;
        boolean wantSecure = Prefs.isSecureMode(want);
        if (wantSecure && !flagSecure) {
            // Сначала защита окна, и только потом меняется то, что видит рендерер.
            setSecureFlag(true);
        }
        snapshotSig = null;
        publishMask();
        publishIcon();
        root.invalidate();
        if (!wantSecure && flagSecure) {
            // Наоборот: рендерер уже скрывает значок к тому моменту, когда защита снимается.
            setSecureFlag(false);
        }
    }

    private void setSecureFlag(boolean on) {
        flagSecure = on;
        if (on) {
            params.flags |= WindowManager.LayoutParams.FLAG_SECURE;
        } else {
            params.flags &= ~WindowManager.LayoutParams.FLAG_SECURE;
        }
        try {
            windowManager.updateViewLayout(root, params);
        } catch (RuntimeException e) {
            Log.w(TAG, "updateViewLayout failed", e);
        }
    }

    // ---------------------------------------------------------------- положение

    /** Не даёт значку уйти за край экрана. */
    private void clamp(int width, int height) {
        DisplayMetrics dm = service.getResources().getDisplayMetrics();
        params.x = Math.max(0, Math.min(params.x, dm.widthPixels - width));
        params.y = Math.max(0, Math.min(params.y, dm.heightPixels - height));
    }

    private void applyClamped() {
        if (root == null) {
            return;
        }
        int x = params.x;
        int y = params.y;
        clamp(Math.max(root.getWidth(), expectedW), Math.max(root.getHeight(), expectedH));
        // Сначала область для закрашивания, потом само движение окна.
        markUnsteady(DRAG_SETTLE_MS);
        publishMask();
        try {
            windowManager.updateViewLayout(root, params);
        } catch (RuntimeException e) {
            Log.w(TAG, "updateViewLayout failed", e);
        }
        if (x != params.x || y != params.y) {
            // Значок упёрся в край экрана: палец и значок снова двигаются синхронно.
            startX += params.x - x;
            startY += params.y - y;
        }
    }

    // ------------------------------------------- снимок значка для точного скрытия

    private void markUnsteady(long ms) {
        unsteadyUntilNs = Math.max(unsteadyUntilNs, System.nanoTime() + ms * 1_000_000L);
    }

    /**
     * Вызывается перед отрисовкой кадра значка. Если его вид изменился (время, режим, размер),
     * рисует копию в Bitmap: рендерер вычтет её из кадра экрана. Здесь раскладка уже готова, так
     * что снимок совпадает с тем, что сейчас попадёт на экран.
     */
    private void captureIcon() {
        if (root == null || time == null || !Prefs.HIDE_EXACT.equals(hideMode)) {
            return;
        }
        int w = root.getWidth();
        int h = root.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        String sig = mode + "|" + time.getText() + "|" + expanded + "|" + w + "x" + h;
        if (sig.equals(snapshotSig)) {
            return;
        }
        try {
            Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            root.draw(new Canvas(bitmap));
            snapshotPrev = snapshot;
            snapshot = bitmap;
            snapshotVersion++;
            snapshotSig = sig;
            contentChangedNs = System.nanoTime();
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.w(TAG, "Cannot snapshot the icon", e);
            snapshot = null;
            snapshotSig = null;
        }
        publishIcon();
    }

    /** Публикует текущий снимок значка с положением и признаком, можно ли ему доверять. */
    private void publishIcon() {
        Bitmap bitmap = snapshot;
        if (root == null || params == null || bitmap == null
                || !Prefs.HIDE_EXACT.equals(hideMode)) {
            RecorderState.icon = null;
            return;
        }
        Point screen = realSize();
        if (screen.x <= 0 || screen.y <= 0) {
            return;
        }
        int x = params.x;
        int y = params.y;
        if (root.isAttachedToWindow() && root.getWidth() > 0) {
            int[] at = new int[2];
            root.getLocationOnScreen(at);
            x = at[0];
            y = at[1];
        }
        // Пока значок раскрыт или его трогают, на нём бывают нажатия кнопок, которых нет в снимке:
        // вычитать его нельзя, тогда в видео подставляется копия соседнего участка.
        boolean busy = touching || expanded;
        long unsafeUntil = busy ? Long.MAX_VALUE : unsteadyUntilNs;
        RecorderState.icon = new RecorderState.IconFrame(bitmap, snapshotPrev, snapshotVersion,
                x, y, screen.x, screen.y, ALPHA, contentChangedNs, unsafeUntil);
    }

    // ------------------------------------------------- область, которую нужно скрыть в видео

    /** Запоминает размер, который значок займёт после ближайшей раскладки. */
    private void measureExpected() {
        if (root == null) {
            return;
        }
        root.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        expectedW = root.getMeasuredWidth();
        expectedH = root.getMeasuredHeight();
    }

    /**
     * Сообщает записи, какой прямоугольник экрана занят значком (доли экрана). Пока значок стоит
     * на месте, это ровно его окно с небольшим запасом. После любого изменения короткое время
     * добавляется и прежнее положение.
     */
    private void publishMask() {
        if (root == null || params == null) {
            return;
        }
        if (Prefs.HIDE_BLACK.equals(hideMode)) {
            // Режим «чёрный прямоугольник»: его рисует система, подменять нечего.
            RecorderState.mask = null;
            return;
        }
        int w = Math.max(root.getWidth(), expectedW);
        int h = Math.max(root.getHeight(), expectedH);
        if (w <= 0 || h <= 0) {
            return;
        }
        Point screen = realSize();
        if (screen.x <= 0 || screen.y <= 0) {
            return;
        }
        float margin = MASK_MARGIN_DP * service.getResources().getDisplayMetrics().density;

        // Где значок должен быть по параметрам окна и где он реально стоит на экране.
        RectF current = new RectF(params.x, params.y, params.x + w, params.y + h);
        if (root.getWidth() > 0 && root.getHeight() > 0 && root.isAttachedToWindow()) {
            int[] at = new int[2];
            root.getLocationOnScreen(at);
            current.union(at[0], at[1], at[0] + root.getWidth(), at[1] + root.getHeight());
        }
        current.inset(-margin, -margin);

        long now = SystemClock.uptimeMillis();
        if (trail.isEmpty() || !trail.get(trail.size() - 1).rect.equals(current)) {
            trail.add(new Trail(now, current));
        }
        RectF out = new RectF(current);
        for (Iterator<Trail> it = trail.iterator(); it.hasNext(); ) {
            Trail entry = it.next();
            if (entry != trail.get(trail.size() - 1) && now - entry.at > MASK_TRAIL_MS) {
                it.remove();
            } else {
                out.union(entry.rect);
            }
        }
        if (trail.size() > 1) {
            // Когда след закончится, область должна сжаться, даже если больше ничего не происходит.
            handler.removeCallbacks(settle);
            handler.postDelayed(settle, MASK_TRAIL_MS + 30);
        }

        float l = Math.max(0f, out.left / screen.x);
        float t = Math.max(0f, out.top / screen.y);
        float r = Math.min(1f, out.right / screen.x);
        float b = Math.min(1f, out.bottom / screen.y);
        RecorderState.mask = (r > l && b > t) ? new float[]{l, t, r, b} : null;
    }

    @SuppressWarnings("deprecation")
    private Point realSize() {
        Point size = new Point();
        DisplayManager manager = service.getSystemService(DisplayManager.class);
        Display display = manager != null ? manager.getDisplay(Display.DEFAULT_DISPLAY) : null;
        if (display != null) {
            display.getRealSize(size);
        }
        return size;
    }
}
