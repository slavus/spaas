package net.slavus.spaas.notify;

import io.vertx.core.Vertx;
import io.vertx.core.net.TrustOptions;
import io.vertx.ext.mail.LoginOption;
import io.vertx.ext.mail.MailClient;
import io.vertx.ext.mail.MailConfig;
import io.vertx.ext.mail.MailMessage;
import io.vertx.ext.mail.SMTPException;
import io.vertx.ext.mail.StartTLSOptions;
import java.net.InetAddress;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.metrics.MonitoringConfig;

/**
 * E-pošta preko SMTP-a: Vert.x {@code MailClient.create(vertx, MailConfig)} s postavkama iz {@code monitoring.yml} i
 * lozinkom iz {@code secrets/notify.age} (ne statički {@code quarkus.mailer.*}).
 * <ul>
 *   <li>{@code starttls}: STARTTLS je {@code REQUIRED} (bez nje nema slanja); {@code tls}: TLS od početka (465);
 *       {@code none}: bez TLS-a, samo za host iz {@code notify.allowHosts} (interni relay);</li>
 *   <li>host prolazi {@link NotifyGuard} prije svakog slanja (SMTP portovi, javne adrese), a veza ide na adresu koju je
 *       provjerio (ne ponovno na ime, pa DNS rebinding ne može promijeniti cilj). Vert.x Mail nema zasebnu adresu
 *       poslužitelja, pa je {@code hostname} ta adresa, a certifikat se provjerava lancem sustavnih CA-ova i po imenu
 *       iz {@code monitoring.yml} ({@link NameCheckingTrustManager}, SAN). SNI se zato ne šalje;</li>
 *   <li>adrese su provjerene u {@code MonitoringYaml} (bez razmaka i CRLF-a), a naslov je jedan redak, pa se u
 *       zaglavlja ništa ne može dodati.</li>
 * </ul>
 * Greška je klasa iznimke ili SMTP kod, nikad poruka poslužitelja ni lozinka.
 */
public final class EmailChannel implements Notifier.Channel {

    public static final String NAME = "email";
    static final int CONNECT_MS = 5_000;
    static final int TOTAL_MS = 30_000;

    /** Slanje jedne poruke (Vert.x MailClient; u testu lažni SMTP). */
    @FunctionalInterface
    public interface MailSender {
        void send(MailConfig config, MailMessage message) throws Throwable;
    }

    /** Pravi SMTP: novi klijent po poruci (poruka je rijetka), zatvara se nakon slanja. */
    public static MailSender vertx(Vertx vertx) {
        return (config, message) -> {
            MailClient client = MailClient.create(vertx, config);
            try {
                client.sendMail(message).toCompletionStage().toCompletableFuture().get(TOTAL_MS, TimeUnit.MILLISECONDS);
            } catch (ExecutionException e) {
                throw e.getCause() == null ? e : e.getCause();
            } finally {
                client.close();
            }
        };
    }

    private final MonitoringConfig.Email email;
    private final String password;
    private final String guiUrl;
    private final List<String> allowHosts;
    private final String wgSubnet;
    private final MailSender sender;
    private final NotifyGuard.Resolver resolver;
    private final boolean allowLoopback;
    /** Povjerenje u lanac; null = sustavni CA-ovi (samo test zadaje vlastiti CA). */
    X509TrustManager trust;

    public EmailChannel(MonitoringConfig.Email email, String password, String guiUrl, List<String> allowHosts,
            String wgSubnet, MailSender sender, NotifyGuard.Resolver resolver, boolean allowLoopback) {
        this.email = email;
        this.password = password;
        this.guiUrl = guiUrl;
        this.allowHosts = allowHosts == null ? List.of() : allowHosts;
        this.wgSubnet = wgSubnet;
        this.sender = sender;
        this.resolver = resolver;
        this.allowLoopback = allowLoopback;
    }

    @Override
    public String name() {
        return NAME;
    }

    /**
     * Smije li SMTP host primiti poštu s tim postavkama (bez mreže za {@code security}, s razrješavanjem za host).
     *
     * @return adresa na koju se spaja
     * @throws ValidationException 422 {@value NotifyGuard#CODE}
     */
    public static InetAddress check(MonitoringConfig.Email e, List<String> allowHosts, String wgSubnet,
            NotifyGuard.Resolver resolver, boolean allowLoopback) {
        if ("none".equals(e.security()) && !NotifyGuard.allowed(e.host(), allowHosts)) {
            throw NotifyGuard.refused("SMTP bez TLS-a (security: none) dopušten je samo za host iz notify.allowHosts");
        }
        return NotifyGuard.check(e.host(), e.port(), NotifyGuard.SMTP, allowHosts, wgSubnet, resolver, allowLoopback);
    }

