package net.slavus.spaas.change;

/** Servis je zauzet dugotrajnim poslom (npr. vraćanjem backupa); promjena se odbija dok posao ne završi (409). */
public class ServiceBusyException extends RuntimeException {

    private final String service;

    public ServiceBusyException(String service, String reason) {
        super("Servis " + service + " je zauzet (" + reason + "); pokušaj kad posao završi");
        this.service = service;
    }

    public String service() {
        return service;
    }
}
