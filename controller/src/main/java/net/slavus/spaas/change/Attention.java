package net.slavus.spaas.change;

/**
 * Stavka pažnje servisa za GUI ({@code ServiceSummary.attention}). {@code kind} određuje radnju u GUI-ju, npr.
 * {@code upgrade-interrupted}/{@code upgrade-failed} („Pregledano“ na kartici Nadogradnja),
 * {@code pg-major-unresolved} (potvrda da su podaci na mjestu), {@code kept-dir}, {@code move-interrupted}/
 * {@code move-failed} („Pregledano“ u Postavkama) i vrste backupa ({@code backup-failed}, {@code backup-late}, …).
 * {@code severity}: info | warn | error. {@code message} je tekst na hrvatskom.
 */
public record Attention(String kind, String severity, String message) {}
