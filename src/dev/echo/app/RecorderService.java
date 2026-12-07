package dev.echo.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import com.k2fsa.sherpa.onnx.SpeechSegment;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * 前台录音服务：AudioRecord 常驻采样 → VAD 切有效人声段 → 落 WAV 进数据层。
 *
 * 批量整理不在录音线程里跑：整理挂在「停止录音后」和「打开 App」这两个时机
 * （MainActivity 驱动 Pipeline）。连续录音攒够 8 分钟也会触发一批——
 * 前台服务活着时进程不会被冻，录音期间攒着的段是安全的。
 */
public final class RecorderService extends Service implements Vad.Sink {

    private static final String TAG = "echo-rec";
    private static final String CHANNEL_ID = "echo-recording";
    private static final int NOTIFICATION_ID = 1;
    private static final long BATCH_TRIGGER_MS = 8 * 60_000L;
    /** 常驻聆听的攒批窗口：2 分钟语音即整理一批 */
    private static final long BATCH_TRIGGER_SHORT_MS = 2 * 60_000L;

    public static volatile boolean recording = false;
    public static volatile String status = "空闲";
    public static volatile Listener listener;

    public interface Listener {
        void onStatus(String text);
    }

    private AudioRecord audioRecord;
    private Thread captureThread;
    private volatile boolean running = false;

    private final Vad vad = new Vad(); // 降级用
    private SileroVad sileroVad;
    private Store store;
    private GemmaEngine engine;
    private String sessionId;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        alive = true;
        Notifier.ensureChannels(this);
        createChannel();
        store = Store.get(this);
        engine = GemmaEngine.get();
        ReminderAlarm.scheduleMaintenance(this);
        cleanOldRecordings();
        // 通话链路：通话中让出麦克风（StepOS 自己录），挂断后吸收它的转写
        CallLink.register(this, new CallLink.Callbacks() {
            @Override public void onCallStart() {
                if (running) {
                    running = false;
                    recording = false;
                    vad.finish(RecorderService.this, System.currentTimeMillis());
                    store.endSession();
                }
                // AudioRecord 只由采集线程自己释放；主线程不 join、不 stop，避免卡界面和双重释放
                fg("通话中，回声让麦");
            }
            @Override public void onCallEnd() {
                // 恢复采集由 CallLink 发送 start 动作完成
            }
            @Override public String status() { return status; }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : "start";
        // 只要经 startForegroundService 拉起，5 秒内必须先挂前台通知，否则系统直接杀进程。
        // 所以无条件先挂，再按动作分流（麦克风打不开、时段外暂停都不例外）。
        fg("回声");
        if ("stop".equals(action) || "pause".equals(action)) {
            // pause（快捷磁贴）与 stop 等价：真停采集并停服务，否则麦克风会继续采
            stopCapture();
            return START_NOT_STICKY;
        }
        if ("callIngest".equals(action)) {
            runCallIngestAsync(intent);
            return START_NOT_STICKY;
        }
        if ("digest".equals(action)) {
            // 回顾由前台服务保活跑模型；本来在录音就继续录，跑完不停服
            if (!running && ReminderAlarm.shouldListen(this)) startCapture();
            runDigestAsync();
            return START_NOT_STICKY;
        }
        startCapture();
        return START_STICKY;
    }

    /** 挂前台通知：录音中用 microphone 类型，纯推理用 dataSync 类型（后台拉起时系统才放行） */
    private void fg(String text) {
        Notification notification = buildNotification(text);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification,
                        recording ? android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                                : android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Throwable error) {
            Log.w(TAG, "fg type rejected: " + error);
            try {
                startForeground(NOTIFICATION_ID, notification);
            } catch (Throwable fatal) {
                Log.e(TAG, "startForeground failed", fatal);
                stopSelf();
            }
        }
    }

    private void stopServiceIfIdle() {
        if (!recording && !syncing) {
            stopForeground(true);
            stopSelf();
        }
    }

    /** 通话挂断后的吸收 / 调试注入：su 拷库 + 大模型推理都在这里的服务线程做，绝不碰主线程 */
    private void runCallIngestAsync(Intent intent) {
        if (syncing) return;
        syncing = true;
        long since = intent.getLongExtra("since", 0L);
        String text = intent.getStringExtra("text");
        Thread thread = new Thread(() -> {
            try {
                if (text != null) {
                    CallLink.ingestText(this, "[通话] ", text);
                } else {
                    CallLink.ingest(this, since, null);
                }
            } catch (Throwable error) {
                Log.w(TAG, "call ingest failed", error);
            } finally {
                syncing = false;
                stopServiceIfIdle();
            }
        }, "echo-call");
        thread.start();
    }

