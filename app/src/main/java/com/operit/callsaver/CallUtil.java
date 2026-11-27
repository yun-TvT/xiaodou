package com.operit.callsaver;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.stream.StreamResult;
import javax.xml.transform.stream.StreamSource;

/**
 * 落盘与格式化工具。全部静态方法，失败一律吞掉——Hook 里绝不能抛异常回到宿主。
 */
public final class CallUtil {
    public static final String ROOT = "/sdcard/Download/DoubaoCallSaver";

    private static final Pattern REQ_ID = Pattern.compile("catp1_[0-9a-f]{32}");

    private CallUtil() {
    }

    public static File root() {
        File d = new File(ROOT);
        if (!d.exists()) {
            d.mkdirs();
        }
        return d;
    }

    public static File dir(String sub) {
        File d = new File(root(), sub);
        if (!d.exists()) {
            d.mkdirs();
        }
        return d;
    }

    public static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    public static String ts(long epochSec) {
        if (epochSec <= 0) return "0";
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(epochSec * 1000L));
    }

    public static String msToClock(long ms) {
        if (ms <= 0) return "0:00";
        long s = ms / 1000L;
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    /** 从任意文本里抽 request_id。必须是 catp1_ + 32 位十六进制，避免块存储粘连误切。 */
    public static String findRequestId(String s) {
        if (s == null) return null;
        Matcher m = REQ_ID.matcher(s);
        if (m.find()) return m.group();
        return null;
    }

    /** 文件名净化：去掉路径分隔符与不可见字符。 */
    public static String safe(String s, int max) {
        if (s == null || s.length() == 0) return "unknown";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < max; i++) {
            char c = s.charAt(i);
            boolean ok = !(c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>'
                    || c == '|' || c == '\n' || c == '\r' || c == '\t' || c < 0x20);
            if (ok) sb.append(c);
        }
        String r = sb.toString().trim();
        return r.length() == 0 ? "unknown" : r;
    }

    public static synchronized boolean write(File f, String content) {
        FileOutputStream fos = null;
        try {
            File p = f.getParentFile();
            if (p != null && !p.exists()) {
                p.mkdirs();
            }
            // 已存在时先删——FUSE 上直接覆写会报 EEXIST
            if (f.exists()) f.delete();
            fos = new FileOutputStream(f, false);
            fos.write(content.getBytes("UTF-8"));
            fos.flush();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static synchronized boolean append(File f, String content) {
        FileWriter fw = null;
        try {
            File p = f.getParentFile();
            if (p != null && !p.exists()) {
                p.mkdirs();
            }
            fw = new FileWriter(f, true);
            fw.write(content);
            fw.flush();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (fw != null) {
                try {
                    fw.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 极简 JSON 美化。失败就原样返回，绝不抛。 */
    public static String pretty(String json) {
        if (json == null) return "";
        String t = json.trim();
        if (t.length() == 0) return "";
        if (!(t.startsWith("{") || t.startsWith("["))) {
            String un = unescape(t);
            if (un != null && (un.trim().startsWith("{") || un.trim().startsWith("["))) {
                t = un.trim();
            } else {
                return json;
            }
        }
        StringBuilder out = new StringBuilder(t.length() + 256);
        int indent = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (inStr) {
                out.append(c);
                if (esc) {
                    esc = false;
                } else if (c == '\\') {
                    esc = true;
                } else if (c == '"') {
                    inStr = false;
                }
                continue;
            }
            switch (c) {
                case '"':
                    inStr = true;
                    out.append(c);
                    break;
                case '{':
                case '[':
                    indent++;
                    out.append(c).append('\n');
                    pad(out, indent);
                    break;
                case '}':
                case ']':
                    indent--;
                    out.append('\n');
                    pad(out, indent);
                    out.append(c);
                    break;
                case ',':
                    out.append(c).append('\n');
                    pad(out, indent);
                    break;
                case ':':
                    out.append(": ");
                    break;
                default:
                    if (c != ' ' && c != '\n' && c != '\r' && c != '\t') out.append(c);
            }
        }
        return out.toString();
    }

    private static void pad(StringBuilder sb, int n) {
        for (int i = 0; i < n; i++) sb.append("  ");
    }

    /** 处理反斜杠转义：引号、换行、以及 u 开头的四位十六进制。 */
    public static String unescape(String s) {
        if (s == null) return null;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                sb.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case '"':
                    sb.append('"');
                    break;
                case '\\':
                    sb.append('\\');
                    break;
                case '/':
                    sb.append('/');
                    break;
                case 'n':
                    sb.append('\n');
                    break;
                case 'r':
                    sb.append('\r');
                    break;
                case 't':
                    sb.append('\t');
                    break;
                case 'b':
                    sb.append('\b');
                    break;
                case 'f':
                    sb.append('\f');
                    break;
                case 'u':
                    if (i + 4 < s.length()) {
                        try {
                            sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                            i += 4;
                        } catch (Throwable t) {
                            sb.append("\\u");
                        }
                    } else {
                        sb.append("\\u");
                    }
                    break;
                default:
                    sb.append(n);
            }
        }
        return sb.toString();
    }

    /** XML 美化，仅用于持久化偏好文件的可读副本。 */
    public static String prettyXml(String xml) {
        if (xml == null) return "";
        try {
            TransformerFactory tf = TransformerFactory.newInstance();
            Transformer t = tf.newTransformer();
            t.setOutputProperty(OutputKeys.INDENT, "yes");
            t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no");
            t.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2");
            StringWriter sw = new StringWriter();
            t.transform(new StreamSource(new java.io.StringReader(xml)), new StreamResult(sw));
            return sw.toString();
        } catch (Throwable t) {
            return xml;
        }
    }

    public static String stack(Throwable t) {
        if (t == null) return "";
        StringWriter sw = new StringWriter();
        java.io.PrintWriter pw = new java.io.PrintWriter(sw);
        t.printStackTrace(pw);
        pw.flush();
        return sw.toString();
    }
}