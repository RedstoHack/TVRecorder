package tv.simple.recorder;

import android.Manifest;
import android.annotation.TargetApi;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

/**
 * Звук для записи: звук устройства (то, что играет в приложениях), микрофон или оба сразу.
 * Источники читаются через AudioRecord, смешиваются в 16-битный стерео PCM и кодируются в AAC.
 * Готовые пакеты уходят в {@link Sink}, то есть в MP4 рядом с видео.
 * <p>
 * Время. Каждый блок PCM получает время по часам, на которых идут и кадры видео
 * ({@link System#nanoTime()}, оно же CLOCK_MONOTONIC). Источники читаются без ожидания и
 * складываются в очереди, а блоки выдаются строго по часам, с небольшой задержкой на запоздавшие
 * данные. Если источник замолчал или отстаёт, блок добивается тишиной, а накопившийся запас
 * отбрасывается: звук не уезжает от картинки даже за часы записи. Паузу вырезает приёмник по
 * времени блока, здесь о паузе ничего не известно.
 */
final class AudioCapture {
    private static final String TAG = "AudioCapture";

    /** Приёмник готовых AAC-пакетов. Вызывается из потока звука. */
    interface Sink {
        void onAudioFormat(MediaFormat format);

        /** Время пакета в микрофонных часах nanoTime/1000, данные нужно скопировать сразу. */
        void onAudioSample(ByteBuffer data, MediaCodec.BufferInfo info);

        void onAudioFailed(String reason);
    }

    private static final int[] RATES = {48000, 44100};
    /** Кадров на один блок AAC. */
    private static final int FRAME = 1024;
    private static final int AAC_BITRATE = 128_000;
    /** Блок выдаётся не раньше, чем через это время после своего конца: данные должны дойти. */
    private static final long HOLD_US = 80_000;
    private static final int POLL_MS = 10;

    private final boolean wantDevice;
    private final boolean wantMic;
    private AudioRecord device;
    private AudioRecord mic;
    private MediaCodec codec;
    private int rate;

    private volatile Sink sink;
    private Thread thread;
    private volatile boolean stopRequested;
    private boolean released;

    private AudioCapture(boolean wantDevice, boolean wantMic) {
        this.wantDevice = wantDevice;
        this.wantMic = wantMic;
    }

