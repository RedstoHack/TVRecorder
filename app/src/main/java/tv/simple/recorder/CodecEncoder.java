package tv.simple.recorder;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Bundle;
import android.util.Log;
import android.util.Range;
import android.view.Surface;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * H.264 / H.265 кодировщик с входной поверхностью на MediaCodec, готовые пакеты в отдельном
 * потоке уходят в MediaMuxer.
 * <p>
 * Подбор устроен «до первого рабочего»: все кодировщики системы по очереди, для каждого размеры
 * от желаемого вниз и несколько вариантов настроек от полного к минимальному.
 */
final class CodecEncoder extends ScreenEncoder implements AudioCapture.Sink {
    private static final String TAG = "CodecEncoder";

    private static final String[] MIMES = {
            MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC};

    private final MediaCodec codec;
    private final MediaMuxer muxer;
    private final Surface inputSurface;

    private Thread drainThread;
    private volatile boolean muxerStarted;
    private int trackIndex = -1;
    private long firstPtsUs = -1;
    private long lastPtsUs;

    // Звук. Всё, что связано с MediaMuxer, делается под muxLock: видео и звук пишут из разных потоков.
    private final Object muxLock = new Object();
    private AudioCapture audio;
    private volatile boolean audioExpected;
    private int audioTrack = -1;
    private long videoFormatAtNs;
    private long lastAudioPtsUs;
    private boolean closed;
    /** Пакеты, которые нельзя записать, пока не стартовал muxer (время уже файловое). */
    private final List<Sample> waiting = new ArrayList<>();
    /** Пакеты звука, которые ждут первого кадра видео (время ещё по часам nanoTime). */
    private final List<Sample> waitingForOrigin = new ArrayList<>();

    private static final class Sample {
        final boolean isAudio;
        final byte[] data;
        long ptsUs;
        final int flags;

        Sample(boolean isAudio, byte[] data, long ptsUs, int flags) {
            this.isAudio = isAudio;
            this.data = data;
            this.ptsUs = ptsUs;
            this.flags = flags;
        }
    }
    private volatile long stopDeadlineNs;
    private volatile boolean wroteSamples;
    private volatile Exception failure;
    private boolean released;

    // Пауза: интервалы, которые нужно вырезать из времени видео (микросекунды, часы nanoTime).
    private volatile boolean suspended;
    private long pauseStartUs = -1;
    private final List<long[]> pauses = new ArrayList<>();

    private CodecEncoder(MediaCodec codec, MediaMuxer muxer, Surface inputSurface,
                         int width, int height, int fps) {
        super(width, height, fps);
        this.codec = codec;
        this.muxer = muxer;
        this.inputSurface = inputSurface;
    }

    // ---------------------------------------------------------------- подбор кодека

