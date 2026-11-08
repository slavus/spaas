package net.slavus.spaas.secrets;

public record EnvEntry(String key, String value, boolean secret) {
}
