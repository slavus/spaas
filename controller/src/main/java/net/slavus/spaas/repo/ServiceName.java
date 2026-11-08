package net.slavus.spaas.repo;

import java.util.regex.Pattern;

public final class ServiceName {

    private static final Pattern VALID = Pattern.compile("^[a-z0-9][a-z0-9-]{1,30}$");

    private ServiceName() {}

    public static void validate(String name) {
        if (name == null || !VALID.matcher(name).matches()) {
            throw new IllegalArgumentException("Neispravno ime servisa: " + name);
        }
    }
}
