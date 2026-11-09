package net.slavus.spaas.backup;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Provjera sintakse generirane skripte s {@code bash -n} prije instalacije: hook iz {@code app.yml} s neispravnim
 * navodnicima inače ruši cijelu skriptu (parsiranje pukne prije trapa i {@code last.json}), a instalacija bi
 * prepisala skriptu koja radi.
 *
 * <p>bash se pokreće lokalno, u kontroleru (ima ga i native image {@code ubi9-quarkus-micro-image}); skripta mu ide
 * na standardni ulaz, ništa se ne izvodi. Na nodeu je bash 5.2 (alpine), u kontroleru 5.1: sintaksa koju
 * generira {@link BackupScript} je ista u obje.
 */
final class ScriptSyntax {

    private static final long TIMEOUT_SECONDS = 30;

    private ScriptSyntax() {}

    /** @throws IllegalArgumentException skripta nije ispravna ili se bash ne može pokrenuti */
    static void check(String script) {
        Process p;
        try {
            p = new ProcessBuilder("bash", "-n").redirectErrorStream(true).start();
        } catch (IOException e) {
            throw new IllegalArgumentException("bash -n se ne može pokrenuti u kontroleru: " + e.getMessage(), e);
        }
        try {
            // ispis se čita u zasebnoj niti, pa waitFor s rokom vrijedi i kad bash zapne
            CompletableFuture<String> out = CompletableFuture.supplyAsync(() -> {
                try {
                    return new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
                } catch (IOException e) {
                    return e.getMessage();
                }
            });
            try (OutputStream in = p.getOutputStream()) {
                in.write(script.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                // bash je izašao prije kraja ulaza; izlazni kod i ispis kažu zašto
            }
            if (!p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IllegalArgumentException("bash -n nije završio u " + TIMEOUT_SECONDS + " s");
            }
            if (p.exitValue() != 0) {
                throw new IllegalArgumentException("skripta ne prolazi bash -n (provjeri navodnike u hookovima): "
                        + out.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalArgumentException("bash -n: ispis nije dostupan", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            throw new IllegalArgumentException("bash -n prekinut", e);
        }
    }
}
