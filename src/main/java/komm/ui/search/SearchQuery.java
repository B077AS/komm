package komm.ui.search;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One channel search: free text plus filter chips. Immutable; the palette builds a new one per
 * search. {@link #toParams()} maps it onto komm-server's search endpoint.
 */
public record SearchQuery(String text, List<Filter> filters, boolean oldestFirst) {

    /** A filter chip's kind; {@link #prefix} is what the user types to start one. */
    public enum Kind {
        FROM("from:"), MENTIONS("mentions:"), HAS("has:"), BEFORE("before:"), AFTER("after:");

        public final String prefix;

        Kind(String prefix) {
            this.prefix = prefix;
        }

        /** The kind whose prefix {@code token} starts with (case-insensitive), or null. */
        public static Kind ofToken(String token) {
            String t = token.toLowerCase(Locale.ROOT);
            for (Kind k : values()) if (t.startsWith(k.prefix)) return k;
            return null;
        }
    }

    /** What {@code has:} can ask for: an attachment kind, a link, or a message type. */
    public enum Has {
        IMAGE("image", "pictures and image links"),
        FILE("file", "any attachment"),
        VIDEO("video", "video files"),
        AUDIO("audio", "audio files"),
        LINK("link", "a URL in the text"),
        CODE("code", "code snippets"),
        POLL("poll", "polls"),
        GIF("gif", "GIFs");

        public final String word;
        public final String hint;

        Has(String word, String hint) {
            this.word = word;
            this.hint = hint;
        }
    }

    /**
     * @param value a user id ({@code FROM}/{@code MENTIONS}), a {@link Has} name, or an ISO date
     * @param label what the chip shows after its prefix (a name, a word, a dd/MM/yyyy date)
     */
    public record Filter(Kind kind, String value, String label) {
        public String chipText() {
            return kind.prefix + " " + label;
        }
    }

    public static final DateTimeFormatter DATE_LABEL = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    /** "quoted phrase" or a bare word, the same split komm-server makes. */
    private static final Pattern TERM = Pattern.compile("\"([^\"]*)\"|(\\S+)");

    public SearchQuery {
        text = text == null ? "" : text.strip();
        filters = List.copyOf(filters);
    }

    public static SearchQuery empty() {
        return new SearchQuery("", List.of(), false);
    }

    public boolean isEmpty() {
        return text.isEmpty() && filters.isEmpty();
    }

    public SearchQuery withOldestFirst(boolean oldest) {
        return new SearchQuery(text, filters, oldest);
    }

    public SearchQuery without(Filter f) {
        List<Filter> rest = new ArrayList<>(filters);
        rest.remove(f);
        return new SearchQuery(text, rest, oldestFirst);
    }

    /** The words and phrases the server matched, for highlighting. */
    public List<String> terms() {
        List<String> out = new ArrayList<>();
        Matcher m = TERM.matcher(text);
        while (m.find()) {
            String t = m.group(1) != null ? m.group(1).strip() : m.group(2).replace("\"", "");
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /**
     * The endpoint's query parameters (each may repeat). Dates mean whole days in the user's
     * calendar: {@code before: D} = sent before D started, {@code after: D} = sent after D ended.
     */
    public Map<String, List<String>> toParams() {
        Map<String, List<String>> p = new LinkedHashMap<>();
        if (!text.isEmpty()) add(p, "q", text);
        for (Filter f : filters) {
            switch (f.kind()) {
                case FROM -> add(p, "from", f.value());
                case MENTIONS -> add(p, "mentions", f.value());
                case HAS -> {
                    Has h = Has.valueOf(f.value());
                    switch (h) {
                        case CODE -> add(p, "type", "code");
                        case POLL -> add(p, "type", "poll");
                        case GIF -> add(p, "type", "gif");
                        default -> add(p, "has", h.word);
                    }
                }
                case BEFORE -> add(p, "before", LocalDate.parse(f.value()).toString());
                case AFTER -> add(p, "after", LocalDate.parse(f.value()).plusDays(1).toString());
            }
        }
        if (oldestFirst) add(p, "sort", "oldest");
        return p;
    }

    private static void add(Map<String, List<String>> p, String key, String value) {
        p.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
    }

    public static Filter user(Kind kind, UUID id, String name) {
        return new Filter(kind, id.toString(), name);
    }

    public static Filter has(Has h) {
        return new Filter(Kind.HAS, h.name(), h.word);
    }

    public static Filter date(Kind kind, LocalDate day) {
        return new Filter(kind, day.toString(), DATE_LABEL.format(day));
    }
}
