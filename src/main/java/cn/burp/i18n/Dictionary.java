package cn.burp.i18n;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 词库快照：精确映射 + 正则规则 + 噪声规则。查不到返回 {@code null}，绝不猜测翻译。
 *
 * <p>构造后只读，热重载是整体换对象，所以任意线程读一个已发布的快照都是安全的。
 *
 * <p>性能：规则和噪声正则都是 {@code ^...$} 锚定的。加载时用 {@link First} 分析出"首字符
 * 可能是哪些"，匹配前先用位图挡掉不可能命中的规则；再配合字面前后缀检查，绝大多数界面文本
 * 根本不会进正则引擎。结果缓存由 {@link TextTranslator} 统一负责。
 */
final class Dictionary {

    static final Dictionary EMPTY = new Dictionary();

    private final Map<String, String> entries = new LinkedHashMap<>();
    private final Set<String> neverTranslate = new HashSet<>();
    private final List<Rule> rules = new ArrayList<>();
    private final List<Pattern> noise = new ArrayList<>();
    private final List<First> noiseFirst = new ArrayList<>();
    private boolean noiseAny;
    private long noiseLo;
    private long noiseHi;

    /** 每条规则的首字符约束合并值；有规则无法静态约束时 {@link #rulesAny} 为 true。 */
    private boolean rulesAny;
    private long rulesLo;
    private long rulesHi;

    final List<String> problems = new ArrayList<>();

    // ---- config ----
    boolean translateHtml = true;
    boolean applyFont = false;
    boolean deepScan = true;
    boolean translateCells = true;
    String fontFamily = "";
    int resweepSeconds = 300;
    int version = 0;

    /**
     * 一条正则规则。
     *
     * @param first  首字符约束
     * @param prefix 必需的字面前缀（空串表示不检查）
     * @param suffix 必需的字面后缀（空串表示不检查）
     */
    private record Rule(Pattern pattern, String replacement, First first, String prefix, String suffix) {
    }

    /** 首字符集合：ASCII 0-63 / 64-127 各一张位图；{@code any} 表示无法静态约束。 */
    private record First(boolean any, long lo, long hi) {

        static final First ANY = new First(true, 0, 0);

        boolean matches(char c) {
            if (any) {
                return true;
            }
            if (c > 127) {
                return false;
            }
            return (((c < 64 ? lo : hi) >>> (c & 63)) & 1L) != 0;
        }

        static long mask(long lo, long hi, char c) {
            return c > 127 ? 0 : (c < 64 ? lo : hi) >>> (c & 63) & 1L;
        }
    }

    private Dictionary() {
    }

