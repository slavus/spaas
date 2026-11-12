package net.slavus.spaas.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Vertx;
import io.vertx.ext.mail.LoginOption;
import io.vertx.ext.mail.MailConfig;
import io.vertx.ext.mail.MailMessage;
import io.vertx.ext.mail.StartTLSOptions;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import net.slavus.spaas.attention.AttentionItem;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.metrics.MonitoringConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** E-pošta: postavke Vert.x MailClienta, lažni SMTP poslužitelj (socket u testu) i lažni {@code MailSender}. */
public class EmailChannelTest {

    static final String PASSWORD = "Sm7p-lozinka-xyz";
    static final String LOCAL = "127.0.0.1";

    Vertx vertx;
    FakeSmtp smtp;

    /** Minimalni SMTP: bilježi naredbe; {@code AUTH} odbija porukom koja ponavlja dekodiranu lozinku. */
    public static final class FakeSmtp implements AutoCloseable {
        final ServerSocket socket;
        public final List<String> commands = new CopyOnWriteArrayList<>();
        final StringBuilder data = new StringBuilder();
        final boolean rejectAuth;
        final Thread thread;

        public FakeSmtp(boolean rejectAuth) throws Exception {
            this(rejectAuth, null);
        }

        /** {@code ssl} != null: TLS od početka (kao port 465). */
        FakeSmtp(boolean rejectAuth, javax.net.ssl.SSLContext ssl) throws Exception {
            this.rejectAuth = rejectAuth;
            socket = ssl == null ? new ServerSocket(0, 5, InetAddress.getByName(LOCAL))
                    : ssl.getServerSocketFactory().createServerSocket(0, 5, InetAddress.getByName(LOCAL));
            thread = Thread.ofVirtual().start(this::serve);
        }

        public int port() {
            return socket.getLocalPort();
        }

