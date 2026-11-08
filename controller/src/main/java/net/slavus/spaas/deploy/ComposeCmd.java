package net.slavus.spaas.deploy;

import java.util.regex.Pattern;
import net.slavus.spaas.repo.ServiceSpec;

/** Gradi shell prefiks za {@code docker compose} nad jednim servisom i sigurno citira argumente. */
public final class ComposeCmd {

    private static final Pattern SAFE = Pattern.compile("^[A-Za-z0-9_./:=@%+-]+$");

    private ComposeCmd() {}

    /** {@code docker compose -f <base>/<svc>/compose.yml --project-name <svc>} */
    public static String of(String base, String svc) {
        return "docker compose -f " + quote(base + "/" + svc + "/compose.yml") + " --project-name " + quote(svc);
    }

    /**
     * Preuzeti servis s izvornim argumentima: {@code docker compose --project-directory <sourceDir>
     * -p <project> -f <sourceDir>/<f1> -f <sourceDir>/<f2> ...}, redom iz {@code composeFiles}.
     */
    public static String forAdopted(ServiceSpec.Adoption a) {
        StringBuilder sb = new StringBuilder("docker compose --project-directory ").append(quote(a.sourceDir()))
                .append(" -p ").append(quote(a.project()));
        for (String f : a.composeFiles()) {
            sb.append(" -f ").append(quote(a.sourceDir() + "/" + f));
        }
        return sb.toString();
    }

    /** Prefiks za servis: izvorni argumenti za nepreuzet servis, inače {@link #of}. */
    public static String forService(String base, ServiceSpec spec) {
        return isAdopted(spec) ? forAdopted(spec.adoption()) : of(base, spec.name());
    }

    /** Preuzet i još neusklađen servis: radi se u izvornom direktoriju s izvornim imenom projekta. */
    public static boolean isAdopted(ServiceSpec spec) {
        return spec.adoption() != null && spec.adoption().state() == ServiceSpec.Adoption.State.UNMANAGED;
    }

    /** Argument ostaje neizmijenjen ako je siguran, inače se stavlja u jednostruke navodnike. */
    public static String quote(String s) {
        if (SAFE.matcher(s).matches()) {
            return s;
        }
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
