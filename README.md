# 小豆通话归档

Xposed/LSPosed 模块，自动保存**小豆**（豆包旗下个人助理 App）代为拨打的电话录音与逐句转写。

### [⬇ 下载 APK（最新版 v8.0）](https://github.com/yun-TvT/xiaodou/releases/latest)

> 仓库里是源码，**安装包在 Releases 页面**。点上面链接 → `Assets` → `xiaodou-callsaver-v8.0.apk`

| | |
|---|---|
| 作用域 | `com.larus.doubaom`（小豆，与豆包 `com.larus.nova` 是两个独立 App） |
| 模块包名 | `com.operit.callsaver` |
| 输出目录 | `/sdcard/Download/DoubaoCallSaver/<request_id>/` |
| 最低版本 | Android 5.0 (API 21) |

## 它解决的问题

小豆打电话不是手机拨号，也不是你和 AI 对话，而是 **AI 替你去跟商家通话**。通话在云端进行，本机只收到一个卡片状态：

```json
{"request_id":"catp1_...","state":"ENDED","title":"某某酒店","call_started_at_ms":...}
```

录音和转写都在服务端，只能靠 `get_call_detail` 按需拉取。**不点播放就没有任何音频下发到手机**，过期后服务端也不再返回。

本模块在音频落盘的那一刻把它截下来，永久留存。

## 输出内容

一通电话一个目录：

```
/sdcard/Download/DoubaoCallSaver/catp1_2de6582915bcda52e014a57000e05fcc/
├── recording.wav                                    完整录音
├── 20261127_181541_周二娃老火锅_00e05fcc.txt         转写 + 摘要
├── 20261127_181541_周二娃老火锅_00e05fcc.md
├── 20261127_181541_周二娃老火锅_00e05fcc.json        结构化字段
└── audio_info.txt                                   音频来源与参数
```

录音是标准的 **WAV / PCM / 16kHz / 双声道 / 16bit**，任何播放器都能直接打开。

## 工作原理

核心发现：小豆的音频由 **TTNet** 缓存到磁盘，文件名是内容哈希。

```
/data/data/com.larus.doubaom/cache/uz_<随机hash>/video_cache/<hash>.mdl
```

这些 `.mdl` 文件头部就是 `RIFF/WAVE`，本质是完整 WAV。模块每 2.5 秒扫描缓存目录，按魔数识别音频、解析 WAV 头算出时长，再按时长匹配到对应通话，复制归档。

```
       ┌──────────────────────────────────────┐
       │ 小豆 App                              │
       │  ┌─────────┐    ┌──────────────────┐ │
       │  │ get_call │───▶│ 云端通话服务      │ │
       │  │ _detail  │◀───│ 转写 / 摘要 / URL │ │
       │  └─────────┘    └──────────────────┘ │
       │        │                              │
       │        ▼                              │
       │  ┌──────────────────┐                │
       │  │ TTNet 下载音频    │                │
       │  │ ↓                 │                │
       │  │ video_cache/*.mdl │◀─── 本模块扫描 ────▶ 复制到 Download
       │  └──────────────────┘                │
       └──────────────────────────────────────┘
```

### 数据来源（多路冗余）

| 通路 | Hook 点 | 作用 |
|---|---|---|
| A | `MCPAppGatewayAdapter.l(String,String)` | `get_call_detail` 的同步出口 |
| B | `KevaImpl.storeString*` | 通话卡片状态机（状态/起止时间/商户名） |
| C | `MCPAppBridge` | applet 沙箱回调 |
| D | `Gson` 的 `toString()` | 结构化数据兜底 |
| I | **缓存目录扫描** | **音频本体（唯一有效路径）** |
| E | keva `.blk` 回填 | 冷启动补齐历史卡片 |

`E` 通路在启动时直接读 keva 的明文块，把已有通话记录补建目录。

## 安装

1. 安装 APK
2. LSPosed 中启用模块
3. **作用域只勾「小豆」**（不要勾豆包，那是另一个模块的事）
4. 强制停止小豆后重新打开

无需任何手动操作，后台自动工作。

## 补录历史通话

**只有播放过一次的通话才留有缓存。**

想补某通：打开小豆 → 点进那通 → 「查看通话内容」→ 点播放，播几秒即可。2.5 秒内自动归档。

没播放过的通话，音频不会下发到手机，无法获取——这是机制限制，不是缺陷。

## 自己编译

需要 JDK 17 与 Android SDK（platform 34 / build-tools 34）。

```bash
export ANDROID_JAR=/path/to/android-sdk/platforms/android-34/android.jar
export BUILD_TOOLS=/path/to/android-sdk/build-tools/34.0.0
./build.sh
```

产物：`build/xiaodou-callsaver.apk`

## 排错

模块不写日志。如果没生成文件，按顺序确认：

1. LSPosed 里模块是**启用**状态，且作用域勾的是 **小豆**
2. 安装后**强制停止过**小豆
3. `/sdcard/Download/DoubaoCallSaver/` 下有对应 `catp1_*` 目录（说明卡片已抓到，只是音频没到手）
4. 音频缺失 → 是没播放过，或已被缓存淘汰

## 已知限制

- **未播放过的通话抓不到**：服务端按需下发
- **缓存会淘汰**：`video_cache` 有容量上限，但模块是「发现即复制」，播过就已保存
- **依赖缓存目录结构**：已做动态发现（自动识别 `uz_*` / `video*` / `ttnet*`），小豆大改版后可能失效
- **仅适配小豆**：豆包实时语音是另一套机制（PCM 流在本地），需用独立模块

## 与「豆包语音录制」的关系

两者完全独立，可同时启用：

| 模块 | 作用域 | 机制 |
|---|---|---|
| 豆包语音录制 | `com.larus.nova` | Hook TTS 的 PCM 流，逐句存 WAV |
| 小豆通话归档（本仓库） | `com.larus.doubaom` | 扫描 TTNet 缓存，整通存 WAV |

## License

MIT