        private void serve() {
            while (!socket.isClosed()) {
                try (Socket s = socket.accept()) {
                    s.setSoTimeout(10_000);
                    BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(),
                            StandardCharsets.UTF_8));
                    OutputStream out = s.getOutputStream();
                    write(out, "220 fake ESMTP");
                    String line;
                    boolean inData = false;
                    while ((line = in.readLine()) != null) {
                        if (inData) {
                            if (line.equals(".")) {
                                inData = false;
                                write(out, "250 2.0.0 primljeno");
                            } else {
                                synchronized (data) {
                                    data.append(line).append('\n');
                                }
                            }
                            continue;
                        }
                        commands.add(line);
                        String cmd = line.toUpperCase();
                        if (cmd.startsWith("EHLO")) {
                            write(out, "250-fake\r\n250-AUTH PLAIN LOGIN\r\n250 8BITMIME");
                        } else if (cmd.startsWith("AUTH")) {
                            if (rejectAuth) {
                                String[] parts = line.split(" ");
                                String decoded = parts.length > 2 ? new String(Base64.getDecoder().decode(parts[2]),
                                        StandardCharsets.UTF_8).replace('\0', ' ') : "?";
                                write(out, "535 5.7.8 neispravna lozinka za" + decoded);
                            } else {
                                write(out, "235 2.7.0 ok");
                            }
                        } else if (cmd.startsWith("DATA")) {
                            inData = true;
                            write(out, "354 kreni");
                        } else if (cmd.startsWith("QUIT")) {
                            write(out, "221 bok");
                            break;
                        } else {
                            write(out, "250 OK");
                        }
                    }
                } catch (Exception e) {
                    // zatvaranje poslužitelja ili prekid veze
                }
            }
        }

        private static void write(OutputStream out, String s) throws java.io.IOException {
            out.write((s + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        @Override
        public void close() throws Exception {
            socket.close();
            thread.join(2000);
        }
    }

    @BeforeEach
    void start() {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void stop() throws Exception {
        if (smtp != null) smtp.close();
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    static MonitoringConfig.Email email(String host, int port, String security, String user) {
        return new MonitoringConfig.Email(host, port, security, user, "spaas@example.com", List.of("ops@example.com"));
    }

    EmailChannel channel(MonitoringConfig.Email e, String password, List<String> allowHosts,
            EmailChannel.MailSender sender) {
        return new EmailChannel(e, password, "https://spaas.example.com/", allowHosts, "10.100.0.0/24", sender,
                h -> new InetAddress[] {InetAddress.getByName(LOCAL)}, true);
    }

    /** PKCS12 s ključem i certifikatom za {@code dns}. */
    static java.security.KeyStore keystore(Path dir, String dns) throws Exception {
        Path ks = dir.resolve(dns + ".p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "test", "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2",
                "-dname", "CN=" + dns, "-ext", "san=dns:" + dns, "-keystore", ks.toString(), "-storetype", "PKCS12",
                "-storepass", "changeit").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), out);
        java.security.KeyStore store = java.security.KeyStore.getInstance("PKCS12");
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(ks)) {
            store.load(in, "changeit".toCharArray());
        }
        return store;
    }

    static javax.net.ssl.SSLContext serverSsl(java.security.KeyStore store) throws Exception {
        javax.net.ssl.KeyManagerFactory kmf = javax.net.ssl.KeyManagerFactory.getInstance(
                javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store, "changeit".toCharArray());
        javax.net.ssl.SSLContext ssl = javax.net.ssl.SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, null);
        return ssl;
    }

    static javax.net.ssl.X509TrustManager trusting(java.security.KeyStore store) throws Exception {
        javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory.getInstance(
                javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(store);
        return (javax.net.ssl.X509TrustManager) tmf.getTrustManagers()[0];
    }

    @org.junit.jupiter.api.io.TempDir
    Path tmp;

    @Test
    void pinnedAddressWithNameVerification() throws Exception {
        java.security.KeyStore good = keystore(tmp, "smtp.test");
        java.security.KeyStore other = keystore(tmp, "drugi.test");
        // smtp.test se ne razrješava sustavnim DNS-om: veza ide samo na adresu koju je provjerio NotifyGuard
        for (java.security.KeyStore served : List.of(good, other)) {
            try (FakeSmtp tls = new FakeSmtp(false, serverSsl(served))) {
                EmailChannel ch = channel(email("smtp.test", tls.port(), "tls", null), null, List.of("smtp.test"),
                        EmailChannel.vertx(vertx));
                ch.trust = trusting(served);
                if (served == good) {
                    ch.send(message("web1"));
                    assertTrue(tls.commands.contains("MAIL FROM:<spaas@example.com>"), tls.commands.toString());
                } else {
                    // vjerodostojan lanac, ali certifikat za drugo ime: odbijeno prije ijedne naredbe
                    Notifier.SendFailed e = assertThrows(Notifier.SendFailed.class, () -> ch.send(message("web1")));
                    assertFalse(e.reason().startsWith("SMTP"), e.reason());
                    assertTrue(tls.commands.isEmpty(), tls.commands.toString());
                }
            }
        }
        // nepoznat CA (sustavni CA-ovi): odbijeno
        try (FakeSmtp tls = new FakeSmtp(false, serverSsl(good))) {
            EmailChannel ch = channel(email("smtp.test", tls.port(), "tls", null), null, List.of("smtp.test"),
                    EmailChannel.vertx(vertx));
            assertThrows(Notifier.SendFailed.class, () -> ch.send(message("web1")));
            assertTrue(tls.commands.isEmpty(), tls.commands.toString());
        }
        // pravila imena (SAN, zamjenski znak samo za jednu oznaku)
        assertTrue(EmailChannel.NameCheckingTrustManager.dnsMatches("*.example.com", "smtp.example.com"));
        assertFalse(EmailChannel.NameCheckingTrustManager.dnsMatches("*.example.com", "a.b.example.com"));
        assertFalse(EmailChannel.NameCheckingTrustManager.dnsMatches("*.com", "example.com"));
        assertFalse(EmailChannel.NameCheckingTrustManager.dnsMatches("smtp.example.com", "smtp.example.com.evil"));
    }

    static Message message(String subjectName) {
        AttentionItem i = new AttentionItem("node:node-unreachable:" + subjectName, AttentionItem.NODE,
                "node-unreachable", "error", subjectName, subjectName, null, null, "node nije dostupan",
                Instant.parse("2026-11-12T09:58:00Z"));
        return new Message("prod", Message.OPEN, List.of(i), Instant.parse("2026-11-12T10:00:00Z"));
    }

    @Test
    void starttlsRequired() throws Exception {
        InetAddress pinned = InetAddress.getByName("93.184.216.34");
        MailConfig c = channel(email("smtp.example.com", 587, "starttls", "spaas"), PASSWORD, List.of(),
                (cfg, m) -> {}).config(pinned);
        assertEquals(StartTLSOptions.REQUIRED, c.getStarttls());
        assertFalse(c.isSsl());
        assertFalse(c.isTrustAll());
        // veza na provjerenu adresu; ime provjerava NameCheckingTrustManager
        assertEquals("93.184.216.34", c.getHostname());
        assertNotNull(c.getTrustOptions());
        assertEquals(LoginOption.REQUIRED, c.getLogin());
        MailConfig tls = channel(email("smtp.example.com", 465, "tls", null), null, List.of(), (cfg, m) -> {})
                .config(pinned);
        assertTrue(tls.isSsl());
        assertFalse(tls.isTrustAll());
        assertEquals(LoginOption.DISABLED, tls.getLogin());

        // poslužitelj ne nudi STARTTLS: nema prijave ni slanja
        smtp = new FakeSmtp(false);
        EmailChannel ch = channel(email(LOCAL, smtp.port(), "starttls", "spaas"), PASSWORD, List.of(LOCAL),
                EmailChannel.vertx(vertx));
        Notifier.SendFailed e = assertThrows(Notifier.SendFailed.class, () -> ch.send(message("web1")));
        assertFalse(e.reason().contains(PASSWORD), e.reason());
        assertTrue(smtp.commands.stream().noneMatch(cmd -> cmd.toUpperCase().startsWith("AUTH")
                || cmd.toUpperCase().startsWith("MAIL")), smtp.commands.toString());

        // security: none samo za host iz allowHosts
        ValidationException refused = assertThrows(ValidationException.class, () -> EmailChannel.check(
                email("smtp.example.com", 587, "none", null), List.of(), null, NotifyGuard.DNS, false));
        assertEquals(NotifyGuard.CODE, refused.violations().get(0).code());
    }

    @Test
    void passwordNotInError() throws Exception {
        smtp = new FakeSmtp(true);
        EmailChannel ch = channel(email(LOCAL, smtp.port(), "none", "spaas"), PASSWORD, List.of(LOCAL),
                EmailChannel.vertx(vertx));
        Notifier.SendFailed e = assertThrows(Notifier.SendFailed.class, () -> ch.send(message("web1")));
        assertEquals("SMTP 535", e.reason());
        assertTrue(smtp.commands.stream().anyMatch(cmd -> cmd.toUpperCase().startsWith("AUTH")),
                smtp.commands.toString());
        assertFalse(String.valueOf(e.getMessage()).contains(PASSWORD));
        // greška lažnog pošiljatelja s lozinkom u poruci: ostaje samo klasa
        EmailChannel leaky = channel(email("smtp.example.com", 587, "starttls", "spaas"), PASSWORD, List.of(
                "smtp.example.com"), (cfg, m) -> {
                    throw new IllegalStateException("prijava " + cfg.getPassword() + " nije uspjela");
                });
        Notifier.SendFailed e2 = assertThrows(Notifier.SendFailed.class, () -> leaky.send(message("web1")));
        assertEquals("IllegalStateException", e2.reason());
    }

    @Test
    void sendsPlainTextOneLineHeaders() throws Exception {
        smtp = new FakeSmtp(false);
        EmailChannel ch = channel(email(LOCAL, smtp.port(), "none", null), null, List.of(LOCAL),
                EmailChannel.vertx(vertx));
        ch.send(message("web1"));
        String data;
        synchronized (smtp.data) {
            data = smtp.data.toString();
        }
        // naslov s dijakriticima ide kodiran (RFC 2047), tijelo je običan tekst
        assertTrue(data.lines().anyMatch(l -> l.startsWith("Subject: =?UTF-8?")), data);
        assertTrue(data.contains("Content-Type: text/plain"), data);
        assertTrue(data.contains("error web1: node nije dostupan"), data);
        assertTrue(smtp.commands.contains("MAIL FROM:<spaas@example.com>"), smtp.commands.toString());
        assertTrue(smtp.commands.contains("RCPT TO:<ops@example.com>"), smtp.commands.toString());

        // novi red u imenu klastera ili stavke ne dodaje zaglavlje
        MailMessage[] captured = new MailMessage[1];
        EmailChannel fake = channel(email("smtp.example.com", 587, "starttls", null), null, List.of(
                "smtp.example.com"), (cfg, m) -> captured[0] = m);
        fake.send(new Message("prod\r\nBcc: napadac@example.com", Message.OPEN, message("web1\r\nX: y").items(),
                Instant.now()));
        assertFalse(captured[0].getSubject().contains("\n") || captured[0].getSubject().contains("\r"),
                captured[0].getSubject());
        assertEquals(List.of("ops@example.com"), captured[0].getTo());
        assertTrue(captured[0].getBcc() == null || captured[0].getBcc().isEmpty());
        assertTrue(captured[0].getText().contains("error web1 X: y: node nije dostupan"), captured[0].getText());
    }
}
