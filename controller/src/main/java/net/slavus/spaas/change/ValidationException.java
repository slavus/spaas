package net.slavus.spaas.change;

import java.util.List;
import net.slavus.spaas.compose.Violation;

/** Promjena krši pravila; ništa nije zapisano ni commitano. */
public class ValidationException extends RuntimeException {

    private final List<Violation> violations;

    public ValidationException(List<Violation> violations) {
        super("Promjena krši pravila: "
                + String.join("; ", violations.stream().map(Violation::message).toList()));
        this.violations = List.copyOf(violations);
    }

    public List<Violation> violations() {
        return violations;
    }
}
