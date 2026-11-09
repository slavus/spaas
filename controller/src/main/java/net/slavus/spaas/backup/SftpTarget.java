package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SFTP cilj backupa (npr. Hetzner Storage Box): korisnik, host i port iz resticove adrese
 * {@code sftp:korisnik@host:/put} ili {@code sftp://korisnik@host[:port]/put}. Bez porta u adresi port je
 * {@value #STORAGE_BOX_PORT} za {@code *}{@value #STORAGE_BOX_SUFFIX}, inače 22. Port se zadaje samo u obliku
 * {@code sftp://} ({@code sftp:u@host:23:/put} se odbija s uputom). Host je ime ili IPv4 adresa; IPv6 literal
 * ({@code [::1]}) nije podržan (v1).
 *
 * <p>Restic se spaja kroz {@link #sshCommand()}: ključ noda {@value #KEY} (generira se na nodeu i ne napušta ga),
 * {@value #KNOWN_HOSTS} samo s potvrđenim host ključem cilja i stroga provjera host ključa. Korisnik i host prolaze
 * strogu provjeru (bez razmaka, navodnika, {@code $}, {@code ;} i vodećeg {@code -}), pa naredbu ne mogu proširiti
 * ni ssh opcijama ni ljuskom; cijela vrijednost opcije ide u naredbu citirana ({@link #resticOption}). Isti graditelj
 * koriste svi pozivi restica: skripta backupa, vraćanje, stanje i održavanje.
 */
public record SftpTarget(String user, String host, int port) {

    public static final String SSH_DIR = "/etc/spaas/ssh";
    public static final String KEY = SSH_DIR + "/backup_ed25519";
    public static final String KNOWN_HOSTS = SSH_DIR + "/known_hosts";
    static final String STORAGE_BOX_SUFFIX = ".your-storagebox.de";
    static final int STORAGE_BOX_PORT = 23;

    private static final Pattern USER = Pattern.compile("^[A-Za-z0-9_][A-Za-z0-9._-]{0,63}$");
    private static final Pattern HOST = Pattern.compile(
            "^(?=.{1,253}$)[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$");
    /** {@code sftp:korisnik@host:put} (put nije prazan). */
    private static final Pattern SCP_FORM = Pattern.compile("^sftp:(?!//)([^@]*)@([^:/]*):(.+)$");
    /** {@code sftp://korisnik@host[:port]/put}. */
    private static final Pattern URL_FORM = Pattern.compile("^sftp://([^@/]*)@([^:/]*)(?::([0-9]{1,5}))?(/.+)$");
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");
    /** Put u scp obliku koji počinje portom ({@code 23:/put}). */
    private static final Pattern SCP_PORT = Pattern.compile("^[0-9]{1,5}:");

    public SftpTarget {
        if (user == null || !USER.matcher(user).matches()) {
            throw new IllegalArgumentException("SFTP adresa mora imati ispravnog korisnika (slova, brojke, . _ -),"
                    + " npr. sftp:u123456@u123456.your-storagebox.de:/spaas");
        }
        if (host == null || !HOST.matcher(host).matches()) {
            throw new IllegalArgumentException("Neispravan host u SFTP adresi: " + host);
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Port u SFTP adresi mora biti između 1 i 65535: " + port);
        }
    }

    public static boolean isSftp(String url) {
        return url != null && url.startsWith("sftp:");
    }

    /**
     * Korisnik, host i port iz adrese cilja ili repozitorija servisa (isti host i port).
     *
     * @throws IllegalArgumentException adresa nije ispravna SFTP adresa
     */
    public static SftpTarget parse(String url) {
        if (!isSftp(url) || CONTROL.matcher(url).find()) {
            throw new IllegalArgumentException("Neispravna SFTP adresa: očekuje se sftp:korisnik@host:/put ili"
                    + " sftp://korisnik@host[:port]/put");
        }
        Matcher m = URL_FORM.matcher(url);
        if (m.matches()) {
            int port = m.group(3) == null ? defaultPort(m.group(2)) : Integer.parseInt(m.group(3));
            return new SftpTarget(m.group(1), m.group(2), port);
        }
        m = SCP_FORM.matcher(url);
        if (m.matches() && SCP_PORT.matcher(m.group(3)).find()) {
            // sftp:u@host:23:/put bi restic shvatio kao put "23:/put" na portu 22
            throw new IllegalArgumentException("Port se ne može zadati u obliku sftp:korisnik@host:put; piše se"
                    + " sftp://" + m.group(1) + "@" + m.group(2) + ":<port>/put (npr. sftp://u123456@"
                    + "u123456.your-storagebox.de:23/spaas)");
        }
        if (m.matches()) {
            return new SftpTarget(m.group(1), m.group(2), defaultPort(m.group(2)));
        }
        throw new IllegalArgumentException("Neispravna SFTP adresa (nedostaje korisnik, host ili put): očekuje se"
                + " sftp:korisnik@host:/put ili sftp://korisnik@host[:port]/put");
    }

    private static int defaultPort(String host) {
        return host.toLowerCase(Locale.ROOT).endsWith(STORAGE_BOX_SUFFIX) ? STORAGE_BOX_PORT : 22;
    }

    /** {@code ssh} za restic {@code sftp.command}: ključ noda, pinani known_hosts, bez pitanja i auto-prihvaćanja. */
    public String sshCommand() {
        return "ssh -i " + KEY + " -o IdentitiesOnly=yes -o BatchMode=yes -o UserKnownHostsFile=" + KNOWN_HOSTS
                + " -o StrictHostKeyChecking=yes -p " + port + " " + user + "@" + host + " -s sftp";
    }

    /** Redak za {@value #KNOWN_HOSTS} ({@code [host]:port} kad port nije 22). */
    public String knownHostsLine(String hostKey) {
        return (port == 22 ? host : "[" + host + "]:" + port) + " " + hostKey + "\n";
    }

    /**
     * Globalna opcija restica (s razmakom ispred) za adresu cilja ili repozitorija: {@code -o 'sftp.command=...'}
     * za SFTP, inače prazno. Ide odmah iza {@code restic}.
     */
    public static String resticOption(String url) {
        return isSftp(url) ? " -o " + quote("sftp.command=" + parse(url).sshCommand()) : "";
    }
}
