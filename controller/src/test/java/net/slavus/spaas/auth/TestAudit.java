package net.slavus.spaas.auth;

import javax.sql.DataSource;

/** Pravi {@link Audit} (zapis u SQLite) izvan Quarkusa, za testove drugih paketa. */
public final class TestAudit {

    private TestAudit() {}

    public static Audit of(DataSource ds) {
        Audit a = new Audit();
        a.ds = ds;
        return a;
    }
}
