package net.slavus.spaas.repo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;
import org.apache.sshd.client.config.hosts.KnownHostEntry;
import org.apache.sshd.client.config.hosts.KnownHostHashValue;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;

/**
 * {@code known_hosts} (OpenSSH format) za git poslužitelj. Ključ se upisuje samo eksplicitno ({@link #add}, pri
 * {@code init}); {@link #database} prihvaća isključivo upisani ključ i nikad ništa ne dopisuje.
 */
public final class KnownHosts {

    private KnownHosts() {}

    /** Dodaje redak {@code host key} (ili {@code [host]:port key} za port različit od 22). */
    public static void add(Path file, String host, int port, PublicKey key) {
        synchronized (LOCK) {
            append(file, host, port, key);
        }
    }

    /** Svi pisci {@code known_hosts} u ovom procesu ({@link #add}, {@link #replace}). */
    private static final Object LOCK = new Object();

    private static void append(Path file, String host, int port, PublicKey key) {
        String line = KnownHostHashValue.createHostPattern(host, port) + " " + PublicKeyEntry.toString(key) + "\n";
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(file, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("Upis u " + file + " nije uspio", e);
        }
    }

    /**
     * Kao {@link #add}, ali prije toga briše retke koji vrijede za taj host:port (stari ključ istog poslužitelja više
     * ne smije prolaziti). Ostali retci ostaju redom.
     */
    public static void replace(Path file, String host, int port, PublicKey key) {
        synchronized (LOCK) {
            try {
                if (Files.exists(file)) {
                    StringBuilder kept = new StringBuilder();
                    for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                        String rewritten = withoutHost(line, host, port);
                        if (rewritten != null) kept.append(rewritten).append('\n');
                    }
                    Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                    Files.writeString(tmp, kept, StandardCharsets.UTF_8);
                    Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Upis u " + file + " nije uspio", e);
            }
            append(file, host, port, key);
        }
    }

    /**
     * Redak bez uzoraka hosta koji vrijede za host:port ({@code a,b ključ} → {@code b ključ}); null kad ne ostane
     * nijedan uzorak. Komentari, prazni retci i retci s oznakom ({@code @revoked}…) ostaju kakvi jesu.
     */
    static String withoutHost(String line, String host, int port) {
        String l = line.strip();
        if (l.isEmpty() || l.startsWith("#") || l.startsWith("@")) return line;
        int sp = indexOfWhitespace(l);
        if (sp < 0) return line;
        String rest = l.substring(sp);
        List<String> keep = new ArrayList<>();
        boolean changed = false;
        for (String pattern : l.substring(0, sp).split(",")) {
            KnownHostEntry e = KnownHostEntry.parseKnownHostEntry(pattern + rest);
            if (e != null && e.isHostMatch(host, port)) changed = true;
            else keep.add(pattern);
        }
        if (!changed) return line;
        return keep.isEmpty() ? null : String.join(",", keep) + rest;
    }

    private static int indexOfWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) if (Character.isWhitespace(s.charAt(i))) return i;
        return -1;
    }

    public static boolean contains(Path file, String host, int port) {
        return !lookup(file, host, port).isEmpty();
    }

    /** Ključevi zapisani za host:port; prazno ako datoteka ne postoji. */
    public static List<PublicKey> lookup(Path file, String host, int port) {
        if (!Files.exists(file)) return List.of();
        try {
            List<PublicKey> keys = new ArrayList<>();
            for (KnownHostEntry e : KnownHostEntry.readKnownHostEntries(file)) {
                // oznake (@revoked, @cert-authority) ne podržavamo: takav redak nikad ne odobrava ključ
                if (e.getMarker() != null || !e.isHostMatch(host, port)) continue;
                keys.add(e.getKeyEntry().resolvePublicKey(null, PublicKeyEntryResolver.FAILING));
            }
            return keys;
        } catch (IOException e) {
            throw new UncheckedIOException("Čitanje " + file + " nije uspjelo", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Neispravan ključ u " + file, e);
        }
    }

    /** Strogi {@link ServerKeyDatabase} za JGit: nepoznat ili promijenjen ključ se odbija, bez pitanja. */
    public static ServerKeyDatabase database(Path file) {
        return new ServerKeyDatabase() {
            @Override
            public List<PublicKey> lookup(String connectAddress, InetSocketAddress remoteAddress, Configuration config) {
                return KnownHosts.lookup(file, remoteAddress.getHostString(), remoteAddress.getPort());
            }

            @Override
            public boolean accept(String connectAddress, InetSocketAddress remoteAddress, PublicKey serverKey,
                    Configuration config, CredentialsProvider provider) {
                return lookup(connectAddress, remoteAddress, config).stream()
                        .anyMatch(k -> KeyUtils.compareKeys(k, serverKey));
            }
        };
    }
}
