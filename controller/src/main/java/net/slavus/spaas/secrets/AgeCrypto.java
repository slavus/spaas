package net.slavus.spaas.secrets;

import java.util.List;

public interface AgeCrypto {

    byte[] encrypt(byte[] plain, List<String> recipients);

    byte[] decrypt(byte[] cipher, String identity);

    /**
     * Dešifrira bilo kojim od ključeva (trenutni, ključ rotacije u tijeku, umirovljeni za povijest gita); greška
     * samo kad nijedan ne odgovara. Poruka greške ne sadrži ključeve.
     */
    default byte[] decryptAny(byte[] cipher, List<String> identities) {
        if (identities.isEmpty()) {
            throw new IllegalArgumentException("nema age ključa za dešifriranje");
        }
        IllegalStateException last = null;
        for (String identity : identities) {
            try {
                return decrypt(cipher, identity);
            } catch (IllegalStateException e) {
                last = e;
            }
        }
        throw new IllegalStateException("age dešifriranje nije uspjelo ni jednim ključem", last);
    }
}
