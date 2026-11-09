# spaas: plan za ostatak (planovi 5–9)

Nastalo iz usporedbe odobrenog mockupa (`.superpowers/brainstorm/430703-1794145662/content/prototip-v2.html`) i specifikacije (`docs/superpowers/specs/2026-11-08-spaas-design.md`) sa stanjem nakon planova 1–3 i s planom 4. Brojevi `#N` odgovaraju stavkama te usporedbe.

Ovo je raspored svega što fali. Svaki plan dobiva puni implementacijski dokument (zadaci, sučelja, testovi) kad krene, kao planovi 1–4. Ništa iz mockupa ni specifikacije nije izostavljeno. Stavke koje su prirodno pripadale nodeovima dodane su u plan 4 (Taskovi 6, 8, 9, 11 i novi Task 14).

**Redoslijed:** 4 → 5 → 6 → 7 → 8 → 9. Prvo ide ono što koristiš svaki dan na svojim serverima, a to je rad sa servisima u GUI-ju. Zatim nadogradnje, pa korisnici, nadzor, i na kraju agent, Swarm, prijevodi i instalacija.

**Promjena numeracije u odnosu na raniji plan:** dosadašnji „plan 5“ (nadogradnje) postaje plan 6. Ispred njega je novi plan 5, rad sa servisima u GUI-ju, jer je to najveća skupina funkcija koju nijedan plan nije pokrivao. Korisnici idu na 7, nadzor na 8, a agent, Swarm, i18n i instalacija na 9.

---

## Plan 5: Servisi u GUI-ju do kraja

Cilj: sve što mockup pokazuje na ekranima servisa, osim nadogradnji i premještanja, radi s pravim podacima.

