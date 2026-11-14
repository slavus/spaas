# spaas: isporuka certifikata iz Caddyja aplikacijama — dizajn

Datum: 2026-11-14. Ulaz za plan 12 (nakon plana 11).

## Namjera

Neke aplikacije same rade TLS i ne mogu iza Caddyja kao HTTP servis ni kroz L4 rutu s TLS terminacijom: OpenLDAP
(LDAPS 636, StartTLS na 389), mail serveri (SMTP 465/587 sa STARTTLS-om, IMAP 993), MQTT, baze s TLS-om. Danas im
korisnik certifikat nabavlja i obnavlja ručno. Želimo da Caddy ostane jedino mjesto koje preko ACME-a dohvaća i
obnavlja certifikate, a spaas ih dostavlja aplikacijama koje ih traže, gdje god na klasteru rade.

Kad aplikacija može primati nešifrirani promet, L4 ruta s TLS terminacijom u Caddyju i dalje je bolji izbor — ova
mogućnost je za slučajeve kad aplikacija mora sama držati certifikat (STARTTLS, klijenti koji provjeravaju
certifikat izravno, passthrough).

## Ciljevi

1. Servis u `compose.yml` deklarira da treba certifikat (labele na kontejneru), s imenom, formatom, putanjom i
   naredbom za ponovno učitavanje.
2. Caddy dohvaća i obnavlja certifikat za to ime iako nema HTTP rutu (HTTP-01 na edgeu; DNS-01 kad je postavljen DNS
   provider, obavezno za wildcard).
3. spaas kopira certifikat i ključ na node servisa (SSH kroz wg0), u direktorij servisa, s ispravnim vlasnikom i
   pravima, prije prvog pokretanja servisa i nakon svake obnove.
4. Nakon obnove: pokreće se naredba za ponovno učitavanje ako postoji, inače se restarta taj kontejner (odluka
   korisnika: „reload, inače restart“).
5. Stanje u GUI-ju: na servisu (ime, istek, zadnja isporuka, greška) i u postojećim upozorenjima (istek < 14 dana,
   neuspjela isporuka, neuspio reload/restart).
6. Predlošci kataloga mogu koristiti ovu mogućnost (npr. lldap s LDAPS-om bez L4 terminacije, budući mail predlošci).

## Ne-ciljevi

- Vlastiti ACME klijent u kontroleru ili na nodeovima; certifikate dohvaća samo Caddy.
- Certifikati za imena koja servis ne posjeduje; privatni CA osim Caddyjevog `tls internal` (demo/test).
- Klijentski (mTLS) certifikati i distribucija CA za klijente.
- Simbolički linkovi (servis je često na drugom nodeu; uvijek kopija).

## Anti-ciljevi

- Privatni ključ u gitu, u backupu servisa, u logu, u odgovoru API-ja ili u argumentima procesa.
- Predložak iz kataloga koji može tražiti certifikat za tuđu domenu.
- Isporuka koja ostavi aplikaciju s neispravnim ili djelomično zapisanim certifikatom (uvijek atomski: privremena
  datoteka pa preimenovanje, ključ i certifikat zajedno).
- Restart aplikacije bez potrebe (samo kad se sadržaj stvarno promijenio).

## Odluke

- **Korisnik:** nakon obnove reload ako je zadana naredba, inače restart kontejnera.
- **Moje:**
  - Imena: servis smije tražiti samo svoju domenu (`domain` iz `app.yml`) i imena svojih L4 ruta; ništa drugo
    (provjera pri spremanju servisa, i za predloške iz kataloga).
  - Formati: `pem` (certifikat s lancem + ključ odvojeno: `fullchain.pem`, `privkey.pem`), `combined` (jedan PEM s
    ključem i lancem), `pkcs12` (s lozinkom iz tajne servisa).
  - Mjesto: `<servis>/_data/certs/<ime>/`, montira ga sam servis kao običan bind mount; vlasnik iz postojeće labele
    `spaas.owner`, prava 0600 za ključ, 0644 za certifikat; direktorij `certs` isključen iz backupa servisa.
  - Izvor na edgeu: Caddyjev storage (`/services/caddy/_data/data/caddy/certificates/...`), čita ga kontroler preko
    SSH-a na edgeu (isti put kao ostale edge operacije); ništa se ne izlaže preko Caddy admin API-ja izvan localhosta.
  - Otkrivanje obnove: periodička provjera (npr. svakih 10 min) sažetka certifikata na edgeu u odnosu na zadnji
    isporučeni + isporuka nakon promjene Caddyfilea; bez praćenja Caddyjevih događaja.
  - Reload naredba: isti oblik kao hookovi uz backup (`docker compose exec -T [-u user] <kontejner> <argv>`), iste
    provjere za predloške iz kataloga.

