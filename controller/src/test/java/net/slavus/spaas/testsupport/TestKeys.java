package net.slavus.spaas.testsupport;

/**
 * Stalan SSH ključ samo za testove (napravljen s {@code ssh-keygen -t ed25519}). Quarkus testovi ga zapisuju kao
 * ključ kontrolera umjesto da ga generiraju kroz MINA: generiranje unutar Quarkusa registrira EdDSA provider iz
 * Quarkusova classloadera, pa kasniji obični testovi u istom JVM-u padaju (ClassCastException).
 */
public final class TestKeys {

    private TestKeys() {}

    public static final String PRIVATE = """
            -----BEGIN OPENSSH PRIVATE KEY-----
            b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZW
            QyNTUxOQAAACC5vSUOXZYd6bwt9jqsbYTsGKgM/rBDFzI2SbhdRx9B/AAAAIjl3w4W5d8O
            FgAAAAtzc2gtZWQyNTUxOQAAACC5vSUOXZYd6bwt9jqsbYTsGKgM/rBDFzI2SbhdRx9B/A
            AAAEAVD20ZB+Nz4NIqTSV2gJe7jvvdNV8j34XrhhfTiJ0zrbm9JQ5dlh3pvC32OqxthOwY
            qAz+sEMXMjZJuF1HH0H8AAAAAAECAwQF
            -----END OPENSSH PRIVATE KEY-----
            """;

    public static final String PUBLIC =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAILm9JQ5dlh3pvC32OqxthOwYqAz+sEMXMjZJuF1HH0H8";
}
