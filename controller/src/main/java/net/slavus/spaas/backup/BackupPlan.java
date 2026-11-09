package net.slavus.spaas.backup;

import java.util.List;
import java.util.Map;

/**
 * Plan backupa jednog servisa.
 *
 * <ul>
 *   <li>{@code steps}: koraci planiranog načina ({@code mode}), za GUI i skriptu;</li>
 *   <li>{@code snapshotTree}: putanje u snimci za planirani način (za GUI);</li>
 *   <li>{@code node}, {@code commit}, {@code keepLocal}: konstante na vrhu skripte;</li>
 *   <li>{@code stepsByMode}: koraci za svaki način, jer skripta poštuje {@code SPAAS_MODE} (sigurnosna snimka
 *       prije vraćanja);</li>
 *   <li>{@code postHooks}: post hookovi; u {@code steps} su na svom mjestu, a trap ih izvodi ako izvođenje
 *       nije stiglo do njih.</li>
 * </ul>
 */
public record BackupPlan(
        String service,
        String mode,
        List<BackupStep> steps,
        List<String> snapshotTree,
        String node,
        String commit,
        int keepLocal,
        Map<String, List<BackupStep>> stepsByMode,
        List<BackupStep> postHooks) {

    public BackupPlan {
        steps = List.copyOf(steps);
        snapshotTree = List.copyOf(snapshotTree);
        postHooks = List.copyOf(postHooks);
    }
}
