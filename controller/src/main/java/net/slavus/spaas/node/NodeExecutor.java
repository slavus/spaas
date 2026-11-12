package net.slavus.spaas.node;

import java.io.BufferedReader;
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

    /**
     * Dugotrajna naredba čiji se izlaz (stdout i stderr zajedno) čita redak po redak dok radi, npr.
     * {@code docker compose logs -f}. Izlaz se ne sprema: dok čitatelj ne čita, udaljena strana čeka (SSH prozor).
     * {@link LineStream#close()} gasi udaljeni proces (i kad je naredba utihnula) i zatvara kanal; izvršitelja
     * zatvara pozivatelj.
     *
     * @throws UnsupportedOperationException izvršitelj ne podržava tok
     */
    default LineStream stream(String command) {
        throw new UnsupportedOperationException("Tok naredbe nije podržan");
    }

    /** Izlaz naredbe iz {@link #stream}. */
    interface LineStream extends AutoCloseable {
        BufferedReader reader();

        /**
         * Poziva se nakon EOF-a: true kad je naredba završila sama (izlazni kod ili signal), false kad je veza s
         * nodeom pukla.
         */
        default boolean exitedNormally() {
            return true;
        }

        /** Gasi udaljeni proces i zatvara kanal; čitanje nakon toga završava (EOF ili {@link java.io.IOException}). */
        @Override
        void close();
    }

    /** Atomičan zapis: privremena datoteka pa {@code mv}. {@code mode} je oktalni, npr. {@code 600}. */
    void write(String path, byte[] content, String mode);

    /** Prazno ako datoteka ne postoji; ostale greške bacaju iznimku. */
    Optional<byte[]> read(String path);

    @Override
    void close();
}
