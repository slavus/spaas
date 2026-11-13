package net.slavus.spaas.change;

/** Radnja bi ponovno pokrenula kontroler dok radi posao ili operacija na nodeu: 409 {@value #CODE}. */
public class JobsRunningException extends RuntimeException {

    public static final String CODE = "JOBS_RUNNING";

    public JobsRunningException(String what) {
        super("U tijeku je " + what + "; promjena remotea ponovno pokreće kontroler, pa pričekaj da završi");
    }
}