    static Dictionary load(Path path) throws IOException {
        return fromJson(Files.readString(path, StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    static Dictionary fromJson(String text) {
        Dictionary d = new Dictionary();
        if (!(Json.parse(text) instanceof Map<?, ?> m)) {
            return d;
        }
        d.readConfig(m.get("config"));
        if (m.get("ignore") instanceof List<?> ignore) {
            for (Object o : ignore) {
                if (o instanceof String s && !s.isEmpty()) {
                    d.neverTranslate.add(s);
                }
            }
        }
        // groups 按主题分组，map 平铺；map 后读，因此优先
        if (m.get("groups") instanceof Map<?, ?> groups) {
            for (Object g : groups.values()) {
                if (g instanceof Map<?, ?> group) {
                    d.mergeGroup((Map<String, Object>) group);
                }
            }
        }
        if (m.get("map") instanceof Map<?, ?> flat) {
            for (Map.Entry<?, ?> e : flat.entrySet()) {
                if (e.getKey() instanceof String key && e.getValue() instanceof String value
                        && !key.isEmpty()) {
                    d.entries.put(key, value);
                }
            }
        }
        if (m.get("scopes") instanceof Map<?, ?> old && !old.isEmpty()) {
            d.problem("\"scopes\" is no longer supported and was ignored");
        }
        if (m.get("patterns") instanceof List<?> patterns) {
            for (Object o : patterns) {
                if (!(o instanceof Map<?, ?> pm)) {
                    continue;
                }
                Object regex = pm.get("regex");
                Object replacement = pm.get("replacement");
                if (regex instanceof String src && replacement instanceof String repl) {
                    try {
                        First first = firstSet(src);
                        d.rules.add(new Rule(Pattern.compile(src), repl, first,
                                literalPrefix(src), literalSuffix(src)));
                        d.addRuleFirst(first);
                    } catch (PatternSyntaxException bad) {
                        d.problem("bad regex in patterns, skipped: " + regex);
                    }
                }
            }
        }
        if (m.get("ignorePatterns") instanceof List<?> patterns) {
            for (Object o : patterns) {
                if (!(o instanceof String src)) {
                    continue;
                }
                try {
                    d.noise.add(Pattern.compile(src));
                    First first = src.startsWith("^") ? firstSet(src) : First.ANY;
                    d.noiseFirst.add(first);
                    if (first.any) {
                        d.noiseAny = true;
                    } else {
                        d.noiseLo |= first.lo;
                        d.noiseHi |= first.hi;
                    }
                } catch (PatternSyntaxException bad) {
                    d.problem("bad regex in ignorePatterns, skipped: " + src);
                }
            }
        }
        return d;
    }

    private void addRuleFirst(First first) {
        if (first.any) {
            rulesAny = true;
        } else {
            rulesLo |= first.lo;
            rulesHi |= first.hi;
        }
    }

    @SuppressWarnings("unchecked")
    private void readConfig(Object cfgObj) {
        if (!(cfgObj instanceof Map<?, ?> cfg)) {
            return;
        }
        Map<String, Object> c = (Map<String, Object>) cfg;
        translateHtml = bool(c.get("translateHtml"), true);
        applyFont = bool(c.get("applyFont"), false);
        deepScan = bool(c.get("deepScan"), true);
        translateCells = bool(c.get("translateCells"), true);
        if (c.get("fontFamily") instanceof String ff) {
            fontFamily = ff.trim();
        }
        resweepSeconds = Math.max(0, Math.min(86400, intValue(c.get("resweepSeconds"), resweepSeconds)));
        version = intValue(c.get("version"), version);
    }

    // ------------------------------------------------------------------ 首字符分析

    /** 分析"正则第一个字符可能是什么"。无法确定时返回 {@link First#ANY}，绝不误跳。 */
    private static First firstSet(String regex) {
        int start = regex.startsWith("^") ? 1 : 0;
        return firstOfAlternation(regex.substring(start));
    }

    private static First firstOfAlternation(String s) {
        long lo = 0;
        long hi = 0;
        for (String branch : splitTopLevel(s)) {
            First f = firstOfSequence(branch);
            if (f.any) {
                return First.ANY;
            }
            lo |= f.lo;
            hi |= f.hi;
        }
        return lo == 0 && hi == 0 ? First.ANY : new First(false, lo, hi);
    }

    /** 解析一段顺序拼接的首字符；前面的原子可以缺席时，继续并上下一个原子。 */
    private static First firstOfSequence(String s) {
        int i = 0;
        long lo = 0;
        long hi = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '^' || c == '$') {
                i++;
                continue;
            }
            Atom atom = atom(s, i);
            if (atom == null) {
                return First.ANY;
            }
            lo |= atom.lo;
            hi |= atom.hi;
            i = atom.next;
            if (!atom.optional) {
                return new First(false, lo, hi);
            }
        }
        return First.ANY;
    }

    /** 一个原子（字符、字符类、分组）的首字符集合。 */
    private record Atom(long lo, long hi, int next, boolean optional) {
    }

    private static Atom atom(String s, int i) {
        char c = s.charAt(i);
        long lo = 0;
        long hi = 0;
        int next;
        if (c == '(') {
            int close = matchingParen(s, i);
            if (close < 0) {
                return null;
            }
            String inner = s.substring(i + 1, close);
            if (inner.startsWith("?:")) {
                inner = inner.substring(2);
            } else if (inner.startsWith("?")) {
                return null; // 环视/命名组等一概不猜
            }
            First f = firstOfAlternation(inner);
            if (f.any) {
                return null;
            }
            lo = f.lo;
            hi = f.hi;
            next = close + 1;
        } else if (c == '[') {
            int close = s.indexOf(']', i + 1);
            if (close < 0) {
                return null;
            }
            long[] set = charClass(s.substring(i + 1, close));
            if (set == null) {
                return null;
            }
            lo = set[0];
            hi = set[1];
            next = close + 1;
        } else if (c == '\\') {
            if (i + 1 >= s.length()) {
                return null;
            }
            char e = s.charAt(i + 1);
            switch (e) {
                case 'd' -> lo = DIGITS;
                case 'w' -> lo = WORD;
                case 's' -> lo = SPACE;
                default -> {
                    if (Character.isLetterOrDigit(e)) {
                        return null;
                    }
                    if (e < 64) {
                        lo = bit(e);
                    } else {
                        hi = bit(e);
                    }
                }
            }
            next = i + 2;
        } else if (c == '.') {
            return null;
        } else if (c == '|') {
            return null;
        } else {
            if (c > 127) {
                return null;
            }
            if (c < 64) {
                lo = bit(c);
            } else {
                hi = bit(c);
            }
            next = i + 1;
        }
        // 量词
        boolean optional = false;
        if (next < s.length()) {
            char q = s.charAt(next);
            if (q == '?' || q == '*') {
                optional = true;
                next++;
            } else if (q == '+') {
                next++;
            } else if (q == '{') {
                int close = s.indexOf('}', next);
                if (close < 0) {
                    return null;
                }
                String body = s.substring(next + 1, close).trim();
                int comma = body.indexOf(',');
                try {
                    if (Integer.parseInt(comma < 0 ? body : body.substring(0, comma)) == 0) {
                        optional = true;
                    }
                } catch (NumberFormatException bad) {
                    return null;
                }
                next = close + 1;
            }
            if (next < s.length() && (s.charAt(next) == '?' || s.charAt(next) == '+')) {
                next++; // 懒惰/占有量词
            }
        }
        return new Atom(lo, hi, next, optional);
    }

    /** 解析简单字符类；含 {@code ^}、嵌套类、非 ASCII、未知转义时返回 {@code null}。 */
    private static long[] charClass(String body) {
        if (body.isEmpty() || body.startsWith("^")) {
            return null;
        }
        long lo = 0;
        long hi = 0;
        int i = 0;
        while (i < body.length()) {
            char c = body.charAt(i);
            boolean escaped = c == '\\';
            if (escaped) {
                if (i + 1 >= body.length()) {
                    return null;
                }
                char e = body.charAt(i + 1);
                if (e == 'd' || e == 'w' || e == 's') {
                    lo |= e == 'd' ? DIGITS : e == 'w' ? WORD : SPACE;
                    i += 2;
                    continue;
                }
                if (Character.isLetterOrDigit(e)) {
                    return null;
                }
                c = e;
            }
            int after = i + (escaped ? 2 : 1);
            // a-z 形式
            if (c > 127) {
                return null;
            }
            if (!escaped && after + 1 < body.length() && body.charAt(after) == '-') {
                char to = body.charAt(after + 1);
                if (to == '\\' || to > 127 || c > to) {
                    return null;
                }
                for (int ch = c; ch <= to; ch++) {
                    if (ch < 64) {
                        lo |= bit((char) ch);
                    } else {
                        hi |= bit((char) ch);
                    }
                }
                i = after + 2;
                continue;
            }
            if (c > 127) {
                return null;
            }
            if (c < 64) {
                lo |= bit(c);
            } else {
                hi |= bit(c);
            }
            i = after;
        }
        return new long[]{lo, hi};
    }

    /** 按顶层 {@code |} 切开（忽略分组和字符类内部）。 */
    private static List<String> splitTopLevel(String s) {
        List<String> out = new ArrayList<>(2);
        int start = 0;
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '[') {
                int close = s.indexOf(']', i + 1);
                if (close < 0) {
                    break;
                }
                i = close;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (c == '|' && depth == 0) {
                out.add(s.substring(start, i));
                start = i + 1;
            }
        }
        out.add(s.substring(start));
        return out;
    }

