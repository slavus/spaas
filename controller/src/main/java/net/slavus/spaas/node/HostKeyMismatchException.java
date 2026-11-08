package net.slavus.spaas.node;

public class HostKeyMismatchException extends RuntimeException {

    private final String expected;
    private final String actual;

    public HostKeyMismatchException(String expected, String actual) {
        super("Otisak host ključa ne odgovara: očekivano " + expected + ", dobiveno " + actual);
        this.expected = expected;
        this.actual = actual;
    }

    public String expected() {
        return expected;
    }

    public String actual() {
        return actual;
    }
}
