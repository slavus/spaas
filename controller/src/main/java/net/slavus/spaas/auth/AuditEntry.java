package net.slavus.spaas.auth;

/** Red audit loga kako ga vidi pregled (bez stupaca lanca). */
public record AuditEntry(long id, String ts, String username, String action, String object, String detail,
        String ip) {}
