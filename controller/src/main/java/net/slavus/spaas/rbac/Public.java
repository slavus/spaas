package net.slavus.spaas.rbac;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Metoda resursa bez sesije: samo koraci prijave (lozinka, TOTP) i {@code POST /api/webhook/git} (potpis). Popis
 * dopuštenih je u {@code EndpointCoverageTest}; {@code SessionFilter} mora te iste putanje propuštati bez sesije.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Public {}
