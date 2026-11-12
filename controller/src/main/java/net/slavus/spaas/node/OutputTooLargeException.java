package net.slavus.spaas.node;

/** Izlaz naredbe premašio je granicu ({@link NodeExecutor#exec(String, java.time.Duration, long)}). */
public class OutputTooLargeException extends IllegalStateException {

    private final long limit;

    public OutputTooLargeException(long limit) {
        super("Izlaz naredbe je veći od " + limit + " bajtova; naredba je prekinuta");
        this.limit = limit;
    }

    public long limit() {
        return limit;
    }
}
