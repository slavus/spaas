package net.slavus.spaas.secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ComposeSecretsTest {

    private static Set<String> keys(String yaml) {
        return ComposeSecrets.literalSecretKeys(yaml.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void mapAndListFormsAndExtensions() {
        assertEquals(Set.of("API_TOKEN", "DB_PASSWORD", "SECRET_KEY"), keys("""
                x-common: &common
                  environment:
                    API_TOKEN: abcdef123
                services:
                  web:
                    <<: *common
                    image: alpine
                    environment:
                      - DB_PASSWORD=hunter22
                      - "DB_HOST=db"
                  db:
                    environment: {SECRET_KEY: "s3cr3t-value"}
                """));
    }

    @Test
    void referencesShortValuesAndNonSecretKeysAreIgnored() {
        assertEquals(Set.of(), keys("""
                services:
                  db:
                    image: postgres:16
                    environment:
                      POSTGRES_PASSWORD: ${PG_PASS}
                      REDIS_PASSWORD: $REDIS_PASS
                      SHORT_KEY: abc
                      POSTGRES_USER: postgres-admin
                  cache:
                    environment:
                      - API_TOKEN=${TOKEN}
                secrets:
                  db_password:
                    file: ./db_password.txt
                """));
    }

    @Test
    void filePathOfFileKeyIsNotSecretButOtherValuesAre() {
        assertEquals(Set.of("TLS_KEY_FILE", "API_KEY_PATH"), keys("""
                services:
                  ldap:
                    environment:
                      LLDAP_LDAPS_OPTIONS__KEY_FILE: /certs/privkey.pem
                      - DB_PASSWORD_FILE=/run/secrets/db
                      TLS_KEY_FILE: not-a-path-value
                      API_KEY_PATH: /certs/privkey.pem
                """.replace("      - DB_PASSWORD_FILE=/run/secrets/db\n", "")));
        assertEquals(Set.of(), keys("services:\n  a:\n    environment:\n      - DB_PASSWORD_FILE=/run/secrets/db\n"));
    }

    @Test
    void literalDefaultInReferenceCounts() {
        assertEquals(Set.of("DB_PASSWORD"), keys("""
                services:
                  db:
                    environment:
                      DB_PASSWORD: ${DB_PASSWORD:-hunter22}
                """));
    }

    @Test
    void commentAfterValueIsNotPartOfIt() {
        assertEquals(Set.of(), keys("services:\n  a:\n    environment:\n      MY_KEY: ${K} # komentar dug\n"));
    }

    @Test
    void invalidYamlStillScannedLineByLine() {
        assertEquals(Set.of("APP_SECRET"), keys("services:\n  a: [\n    APP_SECRET=abcdefgh\n"));
    }
}
