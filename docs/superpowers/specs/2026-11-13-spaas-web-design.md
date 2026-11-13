# spaas: web stranica, korisničke upute i promo materijali — dizajn

Datum: 2026-11-13. Ulaz za plan 10 (radi se nakon spajanja plana 9, prije nacrta kataloga nextcloud/gitea/opencloud).

## Namjera

spaas treba javno lice: stranicu na GitHub Pages koja u pola minute objasni čemu alat služi, pokaže kako izgleda i
da naredbu za instalaciju, te potpune korisničke upute sa screenshotovima. Uz to logo i promo materijali da projekt
izgleda profesionalno. Stranica mora izgledati kao sam alat (isti vizualni identitet kao GUI), djelovati kao da ju je
napravio čovjek koji je alat napravio za sebe, i biti tehnički besprijekorna (Lighthouse 98–100, dobar SEO).

## Publika i poruka

- Self-hosteri, mala i srednja poduzeća i firme s nekoliko manjih aplikacija.
- Obećanje: radi na malim, jeftinim VPS-ovima (Hetzner, netcup i slični); kreneš s jednim serverom, dodaš još kad
  zatreba. Bez Kubernetesa, a s domenama/TLS-om, backupom, nadogradnjama, korisnicima i pravima.
- Ton: ozbiljan ali opušten. Konkretno, kratke rečenice, „we“ kao autor. Bez marketinških fraza.
- Ime: SPAAS = **simple PaaS**. „Kubernetes za siromašne“ (engl. „Kubernetes for the frugal“) se spominje samo kao
  nadimak iz kojeg je projekt krenuo (FAQ „Why the name?“), nikad u naslovu.
- Slogan (glavni naslov): **A cluster for people who'd rather not run a cluster.**
- Podnaslov: **Compose in git. Running on servers you can afford.**
- Jezik stranice i uputa: engleski.

## Ciljevi

1. Naslovnica (raspored C, vidi dolje) s porukom, instalacijom, „prednjom pločom“ primjernog klastera s cijenama,
   screenshotovima glavnih mogućnosti, usporedbom, FAQ-om.
2. Potpune korisničke upute (help) sa screenshotovima: od instalacije i prvog servisa do backupa, nadogradnji,
   korisnika, metrika, mreže (WireGuard/Swarm), agenta, ručnog rada.
3. Primjeri (walkthrough): npr. garage, web aplikacija s domenom, backup i restore, dodavanje noda, preuzimanje
   postojećeg servera — s procjenom troška.
4. Reference: parametri `install.sh`, `spaas init`, format repoa (`cluster.yml`, `nodes/*.yml`, `app.yml`),
   konfiguracija, kodovi grešaka/izlazni kodovi.
5. Usporedba s Kubernetesom, Coolifyjem, Dokployem, Dokkuom, CapRoverom i Portainerom — iskrena (gdje je drugi alat
   bolji, piše), značajke provjerene na njihovim stranicama u vrijeme pisanja, s datumom provjere.
6. Logo, favicon i ikone, social kartice, press kit (vidi dolje).
7. Lighthouse 98–100 u sve četiri kategorije (Performance, Accessibility, Best Practices, SEO), provjereno u CI-ju;
   build pada ispod 98.
8. SEO: meta opisi po stranici, Open Graph i Twitter kartice, sitemap, robots.txt, canonical, strukturirani podaci
   (`SoftwareApplication`, `BreadcrumbList` u uputama), semantički naslovi, smislen `alt`.
9. Objava na `https://slavus.github.io/spaas/` kroz GitHub Actions; kasniji prelazak na vlastitu domenu = promjena
   jedne postavke (`site`/`base`) i datoteka `CNAME`.

## Ne-ciljevi

- Nema bloga, newslettera, analitike, kolačića ni bannera za privolu (zato i nema praćenja).
- Nema prijevoda stranice (samo engleski) u ovom planu.
- Nema objave na Redditu/HN/Product Huntu — samo se pripreme tekstovi za kasnije.
- Nema vlastite domene sada.
- Ne mijenja se sam GUI (osim favicona/ikone, vidi dolje).

## Anti-ciljevi (neuspjeh i ako „radi“)

- Izgleda kao generička AI/SaaS predložak stranica: ljubičasto-plavi gradijenti, glassmorphism, mutne „blob“
  pozadine, emoji natuknice, ikone u obojenim krugovima, mreža „tri značajke s ikonom“, ilustracije ljudi,
  pretjerane animacije na scroll, fraze „seamless / effortless / supercharge / unleash / empower / next-gen“,
  em-crtice na svakom koraku, „It's not X, it's Y“ konstrukcije.
