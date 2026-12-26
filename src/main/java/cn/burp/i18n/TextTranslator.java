package cn.burp.i18n;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文本翻译引擎：输入一段界面文本，输出译文。只做字符串运算，不碰界面/磁盘。
 *
 * <h2>匹配顺序（先命中者生效）</h2>
 * <ol>
 *   <li>结果缓存（同一段文本只算一次，词库换快照时自动失效）；</li>
 *   <li>数字实体还原（避免已译中文被再翻一次）；</li>
 *   <li>已含中文 / 噪声（URL、大小、哈希）直接放弃；</li>
 *   <li>精确匹配 → 去首尾空白 → 实体还原 → 容错末尾句号；</li>
 *   <li>硬换行压平 → 正则规则 → 编号前缀 → HTML 逐级退让。</li>
 * </ol>
 *
 * <p>任何一步都不做"半句替换"：要么整段命中整体替换，要么原样返回。
 */
final class TextTranslator {

    /**
     * 一次翻译的结果。
     *
     * @param text    输出文本（未命中时就是原文）
     * @param changed 是否真的改动了
     * @param dynamic 是否由正则/编号规则命中；这类文本 Burp 会周期性重写，调用方要登记热点复核
     */
    record Result(String text, boolean changed, boolean dynamic) {
        static Result unchanged(String text) {
            return new Result(text, false, false);
        }
    }

    /** 块级元素。整篇说明文档压不平，就按块逐个查。 */
    private static final Pattern BLOCK = Pattern.compile(
            "(?is)<(p|li|div|section|article|h[1-6]|td|th|blockquote|dd|dt)(\\s[^>]*)?>(.*?)</\\1>");
    private static final Pattern BR = Pattern.compile("(?i)<br\\s*/?>");
    /** 行首项目符号（·、•、-、–、—、*），不算正文。 */
    private static final Pattern LINE_MARK = Pattern.compile("^([\u00b7\u2022\\-\u2013\u2014*]\\s*)");
    private static final Pattern SQUASH = Pattern.compile("\\s+");

    private static final int MAX_FLAT_PROBE = 1500;
    private static final int MAX_BLOCK = 1500;
    private static final int MAX_LINE = 900;
    private static final int MAX_SEGMENT = 2000;

    /** 结果缓存上限。界面里的文案高度重复，这层缓存是扫描路径上最划算的优化。 */
    private static final int CACHE_MAX = 8192;
    /** 只缓存短文本：超长 HTML 帮助文档缓存起来内存不划算。 */
    private static final int CACHE_MAX_CHARS = 512;

    /** 两代缓存：写满就整体换代，旧的一代留作只读，避免"写满就清空"把热点全部抖掉。 */
    private volatile Map<String, Result> current = new ConcurrentHashMap<>();
    private volatile Map<String, Result> previous = Map.of();
    private volatile Dictionary cachedFor;

    // ------------------------------------------------------------------ 入口

    Result translate(Dictionary dict, String text) {
        if (text == null || text.isEmpty() || dict.isEmpty()) {
            return Result.unchanged(text);
        }
        boolean cacheable = text.length() <= CACHE_MAX_CHARS;
        if (cacheable) {
            if (dict != cachedFor) {
                current = new ConcurrentHashMap<>();
                previous = Map.of();
                cachedFor = dict;
            }
            Result cached = current.get(text);
            if (cached == null) {
                cached = previous.get(text);
            }
            if (cached != null) {
                return cached;
            }
        }
        Result result = translateUncached(dict, text);
        if (cacheable) {
            Map<String, Result> map = current;
            if (map.size() >= CACHE_MAX) {
                previous = map;
                map = new ConcurrentHashMap<>();
                current = map;
            }
            map.put(text, result);
        }
        return result;
    }

