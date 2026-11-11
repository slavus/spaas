package net.slavus.spaas.rbac;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Odbijen pristup: 403 {@code {error, code, perm}} ({@code perm} je id prava koje nedostaje, ako ga ima). Stvara ga
 * {@link Access#deny}, koji odbijanje i bilježi u audit.
 */
public class ForbiddenException extends RuntimeException {

    public static final String FORBIDDEN = "FORBIDDEN";
    public static final String NO_POLICY = "NO_POLICY";
    public static final String RBAC_INVALID = "RBAC_INVALID";
    public static final String VIEW_AS_READ_ONLY = "VIEW_AS_READ_ONLY";

    private final String code;
    private final Perm perm;

    public ForbiddenException(String code, Perm perm, String message) {
        super(message);
        this.code = code;
        this.perm = perm;
    }

    public String code() {
        return code;
    }

    public Perm perm() {
        return perm;
    }

    public Map<String, String> body() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("error", getMessage());
        out.put("code", code);
        if (perm != null) {
            out.put("perm", perm.id());
        }
        return out;
    }
}
