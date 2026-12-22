package de.schliweb.carrier.desktop;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.Test;

public class TextsTest {
    private static Properties read(String name) throws Exception {
        Properties all = new Properties();
        try (InputStream in = Texts.class.getResourceAsStream(name)) {
            all.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }
        return all;
    }

    @Test
    public void bothLanguagesSayTheSame() throws Exception {
        Properties english = read("texts.properties");
        Properties german = read("texts_de.properties");
        assertEquals(new TreeSet<>(english.keySet()), new TreeSet<>(german.keySet()));
        for (Object key : english.keySet()) {
            assertEquals(key.toString(), places(english, key), places(german, key));
        }
    }

    private static java.util.List<String> places(Properties all, Object key) {
        String text = all.getProperty(key.toString());
        assertFalse(key.toString(), text.isBlank() || text.contains("%n"));
        return Pattern.compile("%,?[sd]").matcher(text).results().map(r -> r.group().replace(",", "")).toList();
    }

    /** Every text the code asks for is there, and none is left over. */
    @Test
    public void noTextIsMissing() throws Exception {
        Set<String> all = new TreeSet<>();
        read("texts.properties").keySet().forEach(key -> all.add(key.toString()));
        java.nio.file.Path sources = java.nio.file.Path.of("src/main/java/de/schliweb/carrier/desktop");
        StringBuilder code = new StringBuilder();
        try (var files = java.nio.file.Files.list(sources)) {
            for (var file : files.toList()) {
                code.append(java.nio.file.Files.readString(file));
            }
        }
        all.removeIf(key -> key.startsWith("folder.") || code.indexOf('"' + key + '"') >= 0);
        assertEquals(Set.of(), all);
        Pattern.compile("\\btext\\(\"([a-z.]+)\"").matcher(code).results().map(r -> r.group(1))
                .filter(key -> !key.equals("folder.")).forEach(Texts::text);
    }
}
