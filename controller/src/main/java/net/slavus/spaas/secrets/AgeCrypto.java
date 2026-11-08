package net.slavus.spaas.secrets;

import java.util.List;

public interface AgeCrypto {

    byte[] encrypt(byte[] plain, List<String> recipients);

    byte[] decrypt(byte[] cipher, String identity);
}