- Netočne tvrdnje: usporedba s krivim/zastarjelim podacima o drugim alatima, izmišljene cijene, naredbe/parametri koji
  ne postoje u kodu, screenshotovi koji ne odgovaraju trenutnom GUI-ju.
- Teška stranica (velik JS, web fontovi s CDN-a, neoptimizirane slike) koja ne dosegne Lighthouse 98.
- Screenshotovi s tvojih stvarnih podataka ili dev stacka.

## Vizualni identitet (odlučeno s korisnikom)

- **Logo B „zvijezda“:** narančasti kvadrat (edge) u sredini, tri manja tamna kvadrata (nodeovi) povezana linijama.
  Uz znak riječ „spaas“ (Barlow Condensed 700) i ispod „simple PaaS“ (JetBrains Mono, velika slova, razmak).
  Varijante: svijetla, tamna, jednobojna (crna/bijela), samo znak; favicon pojednostavljen za 16 px (prvi nacrt u
  `.superpowers/brainstorm/…/logo.html`, opcija B — graditelj ga dorađuje, ne mijenja koncept).
- **Boje i fontovi iz GUI-ja** (`controller/src/main/webui/src/lib/styles/tokens.css`): podloga `#dde1e5`, bijela
  `#fbfcfd`, tinta `#1b232d`, prigušeno `#66717e`, rub `#c9cfd6`, narančasta `#ff5b1f` (samo akcent i „živo“), ok
  `#1f9d6b`, ekran `#16202b`/`#2c3b4c`, tekst ekrana `#d5dee7`/`#7d8fa3`. Fontovi Barlow Condensed (naslovi) i
  JetBrains Mono (tekst), samohostani (subset, `woff2`, `font-display: swap`).
- Stil komponenti kao u GUI-ju: kućišta s LED-icama, tamni „ekrani“ za terminal i kod, tanki rubovi, mali radijusi.
- Tamni način prati sustav (`prefers-color-scheme`), s ručnim prekidačem.
- Favicon GUI-ja (sada zadani Svelte logo) zamjenjuje se novim faviconom — jedina izmjena u GUI-ju.

## Naslovnica (raspored C)

1. Navigacija: logo, Docs, Examples, Compare, Reference, GitHub (sa zvjezdicama ako se mogu dohvatiti u buildu bez
   klijentskog JS-a).
2. Lijevo: slogan, podnaslov, instalacijska naredba
   `curl -fsSL https://github.com/slavus/spaas/releases/latest/download/install.sh | sh` u tamnom „terminalu“ s
   gumbom za kopiranje, gumbi „Get started“ i „Compare“.
   Desno: „prednja ploča“ primjernog klastera — edge i dva noda kao kućišta s LED-icama, što radi na kojem i stvarna
   mjesečna cijena (Hetzner/netcup, provjerena pri pisanju, s datumom i poveznicom na izvor).
3. Screenshotovi glavnih mogućnosti (topologija, servis i deploy, backup, nadogradnje, korisnici i prava, metrike,
   Swarm), svaki s jednom-dvije rečenice.
4. „How it works“: git repo → kontroler → nodeovi preko WireGuarda (jednostavan dijagram u stilu GUI topologije).
5. Usporedba (tablica), FAQ (uključujući „Why the name?“), podnožje (licenca, GitHub, press kit).

## Upute (help) i reference

- Izvor: `docs/guide/*.md` u repou ostaje jedini izvor; stranica ih čita pri buildu. Proširuju se do potpunog
  korisničkog helpa (novi vodiči za svakodnevni rad u GUI-ju: prvi servis, domene i rute, backup i restore,
  korisnici i prava, metrike i obavijesti, logovi, nadogradnje servisa, preuzimanje servera, Ctrl+K).
- `DocsConsistencyTest` i dalje vrijedi; poveznice iz koda (`docs/guide/...#sidro`) i dalje moraju postojati.
- Svaki vodič ima screenshotove ključnih koraka.

## Screenshotovi

- Generira ih skripta (headless Playwright, vlastiti preglednik — nikad dijeljeni MCP preglednik) nad zasebnim demo
  klasterom s izmišljenim, uvjerljivim podacima (npr. firma „Northwind“: web, API, postgres, garage, nekoliko
  korisnika, povijest backupa i metrika). Nikad nad korisnikovim dev stackom (`spaas-dev`) ni stvarnim podacima.
- Svijetla i tamna varijanta gdje ima smisla; fiksne dimenzije; izlaz AVIF/WebP + PNG za press kit.
- Skripta se može ponovno pokrenuti kad se GUI promijeni; screenshotovi se commitaju (nema builda klastera u CI-ju
  stranice).

## Promo materijali (press kit)