    private void startCapture() {
        if (running) return;
        // 聆听时段门：暂停时服务不常驻（否则守夜见「服务还在」就不再拉起，到点永不恢复）
        if (!ReminderAlarm.shouldListen(this)) {
            fg("聆听已暂停（点磁贴或到时段自动恢复）");
            setStatus("聆听已暂停");
            stopServiceIfIdle();
            return;
        }
        int minBuffer = AudioRecord.getMinBufferSize(
                Vad.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int audioSource;
        switch (store.settings().micProfile) {
            case "voice-communication":
                audioSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION; // AEC+NS（借扬声器参考消回声）
                break;
            case "unprocessed":
                audioSource = MediaRecorder.AudioSource.UNPROCESSED;        // 原始麦，不过 DSP 处理
                break;
            default:
                audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION;  // 降噪图，最贴 ASR
                break;
        }
        try {
            audioRecord = new AudioRecord(audioSource,
                    Vad.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    // 缓冲给到约 1 秒：段尾要写盘/算声纹，160ms 的最小缓冲在慢存储上会溢出丢音
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuffer * 4, Vad.FRAME_SAMPLES * 50));
        } catch (Throwable error) {
            setStatus("打不开麦克风：" + error.getMessage());
            stopServiceIfIdle();
            return;
        }
        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            setStatus("麦克风初始化失败");
            try { audioRecord.release(); } catch (Throwable ignored) { }
            audioRecord = null;
            stopServiceIfIdle();
            return;
        }

        running = true;
        recording = true;
        vad.reset();
        if (sileroVad == null) {
            sileroVad = new SileroVad();
            if (!sileroVad.init(this)) sileroVad = null; // 模型不存在则降级
        }
        sessionId = store.startSession().id;
        fg("正在记录");
        setStatus("正在记录");

