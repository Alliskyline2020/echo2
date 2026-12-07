package dev.echo.app;

import android.content.Context;
import android.util.Log;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.util.Calendar;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 一批整理：把当前所有待转写的段跑完，再按会话合并做一次抽取。
 *
 * 和 Web 版（shared/transcribe/schedule.ts + watcher）同一套节奏：
 *  - 抽取按会话合并，一批只调一次模型；
 *  - 录音开始后不抢资源，等停了再跑。
 *
 * 调度策略原样移植：balanced / charging / manual。
 * 原生的好处是能直接读电池（WebView 里拿不到），充电策略这次是真的。
 */
public final class Pipeline {

    private static final String TAG = "echo-pipeline";
    private static final long COOLDOWN_MS = 3 * 60_000L;
    private static final long BATCH_AUDIO_MS = 8 * 60_000L;
    private static final int BATCH_COUNT = 4;
    private static final long MAX_WAIT_MS = 15 * 60_000L;

    public static boolean isCharging(Context context) {
        android.content.Intent battery = context.registerReceiver(
                null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
        if (battery == null) return false;
        int status = battery.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
        int plugged = battery.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0);
        return status == android.os.BatteryManager.BATTERY_STATUS_CHARGING || plugged != 0;
    }

    public static boolean shouldRun(Context context, Store store, boolean recording, String policy, long lastRunAt, long now) {
        if ("manual".equals(policy)) return false;
        if (recording) return false;
        if (store.pendingCount() == 0) return false;
        if (now - lastRunAt < COOLDOWN_MS) return false;
        if (isCharging(context)) return true;
        if (store.pendingAudioMs() >= BATCH_AUDIO_MS) return true;
        if (store.pendingCount() >= BATCH_COUNT) return true;
        return now - oldestPendingAt(store, now) >= MAX_WAIT_MS;
    }

    private static long oldestPendingAt(Store store, long now) {
        long oldest = Long.MAX_VALUE;
        for (Model.Session session : store.sessions()) {
            for (Model.Segment segment : session.segments) {
                if (Store.isPending(segment)) {
                    oldest = Math.min(oldest, segment.startedAt + segment.durationMs);
                }
            }
        }
        return oldest == Long.MAX_VALUE ? now : oldest;
    }

