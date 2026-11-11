package net.slavus.spaas.rbac;

/** {@code cluster/rbac.yml} nije ispravan; poruka je za korisnika (bez tajni, jer ih u datoteci nema). */
public class RbacInvalidException extends RuntimeException {

    public RbacInvalidException(String message) {
        super(message);
    }
}