    private static int matchingParen(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '[') {
                int close = s.indexOf(']', i + 1);
                if (close < 0) {
                    return -1;
                }
                i = close;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static final long DIGITS = 0x03FF_0000_0000_0000L; // '0'-'9'
    private static final long WORD = wordBits();
    private static final long SPACE = bit(' ') | bit('\t') | bit('\n') | bit('\u000B') | bit('\f') | bit('\r');

    private static long wordBits() {
        long m = DIGITS | bit('_');
        for (char c = 'a'; c <= 'z'; c++) {
            m |= bit(c);
        }
        for (char c = 'A'; c <= 'Z'; c++) {
            m |= bit(c);
        }
        return m;
    }

    private static long bit(char c) {
        return c < 64 ? 1L << c : 1L << (c & 63);
    }

    /** 正则开头必须出现的字面前缀。 */
    private static String literalPrefix(String regex) {
        int i = regex.startsWith("^") ? 1 : 0;
        StringBuilder out = new StringBuilder();
        while (i < regex.length()) {
            char c = regex.charAt(i);
            if (c == '\\') {
                if (i + 1 < regex.length() && isEscapedLiteral(regex.charAt(i + 1))) {
                    out.append(regex.charAt(i + 1));
                    i += 2;
                    continue;
                }
                break;
            }
            if (isMeta(c)) {
                break;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** 正则结尾必须出现的字面后缀。 */
    private static String literalSuffix(String regex) {
        int end = regex.endsWith("$") ? regex.length() - 1 : regex.length();
        StringBuilder out = new StringBuilder();
        int i = end - 1;
        while (i >= 0) {
            char c = regex.charAt(i);
            if (i > 0 && regex.charAt(i - 1) == '\\') {
                if (isEscapedLiteral(c)) {
                    out.append(c);
                    i -= 2;
                    continue;
                }
                break;
            }
            if (isMeta(c)) {
                break;
            }
            out.append(c);
            i--;
        }
        return out.reverse().toString();
    }

    private static boolean isMeta(char c) {
        return "\\^$|?*+()[]{}.".indexOf(c) >= 0;
    }

    private static boolean isEscapedLiteral(char c) {
        return !Character.isLetterOrDigit(c);
    }

    // ------------------------------------------------------------------ 查词

    /** 精确查词；未命中返回 {@code null}。 */
    String lookup(String text) {
        if (text == null || text.isEmpty() || neverTranslate.contains(text)) {
            return null;
        }
        String v = entries.get(text);
        if (v != null) {
            return v;
        }
        // Burp 的撇号有时是 U+2019、有时是 ASCII，词条只写一种形态即可
        return entries.get(withSwappedApostrophe(text));
    }

    /** 宽松查词：容忍句尾句号的有无。 */
    String lookupLoose(String text) {
        String hit = lookup(text);
        if (hit != null || text == null || text.isEmpty()) {
            return hit;
        }
        if (text.endsWith(".")) {
            String cut = text.substring(0, text.length() - 1).trim();
            if (!cut.isEmpty()) {
                hit = lookup(cut);
                if (hit != null) {
                    return hit.endsWith("。") || hit.endsWith("！") || hit.endsWith("？") ? hit : hit + "。";
                }
            }
        } else {
            hit = lookup(text + ".");
        }
        return hit;
    }

    /** 按正则规则翻译动态文本；没有规则命中返回 {@code null}。 */
    String applyRules(String text) {
        if (text == null || text.isEmpty() || rules.isEmpty()) {
            return null;
        }
        char c0 = text.charAt(0);
        if (!rulesAny && First.mask(rulesLo, rulesHi, c0) == 0) {
            return null;
        }
        for (int i = 0; i < rules.size(); i++) {
            Rule r = rules.get(i);
            if (!r.first.matches(c0)
                    || (!r.prefix.isEmpty() && !text.startsWith(r.prefix))
                    || (!r.suffix.isEmpty() && !text.endsWith(r.suffix))) {
                continue;
            }
            Matcher m = r.pattern.matcher(text);
            if (m.matches()) {
                try {
                    String replaced = m.replaceFirst(r.replacement);
                    // 替换结果与原文相同就继续试下一条，否则后面的专用规则会被永久遮蔽
                    if (!replaced.equals(text)) {
                        return replaced;
                    }
                } catch (RuntimeException bad) {
                    // 替换串里的 $ 引用写错，跳过这条规则
                }
            }
        }
        return null;
    }

    /** 是否是纯数据（URL、大小、哈希、日期），不该翻译。 */
    boolean isNoise(String text) {
        if (text == null || text.isEmpty() || noise.isEmpty()) {
            return false;
        }
        char c0 = text.charAt(0);
        if (!noiseAny && First.mask(noiseLo, noiseHi, c0) == 0) {
            return false;
        }
        for (int i = 0; i < noise.size(); i++) {
            if (!noiseFirst.get(i).matches(c0)) {
                continue;
            }
            if (noise.get(i).matcher(text).find()) {
                return true;
            }
        }
        return false;
    }

    /** 是否被 {@code ignore} 白名单排除。 */
    boolean isIgnored(String text) {
        return text != null && neverTranslate.contains(text);
    }

    boolean isEmpty() {
        return entries.isEmpty() && rules.isEmpty();
    }

    int size() {
        return entries.size();
    }

    int ruleCount() {
        return rules.size();
    }

    /** 解析词库版本，失败返回 0（调用方会当作旧版本触发升级）。 */
    static int parseVersion(String json) {
        try {
            if (Json.parse(json) instanceof Map<?, ?> root
                    && root.get("config") instanceof Map<?, ?> cfg
                    && cfg.get("version") != null) {
                return intValue(cfg.get("version"), 0);
            }
        } catch (Throwable ignored) {
            // 坏词库按 0 处理
        }
        return 0;
    }

    // ------------------------------------------------------------------ 内部

    private void mergeGroup(Map<String, Object> src) {
        for (Map.Entry<String, Object> e : src.entrySet()) {
            if (!(e.getValue() instanceof String value)) {
                continue;
            }
            String key = e.getKey();
            if (key == null || key.isEmpty()) {
                continue;
            }
            String previous = entries.put(key, value);
            if (previous != null && !previous.equals(value)) {
                problem("duplicate key \"" + key + "\": \"" + previous + "\" -> \"" + value + "\"");
            }
        }
    }

    private void problem(String message) {
        if (problems.size() < 50) {
            problems.add(message);
        }
    }

    private static String withSwappedApostrophe(String s) {
        if (s.indexOf('\'') >= 0) {
            return s.replace('\'', '\u2019');
        }
        if (s.indexOf('\u2019') >= 0) {
            return s.replace('\u2019', '\'');
        }
        return s;
    }

    private static boolean bool(Object o, boolean dflt) {
        if (o instanceof Boolean b) {
            return b;
        }
        if (o instanceof String s) {
            return Boolean.parseBoolean(s);
        }
        return dflt;
    }

    private static int intValue(Object o, int dflt) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        if (o instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                // 不是整数就用默认值
            }
        }
        return dflt;
    }
}