1. **Kartica Postavke servisa** (#53):
   - forma za domenu i izloženi kontejner
   - CPU i memorijski limit po kontejneru (klizači samo za ono što se može mijenjati)
   - sprema se kao commit, s primjenom
2. **Brisanje servisa** (#56):
   - završni backup se čuva 30 dana
   - uklanjaju se kontejneri, Caddy ruta i direktorij u gitu
   - potvrda upisom imena servisa
   - preuzeti servis se samo „otpušta“ (izvorni projekt ostaje)
3. **Predlošci servisa** (#58, #59, spec 7):
   - format predloška: kontejneri, labele, zadani način backupa, hookovi, tajne koje se generiraju
   - galerija u čarobnjaku: gitea, n8n, nextcloud, wordpress, uptime-kuma, garage, postgres, vlastiti compose
   - objašnjenje što alat radi s vlastitim composeom
4. **Čarobnjak za novi servis do kraja** (#60, #62, #63):
   - kvačica „Izloži“ i provjera duplog imena
   - korak Pregled: generirani compose, diff Caddyfilea, koraci backupa i koraci instalacije
   - instalacija po spec 7:
     1. baza prva, čekanje da bude healthy
     2. provjera HTTPS-a
     3. prvi backup
5. **Pregled servisa** (#29, #31, #34–#38):
   - banner za drift s diffom i akcijama „Prihvati u git“ i „Pregazi“
   - banner za neuspjeli backup s porukom greške
   - uloga kontejnera, limiti i strategija
   - isječak Caddy rute iz Caddyfilea
   - stablo „Na disku“ (`/services/<svc>`), bez veličina (veličine dolaze u planu 8)
   - u zaglavlju gumb „Backup sada“ i poveznica na node
6. **Compose kartica** (#39, #41): `app.yml` pokraj editora (samo za čitanje) i opcija „Samo commitaj“ (spec 10).
7. **.env kartica** (#43–#47):
   - „generiraj“ (nasumična vrijednost) i ručna oznaka „tajna“
   - stupac „Promijenjeno“, iz povijesti gita, samo kada, nikad vrijednost
   - zasebno „dodaj tajnu“ i „dodaj varijablu“
   - tekstni način i uvoz iz zalijepljenog `.env`
8. **Popis servisa** (#22, #25–#28):
   - filteri po nodeu i stanju, pretraga po imenu, imageu i domeni, „očisti filter“
   - stupac načina backupa
   - stanja: zaustavljen, backup u tijeku (%), backup nije uspio
   - oznaka vrste baze u stupcu kontejnera, meta i gumb „Novi servis“ u zaglavlju
9. **Povijest** (#95, #97, #98, #17):
   - izvor commita (GUI, git push, drift) i gumb „Otvori servis“
   - poslovi u tijeku na vremenskoj crti
   - akcije za drift u sažetom popisu na Pregledu
10. **Backupi** (#51 dio, #92, #93, #110):
    - stupci snimke „Povod“ (raspored, ručno) i „Način“
    - meta „zadnja 24 h: N uspješnih, M neuspješnih“ i postotak backupa u tijeku
    - redak „generički“ u tablici strategija
    - opcija „isključeno“ za cilj
11. **Webhook za push u repo** (#118, spec 10): uz postojeći polling.

## Plan 6: Nadogradnje, premještanje, drift do kraja

1. **Kartica Nadogradnja** (#49, spec 12):
   - novi tagovi iz registryja
   - odabir kontejnera i taga, kvačica „backup prije“
   - pregled koraka i diff composea, izvršavanje s koracima uživo
   - stanje „nadogradnja u tijeku“
2. **Postgres major verzija** (#49): dump i restore, procjena zastoja, stari direktorij se čuva 7 dana.
3. **Veza backupa i commita** (#50, #51, #96):
   - snimka s povodom „prije nadogradnje“ i verzijom imagea
   - commit bilježi svoj backup
   - u Povijesti akcija „Vrati na stanje prije“
4. **Signal da postoji nova verzija** (#14, #27, #30): oznaka „X dostupan“, gumb „Nadogradi“, filter „ima nadogradnju“ i stavka „N servisa ima noviju verziju“ u pažnji.
5. **Premještanje servisa na drugi node** (#55): popis nodeova sa slobodnim RAM-om i procjena zastoja. Koristi vraćanje kopije na drugi node iz plana 4.
6. **Drift do kraja:** drift i za `.env`, Caddyfile i nodeove, uz isti tok „prihvati ili pregazi“.

## Plan 7: Korisnici, uloge, LDAP, audit, tajne

1. **RBAC jezgra** (spec 15):
   - prava, uloge, opsezi i `cluster/rbac.yml`
   - provjera na svakom endpointu, uključujući backup i vraćanje (ostatak plana 3)
   - samo admin (ostatak plana 4, Task 8; profil je root kod na svakom nodeu): `PUT/DELETE /api/profiles/{ime}`, `PUT /api/nodes/{n}/profiles`, `POST /api/nodes/{n}/profile/apply`, `PUT/DELETE /api/cluster/ssh-keys/{ime}` i `POST /api/nodes/{n}/fail2ban/unban`; zasad svaki prijavljeni korisnik uz zapis u audit
   - samo admin (ostatak plana 4, Task 10): `POST /api/backup/target/probe` otvara SSH vezu s kontrolera na bilo koji host i port iz adrese (SSRF prema internoj mreži kontrolera); uz RBAC i ograničenje na nepromijenjeni cilj ili popis dopuštenih hostova
2. **GUI prema pravima** (#6, #32, #40, #99): skrivena navigacija i gumbi, polja samo za čitanje, napomene „nemaš pravo“, filtrirana povijest i topologija.
3. **Postavke → Korisnici** (#111):
   - tablica: izvor, LDAP grupe, efektivne uloge, MFA, zadnja prijava
   - modal korisnika: lozinka, TOTP, izravne dodjele s opsegom
   - novi lokalni korisnik, „Sinkroniziraj LDAP sada“
4. **Postavke → Uloge i prava** (#112): matrica, ugrađene i zaključane uloge, nova uloga.
5. **Postavke → LDAP** (#113): postavke, interval sinkronizacije, „Testiraj vezu“, „Testiraj korisnika“, mapiranje grupa na uloge i opseg.
6. **Postavke → Audit log** (#114): pregled s filterima po korisniku i akciji.
7. **Prijava** (#9): prepoznavanje LDAP ili lokalnog računa, TOTP, račun `breakglass`.
8. **Kartica Pristup servisa** (#57).
9. **.env:** „prikaži“ tajnu uz pravo i zapis u audit; pisanje tajne bez prava čitanja (#42, #48).
10. **Timovi** (#23, #54, #60): oznaka tima u postavkama servisa i u čarobnjaku, filter po timu.
11. **Početna „Moji servisi“** (#21) za korisnike bez prava na nodeove.
12. **„Prikaži kao“** u izborniku korisnika, s bannerom (#4).
13. **SSH ključevi admina i operatera** (#115):
    - raspoređuju se na sve nodeove, preko ključeva klastera iz plana 4
    - uklanjaju se kad korisnik izgubi ulogu
14. **Postavke → Tajne** (#107, #108, spec 14):
    - popis tajni: putanja u gitu, za koga je šifrirana, gdje se koristi
    - recovery ključevi admina: „dodaj recovery ključ“ ponovno šifrira sve u jednom commitu
    - „rotiraj ključ klastera“

## Plan 8: Nadzor

1. **Prikupljanje metrika** (#117, spec 16):
   - izvori: `/proc` nodeova, `docker stats`, Caddy `/metrics` (`per_host`)
   - SQLite: 24 h u punoj rezoluciji, 90 dana petominutnih prosjeka
   - bez Prometheusa
2. **Stranica Promet** (#2, #100):
   - grafovi req/s i 5xx za 24 h
   - tablica ruta: domena, servis i kontejner, upstream, req/s, p95, 5xx, sparkline za 60 min
   - koliko još vrijedi certifikat
3. **Pregled** (#15, #16, #19, #20):
   - najopterećeniji nodeovi i top 5 domena po prometu
   - req/s na žici prema internetu, mini metrike i crveni okvir na nodeovima u topologiji, certifikat u Caddy kutiji
   - osvježavanje uživo
4. **Servis** (#24, #33, #36, #38): grafovi CPU-a, RAM-a i zahtjeva (p95), potrošnja po kontejneru prema limitu, veličina podataka.
5. **Nodeovi** (#64, #74, #75):
   - mjerači i sparkline, grafovi za 24 h
   - disk po servisu
   - stupci CPU i disk u popisu
6. **Pažnja** (#12): node iznad 75 % CPU-a, RAM-a ili diska. Jedan popis „treba pažnju“ iz svih izvora.
7. **Obavijesti** (#116): SMTP i generički webhook za stavke pažnje.
8. **Logovi uživo** (#52): „prati“ (streaming), filter po kontejneru i tekstu, boje razina.

## Plan 9: Agent, Swarm, prijevodi, instalacija, dorada

1. **Prijevodi** (#5, #8, #103, #123, spec 17):
   - 12 jezika, strojni prijevodi označeni kao „beta“
   - `Intl` za datume i brojeve, RTL za arapski
   - jezik u izborniku korisnika i na prijavi, zadani jezik klastera
2. **Swarm** (#101, spec 8): overlay mreža i prekidač mreže u Postavke → Klaster. Prepisuje composeove i Caddyfile u jednom commitu, a primjenjuje node po node.
3. **Agent način** (#73, #91, spec 4): metrike i događaji uživo preko wg0, izbor u čarobnjaku i LED načina na kućištu noda.
4. **Postavke → Klaster** (#102, #104): bazna domena, git URL, DNS provider, prikaz runtimea (Docker; Podman i k3s isključeni).
5. **Instalacija i vlastita nadogradnja** (#119–#121, spec 17b):
   - instalacija jednom naredbom
   - verzija formata repoa i migracije
   - nadogradnja samog spaasa kroz tok nadogradnje
6. **Dorada sučelja** (#1, #3, #7, #18):
   - paleta naredbi Ctrl+K
   - vrijeme zadnje sinkronizacije u zaglavlju
   - kratke poruke (toast) nakon akcija
   - podnožje topologije (mreža, runtime, edge)
7. **Dokumentacija** (#122): instalacija, ručni rad bez alata, format repoa, pisanje predložaka i profila.
