package net.slavus.spaas.change;

/** Servis ne postoji u repou (API: 404). */
public class ServiceNotFoundException extends RuntimeException {

    public ServiceNotFoundException(String service) {
        super("Servis ne postoji u repou: " + service);
    }
}
