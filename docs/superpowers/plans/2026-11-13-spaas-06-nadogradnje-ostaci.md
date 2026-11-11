# Plan 6: odluke i odgođene stavke

Izvučeno iz SDD ledgera pri završetku plana 6 (grana feat/plan-6-nadogradnje). Ulaz za planove 7–9.

## Treba provjeriti na pravim serverima
- Nadogradnja s privatnim registryjem (ghcr, vlastiti registry s lozinkom) i Docker Hub rate limit.
- Postgres major nadogradnja na pravom Hetzner Ubuntu/Rocky nodeu (perl/python3 rename, mountinfo, LVM/ext4).
- Premještanje servisa između dva prava noda preko S3 cilja s ključem samo za čitanje (`secrets/backup-reader.age`) i pravim prefiksima po nodeu.
- Drift Caddyfilea na preuzetom edgeu s korisnikovom postojećom konfiguracijom.

## Odgođeno
- **Plan 7:** ResticMaintenance (forget/prune) i dalje stavlja `backup-admin.age` u privremeni direktorij na edgeu — krši pravilo „admin vjerodajnice backupa nikad na nodeovima“ (Task 15 plana 7).
- **Plan 7:** RBAC na svim novim endpointima (registryji, nadogradnje, povratak, premještanje i razrješenje, drift za sve vrste, čuvani direktoriji, ključ samo za čitanje).
- SFTP cilj nema poseban ključ samo za čitanje; premještanje i kopija koriste ključ ciljnog noda.
- E2E ne dokazuje da je ključ samo za čitanje stvarno bez prava brisanja (rest-server 0.13 nema takav način).
- Novi build pod istim tagom (isti tag, novi digest) ne javlja se kao nadogradnja.
- `pg_dumpall` radi binarnom datotekom stare glavne verzije (upstream preporučuje noviju).
- mountinfo dekodira samo `\040`; nazivi su ionako ograničeni na `[A-Za-z0-9_.-]`.
- V19/V24 nemaju backfill postojećih redova (samo razvojne baze).
- MovePins se drže u memoriji i grade se pri pokretanju prije bilo koje primjene Caddyja; vraćanje u CaddyTakeoveru piše Caddyfile mimo CaddyAppliera.
- Dok je premještanje u stanju `target-down-pending`, servis radi na oba noda dok watcher ne primijeni Caddy (pažnja to kaže).
- Na nodeovima s prihvaćenim odstupanjima pregazivanje traži ponovno renderiranu skriptu profila (spremanje profila).
- Sažeta povijest na Pregledu prikazuje 422 umjesto dijaloga potvrde (Caddy nije primijenjen, `.env` nedostaje).
- Provjera drifta: provjera noda koristi jedan `ls` po nodeu svakih 5 min za ostatke skripti.
- Gumb „Vrati na stanje prije“ vidi se i kad povratak nije moguć (razlog se vidi u dijalogu).

## Odluke i prihvaćena odstupanja
- Lakši postupak: zaseban review za rizične zadatke (5, 6, 8, 9, 11, 12), grupni A (1–4) i B (7, 10), završni review u tri dijela.
- Nadogradnja: vraća stari image po ID-u (`--pull never`); vraćanje podataka iz snimke samo kad je servis prije bio zdrav, a stari image ponovno pokrenut nije zdrav. Servis koji nije usklađen (drift, „Samo commitaj“, primjena na čekanju) se ne nadograđuje.
- HTTPS provjera ima početno stanje; nedostupan edge daje samo upozorenje.
- Postgres major: ostali kontejneri se zaustavljaju prije dumpa; stari direktorij samo preimenovanjem (inode prije i poslije, bez kopiranja), čuva se 7 dana; md5 lozinke za 14+ se odbijaju; trajni zapis prije premještanja i trajni čuvar servisa (`ServiceBusy.persistentGuard`, `.spaas-hold`).
- Ključ samo za čitanje za dohvat na drugom nodeu: `secrets/backup-reader.age` (ne `secrets/backup/reader.age`, zbog sudara s nodeom imena `reader`); bez prelaska na admin vjerodajnice.
- Premještanje: nepoznat ishod pusha → trajni čuvar, prikvačena Caddy ruta (MovePins), razrješenje povratkom ili čišćenjem cilja, ručno razrješenje „Riješeno ručno…“.
- Start/Stop/Restart poštuju zauzetost servisa.
- Drift noda: `keys`, `selinux`, `spaas_dirs`, `wireguard`, `repos`, `bootstrap` i sigurnosne stavke `system` mogu se samo pregaziti; host ključ nikad nije drift; prihvaćene stavke primjena profila poštuje.
- Drift Caddyja: prihvaća se samo ručni dio i `conf/*`; privatni ključevi i datoteke koje nisu Caddy konfiguracija prikazuju se samo kao hash i ne idu u git.
- Upozorenja nose vrstu (`Attention(kind, severity, message)`).
- IT testovi u failsafeu svaki u svom JVM-u (`reuseForks=false`) zbog sudara Quarkus classloadera i MINA SSHD EdDSA.

## Rezultati verifikacije
- Unit 1559/0, UpgradeMoveE2EIT 9/9, ServiceLifecycleE2EIT 9/9, MultiNodeE2EIT 1/1, vitest 287/287, svelte-check 0/0.
