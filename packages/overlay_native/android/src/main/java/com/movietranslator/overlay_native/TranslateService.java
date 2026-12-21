package com.movietranslator.overlay_native;

import android.annotation.TargetApi;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.UiModeManager;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** خدمة الترجمة اللحظية: التقاط صوت الفيلم + التعرف + الترجمة + التراكب الآمن للتلفاز + حفظ SRT بالخلفية. */
@TargetApi(Build.VERSION_CODES.Q)
public class TranslateService extends Service {

    private MediaProjection projection;
    private WindowManager wm;
    private TextView subView;
    private WindowManager.LayoutParams subParams;
    private TextView iconView;
    private Translator translator;

    private Uri srtUri;
    private File srtFallbackFile;
    private OutputStream srtStream;
    private BufferedWriter srtWriter;
    private final Object srtLock = new Object();
    private ExecutorService srtExecutor;
    private int segIndex = 0;

    private final AtomicBoolean stopFlag = new AtomicBoolean(false);
    private boolean closed = false;

    private final Runnable hideRunnable = new Runnable() {
        @Override
        public void run() {
            if (subView != null) subView.setVisibility(View.INVISIBLE);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "STOP".equals(intent.getAction())) {
            shutdown();
            return START_NOT_STICKY;
        }
        if (Bridge.running || intent == null) return START_NOT_STICKY;

        Bridge.running = true;
        Bridge.paused = false;
        Bridge.silenceWarning = false;
        Bridge.lastError = "";
        Bridge.lastText = "";
        Bridge.isTv = detectTv();
        stopFlag.set(false);
        closed = false;
        segIndex = 0;
        srtExecutor = Executors.newSingleThreadExecutor();

        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                throw new IllegalStateException("التقاط صوت الفيلم يحتاج أندرويد 10 أو أحدث");
            }
            startInForeground();
            int resultCode = intent.getIntExtra("resultCode", 0);
            Intent data = intent.getParcelableExtra("data");
            if (data == null) throw new IllegalStateException("لم يصل إذن تسجيل الصوت");
            final String src = intent.getStringExtra("src") == null ? "en" : intent.getStringExtra("src");
            final String tgt = intent.getStringExtra("tgt") == null ? "ar" : intent.getStringExtra("tgt");
            final String movie = intent.getStringExtra("movie") == null ? "" : intent.getStringExtra("movie");

