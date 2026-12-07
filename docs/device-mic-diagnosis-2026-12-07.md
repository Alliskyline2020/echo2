# 2026-12-07 设备实测记录：麦克风输入近乎静音

设备：StepX PZ261A（pandora，Android 16，arm64）。APK 由 `build.ps1`（R8 收缩）构建，覆盖安装。
本次目的是验证从「录声纹 → 常驻采集 → ASR → 抽取」的完整链路，结果卡在链路最前端。

## 现象

1. 所有已整理段的转写都是纯标点，没有任何文字：

   ```json
   {"durationMs":22800,"state":"done","transcript":"。"}
   {"durationMs":86080,"state":"done","transcript":"。 。 。 。"}
   ```

2. 抽取侧因此只能报「转写内容过于简短 / 转写内容不明确」：

   ```
   I echo-pipeline: extraction in: len=73 head={   "summary": "转写内容过于简短，无法提取有效待办或记忆。",
   I echo-pipeline: 内容为噪声/无关，跳过活动摘要
   ```

3. 声纹判定对主人只有 0.07 ~ 0.13（阈值 0.62）：

   ```
   I echo-voice: 声纹 owner 相似度=0.086 / 0.109 / 0.134
   ```

## 定位过程

拉回设备上 3 段录音做电平与频谱分析（`re-tools/echo-analyze-wav.py`）：

| 文件 | 时长 | 峰值 | 中位电平 | 高于底噪 12dB 的帧 | 300–3000Hz 能量 |
|---|---|---|---|---|---|
| a2a3a01b….wav | 23.9s | -42.4dBFS | -54.5 | 1/119 (1%) | 33% |
| b0f8eae7….wav | 54.6s | -43.3dBFS | -55.6 | 6/273 (2%) | 30% |
| t.wav（更早） | 22.8s | -49.3dBFS | -56.1 | 0/114 (0%) | 32% |

正常说话的录音峰值应在 -35 ~ -10 dBFS、且大量帧比底噪高 15dB 以上。这里的音频是**平坦的底噪**。

再直接看音频 HAL 的实时输入电平（录音进行中）：

```
Input thread ... type 3 (RECORD)
  Input device: 0x80000004 (AUDIO_DEVICE_IN_BUILTIN_MIC, @:bottom)
  Audio source: 6 (AUDIO_SOURCE_VOICE_RECOGNITION)
  Signal power history (分辨率 1s，单位 dBFS):
    12-07 17:41:14  -54.0 -53.8 -54.3 -55.4 -55.1 -55.6 -54.7 -53.2 -56.0 -55.0
    12-07 17:42:04  -55.4 -55.4 -52.7 -52.3 -54.9 -54.3 -53.3 -53.5 -54.0 -52.1
```

**结论：麦克风驱动层交给应用的就是 -52 ~ -58 dBFS 的底噪。** 不是 VAD、不是 ASR、不是声纹模型的问题——是输入里没有人声，所以：
- SenseVoice 对噪声输出「。」；
- CAM++ 对噪声算出的向量与声纹质心余弦约 0.1；
- Gemma 只能说「内容过于简短」。

### 补充（同日 18:12 发现，修正上面的判断）

17:49 / 17:57 / 17:59 三段活动里其实**有真实转写**：

```
[17:49][未识别] 一会帮我记一下，7点半左右要去点一个外卖。 。 。
[17:58][未识别] 。 证实决书并年。
[18:01][未识别] 片然后我觉得。 然后对起我就是去年。 去所我会给看一下还有题。
```

所以麦克风不是被完全静音，而是**灵敏度极低**：贴近说话（近场）能进去一点，手机放桌上（远场）就只剩 -55dBFS 的底噪。
配合 `SILENT_DBFS=-45f` 的诊断日志，可以区分「远场没声音」和「麦克风坏了」。

同期系统状态：`appops get dev.echo.app RECORD_AUDIO` → `Uid mode: foreground`、`allow (running)`，权限正常；
StepOS 冻结日志里我们持有 `FLAG_USING_MIC`，说明系统认可我们在录音。

