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
}