- Logo paket (SVG + PNG u više veličina, svijetli/tamni/jednobojni), favicon i ikone (`favicon.svg`, 32/16 ICO/PNG,
  `apple-touch-icon`, manifest ikone).
- Social kartica 1200×630 (stranica) i GitHub social preview 1280×640; banner za README.
- README: zaglavlje s logom, sloganom, badgeovima (release, licenca, CI) i screenshotom.
- Press kit stranica: kratki (1 rečenica) i dugi (1 odlomak) opis, činjenice, boje i fontovi, preuzimanje paketa.
- Pripremljeni tekstovi objava za kasnije (Show HN, r/selfhosted, LinkedIn, Product Hunt) u repou, ne objavljuju se.
- Kratki animirani prikaz (WebM/MP4, bez zvuka, < 1 MB; GIF fallback samo za README) jednog toka u GUI-ju, npr.
  deploy servisa.

## Ograničenja

- GitHub Pages, statički sadržaj, deploy kroz GitHub Actions (akcije vezane na SHA, kao release workflow).
- Lighthouse 98+ u CI-ju (npr. Lighthouse CI nad izgrađenom stranicom); slike s točnim dimenzijama, lazy loading
  ispod pregiba, minimalno klijentskog JS-a, bez vanjskih resursa (fontovi, skripte) — sve s iste domene.
- Pristupačnost: kontrast AA i u tamnom načinu, navigacija tipkovnicom, `alt` tekstovi.
- Cijene i usporedba nose datum provjere; ne tvrdi se ništa što nije provjereno.

## Licenca, objava i autor (odlučio korisnik)

- **Licenca: Apache-2.0.** Dodaje se `LICENSE` (i `NOTICE` ako treba) u korijen repoa; licenca se navodi u
  podnožju, README badgeu, press kitu, `SoftwareApplication.license` i usporedbi.
- **Objava:** sve se pripremi (stranica, Pages workflow, release), ali repo postaje javan i prvi release izlazi tek
  kad korisnik pregleda gotovu stranicu i sam to pokrene. Do tada se stranica gradi i pregledava lokalno (i kao
  artefakt CI-ja); Pages deploy ne smije se aktivirati sam. Postupak objave (redoslijed: repo javno → prvi release
  s `SPAAS_FIRST_RELEASE` → Pages → maknuti varijablu) ide u `docs/guide/release.md` i ostatke.
- **Autor i kontakt:** samo GitHub `@slavus`; bez osobnog imena i e-maila. Kontakt kroz GitHub issues/discussions.

## Kada se stranica objavljuje i koje upute prikazuje (moj poziv)

- Stranica se gradi i objavljuje na `v*` tag (iz uputa tog taga) i ručno (`workflow_dispatch`), ne na svaki push na
  `main`. Tako upute uvijek odgovaraju verziji koju instalacijska naredba instalira. Nema verzioniranih uputa
  (samo zadnji release); stranica u podnožju navodi verziju uputa.
- CI na `main` samo gradi stranicu i vrti Lighthouse (bez objave).

## Demo klaster za screenshotove (moj poziv)

- Pravi kontroler i pravi GUI (bez mockanog API-ja), na infrastrukturi postojećih E2E testova (dind edge + 2 noda,
  WireGuard; Swarm za svoje screenshotove).
- Povijest (metrike 30 dana, backupi, audit, obavijesti) puni se skriptom koja piše izravno u `metrics.db`,
  stanje kontrolera i demo restic repo — isključivo testni/dev kod (npr. pod `dev/` ili `src/test`), ne produkcijski
  kod kontrolera. GUI se ne mijenja (osim favicona).
- Pokreće se reproducibilno jednom naredbom na developerskom stroju (ne u CI-ju stranice); izlaz se commita.

## Odluke prepuštene graditelju

- Generator stranice (prijedlog: Astro + Starlight za upute, prilagođena tema; prihvatljiva je i druga opcija koja
  postiže iste ciljeve s manje JS-a).
- Točan raspored i sadržaj uputa, primjera i referenci, unutar gornjih granica.
- Demo podaci i scenarij screenshotova.
- Dorada logotipa unutar koncepta B.

## Pozivi koje sam napravio ja (ne korisnik)

- Redoslijed: plan 10 nakon spajanja plana 9, prije nacrta kataloga.
- `docs/guide` kao jedini izvor uputa; stranica ih čita pri buildu.
- Instalacijska naredba preko GitHub release poveznice (`releases/latest/download/install.sh`).
- Nema analitike ni kolačića.
- Press kit sadržaj i pripremljeni tekstovi objava.
- Zamjena favicona u GUI-ju.
- Objava stranice na `v*` tag + ručno, bez verzioniranih uputa.
- Demo klaster na E2E infrastrukturi s povijesti punjenom testnom skriptom.
