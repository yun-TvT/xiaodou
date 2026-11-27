package com.operit.callsaver;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 小豆通话归档 v2 —— Hook 主类。
 *
 * ===== v1 为什么完全没抓到东西（实测定位） =====
 * 把 38 个 dex 全部解出来逐个解析 class_def 表，核对 v1 的每个 Hook 点：
 *
 *  1. Keva：v1 挂 com.bytedance.keva.Keva
 *     → 它是 interface，storeString 是 ABSTRACT（code_off=0）。
 *       Xposed 无法 hook 抽象方法，这条通路从出生就是死的。
 *       真正有方法体的实现在 KevaImpl（classes6.dex, class_def 9149）。
 *
 *  2. JS 桥：v1 列了 7 个候选类
 *     → 其中 6 个在 38 个 dex 里根本不存在
 *       （JsBridge / Bridge / BridgeManager / BdpCoreService / BridgeJson / McpJson）。
 *       这条通路整个是空转。
 *
 *  3. JSON：v1 挂 org.json.JSONObject
 *     → 它是 Android Framework 提供的类，不在 APK 任何 dex 内。
 *       applet 桥实际用 com.google.gson，不是 org.json。
 *
 * ===== v2 的做法：只挂真实存在、且有方法体的点 =====
 *
 *  通路A  MCPAppGatewayAdapter.l(String,String) -> JsonObject
 *         即 callTool 的同步出口，get_call_detail 的返回必经此处。
 *  通路B  KevaImpl.storeString*(String,String)
 *         PhoneCallCard 状态机落盘。
 *  通路C  MCPAppBridge 内 JsonObject/JsonElement 参数方法
 *         applet 沙箱回调兜底。
 *  通路D  Gson 的 JsonObject/JsonElement/JsonArray.toString()
 *         Gson 由 APK 自带（classes18.dex，217 个类），可安全 hook。
 *  通路E  冷启动回填：直接读 keva 的 .blk 明文块。
 */
public class CallHook implements IXposedHookLoadPackage {

    /** 小豆是独立 App，与豆包 com.larus.nova 是两个包，互不干扰。 */
    private static final String PKG_MAIN = "com.larus.doubaom";

    private static final String[] DETAIL_MARKERS = {
            "\"transcript\"", "\"audio_url\"", "\"call_started_at_ms\"", "\"summary\""
    };
    private static final String CARD_MARKER = "\"phone_call_card\"";

