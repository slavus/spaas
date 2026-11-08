package net.slavus.spaas.deploy;

import java.util.regex.Pattern;

/** Gradi shell prefiks za {@code docker compose} nad jednim servisom i sigurno citira argumente. */
public final class ComposeCmd {

    private static final Pattern SAFE = Pattern.compile("^[A-Za-z0-9_./:=@%+-]+$");

    private ComposeCmd() {}

    /** {@code docker compose -f <base>/<svc>/compose.yml --project-name <svc>} */
    public static String of(String base, String svc) {
        return "docker compose -f " + quote(base + "/" + svc + "/compose.yml") + " --project-name " + quote(svc);
    }

    /** Argument ostaje neizmijenjen ako je siguran, inače se stavlja u jednostruke navodnike. */
    public static String quote(String s) {
        if (SAFE.matcher(s).matches()) {
            return s;
        }
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
