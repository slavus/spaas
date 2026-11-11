package net.slavus.spaas.auth;

import java.time.Duration;

/** Ishod koraka prijave ({@link LoginService}). */
public sealed interface LoginResult {

    /** Prijava je gotova: token nove sesije za cookie. */
    record Ok(String token) implements LoginResult {}

    /** Lozinka je ispravna, treba TOTP kod uz kartu. */
    record NeedTotp(String ticket) implements LoginResult {}

    /** Lozinka je ispravna, a TOTP se mora upisati: tajna i {@code otpauth://} URI za QR kod. */
    record NeedEnroll(String ticket, String secret, String uri) implements LoginResult {}

    /** Odbijeno; poruka je za korisnika i ne otkriva postoji li račun. */
    record Refused(String message) implements LoginResult {}

    /** Previše neuspjelih pokušaja s ove adrese za ovo korisničko ime. */
    record Throttled(Duration retryAfter) implements LoginResult {}

    /** Vanjski izvor računa nije dostupan. */
    record Unavailable(String message) implements LoginResult {}
}