## 可疑原因（按可能性排序，均未验证）

1. **系统语音助手占用麦克风**。`com.stepos.ability/.voicewakeup.service.VoiceWakeupService` 正被 `com.stepos.ailauncher` 绑定（语音唤醒常驻）。部分国产 ROM 在语音唤醒开启时，第三方录音只能拿到静音/底噪。`settings secure` 里 `always_on_voice_enabled=0`，但服务仍在跑，值得确认设置里的「语音唤醒 / AI 聆听」开关。
2. **麦克风物理遮挡**（壳、贴膜、手握底部麦克风孔）。
3. **音频源不匹配**。当前 `micProfile=voice-recognition`（`AUDIO_SOURCE_VOICE_RECOGNITION`）。某些平台该源会被 HAL 大幅衰减，换成 `unprocessed` / `voice-communication` 可能恢复。
4. **StepOS 的第三方录音限制**（隐私开关）。

## 下次复测步骤（按顺序，任一步恢复正常即可停）

0. 复现当前电平，确认仍是静音：

   ```powershell
   & D:\re-tools\adb-run.ps1 -Script D:\re-tools\echo-mic-level.sh -Su
   # 或直接看 HAL：
   adb shell "su -c 'dumpsys media.audio_flinger | sed -n \"/type 3 (RECORD)/,/Signal power/p\"'"
   ```

1. 换音频源（改 `settings.json` 的 `micProfile`，重装/重启 App 生效）：

   ```powershell
   # 先 force-stop，再改文件，再启动
   adb shell "su -c 'am force-stop dev.echo.app'"
   adb shell "su -c 'sed -i s/voice-recognition/unprocessed/ /data/data/dev.echo.app/files/data/settings.json'"
   adb shell am start -n dev.echo.app/.MainActivity
   ```

   依次试 `unprocessed`、`voice-communication`，每次说一句话后看 HAL 电平是否到 -30dBFS 以上。

2. 关闭「语音唤醒 / AI 聆听」后再测一次（设置里，或临时 `am force-stop com.stepos.ability` 验证）。
3. 去掉手机壳、对底部麦克风孔直接说话。
4. 用系统自带录音机录一段，若同样静音 → 硬件/ROM 层问题，与本 App 无关。
5. 若确认是「灵敏度低」而不是「被静音」：在送 ASR 之前做软件增益（按段内峰值归一化到约 -6dBFS，带噪声门），
   远场语音也可能救回来；这属于 Pipeline 侧改动，不需要改音频源。

## 已加入的诊断日志

`RecorderService.handleSegment` 现在对每段做电平体检（阈值 -45dBFS）：

```
W echo-rec: 段 <uuid>.wav 近乎静音 rms=-54.2dBFS 时长=30s 连续静音段=2
E echo-rec: 连续 3 段近乎静音：麦克风可能被语音助手/其他应用占用或被遮挡
```

连续 3 段触发时还会把通知文案改成「麦克风没有收到声音，检查是否被占用」，界面上也能看到。
查看方式：

```powershell
adb logcat -s echo-rec:V echo-voice:V echo-pipeline:V echo-asr:V
```

## 附：模型清单现状

设备目录 `/sdcard/Android/data/dev.echo.app/files/`：

| 文件 | 状态 |
|---|---|
| sensevoice-model.onnx / sensevoice-tokens.txt | 已装（228MB） |
| gemma-4-E2B-it.litertlm | 已装（2.4GB） |
| embeddinggemma-2-740m.litertlm | 已装（462MB） |
| campplus_zh.onnx | 已装（27MB，用 sherpa 的 `3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx` 改名） |
| silero_vad.onnx | **缺**，`echo-vad: silero_vad.onnx 不存在，降级到手写 VAD` |
| bge_small_zh_v15_int8.onnx / bge_vocab.txt | **缺**（`BgeEmbedder` 目前是骨架，注释说明需 Gradle 加 onnxruntime-android） |

Gemma 抽取本身跑通：`echo-pipeline` 能拿到结构化 JSON 并写入，说明 R8 收缩后的 APK 在真机上模型加载、推理、JSON 解析都正常。
