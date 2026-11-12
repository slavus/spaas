# Plan 7: odluke i odgođene stavke

Izvučeno iz SDD ledgera pri završetku plana 7 (grana feat/plan-7-korisnici). Ulaz za planove 8–9.

## Treba provjeriti na pravim serverima / u native imageu
- Native image nije izgrađen: provjeriti `EndpointPolicies` (bez refleksije), UnboundID LDAP SDK + JSSE/PKCS12/CertificateFactory, `X25519KeyFactory`, `@JsonValue` na `Scope`, sve nove DTO registracije, restic u imageu i `-Xmx256m`.
- Vanjski LDAP/AD u stvarnoj okolini (LDAPS ili StartTLS s vlastitim CA, AD filter za isključene račune).
- Rotacija ključa klastera i recovery ključevi na pravom repou s pravim remoteom.
- SSH ključevi korisnika na pravim Ubuntu/Rocky nodeovima (SELinux konteksti, ne-root sshUser → `user-key-skipped`).
- Održavanje restica iz kontrolera prema pravom S3/Storage Boxu; vatrozid FORWARD s mreže `edge` prema wg0 na RHEL/firewalld (pokriveno samo testom renderiranja).

## Odgođeno
- Lanac sažetaka audita nema tajni ključ; odrezani kraj otkriva se samo usporedbom sa sidrom u logu. Audit nema zadržavanje ni arhiviranje.
- Upozorenje u postavkama LDAP-a kad se uid iz direktorija sudara s lokalnim računom (prijava je zaštićena).
- `access/options` otkriva popis korisnika svakome tko smije dodjeljivati pristup na nekom servisu (namjerno, dokumentirano).
- Dev uloga (`svc.deploy` + `svc.logs`) može izvući tajne (dokumentirano u spec §15).
- SFTP cilj nema poseban ključ samo za čitanje; održavanje SFTP repoa ide s edgea s ključem edgea.
- Kontroler na edgeu ima limit 1 GB (heap 256 MB, restic GOMEMLIMIT 512 MiB, oom_score_adj restica 1000).
- Ručno pokretanje skripte noda / primjena profila uklanja ključeve korisnika do sljedećeg automatskog prepisivanja (vraćaju se odmah preko `scriptRan` kukica).
- Plugin primatelji age (YubiKey) nisu podržani.
- Prijevodi (plan 9), obavijesti o pažnji (plan 8).

## Odluke korisnika i kontrolera
- LDAP je samo vanjski (veza na postojeći LDAP/AD); ugrađeni openldap, `ldap.service` i mreža `spaas-ldap` uklonjeni; openldap samo u `dev/stack` i testovima. Nešifrirani `ldap://` samo uz `spaas.ldap.allow-plain` (dev/stack/test).
- Lokalni račun uvijek ima prednost pred LDAP-om (bez obzira na velika i mala slova); LDAP korisnik istog imena se onemogućuje.
- Uloge `admin` i `operator` samo na opsegu klastera.
- `users.manage` je ekvivalent admina; „Prikaži kao“ smije prikazati korisnika s više prava.
- Ključevi LDAP korisnika raspoređuju se samo dok je periodična sinkronizacija uključena.
- Admin backup vjerodajnice nikad na nodeovima: održavanje S3/REST repoa u kontroleru, čitanje na drugom nodeu ključem samo za čitanje (`secrets/backup-reader.age`).
- L4 i `hostPort` traže `cluster.settings`; kopija servisa na drugi node traži `node.manage`; PUT na nepostojeći servis se odbija.
- Ispad LDAP-a se ne broji u zaštitu od pogađanja; breakglass nije blokiran po IP adresi.
- Klijentska IP adresa samo preko Caddyjevog zaglavlja s tajnom proxyja; CSRF provjera `Sec-Fetch-Site`/`Origin`.
- Rotacija ključa: novi ključ se aktivira tek kad je commit potvrđen na remoteu; ključevi se nikad ne brišu (arhiviraju se u `retired/`).

## Rezultati verifikacije
- Unit 1919/0, UsersRbacE2EIT 9/9, UpgradeMoveE2EIT 9/9, ServiceLifecycleE2EIT 9/9, BackupE2EIT 2/2, MultiNodeE2EIT 1/1, vitest 368/368, svelte-check 0/0. Native image nije izgrađen.
