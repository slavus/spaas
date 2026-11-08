package net.slavus.spaas.change;

import java.util.List;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.secrets.EnvFile;

/** Promjena krši pravila; ništa nije zapisano ni commitano. */
public class ValidationException extends RuntimeException {

    private final List<Violation> violations;

    public ValidationException(List<Violation> violations) {
        super("Promjena krši pravila: "
                + String.join("; ", violations.stream().map(Violation::message).toList()));
        this.violations = List.copyOf(violations);
    }

    /** Neispravan .env unos (ključ ili vrijednost) kao kršenje ENV_INVALID s porukom koja imenuje ključ. */
    public static ValidationException envInvalid(EnvFile.InvalidEntryException e) {
        return new ValidationException(List.of(new Violation("ENV_INVALID", null, e.getMessage())));
    }

    public List<Violation> violations() {
        return violations;
    }
}
