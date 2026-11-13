package net.slavus.spaas.agent;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.secrets.KeyringAgeCrypto;
import org.jboss.logging.Logger;

/**
 * Ključevi nodeova u agent načinu: {@code secrets/agent/<node>.age} u repou (šifrirano za primatelje klastera), a
 * na nodeu {@code /etc/spaas/agent/key} (0600). Ključ je tekst (32 nasumična bajta u base64) i kao takav (UTF-8
 * bajtovi) je HMAC ključ, isto kao {@code openssl dgst -hmac "$key"} u kolektoru.
 *
 * <p>Dešifrirani ključevi drže se u memoriji dok se HEAD repoa ne promijeni. Ključ se nikad ne logira; greška
 * dešifriranja logira samo ime noda.
 */
@ApplicationScoped
public class AgentKeys {

    private static final Logger LOG = Logger.getLogger(AgentKeys.class);

    private final GitStore git;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final Map<String, Optional<byte[]>> cache = new ConcurrentHashMap<>();
    private volatile String cachedHead;

    @Inject
    public AgentKeys(GitStore git, AgeIdentity identity) {
        this(git, new KeyringAgeCrypto(identity), identity::current);
    }

    public AgentKeys(GitStore git, AgeCrypto crypto, Supplier<String> identity) {
        this.git = git;
        this.crypto = crypto;
        this.identity = identity;
    }

    /** HMAC ključ noda (UTF-8 bajtovi teksta ključa) ili null kad ga nema ili se ne može dešifrirati. */
    public byte[] key(String node) {
        if (!ServiceName.isValid(node)) return null;
        String head = git.head();
        if (!Objects.equals(head, cachedHead)) {
            synchronized (cache) {
                if (!Objects.equals(head, cachedHead)) {
                    cache.clear();
                    cachedHead = head;
                }
            }
        }
        return cache.computeIfAbsent(node, this::load).orElse(null);
    }

    private Optional<byte[]> load(String node) {
        Optional<byte[]> cipher = git.read(RepoPaths.agentKey(node));
        if (cipher.isEmpty()) return Optional.empty();
        try {
            String text = new String(crypto.decrypt(cipher.get(), identity.get()), StandardCharsets.UTF_8).strip();
            return text.isEmpty() ? Optional.empty() : Optional.of(text.getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            LOG.warnf("Ključ agenta noda %s se ne može dešifrirati", node);
            return Optional.empty();
        }
    }

    /** Novi ključ: 32 nasumična bajta u base64 (44 znaka). */
    public static String generate() {
        byte[] b = new byte[32];
        // ne statički: SecureRandom ne smije u native image heap (NativeStaticInitTest)
        new SecureRandom().nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    /** {@code secrets/agent/<node>.age} za novi ključ, šifrirano za primatelje iz {@code cluster/recipients.txt}. */
    public static byte[] newEncrypted(GitStore git) {
        return new JaggedAgeCrypto().encrypt(generate().getBytes(StandardCharsets.UTF_8), Recipients.read(git));
    }
}