    private Result translateUncached(Dictionary dict, String text) {
        // Burp 里有 "Capturing " 这种带尾空格的字面量，替换时要把首尾空白原样还回去
        int start = 0;
        int end = text.length();
        while (start < end && Character.isWhitespace(text.charAt(start))) {
            start++;
        }
        while (end > start && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        String core = text.substring(start, end);
        if (core.isEmpty()) {
            return Result.unchanged(text);
        }

        if (core.indexOf("&#") >= 0) {
            // 顺序与历史行为保持一致：噪声在实体还原之前判断
            if (dict.isNoise(core)) {
                return Result.unchanged(text);
            }
            String decoded = HtmlText.decodeEntities(core);
            if (!decoded.equals(core)) {
                String decodedHit = dict.lookup(decoded);
                if (decodedHit != null || HtmlText.containsCjk(decoded)) {
                    return changed(wrap(text, start, end, decodedHit != null ? decodedHit : decoded));
                }
            }
            if (HtmlText.containsCjk(core)) {
                return Result.unchanged(text);
            }
        } else {
            // 已经是中文就直接返回，连噪声正则和查表都省掉（热点复核每秒都会走到这里）
            if (HtmlText.containsCjk(core)) {
                // 扩展名本身可以是中文，只翻译确认框的固定外层文案。
                if (core.startsWith("Are you sure you want to unload \"")
                        || core.startsWith("Are you sure you want to remove \"")) {
                    String prompt = dict.applyRules(core);
                    if (prompt != null) {
                        return dynamic(wrap(text, start, end, prompt));
                    }
                }
                return Result.unchanged(text);
            }
            if (dict.isNoise(core)) {
                return Result.unchanged(text);
            }
        }

        // 1) 整串精确匹配（保留尾空格的字面量靠这一步）
        String hit = dict.lookup(text);
        // 2) 去掉首尾空白后再匹配
        if (hit == null && !core.equals(text)) {
            hit = dict.lookup(core);
        }
        // 2.5) 含 & 实体（&rsquo; / &nbsp; 等）时先还原再查
        if (hit == null && core.indexOf('&') >= 0) {
            String decoded = HtmlText.probe(core);
            if (!decoded.equals(core)) {
                hit = dict.lookupLoose(decoded);
            }
        }
        // 2.6) 容忍末尾句号有无
        if (hit == null) {
            hit = dict.lookupLoose(core);
        }
        // 2.7) 硬换行：text/plain 的 JEditorPane 会按显示宽度在句中插 \n
        if (hit == null && hasHardWrap(core)) {
            String squashed = SQUASH.matcher(core).replaceAll(" ").trim();
            if (!squashed.equals(core)) {
                hit = dict.lookupLoose(squashed);
                if (hit == null) {
                    hit = dict.applyRules(squashed);
                }
            }
        }
        if (hit == null && core.length() <= MAX_SEGMENT && core.contains("\n\n") && core.indexOf('<') < 0) {
            // 多段只读说明必须逐段全部命中，保留原有段落间距。
            String[] paragraphs = core.split("\n\n");
            for (int i = 0; i < paragraphs.length; i++) {
                String translated = dict.lookupLoose(SQUASH.matcher(paragraphs[i]).replaceAll(" ").trim());
                if (translated == null) {
                    paragraphs = null;
                    break;
                }
                paragraphs[i] = translated;
            }
            if (paragraphs != null) {
                hit = String.join("\n\n", paragraphs);
            }
        }
        if (hit != null) {
            String out = wrap(text, start, end, hit);
            return out.equals(text) ? Result.unchanged(text) : changed(out);
        }

        // 3) 正则动态文本
        String replaced = dict.applyRules(core);
        if (replaced != null && !replaced.equals(core)) {
            return dynamic(wrap(text, start, end, replaced));
        }

        // 3.5) 运行时拼出来的序号前缀
        String numbered = numbered(dict, core);
        if (numbered != null) {
            return dynamic(wrap(text, start, end, numbered));
        }

        // 4) HTML 分段
        if (dict.translateHtml && text.indexOf('<') >= 0 && text.indexOf('>') > 0) {
            String converted = html(dict, text);
            if (converted != null && !converted.equals(text)) {
                return changed(converted);
            }
            String brute = flatLookup(dict, text);
            if (brute != null && !brute.equals(text)) {
                return changed(brute);
            }
        }
        return Result.unchanged(text);
    }

    // ------------------------------------------------------------------ HTML

    /** 按"整段 → 块级元素 → 行 → 标签间片段"逐级退让；没有改动返回 {@code null}。 */
    String html(Dictionary dict, String src) {
        String flat = htmlFlat(dict, src);
        if (flat != null) {
            return flat;
        }
        String byElements = byElements(dict, src);
        if (byElements != null) {
            return byElements;
        }
        String byLines = byLines(dict, src);
        if (byLines != null) {
            return byLines;
        }
        return bySegments(dict, src);
    }

    /**
     * 只做"整段压平"这一种尝试，用于疑似用户网页：整段命中才替换。
     */
    String htmlFlat(Dictionary dict, String src) {
        HtmlText.Flat flat = HtmlText.flatten(src);
        if (flat == null) {
            return null;
        }
        String probe = HtmlText.probe(flat.text());
        if (probe.isEmpty() || probe.length() > MAX_FLAT_PROBE) {
            return null;
        }
        String hit = match(dict, probe);
        if (hit == null) {
            return null;
        }
        // 保留原文首尾结构：空状态那种 <center><br><br>…</center> 一旦被压成
        // <html><body>译文</body></html>，居中就不见了
        if (flat.first() >= 0 && flat.last() > flat.first()) {
            String before = src.substring(0, flat.first());
            String after = src.substring(flat.last());
            // 短文案补居中；文字身处内联元素时不能插块级标签
            if (flat.first() > 0 && probe.length() <= 60
                    && !HtmlText.containsIgnoreCase(before, "<center")
                    && !HtmlText.containsIgnoreCase(before, "align")
                    && !HtmlText.isInsideInlineElement(before)) {
                before = before + "<center>";
                after = "</center>" + after;
            }
            return before + HtmlText.escape(hit) + after;
        }
        return "<html><body>" + HtmlText.escape(hit) + "</body></html>";
    }

    /** 按块级元素逐段翻译，保留标签结构。 */
    private String byElements(Dictionary dict, String src) {
        Matcher m = BLOCK.matcher(src);
        StringBuilder out = new StringBuilder(src.length() + 64);
        boolean changed = false;
        int last = 0;
        while (m.find()) {
            String hit = null;
            HtmlText.Flat flat = HtmlText.flatten(m.group(3));
            if (flat != null) {
                String probe = HtmlText.probe(flat.text());
                if (!probe.isEmpty() && probe.length() <= MAX_BLOCK) {
                    hit = match(dict, probe);
                }
            }
            out.append(src, last, m.start());
            if (hit != null) {
                out.append('<').append(m.group(1));
                if (m.group(2) != null) {
                    out.append(m.group(2));
                }
                out.append('>').append(HtmlText.escape(hit)).append("</").append(m.group(1)).append('>');
                changed = true;
            } else {
                out.append(m.group(0));
            }
            last = m.end();
        }
        out.append(src.substring(last));
        return changed ? out.toString() : null;
    }

    /** 按 {@code <br>} 切成行，逐行整句匹配；只替换行内文字，行外结构原样保留。 */
    private String byLines(Dictionary dict, String src) {
        Matcher br = BR.matcher(src);
        StringBuilder out = new StringBuilder(src.length() + 32);
        boolean changed = false;
        boolean anyBreak = false;
        int last = 0;
        while (br.find()) {
            anyBreak = true;
            String line = src.substring(last, br.start());
            String result = translateLine(dict, line);
            changed |= !result.equals(line);
            out.append(result).append(br.group());
            last = br.end();
        }
        if (!anyBreak) {
            return null;
        }
        String tail = src.substring(last);
        String result = translateLine(dict, tail);
        changed |= !result.equals(tail);
        out.append(result);
        return changed ? out.toString() : null;
    }

    private String translateLine(Dictionary dict, String line) {
        HtmlText.Flat flat = HtmlText.flatten(line);
        if (flat == null) {
            return line;
        }
        String probe = HtmlText.probe(flat.text());
        String mark = "";
        Matcher mm = LINE_MARK.matcher(probe);
        if (mm.find()) {
            mark = mm.group(1);
            probe = probe.substring(mark.length());
        }
        if (probe.length() < 2 || probe.length() > MAX_LINE) {
            return line;
        }
        String hit = match(dict, probe);
        if (hit == null) {
            return line;
        }
        if (flat.first() >= 0 && flat.last() > flat.first()) {
            return line.substring(0, flat.first()) + mark + HtmlText.escape(hit) + line.substring(flat.last());
        }
        return mark + HtmlText.escape(hit);
    }

    /** 最保守的一层：逐个标签切开，只翻标签之间的纯文本；style/script 原样跳过。 */
    private String bySegments(Dictionary dict, String src) {
        StringBuilder out = new StringBuilder(src.length() + 32);
        boolean changed = false;
        boolean inRawText = false;
        String rawTag = null;
        int i = 0;
        while (i < src.length()) {
            int lt = src.indexOf('<', i);
            if (lt < 0) {
                String seg = src.substring(i);
                if (inRawText) {
                    out.append(seg);
                } else {
                    String result = segment(dict, seg);
                    changed |= !result.equals(seg);
                    out.append(result);
                }
                break;
            }
            if (lt > i) {
                String seg = src.substring(i, lt);
                if (inRawText) {
                    out.append(seg);
                } else {
                    String result = segment(dict, seg);
                    changed |= !result.equals(seg);
                    out.append(result);
                }
            }
            int gt = src.indexOf('>', lt);
            if (gt < 0) {
                out.append(src, lt, src.length());
                break;
            }
            String raw = src.substring(lt + 1, gt).trim();
            boolean closing = raw.startsWith("/");
            String name = HtmlText.tagName(raw);
            out.append(src, lt, gt + 1);
            if (!closing && ("style".equals(name) || "script".equals(name))) {
                inRawText = true;
                rawTag = name;
            } else if (closing && name.equals(rawTag)) {
                inRawText = false;
                rawTag = null;
            }
            i = gt + 1;
        }
        return changed ? out.toString() : null;
    }

    private String segment(Dictionary dict, String seg) {
        if (seg.isEmpty() || seg.trim().isEmpty()) {
            return seg;
        }
        int start = 0;
        int end = seg.length();
        while (start < end && Character.isWhitespace(seg.charAt(start))) {
            start++;
        }
        while (end > start && Character.isWhitespace(seg.charAt(end - 1))) {
            end--;
        }
        String core = seg.substring(start, end);
        String probe = core.indexOf('&') >= 0 ? HtmlText.probe(core) : core;
        String squashed = hasHardWrap(probe) ? SQUASH.matcher(probe).replaceAll(" ").trim() : probe;
        String hit = probe.length() <= MAX_SEGMENT ? match(dict, probe) : null;
        if (hit == null && !squashed.equals(probe) && squashed.length() <= MAX_SEGMENT) {
            hit = match(dict, squashed);
        }
        if (hit == null) {
            return seg;
        }
        return seg.substring(0, start) + HtmlText.escape(hit) + seg.substring(end);
    }

    /** 粗暴去标签后按整句查词，作为压平失败时的最后一道保险。 */
    private String flatLookup(Dictionary dict, String html) {
        String probe = HtmlText.probe(HtmlText.stripTags(html));
        if (probe.length() < 6 || probe.length() > MAX_FLAT_PROBE) {
            return null;
        }
        return match(dict, probe);
    }

    // ------------------------------------------------------------------ 编号

    /**
     * Burp 给任务卡自动编号（{@code "1. Live passive crawl from Proxy (all traffic)"}），
     * 编号是运行时拼的，剥掉序号后翻译剩余部分。
     */
    String numbered(Dictionary dict, String core) {
        int dot = core.indexOf(". ");
        // 序号最长三位（1. / 12. / 123.）
        if (dot < 1 || dot > 3) {
            return null;
        }
        for (int i = 0; i < dot; i++) {
            if (!Character.isDigit(core.charAt(i))) {
                return null;
            }
        }
        String rest = core.substring(dot + 2);
        String translated = dict.lookupLoose(rest);
        if (translated == null) {
            translated = dict.applyRules(rest);
        }
        if (translated == null || translated.equals(rest)) {
            return null;
        }
        return core.substring(0, dot) + ". " + translated;
    }

    // ------------------------------------------------------------------ 工具

    /** 是否为"真网页"（渲染视图里用户请求回来的页面）。 */
    static boolean looksLikeWebPage(String html) {
        return HtmlText.containsIgnoreCase(html, "<script")
                || HtmlText.containsIgnoreCase(html, "<form")
                || HtmlText.containsIgnoreCase(html, "<iframe")
                || HtmlText.containsIgnoreCase(html, "<input");
    }

    /** 统一的"查词 → 正则 → 编号"流程；未命中或与原文相同返回 {@code null}。 */
    private String match(Dictionary dict, String text) {
        if (text == null || text.isEmpty() || HtmlText.containsCjk(text)) {
            return null;
        }
        String hit = dict.lookupLoose(text);
        if (hit == null) {
            hit = dict.applyRules(text);
        }
        if (hit == null) {
            hit = numbered(dict, text);
        }
        return hit == null || hit.equals(text) ? null : hit;
    }

    private static boolean hasHardWrap(String s) {
        return s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0 || s.indexOf('\t') >= 0;
    }

    private static String wrap(String text, int start, int end, String core) {
        if (start == 0 && end == text.length()) {
            return core;
        }
        return text.substring(0, start) + core + text.substring(end);
    }

    private static Result changed(String text) {
        return new Result(text, true, false);
    }

    private static Result dynamic(String text) {
        return new Result(text, true, true);
    }
}
