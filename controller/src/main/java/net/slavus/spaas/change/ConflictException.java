package net.slavus.spaas.change;

/** Remote se pomaknuo u odnosu na stanje koje je klijent učitao; ništa nije pregaženo. */
public class ConflictException extends RuntimeException {

    private final String currentHead;

    public ConflictException(String currentHead) {
        super("Repo je u međuvremenu promijenjen (trenutni commit: " + currentHead + "). Učitaj ponovno.");
        this.currentHead = currentHead;
    }

    public String currentHead() {
        return currentHead;
    }
}
