package net.slavus.spaas.upgrade;

import java.time.Duration;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;

/** Zajedničko poslovima nadogradnje i povratka: kratka poruka naredbe, poruka iznimke, čekanje, neuspjeh koraka. */
final class StepSupport {

    private StepSupport() {}

    /** Zadnji redak izlaza naredbe (stderr, inače stdout), najviše 300 znakova. */
    static String tail(ExecResult r) {
        String out = r.stderr().isBlank() ? r.stdout().strip() : r.stderr().strip();
        if (out.isEmpty()) return "izlaz " + r.exitCode();
        String[] lines = out.split("\n");
        String last = lines[lines.length - 1].strip();
        return last.length() <= 300 ? last : last.substring(0, 300) + "…";
    }

    static String message(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    static void sleep(Duration d) {
        if (d.isZero()) return;
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Korak ne uspijeva s porukom (baca). */
    static void fail(JobStep s, String msg) {
        throw failed(s, msg);
    }

    /** Naredba koja mora uspjeti, inače korak ne uspijeva s „{@code what} nije uspio: …“. */
    static void exec(net.slavus.spaas.node.NodeExecutor ex, JobStep s, String command, Duration timeout, String what) {
        ExecResult r = ex.exec(command, timeout);
        if (!r.ok()) fail(s, what + " nije uspio: " + tail(r));
    }

    /** Poruka neuspjelog premještanja ({@link DataDirShell#putAside}, {@link DataDirShell#bringIn}). */
    static String moveError(ExecResult mv) {
        String why = switch (mv.exitCode()) {
            case DataDirShell.INODE_MISMATCH_EXIT -> "Premještanje nije bilo preimenovanje ili direktorij nije onaj"
                    + " upisani (inode); ";
            case DataDirShell.NOT_MOVED_EXIT, DataDirShell.RENAME_FAILED_EXIT -> "Podaci nisu premješteni: ";
            default -> "Premještanje nije uspjelo: ";
        };
        return why + tail(mv);
    }

    /** Korak ne uspijeva s porukom; vraća iznimku za {@code throw}. */
    static UpgradeService.StepFailed failed(JobStep s, String msg) {
        s.fail(msg);
        return new UpgradeService.StepFailed(msg);
    }
}