    /**
     * Открывает источники и кодировщик, но ещё не запускает. Возвращает null, если звук
     * получить нельзя (нет разрешения, нет источника, не завёлся кодировщик): запись тогда идёт
     * без звука, причины попадают в {@code log}.
     *
     * @param projection нужна для звука устройства (Android 10+), для микрофона не нужна
     * @param mode       один из {@code Prefs.AUDIO_*}
     */
    static AudioCapture create(Context context, MediaProjection projection, String mode,
                               List<String> log) {
        boolean wantDevice = (Prefs.AUDIO_DEVICE.equals(mode) || Prefs.AUDIO_MIXED.equals(mode))
                && Build.VERSION.SDK_INT >= 29 && projection != null;
        boolean wantMic = Prefs.AUDIO_MIC.equals(mode) || Prefs.AUDIO_MIXED.equals(mode);
        if (!wantDevice && !wantMic) {
            log.add("audio: no source for mode " + mode);
            return null;
        }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            log.add("audio: RECORD_AUDIO is not granted");
            return null;
        }
        // Сначала ищем частоту, на которой открываются все нужные источники; если такой нет,
        // берём любую, на которой открылся хотя бы один.
        boolean[] passes = wantDevice && wantMic ? new boolean[]{true, false} : new boolean[]{true};
        for (boolean requireAll : passes) {
            for (int rate : RATES) {
                AudioCapture capture = new AudioCapture(wantDevice, wantMic);
                if (capture.open(projection, rate, requireAll, log)) {
                    return capture;
                }
                capture.release();
            }
        }
        return null;
    }

    private boolean open(MediaProjection projection, int sampleRate, boolean requireAll,
                         List<String> log) {
        try {
            if (wantDevice) {
                try {
                    device = openDevice(projection, sampleRate);
                } catch (Exception e) {
                    Log.w(TAG, "Device audio @" + sampleRate, e);
                    log.add("device audio: " + ScreenEncoder.describe(e));
                    device = null;
                }
            }
            if (wantMic) {
                try {
                    mic = openMic(sampleRate);
                } catch (Exception e) {
                    Log.w(TAG, "Microphone @" + sampleRate, e);
                    log.add("microphone: " + ScreenEncoder.describe(e));
                    mic = null;
                }
            }
            boolean all = (!wantDevice || device != null) && (!wantMic || mic != null);
            if ((requireAll && !all) || (device == null && mic == null)) {
                closeSources();
                return false;
            }
            codec = openCodec(sampleRate);
            rate = sampleRate;
            return true;
        } catch (Exception e) {
            Log.w(TAG, "AAC encoder @" + sampleRate, e);
            log.add("AAC: " + ScreenEncoder.describe(e));
            closeSources();
            closeCodec();
            return false;
        }
    }

    @TargetApi(29)
    private static AudioRecord openDevice(MediaProjection projection, int sampleRate) {
        AudioPlaybackCaptureConfiguration config =
                new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        AudioRecord record = new AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes(sampleRate, AudioFormat.CHANNEL_IN_STEREO, 2))
                .build();
        return checked(record);
    }

    private static AudioRecord openMic(int sampleRate) {
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
        AudioRecord record = new AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes(sampleRate, AudioFormat.CHANNEL_IN_MONO, 1))
                .build();
        return checked(record);
    }

    private static AudioRecord checked(AudioRecord record) {
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            throw new IllegalStateException("AudioRecord is not initialized");
        }
        return record;
    }

    /** Буфер не меньше системного минимума и не меньше полусекунды звука. */
    private static int bufferBytes(int sampleRate, int channelMask, int channels) {
        int min = AudioRecord.getMinBufferSize(sampleRate, channelMask,
                AudioFormat.ENCODING_PCM_16BIT);
        return Math.max(Math.max(min, 0) * 2, sampleRate * channels);
    }

    private static MediaCodec openCodec(int sampleRate) throws java.io.IOException {
        MediaFormat format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME * 4 * 2);
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (RuntimeException e) {
            codec.release();
            throw e;
        }
        return codec;
    }

    void setSink(Sink sink) {
        this.sink = sink;
    }

    /** Запускает чтение и кодирование в отдельном потоке. */
    void start() {
        if (thread != null || released) {
            return;
        }
        try {
            codec.start();
        } catch (Exception e) {
            Log.e(TAG, "AAC encoder did not start", e);
            reportFailure(ScreenEncoder.describe(e));
            return;
        }
        thread = new Thread(this::run, "audio-capture");
        thread.start();
    }

    /** Останавливает запись звука и ждёт, пока последние пакеты уйдут приёмнику. */
    void stop() {
        stopRequested = true;
        Thread t = thread;
        if (t != null) {
            try {
                t.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (t == null) {
            release();
        }
    }

    /** Освобождает всё, если запись так и не началась. Для запущенной то же, что stop(). */
    synchronized void release() {
        if (thread != null) {
            stop();
            return;
        }
        if (released) {
            return;
        }
        released = true;
        closeSources();
        closeCodec();
    }

    private void reportFailure(String reason) {
        Sink s = sink;
        if (s != null) {
            s.onAudioFailed(reason);
        }
    }

    // --------------------------------------------------------------- поток звука

    private void run() {
        try {
            loop();
        } catch (Throwable t) {
            Log.e(TAG, "Audio capture failed", t);
            reportFailure(ScreenEncoder.describe(t));
        } finally {
            closeSources();
            closeCodec();
            released = true;
        }
    }

    private void loop() throws InterruptedException {
        Fifo deviceFifo = device != null ? new Fifo(rate * 2 * 2) : null;
        Fifo micFifo = mic != null ? new Fifo(rate * 2) : null;
        short[] readBuf = new short[rate / 5 * 2];
        short[] deviceBlock = new short[FRAME * 2];
        short[] micBlock = new short[FRAME];
        byte[] pcm = new byte[FRAME * 4];

        if (device != null) {
            device.startRecording();
            if (device.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                Log.w(TAG, "Device audio did not start");
                device.release();
                device = null;
                deviceFifo = null;
            }
        }
        if (mic != null) {
            mic.startRecording();
            if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                Log.w(TAG, "Microphone did not start");
                mic.release();
                mic = null;
                micFifo = null;
            }
        }
        if (device == null && mic == null) {
            throw new IllegalStateException("No audio source started");
        }

        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long t0 = System.nanoTime() / 1000;
        long produced = 0;

        while (!stopRequested) {
            long now = System.nanoTime() / 1000;
            if (device != null) {
                pull(device, deviceFifo, readBuf);
            }
            if (mic != null) {
                pull(mic, micFifo, readBuf);
            }
            while (!stopRequested
                    && t0 + (produced + FRAME) * 1_000_000L / rate + HOLD_US <= now) {
                long pts = t0 + produced * 1_000_000L / rate;
                if (deviceFifo != null) {
                    take(deviceFifo, deviceBlock, FRAME * 2);
                }
                if (micFifo != null) {
                    take(micFifo, micBlock, FRAME);
                }
                mix(deviceFifo != null, micFifo != null, deviceBlock, micBlock, pcm);
                trim(deviceFifo, 2);
                trim(micFifo, 1);
                encode(pcm, pts);
                produced += FRAME;
            }
            drain(info);
            Thread.sleep(POLL_MS);
        }

        // Конец потока: дожидаемся последних пакетов.
        long endPts = t0 + produced * 1_000_000L / rate;
        int index = codec.dequeueInputBuffer(100_000);
        if (index >= 0) {
            codec.queueInputBuffer(index, 0, 0, endPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            long deadline = System.nanoTime() + 1_500_000_000L;
            while (!drain(info) && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
        }
    }

    /** Забирает без ожидания всё, что накопил источник. */
    private static void pull(AudioRecord record, Fifo fifo, short[] buf) {
        for (int i = 0; i < 8; i++) {
            int n = record.read(buf, 0, buf.length, AudioRecord.READ_NON_BLOCKING);
            if (n <= 0) {
                return;
            }
            fifo.put(buf, n);
            if (n < buf.length) {
                return;
            }
        }
    }

    /** Берёт из очереди {@code count} отсчётов, нехватку добивает тишиной. */
    private static void take(Fifo fifo, short[] dst, int count) {
        int got = fifo.take(dst, count);
        if (got < count) {
            Arrays.fill(dst, got, count, (short) 0);
        }
    }

    /**
     * Часы источника чуть расходятся с часами телефона. Если в очереди накопился запас больше
     * четверти секунды, лишнее отбрасывается и остаётся около 100 мс.
     */
    private void trim(Fifo fifo, int channels) {
        if (fifo == null) {
            return;
        }
        int frames = fifo.size() / channels;
        if (frames > rate / 4) {
            fifo.drop((frames - rate / 10) * channels);
        }
    }

    /** Смешивает источники в 16-битный стерео PCM (младший байт первым). */
    private static void mix(boolean hasDevice, boolean hasMic, short[] deviceBlock,
                            short[] micBlock, byte[] pcm) {
        for (int i = 0; i < FRAME; i++) {
            int left = 0;
            int right = 0;
            if (hasDevice) {
                left = deviceBlock[2 * i];
                right = deviceBlock[2 * i + 1];
            }
            if (hasMic) {
                int m = micBlock[i];
                left += m;
                right += m;
            }
            left = clamp16(left);
            right = clamp16(right);
            pcm[4 * i] = (byte) left;
            pcm[4 * i + 1] = (byte) (left >> 8);
            pcm[4 * i + 2] = (byte) right;
            pcm[4 * i + 3] = (byte) (right >> 8);
        }
    }

    private static int clamp16(int v) {
        return Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
    }

    private void encode(byte[] pcm, long ptsUs) {
        int index = codec.dequeueInputBuffer(20_000);
        if (index < 0) {
            // Кодировщик не успевает: этот блок пропускаем, время следующих не собьётся.
            return;
        }
        ByteBuffer in = codec.getInputBuffer(index);
        if (in == null) {
            return;
        }
        in.clear();
        in.put(pcm, 0, pcm.length);
        codec.queueInputBuffer(index, 0, pcm.length, ptsUs, 0);
    }

    /** Отдаёт приёмнику готовые пакеты. true, когда пришёл конец потока. */
    private boolean drain(MediaCodec.BufferInfo info) {
        while (true) {
            int index = codec.dequeueOutputBuffer(info, 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return false;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                Sink s = sink;
                if (s != null) {
                    s.onAudioFormat(codec.getOutputFormat());
                }
                continue;
            }
            if (index < 0) {
                continue;
            }
            boolean end = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                info.size = 0;
            }
            ByteBuffer out = codec.getOutputBuffer(index);
            Sink s = sink;
            if (out != null && info.size > 0 && s != null) {
                out.position(info.offset);
                out.limit(info.offset + info.size);
                s.onAudioSample(out, info);
            }
            codec.releaseOutputBuffer(index, false);
            if (end) {
                return true;
            }
        }
    }

    // ------------------------------------------------------------------ уборка

    private void closeSources() {
        for (AudioRecord record : new AudioRecord[]{device, mic}) {
            if (record == null) {
                continue;
            }
            try {
                if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop();
                }
            } catch (RuntimeException ignored) {
                // уже остановлен
            }
            try {
                record.release();
            } catch (RuntimeException ignored) {
                // уже освобождён
            }
        }
        device = null;
        mic = null;
    }

    private void closeCodec() {
        MediaCodec c = codec;
        codec = null;
        if (c == null) {
            return;
        }
        try {
            c.stop();
        } catch (RuntimeException ignored) {
            // не был запущен
        }
        try {
            c.release();
        } catch (RuntimeException ignored) {
            // уже освобождён
        }
    }

    /** Кольцевая очередь 16-битных отсчётов: при переполнении теряется самое старое. */
    private static final class Fifo {
        private final short[] buf;
        private int head;
        private int size;

        Fifo(int capacity) {
            buf = new short[capacity];
        }

        void put(short[] src, int count) {
            for (int i = 0; i < count; i++) {
                if (size == buf.length) {
                    head = (head + 1) % buf.length;
                    size--;
                }
                buf[(head + size) % buf.length] = src[i];
                size++;
            }
        }

        int take(short[] dst, int count) {
            int n = Math.min(count, size);
            for (int i = 0; i < n; i++) {
                dst[i] = buf[head];
                head = (head + 1) % buf.length;
            }
            size -= n;
            return n;
        }

        void drop(int count) {
            int n = Math.max(0, Math.min(count, size));
            head = (head + n) % buf.length;
            size -= n;
        }

        int size() {
            return size;
        }
    }
}
