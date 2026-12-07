package dev.echo.app;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.io.File;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 通话链路复用：通话中让出麦克风（StepOS 自己录，零冲突）；
 * 挂断后用 root 读取 StepOS 通话记录库（RecorderDb）里【它已生成的转写文本】，
 * 直接进我们的抽取管线 → 待办/提醒。本 app 全程不碰通话期间的麦克风。
 *
 * 重活（su 拷库 + 大模型推理）一律交给 RecorderService 的工作线程：
 * 在主线程跑会 ANR，且没有前台通知时 StepOS 几秒内就把进程冻住。
 */
public final class CallLink {

    private static final String TAG = "echo-call";
    private static final String DB_SRC = "/data/data/com.android.soundrecorder/databases/RecorderDb";
    private static final String PREFS = "echo_call";
    private static final String KEY_INGESTED = "ingested";
    /** 已吸收的通话行 id：落盘保存，进程被杀后同一通电话不会重复入库 */
    private static final Set<String> ingestedIds = new HashSet<>();

    private static volatile long callStartedAt;
    private static volatile boolean inCall = false;
    private static volatile boolean autoPausedByCall = false;
    private static boolean registered = false;
    /** 当前服务实例的回调：服务每次重建都覆盖，避免回调里操作已销毁的旧实例 */
    private static volatile Callbacks current;

    private CallLink() {
    }

    public interface Callbacks {
        void onCallStart();

        void onCallEnd();

        String status();
    }

