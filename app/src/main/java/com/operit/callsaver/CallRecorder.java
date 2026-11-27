package com.operit.callsaver;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 通话归档器 v2。
 *
 * ===== v1 的解析 bug =====
 * 从 phone-call-detail 页面的 index.web.bundle 反编译出的真实结构：
 *
 *   { data: { content: { transcript: [...] , ... } , summary, audio_url } }
 *
 * 而 v1 只在**顶层**找 o.opt("transcript")，在真实返回里必然取不到；
 * 更糟的是 content 本身常常是一段「被转义过的 JSON 字符串」，
 * v1 直接把它当对象处理，保险起见走 catch 分支 → 什么都没存。
 *
 * v2 改成逐层下钻：顶层找不到就往 content / data / result 里递归找，
 * 每一层都先尝试把「字符串形态的 JSON」解析成对象。
 */
public final class CallRecorder {

    public static final class Call {
        public final String requestId;
        public final File dir;

        public String title = "";
        public String content = "";
        public String state = "";
        public String modelState = "";
        public String summary = "";
        public String audioUrl = "";
        public String transcriptJson = "";
        public int transcriptCount = 0;
        public boolean isFinal = false;
        public long startedMs = 0;
        public long endedMs = 0;
        public int cardVersion = 0;

        public String writtenSig = "";
        public boolean audioTried = false;

        Call(String requestId, File dir) {
            this.requestId = requestId;
            this.dir = dir;
        }

