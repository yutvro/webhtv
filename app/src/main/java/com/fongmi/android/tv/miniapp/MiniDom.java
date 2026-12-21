package com.fongmi.android.tv.miniapp;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 海阔选择器解析的轻量 DOM（工程无 jsoup 依赖且本批不改 build.gradle，故自写）：
 * HTML 容错解析 + CSS 选择器子集 + xpath 子集 + 海阔表达式
 * （{@code sel&&Text/Html/attr}、{@code --} 排除、{@code ,索引/范围}、{@code ||} 后备）。
 * 纯 Java 无 Android 依赖，可独立单测。
 */
public final class MiniDom {

    private MiniDom() {
    }

    public static final class Node {
        public final String tag;
        public final Map<String, String> attrs = new LinkedHashMap<>();
        /** 子节点：Node 或 String（文本）。 */
        public final List<Object> children = new ArrayList<>();
        public Node parent;

        Node(String tag) {
            this.tag = tag;
        }

        public String attr(String name) {
            String value = attrs.get(name.toLowerCase(Locale.ROOT));
            return value == null ? "" : value;
        }

        public boolean hasAttr(String name) {
            return attrs.containsKey(name.toLowerCase(Locale.ROOT));
        }

        public List<Node> elements() {
            List<Node> list = new ArrayList<>();
            for (Object child : children) if (child instanceof Node) list.add((Node) child);
            return list;
        }

        /** 全部后代元素（不含自身），文档序。 */
        public List<Node> descendants() {
            List<Node> list = new ArrayList<>();
            collect(this, list);
            return list;
        }

        private static void collect(Node node, List<Node> out) {
            for (Object child : node.children) {
                if (child instanceof Node) {
                    out.add((Node) child);
                    collect((Node) child, out);
                }
            }
        }

        public String text() {
            StringBuilder builder = new StringBuilder();
            appendText(this, builder, null);
            return normalizeText(builder.toString());
        }

        static void appendText(Node node, StringBuilder out, Set<Node> excluded) {
            for (Object child : node.children) {
                if (child instanceof String) {
                    out.append((String) child);
                } else if (child instanceof Node) {
                    Node element = (Node) child;
                    if (excluded != null && excluded.contains(element)) continue;
                    if (element.tag.equals("br")) out.append('\n');
                    else if (element.tag.equals("script") || element.tag.equals("style")) continue;
                    else appendText(element, out, excluded);
                }
            }
        }

        public String innerHtml() {
            StringBuilder builder = new StringBuilder();
            for (Object child : children) appendHtml(child, builder, null);
            return builder.toString();
        }

        public String outerHtml() {
            StringBuilder builder = new StringBuilder();
            appendHtml(this, builder, null);
            return builder.toString();
        }

        static void appendHtml(Object child, StringBuilder out, Set<Node> excluded) {
            if (child instanceof String) {
                out.append(escapeText((String) child));
                return;
            }
            Node node = (Node) child;
            if (excluded != null && excluded.contains(node)) return;
            out.append('<').append(node.tag);
            for (Map.Entry<String, String> entry : node.attrs.entrySet()) {
                out.append(' ').append(entry.getKey()).append("=\"")
                        .append(escapeAttr(entry.getValue())).append('"');
            }
            out.append('>');
            if (!VOID.contains(node.tag)) {
                for (Object sub : node.children) appendHtml(sub, out, excluded);
                out.append("</").append(node.tag).append('>');
            }
        }

        Node deepClone() {
            Node copy = new Node(tag);
            copy.attrs.putAll(attrs);
            for (Object child : children) {
                if (child instanceof Node) {
                    Node sub = ((Node) child).deepClone();
                    sub.parent = copy;
                    copy.children.add(sub);
                } else {
                    copy.children.add(child);
                }
            }
            return copy;
        }
    }

    private static final Set<String> VOID = Set.of("area", "base", "br", "col", "embed", "hr",
            "img", "input", "link", "meta", "param", "source", "track", "wbr");
    private static final Set<String> RAW = Set.of("script", "style", "textarea", "title");
    /** 打开这些标签时自动关闭同类未闭合标签（容错）。 */
    private static final Map<String, Set<String>> AUTO_CLOSE = Map.of(
            "li", Set.of("li"),
            "p", Set.of("p"),
            "tr", Set.of("tr", "td", "th"),
            "td", Set.of("td", "th"),
            "th", Set.of("td", "th"),
            "option", Set.of("option"),
            "dt", Set.of("dt", "dd"),
            "dd", Set.of("dt", "dd"));

