package net.slavus.spaas.auth;

import java.nio.file.Path;

/** Samo za demo klaster (DemoHistorySeeder): pečaćenje TOTP tajne ključem {@code <keys-dir>/totp.key} kontrolera. */
public final class DemoTotpKey {

    private DemoTotpKey() {}

    public static byte[] seal(Path keysDir, byte[] plain) {
        return new TotpKey(keysDir.resolve(TotpKey.FILE)).seal(plain);
    }
}
