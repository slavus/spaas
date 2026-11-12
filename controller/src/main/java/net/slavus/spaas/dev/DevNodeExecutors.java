package net.slavus.spaas.dev;

import io.quarkus.arc.profile.IfBuildProfile;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import org.jboss.logging.Logger;

/**
 * Samo za {@code quarkus:dev}: umjesto SSH-a bilježi naredbe u log i vraća uspjeh. Datoteke se pamte u memoriji
 * po nodeu, pa {@code sha256sum} (drift) i {@code docker compose ps} (čekanje kontejnera) daju dosljedne odgovore.
 * Naredbe otkrivanja i preuzimanja odgovara {@link DevFakeNode}.
 */
@Alternative
@Priority(1)
@IfBuildProfile("dev")
@ApplicationScoped
public class DevNodeExecutors implements NodeExecutors {

    private static final Logger LOG = Logger.getLogger(DevNodeExecutors.class);

    private final Map<String, Map<String, byte[]>> files = new ConcurrentHashMap<>();

    @Override
    public NodeExecutor forNode(String node) {
        return new DevExecutor(node, files.computeIfAbsent(node, n -> DevFakeNode.seed(new ConcurrentHashMap<>())),
                files.keySet());
    }

    @Override
    public NodeExecutor forConfig(net.slavus.spaas.repo.NodeConfig node) {
        return forNode(node.name());
    }

    private record DevExecutor(String node, Map<String, byte[]> files, java.util.Set<String> nodes)
            implements NodeExecutor {

        @Override
        public ExecResult exec(String command, Duration timeout) {
            return exec(command, new byte[0], timeout);
        }

        @Override
        public ExecResult exec(String command, byte[] stdin, Duration timeout) {
            LOG.infof("[dev %s] $ %s", node, command);
            List<String> args = split(command);
            if (!args.isEmpty() && args.get(0).equals("sha256sum")) {
                return new ExecResult(0, sums(args.subList(1, args.size())), "");
            }
            if (command.startsWith("docker compose ") && command.endsWith(" ps --format json")) {
                return new ExecResult(0, ps(args), "");
            }
            return DevProvisionFakes.respond(node, command, files, nodes)
                    .or(() -> DevFakeNode.respond(command, files))
                    .orElseGet(() -> new ExecResult(0, "", ""));
        }

        @Override
        public void write(String path, byte[] content, String mode) {
            LOG.infof("[dev %s] zapis %s (%s, %d B)", node, path, mode, content.length);
            files.put(path, content.clone());
        }

        @Override
        public Optional<byte[]> read(String path) {
            return Optional.ofNullable(files.get(path)).map(byte[]::clone);
        }

        @Override
        public void close() {}

        /** Tok: jedan izmišljeni redak loga svake sekunde dok se tok ne zatvori. */
        @Override
        public LineStream stream(String command) {
            LOG.infof("[dev %s] $ (tok) %s", node, command);
            try {
                java.io.PipedWriter w = new java.io.PipedWriter();
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.PipedReader(w, 8192));
                Thread t = Thread.ofVirtual().name("dev-tok-" + node).start(() -> {
                    try {
                        for (int i = 1; !Thread.currentThread().isInterrupted(); i++) {
                            w.write("dev-web-1  | " + java.time.Instant.now() + " dev redak " + i
                                    + (i % 7 == 0 ? " WARN upozorenje" : "") + "\n");
                            w.flush();
                            Thread.sleep(1000);
                        }
                    } catch (java.io.IOException | InterruptedException e) {
                        // tok je zatvoren
                    }
                });
                return new LineStream() {
                    @Override
                    public java.io.BufferedReader reader() {
                        return r;
                    }

                    @Override
                    public void close() {
                        t.interrupt();
                        try {
                            w.close();
                        } catch (java.io.IOException e) {
                            // ništa
                        }
                    }
                };
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        private String sums(List<String> paths) {
            StringBuilder out = new StringBuilder();
            for (String p : paths) {
                byte[] content = files.get(p);
                if (content != null) {
                    out.append(sha256(content)).append("  ").append(p).append('\n');
                }
            }
            return out.toString();
        }

        /** Svi kontejneri iz zapisanog compose.yml su "running". */
        private String ps(List<String> args) {
            int f = args.indexOf("-f");
            byte[] compose = f >= 0 && f + 1 < args.size() ? files.get(args.get(f + 1)) : null;
            if (compose == null) {
                return "";
            }
            StringBuilder out = new StringBuilder();
            for (String c : ComposeFile.parse(compose).containers()) {
                out.append("{\"Service\":\"").append(c).append("\",\"State\":\"running\"}\n");
            }
            return out.toString();
        }
    }

    /** Dijeli naredbu na argumente; podržava jednostruke navodnike kakve daje ComposeCmd.quote. */
    static List<String> split(String command) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        boolean any = false;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (ch == '\'') {
                quoted = !quoted;
                any = true;
            } else if (ch == '\\' && !quoted && i + 1 < command.length()) {
                cur.append(command.charAt(++i));
                any = true;
            } else if (Character.isWhitespace(ch) && !quoted) {
                if (any) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    any = false;
                }
            } else {
                cur.append(ch);
                any = true;
            }
        }
        if (any) {
            out.add(cur.toString());
        }
        return out;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