    /** Postavke Vert.x klijenta za provjerenu adresu (bez slanja). */
    MailConfig config(InetAddress pinned) {
        MailConfig c = new MailConfig().setHostname(pinned.getHostAddress()).setPort(email.port()).setTrustAll(false)
                .setConnectTimeout(CONNECT_MS).setKeepAlive(false).setMaxPoolSize(1)
                // ime se provjerava u NameCheckingTrustManager (veza je na adresu, ne na ime); Vert.x Mail za
                // prazan algoritam zadaje HTTPS prema hostnameu (adresi), ali X509ExtendedTrustManager ga ne
                // primjenjuje
                .setHostnameVerificationAlgorithm("")
                .setTrustOptions(TrustOptions.wrap(new NameCheckingTrustManager(trust == null ? systemTrust() : trust,
                        email.host())));
        switch (email.security()) {
            case "tls" -> c.setSsl(true).setStarttls(StartTLSOptions.DISABLED);
            case "none" -> c.setSsl(false).setStarttls(StartTLSOptions.DISABLED);
            default -> c.setSsl(false).setStarttls(StartTLSOptions.REQUIRED);
        }
        if (email.user() != null) {
            c.setLogin(LoginOption.REQUIRED).setUsername(email.user()).setPassword(password == null ? "" : password);
        } else {
            c.setLogin(LoginOption.DISABLED);
        }
        return c;
    }

    MailMessage message(Message m) {
        return new MailMessage().setFrom(email.from()).setTo(email.to()).setSubject(m.subject())
                .setText(m.text(guiUrl));
    }

    @Override
    public void send(Message m) throws Notifier.SendFailed {
        InetAddress pinned;
        try {
            pinned = check(email, allowHosts, wgSubnet, resolver, allowLoopback);
        } catch (ValidationException e) {
            throw new Notifier.SendFailed(e.violations().get(0).code());
        }
        try {
            sender.send(config(pinned), message(m));
        } catch (Error e) {
            throw e;
        } catch (Throwable e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new Notifier.SendFailed(reason(e));
        }
    }

    /** SMTP kod ({@code SMTP 535}) ili klasa iznimke; nikad poruka poslužitelja. */
    static String reason(Throwable e) {
        if (e instanceof SMTPException s && s.getReplyCode() > 0) return "SMTP " + s.getReplyCode();
        if (e instanceof TimeoutException) return "TimeoutException";
        return Notifier.SendFailed.className(e);
    }

    static X509TrustManager systemTrust() {
        try {
            TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            f.init((KeyStore) null);
            for (TrustManager tm : f.getTrustManagers()) {
                if (tm instanceof X509TrustManager x) return x;
            }
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("Sustavni CA-ovi nisu dostupni", e);
        }
        throw new IllegalStateException("Sustavni CA-ovi nisu dostupni");
    }

    /**
     * Lanac provjerava zadani {@link X509TrustManager}, a ime poslužitelja SAN list-certifikata (RFC 6125: DNS ime,
     * zamjenski znak samo kao cijela krajnja lijeva oznaka; IP adresa za host koji je adresa). Common Name se ne
     * gleda.
     */
    static final class NameCheckingTrustManager extends X509ExtendedTrustManager {
        private final X509TrustManager chain;
        private final String host;

        NameCheckingTrustManager(X509TrustManager chain, String host) {
            this.chain = chain;
            this.host = NotifyGuard.normalize(host);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] certs, String authType) throws CertificateException {
            throw new CertificateException("klijentski certifikati se ne prihvaćaju");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] certs, String authType) throws CertificateException {
            chain.checkServerTrusted(certs, authType);
            if (certs == null || certs.length == 0 || !matches(certs[0], host)) {
                throw new CertificateException("certifikat SMTP poslužitelja nije za ime iz postavki");
            }
        }

        /*
         * Inačice s vezom: kao X509ExtendedTrustManager JDK ga ne omata i ne radi vlastitu provjeru imena prema
         * adresi veze (Vert.x Mail inače zadaje HTTPS provjeru prema hostnameu, a to je ovdje adresa); ime se
         * provjerava gore, prema imenu iz postavki.
         */
        @Override
        public void checkServerTrusted(X509Certificate[] certs, String authType, java.net.Socket socket)
                throws CertificateException {
            checkServerTrusted(certs, authType);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] certs, String authType, javax.net.ssl.SSLEngine engine)
                throws CertificateException {
            checkServerTrusted(certs, authType);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] certs, String authType, java.net.Socket socket)
                throws CertificateException {
            checkClientTrusted(certs, authType);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] certs, String authType, javax.net.ssl.SSLEngine engine)
                throws CertificateException {
            checkClientTrusted(certs, authType);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return chain.getAcceptedIssuers();
        }

        static boolean matches(X509Certificate cert, String host) throws CertificateParsingException {
            Collection<List<?>> sans = cert.getSubjectAlternativeNames();
            if (sans == null) return false;
            boolean ip = host.indexOf(':') >= 0 || host.matches("[0-9.]+");
            for (List<?> san : sans) {
                int type = (Integer) san.get(0);
                String value = String.valueOf(san.get(1)).toLowerCase(Locale.ROOT);
                if (ip && type == 7 && sameAddress(value, host)) return true;
                if (!ip && type == 2 && dnsMatches(value, host)) return true;
            }
            return false;
        }

        private static boolean sameAddress(String a, String b) {
            try {
                return InetAddress.getByName(a).equals(InetAddress.getByName(b));
            } catch (java.net.UnknownHostException e) {
                return false;
            }
        }

        static boolean dnsMatches(String pattern, String host) {
            String p = pattern.endsWith(".") ? pattern.substring(0, pattern.length() - 1) : pattern;
            if (!p.startsWith("*.")) return p.equals(host);
            String suffix = p.substring(1); // ".example.com"
            int dot = host.indexOf('.');
            // * zamjenjuje točno jednu oznaku, a sufiks mora imati barem dvije
            return dot > 0 && host.substring(dot).equals(suffix) && suffix.indexOf('.', 1) > 0;
        }
    }
}
