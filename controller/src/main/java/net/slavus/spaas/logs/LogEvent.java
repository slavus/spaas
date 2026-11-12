package net.slavus.spaas.logs;

/**
 * Događaj toka logova (SSE, JSON):
 * <ul>
 *   <li>{@code line}: redak {@code text} kontejnera {@code c} (prazno kad redak nema prefiks) s vremenom {@code ts}
 *       (prazno kad ga nema);
 *   <li>{@code gap}: {@code dropped} redaka je preskočeno (više od granice u sekundi ili preglednik ne stiže čitati);
 *   <li>{@code ping}: održavanje veze;
 *   <li>{@code end}: kraj toka, {@code reason} je {@value #FORBIDDEN}, {@value #TIMEOUT}, {@value #EXITED},
 *       {@value #NODE_UNAVAILABLE} (i pukla veza) ili {@value #LIMIT} (rezervacija mjesta je istekla prije početka).
 * </ul>
 */
public record LogEvent(String type, String c, String ts, String text, long dropped, String reason) {

    public static final String FORBIDDEN = "forbidden";
    public static final String TIMEOUT = "timeout";
    public static final String EXITED = "exited";
    public static final String NODE_UNAVAILABLE = "node-unavailable";
    public static final String LIMIT = "limit";

    public static LogEvent line(String c, String ts, String text) {
        return new LogEvent("line", c, ts, text, 0, null);
    }

    public static LogEvent gap(long dropped) {
        return new LogEvent("gap", null, null, null, dropped, null);
    }

    public static LogEvent ping() {
        return new LogEvent("ping", null, null, null, 0, null);
    }

    public static LogEvent end(String reason) {
        return new LogEvent("end", null, null, null, 0, reason);
    }
}