            MediaProjectionManager mpm =
                    (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            MediaProjection proj = mpm.getMediaProjection(resultCode, data);
            if (proj == null) {
                throw new IllegalStateException("فشل تفعيل إذن التقاط الصوت. أعد المحاولة.");
            }
            projection = proj;
            proj.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    Bridge.MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            shutdown();
                        }
                    });
                }
            }, Bridge.MAIN);

            setupOverlay();
            Bridge.onStyleChanged = new Runnable() {
                @Override
                public void run() {
                    applyStyle();
                }
            };
            new Thread(new Runnable() {
                @Override
                public void run() {
                    runPipeline(src, tgt, movie);
                }
            }, "SubtitlePipeline").start();
        } catch (Throwable e) {
            Bridge.lastError = e.getMessage() == null ? e.toString() : e.getMessage();
            shutdown();
        }
        return START_NOT_STICKY;
    }

    private boolean detectTv() {
        try {
            UiModeManager um = (UiModeManager) getSystemService(UI_MODE_SERVICE);
            return um != null && um.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION;
        } catch (Exception ignored) {
            return false;
        }
    }

    // ---------------------------------------------------------------- إشعار الخدمة

    private void startInForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(
                    new NotificationChannel("tr", "الترجمة", NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent stopPi = PendingIntent.getService(
                this, 1,
                new Intent(this, TranslateService.class).setAction("STOP"),
                PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "tr")
                .setContentTitle("مترجم الأفلام شغال")
                .setContentText("اضغط إيقاف للإنهاء وحفظ الملف")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .addAction(new Notification.Action.Builder(0, "إيقاف", stopPi).build())
                .build();
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
    }

    // ---------------------------------------------------------------- الطبقة العائمة

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private void setupOverlay() {
        final WindowManager w = (WindowManager) getSystemService(WINDOW_SERVICE);
        wm = w;
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();

        // نص الترجمة مع هوامش آمنة للتلفاز (Overscan Safe Area)
        TextView sub = new TextView(this);
        sub.setGravity(Gravity.CENTER);
        int padH = Bridge.isTv ? dp(28) : dp(12);
        int padV = Bridge.isTv ? dp(8) : dp(6);
        sub.setPadding(padH, padV, padH, padV);
        sub.setMaxLines(Bridge.isTv ? 2 : 3);
        sub.setText("جاري تجهيز الترجمة...");
        WindowManager.LayoutParams sp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        sp.gravity = Gravity.TOP | Gravity.START;
        subView = sub;
        subParams = sp;
        w.addView(sub, sp);

        // الأيقونة العائمة تُعرض على الهواتف فقط (الشاشات تستخدم الريموت وإيقاف الإشعار/التطبيق)
        if (!Bridge.isTv) {
            TextView icon = new TextView(this);
            icon.setGravity(Gravity.CENTER);
            icon.setTextSize(22f);
            icon.setText("🎬");
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(Color.parseColor("#6366F1"));
            icon.setBackground(bg);
            int size = dp(52);
            final WindowManager.LayoutParams ip = new WindowManager.LayoutParams(
                    size, size,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT);
            ip.gravity = Gravity.TOP | Gravity.START;
            ip.x = dm.widthPixels - size - dp(8);
            ip.y = dp(160);
            iconView = icon;

            icon.setOnTouchListener(new View.OnTouchListener() {
                int startX = 0;
                int startY = 0;
                float touchX = 0f;
                float touchY = 0f;
                boolean moved = false;
                long downAt = 0L;

                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            startX = ip.x;
                            startY = ip.y;
                            touchX = e.getRawX();
                            touchY = e.getRawY();
                            moved = false;
                            downAt = System.currentTimeMillis();
                            break;
                        case MotionEvent.ACTION_MOVE: {
                            int dx = (int) (e.getRawX() - touchX);
                            int dy = (int) (e.getRawY() - touchY);
                            if (Math.abs(dx) > 12 || Math.abs(dy) > 12) moved = true;
                            if (moved) {
                                ip.x = startX + dx;
                                ip.y = startY + dy;
                                try {
                                    w.updateViewLayout(v, ip);
                                } catch (Exception ignored) {
                                }
                            }
                            break;
                        }
                        case MotionEvent.ACTION_UP:
                            if (!moved) {
                                if (System.currentTimeMillis() - downAt > 800) {
                                    shutdown();
                                } else {
                                    togglePause();
                                }
                            }
                            break;
                        default:
                            break;
                    }
                    return true;
                }
            });
            w.addView(icon, ip);
        }
        applyStyle();
    }

    private void togglePause() {
        Bridge.paused = !Bridge.paused;
        if (iconView != null) iconView.setText(Bridge.paused ? "⏸" : "🎬");
    }

    private void applyStyle() {
        TextView sub = subView;
        WindowManager.LayoutParams sp = subParams;
        if (sub == null || sp == null) return;
        float fontSize = (float) Bridge.fontSize;
        if (Bridge.isTv && fontSize < 24f) {
            fontSize = 24f;
        }
        sub.setTextSize(fontSize);
        sub.setTextColor(Bridge.textColor);
        sub.setBackgroundColor(Bridge.bgColor);
        sub.setShadowLayer(Bridge.isTv ? 6f : 4f, 0f, 1f, Color.BLACK);
        sub.setTextDirection(Bridge.rtl ? View.TEXT_DIRECTION_RTL : View.TEXT_DIRECTION_LTR);
        int h = getResources().getDisplayMetrics().heightPixels;
        int safeBottom = Bridge.isTv ? dp(140) : dp(120);
        sp.y = Math.max(dp(16), (int) (Bridge.verticalPos * (h - safeBottom)));
        try {
            if (wm != null) wm.updateViewLayout(sub, sp);
        } catch (Exception ignored) {
        }
    }

    private void showText(final String t) {
        Bridge.MAIN.post(new Runnable() {
            @Override
            public void run() {
                TextView sub = subView;
                if (sub != null) {
                    sub.setText(t);
                    sub.setVisibility(View.VISIBLE);
                    Bridge.MAIN.removeCallbacks(hideRunnable);
                    Bridge.MAIN.postDelayed(hideRunnable, Math.max(3500L, t.length() * 75L));
                }
            }
        });
    }

    // ---------------------------------------------------------------- الصوت والتعرف والترجمة

    private void runPipeline(String src, String tgt, String movie) {
        Model model = null;
        Recognizer rec = null;
        AudioRecord ar = null;
        try {
            File dir = ModelManager.modelDir(this, src);
            if (dir == null) throw new IllegalStateException("لغة الفيلم غير مدعومة");
            if (!ModelManager.isReady(dir)) {
                throw new IllegalStateException("نموذج اللغة غير مكتمل أو تالف. ارجع وأعد تجهيز النموذج");
            }
            model = new Model(dir.getAbsolutePath());
            rec = new Recognizer(model, 16000.0f);
            rec.setWords(true);
            rec.setMaxAlternatives(0);

            if (!src.equals(tgt)) {
                String s = TranslateLanguage.fromLanguageTag(src);
                String t = TranslateLanguage.fromLanguageTag(tgt);
                if (s != null && t != null) {
                    translator = Translation.getClient(
                            new TranslatorOptions.Builder()
                                    .setSourceLanguage(s)
                                    .setTargetLanguage(t)
                                    .build());
                }
            }

            // إنشاء ملف الترجمة بدون إيقاف الخدمة لو فشل MediaStore على شاشات TV
            openSrtWriterSafe(movie);

            AudioPlaybackCaptureConfiguration cfg =
                    new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(48000)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build();
            int minBuf = AudioRecord.getMinBufferSize(
                    48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf, 48000 * 4);
            ar = new AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufSize)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();
            if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("تعذّر تهيئة التقاط الصوت على هذا الجهاز");
            }
            ar.startRecording();
            showText("جاهز.. شغّل الفيلم");

            short[] buf = new short[9600];   // 100ms ستيريو 48kHz
            short[] mono = new short[1600];  // 100ms مونو 16kHz
            long pausedSamples = 0L;
            boolean wasPaused = false;
            int silentChunks = 0;
            boolean silenceAlertShown = false;

            while (!stopFlag.get()) {
                int n = ar.read(buf, 0, buf.length);
                if (n < 0) throw new IllegalStateException("فشل قراءة الصوت (كود " + n + ")");
                if (n == 0) continue;

                int outLen = (n / 2) / 3;
                long energy = 0L;
                for (int i = 0; i < outLen; i++) {
                    int sum = 0;
                    int b = i * 6;
                    for (int k = 0; k < 6; k++) sum += buf[b + k];
                    short sample = (short) (sum / 6);
                    mono[i] = sample;
                    energy += Math.abs(sample);
                }

                // كاشف صمت لاكتشاف التطبيقات المانعة لالتقاط الصوت بسبب DRM
                if (outLen > 0) {
                    long avgAmp = energy / outLen;
                    if (avgAmp < 15L) {
                        silentChunks++;
                        if (silentChunks >= 100 && !silenceAlertShown && !Bridge.paused) {
                            silenceAlertShown = true;
                            Bridge.silenceWarning = true;
                            showText("لا يصل صوت من المشغل (قد يكون مانع التقاط الصوت بسبب DRM)");
                        }
                    } else {
                        silentChunks = 0;
                        if (silenceAlertShown) {
                            silenceAlertShown = false;
                            Bridge.silenceWarning = false;
                        }
                    }
                }

                if (Bridge.paused) {
                    if (!wasPaused) {
                        wasPaused = true;
                        handleResult(new JSONObject(rec.getFinalResult()), pausedSamples / 16000.0);
                    }
                    pausedSamples += outLen;
                    continue;
                }
                wasPaused = false;
                double offset = pausedSamples / 16000.0;
                if (rec.acceptWaveForm(mono, outLen)) {
                    handleResult(new JSONObject(rec.getResult()), offset);
                }
            }
            handleResult(new JSONObject(rec.getFinalResult()), pausedSamples / 16000.0);
        } catch (Throwable e) {
            if (!stopFlag.get()) {
                Bridge.lastError = e.getMessage() == null ? e.toString() : e.getMessage();
                Bridge.MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        shutdown();
                    }
                });
            }
        } finally {
            try {
                if (ar != null) {
                    ar.stop();
                    ar.release();
                }
            } catch (Exception ignored) {
            }
            try {
                if (rec != null) rec.close();
            } catch (Exception ignored) {
            }
            try {
                if (model != null) model.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void handleResult(JSONObject j, double offset) {
        final String text = j.optString("text", "").trim();
        if (text.isEmpty()) return;
        double start = offset;
        double end = offset + 2.0;
        JSONArray words = j.optJSONArray("result");
        if (words != null && words.length() > 0) {
            start = offset + words.optJSONObject(0).optDouble("start", 0.0);
            end = offset + words.optJSONObject(words.length() - 1).optDouble("end", 0.0);
        }
        segIndex += 1;
        final int idx = segIndex;
        final double s = start;
        final double e = end;
        Translator tr = translator;
        if (tr == null) {
            Bridge.MAIN.post(new Runnable() {
                @Override
                public void run() {
                    onTranslated(idx, s, e, text, text);
                }
            });
        } else {
            tr.translate(text)
                    .addOnSuccessListener(new com.google.android.gms.tasks.OnSuccessListener<String>() {
                        @Override
                        public void onSuccess(String t) {
                            onTranslated(idx, s, e, text, t);
                        }
                    })
                    .addOnFailureListener(new com.google.android.gms.tasks.OnFailureListener() {
                        @Override
                        public void onFailure(Exception ex) {
                            onTranslated(idx, s, e, text, text);
                        }
                    });
        }
    }

    private void onTranslated(int idx, double start, double end, String orig, String text) {
        Bridge.lastText = text;
        boolean both = Bridge.bilingual && translator != null && !orig.equals(text);
        showText(both ? orig + "\n" + text : text);
        appendSrtAsync(idx, start, end, text);
    }

    // ---------------------------------------------------------------- حفظ ملف الترجمة (Append بالخلفية)

    private void openSrtWriterSafe(String movie) {
        String name = movie.replaceAll("[\\\\/:*?\"<>|]", " ").trim();
        if (name.isEmpty()) name = "movie_" + System.currentTimeMillis();
        String fileName = name + ".srt";

        // المحاولة 1: MediaStore.Downloads
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "application/x-subrip");
            values.put(MediaStore.Downloads.RELATIVE_PATH, "Download/MovieTranslator");
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri != null) {
                OutputStream os = getContentResolver().openOutputStream(uri, "wa");
                if (os == null) {
                    os = getContentResolver().openOutputStream(uri, "w");
                }
                if (os != null) {
                    synchronized (srtLock) {
                        srtUri = uri;
                        srtStream = os;
                        srtWriter = new BufferedWriter(new OutputStreamWriter(os, "UTF-8"));
                    }
                    Bridge.savedPath = "Download/MovieTranslator/" + fileName;
                    return;
                }
            }
        } catch (Exception ignored) {
        }

        // المحاولة 2 (احتياطية لشاشات Android TV): مجلد التطبيق الخارجي أو الداخلي
        try {
            File dir = getExternalFilesDir("subtitles");
            if (dir == null) dir = new File(getFilesDir(), "subtitles");
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            File f = new File(dir, fileName);
            OutputStream os = new FileOutputStream(f, true);
            synchronized (srtLock) {
                srtFallbackFile = f;
                srtStream = os;
                srtWriter = new BufferedWriter(new OutputStreamWriter(os, "UTF-8"));
            }
            Bridge.savedPath = f.getAbsolutePath();
        } catch (Exception e) {
            // لا نوقف الترجمة الحية بسبب فشل حفظ ملف الـ SRT فقط
            Bridge.savedPath = "";
        }
    }

    private String ts(double sec) {
        long ms = Math.max(0L, (long) (sec * 1000));
        long h = ms / 3600000;
        long m = (ms / 60000) % 60;
        long s = (ms / 1000) % 60;
        long x = ms % 1000;
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, x);
    }

    private void appendSrtAsync(final int idx, final double start, final double end, final String text) {
        ExecutorService exec = srtExecutor;
        if (exec == null || exec.isShutdown()) return;
        exec.execute(new Runnable() {
            @Override
            public void run() {
                synchronized (srtLock) {
                    if (srtWriter == null) return;
                    try {
                        double safeEnd = end <= start ? start + 1.5 : end;
                        srtWriter.write(String.valueOf(idx));
                        srtWriter.newLine();
                        srtWriter.write(ts(start) + " --> " + ts(safeEnd));
                        srtWriter.newLine();
                        srtWriter.write(text);
                        srtWriter.newLine();
                        srtWriter.newLine();
                        srtWriter.flush();
                    } catch (Exception ignored) {
                    }
                }
            }
        });
    }

    private void closeSrtWriter() {
        ExecutorService exec = srtExecutor;
        srtExecutor = null;
        if (exec != null) {
            exec.shutdown();
        }
        synchronized (srtLock) {
            try {
                if (srtWriter != null) {
                    srtWriter.flush();
                    srtWriter.close();
                }
            } catch (Exception ignored) {
            }
            try {
                if (srtStream != null) {
                    srtStream.close();
                }
            } catch (Exception ignored) {
            }
            srtWriter = null;
            srtStream = null;
            srtUri = null;
            srtFallbackFile = null;
        }
    }

    // ---------------------------------------------------------------- الإنهاء

    private void shutdown() {
        if (closed) return;
        closed = true;
        stopFlag.set(true);
        Bridge.running = false;
        Bridge.paused = false;
        Bridge.silenceWarning = false;
        Bridge.onStyleChanged = null;
        Bridge.MAIN.removeCallbacks(hideRunnable);
        try {
            if (subView != null && wm != null) wm.removeView(subView);
        } catch (Exception ignored) {
        }
        try {
            if (iconView != null && wm != null) wm.removeView(iconView);
        } catch (Exception ignored) {
        }
        subView = null;
        iconView = null;
        try {
            if (translator != null) translator.close();
        } catch (Exception ignored) {
        }
        translator = null;
        try {
            if (projection != null) projection.stop();
        } catch (Exception ignored) {
        }
        projection = null;
        closeSrtWriter();
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        shutdown();
        super.onDestroy();
    }
}
