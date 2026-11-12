package net.slavus.spaas.change;

/**
 * Stavka pažnje servisa za GUI ({@code ServiceSummary.attention}). {@code kind} određuje radnju u GUI-ju, npr.
 * {@code upgrade-interrupted}/{@code upgrade-failed} („Pregledano“ na kartici Nadogradnja),
 * {@code pg-major-unresolved} (potvrda da su podaci na mjestu), {@code kept-dir}, {@code move-interrupted}/
 * {@code move-failed} („Pregledano“ u Postavkama) i vrste backupa ({@code backup-failed}, {@code backup-late}, …).
 * {@code severity}: info | warn | error. {@code message} je tekst na hrvatskom.
 */
public record Attention(String kind, String severity, String message,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String ref) {

    /**
     * Stavka bez {@code ref}: jedina te vrste na servisu. {@code ref} razlikuje više stavki iste vrste (npr. putanja
     * starog direktorija, vrsta održavanja restica) za stabilan ključ u popisu pažnje i obavijestima.
     */
    public Attention(String kind, String severity, String message) {
        this(kind, severity, message, null);
    }
}