    /**
     * 跑完所有待转写段。返回处理的段数。
     * 每个会话的转写合并后只做一次抽取，待办/记忆在最后合并入库。
     */
    public static int sync(Context context, Store store, GemmaEngine engine,
                           String sessionId, GemmaEngine.Progress progress) throws Exception {
        List<Model.Session> sessions = store.sessions();
        int processed = 0;

        for (Model.Session session : sessions) {
            if (sessionId != null && !session.id.equals(sessionId)) continue;
            StringBuilder merged = null;
            // 这一批实际处理的段的时间窗（不是整个会话的窗口，否则每一批的活动都会顶着会话起点）
            long batchStart = Long.MAX_VALUE;
            long batchEnd = 0;
            for (Model.Segment segment : session.segments) {
                if (!Store.isPending(segment)) continue;
                if (progress != null) progress.onState("正在转写 " + (segment.durationMs / 1000) + " 秒的录音…");
                segment.state = "transcribing";
                store.updateSegment(segment);

                try {
                    File wav = new File(segment.path);
                    String text;
                    try {
                        // 长段（>30s）分窗口转写再合并
                        int durationSec = (int)(segment.durationMs / 1000);
                        if (durationSec > 30) {
                            text = transcribeLongWav(context, wav, durationSec);
                        } else {
                            text = SenseVoiceAsr.transcribeWav(context, wav);
                        }
                    } catch (Throwable svError) {
                        Log.w(TAG, "SenseVoice 失败，降级 Gemma: " + svError.getMessage());
                        if (progress != null) progress.onState("SenseVoice 降级，用 Gemma…");
                        text = engine.transcribe(context, wav, progress);
                    }
                    // LLM 转写纠错层：只修错字/去重复/规范标点，不改意思。
                    // 只对主人段生效（other/unknown 只存档，不值得花推理）。
                    if ("owner".equals(segment.speaker) && text != null && text.trim().length() > 4) {
                        try {
                            String corrected = engine.refine(context, text, progress);
                            if (corrected != null && !corrected.trim().isEmpty()
                                    && corrected.trim().length() >= text.trim().length() / 3) {
                                segment.rawTranscript = text;
                                text = corrected.trim();
                            }
                        } catch (Throwable refineError) {
                            Log.w(TAG, "转写纠错跳过: " + refineError);
                        }
                    }
                    segment.transcript = text;
                    segment.state = "done";
                    segment.attempts++;
                    store.updateSegment(segment);
                    processed++;
                    // 三层信息全部入库：主人=主线，他人/未识别=素材与受托任务的来源。
                    // 分层规则在抽取 prompt 里执行（主人承诺/受托任务/素材记忆）。
                    if (text != null && !text.trim().isEmpty()) {
                        String who = "owner".equals(segment.speaker) ? "主人"
                                : "other".equals(segment.speaker) ? "他人" : "未识别";
                        merged = merged == null ? new StringBuilder() : merged;
                        merged.append(merged.length() == 0 ? "" : "\n")
                                .append('[').append(TimeCnClock.format(segment.startedAt))
                                .append(']').append('[').append(who).append("] ")
                                .append(text.trim());
                        batchStart = Math.min(batchStart, segment.startedAt);
                        batchEnd = Math.max(batchEnd, segment.startedAt + segment.durationMs);
                    }
                } catch (Throwable error) {
                    Log.w(TAG, "transcribe failed", error);
                    segment.state = "failed";
                    segment.attempts++;
                    segment.lastFailedAt = System.currentTimeMillis();
                    segment.error = String.valueOf(error.getMessage());
                    store.updateSegment(segment);
                }
            }

            // 一批结束，按会话做一次抽取
            if (merged != null && merged.length() > 0) {
                try {
                    // 分块抽取：Gemma E2B 上下文 2048 token，每块 1800 字符（约 1400 token）留余量。
                    // 块间 200 字符重叠防止跨块句子被切断。
                    // 每块独立抽取 → 每块的待办/记忆都保留，不再丢弃早期内容。
                    String briefing = merged.toString();

                    // 注入 pinned 记忆作为抽取上下文（让 Gemma 知道用户已知信息，避免冲突）
                    StringBuilder pinnedContext = new StringBuilder();
                    for (Model.MemoryItem mem : store.memories()) {
                        if (mem.pinned && "active".equals(mem.status)) {
                            pinnedContext.append("已知：").append(mem.subject)
                                    .append(" = ").append(mem.value).append("\n");
                        }
                    }
                    if (pinnedContext.length() > 0) {
                        briefing = "以下是已知的用户信息（提取待办时参考，避免冲突）：\n"
                                + pinnedContext + "\n\n" + briefing;
                    }

                    int totalTodos = 0;
                    if (batchStart == Long.MAX_VALUE) {
                        batchStart = session.startedAt;
                        batchEnd = session.endedAt > session.startedAt ? session.endedAt : session.startedAt + 60_000L;
                    }

                    if (briefing.length() <= 1800) {
                        // 短文本：直接一次抽取
                        String raw = engine.extract(context, briefing, progress);
                        raw = cleanMarkdown(raw);
                        int memoryBefore = store.memories().size();
                        try {
                            totalTodos = applyExtraction(context, store, session.id, raw);
                        } catch (Throwable extractError) {
                            Log.w(TAG, "抽取失败但活动照常生成: " + extractError.getMessage());
                        }
                        int newMemories = Math.max(0, store.memories().size() - memoryBefore);
                        // 活动摘要用全文生成；时间锚点用这一批自己的窗口
                        try {
                            generateActivitySummary(context, store, session.id, briefing, totalTodos, newMemories,
                                    batchStart, batchEnd);
                        } catch (Throwable summaryError) {
                            Log.w(TAG, "活动摘要失败: " + summaryError.getMessage());
                        }
                    } else {
                        // 长文本：分块抽取。每块就是一段时间里的一件事 —— 各自带自己的时间窗口，
                        // 各自生成一张活动卡，不再把所有块合并成一个顶着会话起点的卡片。
                        List<String> chunks = splitWithOverlap(briefing, 1800, 200);
                        Log.i(TAG, "长文本 " + briefing.length() + " 字 → " + chunks.size() + " 块抽取");

                        for (int ci = 0; ci < chunks.size(); ci++) {
                            String chunk = chunks.get(ci);
                            if (progress != null) progress.onState("正在提取 " + (ci + 1) + "/" + chunks.size() + " 块…");
                            long[] window = windowOfChunk(chunk, session.startedAt, batchStart, batchEnd);
                            try {
                                String raw = engine.extract(context, chunk, progress);
                                raw = cleanMarkdown(raw);
                                int memoryBefore = store.memories().size();
                                int count = applyExtraction(context, store, session.id, raw);
                                totalTodos += count;
                                int newMemories = Math.max(0, store.memories().size() - memoryBefore);
                                String blockSummary = extractSummaryField(raw);
                                if (!blockSummary.isEmpty()) {
                                    generateActivitySummary(context, store, session.id, chunk, count, newMemories,
                                            window[0], window[1]);
                                }
                            } catch (Throwable chunkError) {
                                Log.w(TAG, "块 " + ci + " 抽取失败，继续下一块: " + chunkError.getMessage());
                            }
                            if (ci < chunks.size() - 1) Thread.sleep(300); // 给 SoC 一点喘息，避免连跑过热降频
                        }
                    }
                } catch (Throwable error) {
                    Log.w(TAG, "extract failed", error);
                }
            }
        }
        return processed;
    }

