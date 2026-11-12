package net.slavus.spaas.node;

import java.time.Duration;
import java.util.Optional;

public interface NodeExecutor extends AutoCloseable {

    ExecResult exec(String command, Duration timeout);

    ExecResult exec(String command, byte[] stdin, Duration timeout);

    /**
     * Kao {@link #exec(String, Duration)}, ali izlaz (stdout) veći od {@code maxOutput} bajtova prekida naredbu i baca
     * {@link OutputTooLargeException}, pa neočekivano velik izlaz ne puni heap. Zadana provedba provjerava tek nakon
     * naredbe (testni izvršitelji); SSH izvršitelj prekida kanal čim granica prijeđe.
     */
    default ExecResult exec(String command, Duration timeout, long maxOutput) {
        ExecResult r = exec(command, timeout);
        if (r.stdout().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > maxOutput) {
            throw new OutputTooLargeException(maxOutput);
        }
        return r;
    }

    /** Atomičan zapis: privremena datoteka pa {@code mv}. {@code mode} je oktalni, npr. {@code 600}. */
    void write(String path, byte[] content, String mode);

    /** Prazno ako datoteka ne postoji; ostale greške bacaju iznimku. */
    Optional<byte[]> read(String path);

    @Override
    void close();
}
