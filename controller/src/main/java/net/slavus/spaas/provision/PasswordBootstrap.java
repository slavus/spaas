package net.slavus.spaas.provision;

import jakarta.enterprise.context.ApplicationScoped;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.function.BiFunction;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.NodeConfig;

/**
 * Prvi pristup novom nodeu jednokratnom lozinkom za {@code root} (spec 13, čarobnjak): jedna SSH sesija lozinkom, uz
 * strogu provjeru host ključa prema otisku koji je korisnik potvrdio, u kojoj se najprije samo čita (korisnik,
 * distribucija, hardver), a zatim se ključ {@code spaas-control} upisuje u spaas blok
 * ({@code # >>> spaas} … {@code # <<< spaas}) u {@code /root/.ssh/authorized_keys}, u istom obliku kakav piše korak
 * KEYS skripte pripreme (pa je taj korak poslije bez promjene). Tuđe linije se ne diraju. Dalje se na node spaja samo
 * ključem.
 *
 * <p>Lozinka se nikad ne sprema ni logira; niz {@code password} se briše čim prijava završi, i kad ne uspije.
 */
@ApplicationScoped
public class PasswordBootstrap {

    static final String AUTHORIZED_KEYS = "/root/.ssh/authorized_keys";
    /** Izlaz skripte upisa kad spaas blok u authorized_keys nije ispravan (datoteka ostaje netaknuta). */
    static final int MALFORMED_BLOCK_EXIT = 3;
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    private final BiFunction<NodeConfig, char[], NodeExecutor> connector;

    public PasswordBootstrap() {
        this(SshNodeExecutor::withPassword);
    }

    /** {@code connector} otvara sesiju lozinkom (testovi ga zamjenjuju). */
    public PasswordBootstrap(BiFunction<NodeConfig, char[], NodeExecutor> connector) {
        this.connector = connector;
    }

    /**
     * Upis ključa {@code publicKey} lozinkom. Prije upisa provjerava da je prijavljeni korisnik root i da je
     * distribucija podržana i da na nodeu ne rade servisi ({@link HostInUseCheck}); inače baca iznimku bez ikakve
     * promjene na nodeu.
     *
     * @param node adresa, SSH port, potvrđeni otisak host ključa i osnovna putanja (za veličinu diska u probu);
     *     korisnik je uvijek root
     * @return probe noda napravljen prije upisa
     * @throws net.slavus.spaas.node.HostKeyMismatchException ako host ključ ne odgovara otisku
     * @throws Distro.UnsupportedDistroException za nepodržanu distribuciju
     */
    public DistroProbe.Result installKey(NodeConfig node, char[] password, String publicKey) {
        try {
            if (!BootstrapRenderer.isAuthorizedKey(publicKey)) {
                throw new IllegalArgumentException("Neispravan javni ključ spaas-control");
            }
            if (password == null || password.length == 0) {
                throw new IllegalArgumentException("Nedostaje lozinka");
            }
            NodeConfig target = new NodeConfig(node.name(), node.address(), node.sshPort(), "root", node.hostKey(),
                    null, null, null, NodeConfig.Mode.SSH, node.basePath());
            NodeExecutor opened;
            try {
                opened = connector.apply(target, password);
            } finally {
                Arrays.fill(password, '\0');
            }
            try (NodeExecutor ex = opened) {
                ExecResult id = ex.exec("id -u", TIMEOUT);
                if (!id.ok() || !id.stdout().strip().equals("0")) {
                    throw new IllegalArgumentException("Prijavljeni korisnik nije root; u ovoj verziji priprema noda "
                            + "traži pristup kao root");
                }
                DistroProbe.Result probe = DistroProbe.probe(ex, node.basePath());
                probe.distro(); // nepodržana distribucija: iznimka prije ikakve promjene
                HostInUseCheck.require(ex, node.sshPort()); // server s postojećim servisima ide preuzimanjem
                ExecResult r = ex.exec("bash -s", appendScript(AUTHORIZED_KEYS, publicKey)
                        .getBytes(StandardCharsets.UTF_8), TIMEOUT);
                if (r.exitCode() == MALFORMED_BLOCK_EXIT) {
                    throw new IllegalStateException(AUTHORIZED_KEYS + " ima neispravan spaas blok (oznake '"
                            + BootstrapRenderer.KEYS_BEGIN + "' i '" + BootstrapRenderer.KEYS_END
                            + "'); popravi ga ručno, ključ nije upisan");
                }
                if (!r.ok()) {
                    throw new IllegalStateException("Upis ključa spaas-control nije uspio: " + r.stderr().strip());
                }
                return probe;
            }
        } finally {
            if (password != null) Arrays.fill(password, '\0');
        }
    }

    /**
     * Bash skripta (stdin za {@code bash -s}) koja ključ dodaje u spaas blok: bez bloka dodaje cijeli blok na kraj,
     * u postojeći blok dodaje redak ključa prije završne oznake, a ako ključ već postoji ne mijenja ništa.
     * Neispravan blok (višestruke ili obrnute oznake): izlaz {@value #MALFORMED_BLOCK_EXIT} bez promjene.
     */
    static String appendScript(String path, String publicKey) {
        String block = BootstrapRenderer.authorizedKeysBlock(List.of(publicKey));
        return String.join("\n",
                "set -eu",
                "umask 077",
                "f=" + BootstrapRenderer.sq(path),
                "key=\"$(printf '%s' '" + b64(publicKey) + "' | base64 -d)\"",
                "begin=" + BootstrapRenderer.sq(BootstrapRenderer.KEYS_BEGIN),
                "end=" + BootstrapRenderer.sq(BootstrapRenderer.KEYS_END),
                "d=\"$(dirname \"$f\")\"",
                "if [ ! -d \"$d\" ]; then mkdir -p \"$d\"; chmod 700 \"$d\"; fi",
                "if [ -f \"$f\" ] && grep -qxF -- \"$key\" \"$f\"; then exit 0; fi",
                "starts=0; ends=0",
                "if [ -f \"$f\" ]; then",
                "  starts=\"$(grep -cxF -- \"$begin\" \"$f\" || true)\"",
                "  ends=\"$(grep -cxF -- \"$end\" \"$f\" || true)\"",
                "fi",
                "if [ \"$starts\" = 0 ] && [ \"$ends\" = 0 ]; then",
                "  if [ -s \"$f\" ] && [ -n \"$(tail -c 1 \"$f\")\" ]; then echo >> \"$f\"; fi",
                "  printf '%s' '" + b64(block) + "' | base64 -d >> \"$f\"",
                "elif [ \"$starts\" = 1 ] && [ \"$ends\" = 1 ] && [ \"$(grep -nxF -- \"$begin\" \"$f\" | cut -d: -f1)\" "
                        + "-lt \"$(grep -nxF -- \"$end\" \"$f\" | cut -d: -f1)\" ]; then",
                "  t=\"$(mktemp \"$f.spaas-XXXXXX\")\"",
                "  awk -v k=\"$key\" -v e=\"$end\" '$0 == e { print k } { print }' \"$f\" > \"$t\"",
                "  cat \"$t\" > \"$f\"",
                "  rm -f \"$t\"",
                "else",
                "  echo \"neispravan spaas blok u $f\" >&2",
                "  exit " + MALFORMED_BLOCK_EXIT,
                "fi",
                "chmod 600 \"$f\"",
                "");
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }
}
