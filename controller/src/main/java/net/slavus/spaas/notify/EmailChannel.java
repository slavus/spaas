package net.slavus.spaas.notify;

import io.vertx.core.Vertx;
import io.vertx.ext.mail.LoginOption;
import io.vertx.ext.mail.MailClient;
import io.vertx.ext.mail.MailConfig;
import io.vertx.ext.mail.MailMessage;
import io.vertx.ext.mail.SMTPException;
import io.vertx.ext.mail.StartTLSOptions;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.metrics.MonitoringConfig;

/**
 * E-pošta preko SMTP-a: Vert.x {@code MailClient.create(vertx, MailConfig)} s postavkama iz {@code monitoring.yml} i
 * lozinkom iz {@code secrets/notify.age} (ne statički {@code quarkus.mailer.*}).
 * <ul>
 *   <li>{@code starttls}: STARTTLS je {@code REQUIRED} (bez nje nema slanja); {@code tls}: TLS od početka (465);
 *       {@code none}: bez TLS-a, samo za host iz {@code notify.allowHosts} (interni relay);</li>
 *   <li>certifikat se provjerava (bez {@code trustAll}) i po imenu ({@code HTTPS} provjera imena, koju Vert.x Mail
 *       inače ne radi);</li>
 *   <li>host prolazi {@link NotifyGuard} prije svakog slanja (SMTP portovi, javne adrese);</li>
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

    public EmailChannel(MonitoringConfig.Email email, String password, String guiUrl, List<String> allowHosts,
            String wgSubnet, MailSender sender, NotifyGuard.Resolver resolver) {
        this.email = email;
        this.password = password;
        this.guiUrl = guiUrl;
        this.allowHosts = allowHosts == null ? List.of() : allowHosts;
        this.wgSubnet = wgSubnet;
        this.sender = sender;
        this.resolver = resolver;
    }

    @Override
    public String name() {
        return NAME;
    }

    /**
     * Smije li SMTP host primiti poštu s tim postavkama (bez mreže za {@code security}, s razrješavanjem za host).
     *
     * @throws ValidationException 422 {@value NotifyGuard#CODE}
     */
    public static void check(MonitoringConfig.Email e, List<String> allowHosts, String wgSubnet,
            NotifyGuard.Resolver resolver) {
        if ("none".equals(e.security()) && !NotifyGuard.allowed(e.host(), allowHosts)) {
            throw NotifyGuard.refused("SMTP bez TLS-a (security: none) dopušten je samo za host iz notify.allowHosts");
        }
        NotifyGuard.check(e.host(), e.port(), NotifyGuard.SMTP, allowHosts, wgSubnet, resolver);
    }

    /** Postavke Vert.x klijenta (bez slanja). */
    MailConfig config() {
        MailConfig c = new MailConfig().setHostname(email.host()).setPort(email.port()).setTrustAll(false)
                .setHostnameVerificationAlgorithm("HTTPS").setConnectTimeout(CONNECT_MS).setKeepAlive(false)
                .setMaxPoolSize(1);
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
        try {
            check(email, allowHosts, wgSubnet, resolver);
        } catch (ValidationException e) {
            throw new Notifier.SendFailed(e.violations().get(0).code());
        }
        try {
            sender.send(config(), message(m));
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
}
