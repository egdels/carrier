package de.schliweb.carrier.core;

import java.util.List;

/**
 * A piece of a letter as it is shown: all that is left of its HTML. There is nothing in it that could
 * be run or fetched; the only addresses are those of links, and only a click opens one.
 *
 * @param quote how many times quoted
 * @param indent how deep in lists
 * @param bullet what stands before it, or empty
 * @param image the number of the attachment that is the picture, for {@link Kind#IMAGE}
 * @param rows for {@link Kind#TABLE}: rows of cells
 */
public record Block(Kind kind, int quote, int indent, String bullet, List<Run> runs, int image,
        List<List<List<Run>>> rows) {
    public enum Kind { TEXT, HEADING, PRE, RULE, IMAGE, TABLE }

    /** Letters in one style. {@code link} is empty or a http, https or mailto address. */
    public record Run(String text, boolean bold, boolean italic, boolean mono, boolean struck, String link) {
        static Run plain(String text) {
            return new Run(text, false, false, false, false, "");
        }
    }

    static Block text(int quote, List<Run> runs) {
        return new Block(Kind.TEXT, quote, 0, "", runs, -1, List.of());
    }

    public String text() {
        StringBuilder out = new StringBuilder(bullet.isEmpty() ? "" : bullet + " ");
        runs.forEach(run -> out.append(run.text()));
        for (List<List<Run>> row : rows) {
            for (List<Run> cell : row) {
                cell.forEach(run -> out.append(run.text()));
                out.append('\t');
            }
            out.append('\n');
        }
        return out.toString();
    }

    /** All of them as one text. */
    public static String text(List<Block> blocks) {
        return text(blocks, false);
    }

    /** As {@link #text()}, with the addresses behind the words that lead there. */
    private String textWithLinks() {
        Block with = new Block(kind, quote, indent, bullet, withLinks(runs), image,
                rows.stream().map(row -> row.stream().map(Block::withLinks).toList()).toList());
        return with.text();
    }

    private static List<Run> withLinks(List<Run> runs) {
        List<Run> all = new java.util.ArrayList<>();
        StringBuilder words = new StringBuilder();
        for (int i = 0; i < runs.size(); i++) {
            Run run = runs.get(i);
            all.add(run);
            words.append(run.text());
            boolean isLast = i + 1 == runs.size() || !runs.get(i + 1).link().equals(run.link());
            if (isLast) {
                if (!run.link().isEmpty() && !bare(words.toString()).equals(bare(run.link()))) {
                    all.add(Run.plain(" <" + run.link() + ">"));
                }
                words.setLength(0);
            }
        }
        return all;
    }

    /**
     * The same as {@link #text(List)}, with nothing of how it looked but the links, which stay links. Only so many of
     * them: each is a piece of its own to draw, and a hostile letter has 100,000.
     */
    public static List<Run> onlyLinks(List<Block> blocks, int most) {
        List<Run> all = new java.util.ArrayList<>();
        StringBuilder words = new StringBuilder(); // since the last link
        int count = 0;
        for (Block block : blocks) {
            String mark = "> ".repeat(block.quote());
            if (block.text().isEmpty() && mark.isEmpty()) {
                continue;
            }
            words.append(mark).append(block.bullet().isEmpty() ? "" : block.bullet() + " ");
            List<Run> runs = new java.util.ArrayList<>(block.runs());
            for (List<List<Run>> row : block.rows()) {
                for (List<Run> cell : row) {
                    runs.addAll(cell);
                    runs.add(Run.plain("\t"));
                }
                runs.add(Run.plain("\n"));
            }
            for (Run run : runs) {
                String text = mark.isEmpty() ? run.text() : run.text().replace("\n", "\n" + mark);
                if (run.link().isEmpty() || text.isEmpty() || count >= most) {
                    words.append(text);
                    continue;
                }
                if (words.length() > 0) {
                    all.add(Run.plain(words.toString()));
                    words.setLength(0);
                }
                all.add(new Run(text, false, false, false, false, run.link()));
                count++;
            }
            words.append('\n');
        }
        if (words.length() > 0) {
            all.add(Run.plain(words.toString()));
        }
        return all;
    }

    private static String bare(String link) {
        return link.strip().toLowerCase(java.util.Locale.ROOT).replaceFirst("^(?:https?://|mailto:)", "").replaceFirst("/$", "");
    }

    static String text(List<Block> blocks, boolean withLinks) {
        StringBuilder out = new StringBuilder();
        for (Block block : blocks) {
            String text = withLinks ? block.textWithLinks() : block.text();
            if (block.quote() > 0) {
                String mark = "> ".repeat(block.quote());
                text = mark + text.replace("\n", "\n" + mark);
            }
            if (!text.isEmpty()) {
                out.append(text).append('\n');
            }
        }
        return out.toString();
    }
}