    public static synchronized void register(Context context, Callbacks callbacks) {
        current = callbacks;
        if (registered) return;
        TelephonyManager tm = context.getSystemService(TelephonyManager.class);
        if (tm == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                class CallStateCallback extends TelephonyCallback
                        implements TelephonyCallback.CallStateListener {
                    @Override
                    public void onCallStateChanged(int state) {
                        handle(context, state);
                    }
                }
                tm.registerTelephonyCallback(context.getMainExecutor(), new CallStateCallback());
            } else {
                tm.listen(new PhoneStateListener() {
                    @Override
                    public void onCallStateChanged(int state, String phoneNumber) {
                        handle(context, state);
                    }
                }, PhoneStateListener.LISTEN_CALL_STATE);
            }
            registered = true;
            ingestedIds.addAll(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getStringSet(KEY_INGESTED, Collections.emptySet()));
            Log.i(TAG, "通话监听已注册");
        } catch (Throwable error) {
            Log.w(TAG, "通话监听注册失败: " + error);
        }
    }

    private static void handle(Context context, int state) {
        Callbacks callbacks = current;
        if (state == TelephonyManager.CALL_STATE_OFFHOOK && !inCall) {
            inCall = true;
            callStartedAt = System.currentTimeMillis();
            Log.i(TAG, "通话开始，让出麦克风");
            autoPausedByCall = RecorderService.recording;
            if (callbacks != null) callbacks.onCallStart();
        } else if (state == TelephonyManager.CALL_STATE_IDLE && inCall) {
            inCall = false;
            final long started = callStartedAt;
            final Context appContext = context.getApplicationContext();
            Log.i(TAG, "通话结束，恢复采集并安排吸收通话转写");
            if (callbacks != null) callbacks.onCallEnd();
            if (autoPausedByCall) {
                autoPausedByCall = false;
                startService(appContext, "start", 0L, null);
            }
            // 系统录音器生成转写需要一点时间，所以 25 秒、90 秒各试一次（已吸收的行有去重）
            new Handler(Looper.getMainLooper()).postDelayed(
                    () -> startService(appContext, "callIngest", started, null), 25_000L);
            new Handler(Looper.getMainLooper()).postDelayed(
                    () -> startService(appContext, "callIngest", started, null), 90_000L);
        }
    }

    private static void startService(Context context, String action, long since, String text) {
        Intent intent = new Intent(context, RecorderService.class);
        intent.setAction(action);
        intent.putExtra("since", since);
        if (text != null) intent.putExtra("text", text);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable error) {
            Log.w(TAG, "启动服务失败 " + action + ": " + error);
        }
    }

    /** 调试注入一段通话转写：交给服务线程抽取，不在调用方线程跑模型 */
    public static void enqueueText(Context context, String transcript) {
        startService(context.getApplicationContext(), "callIngest", 0L, transcript);
    }

    /** 号码打码：只留前 3 位和后 2 位 */
    static String mask(String phone) {
        if (phone == null || phone.isEmpty()) return "";
        if (phone.length() < 7) return "***";
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 2);
    }

    /** recorder 表里的 recognition_file 只会是普通路径字符；不匹配就绝不拼进 root 命令 */
    private static final java.util.regex.Pattern SAFE_PATH =
            java.util.regex.Pattern.compile("[A-Za-z0-9_./ -]{1,300}");

    /** 读取 RecorderDb 里这段时间的通话行，吸收它的转写文本 → 抽取。只能在服务线程调用。 */
    public static synchronized void ingest(Context context, long sinceMs, Callbacks callbacks) {
        if (!RootCmd.available()) {
            Log.i(TAG, "无 root，跳过通话转写复用");
            return;
        }
        File copy = new File(context.getFilesDir(), "RecorderDb.copy");
        if (copy.exists()) copy.delete();
        if (!RootCmd.copyToAppData(DB_SRC, copy.getAbsolutePath())) return;
        try {
            SQLiteDatabase db = SQLiteDatabase.openDatabase(
                    copy.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            long since = Math.max(sinceMs, System.currentTimeMillis() - 24 * 3600_000L);
            Cursor cursor = db.rawQuery(
                    "SELECT _id, name, ended_time, phone_number, recognition_file "
                            + "FROM recorder WHERE ended_time > ? ORDER BY _id DESC",
                    new String[]{String.valueOf(since)});
            int ingested = 0;
            while (cursor.moveToNext()) {
                String rowId = String.valueOf(cursor.getLong(0));
                String audioName = cursor.getString(1);
                String phone = cursor.getString(3) == null ? "" : cursor.getString(3);
                String recognitionFile = cursor.getString(4);
                if (ingestedIds.contains(rowId)) continue;

                String transcript = "";
                if (recognitionFile != null && !recognitionFile.isEmpty()) {
                    if (SAFE_PATH.matcher(recognitionFile).matches()) {
                        String text = RootCmd.exec("cat '" + recognitionFile + "'", 10);
                        if (text != null) transcript = text.trim();
                    } else {
                        Log.w(TAG, "recognition_file 路径不合法，已跳过");
                    }
                }
                Log.i(TAG, "通话行 " + rowId + " audio=" + audioName
                        + " phone=" + mask(phone) + " 转写" + (transcript.isEmpty() ? "未生成" : "已就绪"));
                if (transcript.isEmpty()) continue;

                ingestedIds.add(rowId);
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putStringSet(KEY_INGESTED, new HashSet<>(ingestedIds)).apply();
                ingestText(context, "[通话 " + mask(phone) + "] ", transcript);
                ingested++;
            }
            cursor.close();
            db.close();
            if (ingested > 0 && callbacks != null) callbacks.status();
            Log.i(TAG, "通话吸收完成：" + ingested + " 通");
        } catch (Throwable error) {
            Log.w(TAG, "通话吸收失败: " + error);
        }
    }

    /** 把一段已有的通话转写入库并抽取待办/记忆（真实吸收与调试注入共用）。只能在服务线程调用。 */
    public static synchronized void ingestText(Context context, String prefix, String transcript) {
        Store store = Store.get(context);
        Model.Session session = store.startSession();
        Model.Segment segment = new Model.Segment();
        segment.id = java.util.UUID.randomUUID().toString();
        segment.startedAt = System.currentTimeMillis();
        segment.speaker = "call";
        segment.transcript = prefix + transcript;
        segment.state = "done";
        store.appendReadySegment(session.id, segment);

        try {
            GemmaEngine engine = GemmaEngine.get();
            engine.ensureReady(context, null);
            String raw = engine.extractCall(context, segment.transcript, null);
            Pipeline.applyExtraction(context, store, session.id, raw);
        } catch (Throwable error) {
            Log.w(TAG, "通话抽取失败: " + error);
        }
    }
}
