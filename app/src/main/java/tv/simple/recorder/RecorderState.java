package tv.simple.recorder;

import android.graphics.Bitmap;
import android.os.SystemClock;

import java.util.Locale;

/**
 * Состояние записи. Сервис и экраны живут в одном процессе,
 * поэтому достаточно общих volatile-полей.
 */
final class RecorderState {
    /** Идёт сеанс записи: короткий старт, сама запись или пауза. */
    static volatile boolean recording;
    /** Кадры реально пишутся (стартовая задержка прошла). */
    static volatile boolean capturing;
    static volatile boolean paused;
    static volatile boolean finalizing;
    /** SystemClock.elapsedRealtime() в момент начала записи. */
    static volatile long startedAt;
    /** Момент начала текущей паузы. */
    static volatile long pausedAt;
    /** Сколько миллисекунд записи уже прошло на паузе. */
    static volatile long pausedTotal;
    /** Последнее сообщение для главного экрана (результат или ошибка). */
    static volatile String message;

    /**
     * Область экрана, которую занимает плавающий значок: доли экрана {left, top, right, bottom},
     * или null, если значка нет. Рендерер подменяет её в кадрах, чтобы значок не попал в видео.
     */
    static volatile float[] mask;

    /**
     * Снимок плавающего значка для «точного» скрытия: значок полупрозрачный, поэтому его вклад
     * в кадр можно вычесть и получить настоящую картинку под ним, без подмены. Неизменяемый:
     * при любом изменении значок публикует новый объект.
     */
    static final class IconFrame {
        /** Как значок выглядит сам по себе (полная непрозрачность, premultiplied ARGB_8888). */
        final Bitmap bitmap;
        /** Предыдущий снимок: пока неизвестно, какой из двух уже на экране. Может быть null. */
        final Bitmap previous;
        /** Растёт с каждым новым снимком. */
        final long version;
        /** Левый верхний угол значка и размер экрана, px. */
        final int x;
        final int y;
        final int screenW;
        final int screenH;
        /** Прозрачность окна, когда всё устоялось. */
        final float alpha;
        /** System.nanoTime(), когда картинка значка изменилась. */
        final long contentChangedNs;
        /** До этого момента вычитать нельзя (значок двигают, раскрыт, мигает). Long.MAX_VALUE: пока. */
        final long hardUnsafeUntilNs;

        IconFrame(Bitmap bitmap, Bitmap previous, long version, int x, int y, int screenW,
                  int screenH, float alpha, long contentChangedNs, long hardUnsafeUntilNs) {
            this.bitmap = bitmap;
            this.previous = previous;
            this.version = version;
            this.x = x;
            this.y = y;
            this.screenW = screenW;
            this.screenH = screenH;
            this.alpha = alpha;
            this.contentChangedNs = contentChangedNs;
            this.hardUnsafeUntilNs = hardUnsafeUntilNs;
        }
    }

    static volatile IconFrame icon;

    private RecorderState() {
    }

    /** Подготовка к новому сеансу. */
    static void reset() {
        capturing = false;
        paused = false;
        finalizing = false;
        startedAt = 0;
        pausedAt = 0;
        pausedTotal = 0;
        message = null;
    }

    /** Длительность записи без пауз. */
    static long elapsedMs() {
        if (!capturing) {
            return 0;
        }
        long end = paused ? pausedAt : SystemClock.elapsedRealtime();
        return Math.max(0, end - startedAt - pausedTotal);
    }

    static String format(long millis) {
        long total = Math.max(0, millis / 1000);
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        if (h > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        }
        return String.format(Locale.US, "%02d:%02d", m, s);
    }
}
