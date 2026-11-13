package net.slavus.spaas.repo;

/**
 * Repo je u novijem formatu nego što ovaj kontroler podržava: kontroler radi samo za čitanje, izmjena nije zapisana
 * (409 {@value #CODE}).
 */
public class RepoFormatNewerException extends RuntimeException {

    public static final String CODE = "REPO_FORMAT_NEWER";

    private final int repoFormat;
    private final int supported;

    public RepoFormatNewerException(int repoFormat, int supported) {
        super(message(repoFormat, supported));
        this.repoFormat = repoFormat;
        this.supported = supported;
    }

    /** Tekst za odgovor, pažnju i log (hrvatski). */
    public static String message(int repoFormat, int supported) {
        return "Repo je u formatu " + repoFormat + ", a ovaj kontroler podržava najviše format " + supported
                + ": radi samo za čitanje, servisi rade dalje, a izmjene nisu moguće dok se spaas ne nadogradi"
                + " (docs/guide/upgrade.md)";
    }

    public int repoFormat() {
        return repoFormat;
    }

    public int supported() {
        return supported;
    }
}
