package net.slavus.spaas.secrets;

/**
 * Jedna varijabla .env-a. {@code secret} je ručna oznaka (zadana iz imena, {@link EnvFile#isSecretKey}).
 * {@code comment} su redovi komentara i prazni redovi neposredno prije varijable ({@code \n} između redova; null kad
 * ih nema), da se tekstni prikaz i spremanje ne gube komentare.
 */
public record EnvEntry(String key, String value, boolean secret, String comment) {

    public EnvEntry(String key, String value, boolean secret) {
        this(key, value, secret, null);
    }
}
