package net.slavus.spaas.i18n;

import java.util.List;

/**
 * Jezici sučelja, istim redom kao {@code LANGUAGES} u GUI-ju ({@code lib/i18n/languages.ts}). Poruke poslužitelja
 * ostaju hrvatske; ovo vrijedi za izbor jezika korisnika i zadani jezik klastera.
 */
public final class Languages {

    public static final String DEFAULT = "hr";

    public static final List<String> SUPPORTED = List.of("hr", "en", "zh", "hi", "es", "fr", "ar", "pt", "ru", "de",
            "ja", "it");

    private Languages() {}

    /** Točno jedan od {@link #SUPPORTED} (mala slova, bez regije). */
    public static boolean isSupported(String lang) {
        return lang != null && SUPPORTED.contains(lang);
    }
}
