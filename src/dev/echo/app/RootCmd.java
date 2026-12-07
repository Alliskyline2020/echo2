package dev.echo.app;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** root 命令封装（KernelSU 授权后可用）。失败返回 null，调用方自行降级。 */
public final class RootCmd {

    private static final String TAG = "echo-root";
    private static Boolean hasRoot;
    private static long lastRootCheckAt;

    private RootCmd() {
    }

    public static synchronized boolean available() {
        long now = System.currentTimeMillis();
        // 本机的 root 是开机后临时取得的：首次没有别永久缓存，每 5 分钟重探一次
        if (hasRoot == null || (!hasRoot && now - lastRootCheckAt > 5 * 60_000L)) {
            lastRootCheckAt = now;
            String out = exec("id", 5);
            hasRoot = out != null && out.contains("uid=0");
            Log.i(TAG, "root 可用: " + hasRoot);
        }
        return hasRoot;
    }

    /** 执行 su -c 命令，返回 stdout（含 stderr 尾部），失败/超时返回 null */
    public static String exec(String command, int timeoutSeconds) {
        Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", command).start();
            final Process proc = process;
            StringBuilder out = new StringBuilder();
            // 先起读线程排空管道，再用 waitFor(timeout) 兜底：
            // 以前靠 readLine() 循环里看时间，su 没有任何输出时会永久卡死
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[8192];
                    int n;
                    while ((n = br.read(buf)) > 0) {
                        synchronized (out) { out.append(buf, 0, n); }
                    }
                } catch (Throwable ignored) {
                }
            }, "echo-root-read");
            reader.setDaemon(true);
            reader.start();
            boolean finished = process.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                Log.w(TAG, "exec timeout: " + command);
                return null;
            }
            reader.join(500);
            synchronized (out) { return out.toString(); }
        } catch (Throwable error) {
            if (process != null) try { process.destroyForcibly(); } catch (Throwable ignored) { }
            Log.w(TAG, "exec failed: " + error);
            return null;
        }
    }

    /** root 拷贝文件到回声私有目录（可被 SQLiteDatabase 打开的位置） */
    public static boolean copyToAppData(String srcAbs, String dstAbs) {
        String out = exec("cat '" + srcAbs + "' > '" + dstAbs + "'", 10);
        boolean ok = out != null;
        Log.i(TAG, "copy " + srcAbs + " → " + (ok ? "ok" : "fail"));
        return ok;
    }
}
