package de.schliweb.carrier.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Makes {@link Block}s of HTML. This is no browser: what it does not know it leaves out, so there are no
 * scripts, no styles, no forms, and nothing is ever fetched. Colours do not count, so white writing on
 * white paper can be seen.
 */
final class Html {
    private static final int MOST_ELEMENTS = 200_000;
    private static final int DEEPEST = 200;
    private static final int MOST_BLOCKS = 20_000;

    private static final Set<String> EMPTY = Set.of("area", "base", "br", "col", "embed", "hr", "img",
            "input", "link", "meta", "param", "source", "track", "wbr");
    /** What stands in them is no writing. */
    private static final Set<String> LEFT_OUT = Set.of("script", "style", "head", "title", "template", "noscript",
            "object", "iframe", "svg", "math", "audio", "video", "canvas", "select", "textarea", "noframes");
    /** Read until their own end, whatever stands in them. */
    private static final Set<String> RAW = Set.of("script", "style", "title", "textarea", "noframes", "iframe",
            "xmp", "noembed");
    private static final Set<String> PARAGRAPHS = Set.of("p", "div", "ul", "ol", "li", "dl", "dt", "dd", "table",
            "tbody", "thead", "tfoot", "tr", "td", "th", "blockquote", "pre", "h1", "h2", "h3", "h4", "h5", "h6",
            "center", "article", "section", "header", "footer", "main", "nav", "aside", "address", "figure",
            "figcaption", "form", "fieldset", "caption", "body", "html", "hr");

    // Compiled once: a letter easily has thousands of elements with a style.
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final Pattern BOLD = Pattern.compile("font-weight:(?:bold|[6-9]00)");
    private static final Pattern TOO_SMALL = Pattern.compile("(?:^|;)(?:max-height|max-width|opacity):0(?:\\.0+)?(?:px)?(?:!important)?(?:;|$)");
    private static final Pattern SIZE = Pattern.compile("(?:^|;)font-size:([^;!]*)");
    private static final Pattern ZERO = Pattern.compile("0*(?:\\.0*)?(?:[a-z]+|%)?");

    static final class Node {
        /** Its style without spaces, once it was asked for. */
        private String css;
        final String name;
        final String text;
        final Map<String, String> values;
        final List<Node> children = new ArrayList<>();

        Node(String name, String text, Map<String, String> values) {
            this.name = name;
            this.text = text;
            this.values = values;
        }

        String value(String key) {
            return values.getOrDefault(key, "");
        }
    }

    /** What was left out, for the reader to know. */
    static final class Result {
        final List<Block> blocks = new ArrayList<>();
        /** Pictures that would have been fetched from somewhere. */
        int remoteImages;
        boolean isCut;
        /** There was something one is not meant to see. */
        boolean hasHidden;
    }

    private final ToIntFunction<String> imageByContentId;
    private final Result result = new Result();
    private final List<Block.Run> runs = new ArrayList<>();
    private boolean endsWithSpace = true;
    private int quote;
    private int indent;
    private String bullet = "";
    /** Written in size 0. Unlike {@link #isHidden}, what is inside may have a size of its own again. */
    private boolean isTiny;

    private record Style(boolean bold, boolean italic, boolean mono, boolean struck, boolean pre, int heading,
            String link) {}

    private Html(ToIntFunction<String> imageByContentId) {
        this.imageByContentId = imageByContentId;
    }

    /** @param imageByContentId the number of the letter's own picture with that Content-ID, or -1 */
    static Result read(String html, ToIntFunction<String> imageByContentId) {
        Html reader = new Html(imageByContentId);
        Node root = tree(html, reader.result);
        reader.walk(root, new Style(false, false, false, false, false, 0, ""));
        reader.close(false, 0);
        return reader.result;
    }

    // ---- From letters to a tree

