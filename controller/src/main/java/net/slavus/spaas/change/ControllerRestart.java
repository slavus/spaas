package net.slavus.spaas.change;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Kontroler se uskoro ponovno pokreće (npr. nadogradnja samog spaasa od ponovne provjere poslova do restarta): izmjene
 * dobivaju 409 {@code RESTART_PENDING} ({@code api.RestartPendingFilter}), a {@code JobService} ne pokreće nove poslove
 * (i zakazani padaju), da restart ne prekine posao napola i da ništa ne nestane povratkom baze. Stanje vrijedi dok ga
 * vlasnik ne skine ({@link #clear}) ili dok {@code stillValid} ne vrati false (npr. pomoćni kontejner je odustao bez
 * restarta), pa ne može ostati zauvijek.
 */
@ApplicationScoped
public class ControllerRestart {

    private record Pending(String reason, BooleanSupplier stillValid) {}

    private final AtomicReference<Pending> pending = new AtomicReference<>();

    public void pending(String reason, BooleanSupplier stillValid) {
        pending.set(new Pending(reason, stillValid));
    }

    public void clear() {
        pending.set(null);
    }

    /** Razlog dok restart čeka; prazno kad ne čeka (nevaljano stanje se usput skida). */
    public Optional<String> reason() {
        Pending p = pending.get();
        if (p == null) return Optional.empty();
        boolean valid;
        try {
            valid = p.stillValid().getAsBoolean();
        } catch (RuntimeException e) {
            valid = true; // u sumnji ostaje zamrznuto
        }
        if (!valid) {
            pending.compareAndSet(p, null);
            return Optional.empty();
        }
        return Optional.of(p.reason());
    }
}