    private static final Set<Integer> SEEN = new HashSet<Integer>();
    private static final Set<String> HOOKED = new HashSet<String>();
    private static volatile boolean inited = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        try {
            if (lp.packageName == null) return;
            if (!lp.packageName.equals(PKG_MAIN) && !lp.packageName.startsWith(PKG_MAIN + ":")) return;
            if (lp.classLoader == null) return;

            synchronized (CallHook.class) {
                if (inited) return;
                inited = true;
            }


            hookGateway(lp);
            hookKevaImpl(lp);
            hookMcpBridge(lp);
            hookGson(lp);
            // 实测：OkHttp 与 MediaPlayer 都不命中（小豆用 TTNet + 字节自研播放器），
            // 唯一稳定可靠的位置是 TTNet 把音频缓存到磁盘的那一刻，见 hookCacheScanner。
            hookCacheScanner(lp);
            // 注意：不要 hook AudioTrack.write。
            // 它是进程级全局的，小豆进程里所有音频（提示音、其他 TTS、
            // 后台播放）都会流进来，混成一个几百 MB 的杂音文件。
            // 实测过一次：48 秒通话录成 374MB / 130 分钟。已彻底移除。

            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(3500);
                    } catch (Throwable ignored) {
                    }
                    backfill();
                }
            }, "callsaver-backfill").start();

        } catch (Throwable t) {
        }
    }

    // ================= 通路A：MCPAppGatewayAdapter（核心） =================

    private void hookGateway(XC_LoadPackage.LoadPackageParam lp) {
        final String cn = "com.bytedance.ai.mcp.app.gateway.MCPAppGatewayAdapter";
        try {
            Class<?> c = XposedHelpers.findClass(cn, lp.classLoader);
            int n = 0;
            for (Method m : c.getDeclaredMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != 2 || pt[0] != String.class || pt[1] != String.class) continue;
                final boolean isL = "l".equals(m.getName());
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            note(isL ? "A:l" : "A:x", String.valueOf(p.args[0]), String.valueOf(p.args[1]));
                        } catch (Throwable ignored) {
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Object r = p.getResult();
                            if (r == null) return;
                            dispatch(String.valueOf(r), isL ? "A:l" : "A:x");
                        } catch (Throwable t) {
                        }
                    }
                });
                n++;
            }
        } catch (Throwable t) {
        }
    }

    // ================= 通路B：KevaImpl =================

    private void hookKevaImpl(XC_LoadPackage.LoadPackageParam lp) {
        final String cn = "com.bytedance.keva.KevaImpl";
        try {
            Class<?> c = XposedHelpers.findClass(cn, lp.classLoader);
            int n = 0;
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().startsWith("storeString")) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != 2 || pt[0] != String.class || pt[1] != String.class) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Object k = p.args[0];
                            Object v = p.args[1];
                            if (!(k instanceof String) || !(v instanceof String)) return;
                            String val = (String) v;
                            if (val.indexOf(CARD_MARKER) < 0 && val.indexOf("phone-call") < 0) return;
                            dispatch(val, "B");
                        } catch (Throwable t) {
                        }
                    }
                });
                n++;
            }
        } catch (Throwable t) {
        }
    }

    // ================= 通路C：MCPAppBridge =================

    private void hookMcpBridge(XC_LoadPackage.LoadPackageParam lp) {
        final String cn = "com.bytedance.ai.mcp.app.sandbox.MCPAppBridge";
        try {
            Class<?> c = XposedHelpers.findClass(cn, lp.classLoader);
            int n = 0;
            for (Method m : c.getDeclaredMethods()) {
                boolean hit = false;
                for (Class<?> t : m.getParameterTypes()) {
                    String tn = t.getName();
                    if (tn.endsWith("JsonElement") || tn.endsWith("JsonObject")) {
                        hit = true;
                        break;
                    }
                }
                if (!hit) continue;
                final String mn = m.getName();
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            StringBuilder sb = new StringBuilder();
                            for (Object a : p.args) {
                                if (a != null) sb.append(a);
                            }
                            dispatch(sb.toString(), "C:" + mn);
                        } catch (Throwable ignored) {
                        }
                    }
                });
                n++;
            }
        } catch (Throwable t) {
        }
    }

    // ================= 通路D：Gson =================

    private void hookGson(XC_LoadPackage.LoadPackageParam lp) {
        String[] cands = {
                "com.google.gson.JsonObject",
                "com.google.gson.JsonElement",
                "com.google.gson.JsonArray"
        };
        int n = 0;
        for (String cn : cands) {
            try {
                Class<?> c = XposedHelpers.findClass(cn, lp.classLoader);
                for (Method m : c.getDeclaredMethods()) {
                    if (!"toString".equals(m.getName()) || m.getParameterTypes().length != 0) continue;
                    String key = cn + "#toString";
                    synchronized (HOOKED) {
                        if (!HOOKED.add(key)) continue;
                    }
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                Object r = p.getResult();
                                if (r instanceof String) dispatch((String) r, "D:gson");
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                    n++;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    // ================= 通路E：回填 =================

    private void backfill() {
        try {
            File repo = new File("/data/data/" + PKG_MAIN + "/files/keva/repo");
            if (!repo.isDirectory()) {
                return;
            }
            File[] subs = repo.listFiles();
            if (subs == null) return;
            int scanned = 0, hits = 0;
            for (File sub : subs) {
                String n = sub.getName();
                if (n == null || !n.startsWith("applet_app_storage")) continue;
                File[] files = sub.listFiles();
                if (files == null) continue;
                for (File f : files) {
                    if (!f.getName().endsWith(".blk")) continue;
                    scanned++;
                    String text = readText(f);
                    if (text == null || text.indexOf(CARD_MARKER) < 0) continue;
                    hits += dispatch(text, "E");
                }
            }
        } catch (Throwable t) {
        }
    }

    private static String readText(File f) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            int len = (int) Math.min(f.length(), 8L * 1024 * 1024);
            byte[] buf = new byte[len];
            int off = 0;
            while (off < len) {
                int r = in.read(buf, off, len - off);
                if (r <= 0) break;
                off += r;
            }
            return new String(buf, 0, off, Charset.forName("UTF-8"));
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

    // ================= 公共 =================

    private static void note(String tag, String a, String b) {
        if (a == null) return;
        boolean relevant = a.indexOf("get_call_detail") >= 0
                || a.indexOf("call") >= 0
                || (b != null && b.indexOf("request_id") >= 0);
        
    }

    static int dispatch(String s, String from) {
        if (s == null || s.length() < 40) return 0;
        if (s.indexOf("catp1_") < 0) return 0;

        boolean card = s.indexOf(CARD_MARKER) >= 0 || s.indexOf("phone-call") >= 0;
        boolean detail = false;
        if (!card) {
            for (String mk : DETAIL_MARKERS) {
                if (s.indexOf(mk) >= 0) {
                    detail = true;
                    break;
                }
            }
        }
        if (!card && !detail) return 0;

        int h = s.hashCode();
        synchronized (SEEN) {
            if (!SEEN.add(h)) return 0;
            if (SEEN.size() > 512) SEEN.clear();
        }

        int hits = 0;
        try {
            java.util.regex.Matcher m =
                    java.util.regex.Pattern.compile("catp1_[0-9a-f]{32}").matcher(s);
            java.util.HashSet<String> done = new java.util.HashSet<String>();
            while (m.find()) {
                String rid = m.group();
                if (!done.add(rid)) continue;
                int at = m.start();
                String win = sliceCard(s, at);
                if (win == null) continue;
                if (card) CallRecorder.feedCard(win);
                if (detail || win.indexOf("\"transcript\"") >= 0) CallRecorder.feedDetail(win);
                hits++;
            }
            
        } catch (Throwable t) {
        }
        return hits;
    }

    private static String trim(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "...";
    }

    /**
     * 以 request_id 为中心切出「这一张卡」的完整 JSON 片断。
     *
     * 实测块文件的真实形态：每张卡都是一个完整对象
     *   {"card":{"call_ended_at_ms":..,"call_started_at_ms":..,"content":"..",
     *            "request_id":"catp1_..","state":"..","title":"..","version":1}}
     * request_id 位于对象中部，前后都是本卡字段。
     *
     * 所以不能靠固定偏移猜：向前找最近的 '{"card"' 或 '{' 作为起点，
     * 再按大括号配对找到终点。这样每张卡都能独立解析，不会串味。
     */
    private static String sliceCard(String s, int ridPos) {
        if (s == null || ridPos < 0 || ridPos >= s.length()) return null;

        // 向前找最近的 "{\"card\"" ；找不到就退化为最近的 '{'
        int start = -1;
        int marker = s.lastIndexOf("{\"card\"", ridPos);
        if (marker >= 0 && ridPos - marker < 4000) {
            start = marker;
        } else {
            int brace = s.lastIndexOf('{', ridPos);
            if (brace >= 0 && ridPos - brace < 4000) start = brace;
        }
        if (start < 0) {
            int a = Math.max(0, ridPos - 400);
            return s.substring(a, Math.min(s.length(), ridPos + 1500));
        }

        // 从 start 起做大括号配对，注意跳过字符串内的括号
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        int limit = Math.min(s.length(), start + 20000);
        for (int i = start; i < limit; i++) {
            char ch = s.charAt(i);
            if (inStr) {
                if (esc) {
                    esc = false;
                } else if (ch == '\\') {
                    esc = true;
                } else if (ch == '"') {
                    inStr = false;
                }
                continue;
            }
            if (ch == '"') {
                inStr = true;
            } else if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    return s.substring(start, i + 1);
                }
            }
        }
        // 没配上对，退化为定长窗口
        return s.substring(start, Math.min(s.length(), start + 3000));
    }

    // ================= 通路I：TTNet 缓存目录扫描（已验证可靠） =================

    /**
     * 实测证据链：
     *   1. MediaPlayer.setDataSource 挂了 7 个，0 次命中 → 不用系统播放器
     *   2. okhttp3.ResponseBody 挂了 2 个，0 次命中 → 不走 OkHttp
     *   3. 在 cache/uz_<hash>/video_cache/ 下发现 5,928,048 字节的 .mdl，
     *      头部 RIFF/WAVE，PCM/2ch/16000Hz/16bit，时长 92.6s，
     *      恰好等于「周二娃老火锅」那通 1:32 通话。
     *      → 音频是 TTNet 缓存下来的，文件名是内容哈希。
     *
     * 所以不去猜播放器内部结构，直接盯住这个缓存目录：
     * 新出现/刚修改过、头部是 RIFF 或 ID3 等魔数、体积合理的文件，
     * 就复制到对应通话目录并存证。
     */
    private void hookCacheScanner(XC_LoadPackage.LoadPackageParam lp) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long last = 0;
                int round = 0;
                while (true) {
                    try {
                        Thread.sleep(2500);
                        round++;
                        
                        scanCacheDir();
                    } catch (Throwable e) {
                        try {
                            Thread.sleep(5000);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }, "callsaver-scan");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 扫描所有可能的缓存目录。
     *
     * 关键修复：TTNet 的缓存目录名是随机 hash（如 uz_23f74b4bb7b62bec_8725），
     * 写死会在小豆重装/升级后失效，所以这里改为动态发现：
     *   1. 遍历 <pkg>/cache 下所有以 uz_ 开头的子目录，取其中的 video_cache
     *   2. 再补上约定的固定位置（videoCache / ttnet_storage）
     * 每轮重新枚举，目录变了也能跟上。
     */
    private static void scanCacheDir() {
        java.util.LinkedHashSet<String> roots = new java.util.LinkedHashSet<String>();
        File cacheRoot = new File("/data/data/" + PKG_MAIN + "/cache");
        File[] subs = cacheRoot.listFiles();
        if (subs != null) {
            for (File sub : subs) {
                String n = sub.getName();
                if (!sub.isDirectory()) continue;
                if (n.startsWith("uz_") || n.startsWith("video") || n.startsWith("ttnet")) {
                    File vc = new File(sub, "video_cache");
                    if (vc.isDirectory()) roots.add(vc.getAbsolutePath());
                    roots.add(sub.getAbsolutePath());
                }
            }
        }
        roots.add("/data/data/" + PKG_MAIN + "/cache/videoCache");
        roots.add("/data/data/" + PKG_MAIN + "/cache/videoDownload");

        for (String r : roots) {
            File d = new File(r);
            if (!d.isDirectory()) continue;
            File[] fs = d.listFiles();
            if (fs == null) continue;
            for (File f : fs) {
                try {
                    if (!f.isFile()) continue;
                    long len = f.length();
                    if (len < 8192 || len > 60L * 1024 * 1024) continue;
                    String n = f.getName();
                    if (n.endsWith(".mdlnodeconf") || n.endsWith(".conf") || n.endsWith(".log")) continue;
                    if (len <= CallRecorder.handledLen(f)) continue;
                    CallRecorder.tryAdoptCacheFile(f);
                } catch (Throwable ignored) {
                }
            }
        }
    }

}
