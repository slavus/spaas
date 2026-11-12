package net.slavus.spaas.metrics;

/** Veličine iz {@code docker stats} ({@code 12.5MiB}, {@code 980kB}, {@code 0B}) u bajtovima. */
public final class DockerUnits {

    private DockerUnits() {}

    public static long bytes(String s) {
        String t = s == null ? "" : s.strip();
        int i = 0;
        while (i < t.length() && (Character.isDigit(t.charAt(i)) || t.charAt(i) == '.')) {
            i++;
        }
        if (i == 0) {
            throw new IllegalArgumentException("Neispravna veličina: " + s);
        }
        double number;
        try {
            number = Double.parseDouble(t.substring(0, i));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Neispravna veličina: " + s, e);
        }
        double factor = switch (t.substring(i).strip()) {
            case "B", "" -> 1;
            case "kB", "KB" -> 1e3;
            case "MB" -> 1e6;
            case "GB" -> 1e9;
            case "TB" -> 1e12;
            case "KiB" -> 1024.0;
            case "MiB" -> 1024.0 * 1024;
            case "GiB" -> 1024.0 * 1024 * 1024;
            case "TiB" -> 1024.0 * 1024 * 1024 * 1024;
            default -> throw new IllegalArgumentException("Nepoznata jedinica: " + s);
        };
        return Math.round(number * factor);
    }
}
