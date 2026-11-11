package net.slavus.spaas.rbac;

/**
 * Pravo (identifikatori i opisi iz mockupa {@code PERMS}). Prava izvan {@code svc.*} vrijede samo kroz opseg cijeli
 * klaster ({@link #clusterOnly()}).
 */
public enum Perm {
    SVC_VIEW("svc.view", "Servisi", "pregled, metrike, stanje"),
    SVC_LOGS("svc.logs", "Servisi", "logovi"),
    SVC_CONTROL("svc.control", "Servisi", "start, stop, restart"),
    SVC_DEPLOY("svc.deploy", "Servisi", "compose.yml i postavke, primjena"),
    SVC_UPGRADE("svc.upgrade", "Servisi", "nadogradnja verzije"),
    SVC_ENV("svc.env", "Servisi", "izmjena .env"),
    SVC_SECRETS("svc.secrets", "Servisi", "čitanje tajni"),
    SVC_BACKUP("svc.backup", "Servisi", "backup i plan backupa"),
    SVC_RESTORE("svc.restore", "Servisi", "vraćanje backupa"),
    SVC_CREATE("svc.create", "Servisi", "kreiranje servisa"),
    SVC_DELETE("svc.delete", "Servisi", "brisanje servisa"),
    SVC_ACCESS("svc.access", "Servisi", "dodjela pristupa servisu"),
    NODE_VIEW("node.view", "Infrastruktura", "nodeovi i promet"),
    NODE_MANAGE("node.manage", "Infrastruktura", "dodavanje, oznake, uklanjanje nodeova"),
    CLUSTER_SETTINGS("cluster.settings", "Klaster", "mreža, git, DNS, backup odredišta"),
    USERS_MANAGE("users.manage", "Klaster", "korisnici, uloge, LDAP"),
    AUDIT_VIEW("audit.view", "Klaster", "audit log");

    private final String id;
    private final String group;
    private final String label;

    Perm(String id, String group, String label) {
        this.id = id;
        this.group = group;
        this.label = label;
    }

    public String id() {
        return id;
    }

    /** Skupina u GUI-ju: „Servisi“, „Infrastruktura“ ili „Klaster“. */
    public String group() {
        return group;
    }

    public String label() {
        return label;
    }

    /** Vrijedi samo s opsegom cijeli klaster (sve osim {@code svc.*}). */
    public boolean clusterOnly() {
        return !id.startsWith("svc.");
    }

    public static Perm parse(String id) {
        for (Perm p : values()) {
            if (p.id.equals(id)) {
                return p;
            }
        }
        throw new IllegalArgumentException("Nepoznato pravo: " + id);
    }
}
