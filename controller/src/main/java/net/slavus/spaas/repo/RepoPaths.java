package net.slavus.spaas.repo;

/** Putovi unutar git repoa (relativni, s kosom crtom), prema strukturi iz spec 5. */
public final class RepoPaths {

    private RepoPaths() {}

    public static String clusterYml() {
        return "cluster.yml";
    }

    public static String nodeYml(String node) {
        ServiceName.validate(node);
        return "nodes/" + node + ".yml";
    }

    public static String serviceDir(String svc) {
        ServiceName.validate(svc);
        return "services/" + svc;
    }

    public static String composeYml(String svc) {
        return serviceDir(svc) + "/compose.yml";
    }

    public static String appYml(String svc) {
        return serviceDir(svc) + "/app.yml";
    }

    public static String envAge(String svc) {
        return serviceDir(svc) + "/.env.age";
    }

    /** Doslovna kopija izvorne compose datoteke preuzetog servisa. */
    public static String adoptedFile(String svc, String fileName) {
        return serviceDir(svc) + "/source/" + fileName;
    }

    /** Šifrirana kopija izvorne compose datoteke koja sadrži doslovne tajne. */
    public static String adoptedFileAge(String svc, String fileName) {
        return adoptedFile(svc, fileName + ".age");
    }

    public static String adoptedEnvAge(String svc) {
        return adoptedFile(svc, ".env.age");
    }

    /** Uloge, dodjele, LDAP postavke i mapiranja grupa (bez lozinki). */
    public static String rbacYml() {
        return "cluster/rbac.yml";
    }

    /** Pragovi pažnje i postavke obavijesti (bez tajni). */
    public static String monitoringYml() {
        return "cluster/monitoring.yml";
    }

    /**
     * Šifrirane tajne obavijesti ({@code .env} oblik: {@code SMTP_PASSWORD=}, {@code WEBHOOK_URL=},
     * {@code WEBHOOK_SECRET=}).
     */
    public static String notifySecret() {
        return "secrets/notify.age";
    }

    /** Šifrirana LDAP bind lozinka ({@code .env} oblik {@code BIND_PASSWORD=}). */
    public static String ldapSecret() {
        return "secrets/ldap.age";
    }

    public static String caddyfile() {
        return "caddy/Caddyfile";
    }

    /** Direktorij generiranih datoteka za korisnikov Caddy ({@code caddy.mode: external}). */
    public static String caddyExternalDir() {
        return "caddy/external";
    }

    /** Generirana konfiguracija Caddyja klastera {@code c}: cijeli Caddyfile ili samo stranice za korisnikov Caddy. */
    public static String caddyfile(ClusterConfig c) {
        return c.externalCaddy() ? externalSites() : caddyfile();
    }

    /** Stranice koje spaas dodaje korisnikovu Caddyju. */
    public static String externalSites() {
        return caddyExternalDir() + "/sites.caddy";
    }

    /** Dio za globalni blok korisnikova Caddyfilea. */
    public static String externalGlobal() {
        return caddyExternalDir() + "/global.caddy";
    }

    /** Dodatne datoteke Caddyja (npr. uvezene iz starog Caddyfilea), na nodeu u {@code <basePath>/<dir>/conf/}. */
    public static String caddyConfDir() {
        return "caddy/conf";
    }

    /** Profili nodeova ({@code profiles/<ime>.yml}) i hookovi ({@code profiles/hooks/}). */
    public static String profilesDir() {
        return "profiles";
    }

    /** Generirana skripta pripreme noda (iz profila; može se pokrenuti i ručno). */
    public static String bootstrapScript(String node) {
        ServiceName.validate(node);
        return "bootstrap/" + node + ".sh";
    }

    /** Javni WireGuard ključ noda (privatni ne napušta node). */
    public static String wgPeer(String node) {
        ServiceName.validate(node);
        return "wireguard/peers/" + node + ".pub";
    }

    /** Vanjske rute kroz Caddy ({@code routes/<ime>.yml}). */
    public static String routesDir() {
        return "routes";
    }

    /** Vanjska ruta: domena prema upstreamu izvan klastera. */
    public static String route(String name) {
        ServiceName.validate(name);
        return routesDir() + "/" + name + ".yml";
    }

    /** WireGuard peerovi izvan klastera (uređaji, stari serveri). */
    public static String wgExternalDir() {
        return "wireguard/external";
    }

    /** Vanjski WireGuard peer: javni ključ, adresa i podmreže iza njega (privatni ključ nikad nije u repou). */
    public static String wgExternal(String name) {
        ServiceName.validate(name);
        return wgExternalDir() + "/" + name + ".yml";
    }

    /**
     * Šifrirana lozinka restic repozitorija kontrolera (backup {@code spaas.db} i {@code keys/}); {@code _} nije
     * dopušten u imenu servisa, pa nema sudara.
     */
    public static String controllerResticPassword() {
        return "secrets/restic/_controller.age";
    }

    /** Šifrirana lozinka restic repozitorija servisa. */
    public static String resticPassword(String svc) {
        ServiceName.validate(svc);
        return "secrets/restic/" + svc + ".age";
    }

    /** Šifrirani ključ noda u agent načinu (HMAC zahtjeva agenta; na nodeu {@code /etc/spaas/agent/key}). */
    public static String agentKey(String node) {
        ServiceName.validate(node);
        return "secrets/agent/" + node + ".age";
    }

    /** Šifrirane vjerodajnice backup cilja koje se šalju na node. */
    public static String nodeBackupCreds(String node) {
        ServiceName.validate(node);
        return "secrets/backup/" + node + ".age";
    }

    /**
     * Šifrirane vjerodajnice klastera samo za čitanje backup cilja (S3 GetObject/ListBucket na {@code spaas/*}, rest
     * bez pisanja): idu samo privremeno na ciljni node pri dohvatu snimke s drugog noda (kopija na drugi node,
     * premještanje). Nije pod {@code secrets/backup/}, gdje bi se sudarile s vjerodajnicama noda imena
     * {@code reader}.
     */
    public static String backupReader() {
        return "secrets/backup-reader.age";
    }

    /** Šifrirane administratorske vjerodajnice backup cilja; nikad ne idu na node. */
    public static String backupAdmin() {
        return "secrets/backup-admin.age";
    }

    /** Host registryja: oznake DNS-a (mala slova, brojke, crtica) i neobavezni port. */
    private static final java.util.regex.Pattern REGISTRY_HOST = java.util.regex.Pattern.compile(
            "^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*(:[0-9]{1,5})?$");

    /** Je li host registryja ispravan (već normaliziran na mala slova). */
    public static boolean isRegistryHost(String host) {
        return host != null && host.length() <= 253 && REGISTRY_HOST.matcher(host).matches();
    }

    /** Šifrirane vjerodajnice registryja ({@code USERNAME=}, {@code PASSWORD=}); {@code :} porta postaje {@code _}. */
    public static String registryCreds(String host) {
        if (!isRegistryHost(host)) {
            throw new IllegalArgumentException("Neispravan host registryja: " + host);
        }
        return "secrets/registry/" + host.replace(':', '_') + ".age";
    }

    /** Šifrirana tajna webhooka za push u repo; bez nje je webhook isključen. */
    public static String webhookSecret() {
        return "secrets/webhook.age";
    }
}
