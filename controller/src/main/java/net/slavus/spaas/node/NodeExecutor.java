package net.slavus.spaas.node;

import java.time.Duration;
import java.util.Optional;

public interface NodeExecutor extends AutoCloseable {

    ExecResult exec(String command, Duration timeout);

    ExecResult exec(String command, byte[] stdin, Duration timeout);

    /** Atomičan zapis: privremena datoteka pa {@code mv}. {@code mode} je oktalni, npr. {@code 600}. */
    void write(String path, byte[] content, String mode);

    /** Prazno ako datoteka ne postoji; ostale greške bacaju iznimku. */
    Optional<byte[]> read(String path);

    @Override
    void close();
}