    // ---------- HTML 解析 ----------

    public static Node parse(String html) {
        Node root = new Node("#root");
        if (html == null || html.isEmpty()) return root;
        Node current = root;
        int i = 0;
        int length = html.length();
        while (i < length) {
            int lt = html.indexOf('<', i);
            if (lt < 0) {
                addText(current, html.substring(i));
                break;
            }
            if (lt > i) addText(current, html.substring(i, lt));
            if (html.startsWith("<!--", lt)) {
                int end = html.indexOf("-->", lt + 4);
                i = end < 0 ? length : end + 3;
                continue;
            }
            if (lt + 1 < length && (html.charAt(lt + 1) == '!' || html.charAt(lt + 1) == '?')) {
                int end = html.indexOf('>', lt);
                i = end < 0 ? length : end + 1;
                continue;
            }
            int gt = findTagEnd(html, lt);
            if (gt < 0) {
                addText(current, html.substring(lt));
                break;
            }
            String inside = html.substring(lt + 1, gt).trim();
            i = gt + 1;
            if (inside.isEmpty()) continue;
            if (inside.startsWith("/")) {
                String name = inside.substring(1).trim().split("\\s+")[0].toLowerCase(Locale.ROOT);
                Node node = current;
                while (node != root && !node.tag.equals(name)) node = node.parent;
                if (node != root && node.parent != null) current = node.parent;
                continue;
            }
            boolean selfClose = inside.endsWith("/");
            if (selfClose) inside = inside.substring(0, inside.length() - 1).trim();
            int split = firstSpace(inside);
            String name = (split < 0 ? inside : inside.substring(0, split)).toLowerCase(Locale.ROOT);
            if (!name.matches("[a-z][a-z0-9-]*")) {
                addText(current, html.substring(lt, gt + 1));
                continue;
            }
            Set<String> closes = AUTO_CLOSE.get(name);
            if (closes != null) {
                while (current != root && closes.contains(current.tag)) current = current.parent;
            }
            Node node = new Node(name);
            node.parent = current;
            if (split >= 0) parseAttrs(inside.substring(split + 1), node);
            current.children.add(node);
            if (RAW.contains(name) && !selfClose) {
                int end = indexOfIgnoreCase(html, "</" + name, i);
                String raw = end < 0 ? html.substring(i) : html.substring(i, end);
                if (!raw.isEmpty()) node.children.add(decodeEntities(raw));
                if (end < 0) {
                    i = length;
                } else {
                    int closeGt = html.indexOf('>', end);
                    i = closeGt < 0 ? length : closeGt + 1;
                }
                continue;
            }
            if (!selfClose && !VOID.contains(name)) current = node;
        }
        return root;
    }

    private static void addText(Node parent, String text) {
        if (text == null || text.isEmpty()) return;
        parent.children.add(decodeEntities(text));
    }

    private static int findTagEnd(String html, int lt) {
        char quote = 0;
        for (int i = lt + 1; i < html.length(); i++) {
            char c = html.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static int firstSpace(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) return i;
        }
        return -1;
    }

    private static final Pattern ATTR = Pattern.compile(
            "([a-zA-Z_:][-a-zA-Z0-9_:.]*)\\s*(?:=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+)))?");

    private static void parseAttrs(String text, Node node) {
        Matcher matcher = ATTR.matcher(text);
        while (matcher.find()) {
            String name = matcher.group(1).toLowerCase(Locale.ROOT);
            String value = matcher.group(2) != null ? matcher.group(2)
                    : matcher.group(3) != null ? matcher.group(3)
                    : matcher.group(4) != null ? matcher.group(4) : "";
            node.attrs.putIfAbsent(name, decodeEntities(value));
        }
    }

    private static int indexOfIgnoreCase(String text, String needle, int from) {
        int max = text.length() - needle.length();
        for (int i = Math.max(0, from); i <= max; i++) {
            if (text.regionMatches(true, i, needle, 0, needle.length())) return i;
        }
        return -1;
    }

    private static final Map<String, String> ENTITIES = Map.ofEntries(
            Map.entry("amp", "&"), Map.entry("lt", "<"), Map.entry("gt", ">"),
            Map.entry("quot", "\""), Map.entry("apos", "'"), Map.entry("nbsp", " "),
            Map.entry("copy", "©"), Map.entry("reg", "®"), Map.entry("hellip", "…"),
            Map.entry("mdash", "—"), Map.entry("ndash", "–"), Map.entry("laquo", "«"),
            Map.entry("raquo", "»"), Map.entry("middot", "·"), Map.entry("times", "×"));