    /** 解析模型输出的 JSON 并合并进待办/记忆库 */
    static int applyExtraction(Context context, Store store, String sessionId, String raw) {
        String text = raw;
        Log.i(TAG, "extraction in: len=" + text.length()
                + " head=" + text.substring(0, Math.min(60, text.length())).replace('\n', ' ')
                + " tail=" + text.substring(Math.max(0, text.length() - 40)).replace('\n', ' '));
        // 从第一个 { 开始做括号深度扫描，取出第一个完整 JSON 对象。
        // 之前用 lastIndexOf('}') 会在模型输出被 token 上限截断时取到内层括号，解析炸掉。
        String json = extractJsonObject(text);
        if (json == null) {
            Log.w(TAG, "extraction: 没有完整的 JSON 对象（可能被截断），len=" + text.length()
                    + " tail=" + text.substring(Math.max(0, text.length() - 80)).replace('\n', ' '));
            return 0;
        }
        text = json;
        JsonObject root;
        try {
            root = JsonParser.parseString(text).getAsJsonObject();
        } catch (Throwable error) {
            Log.w(TAG, "extraction parse failed, raw=" + text.substring(0, Math.min(400, text.length())));
            return 0;
        }
        long now = System.currentTimeMillis();

        JsonArray todoArray = asArray(root.get("todos"));
        int todoCount = 0;
        if (todoArray != null) {
            for (JsonElement element : todoArray) {
                JsonObject item = asObject(element);
                if (item == null) continue;
                String task = firstString(item, "task", "title", "text", "content");
                // task 为空 = 模型输出了废条目，直接跳过
                if (task == null || task.trim().isEmpty()) continue;
                String timeText = firstString(item, "time", "timeText", "when", "date");
                String evidence = firstString(item, "evidence");
                // 模型偶尔把内容写进 evidence 而 task 留空——用 evidence 兜底，并清掉说话人标记
                if (task == null || task.trim().isEmpty()) task = evidence;
                if (task == null) continue;
                task = task
                        .replace("【主人】", "").replace("【其他人】", "")
                        .replace("[主人]", "").replace("[其他人]", "").trim();
                // [对方] 前缀是有用信号，保留
                if (task.isEmpty()) continue;
                if (store.findTodoByTask(task) != null) continue;
                // Gemma prompt 已做准入筛选，这里只做安全检查
                Model.Todo todo = new Model.Todo();
                todo.id = UUID.randomUUID().toString();
                todo.task = task;
                todo.timeText = timeText == null ? "" : timeText.trim();
                todo.dueAt = TimeCn.parse(todo.timeText, now);
                String who = firstString(item, "who");
                todo.who = who == null ? "" : who.trim();
                todo.evidence = evidence == null ? "" : evidence
                        .replace("【主人】", "").replace("【其他人】", "")
                        .replace("[主人]", "").replace("[对方]", "")
                        .replace("[其他人]", "").trim();
                String priority = firstString(item, "priority");
                todo.priority = "high".equals(priority) ? "high" : "normal";
                todo.sourceSessionId = sessionId;
                todo.createdAt = now;
                store.addTodo(todo);
                if (todo.dueAt > 0) ReminderAlarm.schedule(context, todo); // P0：说到即排上
            }
        }

        JsonArray memoryArray = asArray(root.get("memories"));
        if (memoryArray != null) {
            for (JsonElement element : memoryArray) {
                String textValue = null;
                if (element.isJsonPrimitive()) {
                    textValue = element.getAsString();
                } else {
                    JsonObject item = asObject(element);
                    if (item != null) textValue = firstString(item, "text", "content", "fact");
                }
                JsonObject memoryObject = asObject(element);
                String kind = memoryObject != null && firstString(memoryObject, "kind") != null
                        ? firstString(memoryObject, "kind") : "fact";
                String subject = memoryObject != null ? firstString(memoryObject, "subject") : textValue;
                String value = memoryObject != null ? firstString(memoryObject, "value") : null;
                // 素材准入由 Gemma prompt 筛选，代码不再做关键词过滤
                if (subject == null || subject.trim().isEmpty()) continue;
                subject = subject.trim().replace(" ", "");
                if (value == null || value.trim().isEmpty()) value = textValue == null ? "" : textValue.trim();
                if (value.isEmpty()) continue;

                float confidence = 0.8f;
                if (memoryObject != null && memoryObject.get("confidence") != null) {
                    try {
                        confidence = memoryObject.get("confidence").getAsFloat();
                    } catch (Throwable ignored) {
                    }
                }
                String evidence = memoryObject != null && firstString(memoryObject, "evidence") != null
                        ? firstString(memoryObject, "evidence") : "";

                // ── 冲突检测的核心：同主题 ──
                Model.MemoryItem existing = store.findActiveBySubject(subject);
                if (existing != null && existing.value.equals(value)) {
                    // 同一件事再说一遍：刷新确认时间，不新增
                    existing.lastConfirmedAt = now;
                    existing.reviewAt = now + REVIEW_TTL_MS;
                    store.updateMemory(existing);
                    continue;
                }
                Model.MemoryItem memory = new Model.MemoryItem();
                memory.id = UUID.randomUUID().toString();
                memory.kind = kind;
                memory.subject = subject;
                memory.value = value;
                memory.confidence = confidence;
                memory.evidence = evidence == null ? "" : evidence.trim();
                memory.sourceSessionId = sessionId;
                memory.createdAt = now;
                memory.lastConfirmedAt = now;
                memory.reviewAt = now + REVIEW_TTL_MS;
                if (existing != null) {
                    // 取值变了 = 用户的情况变了：旧的标记被取代，新的生效
                    existing.status = "superseded";
                    existing.supersededBy = memory.id;
                    store.updateMemory(existing);
                }
                // 写入即嵌向量：搜索时只需算查询向量一次
                try {
                    float[] vec = MemoryEmbedder.embed(context, subject + " " + value, null);
                    memory.embedding = MemoryEmbedder.quantize(vec);
                } catch (Throwable embedError) {
                    Log.w(TAG, "embed failed: " + embedError);
                }
                store.addMemory(memory);
            }
        }
        return todoCount;
    }

