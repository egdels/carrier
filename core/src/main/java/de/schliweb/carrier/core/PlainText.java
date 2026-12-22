package de.schliweb.carrier.core;

import java.util.ArrayList;
import java.util.List;

/** A letter without HTML: paragraphs, and what is quoted with ">". */
final class PlainText {
    private PlainText() {}

    static List<Block> blocks(String raw, boolean isFlowed, boolean deletesSpace) {
        List<Block> blocks = new ArrayList<>();
        StringBuilder open = new StringBuilder();
        int openQuote = 0;
        boolean hasLine = false;
        boolean goesOn = false;
        for (String line : Clean.text(raw).stripTrailing().split("\n", -1)) {
            int quote = 0;
            int at = 0;
            while (at < line.length() && (line.charAt(at) == '>'
                    || !isFlowed && line.charAt(at) == ' ' && at + 1 < line.length() && line.charAt(at + 1) == '>')) {
                quote += line.charAt(at++) == '>' ? 1 : 0;
            }
            String text = line.substring(at);
            if ((quote > 0 || isFlowed) && text.startsWith(" ")) {
                text = text.substring(1);
            }
            if (goesOn && quote == openQuote) {
                open.append(text);
            } else {
                if (quote != openQuote) {
                    close(blocks, open, openQuote);
                    openQuote = quote;
                    hasLine = false;
                }
                if (hasLine) {
                    open.append('\n');
                }
                open.append(text);
                hasLine |= !text.isBlank() || !blocks.isEmpty();
            }
            // A line that ends with a space goes on (RFC 3676), but not the one before a signature.
            goesOn = isFlowed && text.endsWith(" ") && !text.equals("-- ");
            if (goesOn && deletesSpace) {
                open.setLength(open.length() - 1);
            }
        }
        close(blocks, open, openQuote);
        return blocks;
    }

    private static void close(List<Block> blocks, StringBuilder open, int quote) {
        if (!open.toString().isBlank()) {
            blocks.add(Block.text(Math.min(quote, 20), Links.inText(open.toString())));
        }
        open.setLength(0);
    }
}
