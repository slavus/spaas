package net.slavus.spaas.change;

/** Kontroler se ponovno pokreće s novim git remoteom; izmjena nije zapisana: 409 {@value #CODE}. */
public class RestartPendingException extends RuntimeException {

    public static final String CODE = "RESTART_PENDING";

    public RestartPendingException(String reason) {
        super(reason + "; izmjene su moguće nakon restarta");
    }
}
