# Plan 8: odluke i odgođene stavke

Izvučeno iz SDD ledgera pri završetku plana 8 (grana feat/plan-8-nadzor). Ulaz za plan 9.

## Treba provjeriti na pravim serverima / u native imageu
- Native image nije izgrađen: quarkus-mailer s vlastitim `MailClient`, vlastiti `X509ExtendedTrustManager` sa sistemskim cacertsima, SSE `Multi`, DTO-ovi webhooka, `CertificateFactory`, UnboundID (iz plana 7).
- Kolektor `spaas-metrics` na Rocky/RHEL sa SELinuxom i na preuzetim serverima (LXC/OpenVZ gdje `rslave` možda ne radi); `/host` je rekurzivno samo za čitanje tek na Dockeru 25+ i kernelu 5.12+.
- SSE logova uživo kroz pravi Caddy edge i čišćenje procesa na pravom OpenSSH-u (E2E provjerava dind).
- SMTP prema pravom poslužitelju: spajanje na provjerenu IP bez SNI-ja — poslužitelj koji bira certifikat po SNI-ju bit će odbijen.
- Veličina `metrics.db` nakon 90 dana (procjena 4–6,5 GB na 3000–5000 serija; vidi `deploy/README.md`).

## Odgođeno
- Dijeljeni `SshClient` za logove uživo (svaki stream ima vlastiti klijent; najviše 10 streamova).
- `RbacState` bez single-flighta pri promjeni HEAD-a (više istovremenih učitavanja).
- Histereza pragova i `EdgeCaddyState` se ne pamte preko restarta (pokriveno zagrijavanjem notifiera od 5 min i zadržavanjem 5 min prije „riješeno“).
- `since` stavke pažnje počinje ispočetka nakon restarta kontrolera.
- Prvi nalet prometa nove domene se ne broji (samo bazna točka).
- Caddyjeve vlastite per_host serije rastu kod poplave Host zaglavlja (spaas ih skuplja u `_other` / wildcard ključ, ali Caddy ih drži do restarta).
- Obavijesti sadrže i nazive skrivenih servisa i domena (upozorenje u postavkama; primatelji moraju biti povjerljivi).

## Odluke korisnika i kontrolera
- Kolektor na svakom nodeu (uzorak svakih 15 s, kontroler čita paket svake minute); smije `/:/host:ro` i host mrežu i na preuzetim serverima (odluka korisnika).
- Kolektor nikad ne ulazi u Caddy koji nije spaas-ov; nepoznate domene → `_other`, wildcard poddomene → `*.domena`.
- Postotak diska kao `df` (zauzeto/(zauzeto+slobodno)).
- Pomak sata noda > 60 s: uzorci se pomiču na vrijeme kontrolera, ostaje upozorenje `clock-skew`.
- Automatsko uvođenje kolektora na starije nodeove (jedan po jedan, bez backupa u tijeku) + „Instaliraj na sve nodeove“.
- `metrics.db`: bez *_5m_ts indeksa, zapisivanje staje ispod 2 GB slobodnog (`metrics-disk-low`), oštećena baza se preimenuje.
- Ukupni promet za korisnika koji ne vidi sve servise računa se samo iz vidljivih ruta.
- Obavijesti: stanje po kanalu, pogoršanje šalje ponovno, zagrijavanje 5 min nakon starta, „riješeno“ tek nakon 5 min nestanka, potpis `X-Spaas-Timestamp` + HMAC nad `ts.body`, SMTP vezan za provjerenu IP s provjerom imena certifikata, `allowHosts` nikad loopback/metadata.
- Logovi uživo: filter teksta i na serveru (s odgodom), prava svakih 10 s, `timeout -k` i gašenje cijele sesije na nodeu.
- Pragovi po nodeu spremaju se kao stvarna nadjačanja (null = globalno).

## Rezultati verifikacije
- Unit 2217/0, NodeImageIT 9/9, MonitoringE2EIT 7/7, UsersRbacE2EIT 9/9, UpgradeMoveE2EIT 9/9, ServiceLifecycleE2EIT 9/9, BackupE2EIT 2/2, MultiNodeE2EIT 1/1, vitest 467/467, svelte-check 0/0. Native image nije izgrađen.
