package net.slavus.spaas.rbac;

import java.util.regex.Pattern;
import net.slavus.spaas.repo.ServiceName;

/** Opseg dodjele: cijeli klaster, jedan servis ili oznaka servisa ({@code tim=office}). */
public sealed interface Scope {

    Cluster CLUSTER = new Cluster();

    Pattern LABEL_KEY = Pattern.compile("[a-z0-9-]{1,32}");
    Pattern LABEL_VALUE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    /** Tekstni oblik: {@code cluster}, {@code service:<ime>}, {@code label:<ključ>=<vrijednost>}; i oblik u JSON-u. */
    @com.fasterxml.jackson.annotation.JsonValue
    String text();

    boolean covers(ServiceRef s);

    record Cluster() implements Scope {
        @Override
        public String text() {
            return "cluster";
        }

        @Override
        public boolean covers(ServiceRef s) {
            return true;
        }
    }

    record Service(String name) implements Scope {
        public Service {
            if (!ServiceName.isValid(name)) {
                throw new IllegalArgumentException("Neispravno ime servisa u opsegu: " + name);
            }
        }

        @Override
        public String text() {
            return "service:" + name;
        }

        @Override
        public boolean covers(ServiceRef s) {
            return s != null && name.equals(s.name());
        }
    }

    record Label(String key, String value) implements Scope {
        public Label {
            if (key == null || value == null || !LABEL_KEY.matcher(key).matches()
                    || !LABEL_VALUE.matcher(value).matches()) {
                throw new IllegalArgumentException("Neispravna oznaka u opsegu: " + key + "=" + value);
            }
        }

        @Override
        public String text() {
            return "label:" + key + "=" + value;
        }

        @Override
        public boolean covers(ServiceRef s) {
            return s != null && value.equals(s.labels().get(key));
        }
    }

    static Scope parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("Opseg nije zadan");
        }
        if (text.equals("cluster")) {
            return CLUSTER;
        }
        if (text.startsWith("service:")) {
            return new Service(text.substring("service:".length()));
        }
        if (text.startsWith("label:")) {
            String kv = text.substring("label:".length());
            int eq = kv.indexOf('=');
            if (eq < 0) {
                throw new IllegalArgumentException("Neispravna oznaka u opsegu: " + kv);
            }
            return new Label(kv.substring(0, eq), kv.substring(eq + 1));
        }
        throw new IllegalArgumentException("Nepoznat opseg: " + text);
    }
}