    static CodecEncoder create(int wantW, int wantH, int wantFps, int bitrateBps,
                               FileDescriptor fd, List<String> log) throws IOException {
        for (String mime : MIMES) {
            String tag = MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime) ? "H.264" : "H.265";
            List<MediaCodecInfo> encoders = encodersFor(mime);
            if (encoders.isEmpty()) {
                log.add(tag + ": no encoders");
                continue;
            }
            for (MediaCodecInfo info : encoders) {
                try {
                    CodecEncoder encoder = tryEncoder(info, mime, wantW, wantH, wantFps, bitrateBps, fd, log);
                    if (encoder != null) {
                        return encoder;
                    }
                } catch (OutputFailure e) {
                    throw new OutputException(
                            "Cannot create the MP4 file: " + describe(e.getCause()), e.getCause());
                }
            }
        }
        throw new IOException("No working MediaCodec encoder");
    }

    /** Все кодировщики формата. Те, что заявляют вход через Surface, идут первыми. */
    private static List<MediaCodecInfo> encodersFor(String mime) {
        List<MediaCodecInfo> withSurface = new ArrayList<>();
        List<MediaCodecInfo> others = new ArrayList<>();
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
            if (!info.isEncoder()) {
                continue;
            }
            boolean match = false;
            for (String type : info.getSupportedTypes()) {
                if (type.equalsIgnoreCase(mime)) {
                    match = true;
                    break;
                }
            }
            if (!match) {
                continue;
            }
            try {
                MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mime);
                (supportsSurface(caps) ? withSurface : others).add(info);
            } catch (IllegalArgumentException ignored) {
                // кодировщик не отдаёт возможности для этого формата
            }
        }
        withSurface.addAll(others);
        return withSurface;
    }

    private static boolean supportsSurface(MediaCodecInfo.CodecCapabilities caps) {
        for (int color : caps.colorFormats) {
            if (color == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) {
                return true;
            }
        }
        return false;
    }

    private static CodecEncoder tryEncoder(MediaCodecInfo info, String mime, int wantW, int wantH,
                                           int wantFps, int bitrateBps, FileDescriptor fd,
                                           List<String> log) {
        final String name = info.getName();
        final MediaCodecInfo.CodecCapabilities caps;
        try {
            caps = info.getCapabilitiesForType(mime);
        } catch (IllegalArgumentException e) {
            return null;
        }
        final MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
        // H.264: 0 — настроенный (профиль High, VBR), 1 — повтор кадра, 2 — минимальный, 3 — профиль.
        // H.265: 0 — настроенный, 1 — минимальный.
        final int variants = MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime) ? 4 : 2;
        boolean attempted = false;

        for (int[] candidate : candidates(wantW, wantH, wantFps)) {
            int w = candidate[0];
            int h = candidate[1];
            int f = candidate[2];
            if (video != null) {
                w = align(w, video.getWidthAlignment());
                h = align(h, video.getHeightAlignment());
                if (!video.isSizeSupported(w, h)) {
                    continue;
                }
                try {
                    Range<Double> rates = video.getSupportedFrameRatesFor(w, h);
                    if (f > rates.getUpper()) {
                        continue;
                    }
                } catch (IllegalArgumentException e) {
                    continue;
                }
            }
            for (int variant = 0; variant < variants; variant++) {
                attempted = true;
                MediaCodec codec = null;
                Surface surface;
                final MediaFormat format;
                try {
                    format = buildFormat(mime, w, h, f, bitrateBps, variant, caps, video);
                } catch (RuntimeException e) {
                    log.add(name + ": " + describe(e));
                    continue;
                }
                try {
                    codec = MediaCodec.createByCodecName(name);
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    surface = codec.createInputSurface();
                    // Запускаем сразу: если кодек не принимает такие настройки, это выяснится
                    // здесь, и подбор перейдёт к следующему варианту, а не сорвёт запись.
                    codec.start();
                } catch (Exception e) {
                    Log.w(TAG, name + " " + w + "x" + h + "@" + f + " v" + variant, e);
                    log.add(name + ": " + describe(e));
                    release(codec);
                    continue;
                }

                MediaMuxer muxer;
                try {
                    rewind(fd);
                    muxer = new MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                } catch (Exception e) {
                    surface.release();
                    release(codec);
                    // Это не вина кодека: сообщаем отдельно, чтобы сменить место сохранения.
                    throw new OutputFailure(e);
                }
                Log.i(TAG, "Encoder " + name + " " + mime + " " + w + "x" + h + "@" + f
                        + " variant " + variant);
                CodecEncoder encoder = new CodecEncoder(codec, muxer, surface, w, h, f);
                encoder.codecName = name;
                encoder.codecKind = MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime) ? "H.264" : "H.265";
                if (format.containsKey(MediaFormat.KEY_PROFILE)) {
                    encoder.codecKind += " " + profileName(mime, format.getInteger(MediaFormat.KEY_PROFILE));
                }
                encoder.bitrateBps = format.getInteger(MediaFormat.KEY_BIT_RATE);
                encoder.requestedBps = bitrate(w, h, f, bitrateBps);
                return encoder;
            }
        }
        if (!attempted) {
            log.add(name + ": no supported size");
        }
        return null;
    }

    /** Служебное исключение: пробрасывается из подбора и превращается в OutputException. */
    private static final class OutputFailure extends RuntimeException {
        OutputFailure(Throwable cause) {
            super(cause);
        }
    }

    private static void release(MediaCodec codec) {
        if (codec == null) {
            return;
        }
        try {
            codec.release();
        } catch (Exception ignored) {
            // уже освобождён
        }
    }

    /**
     * Варианты настроек. 0: полные (повтор кадра, ограничение частоты); 1: минимальные, без
     * необязательных ключей, которые некоторые кодировщики не принимают; 2: с явным профилем и
     * уровнем H.264, их иногда требуют кодировщики ТВ-приставок.
     */
    private static MediaFormat buildFormat(String mime, int w, int h, int fps, int customBps, int variant,
                                           MediaCodecInfo.CodecCapabilities caps,
                                           MediaCodecInfo.VideoCapabilities video) {
        MediaFormat format = MediaFormat.createVideoFormat(mime, w, h);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        int bitrate = bitrate(w, h, fps, customBps);
        if (video != null) {
            bitrate = video.getBitrateRange().clamp(bitrate);
        }
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        boolean avc = MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime);
        // Если экран не меняется, кодек сам повторяет прошлый кадр, и длина видео не «съедается».
        boolean repeat = variant == 0 || (avc && (variant == 1 || variant == 3));
        boolean maxFps = variant == 0 || (avc && variant == 1);
        if (repeat) {
            format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / fps);
        }
        if (maxFps) {
            format.setFloat("max-fps-to-encoder", fps);
        }
        if (avc && (variant == 0 || variant == 3)) {
            // Без явного профиля многие кодировщики (особенно на ТВ) берут Baseline: при том же
            // битрейте он заметно хуже по качеству, чем High.
            int[] profileLevel = bestAvcProfile(caps);
            if (profileLevel != null) {
                format.setInteger(MediaFormat.KEY_PROFILE, profileLevel[0]);
                format.setInteger(MediaFormat.KEY_LEVEL, profileLevel[1]);
            }
        }
        if (variant == 0) {
            // Переменный битрейт на экранном видео даёт лучшую картинку при том же среднем.
            MediaCodecInfo.EncoderCapabilities enc = caps.getEncoderCapabilities();
            if (enc != null && enc.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
                format.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            }
        }
        return format;
    }

    private static String profileName(String mime, int profile) {
        if (MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime)) {
            if (profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh) {
                return "High";
            }
            if (profile == MediaCodecInfo.CodecProfileLevel.AVCProfileMain) {
                return "Main";
            }
            if (profile == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline) {
                return "Baseline";
            }
        }
        return String.valueOf(profile);
    }

    private static int[] bestAvcProfile(MediaCodecInfo.CodecCapabilities caps) {
        int[] preferred = {
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                MediaCodecInfo.CodecProfileLevel.AVCProfileMain,
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline};
        for (int profile : preferred) {
            int level = 0;
            for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                if (pl.profile == profile) {
                    level = Math.max(level, pl.level);
                }
            }
            if (level > 0) {
                return new int[]{profile, level};
            }
        }
        return null;
    }

    // ----------------------------------------------------------------- работа

    @Override
    Surface getInputSurface() {
        return inputSurface;
    }

    @Override
    boolean attachAudio(AudioCapture capture) {
        if (drainThread != null) {
            return false;
        }
        audio = capture;
        audioExpected = true;
        capture.setSink(this);
        return true;
    }

    @Override
    boolean hasAudio() {
        return audio != null && audioExpected;
    }

    @Override
    void start() {
        // Кодек уже запущен при подборе (см. tryEncoder).
        drainThread = new Thread(this::drainLoop, "encoder-drain");
        drainThread.start();
        if (audio != null) {
            audio.start();
        }
    }

    @Override
    void setPaused(boolean pause) {
        Bundle params = new Bundle();
        params.putInt(MediaCodec.PARAMETER_KEY_SUSPEND, pause ? 1 : 0);
        codec.setParameters(params);
        long now = System.nanoTime() / 1000;
        synchronized (pauses) {
            if (pause) {
                pauseStartUs = now;
            } else if (pauseStartUs >= 0) {
                pauses.add(new long[]{pauseStartUs, now});
                pauseStartUs = -1;
            }
        }
        suspended = pause;
    }

    /** Попадает ли время в паузу (в том числе в ещё не закончившуюся). */
    private boolean inPause(long ptsUs) {
        synchronized (pauses) {
            if (pauseStartUs >= 0 && ptsUs >= pauseStartUs) {
                return true;
            }
            for (long[] p : pauses) {
                if (ptsUs >= p[0] && ptsUs < p[1]) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Сколько микросекунд паузы прошло до этого кадра: столько вычитаем из его времени. */
    private long pausedBefore(long ptsUs) {
        long total = 0;
        synchronized (pauses) {
            for (long[] p : pauses) {
                if (p[1] <= ptsUs) {
                    total += p[1] - p[0];
                }
            }
        }
        return total;
    }

    @Override
    boolean stop() {
        if (audio != null) {
            // Звук закрываем первым: его последние пакеты должны попасть в файл до остановки muxer.
            audio.stop();
        }
        if (suspended) {
            // Остановленный на паузе кодировщик может не выдать конец потока.
            try {
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_SUSPEND, 0);
                codec.setParameters(params);
            } catch (Exception e) {
                Log.w(TAG, "resume before stop failed", e);
            }
        }
        try {
            codec.signalEndOfInputStream();
        } catch (Exception e) {
            Log.w(TAG, "signalEndOfInputStream failed", e);
        }
        stopDeadlineNs = System.nanoTime() + 4_000_000_000L;
        if (drainThread != null) {
            try {
                drainThread.join(7000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } else {
            releaseAll();
        }
        return wroteSamples && failure == null;
    }

    @Override
    void abort() {
        if (drainThread == null) {
            if (audio != null) {
                audio.release();
            }
            releaseAll();
        } else {
            stop();
        }
    }

    @Override
    Exception getFailure() {
        return failure;
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (true) {
                if (audioExpected && !muxerStarted) {
                    checkAudioTimeout();
                }
                int index = codec.dequeueOutputBuffer(info, 10_000);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    long deadline = stopDeadlineNs;
                    if (deadline != 0 && System.nanoTime() > deadline) {
                        Log.w(TAG, "EOS did not arrive in time");
                        break;
                    }
                } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized (muxLock) {
                        if (trackIndex >= 0) {
                            throw new IllegalStateException("Output format changed twice");
                        }
                        trackIndex = muxer.addTrack(codec.getOutputFormat());
                        videoFormatAtNs = System.nanoTime();
                        tryStartMuxer();
                    }
                } else if (index >= 0) {
                    ByteBuffer data = codec.getOutputBuffer(index);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        info.size = 0;
                    }
                    if (data != null && info.size > 0 && trackIndex >= 0) {
                        writeVideo(data, info);
                    }
                    codec.releaseOutputBuffer(index, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break;
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "drain failed", e);
            failure = e;
        } finally {
            releaseAll();
        }
    }

    /** Пересчитывает время кадра в файловое (с нуля, без пауз) и записывает или откладывает. */
    private void writeVideo(ByteBuffer data, MediaCodec.BufferInfo info) {
        synchronized (muxLock) {
            if (closed) {
                return;
            }
            long source = info.presentationTimeUs;
            boolean first = firstPtsUs < 0;
            if (first) {
                firstPtsUs = source;
            }
            long pts = source - firstPtsUs - pausedBefore(source);
            // Время в файле не должно идти назад, даже если пара кадров «просочилась» на паузе.
            pts = Math.max(pts, lastPtsUs);
            lastPtsUs = pts;
            data.position(info.offset);
            data.limit(info.offset + info.size);
            if (muxerStarted) {
                // Обычный путь: пишем прямо из буфера кодека, без копии.
                info.presentationTimeUs = pts;
                muxer.writeSampleData(trackIndex, data, info);
            } else {
                // Muxer ждёт звуковую дорожку: кадры копируем и отдаём ему позже.
                byte[] copy = new byte[info.size];
                data.get(copy);
                emit(new Sample(false, copy, pts, info.flags));
            }
            wroteSamples = true;
            if (first) {
                // Теперь известно, от какого момента считать время, и звук можно разместить.
                for (Sample s : waitingForOrigin) {
                    placeAudio(s);
                }
                waitingForOrigin.clear();
            }
        }
    }

    /** Пишет пакет сразу, если muxer уже запущен, иначе откладывает до запуска. Под muxLock. */
    private void emit(Sample sample) {
        if (closed) {
            return;
        }
        if (!muxerStarted) {
            if (waiting.size() < 4000) {
                waiting.add(sample);
            }
            return;
        }
        write(sample);
    }

    private void write(Sample sample) {
        int track = sample.isAudio ? audioTrack : trackIndex;
        if (track < 0) {
            return;
        }
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        bi.set(0, sample.data.length, sample.ptsUs, sample.flags);
        try {
            muxer.writeSampleData(track, ByteBuffer.wrap(sample.data), bi);
        } catch (RuntimeException e) {
            Log.w(TAG, "writeSampleData failed", e);
            if (!sample.isAudio && failure == null) {
                failure = e;
            }
        }
    }

    /** Стартует muxer, когда есть все ожидаемые дорожки. Вызывать под muxLock. */
    private void tryStartMuxer() {
        if (muxerStarted || closed || trackIndex < 0) {
            return;
        }
        if (audioExpected && audioTrack < 0) {
            return;
        }
        muxer.start();
        muxerStarted = true;
        for (Sample s : waiting) {
            write(s);
        }
        waiting.clear();
    }

    /** Если звук так и не появился, не держим из-за него видео: пишем без звука. */
    private void checkAudioTimeout() {
        synchronized (muxLock) {
            if (!muxerStarted && trackIndex >= 0 && audioExpected && audioTrack < 0
                    && System.nanoTime() - videoFormatAtNs > 3_000_000_000L) {
                Log.w(TAG, "No audio format in time, recording without audio");
                audioExpected = false;
                tryStartMuxer();
            }
        }
    }

    /** Переводит время пакета звука в файловое и ставит в очередь на запись. Под muxLock. */
    private void placeAudio(Sample s) {
        long abs = s.ptsUs;
        if (inPause(abs)) {
            return;
        }
        long pts = abs - firstPtsUs - pausedBefore(abs);
        if (pts < 0) {
            return;
        }
        pts = Math.max(pts, lastAudioPtsUs);
        lastAudioPtsUs = pts;
        s.ptsUs = pts;
        emit(s);
    }

    // ------------------------------------------------- звук (AudioCapture.Sink)

    @Override
    public void onAudioFormat(MediaFormat format) {
        synchronized (muxLock) {
            if (closed || !audioExpected || audioTrack >= 0 || muxerStarted) {
                return;
            }
            try {
                audioTrack = muxer.addTrack(format);
            } catch (RuntimeException e) {
                Log.w(TAG, "Cannot add the audio track", e);
                audioExpected = false;
            }
            tryStartMuxer();
        }
    }

    @Override
    public void onAudioSample(ByteBuffer data, MediaCodec.BufferInfo info) {
        synchronized (muxLock) {
            if (closed || audioTrack < 0) {
                return;
            }
            byte[] copy = new byte[info.size];
            data.get(copy);
            Sample sample = new Sample(true, copy, info.presentationTimeUs, info.flags);
            if (firstPtsUs < 0) {
                if (waitingForOrigin.size() < 2000) {
                    waitingForOrigin.add(sample);
                }
                return;
            }
            placeAudio(sample);
        }
    }

    @Override
    public void onAudioFailed(String reason) {
        Log.w(TAG, "Audio failed: " + reason);
        synchronized (muxLock) {
            if (audioTrack < 0) {
                audioExpected = false;
                tryStartMuxer();
            }
        }
    }

    private synchronized void releaseAll() {
        if (released) {
            return;
        }
        released = true;
        try {
            codec.stop();
        } catch (Exception ignored) {
            // кодек мог быть не запущен
        }
        try {
            codec.release();
        } catch (Exception ignored) {
            // уже освобождён
        }
        synchronized (muxLock) {
            closed = true;
            try {
                if (muxerStarted) {
                    muxer.stop();
                }
            } catch (Exception e) {
                Log.w(TAG, "muxer.stop failed", e);
                if (failure == null) {
                    failure = e;
                }
            }
        }
        try {
            muxer.release();
        } catch (Exception ignored) {
            // уже освобождён
        }
        try {
            inputSurface.release();
        } catch (Exception ignored) {
            // уже освобождена
        }
    }
}
