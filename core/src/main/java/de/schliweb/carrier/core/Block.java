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
        StringBuilder out = new StringBuilder();
        for (Block block : blocks) {
            String text = block.text();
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