        public String baseName() {
            String t = CallUtil.safe(title, 36);
            String stamp = startedMs > 0
                    ? new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(startedMs))
                    : "unknown";
            String tail = requestId.length() > 8
                    ? requestId.substring(requestId.length() - 8) : requestId;
            return stamp + "_" + t + "_" + tail;
        }
    }

    private static final Map<String, Call> CALLS = new LinkedHashMap<String, Call>();

    /** 可能承载转写的字段名，按优先级。 */
    private static final String[] CONTENT_KEYS = {"content", "data", "result", "detail", "call_detail"};

    private CallRecorder() {
    }

    public static synchronized Call obtain(String requestId) {
        if (requestId == null || requestId.length() == 0) return null;
        Call c = CALLS.get(requestId);
        if (c != null) return c;
        File d = CallUtil.dir(requestId);
        c = new Call(requestId, d);
        CALLS.put(requestId, c);
        return c;
    }

    // ============================ 卡片 ============================

    public static synchronized void feedCard(String raw) {
        if (raw == null) return;
        String data = CallUtil.unescape(raw);
        if (data == null) return;
        try {
            String rid = CallUtil.findRequestId(data);
            if (rid == null) return;
            Call c = obtain(rid);
            if (c == null) return;

            // ---- 主路径：字段级正则提取 ----
            // keva 的 .blk 是多段拼接，相邻对象会互相切断，
            // 用「第一个{ 到 最后一个}」去解析必然垮，只能按字段取。
            String st = pick(data, "\"state\":\"([A-Z_]+)\"");
            if (st != null) c.state = st;
            String ms = pick(data, "\"model_state\":\"((?:[^\"\\\\]|\\\\.)*)\"");
            if (ms != null) c.modelState = unesc(ms);

            String title = pick(data, "\"title\":\"((?:[^\"\\\\]|\\\\.)*)\"");
            if (title != null && title.length() > 0) c.title = unesc(title);
            String content = pick(data, "\"content\":\"((?:[^\"\\\\]|\\\\.)*)\"");
            if (content != null && content.length() > 0) c.content = unesc(content);

            long s = pickLong(data, "\"call_started_at_ms\":(\\d+)");
            if (s > 0) c.startedMs = (c.startedMs == 0) ? s : Math.min(c.startedMs, s);
            long e = pickLong(data, "\"call_ended_at_ms\":(\\d+)");
            if (e > 0) c.endedMs = Math.max(c.endedMs, e);
            long dur = pickLong(data, "\"duration_ms\":(\\d+)");
            if (dur > 0 && c.startedMs > 0 && c.endedMs == 0) c.endedMs = c.startedMs + dur;

            // ---- 辅路径：能整体解析就再补一遍（拿到更规范的字段） ----
            JSONObject o = asObject(data);
            if (o != null) {
                JSONObject card = o.optJSONObject("card");
                if (card == null) card = o;
                String t2 = firstString(card, "title");
                if (t2 != null && (c.title.length() == 0 || t2.length() > c.title.length())) c.title = t2;
                String sum = firstString(card, "summary");
                if (sum != null && sum.length() > c.summary.length()) c.summary = sum;
                String au = firstString(card, "audio_url");
                if (au != null && c.audioUrl.length() == 0) c.audioUrl = au;
            }

            flush(c);
        } catch (Throwable t) {
        }
    }

    /** 正则取一个分组。 */
    private static String pick(String s, String rx) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(rx).matcher(s);
            if (m.find()) return m.group(1);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static long pickLong(String s, String rx) {
        String v = pick(s, rx);
        if (v == null) return 0;
        try {
            return Long.parseLong(v);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String unesc(String s) {
        String u = CallUtil.unescape(s);
        return u == null ? s : u;
    }

    // ============================ 详情 ============================

    public static synchronized void feedDetail(String raw) {
        if (raw == null || raw.length() == 0) return;
        String rid = CallUtil.findRequestId(raw);
        if (rid == null) return;
        Call c = obtain(rid);
        if (c == null) return;

        int before = c.transcriptCount;
        int beforeSum = c.summary.length();
        String beforeAudio = c.audioUrl;

        try {
            JSONObject root = asObject(raw);
            if (root == null) {
                return;
            }
            deepScan(c, root, 0);
        } catch (Throwable t) {
        }

        boolean changed = before != c.transcriptCount
                || beforeSum != c.summary.length()
                || !beforeAudio.equals(c.audioUrl);
        if (changed) {
        }
        flush(c);
    }

    /**
     * 递归下钻。真实结构是 data.content.transcript，
     * 且 content 常被序列化成一个字符串，这里每层都尝试还原。
     */
    private static void deepScan(Call c, JSONObject o, int depth) {
        if (o == null || depth > 6) return;

        String sum = firstString(o, "summary");
        if (sum != null && sum.trim().length() > c.summary.length()) c.summary = sum.trim();

        String au = firstString(o, "audio_url");
        if (au != null && au.trim().length() > 0 && c.audioUrl.length() == 0) {
            c.audioUrl = au.trim();
        }

        long s = o.optLong("call_started_at_ms", 0);
        if (s > 0 && c.startedMs == 0) c.startedMs = s;
        long e = o.optLong("call_ended_at_ms", 0);
        if (e > 0) c.endedMs = Math.max(c.endedMs, e);
        if (o.has("is_final")) c.isFinal = o.optBoolean("is_final", false);

        // 本层直接带 transcript
        Object tr = o.opt("transcript");
        if (tr != null) takeTranscript(c, tr);

        // 往可能的容器字段里钻
        for (String k : CONTENT_KEYS) {
            if (!o.has(k) || o.isNull(k)) continue;
            Object v = o.opt(k);
            if (v instanceof JSONObject) {
                deepScan(c, (JSONObject) v, depth + 1);
            } else if (v instanceof JSONArray) {
                JSONArray arr = (JSONArray) v;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it != null) deepScan(c, it, depth + 1);
                }
            } else if (v instanceof String) {
                String sv = (String) v;
                if (sv.length() > 2 && (sv.trim().startsWith("{") || sv.trim().startsWith("["))) {
                    JSONObject sub = asObject(sv);
                    if (sub != null) deepScan(c, sub, depth + 1);
                }
            }
        }
    }

    /** transcript 可能是数组、可能是字符串、可能是 {transcript:[...]}。 */
    private static void takeTranscript(Call c, Object tr) {
        if (tr == null) return;
        if (tr instanceof JSONArray) {
            mergeTranscriptArray(c, (JSONArray) tr);
        } else if (tr instanceof JSONObject) {
            JSONObject o = (JSONObject) tr;
            JSONArray arr = o.optJSONArray("transcript");
            if (arr != null) mergeTranscriptArray(c, arr);
            if (o.has("is_final")) c.isFinal = o.optBoolean("is_final", false);
        } else if (tr instanceof String) {
            String s = ((String) tr).trim();
            if (s.length() == 0) return;
            if (s.startsWith("[")) {
                try {
                    mergeTranscriptArray(c, new JSONArray(CallUtil.unescape(s)));
                } catch (Throwable ignored) {
                }
            } else if (s.startsWith("{")) {
                JSONObject sub = asObject(s);
                if (sub != null) takeTranscript(c, sub);
            }
        }
    }

    private static void mergeTranscriptArray(Call c, JSONArray arr) {
        if (arr == null || arr.length() == 0) return;
        if (arr.length() < c.transcriptCount) return;
        JSONArray picked = arr;
        if (arr.length() == c.transcriptCount && c.transcriptJson.length() > 0) {
            if (arr.toString().length() <= c.transcriptJson.length()) return;
        }
        c.transcriptJson = picked.toString();
        c.transcriptCount = picked.length();
        c.writtenSig = "";
    }

    // ============================ 落盘 ============================

    public static synchronized void flush(Call c) {
        if (c == null) return;
        try {
            if (!c.dir.exists()) c.dir.mkdirs();
            String sig = c.transcriptCount + "|" + c.transcriptJson.length() + "|"
                    + c.summary.length() + "|" + c.audioUrl.length() + "|"
                    + c.state + "|" + c.title + "|" + c.endedMs;
            if (sig.equals(c.writtenSig)) return;
            c.writtenSig = sig;

            String base = c.baseName();
            CallUtil.write(new File(c.dir, base + ".txt"), buildTxt(c));
            CallUtil.write(new File(c.dir, base + ".md"), buildMd(c));
            CallUtil.write(new File(c.dir, base + ".json"), buildJson(c));
            if (c.transcriptJson.length() > 0) {
                CallUtil.write(new File(c.dir, base + ".transcript.json"),
                        CallUtil.pretty(c.transcriptJson));
            }
            // 清理同目录下旧命名的副本（title 未定时写出的 unknown_* 等）
            cleanupStale(c, base);
            // 有 URL 就尝试下载；本地已有文件时 downloadAudio 内部会自己跳过
            if (c.audioUrl.length() > 0) {
                downloadAudio(c, c.audioUrl);
            }
        } catch (Throwable t) {
        }
    }

    /** 删掉同目录下旧命名的残留副本，只保留当前 baseName 的文件。 */
    private static void cleanupStale(Call c, String base) {
        try {
            File[] fs = c.dir.listFiles();
            if (fs == null) return;
            for (File f : fs) {
                String n = f.getName();
                if (!n.endsWith(".txt") && !n.endsWith(".md") && !n.endsWith(".json")) continue;
                if (n.startsWith(base)) continue;
                // 只清理本通话自己的旧版本（带同一 rid 尾部）
                String tail = c.requestId.length() > 8
                        ? c.requestId.substring(c.requestId.length() - 8) : c.requestId;
                if (n.contains(tail)) {
                    f.delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String buildTxt(Call c) {
        StringBuilder sb = new StringBuilder();
        sb.append("商户：").append(c.title).append('\n');
        sb.append("任务：").append(c.content).append('\n');
        sb.append("开始：").append(CallUtil.ts(c.startedMs / 1000L)).append('\n');
        sb.append("结束：").append(CallUtil.ts(c.endedMs / 1000L)).append('\n');
        sb.append("时长：").append(CallUtil.msToClock(c.endedMs - c.startedMs)).append('\n');
        sb.append("状态：").append(c.state).append(' ').append(c.modelState).append('\n');
        sb.append("rid：").append(c.requestId).append('\n');
        sb.append("条目：").append(c.transcriptCount).append('\n');
        if (c.audioUrl.length() > 0) sb.append("录音：").append(c.audioUrl).append('\n');
        sb.append('\n');
        if (c.summary.length() > 0) {
            sb.append("===== 摘要 =====\n").append(c.summary).append("\n\n");
        }
        sb.append("===== 通话转写 =====\n").append(renderLines(c));
        return sb.toString();
    }

    private static String renderLines(Call c) {
        if (c.transcriptJson.length() == 0) return "（暂无转写内容）\n";
        StringBuilder sb = new StringBuilder();
        try {
            JSONArray arr = new JSONArray(c.transcriptJson);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject e = arr.optJSONObject(i);
                if (e == null) continue;
                String t = firstString(e, "timestamp");
                String sp = firstString(e, "speaker");
                String tx = firstString(e, "text");
                sb.append('[').append(t == null ? "-" : t).append("] ")
                        .append(sp == null ? "-" : sp).append("：")
                        .append(tx == null ? "" : tx).append('\n');
            }
        } catch (Throwable t) {
            sb.append(c.transcriptJson);
        }
        return sb.toString();
    }

    private static String buildMd(Call c) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(c.title.length() > 0 ? c.title : "未知商户").append("\n\n");
        sb.append("- 时间：").append(CallUtil.ts(c.startedMs / 1000L)).append('\n');
        sb.append("- 时长：").append(CallUtil.msToClock(c.endedMs - c.startedMs)).append('\n');
        sb.append("- 任务：").append(c.content).append('\n');
        sb.append("- 状态：").append(c.state).append('\n');
        sb.append("- 条目：").append(c.transcriptCount).append('\n');
        if (c.audioUrl.length() > 0) sb.append("- 录音：").append(c.audioUrl).append('\n');
        sb.append('\n');
        if (c.summary.length() > 0) {
            sb.append("## 摘要\n\n").append(c.summary).append("\n\n");
        }
        sb.append("## 转写\n\n```\n").append(renderLines(c)).append("```\n");
        return sb.toString();
    }

    private static String buildJson(Call c) {
        try {
            JSONObject o = new JSONObject();
            o.put("request_id", c.requestId);
            o.put("title", c.title);
            o.put("content", c.content);
            o.put("state", c.state);
            o.put("model_state", c.modelState);
            o.put("call_started_at", CallUtil.ts(c.startedMs / 1000L));
            o.put("call_ended_at", CallUtil.ts(c.endedMs / 1000L));
            o.put("duration_clock", CallUtil.msToClock(c.endedMs - c.startedMs));
            o.put("summary", c.summary);
            o.put("audio_url", c.audioUrl);
            o.put("transcript_entries", c.transcriptCount);
            o.put("is_final", c.isFinal);
            if (c.transcriptJson.length() > 0) {
                try {
                    o.put("transcript", new JSONArray(c.transcriptJson));
                } catch (Throwable t) {
                    o.put("transcript", c.transcriptJson);
                }
            }
            return CallUtil.pretty(o.toString());
        } catch (Throwable t) {
            return "{}";
        }
    }

    // ============================ 录音 ============================

    // ============================ 音频 ============================

    /** 按魔数判断音频类型，返回扩展名或 null。 */
    private static String detectAudio(byte[] b) {
        if (b.length < 12) return null;
        if (b[0] == 0x49 && b[1] == 0x44 && b[2] == 0x33) return ".mp3";
        if ((b[0] & 0xff) == 0xff && (b[1] & 0xe0) == 0xe0) return ".mp3";
        if (b[0] == 0x52 && b[1] == 0x49 && b[2] == 0x46 && b[3] == 0x46
                && b[8] == 0x57 && b[9] == 0x41 && b[10] == 0x56 && b[11] == 0x45) return ".wav";
        if (b[0] == 0x4f && b[1] == 0x67 && b[2] == 0x67 && b[3] == 0x53) return ".ogg";
        if (b[4] == 0x66 && b[5] == 0x74 && b[6] == 0x79 && b[7] == 0x70) return ".m4a";
        if (b[0] == 0x23 && b[1] == 0x21 && b[2] == 0x41 && b[3] == 0x4d && b[4] == 0x52) return ".amr";
        if (b[0] == 0x66 && b[1] == 0x4c && b[2] == 0x61 && b[3] == 0x43) return ".flac";
        return null;
    }

    /** 取最近开始的一通。 */
    private static Call latestCall() {
        Call best = null;
        long t = -1;
        for (Call c : CALLS.values()) {
            if (c.startedMs > t) { t = c.startedMs; best = c; }
        }
        return best;
    }

    // ============================ TTNet 缓存收养 ============================

    /** 已处理过的缓存文件 -> 当时长度，避免重复搬运。 */
    private static final java.util.HashMap<String, Long> ADOPTED =
            new java.util.HashMap<String, Long>();

    /** 上一次看到的长度，用于判断文件是否已停止写入。 */
    private static final java.util.HashMap<String, Long> LAST_LEN =
            new java.util.HashMap<String, Long>();

    /**
     * 返回「已处理完」的长度；未处理过返回 -1。
     * 额外防抖：同一文件长度连续两次扫描相同，才认为写入结束，
     * 避免把 TTNet 还在追加的半截文件当成完整录音复制走。
     */
    public static synchronized long handledLen(File f) {
        String p = f.getAbsolutePath();
        Long done = ADOPTED.get(p);
        if (done != null) return done;
        long len = f.length();
        Long prev = LAST_LEN.get(p);
        LAST_LEN.put(p, len);
        if (prev == null || prev != len) {
            // 还在变化，本轮不处理
            return len;
        }
        return -1;
    }

    /**
     * 处理一个 TTNet 缓存文件：识别是否为音频，是则复制到对应通话目录。
     *
     * 实测该缓存就是标准 WAV（RIFF/WAVE, PCM 2ch 16000Hz 16bit），
     * 文件名是内容哈希，与 request_id 无关联。
     * 因此归属策略：按时长就近匹配，匹配不上就挂到最近一通。
     */
    public static synchronized void tryAdoptCacheFile(File f) {
        String path = f.getAbsolutePath();
        long len = f.length();
        ADOPTED.put(path, len);

        byte[] head = readHead(f, 44);
        if (head == null) return;
        String ext = detectAudio(head);
        if (ext == null) return;

        // WAV 的话顺便把时长算出来，用于匹配通话
        double durSec = 0;
        int rate = 0, ch = 0, bits = 0;
        if (".wav".equals(ext) && head.length >= 36) {
            try {
                rate = ((head[24] & 0xff) | ((head[25] & 0xff) << 8)
                        | ((head[26] & 0xff) << 16) | ((head[27] & 0xff) << 24));
                ch = (head[22] & 0xff) | ((head[23] & 0xff) << 8);
                bits = (head[34] & 0xff) | ((head[35] & 0xff) << 8);
                int byterate = (head[28] & 0xff) | ((head[29] & 0xff) << 8)
                        | ((head[30] & 0xff) << 16) | ((head[31] & 0xff) << 24);
                if (byterate > 0) durSec = (len - 44.0) / byterate;
            } catch (Throwable ignored) {
            }
        }

        Call c = pickByDuration(durSec);
        if (c == null) {
            return;
        }

        File out = new File(c.dir, "recording" + ext);
        if (!c.dir.exists()) c.dir.mkdirs();
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            java.io.FileOutputStream os = new java.io.FileOutputStream(out);
            byte[] buf = new byte[65536];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                total += n;
            }
            os.flush();
            os.close();
            in.close();

            String info = String.format(Locale.US,
                    "%s %.1fMB %.0fs %dHz/%dch/%dbit",
                    ext, total / 1048576.0, durSec, rate, ch, bits);

            CallUtil.append(new File(c.dir, "audio_info.txt"),
                    f.getName() + "\n" + info + "\n" + out.getName() + " " + total + "B\n");
            c.writtenSig = "";
            flush(c);
        } catch (Throwable t) {
        }
    }

    /** 按录音时长匹配通话（序号越接近越可能）。 */
    private static Call pickByDuration(double durSec) {
        Call best = null;
        double bestDiff = Double.MAX_VALUE;
        for (Call c : CALLS.values()) {
            if (c.endedMs <= c.startedMs) continue;
            double callSec = (c.endedMs - c.startedMs) / 1000.0;
            if (callSec <= 0) continue;
            double diff = Math.abs(callSec - durSec);
            // 允许 30% 偏差
            if (diff > Math.max(10.0, callSec * 0.35)) continue;
            if (diff < bestDiff) {
                bestDiff = diff;
                best = c;
            }
        }
        return best != null ? best : latestCall();
    }

    /** 读文件头若干字节。 */
    private static byte[] readHead(File f, int n) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            byte[] b = new byte[n];
            int off = 0;
            while (off < n) {
                int r = in.read(b, off, n - off);
                if (r <= 0) break;
                off += r;
            }
            if (off < 12) return null;
            if (off == n) return b;
            byte[] s = new byte[off];
            System.arraycopy(b, 0, s, 0, off);
            return s;
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static void downloadAudio(final Call c, final String url) {
        if (url == null || !url.startsWith("http")) return;
        String low = url.toLowerCase();
        String ext = ".mp3";
        if (low.contains("mime_type=audio_mpeg") || low.contains(".mp3")) ext = ".mp3";
        else if (low.contains(".m4a")) ext = ".m4a";
        else if (low.contains(".aac")) ext = ".aac";
        else if (low.contains(".wav")) ext = ".wav";
        else if (low.contains(".amr")) ext = ".amr";
        final File target = new File(c.dir, "recording" + ext);
        if (target.exists() && target.length() > 1024) return;
        final String fname = target.getName();
        new Thread(new Runnable() {
            @Override
            public void run() {
                java.io.InputStream in = null;
                java.io.FileOutputStream out = null;
                try {
                    java.net.HttpURLConnection conn =
                            (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(60000);
                    conn.setInstanceFollowRedirects(true);
                    conn.setRequestProperty("User-Agent",
                            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36");
                    int code = conn.getResponseCode();
                    if (code != 200 && code != 206) {
                        CallUtil.append(new File(c.dir, "download.log"), "HTTP " + code + "\n");
                        return;
                    }
                    in = conn.getInputStream();
                    out = new java.io.FileOutputStream(target);
                    byte[] buf = new byte[8192];
                    int n;
                    long total = 0;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                    }
                    out.flush();
                    CallUtil.append(new File(c.dir, "download.log"),
                            "OK " + total + "B -> " + fname + "\n");
                } catch (Throwable t) {
                    CallUtil.append(new File(c.dir, "download.log"), "ERR " + t + "\n");
                } finally {
                    close(in);
                    close(out);
                }
            }
        }, "callsaver-dl").start();
    }

    private static void close(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ============================ 工具 ============================

    /** 把可能是「字符串形态 JSON」的文本还原成 JSONObject。 */
    private static JSONObject asObject(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.length() == 0) return null;
        int b = t.indexOf('{');
        if (b < 0) return null;
        // 截到最后一个 }，容忍前后杂质
        int e = t.lastIndexOf('}');
        if (e > b) t = t.substring(b, e + 1);
        try {
            return new JSONObject(t);
        } catch (Throwable ignored) {
        }
        // 再试一次：整体反转义后解析
        try {
            String un = CallUtil.unescape(t);
            int b2 = un.indexOf('{');
            int e2 = un.lastIndexOf('}');
            if (b2 >= 0 && e2 > b2) return new JSONObject(un.substring(b2, e2 + 1));
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String firstString(JSONObject o, String k) {
        if (o == null || !o.has(k) || o.isNull(k)) return null;
        String v = o.optString(k, "");
        return v.length() == 0 ? null : v;
    }

    public static synchronized int count() {
        return CALLS.size();
    }

    public static synchronized List<String> ids() {
        return new ArrayList<String>(CALLS.keySet());
    }
}