    static Node tree(String html, Result result) {
        Node root = new Node("html", null, Map.of());
        Deque<Node> open = new ArrayDeque<>();
        open.push(root);
        int elements = 0;
        int at = 0;
        while (at < html.length()) {
            int tag = html.indexOf('<', at);
            if (tag < 0) {
                tag = html.length();
            }
            if (tag > at) {
                open.peek().children.add(new Node("", unescape(html.substring(at, tag)), Map.of()));
            }
            if (tag >= html.length()) {
                break;
            }
            if (elements++ > MOST_ELEMENTS) {
                result.isCut = true;
                break;
            }
            at = tag + 1;
            if (html.startsWith("!--", at)) {
                int end = html.indexOf("-->", at + 1);
                at = end < 0 ? html.length() : end + 3;
                continue;
            }
            char c = at < html.length() ? html.charAt(at) : ' ';
            boolean isEnd = c == '/';
            char first = isEnd && at + 1 < html.length() ? html.charAt(at + 1) : c;
            if (c == '!' || c == '?' || isEnd && !isLetter(first)) {
                int end = html.indexOf('>', at);
                at = end < 0 ? html.length() : end + 1;
                continue;
            }
            if (!isLetter(first)) {
                open.peek().children.add(new Node("", "<", Map.of()));
                continue;
            }
            int from = isEnd ? at + 1 : at;
            int to = from;
            while (to < html.length() && " \t\r\n\f/>".indexOf(html.charAt(to)) < 0) {
                to++;
            }
            String name = html.substring(from, to).toLowerCase(Locale.ROOT);
            Map<String, String> values = new HashMap<>();
            at = values(html, to, values);
            if (isEnd) {
                if (name.equals("p") || name.equals("br")) {
                    open.peek().children.add(new Node("br", null, Map.of()));
                }
                end(open, name);
                continue;
            }
            begin(open, name);
            Node node = new Node(name, null, values);
            if (open.size() < DEEPEST) {
                open.peek().children.add(node);
            }
            if (RAW.contains(name)) {
                int end = indexOfEnd(html, name, at);
                if (name.equals("xmp")) {
                    node.children.add(new Node("", html.substring(at, end), Map.of()));
                }
                int close = html.indexOf('>', end);
                at = close < 0 ? html.length() : close + 1;
            } else if (!EMPTY.contains(name) && open.size() < DEEPEST) {
                open.push(node);
            }
        }
        return root;
    }

    private static int indexOfEnd(String html, String name, int from) {
        String end = "</" + name;
        for (int i = html.indexOf("</", from); i >= 0; i = html.indexOf("</", i + 2)) {
            if (html.regionMatches(true, i, end, 0, end.length())) {
                return i;
            }
        }
        return html.length();
    }

