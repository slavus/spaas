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

    public static String caddyfile() {
        return "caddy/Caddyfile";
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

    /** Šifrirana lozinka restic repozitorija servisa. */
    public static String resticPassword(String svc) {
        ServiceName.validate(svc);
        return "secrets/restic/" + svc + ".age";
    }

    /** Šifrirane vjerodajnice backup cilja koje se šalju na node. */
    public static String nodeBackupCreds(String node) {
        ServiceName.validate(node);
        return "secrets/backup/" + node + ".age";
    }

    /** Šifrirane administratorske vjerodajnice backup cilja; nikad ne idu na node. */
    public static String backupAdmin() {
        return "secrets/backup-admin.age";
    }

    /** Šifrirana tajna webhooka za push u repo; bez nje je webhook isključen. */
    public static String webhookSecret() {
        return "secrets/webhook.age";
    }
}
