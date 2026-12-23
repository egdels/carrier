package de.schliweb.carrier.desktop;

import static de.schliweb.carrier.desktop.Texts.text;

import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Shelf;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Locale;

/** How things are written for people. */
final class Show {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT);
    private static final DateTimeFormatter WEEKDAY = DateTimeFormatter.ofPattern("EEE", Locale.getDefault());
    private static final DateTimeFormatter FULL = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.FULL, FormatStyle.SHORT);

    private Show() {}

    static String shortly(long time, LocalDate today) {
        ZonedDateTime at = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault());
        LocalDate day = at.toLocalDate();
        if (day.equals(today)) {
            return TIME.format(at);
        }
        return day.isBefore(today) && day.isAfter(today.minusDays(7)) ? WEEKDAY.format(at) : DAY.format(at);
    }

    static String full(long time) {
        return FULL.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()));
    }

    static String size(long bytes) {
        return bytes < 1000 ? bytes + " B" : bytes < 1_000_000 ? "%.0f KB".formatted(bytes / 1e3) : "%.1f MB".formatted(bytes / 1e6);
    }

    static String folder(Shelf.Folder folder) {
        return folder.role().isEmpty() ? folder.shown() : text("folder." + folder.role());
    }

    static String state(Collector.State state) {
        return switch (state.doing()) {
            case CONNECTING -> text("state.connecting");
            case FETCHING -> state.total() == 0 ? text("state.looking")
                    : text("state.fetching", state.folder(), state.done(), state.total());
            case READING_ANEW -> text("state.anew", state.done(), state.total());
            case WAITING -> text("state.waiting");
            case OFFLINE -> text("state.offline", problem(state.reason()));
            case LOGIN_REFUSED -> text("state.refused");
            case NO_PASSWORD -> text("state.nopassword");
            case UNKNOWN_CERTIFICATE -> text("state.certificate");
            case FAILED -> text("state.failed", problem(state.reason()));
        };
    }

    /** What went wrong, without the words of Java where there are better ones. */
    static String problem(Exception e) {
        if (e == null) {
            return "";
        }
        if (e instanceof de.schliweb.carrier.core.Envelope.NoKey none) {
            return none.isOwn() ? text("write.nokey.own", String.join(", ", none.addresses()))
                    : text("write.nokey", String.join(", ", none.addresses()));
        }
        if (Collector.isLoginRefused(e)) {
            return text("state.refused");
        }
        if (e instanceof Collector.CannotDo) {
            return text("problem.cannot");
        }
        if (e instanceof Collector.HasSpecial) {
            return text("problem.hasspecial");
        }
        if (e instanceof Collector.HasFolders) {
            return text("problem.hasfolders");
        }
        if (e instanceof Collector.NotEmpty) {
            return text("problem.notempty");
        }
        if (e instanceof Collector.BadName) {
            return text("problem.badname");
        }
        if (e instanceof Collector.NotToBeHad) {
            return text("problem.gone");
        }
        for (Throwable one = e; one != null; one = one.getCause()) {
            if (one instanceof java.net.UnknownHostException) {
                return text("problem.host");
            }
            if (one instanceof java.net.SocketTimeoutException) {
                return text("problem.time");
            }
            if (one instanceof java.net.ConnectException || one instanceof java.net.NoRouteToHostException) {
                return text("problem.connect");
            }
            if (one instanceof java.io.EOFException || one instanceof java.net.SocketException) {
                return text("problem.end");
            }
            if (one instanceof javax.net.ssl.SSLException) {
                return text("problem.tls");
            }
        }
        if (e instanceof Secrets.Unreachable) {
            return text("problem.keyring");
        }
        String said = e.getMessage();
        // Only what the core or a server said in its own words; the words of Java help nobody.
        return said == null || said.isBlank() || !(e instanceof IOException)
                ? text("problem.inner", e.getClass().getSimpleName())
                : de.schliweb.carrier.core.Clean.line(said);
    }
}
