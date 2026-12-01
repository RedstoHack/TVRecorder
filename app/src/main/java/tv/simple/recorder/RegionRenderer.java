package tv.simple.recorder;

import android.graphics.Bitmap;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Вырезает прямоугольную зону из кадров экрана и рисует её в поверхность кодировщика.
 * <p>
 * Поток кадров: VirtualDisplay → SurfaceTexture (этот класс) → OpenGL → Surface кодировщика.
 * <p>
 * Заодно заменяет в кадре место плавающего значка копией соседнего участка (см.
 * {@link RecorderState#mask}), чтобы значок был виден на экране, но не в видео. Для записи всего экрана зона равна (0, 0, 1, 1).
 */
final class RegionRenderer implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "RegionRenderer";

    /**
     * Вершинный шейдер только передаёт координаты экрана (0..1, ось вверх). Матрицу
     * SurfaceTexture применяет фрагментный шейдер к каждой выборке: так проще брать пиксели
     * в других местах кадра для подмены значка.
     */
    private static final String VERTEX_SHADER =
            "attribute vec4 aPosition;\n"
                    + "attribute vec4 aTexCoord;\n"
                    + "varying vec2 vScreen;\n"
                    + "void main() {\n"
                    + "    gl_Position = aPosition;\n"
                    + "    vScreen = aTexCoord.xy;\n"
                    + "}\n";

    /**
     * Фрагментный шейдер. Внутри прямоугольника uHole (левый, нижний, правый, верхний край, доли
     * экрана, ось вверх) он прячет плавающий значок двумя способами.
     * <ol>
     * <li><b>Точно</b> (uIconMode 1 и 2). Значок полупрозрачный, и его вклад в кадр известен:
     * кадр = значок × прозрачность + фон × (1 − прозрачность). Шейдер решает это для фона и
     * получает настоящую картинку под значком, без подмены. В режиме 1 вычитание делается только
     * там, где два последних снимка значка совпадают (картинка значка как раз менялась).</li>
     * <li><b>Копия</b> (uIconMode 0, запасной способ, когда точный ненадёжен: значок двигают,
     * раскрыт, меняет прозрачность). Вместо значка рисуется копия соседнего участка того же
     * кадра такого же размера (сдвиг uOffset), разница цвета на стыках сглаженно растекается
     * внутрь. uSamp: линии вокруг прямоугольника, по которым сравниваются соседи (левая x,
     * правая x, нижняя y, верхняя y), uEdges: какие стороны можно использовать (0, если
     * прямоугольник упирается в край экрана), uPix: размер кадра в пикселях.</li>
     * </ol>
     * uIconRect: положение и размер значка в долях экрана (ось вниз), uIconA: прозрачность окна.
     */
    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
                    + "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
                    + "precision highp float;\n"
                    + "#define EXACT_OK 1.0\n"
                    + "#else\n"
                    + "precision mediump float;\n"
                    + "#define EXACT_OK 0.0\n"
                    + "#endif\n"
                    + "precision mediump sampler2D;\n"
                    + "varying vec2 vScreen;\n"
                    + "uniform samplerExternalOES sTexture;\n"
                    + "uniform sampler2D sIcon;\n"
                    + "uniform sampler2D sIconPrev;\n"
                    + "uniform mat4 uTexMatrix;\n"
                    + "uniform vec4 uHole;\n"
                    + "uniform vec4 uSamp;\n"
                    + "uniform vec4 uEdges;\n"
                    + "uniform vec2 uOffset;\n"
                    + "uniform vec2 uPix;\n"
                    + "uniform vec4 uIconRect;\n"
                    + "uniform float uIconA;\n"
                    + "uniform float uIconMode;\n"
                    + "vec4 sampleAt(vec2 p) {\n"
                    + "    vec2 c = clamp(p, 0.0, 1.0);\n"
                    + "    return texture2D(sTexture, (uTexMatrix * vec4(c, 0.0, 1.0)).xy);\n"
                    + "}\n"
                    + "vec4 edgeDiff(vec2 q, vec2 along) {\n"
                    + "    vec4 sum = vec4(0.0);\n"
                    + "    for (int k = -1; k <= 1; k++) {\n"
                    + "        vec2 a = q + along * float(k);\n"
                    + "        sum += sampleAt(a) - sampleAt(a + uOffset);\n"
                    + "    }\n"
                    + "    return sum / 3.0;\n"
                    + "}\n"
                    + "vec3 copyFill(vec2 p) {\n"
                    + "    vec2 stepS = vec2(8.0 / uPix.x, 0.0);\n"
                    + "    vec2 stepT = vec2(0.0, 8.0 / uPix.y);\n"
                    + "    vec2 lo = ((p - uHole.xy) * uPix + 1.0) / 16.0;\n"
                    + "    vec2 hi = ((uHole.zw - p) * uPix + 1.0) / 16.0;\n"
                    + "    float wl = uEdges.x / (lo.x * lo.x);\n"
                    + "    float wb = uEdges.y / (lo.y * lo.y);\n"
                    + "    float wr = uEdges.z / (hi.x * hi.x);\n"
                    + "    float wt = uEdges.w / (hi.y * hi.y);\n"
                    + "    vec4 m = edgeDiff(vec2(uSamp.x, p.y), stepT) * wl\n"
                    + "           + edgeDiff(vec2(uSamp.y, p.y), stepT) * wr\n"
                    + "           + edgeDiff(vec2(p.x, uSamp.z), stepS) * wb\n"
                    + "           + edgeDiff(vec2(p.x, uSamp.w), stepS) * wt;\n"
                    + "    m /= max(wl + wr + wb + wt, 0.0001);\n"
                    + "    return clamp(sampleAt(p + uOffset).rgb + m.rgb, 0.0, 1.0);\n"
                    + "}\n"
                    + "void main() {\n"
                    + "    vec2 p = vScreen;\n"
                    + "    if (p.x >= uHole.x && p.x <= uHole.z && p.y >= uHole.y && p.y <= uHole.w) {\n"
                    + "        vec3 color;\n"
                    + "        if (uIconMode > 0.5 && EXACT_OK > 0.5) {\n"
                    + "            vec2 q = (vec2(p.x, 1.0 - p.y) - uIconRect.xy) / uIconRect.zw;\n"
                    + "            if (q.x < 0.0 || q.x > 1.0 || q.y < 0.0 || q.y > 1.0) {\n"
                    + "                color = sampleAt(p).rgb;\n"
                    + "            } else {\n"
                    + "                vec4 ic = texture2D(sIcon, q);\n"
                    + "                float a = ic.a * uIconA;\n"
                    + "                bool ok = a < 0.9;\n"
                    + "                if (ok && uIconMode < 1.5) {\n"
                    + "                    vec4 old = texture2D(sIconPrev, q);\n"
                    + "                    vec4 d = abs(old - ic);\n"
                    + "                    ok = max(max(d.r, d.g), max(d.b, d.a)) < 0.02;\n"
                    + "                }\n"
                    + "                if (ok) {\n"
                    + "                    color = clamp((sampleAt(p).rgb - ic.rgb * uIconA) / (1.0 - a), 0.0, 1.0);\n"
                    + "                } else {\n"
                    + "                    color = copyFill(p);\n"
                    + "                }\n"
                    + "            }\n"
                    + "        } else {\n"
                    + "            color = copyFill(p);\n"
                    + "        }\n"
                    + "        gl_FragColor = vec4(color, 1.0);\n"
                    + "    } else {\n"
                    + "        gl_FragColor = sampleAt(p);\n"
                    + "    }\n"
                    + "}\n";

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    /**
     * Сколько после смены картинки значка кадр может ещё показывать прежнюю: от изменения до
     * кадра в записи проходит несколько обновлений экрана.
     */
    private static final long CONTENT_LATENCY_NS = 80_000_000L;

    private final Surface encoderSurface;
    private final int outWidth;
    private final int outHeight;
    private final int srcWidth;
    private final int srcHeight;
    private final RectF zone;
    private final boolean exact;

    private HandlerThread thread;
    private Handler handler;
    private volatile Throwable initError;
    private volatile boolean released;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

    private int program;
    private int textureId;
    private int aPosition;
    private int aTexCoord;
    private int uTexMatrix;
    private int uHole;
    private int uSamp;
    private int uEdges;
    private int uOffset;
    private int uPix;
    private int uIconRect;
    private int uIconA;
    private int uIconMode;
    private int iconTex;
    private int iconPrevTex;
    private long iconVersion = -1;
    private boolean iconReady;
    private boolean prevReady;
    private FloatBuffer vertexBuffer;
    private FloatBuffer texBuffer;
    private SurfaceTexture surfaceTexture;
    private Surface inputSurface;
    private final float[] texMatrix = new float[16];
    /** Сколько кадров нарисовано и в скольких из них значок закрывался подменой. */
    private volatile long framesTotal;
    private volatile long framesHidden;

    /**
     * @param encoderSurface поверхность кодировщика, куда рисуем вырезанную зону
     * @param outWidth       ширина видео
     * @param outHeight      высота видео
     * @param srcWidth       ширина экрана, который снимает VirtualDisplay
     * @param srcHeight      высота экрана
     * @param zone           зона в долях экрана (0..1), начало координат слева сверху
     * @param exact          скрывать значок точным вычитанием (иначе только копией соседнего участка)
     */
    RegionRenderer(Surface encoderSurface, int outWidth, int outHeight,
                   int srcWidth, int srcHeight, RectF zone, boolean exact) {
        this.exact = exact;
        this.encoderSurface = encoderSurface;
        this.outWidth = outWidth;
        this.outHeight = outHeight;
        this.srcWidth = srcWidth;
        this.srcHeight = srcHeight;
        this.zone = new RectF(zone);
    }

    /** Запускает поток OpenGL и возвращает поверхность, на которую нужно снимать экран. */
    Surface start() throws IOException, InterruptedException {
        thread = new HandlerThread("region-renderer");
        thread.start();
        handler = new Handler(thread.getLooper());
        final CountDownLatch latch = new CountDownLatch(1);
        handler.post(() -> {
            try {
                init();
            } catch (Throwable t) {
                initError = t;
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(5, TimeUnit.SECONDS)) {
            release();
            throw new IOException("OpenGL init timed out");
        }
        if (initError != null) {
            Throwable cause = initError;
            release();
            throw new IOException("OpenGL init failed: " + cause.getMessage(), cause);
        }
        return inputSurface;
    }

    /** Останавливает отрисовку и освобождает OpenGL. Можно вызывать повторно. */
    void release() {
        if (thread == null) {
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        try {
            handler.post(() -> {
                try {
                    released = true;
                    teardown();
                } finally {
                    latch.countDown();
                }
            });
            latch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            Log.w(TAG, "release failed", e);
        }
        thread.quitSafely();
        thread = null;
        handler = null;
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        // Вызывается уже в потоке OpenGL: слушатель зарегистрирован с нашим Handler.
        if (released) {
            return;
        }
        try {
            drawFrame();
        } catch (RuntimeException e) {
            Log.e(TAG, "drawFrame failed", e);
        }
    }

    // ---------------- Всё ниже выполняется в потоке OpenGL ----------------

    private void init() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new RuntimeException("No EGL display");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new RuntimeException("eglInitialize failed");
        }

        int[] configAttribs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
                || numConfigs[0] <= 0) {
            throw new RuntimeException("No suitable EGL config");
        }

        int[] contextAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                contextAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new RuntimeException("eglCreateContext failed");
        }

        int[] surfaceAttribs = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderSurface,
                surfaceAttribs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            throw new RuntimeException("eglCreateWindowSurface failed");
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new RuntimeException("eglMakeCurrent failed");
        }

        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        aPosition = GLES20.glGetAttribLocation(program, "aPosition");
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uHole = GLES20.glGetUniformLocation(program, "uHole");
        uSamp = GLES20.glGetUniformLocation(program, "uSamp");
        uEdges = GLES20.glGetUniformLocation(program, "uEdges");
        uOffset = GLES20.glGetUniformLocation(program, "uOffset");
        uPix = GLES20.glGetUniformLocation(program, "uPix");
        uIconRect = GLES20.glGetUniformLocation(program, "uIconRect");
        uIconA = GLES20.glGetUniformLocation(program, "uIconA");
        uIconMode = GLES20.glGetUniformLocation(program, "uIconMode");
        GLES20.glUseProgram(program);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "sIcon"), 1);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "sIconPrev"), 2);
        int[] iconTextures = new int[2];
        GLES20.glGenTextures(2, iconTextures, 0);
        iconTex = iconTextures[0];
        iconPrevTex = iconTextures[1];
        initIconTexture(GLES20.GL_TEXTURE1, iconTex);
        initIconTexture(GLES20.GL_TEXTURE2, iconPrevTex);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);

        // Координаты текстуры: начало слева снизу, поэтому по вертикали зона переворачивается.
        float sMin = zone.left;
        float sMax = zone.right;
        float tMin = 1f - zone.bottom;
        float tMax = 1f - zone.top;
        float[] vertices = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
        float[] texCoords = {sMin, tMin, sMax, tMin, sMin, tMax, sMax, tMax};
        vertexBuffer = toBuffer(vertices);
        texBuffer = toBuffer(texCoords);

        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        textureId = textures[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        surfaceTexture = new SurfaceTexture(textureId);
        surfaceTexture.setDefaultBufferSize(srcWidth, srcHeight);
        surfaceTexture.setOnFrameAvailableListener(this, handler);
        inputSurface = new Surface(surfaceTexture);
    }

    private void drawFrame() {
        surfaceTexture.updateTexImage();
        surfaceTexture.getTransformMatrix(texMatrix);
        long timestampNs = surfaceTexture.getTimestamp();

        GLES20.glViewport(0, 0, outWidth, outHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
        boolean hidden = applyMask();
        applyIcon(timestampNs);
        framesTotal++;
        if (hidden) {
            framesHidden++;
        }

        GLES20.glEnableVertexAttribArray(aPosition);
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 8, vertexBuffer);
        GLES20.glEnableVertexAttribArray(aTexCoord);
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 8, texBuffer);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPosition);
        GLES20.glDisableVertexAttribArray(aTexCoord);

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, timestampNs);
        EGL14.eglSwapBuffers(eglDisplay, eglSurface);
    }

    private static void initIconTexture(int unit, int texture) {
        GLES20.glActiveTexture(unit);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        // Пустая текстура 1×1, чтобы она всегда была «полной».
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE, ByteBuffer.allocateDirect(4));
    }

    /**
     * Выбирает способ скрытия значка для этого кадра и передаёт шейдеру снимок значка.
     * Точный способ включается, только когда по времени кадра значок точно такой, как на снимке:
     * не двигается, не раскрыт, не меняет прозрачность и картинка уже устоялась.
     */
    private void applyIcon(long frameNs) {
        float mode = 0f;
        RecorderState.IconFrame f = exact ? RecorderState.icon : null;
        if (f != null && f.bitmap != null && f.screenW > 0 && f.screenH > 0) {
            if (f.version != iconVersion) {
                uploadIcon(f);
            }
            if (iconReady && frameNs >= f.hardUnsafeUntilNs) {
                if (frameNs >= f.contentChangedNs + CONTENT_LATENCY_NS) {
                    mode = 2f;
                } else if (prevReady) {
                    // Кадр мог быть снят и до, и после смены картинки значка.
                    mode = 1f;
                }
            }
            if (mode > 0f) {
                GLES20.glUniform4f(uIconRect, f.x / (float) f.screenW, f.y / (float) f.screenH,
                        f.bitmap.getWidth() / (float) f.screenW,
                        f.bitmap.getHeight() / (float) f.screenH);
                GLES20.glUniform1f(uIconA, f.alpha);
            }
        }
        GLES20.glUniform1f(uIconMode, mode);
    }

    private void uploadIcon(RecorderState.IconFrame f) {
        iconVersion = f.version;
        iconReady = false;
        prevReady = false;
        try {
            iconReady = uploadBitmap(GLES20.GL_TEXTURE1, iconTex, f.bitmap);
            Bitmap prev = f.previous;
            if (iconReady && prev != null && prev.getWidth() == f.bitmap.getWidth()
                    && prev.getHeight() == f.bitmap.getHeight()) {
                prevReady = uploadBitmap(GLES20.GL_TEXTURE2, iconPrevTex, prev);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot upload the icon texture", e);
            iconReady = false;
            prevReady = false;
        } finally {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        }
    }

    /** Заливает premultiplied-пиксели Bitmap как есть (RGBA, байты по порядку). */
    private static boolean uploadBitmap(int unit, int texture, Bitmap bitmap) {
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        ByteBuffer buffer = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder());
        bitmap.copyPixelsToBuffer(buffer);
        buffer.rewind();
        GLES20.glActiveTexture(unit);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE, buffer);
        return GLES20.glGetError() == GLES20.GL_NO_ERROR;
    }

    /**
     * Передаёт шейдеру прямоугольник значка из {@link RecorderState#mask} и выбирает, откуда
     * копировать картинку. Без значка прямоугольник «пустой» (левый край правее правого), и
     * шейдер ничего не подменяет.
     */
    private boolean applyMask() {
        GLES20.glUniform2f(uPix, Math.max(1, srcWidth), Math.max(1, srcHeight));
        float[] m = RecorderState.mask;
        if (m == null || m.length < 4 || m[2] <= m[0] || m[3] <= m[1]) {
            GLES20.glUniform4f(uHole, 1f, 1f, 0f, 0f);
            GLES20.glUniform4f(uSamp, 0f, 0f, 0f, 0f);
            GLES20.glUniform4f(uEdges, 0f, 0f, 0f, 0f);
            GLES20.glUniform2f(uOffset, 0f, 0f);
            return false;
        }
        // Экранные доли: ось y вниз. В шейдере ось y вверх, как у текстуры.
        float left = m[0];
        float right = m[2];
        float bottom = 1f - m[3];
        float top = 1f - m[1];

        // Сравниваем пиксели на два пикселя за краем прямоугольника.
        float epsX = 2f / Math.max(1, srcWidth);
        float epsY = 2f / Math.max(1, srcHeight);
        float xl = left - epsX;
        float xr = right + epsX;
        float yb = bottom - epsY;
        float yt = top + epsY;
        // Если прямоугольник упирается в край экрана, с этой стороны брать нечего.
        float onL = xl >= 0f ? 1f : 0f;
        float onR = xr <= 1f ? 1f : 0f;
        float onB = yb >= 0f ? 1f : 0f;
        float onT = yt <= 1f ? 1f : 0f;
        xl = Math.max(0f, xl);
        xr = Math.min(1f, xr);
        yb = Math.max(0f, yb);
        yt = Math.min(1f, yt);

        // Копируем соседний участок такого же размера: ближайший по вертикали (он больше похож
        // на закрытое место), в сторону центра экрана; если не помещается, по горизонтали.
        float shiftX = right - left + 2f * epsX;
        float shiftY = top - bottom + 2f * epsY;
        boolean upFits = top + shiftY + epsY <= 1f;
        boolean downFits = bottom - shiftY - epsY >= 0f;
        boolean rightFits = right + shiftX + epsX <= 1f;
        boolean leftFits = left - shiftX - epsX >= 0f;
        boolean upperHalf = top + bottom > 1f;
        boolean leftHalf = left + right < 1f;
        float ox = 0f;
        float oy = 0f;
        if (upperHalf ? downFits : upFits) {
            oy = upperHalf ? -shiftY : shiftY;
        } else if (upperHalf ? upFits : downFits) {
            oy = upperHalf ? shiftY : -shiftY;
        } else if (leftHalf ? rightFits : leftFits) {
            ox = leftHalf ? shiftX : -shiftX;
        } else if (leftHalf ? leftFits : rightFits) {
            ox = leftHalf ? -shiftX : shiftX;
        } else {
            // Ничего не помещается (значок огромный): берём край кадра, это крайний случай.
            oy = upperHalf ? -shiftY : shiftY;
        }

        GLES20.glUniform4f(uHole, left, bottom, right, top);
        GLES20.glUniform4f(uSamp, xl, xr, yb, yt);
        GLES20.glUniform4f(uEdges, onL, onB, onR, onT);
        GLES20.glUniform2f(uOffset, ox, oy);
        return true;
    }

    /** Сколько кадров нарисовано (для сообщения после записи). */
    long totalFrames() {
        return framesTotal;
    }

    /** В скольких кадрах место значка было заменено. */
    long hiddenFrames() {
        return framesHidden;
    }

    private void teardown() {
        if (surfaceTexture != null) {
            surfaceTexture.setOnFrameAvailableListener(null);
            surfaceTexture.release();
            surfaceTexture = null;
        }
        if (inputSurface != null) {
            inputSurface.release();
            inputSurface = null;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
            }
            EGL14.eglReleaseThread();
            EGL14.eglTerminate(eglDisplay);
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglSurface = EGL14.EGL_NO_SURFACE;
    }

    private static FloatBuffer toBuffer(float[] data) {
        FloatBuffer buffer = ByteBuffer.allocateDirect(data.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        buffer.put(data);
        buffer.position(0);
        return buffer;
    }

    private static int createProgram(String vertexSource, String fragmentSource) {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        int[] status = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
        if (status[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            throw new RuntimeException("Program link failed: " + log);
        }
        return program;
    }

    private static int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new RuntimeException("Shader compile failed: " + log);
        }
        return shader;
    }
}