### Dodatne odluke nakon provjere dizajna (moje)

- **Mount i prva isporuka:** bind mount `./_data/certs/<ime>:<putanja u kontejneru>` piše predložak ili korisnik;
  spaas ga ne ubacuje, ali validator provjerava da kontejner s labelom stvarno montira svoj `_data/certs/<ime>`.
  Prvi deploy servisa čeka certifikat (korak posla „čekam certifikat“, najviše 10 min); ako ga nema, posao pada s
  jasnom porukom (DNS ne pokazuje na edge, provider, rate limit) i servis se ne pokreće bez certifikata.
- **PKCS12:** gradi ga kontroler u Javi i kopira gotovu datoteku; lozinka je tajna servisa `TLS_P12_PASSWORD`
  (generira je spaas pri prvom traženju pkcs12 formata), aplikacija je čita iz `.env`. Nikad `openssl … pass:` na nodeu.
- **Imena:** servis može tražiti više imena; dopušteno: njegova domena, njezine poddomene, imena njegovih L4 ruta;
  wildcard `*.<domena servisa>` samo kad je postavljen DNS provider. Više servisa smije dijeliti isto ime; Caddy ga
  traži dok ga treba barem jedan servis.
- **„Sadržaj se promijenio“:** zadnji isporučeni sažetak po (servis, ime, node) čuva se u bazi kontrolera; pri
  provjeri se uspoređuje i sažetak datoteke na nodeu — ako se razlikuje od Caddyjeva, ponovna isporuka; reload/restart
  samo ako se promijenio sadržaj koji aplikacija koristi (ne nakon restarta kontrolera ili premještanja s istim
  certifikatom; nakon premještanja i restorea isporuka je obavezna jer `certs` nije u backupu).
- **Swarm:** u spaasu je Swarm samo mreža; servisi su i dalje compose po nodeu, pa nema posebne logike za replike.
- **Uklanjanje:** kad labela nestane ili se servis obriše, spaas briše `_data/certs/<ime>` na nodeu, a ime iz
  Caddyfilea tek kad ga nijedan servis više ne traži. Restore servisa pokreće ponovnu isporuku.
- **Edge i izvor:** servis na edgeu koristi isti put (NodeExecutor edgea). Certifikat se traži po imenu u Caddyjevom
  storageu kroz sve issuere; bira se onaj koji Caddy trenutno poslužuje — najkasniji `notAfter` među važećima, ACME
  ispred `tls internal` (internal samo kad je klaster na `tls internal`).

## Ograničenja

- Pravila postojećih planova: NodeOps → RepoLock, nikad mrežni I/O pod RepoLockom; strogi host ključevi; prava i
  `@Requires` na svakom novom endpointu; view-as samo čitanje; 12 jezika u GUI-ju.
- Caddyfile: ime bez HTTP rute dobiva blok koji samo traži certifikat (npr. globalna `automate` lista ili ekvivalent
  provjeren u dokumentaciji Caddyja 2.11 kroz ctx7).
- Mora raditi na WireGuard i Swarm mreži i na preuzetim (adopted) nodeovima, bez diranja tuđih kontejnera.

## Prepušteno graditelju

- Točna imena labela (prijedlog: `spaas.tls.name`, `spaas.tls.format`, `spaas.tls.dir`, `spaas.tls.reload`), uz
  zapis u `docs/guide/templates.md` i `repo-format.md`.
- Raspored provjere i ponovnih pokušaja, izgled stanja u GUI-ju.
- E2E: demo klaster s `tls internal`, servis na drugom nodeu dobiva certifikat, simulirana obnova (promjena
  certifikata na edgeu) vodi do ponovne isporuke i reloada/restarta.