    private static boolean isLetter(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    /** Reads name="value" pairs until behind the tag's end. */
    private static int values(String html, int at, Map<String, String> values) {
        int length = html.length();
        while (at < length) {
            char c = html.charAt(at);
            if (c == '>') {
                return at + 1;
            }
            if (c == '/' || c <= ' ') {
                at++;
                continue;
            }
            int from = at++;
            while (at < length && "=/>".indexOf(html.charAt(at)) < 0 && html.charAt(at) > ' ') {
                at++;
            }
            String name = html.substring(from, at).toLowerCase(Locale.ROOT);
            int look = at;
            while (look < length && html.charAt(look) <= ' ') {
                look++;
            }
            String value = "";
            if (look < length && html.charAt(look) == '=') {
                at = look + 1;
                while (at < length && html.charAt(at) <= ' ') {
                    at++;
                }
                char mark = at < length ? html.charAt(at) : ' ';
                if (mark == '"' || mark == '\'') {
                    int end = html.indexOf(mark, at + 1);
                    end = end < 0 ? length : end;
                    value = html.substring(at + 1, end);
                    at = Math.min(length, end + 1);
                } else {
                    from = at;
                    while (at < length && html.charAt(at) > ' ' && html.charAt(at) != '>') {
                        at++;
                    }
                    value = html.substring(from, at);
                }
            }
            if (values.size() < 100) {
                values.putIfAbsent(name, unescape(value));
            }
        }
        return length;
    }

    /** Some elements end where the next one begins. */
    private static void begin(Deque<Node> open, String name) {
        if (PARAGRAPHS.contains(name)) {
            closeWithin(open, Set.of("p"), Set.of("table", "td", "th", "div", "li", "blockquote"));
        }
        switch (name) {
            case "li" -> closeWithin(open, Set.of("li"), Set.of("ul", "ol", "table"));
            case "dt", "dd" -> closeWithin(open, Set.of("dt", "dd"), Set.of("dl", "table"));
            case "td", "th" -> closeWithin(open, Set.of("td", "th"), Set.of("tr", "table"));
            case "tr" -> closeWithin(open, Set.of("tr"), Set.of("table"));
            case "tbody", "thead", "tfoot" -> closeWithin(open, Set.of("tbody", "thead", "tfoot"), Set.of("table"));
            default -> { }
        }
    }

    private static void closeWithin(Deque<Node> open, Set<String> names, Set<String> borders) {
        int count = 0;
        for (Node node : open) {
            count++;
            if (names.contains(node.name)) {
                for (int i = 0; i < count; i++) {
                    open.pop();
                }
                return;
            }
            if (borders.contains(node.name)) {
                return;
            }
        }
    }

    private static void end(Deque<Node> open, String name) {
        boolean isOfTable = Set.of("table", "tr", "td", "th", "tbody", "thead", "tfoot").contains(name);
        int count = 0;
        for (Node node : open) {
            count++;
            if (count == open.size()) {
                return; // never the root
            }
            if (node.name.equals(name)) {
                for (int i = 0; i < count; i++) {
                    open.pop();
                }
                return;
            }
            // A </div> too many in a cell does not end the table around it.
            if (!isOfTable && (node.name.equals("td") || node.name.equals("th"))) {
                return;
            }
        }
    }

    // ---- From the tree to blocks

    private void walk(Node node, Style style) {
        boolean before = isTiny;
        isTiny = isTiny(node, before);
        walkIn(node, style);
        isTiny = before;
    }

    /** Many letters have it so around everything, for no gaps between columns and pictures. */
    private static boolean isTiny(Node node, boolean isAround) {
        String css = css(node);
        String size = "";
        if (css.contains("font-size:")) {
            Matcher found = SIZE.matcher(css);
            while (found.find()) {
                size = found.group(1);
            }
        }
        if (size.isEmpty() || size.equals("inherit") || isAround && (size.endsWith("%") || size.endsWith("em") && !size.endsWith("rem"))) {
            return isAround;
        }
        return Character.isDigit(size.charAt(0)) && ZERO.matcher(size).matches();
    }

    private void walkIn(Node node, Style style) {
        if (result.blocks.size() > MOST_BLOCKS) {
            result.isCut = true;
            return;
        }
        if (node.text != null) {
            if (isTiny) {
                result.hasHidden |= !node.text.isBlank();
            } else {
                add(Clean.text(node.text), style);
            }
            return;
        }
        if (LEFT_OUT.contains(node.name) && !node.name.equals("html")) {
            return;
        }
        if (isHidden(node)) {
            result.hasHidden = true;
            return;
        }
        switch (node.name) {
            case "br" -> {
                // Lines stay together in one block; an empty one is a paragraph's end.
                runs.add(new Block.Run("\n", false, false, false, false, ""));
                endsWithSpace = true;
                return;
            }
            case "hr" -> {
                close(style.pre, style.heading);
                result.blocks.add(new Block(Block.Kind.RULE, quote, indent, "", List.of(), -1, List.of()));
                return;
            }
            case "img" -> {
                image(node, style);
                return;
            }
            case "table" -> {
                close(style.pre, style.heading);
                if (table(node)) {
                    return;
                }
            }
            default -> { }
        }
        Style mine = switch (node.name) {
            case "b", "strong", "th" -> new Style(true, style.italic, style.mono, style.struck, style.pre, style.heading, style.link);
            case "i", "em", "cite", "var", "dfn" -> new Style(style.bold, true, style.mono, style.struck, style.pre, style.heading, style.link);
            case "code", "tt", "kbd", "samp" -> new Style(style.bold, style.italic, true, style.struck, style.pre, style.heading, style.link);
            case "s", "strike", "del" -> new Style(style.bold, style.italic, style.mono, true, style.pre, style.heading, style.link);
            case "pre", "xmp", "listing" -> new Style(style.bold, style.italic, true, style.struck, true, 0, style.link);
            case "h1", "h2", "h3", "h4", "h5", "h6" -> new Style(style.bold, style.italic, style.mono, style.struck, style.pre, node.name.charAt(1) - '0', style.link);
            case "a" -> new Style(style.bold, style.italic, style.mono, style.struck, style.pre, style.heading, Links.allowed(node.value("href")));
            default -> style;
        };
        String css = css(node);
        if (css.contains("font-weight:") && BOLD.matcher(css).find()) {
            mine = new Style(true, mine.italic, mine.mono, mine.struck, mine.pre, mine.heading, mine.link);
        }
        if (css.contains("white-space:pre")) {
            mine = new Style(mine.bold, mine.italic, mine.mono, mine.struck, true, mine.heading, mine.link);
        }
        boolean isParagraph = PARAGRAPHS.contains(node.name);
        if (isParagraph) {
            close(style.pre, style.heading);
        }
        boolean isQuote = node.name.equals("blockquote");
        boolean isList = node.name.equals("ul") || node.name.equals("ol") || node.name.equals("dd");
        quote += isQuote && quote < 20 ? 1 : 0;
        indent += isList && indent < 20 ? 1 : 0;
        int number = 1;
        try {
            number = node.name.equals("ol") && !node.value("start").isEmpty() ? Integer.parseInt(node.value("start").strip()) : 1;
        } catch (NumberFormatException e) {
            // counts from 1
        }
        for (Node child : node.children) {
            if (child.name.equals("li")) {
                close(mine.pre, mine.heading);
                bullet = node.name.equals("ol") ? number++ + "." : "•";
            }
            walk(child, mine);
        }
        if (isParagraph) {
            close(mine.pre, mine.heading);
        }
        if (node.name.equals("li")) {
            bullet = "";
        }
        quote -= isQuote && quote > 0 ? 1 : 0;
        indent -= isList && indent > 0 ? 1 : 0;
    }

    private static String css(Node node) {
        if (node.css == null) {
            String style = node.value("style");
            node.css = style.isEmpty() ? "" : SPACE.matcher(style.toLowerCase(Locale.ROOT)).replaceAll("");
        }
        return node.css;
    }

    /** The first lines for other programs' lists are often hidden, and so is what filters shall read. */
    private static boolean isHidden(Node node) {
        String css = css(node);
        return node.values.containsKey("hidden") || css.contains("display:none") || css.contains("visibility:hidden")
                || css.contains(":0") && (css.contains("overflow:hidden") || css.contains("opacity:"))
                        && TOO_SMALL.matcher(css).find();
    }

    private void add(String text, Style style) {
        String out = text;
        if (!style.pre) {
            StringBuilder line = new StringBuilder(text.length());
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == ' ' || c == '\n' || c == '\t') {
                    if (!endsWithSpace) {
                        line.append(' ');
                    }
                    endsWithSpace = true;
                } else {
                    line.append(c);
                    endsWithSpace = false;
                }
            }
            out = line.toString();
        } else if (!text.isEmpty()) {
            endsWithSpace = false;
        }
        if (!out.isEmpty()) {
            Block.Run last = runs.isEmpty() ? null : runs.get(runs.size() - 1);
            Block.Run run = new Block.Run(out, style.bold, style.italic, style.mono, style.struck, style.link);
            if (last != null && last.bold() == run.bold() && last.italic() == run.italic() && last.mono() == run.mono()
                    && last.struck() == run.struck() && last.link().equals(run.link()) && last.text().length() < 10_000) {
                runs.set(runs.size() - 1, new Block.Run(last.text() + out, run.bold(), run.italic(), run.mono(), run.struck(), run.link()));
            } else {
                runs.add(run);
            }
        }
    }

    private void image(Node node, Style style) {
        String source = node.value("src").strip();
        String alt = Clean.line(node.value("alt"));
        if (source.regionMatches(true, 0, "cid:", 0, 4)) {
            int number = imageByContentId.applyAsInt(source.substring(4));
            if (number >= 0) {
                close(style.pre, style.heading);
                result.blocks.add(new Block(Block.Kind.IMAGE, quote, indent, "", List.of(), number, List.of()));
                return;
            }
        } else if (!source.regionMatches(true, 0, "data:", 0, 5) && !source.isEmpty()) {
            result.remoteImages++;
        }
        if (!alt.isEmpty()) {
            add("[" + alt + "]", style);
        }
    }

    /**
     * Shows a table as one only if it is one: rows with several cells that hold nothing but short
     * writing. Most tables in letters only put pictures and paragraphs in their place; those are read
     * cell by cell.
     */
    private boolean table(Node node) {
        List<Node> rows = new ArrayList<>();
        for (Node child : node.children) {
            if (child.name.equals("tr")) {
                rows.add(child);
            } else if (Set.of("tbody", "thead", "tfoot").contains(child.name)) {
                child.children.stream().filter(n -> n.name.equals("tr")).forEach(rows::add);
            }
        }
        List<List<List<Block.Run>>> cells = new ArrayList<>();
        int widest = 0;
        for (Node row : rows) {
            if (isHidden(row)) {
                continue;
            }
            List<List<Block.Run>> line = new ArrayList<>();
            for (Node cell : row.children) {
                if (!cell.name.equals("td") && !cell.name.equals("th")) {
                    continue;
                }
                if (!isShort(cell, 0)) {
                    return false;
                }
                Html inner = new Html(imageByContentId);
                inner.isTiny = isTiny(row, isTiny);
                inner.walk(cell, new Style(false, false, false, false, false, 0, ""));
                inner.close(false, 0);
                List<Block.Run> all = new ArrayList<>();
                int length = 0;
                for (Block block : inner.result.blocks) {
                    if (!all.isEmpty()) {
                        all.add(Block.Run.plain("\n"));
                    }
                    all.addAll(block.runs());
                    length += block.text().length();
                }
                if (length > 300) {
                    return false;
                }
                line.add(all);
            }
            if (line.stream().anyMatch(cell -> !cell.isEmpty())) {
                widest = Math.max(widest, (int) line.stream().filter(cell -> !cell.isEmpty()).count());
                cells.add(line);
            }
        }
        if (cells.size() < 2 || widest < 2 || widest > 12 || cells.size() > 2000) {
            return false;
        }
        result.blocks.add(new Block(Block.Kind.TABLE, quote, indent, "", List.of(), -1, cells));
        return true;
    }

    private static boolean isShort(Node node, int depth) {
        if (depth > 20 || Set.of("table", "img", "ul", "ol", "blockquote", "pre", "hr", "h1", "h2").contains(node.name)) {
            return false;
        }
        return node.children.stream().allMatch(child -> isShort(child, depth + 1));
    }

    /** Ends the paragraph that is open, if there is anything in it. */
    private void close(boolean isPre, int heading) {
        while (!runs.isEmpty() && runs.get(runs.size() - 1).text().isBlank()) {
            runs.remove(runs.size() - 1);
        }
        while (!runs.isEmpty() && runs.get(0).text().isBlank() && !isPre) {
            runs.remove(0);
        }
        endsWithSpace = true;
        if (runs.isEmpty()) {
            return;
        }
        Block.Run last = runs.get(runs.size() - 1);
        runs.set(runs.size() - 1, new Block.Run(last.text().stripTrailing(), last.bold(), last.italic(), last.mono(),
                last.struck(), last.link()));
        Block.Kind kind = heading > 0 ? Block.Kind.HEADING : isPre ? Block.Kind.PRE : Block.Kind.TEXT;
        result.blocks.add(new Block(kind, quote, indent, bullet, List.copyOf(runs), -1, List.of()));
        bullet = "";
        runs.clear();
    }

    // ---- &auml; and the like

    private static final Map<String, Integer> NAMES = names();

    private static Map<String, Integer> names() {
        Map<String, Integer> all = new HashMap<>();
        String latin = "nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr deg plusmn "
                + "sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest Agrave Aacute "
                + "Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml ETH Ntilde "
                + "Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig agrave "
                + "aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute icirc iuml eth "
                + "ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml";
        int code = 0xA0;
        for (String name : latin.split(" ")) {
            all.put(name, code++);
        }
        String others = "quot 34 amp 38 lt 60 gt 62 apos 39 QUOT 34 AMP 38 LT 60 GT 62 OElig 338 oelig 339 Scaron 352 "
                + "scaron 353 Yuml 376 fnof 402 circ 710 tilde 732 ensp 8194 emsp 8195 thinsp 8201 zwnj 8204 zwj 8205 "
                + "lrm 8206 rlm 8207 ndash 8211 mdash 8212 lsquo 8216 rsquo 8217 sbquo 8218 ldquo 8220 rdquo 8221 "
                + "bdquo 8222 dagger 8224 Dagger 8225 bull 8226 hellip 8230 permil 8240 prime 8242 Prime 8243 "
                + "lsaquo 8249 rsaquo 8250 oline 8254 frasl 8260 euro 8364 trade 8482 larr 8592 uarr 8593 rarr 8594 "
                + "darr 8595 harr 8596 rArr 8658 hArr 8660 minus 8722 infin 8734 asymp 8776 ne 8800 le 8804 ge 8805 "
                + "sum 8721 radic 8730 Alpha 913 Beta 914 Gamma 915 Delta 916 Omega 937 alpha 945 beta 946 gamma 947 "
                + "delta 948 epsilon 949 lambda 955 mu 956 pi 960 sigma 963 tau 964 phi 966 omega 969 spades 9824 "
                + "clubs 9827 hearts 9829 diams 9830 check 10003 star 9734 starf 9733 phone 9742 numsp 8199 hairsp 8202 "
                + "zwsp 8203 num 35 excl 33 comma 44 period 46 colon 58 semi 59 lpar 40 rpar 41 sol 47 lowbar 95 "
                + "commat 64 percnt 37 dollar 36 plus 43 equals 61 quest 63 ast 42 vert 124 Tab 9 NewLine 10 hyphen 8208 dash 8208";
        String[] pairs = others.split(" ");
        for (int i = 0; i < pairs.length; i += 2) {
            all.put(pairs[i], Integer.valueOf(pairs[i + 1]));
        }
        return Map.copyOf(all);
    }

    static String unescape(String text) {
        int at = text.indexOf('&');
        if (at < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int done = 0;
        for (; at >= 0; at = text.indexOf('&', at)) {
            int end = at + 1;
            while (end < text.length() && end - at < 12 && (Character.isLetterOrDigit(text.charAt(end)) || text.charAt(end) == '#')) {
                end++;
            }
            int code = code(text.substring(at + 1, end));
            if (code < 0) {
                at++;
                continue;
            }
            out.append(text, done, at).appendCodePoint(code);
            at = end < text.length() && text.charAt(end) == ';' ? end + 1 : end;
            done = at;
        }
        return out.append(text, done, text.length()).toString();
    }

    private static int code(String name) {
        if (!name.startsWith("#")) {
            return NAMES.getOrDefault(name, -1);
        }
        try {
            boolean isHex = name.length() > 1 && Character.toLowerCase(name.charAt(1)) == 'x';
            int code = isHex ? Integer.parseInt(name.substring(2), 16) : Integer.parseInt(name.substring(1));
            if (code >= 0x80 && code < 0xA0) { // meant as Windows writes them
                return Codes.text(new byte[] {(byte) code}, "windows-1252").codePointAt(0);
            }
            return code <= 0 || code > 0x10FFFF || code >= 0xD800 && code < 0xE000 ? 0xFFFD : code;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
