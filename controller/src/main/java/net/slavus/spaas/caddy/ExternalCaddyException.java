package net.slavus.spaas.caddy;

/**
 * Korak nad korisnikovim Caddyjem nije uspio. Ispis Caddyja može citirati korisnikovu konfiguraciju, pa i tajnu: ne
 * ulazi ni u poruku ni u uzrok, nego samo korak, datoteka (ispod {@code /etc/caddy}) i redak.
 */
public class ExternalCaddyException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Step {
        INSPECT("Kontejner s Caddyjem ne postoji ili se ne može pročitati"),
        ADAPT("Caddyfile se ne može pročitati"),
        VALIDATE("Konfiguracija Caddyja nije prošla provjeru"),
        RELOAD("Caddy nije učitao novu konfiguraciju"),
        ADMIN("Admin API Caddyja ne odgovara na 127.0.0.1:2019");

        private final String text;

        Step(String text) {
            this.text = text;
        }
    }

    private final Step step;
    private final String file;
    private final Integer line;
    private final String ambiguousDomain;

    public ExternalCaddyException(Step step, String file, Integer line, String ambiguousDomain) {
        super(step.text + (file == null ? "" : " (" + file + (line == null ? "" : ", redak " + line) + ")"));
        this.step = step;
        this.file = file;
        this.line = line;
        this.ambiguousDomain = ambiguousDomain;
    }

    public ExternalCaddyException(Step step) {
        this(step, null, null, null);
    }

    public Step step() {
        return step;
    }

    /** Datoteka relativno na {@code /etc/caddy}, ili null. */
    public String file() {
        return file;
    }

    public Integer line() {
        return line;
    }

    /** Domena koju imaju dva bloka (mala slova, bez sheme i porta), ili null. Nije u poruci. */
    public String ambiguousDomain() {
        return ambiguousDomain;
    }
}