    public static String decodeEntities(String text) {
        if (text == null || !text.contains("&")) return text == null ? "" : text;
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            int amp = text.indexOf('&', i);
            if (amp < 0) {
                out.append(text, i, text.length());
                break;
            }
            out.append(text, i, amp);
            int semi = text.indexOf(';', amp);
            if (semi < 0 || semi - amp > 10) {
                out.append('&');
                i = amp + 1;
                continue;
            }
            String body = text.substring(amp + 1, semi);
            String decoded = null;
            if (body.startsWith("#x") || body.startsWith("#X")) {
                try {
                    decoded = String.valueOf((char) Integer.parseInt(body.substring(2), 16));
                } catch (Exception ignored) {
                }
            } else if (body.startsWith("#")) {
                try {
                    decoded = String.valueOf((char) Integer.parseInt(body.substring(1)));
                } catch (Exception ignored) {
                }
            } else {
                decoded = ENTITIES.get(body.toLowerCase(Locale.ROOT));
            }
            if (decoded == null) {
                out.append(text, amp, semi + 1);
            } else {
                out.append(decoded);
            }
            i = semi + 1;
        }
        return out.toString();
    }

    private static String escapeText(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String escapeAttr(String text) {
        return escapeText(text).replace("\"", "&quot;");
    }

    static String normalizeText(String text) {
        return text.replace('\u00a0', ' ')
                .replaceAll("[ \\t\\r\\f]+", " ")
                .replaceAll(" *\\n *", "\n")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
    }

    /** 相对地址按 base 解析为绝对地址；非 http(s) 原样返回。 */
    public static String absUrl(String base, String url) {
        if (url == null) return "";
        String value = url.trim();
        if (value.isEmpty() || base == null || base.isEmpty()) return value;
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")
                || lower.startsWith("data:") || lower.startsWith("javascript:")
                || lower.startsWith("magnet:") || lower.startsWith("#")) return value;
        try {
            URI resolved = new URI(base).resolve(value.replace(" ", "%20"));
            return resolved.toString();
        } catch (Exception e) {
            return value;
        }
    }

    // ---------- CSS 选择器子集 ----------

    private static final class Compound {
        String tag = "";
        String id = "";
        final List<String> classes = new ArrayList<>();
        final List<String[]> attrTests = new ArrayList<>(); // name, op, value
        final List<String[]> pseudos = new ArrayList<>(); // name, arg
    }

    /** 在 root 后代中按 CSS 子集选择（逗号分组、空格后代、&gt; 子代、.class/#id/[attr]/:eq 等）。 */
    public static List<Node> select(Node root, String selector) {
        LinkedHashSet<Node> result = new LinkedHashSet<>();
        if (root == null || selector == null || selector.trim().isEmpty()) return new ArrayList<>(result);
        for (String group : splitTop(selector, ',')) {
            String trimmed = group.trim();
            if (!trimmed.isEmpty()) result.addAll(selectGroup(root, trimmed));
        }
        return new ArrayList<>(result);
    }

    private static List<Node> selectGroup(Node root, String group) {
        // 拆成 (组合子, compound) 序列：首项组合子为 ' '（后代）。
        List<Character> combinators = new ArrayList<>();
        List<Compound> compounds = new ArrayList<>();
        int i = 0;
        char pending = ' ';
        while (i < group.length()) {
            while (i < group.length() && Character.isWhitespace(group.charAt(i))) i++;
            if (i >= group.length()) break;
            if (group.charAt(i) == '>') {
                pending = '>';
                i++;
                continue;
            }
            int start = i;
            int depth = 0;
            char quote = 0;
            while (i < group.length()) {
                char c = group.charAt(i);
                if (quote != 0) {
                    if (c == quote) quote = 0;
                } else if (c == '"' || c == '\'') quote = c;
                else if (c == '[' || c == '(') depth++;
                else if (c == ']' || c == ')') depth--;
                else if (depth == 0 && (Character.isWhitespace(c) || c == '>')) break;
                i++;
            }
            combinators.add(pending);
            compounds.add(parseCompound(group.substring(start, i)));
            pending = ' ';
        }
        List<Node> current = new ArrayList<>();
        current.add(root);
        for (int step = 0; step < compounds.size(); step++) {
            Compound compound = compounds.get(step);
            LinkedHashSet<Node> next = new LinkedHashSet<>();
            for (Node base : current) {
                List<Node> pool = combinators.get(step) == '>' ? base.elements() : base.descendants();
                List<Node> matched = new ArrayList<>();
                for (Node candidate : pool) {
                    if (matchesCompound(candidate, compound)) matched.add(candidate);
                }
                next.addAll(applyPositional(matched, compound));
            }
            current = new ArrayList<>(next);
            if (current.isEmpty()) break;
        }
        return current;
    }

    private static Compound parseCompound(String text) {
        Compound compound = new Compound();
        int i = 0;
        Matcher tagMatcher = Pattern.compile("^([a-zA-Z][a-zA-Z0-9-]*|\\*)").matcher(text);
        if (tagMatcher.find()) {
            compound.tag = tagMatcher.group(1).toLowerCase(Locale.ROOT);
            i = tagMatcher.end();
        }
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '#' || c == '.') {
                int j = i + 1;
                while (j < text.length() && isNameChar(text.charAt(j))) j++;
                String name = text.substring(i + 1, j);
                if (c == '#') compound.id = name;
                else if (!name.isEmpty()) compound.classes.add(name);
                i = j;
            } else if (c == '[') {
                int end = text.indexOf(']', i);
                if (end < 0) break;
                String body = text.substring(i + 1, end).trim();
                Matcher m = Pattern.compile("^([-a-zA-Z0-9_:.]+)\\s*(\\*=|\\^=|\\$=|~=|\\|=|=)?\\s*(.*)$")
                        .matcher(body);
                if (m.find()) {
                    String value = m.group(3) == null ? "" : m.group(3).trim();
                    if (value.length() >= 2 && (value.startsWith("\"") || value.startsWith("'"))) {
                        value = value.substring(1, value.length() - 1);
                    }
                    compound.attrTests.add(new String[]{m.group(1).toLowerCase(Locale.ROOT),
                            m.group(2) == null ? "" : m.group(2), value});
                }
                i = end + 1;
            } else if (c == ':') {
                int j = i + 1;
                while (j < text.length() && isNameChar(text.charAt(j))) j++;
                String name = text.substring(i + 1, j).toLowerCase(Locale.ROOT);
                String arg = "";
                if (j < text.length() && text.charAt(j) == '(') {
                    int end = text.indexOf(')', j);
                    if (end < 0) end = text.length();
                    arg = text.substring(j + 1, end).trim();
                    j = Math.min(text.length(), end + 1);
                }
                compound.pseudos.add(new String[]{name, arg});
                i = j;
            } else {
                i++;
            }
        }
        return compound;
    }

    private static boolean isNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '-' || c == '_' || c > 127;
    }

    private static boolean matchesCompound(Node node, Compound compound) {
        if (!compound.tag.isEmpty() && !compound.tag.equals("*") && !node.tag.equals(compound.tag)) return false;
        if (!compound.id.isEmpty() && !compound.id.equals(node.attr("id"))) return false;
        if (!compound.classes.isEmpty()) {
            Set<String> own = new LinkedHashSet<>();
            for (String name : node.attr("class").split("\\s+")) if (!name.isEmpty()) own.add(name);
            if (!own.containsAll(compound.classes)) return false;
        }
        for (String[] test : compound.attrTests) {
            String value = node.attrs.get(test[0]);
            if (value == null) return false;
            switch (test[1]) {
                case "=" -> {
                    if (!value.equals(test[2])) return false;
                }
                case "*=" -> {
                    if (!value.contains(test[2])) return false;
                }
                case "^=" -> {
                    if (!value.startsWith(test[2])) return false;
                }
                case "$=" -> {
                    if (!value.endsWith(test[2])) return false;
                }
                case "~=" -> {
                    boolean hit = false;
                    for (String part : value.split("\\s+")) if (part.equals(test[2])) hit = true;
                    if (!hit) return false;
                }
                case "|=" -> {
                    if (!value.equals(test[2]) && !value.startsWith(test[2] + "-")) return false;
                }
                default -> {
                }
            }
        }
        for (String[] pseudo : compound.pseudos) {
            switch (pseudo[0]) {
                case "nth-child", "nth-of-type" -> {
                    int want = parseInt(pseudo[1], -1);
                    if (want < 1 || siblingIndex(node, pseudo[0].equals("nth-of-type")) != want) return false;
                }
                case "first-child" -> {
                    if (siblingIndex(node, false) != 1) return false;
                }
                case "last-child" -> {
                    if (node.parent == null) return false;
                    List<Node> siblings = node.parent.elements();
                    if (siblings.isEmpty() || siblings.get(siblings.size() - 1) != node) return false;
                }
                case "contains" -> {
                    String needle = pseudo[1].replaceAll("^[\"']|[\"']$", "");
                    if (!node.text().contains(needle)) return false;
                }
                case "empty" -> {
                    if (!node.children.isEmpty()) return false;
                }
                default -> {
                    // eq/lt/gt/first/last 在 applyPositional 处理，其余未知伪类忽略。
                }
            }
        }
        return true;
    }

    private static int siblingIndex(Node node, boolean sameTag) {
        if (node.parent == null) return 1;
        int index = 0;
        for (Node sibling : node.parent.elements()) {
            if (!sameTag || sibling.tag.equals(node.tag)) index++;
            if (sibling == node) return index;
        }
        return index;
    }

    private static List<Node> applyPositional(List<Node> matched, Compound compound) {
        List<Node> list = matched;
        for (String[] pseudo : compound.pseudos) {
            int n = parseInt(pseudo[1], 0);
            switch (pseudo[0]) {
                case "eq" -> list = pick(list, n, n);
                case "lt" -> list = pick(list, 0, n - 1);
                case "gt" -> list = pick(list, n + 1, list.size() - 1);
                case "first" -> list = pick(list, 0, 0);
                case "last" -> list = pick(list, -1, -1);
                default -> {
                }
            }
        }
        return list;
    }

    /** 按索引/范围截取（负数从尾数），越界返回空。 */
    static List<Node> pick(List<Node> list, int from, int to) {
        List<Node> out = new ArrayList<>();
        int size = list.size();
        int start = from < 0 ? size + from : from;
        int end = to < 0 ? size + to : to;
        for (int i = Math.max(0, start); i <= Math.min(size - 1, end); i++) out.add(list.get(i));
        return out;
    }

    private static int parseInt(String text, int fallback) {
        try {
            return Integer.parseInt(text.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    /** 按顶层分隔符切分（跳过 []/()/引号内）。 */
    static List<String> splitTop(String text, char separator) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        char quote = 0;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') quote = c;
            else if (c == '[' || c == '(') depth++;
            else if (c == ']' || c == ')') depth--;
            else if (c == separator && depth == 0) {
                parts.add(text.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(text.substring(start));
        return parts;
    }

    static List<String> splitTopToken(String text, String token) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        char quote = 0;
        int start = 0;
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                i++;
            } else if (c == '"' || c == '\'') {
                quote = c;
                i++;
            } else if (c == '[' || c == '(') {
                depth++;
                i++;
            } else if (c == ']' || c == ')') {
                depth--;
                i++;
            } else if (depth == 0 && text.startsWith(token, i)) {
                parts.add(text.substring(start, i));
                i += token.length();
                start = i;
            } else {
                i++;
            }
        }
        parts.add(text.substring(start));
        return parts;
    }

    // ---------- xpath 子集 ----------

    /**
     * xpath 子集：{@code //tag}、{@code /a/b}、{@code *}、{@code [@a='v']}、{@code [@a]}、
     * {@code [contains(@a,'v')]}、{@code [contains(text(),'v')]}、{@code [n]}（结果集第 n 个）、
     * 末段 {@code /text()} 或 {@code /@attr}、{@code ..} 父级。返回节点列表，
     * 末段为 text()/@attr 时由 {@link #evalXpathText} 取值。
     */
    public static List<Node> xpath(Node root, String expr) {
        String path = expr.trim();
        if (path.startsWith("xpath:")) path = path.substring(6).trim();
        // 去掉末段 text()/@attr，节点部分照常走。
        path = stripXpathTail(path);
        List<Node> current = new ArrayList<>();
        current.add(root);
        int i = 0;
        while (i < path.length()) {
            boolean descendant;
            if (path.startsWith("//", i)) {
                descendant = true;
                i += 2;
            } else if (path.charAt(i) == '/') {
                descendant = false;
                i += 1;
            } else {
                descendant = false;
            }
            if (i >= path.length()) break;
            int end = i;
            int depth = 0;
            char quote = 0;
            while (end < path.length()) {
                char c = path.charAt(end);
                if (quote != 0) {
                    if (c == quote) quote = 0;
                } else if (c == '"' || c == '\'') quote = c;
                else if (c == '[') depth++;
                else if (c == ']') depth--;
                else if (c == '/' && depth == 0) break;
                end++;
            }
            String step = path.substring(i, end).trim();
            i = end;
            if (step.isEmpty() || step.equals(".")) continue;
            if (step.equals("..")) {
                LinkedHashSet<Node> parents = new LinkedHashSet<>();
                for (Node node : current) if (node.parent != null) parents.add(node.parent);
                current = new ArrayList<>(parents);
                continue;
            }
            current = xpathStep(current, step, descendant);
            if (current.isEmpty()) break;
        }
        return current;
    }

    private static String stripXpathTail(String path) {
        if (path.endsWith("/text()")) return path.substring(0, path.length() - 7);
        int at = path.lastIndexOf("/@");
        if (at > 0 && path.substring(at + 2).matches("[-a-zA-Z0-9_:.]+")) return path.substring(0, at);
        return path;
    }

    private static List<Node> xpathStep(List<Node> bases, String step, boolean descendant) {
        String tag = step;
        List<String> predicates = new ArrayList<>();
        int bracket = step.indexOf('[');
        if (bracket >= 0) {
            tag = step.substring(0, bracket);
            Matcher m = Pattern.compile("\\[([^]]*)]").matcher(step.substring(bracket));
            while (m.find()) predicates.add(m.group(1).trim());
        }
        tag = tag.trim().toLowerCase(Locale.ROOT);
        LinkedHashSet<Node> matched = new LinkedHashSet<>();
        for (Node base : bases) {
            List<Node> pool = descendant ? base.descendants() : base.elements();
            for (Node candidate : pool) {
                if (tag.equals("*") || candidate.tag.equals(tag)) matched.add(candidate);
            }
        }
        List<Node> list = new ArrayList<>(matched);
        for (String predicate : predicates) {
            if (predicate.matches("\\d+")) {
                int n = parseInt(predicate, 0);
                list = pick(list, n - 1, n - 1);
                continue;
            }
            List<Node> filtered = new ArrayList<>();
            for (Node node : list) if (xpathPredicate(node, predicate)) filtered.add(node);
            list = filtered;
        }
        return list;
    }

    private static boolean xpathPredicate(Node node, String predicate) {
        Matcher contains = Pattern.compile(
                "contains\\(\\s*(@[-a-zA-Z0-9_:.]+|text\\(\\))\\s*,\\s*(['\"])(.*?)\\2\\s*\\)").matcher(predicate);
        if (contains.find()) {
            String target = contains.group(1);
            String value = target.startsWith("@") ? node.attr(target.substring(1)) : node.text();
            return value.contains(contains.group(3));
        }
        Matcher equals = Pattern.compile("^@([-a-zA-Z0-9_:.]+)\\s*=\\s*(['\"])(.*?)\\2$").matcher(predicate);
        if (equals.find()) return node.attr(equals.group(1)).equals(equals.group(3));
        Matcher notEquals = Pattern.compile("^@([-a-zA-Z0-9_:.]+)\\s*!=\\s*(['\"])(.*?)\\2$").matcher(predicate);
        if (notEquals.find()) return !node.attr(notEquals.group(1)).equals(notEquals.group(3));
        Matcher exists = Pattern.compile("^@([-a-zA-Z0-9_:.]+)$").matcher(predicate);
        if (exists.find()) return node.hasAttr(exists.group(1));
        Matcher textEquals = Pattern.compile("^text\\(\\)\\s*=\\s*(['\"])(.*?)\\1$").matcher(predicate);
        if (textEquals.find()) return node.text().equals(textEquals.group(2));
        return true;
    }

    // ---------- 海阔表达式 ----------

    private static boolean isXpath(String expr) {
        String trimmed = expr.trim();
        return trimmed.startsWith("xpath:") || trimmed.startsWith("//")
                || (trimmed.startsWith("/") && !trimmed.startsWith("/*"));
    }

    private static boolean isExtraction(String segment) {
        String s = segment.trim();
        if (s.equalsIgnoreCase("text") || s.equalsIgnoreCase("html")
                || s.equalsIgnoreCase("outerhtml") || s.equalsIgnoreCase("innerhtml")) return true;
        // 属性名（href/src/title/data-src 等）：单 token 且不含选择器符号。
        return s.matches("[a-zA-Z][a-zA-Z0-9_-]*") && !isKnownTag(s);
    }

    private static boolean isKnownTag(String s) {
        return Set.of("a", "p", "div", "span", "img", "li", "ul", "ol", "table", "tr", "td",
                "th", "h1", "h2", "h3", "h4", "h5", "h6", "body", "html", "section", "article",
                "header", "footer", "nav", "main", "form", "input", "button", "select", "option",
                "video", "source", "i", "b", "em", "strong", "small", "label", "dl", "dt", "dd")
                .contains(s.toLowerCase(Locale.ROOT));
    }

    /**
     * 求值海阔表达式取字符串：{@code sel&&Text}、{@code sel&&href}、{@code sel1&&sel2&&Text}、
     * {@code sel,0&&Text}、{@code sel&&Text--排除选择器}、{@code a||b} 后备、xpath。
     * 无提取段时默认取首个匹配的文本。href/src 类属性按 base 解析为绝对地址。
     */
    public static String eval(Node root, String expr, String baseUrl) {
        if (root == null || expr == null || expr.trim().isEmpty()) return "";
        for (String alternative : splitTopToken(expr, "||")) {
            String value = evalAlternative(root, alternative.trim(), baseUrl);
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    private static String evalAlternative(Node root, String expr, String baseUrl) {
        List<String> excludeParts = splitTopToken(expr, "--");
        String main = excludeParts.get(0).trim();
        List<String> exclusions = new ArrayList<>();
        for (int i = 1; i < excludeParts.size(); i++) {
            String part = excludeParts.get(i).trim();
            if (!part.isEmpty()) exclusions.add(part);
        }
        if (isXpath(main)) {
            List<Node> nodes = xpath(root, main);
            if (nodes.isEmpty()) return "";
            Node node = applyExclusions(nodes.get(0), exclusions);
            if (main.endsWith("/text()")) return node.text();
            int at = main.lastIndexOf("/@");
            if (at > 0 && main.substring(at + 2).matches("[-a-zA-Z0-9_:.]+")) {
                return resolveAttr(baseUrl, main.substring(at + 2), node.attr(main.substring(at + 2)));
            }
            return node.text();
        }
        List<String> segments = splitTopToken(main, "&&");
        String extraction = "Text";
        int selectorCount = segments.size();
        if (segments.size() > 1 && isExtraction(segments.get(segments.size() - 1))) {
            extraction = segments.get(segments.size() - 1).trim();
            selectorCount = segments.size() - 1;
        } else if (segments.size() == 1 && isExtraction(segments.get(0))
                && (segments.get(0).equalsIgnoreCase("text") || segments.get(0).equalsIgnoreCase("html"))) {
            extraction = segments.get(0).trim();
            selectorCount = 0;
        }
        List<Node> nodes = selectChain(root, segments.subList(0, selectorCount));
        if (nodes.isEmpty()) return "";
        Node node = applyExclusions(nodes.get(0), exclusions);
        return extract(node, extraction, baseUrl);
    }

    /** 链式选择：每段在上一段结果的后代里选，段尾 {@code ,索引} 或 {@code ,起:止} 截取。 */
    public static List<Node> selectChain(Node root, List<String> segments) {
        List<Node> current = new ArrayList<>();
        current.add(root);
        for (String raw : segments) {
            String segment = raw.trim();
            if (segment.isEmpty()) continue;
            if (isXpath(segment)) {
                LinkedHashSet<Node> next = new LinkedHashSet<>();
                for (Node base : current) next.addAll(xpath(base, segment));
                current = new ArrayList<>(next);
                continue;
            }
            // 段尾索引：sel,0 / sel,-1 / sel,1:3（逗号分组选择器不带纯数字尾段，不冲突）。
            int[] range = null;
            Matcher indexMatcher = Pattern.compile(",\\s*(-?\\d+)\\s*(?::\\s*(-?\\d+))?\\s*$").matcher(segment);
            if (indexMatcher.find()) {
                int from = parseInt(indexMatcher.group(1), 0);
                int to = indexMatcher.group(2) == null ? from : parseInt(indexMatcher.group(2), from);
                range = new int[]{from, to};
                segment = segment.substring(0, indexMatcher.start()).trim();
            }
            LinkedHashSet<Node> next = new LinkedHashSet<>();
            for (Node base : current) {
                List<Node> matched = segment.isEmpty() ? List.of(base) : select(base, segment);
                if (range != null) matched = pick(matched, range[0], range[1]);
                next.addAll(matched);
            }
            current = new ArrayList<>(next);
            if (current.isEmpty()) break;
        }
        return current;
    }

    /** 列表段求值（选择器规则第一段 / pdfa）：支持链、索引、-- 排除、|| 后备。 */
    public static List<Node> evalNodes(Node root, String expr) {
        if (root == null || expr == null || expr.trim().isEmpty()) return new ArrayList<>();
        for (String alternative : splitTopToken(expr, "||")) {
            List<String> excludeParts = splitTopToken(alternative.trim(), "--");
            String main = excludeParts.get(0).trim();
            List<Node> nodes;
            if (isXpath(main)) {
                nodes = xpath(root, main);
            } else {
                List<String> segments = splitTopToken(main, "&&");
                int count = segments.size();
                if (count > 1 && isExtraction(segments.get(count - 1))) count--;
                nodes = selectChain(root, segments.subList(0, count));
            }
            if (!nodes.isEmpty()) {
                List<String> exclusions = new ArrayList<>();
                for (int i = 1; i < excludeParts.size(); i++) {
                    String part = excludeParts.get(i).trim();
                    if (!part.isEmpty()) exclusions.add(part);
                }
                if (exclusions.isEmpty()) return nodes;
                List<Node> cleaned = new ArrayList<>();
                for (Node node : nodes) {
                    // 节点自身命中排除选择器（如 div.item--.ad）时整条去掉，
                    // 否则只剔除其后代中的命中部分。
                    boolean selfExcluded = false;
                    for (String exclusion : exclusions) {
                        if (matchesSelector(node, exclusion)) selfExcluded = true;
                    }
                    if (!selfExcluded) cleaned.add(applyExclusions(node, exclusions));
                }
                return cleaned;
            }
        }
        return new ArrayList<>();
    }

    /** pdfa 语义：每条匹配的 outerHtml（末段为提取时取提取值）。 */
    public static List<String> evalArray(Node root, String expr, String baseUrl) {
        List<String> out = new ArrayList<>();
        if (root == null || expr == null || expr.trim().isEmpty()) return out;
        for (String alternative : splitTopToken(expr, "||")) {
            String main = splitTopToken(alternative.trim(), "--").get(0).trim();
            List<String> segments = splitTopToken(main, "&&");
            String extraction = null;
            if (!isXpath(main) && segments.size() > 1 && isExtraction(segments.get(segments.size() - 1))) {
                extraction = segments.get(segments.size() - 1).trim();
            }
            List<Node> nodes = evalNodes(root, alternative.trim());
            if (nodes.isEmpty()) continue;
            for (Node node : nodes) {
                out.add(extraction == null ? node.outerHtml() : extract(node, extraction, baseUrl));
            }
            return out;
        }
        return out;
    }

    /** 节点自身是否命中选择器（单 compound 精确判定；复杂选择器退化为后代命中判定）。 */
    static boolean matchesSelector(Node node, String selector) {
        String trimmed = selector.trim();
        if (trimmed.isEmpty()) return false;
        if (!trimmed.contains(" ") && !trimmed.contains(">") && !trimmed.contains(",")) {
            return matchesCompound(node, parseCompound(trimmed));
        }
        return false;
    }

    private static Node applyExclusions(Node node, List<String> exclusions) {
        if (exclusions.isEmpty()) return node;
        Node clone = node.deepClone();
        for (String exclusion : exclusions) {
            for (Node hit : select(clone, exclusion)) {
                if (hit.parent != null) hit.parent.children.remove(hit);
            }
        }
        return clone;
    }

    private static String extract(Node node, String extraction, String baseUrl) {
        if (extraction.equalsIgnoreCase("text")) return node.text();
        if (extraction.equalsIgnoreCase("html") || extraction.equalsIgnoreCase("innerhtml")) {
            return node.innerHtml().trim();
        }
        if (extraction.equalsIgnoreCase("outerhtml")) return node.outerHtml();
        String value = node.attr(extraction);
        if (value.isEmpty()) {
            // 常见懒加载图片属性互备。
            if (extraction.equalsIgnoreCase("src")) {
                for (String alt : new String[]{"data-src", "data-original", "data-lazy-src", "poster"}) {
                    value = node.attr(alt);
                    if (!value.isEmpty()) break;
                }
            }
        }
        return resolveAttr(baseUrl, extraction, value);
    }

    private static String resolveAttr(String baseUrl, String attr, String value) {
        String name = attr.toLowerCase(Locale.ROOT);
        if (name.equals("href") || name.equals("src") || name.equals("data-src")
                || name.equals("data-original") || name.equals("poster") || name.equals("action")) {
            return absUrl(baseUrl, value);
        }
        return value == null ? "" : value.trim();
    }
}
