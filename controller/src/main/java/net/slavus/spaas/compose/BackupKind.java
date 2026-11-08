package net.slavus.spaas.compose;

import java.util.Locale;

public enum BackupKind {
    POSTGRES,
    MARIADB,
    REDIS,
    SQLITE,
    FILES,
    NONE;

    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static boolean isValidLabel(String value) {
        for (BackupKind k : values()) {
            if (k.label().equals(value)) {
                return true;
            }
        }
        return false;
    }

    /** Prepoznaje bazu po imenu imagea (bez registryja i taga). */
    public static BackupKind detect(String image, boolean hasVolumes) {
        String name = imageName(image);
        if (name.startsWith("postgres")) {
            return POSTGRES;
        }
        if (name.startsWith("mariadb") || name.startsWith("mysql")) {
            return MARIADB;
        }
        if (name.startsWith("redis")) {
            return REDIS;
        }
        return hasVolumes ? FILES : NONE;
    }

    private static String imageName(String image) {
        if (image == null) {
            return "";
        }
        String s = image;
        int at = s.indexOf('@');
        if (at >= 0) {
            s = s.substring(0, at);
        }
        s = s.substring(s.lastIndexOf('/') + 1);
        int colon = s.indexOf(':');
        if (colon >= 0) {
            s = s.substring(0, colon);
        }
        return s.toLowerCase(Locale.ROOT);
    }
}
