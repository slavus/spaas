package net.slavus.spaas.secrets;

import java.util.ArrayList;
import java.util.List;

/**
 * {@link AgeCrypto} za CDI beanove: dešifriranje uz zadani ključ isprobava i sve ostale ključeve kontrolera
 * ({@link AgeIdentity#all()}: {@code age.key.next} rotacije u tijeku i umirovljene). HEAD tako ostaje čitljiv i u
 * prozoru u kojem je commit rotacije već dohvaćen, a zamjena ključa još nije dovršena (ili čeka usklađivanje), te za
 * datoteke koje je netko izvana šifrirao za umirovljeni ključ. Šifriranje je nepromijenjeno (primatelji iz repoa).
 */
public final class KeyringAgeCrypto implements AgeCrypto {

    private final AgeCrypto delegate;
    private final AgeIdentity identity;

    public KeyringAgeCrypto(AgeIdentity identity) {
        this(new JaggedAgeCrypto(), identity);
    }

    public KeyringAgeCrypto(AgeCrypto delegate, AgeIdentity identity) {
        this.delegate = delegate;
        this.identity = identity;
    }

    @Override
    public byte[] encrypt(byte[] plain, List<String> recipients) {
        return delegate.encrypt(plain, recipients);
    }

    @Override
    public byte[] decrypt(byte[] cipher, String key) {
        return decryptAny(cipher, List.of(key));
    }

    @Override
    public byte[] decryptAny(byte[] cipher, List<String> keys) {
        List<String> all = new ArrayList<>(keys);
        List<String> known;
        try {
            known = identity.all();
        } catch (RuntimeException e) {
            // bez ispravnog age.key ostaju zadani ključevi (greška dešifriranja ih ionako imenuje bez sadržaja)
            known = List.of();
        }
        for (String k : known) {
            if (!all.contains(k)) all.add(k);
        }
        return delegate.decryptAny(cipher, all);
    }
}