        captureThread = new Thread(this::captureLoop, "echo-capture");
        captureThread.start();
    }

    // ── 监听节能档位 ──
    private static final long QUIET_SKIP_VAD_MS = 2 * 60_000;     // 2 分钟静默 → 跳 VAD，只查 RMS
    private static final long QUIET_SKIP_ALL_MS = 10 * 60_000;    // 10 分钟极静 → 连 RMS 都跳，只等声音恢复
    private static final double STANDBY_RMS_THRESHOLD = 500.0;    // RMS 超过此值 → 有声音，立即唤醒
    private long lastSpeechAtMs = System.currentTimeMillis();
    private long lastSegmentEndAtMs = 0;
    private static final long MERGE_GAP_MS = 3000; // 间隔 <3s 的段合并
    /** 有积压时，静默多久整理一批 */
    private static final long IDLE_BATCH_MS = 30_000L;
    /** 低于这个电平（dBFS）的段当作「麦克风没收到人声」，正常说话约 -35 ~ -10 */
    private static final float SILENT_DBFS = -45f;
    private static final int SILENT_ALERT_STREAK = 3;
    /** 连续静音段计数（只在采集线程/段线程里读写） */
    private volatile int silentSegments = 0;

    private static boolean batchRmsExceeds(short[] buf, int len, double threshold) {
        if (len <= 0) return false;
        double sum = 0;
        for (int i = 0; i < len; i++) {
            double v = buf[i] / 32768.0;
            sum += v * v;
        }
        return Math.sqrt(sum / len) > threshold / 32768.0;
    }

    private void captureLoop() {
        audioRecord.startRecording();
        final int BATCH_FRAMES = 16;
        short[] batch = new short[Vad.FRAME_SAMPLES * BATCH_FRAMES];
        short[] frame = new short[Vad.FRAME_SAMPLES];
        while (running) {
            int read = audioRecord.read(batch, 0, batch.length);
            if (read <= 0) continue;
            long now = System.currentTimeMillis();
            long quietMs = now - lastSpeechAtMs;

            if (quietMs > QUIET_SKIP_ALL_MS) {
                // 极静模式：只查 RMS 是否超过阈值，VAD 和帧处理全跳过。
                // 麦克风硬件仍开着（关掉就无法检测声音恢复），但 CPU 几乎零开销。
                if (batchRmsExceeds(batch, read, STANDBY_RMS_THRESHOLD)) {
                    Log.i(TAG, "极静→检测到声音，恢复全量处理");
                    vad.reset();
                    lastSpeechAtMs = now;  // 唤醒：下一轮进全量 VAD
                }
                continue;
            }

            if (quietMs > QUIET_SKIP_VAD_MS) {
                // 半待机：只查 RMS，不做 ZCR / VAD 状态机
                if (batchRmsExceeds(batch, read, STANDBY_RMS_THRESHOLD)) {
                    Log.i(TAG, "安静→检测到声音，恢复全量处理");
                    vad.reset();
                    lastSpeechAtMs = now;
                }
                continue;
            }

            // 全量处理：攒帧 + VAD
            int frames = read / Vad.FRAME_SAMPLES;
            for (int f = 0; f < frames && running; f++) {
                System.arraycopy(batch, f * Vad.FRAME_SAMPLES, frame, 0, Vad.FRAME_SAMPLES);
                if (sileroVad != null) {
                    // Silero VAD：按帧喂入，段落通过回调获取
                    try {
                        sileroVad.acceptWaveform(frame, frame.length);
                    } catch (Throwable error) {
                        Log.w(TAG, "silero vad failed", error);
                    }
                    // 收取 Silero 检测到的语音段
                    while (sileroVad.hasSegment()) {
                        SpeechSegment seg = sileroVad.nextSegment();
                        if (seg != null && seg.getSamples().length > Vad.SAMPLE_RATE) {
                            // 段长 > 1s
                            short[] segSamples = new short[seg.getSamples().length];
                            for (int i = 0; i < segSamples.length; i++) {
                                segSamples[i] = (short) (seg.getSamples()[i] * 32768f);
                            }
                            long segStart = now - (long) segSamples.length / Vad.SAMPLE_RATE * 1000;
                            onSegment(segSamples, segSamples.length, segStart);
                        }
                    }
                    if (sileroVad.isSpeechDetected()) lastSpeechAtMs = now;
                } else {
                    // 降级：手写 RMS+ZCR VAD
                    try {
                        vad.push(frame, now - (frames - 1 - f) * 20L, this);
                    } catch (Throwable error) {
                        Log.w(TAG, "vad failed", error);
                    }
                    if (vad.isSpeechActive()) lastSpeechAtMs = now;
                }
                lastSeenAudioAtMs = now;
            }
        }
        try {
            audioRecord.stop();
            audioRecord.release();
        } catch (Throwable ignored) {
        }
        audioRecord = null;
        Log.i(TAG, "capture ended");
    }

    private void stopCapture() {
        if (!running) {
            // 整理线程还在跑就让它跑完，别把前台保活抽掉
            stopServiceIfIdle();
            return;
        }
        running = false;
        recording = false;
        vad.finish(this, System.currentTimeMillis());
        store.endSession();
        // 关键：整理期间保持前台服务。StepOS 会冻结后台进程（实测把推理冻死在半路），
        // 只有"可感知"的前台通知能保住进程——所以通知从"正在记录"切到"正在整理"，
        // 整理完成后才停服务。
        fg("正在整理录音…");
        setStatus("已停止，开始整理");
        runBatchAsync();
    }

    /** 守夜自检用：进程里是否已有一份采集服务 */
    private static volatile boolean alive = false;

    /** 进程内唯一整理锁：Activity 的「立即整理」和服务攒批共用，避免两边同时跑同一批 */
    public static volatile boolean syncing = false;

    public static boolean serviceRunning() {
        return alive;
    }

    private long lastVoiceAtMs;
    private long lastSeenAudioAtMs;

    
    /**
     * 数据瘦身：① 录音文件过 7 天即删；② 文件已不在的段不再重试；③ 30 天前的段连同转写一起清掉
     * （否则 sessions.json 只增不减，首页越渲染越卡）。
     */
    private void cleanOldRecordings() {
        try {
            File dir = new File(getFilesDir(), "segments");
            long fileCutoff = System.currentTimeMillis() - 7 * 86400_000L;
            if (dir.isDirectory()) {
                int n = 0;
                for (File f : dir.listFiles()) {
                    if (f.isFile() && f.lastModified() < fileCutoff) { f.delete(); n++; }
                }
                if (n > 0) Log.i(TAG, "清理 " + n + " 个过期录音");
            }
            int dropped = store.dropDeadSegments();
            int pruned = store.pruneSegments(System.currentTimeMillis() - 30L * 86400_000L);
            if (dropped + pruned > 0) Log.i(TAG, "清理失效段 " + dropped + "，清理 30 天前的段 " + pruned);
        } catch (Throwable e) { Log.w(TAG, "录音清理失败", e); }
    }

    /** 段处理专用单线程：写盘、声纹、整文件 JSON 都在这里，不占采集线程 */
    private static final java.util.concurrent.ExecutorService SEGMENT_WORKER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "echo-segment"));

    /** VAD 回调（在采集线程上）：只做拷贝转发，马上返回，否则录音缓冲只有 160ms 会丢音频 */
    public void onSegment(short[] samples, int length, long startedAtMs) {
        final String sid = sessionId;
        SEGMENT_WORKER.execute(() -> handleSegment(samples, length, startedAtMs, sid));
    }

    private void handleSegment(short[] samples, int length, long startedAtMs, String sid) {
        // 段间隔追踪（VAD 关段阈值 2.5s 已足够长，这里只做日志）
        long gap = lastSegmentEndAtMs > 0 ? startedAtMs - lastSegmentEndAtMs : -1;
        if (gap > 0 && gap < MERGE_GAP_MS) {
            Log.d(TAG, "段间隔 " + gap + "ms（VAD 已通过 2.5s 静默判定为自然停顿）");
        }
        lastSegmentEndAtMs = startedAtMs + (long) length / Vad.SAMPLE_RATE * 1000;

        File dir = new File(getFilesDir(), "segments");
        if (!dir.isDirectory() && !dir.mkdirs()) Log.w(TAG, "mkdir failed");
        File wav = new File(dir, java.util.UUID.randomUUID() + ".wav");
        try {
            writeWav(wav, samples, length);
        } catch (IOException error) {
            Log.w(TAG, "write wav failed", error);
            return;
        }
        // 静音体检：系统语音助手占用麦克风、麦克风被遮挡时，输入会一直停在底噪（约 -55 dBFS），
        // 转写只能得到「。」、声纹相似度也只有零点几。持续出现就在这里报出来，别等到看结果才猜。
        float levelDb = Vad.rmsDb(samples);
        boolean nearSilent = levelDb < SILENT_DBFS;
        if (nearSilent) {
            silentSegments++;
            Log.w(TAG, "段 " + wav.getName() + String.format(java.util.Locale.US, " 近乎静音 rms=%.1fdBFS", levelDb)
                    + " 时长=" + (length / Vad.SAMPLE_RATE) + "s 连续静音段=" + silentSegments);
            if (silentSegments == SILENT_ALERT_STREAK) {
                Log.e(TAG, "连续 " + SILENT_ALERT_STREAK + " 段近乎静音：麦克风可能被语音助手/其他应用占用或被遮挡");
                setStatus("麦克风没有收到声音，检查是否被占用");
            }
        } else {
            if (silentSegments >= SILENT_ALERT_STREAK) Log.i(TAG, "麦克风输入已恢复");
            silentSegments = 0;
        }
        // 声纹判定：这段话是主人说的还是别人说的（决定能否成为待办）。
        // 静音段没什么可判的，直接 unknown，省一次 CAM++ 推理。
        lastVoiceAtMs = System.currentTimeMillis();
        String speaker = nearSilent ? "unknown" : SpeakerId.judge(this, samples, length);
        if (sid == null) {
            // 服务已停（通话、手动停止）才刷出的尾巴段：只留文件，不入库
            Log.i(TAG, "段 " + wav.getName() + " 没有所属会话，已跳过入库");
            return;
        }
        store.appendSegment(sid, wav, startedAtMs, length * 1000L / Vad.SAMPLE_RATE, speaker);
        setStatus("已记录 " + (length / Vad.SAMPLE_RATE) + " 秒");
        // 常驻模式攒批：2 分钟语音或「已静默 30 秒且有积压」即整理一批
        // （静默阈值原为 10 秒：每说一句就跑两次大模型，是耗电发热的主因）
        if (!syncing && (store.pendingAudioMs() >= BATCH_TRIGGER_SHORT_MS
                || (store.pendingCount() > 0 && System.currentTimeMillis() - lastVoiceAtMs >= IDLE_BATCH_MS))) {
            fg("正在整理录音…");
            runBatchAsync();
        }
    }

    /** P2：夜间回顾 + 记忆整合（前台保活下跑模型，完成后若无录音则停服） */
    private void runDigestAsync() {
        if (syncing) {
            // 正在整理录音：回顾排到下一轮即可，今天没生成明天 21:30 还会再试
            stopServiceIfIdle();
            return;
        }
        syncing = true;
        Thread thread = new Thread(() -> {
            try {
                fg("正在生成今日回顾…");
                engine.ensureReady(this, this::setStatus);
                Consolidator.runToday(this, engine, this::setStatus);
                setStatus("今日回顾已生成");
            } catch (Throwable error) {
                Log.w(TAG, "digest failed", error);
                setStatus("回顾稍后会自动重试");
            } finally {
                syncing = false;
                engine.scheduleRelease(this);
                stopServiceIfIdle();
            }
        }, "echo-digest");
        thread.start();
    }

    private void runBatchAsync() {
        if (syncing) return;
        syncing = true;
        Thread thread = new Thread(() -> {
            try {
                engine.ensureReady(this, this::setStatus);
                int count = Pipeline.sync(this, store, engine, null, this::setStatus);
                setStatus(count > 0 ? "整理完成 " + count + " 段" : "没有要整理的");
            } catch (Throwable error) {
                Log.w(TAG, "batch failed", error);
                setStatus("部分录音稍后会自动重试");
            } finally {
                syncing = false;
                engine.scheduleRelease(this);
                // 整理完成后：不在录音 → 服务使命结束；在录音 → 通知换回「正在记录」
                if (!recording) {
                    stopServiceIfIdle();
                } else {
                    fg("正在记录");
                }
            }
        }, "echo-batch");
        thread.start();
    }

    static void writeWav(File file, short[] samples, int length) throws IOException {
        int dataBytes = length * 2;
        byte[] header = new byte[44];
        ascii(header, 0, "RIFF");
        int32(header, 4, 36 + dataBytes);
        ascii(header, 8, "WAVEfmt ");
        int32(header, 16, 16);
        int16(header, 20, (short) 1);
        int16(header, 22, (short) 1);
        int32(header, 24, Vad.SAMPLE_RATE);
        int32(header, 28, Vad.SAMPLE_RATE * 2);
        int16(header, 32, (short) 2);
        int16(header, 34, (short) 16);
        ascii(header, 36, "data");
        int32(header, 40, dataBytes);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(header);
            byte[] pcm = new byte[dataBytes];
            for (int i = 0; i < length; i++) {
                pcm[i * 2] = (byte) (samples[i] & 0xff);
                pcm[i * 2 + 1] = (byte) ((samples[i] >> 8) & 0xff);
            }
            out.write(pcm);
        }
    }

    private static void ascii(byte[] target, int offset, String value) {
        for (int i = 0; i < value.length(); i++) target[offset + i] = (byte) value.charAt(i);
    }

    private static void int32(byte[] target, int offset, int value) {
        target[offset] = (byte) (value & 0xff);
        target[offset + 1] = (byte) ((value >> 8) & 0xff);
        target[offset + 2] = (byte) ((value >> 16) & 0xff);
        target[offset + 3] = (byte) ((value >> 24) & 0xff);
    }

    private static void int16(byte[] target, int offset, short value) {
        target[offset] = (byte) (value & 0xff);
        target[offset + 1] = (byte) ((value >> 8) & 0xff);
    }

    private void setStatus(String text) {
        status = text;
        Listener current = listener;
        if (current != null) current.onStatus(text);
        try {
            NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null && recording) manager.notify(NOTIFICATION_ID, buildNotification(text));
        } catch (Throwable ignored) {
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "录音", NotificationManager.IMPORTANCE_LOW);
        manager.createNotificationChannel(channel);
    }

    private Notification buildNotification(String text) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return builder
                .setContentTitle("回声正在记录")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        alive = false;
        running = false;
        recording = false;
        // AudioRecord 由采集线程在自己的 finally 里释放；主线程只发停止信号，不 join、不重复释放
        if (sileroVad != null) { sileroVad.release(); sileroVad = null; }
        super.onDestroy();
    }
}
