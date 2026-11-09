package net.slavus.spaas.node;

/**
 * Na nodeu radi druga operacija ({@link NodeOps}); API je vraća kao 409 {@code {code: NODE_BUSY, error, node, holder}}.
 * Nasljeđuje {@link IllegalArgumentException} da postojeći pozivatelji (koraci poslova) i dalje hvataju zauzeće.
 */
public class NodeBusyException extends IllegalArgumentException {

    private final String node;
    private final String holder;

    public NodeBusyException(String node, String holder) {
        super("Na nodeu " + node + " već radi: " + holder + "; pokušaj kad završi");
        this.node = node;
        this.holder = holder;
    }

    public String node() {
        return node;
    }

    /** Opis operacije koja drži node (npr. "restart noda"). */
    public String holder() {
        return holder;
    }
}