    /** 从第一个 { 起做括号深度扫描（跳过字符串字面量），返回第一个完整 JSON 对象 */
    static String extractJsonObject(String text) {
        if (text == null || text.isEmpty()) return null;
        int start = text.indexOf('{');
        if (start < 0) return null;
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') inString = true;
            else if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return text.substring(start, i + 1);
            }
        }
        return null;
    }

    /** 长期记忆的复核周期：30 天没确认就提醒用户核实 */
    static final long REVIEW_TTL_MS = 30L * 24 * 3_600_000L;

    private static JsonArray asArray(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        if (element.isJsonArray()) return element.getAsJsonArray();
        // 模型偶尔把单项写成对象，宽容处理
        if (element.isJsonObject()) {
            JsonArray array = new JsonArray();
            array.add(element);
            return array;
        }
        return null;
    }

    private static JsonObject asObject(JsonElement element) {
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static String firstString(JsonObject object, String... keys) {
        for (String key : keys) {
            JsonElement element = object.get(key);
            if (element != null && element.isJsonPrimitive()) {
                String value = element.getAsString();
                if (value != null && !value.trim().isEmpty() && !"null".equals(value)) return value;
            }
        }
        return null;
    }

    private static final class TimeCnClock {
        static String format(long timestamp) {
            Calendar calendar = Calendar.getInstance();
            calendar.setTimeInMillis(timestamp);
            return String.format(java.util.Locale.CHINA, "%02d:%02d",
                    calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE));
        }
    }

    /** 解析 Gemma 语义切分的 JSON 数组，返回每个话题的 content */
    private static List<String> parseTopics(String json) {
        List<String> result = new ArrayList<>();
        try {
            com.google.gson.JsonArray arr = com.google.gson.JsonParser.parseString(json).getAsJsonArray();
            for (com.google.gson.JsonElement e : arr) {
                com.google.gson.JsonObject obj = e.getAsJsonObject();
                String content = obj.has("content") ? obj.get("content").getAsString() : "";
                if (!content.isEmpty()) result.add(content);
            }
        } catch (Exception e) {
            Log.w(TAG, "parseTopics failed", e);
        }
        return result;
    }

    /** 长录音分窗口转写：每 25s 一个窗口，合并结果 */
    private static String transcribeLongWav(Context context, File wavFile, int durationSec) throws Exception {
        byte[] bytes = java.nio.file.Files.readAllBytes(wavFile.toPath());
        int headerSize = 44;
        int totalSamples = (bytes.length - headerSize) / 2;
        int windowSamples = 25 * 16000;
        StringBuilder merged = new StringBuilder();
        int offset = 0;
        while (offset < totalSamples) {
            int end = Math.min(offset + windowSamples, totalSamples);
            int windowLen = end - offset;
            short[] window = new short[windowLen];
            for (int i = 0; i < windowLen; i++) {
                int byteIdx = headerSize + (offset + i) * 2;
                if (byteIdx + 1 < bytes.length) {
                    window[i] = (short) ((bytes[byteIdx + 1] << 8) | (bytes[byteIdx] & 0xFF));
                }
            }
            String part = SenseVoiceAsr.transcribe(context, window, windowLen);
            if (part != null && !part.trim().isEmpty()) {
                if (merged.length() > 0) merged.append(' ');
                merged.append(part.trim());
            }
            offset = end;
        }
        return merged.toString();
    }

    /**
     * 生成活动摘要：用户唯一看到的展示单位（录音/转写完全不可见）。
     * start/end 必须是这段内容自己的时间窗，不能拿整个会话的起点，
     * 否则同一场录音切出来的每个活动都会顶着同一个「17:49」。
     */
    private static void generateActivitySummary(Context context, Store store,
            String sessionId, String transcript, int todoCount, int memoryCount,
            long segmentStartAt, long segmentEndAt) {
        try {
            GemmaEngine engine = GemmaEngine.get();
            engine.ensureReady(context, null);
            String raw = engine.activitySummary(context, transcript, null);
            if (raw == null || raw.trim().isEmpty()) return;
            // 清洗 markdown
            raw = raw.replace("```json", "").replace("```", "").trim();
            
            // 解析 {"skip":true} 或 {"title":"...","description":"..."}
            String title = "";
            String description = "";
            try {
                com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(raw).getAsJsonObject();
                // 噪声/无关内容 → 不生成活动块
                if (obj.has("skip") && obj.get("skip").getAsBoolean()) {
                    Log.i(TAG, "内容为噪声/无关，跳过活动摘要");
                    return;
                }
                title = obj.has("title") ? obj.get("title").getAsString() : "";
                description = obj.has("description") ? obj.get("description").getAsString() : "";
            } catch (Throwable parseError) {
                description = raw;
            }
            if (title.isEmpty() && description.isEmpty()) return;
            // 噪声过滤由 Gemma skip 标记处理

            Model.Session session = null;
            for (Model.Session s : store.sessions()) {
                if (s.id.equals(sessionId)) { session = s; break; }
            }
            if (session == null) return;

            long startAt = segmentStartAt;
            long endAt = Math.max(segmentEndAt, startAt + 1_000L);

            Model.ActivityBlock block = new Model.ActivityBlock();
            block.id = java.util.UUID.randomUUID().toString();
            block.startTime = startAt;
            block.endTime = endAt;
            block.title = title;
            block.summary = description;
            block.transcript = transcript != null && transcript.length() > 500
                    ? transcript.substring(0, 500) + "…" : transcript;
            block.todoCount = todoCount;
            // 这块里新增了几条记忆（以前这里写的是记忆总数，卡片上会显示成几十条）
            block.memoryCount = memoryCount;
            block.sessionId = sessionId;
            block.createdAt = System.currentTimeMillis();

            // 日历日期（跨天的段拆到各自的日期）
            java.text.SimpleDateFormat dayFmt = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA);
            block.dateKey = dayFmt.format(new java.util.Date(block.startTime));

            // 跨天处理：如果 startTime 和 endTime 不在同一天，截断到当天 23:59:59
            String startDay = block.dateKey;
            String endDay = dayFmt.format(new java.util.Date(block.endTime));
            if (!startDay.equals(endDay)) {
                java.util.Calendar endCal = java.util.Calendar.getInstance();
                endCal.setTime(new java.util.Date(block.startTime));
                endCal.set(java.util.Calendar.HOUR_OF_DAY, 23);
                endCal.set(java.util.Calendar.MINUTE, 59);
                endCal.set(java.util.Calendar.SECOND, 59);
                block.endTime = endCal.getTimeInMillis();
            }

            store.upsertActivity(block);
            Log.i(TAG, "活动摘要：" + block.title + "｜" + block.summary
                    + " [" + TimeCnClock.format(block.startTime) + "-" + TimeCnClock.format(block.endTime) + "]");
        } catch (Throwable error) {
            Log.w(TAG, "activity summary failed", error);
        }
    }

    /**
     * 从块文本里的 [HH:mm] 行首时间解析出这一块的真实起止。
     * 转写每行是「[17:51][主人] 内容」，第一行的时间就是这件事的发生时刻。
     * 解析不到（比如只喂了摘要而非原文）就用这一批的窗口兜底。
     */
    static long[] windowOfChunk(String chunk, long dayAnchorMs, long fallbackStart, long fallbackEnd) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("\\[(\\d{1,2}):(\\d{2})\\]").matcher(chunk == null ? "" : chunk);
        long firstMinute = -1;
        long lastMinute = -1;
        while (matcher.find()) {
            int hour = Integer.parseInt(matcher.group(1));
            int minute = Integer.parseInt(matcher.group(2));
            if (hour > 23 || minute > 59) continue;
            long value = hour * 60L + minute;
            if (firstMinute < 0) firstMinute = value;
            // 跨零点：后面的时间比前面小，按次日算
            if (value < lastMinute) value += 24 * 60L;
            lastMinute = value;
        }
        if (firstMinute < 0) {
            return new long[]{fallbackStart, fallbackEnd};
        }
        java.util.Calendar day = java.util.Calendar.getInstance();
        day.setTimeInMillis(dayAnchorMs);
        day.set(java.util.Calendar.HOUR_OF_DAY, 0);
        day.set(java.util.Calendar.MINUTE, 0);
        day.set(java.util.Calendar.SECOND, 0);
        day.set(java.util.Calendar.MILLISECOND, 0);
        long dayStart = day.getTimeInMillis();
        long start = dayStart + firstMinute * 60_000L;
        long end = dayStart + lastMinute * 60_000L;
        // 一行只有分钟精度：给这段内容至少 1 分钟，别显示成 0 秒的区间
        if (end <= start) end = start + 60_000L;
        return new long[]{start, end};
    }

    /** 清洗 markdown 代码块标记 */
    private static String cleanMarkdown(String raw) {
        if (raw == null) return null;
        return raw.replace("/* markdown */", "").trim()
                .replace("\u0060\u0060\u0060json", "").replace("\u0060\u0060\u0060", "").trim();
    }

    /** 分块并加重叠：每块 chunkSize 字符，块间 overlapSize 字符重叠 */
    private static List<String> splitWithOverlap(String text, int chunkSize, int overlapSize) {
        List<String> chunks = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + chunkSize, text.length());
            int searchStart = Math.max(start, end - 200);
            for (int i = end - 1; i >= searchStart; i--) {
                char c = text.charAt(i);
                if (c == '。' || c == '？' || c == '！' || c == '\n') {
                    end = i + 1;
                    break;
                }
            }
            chunks.add(text.substring(start, end));
            start = end - overlapSize;
            if (start <= 0) start = end;
            if (start >= text.length()) break;
        }
        return chunks;
    }

    /** 从抽取 JSON 中提取 summary 字段 */
    private static String extractSummaryField(String raw) {
        if (raw == null) return "";
        try {
            com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(raw).getAsJsonObject();
            return obj.has("summary") ? obj.get("summary").getAsString() : "";
        } catch (Throwable e) {
            return "";
        }
    }

}