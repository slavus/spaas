package net.slavus.spaas.rbac;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Metoda resursa traži barem jedno od prava {@link #value()} u opsegu {@link #scope()}; provjerava ga
 * {@link AuthorizationFilter}. Svaka metoda resursa ima točno jednu od {@code @Requires}, {@link AnyUser} ili
 * {@link Public}; metoda bez nje se odbija (403 {@code NO_POLICY}).
 */
@Retention(RetentionPolicy.RUNTIME)
@java.lang.annotation.Target(ElementType.METHOD)
public @interface Requires {

    /** Dovoljno je bilo koje od navedenih prava. */
    Perm[] value();

    Target scope();

    /** Path parametar s imenom servisa (samo za {@link Target#SERVICE}). */
    String param() default "name";

    enum Target {
        /** Pravo s opsegom cijeli klaster. */
        CLUSTER,
        /**
         * Pravo na servisu iz path parametra {@link #param()}; servis koji korisnik ne vidi ({@code svc.view}) daje
         * 404 kao nepostojeći.
         */
        SERVICE,
        /** Pravo na barem jednom servisu ili opsegu oznake (ili na klasteru); točan servis se provjerava u kodu. */
        ANY_SERVICE
    }
}
