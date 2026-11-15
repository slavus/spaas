package net.slavus.spaas.tls;

import java.util.List;

/**
 * Zahtjev kontejnera za certifikat (labele {@code spaas.tls.*}): {@code names} (prvo ime određuje direktorij
 * {@code ./_data/certs/<ime>}), {@code format} isporuke, {@code dir} (putanja montiranog direktorija u kontejneru),
 * {@code reload} (argv za {@code docker compose exec -T <kontejner>}, prazno: restart kontejnera) i {@code owner}
 * ({@code spaas.owner}, null: root).
 */
public record TlsRequest(String container, List<String> names, Format format, String dir, List<String> reload,
        String owner) {

    /** {@code pem}: fullchain.pem + privkey.pem; {@code combined}: combined.pem (ključ pa lanac); {@code pkcs12}: cert.p12. */
    public enum Format {
        PEM,
        COMBINED,
        PKCS12
    }
}
