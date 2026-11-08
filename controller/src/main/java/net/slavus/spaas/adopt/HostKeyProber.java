package net.slavus.spaas.adopt;

/** Dohvaća otisak host ključa bez prijave; izdvojeno da se u testovima može zamijeniti. */
public interface HostKeyProber {

    /** @return otisak u formatu {@code SHA256:...} */
    String probe(String address, int port);
}
