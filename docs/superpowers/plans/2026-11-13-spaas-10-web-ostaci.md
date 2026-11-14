# Plan 10: odluke i odgođene stavke

Grana feat/plan-10-web, spojena u main. Stranica je spremna, ali NIJE objavljena.

## Objava (radi korisnik)
Redoslijed iz `docs/guide/release.md`: repo javno → prvi release (`SPAAS_FIRST_RELEASE=true`, pa maknuti) → GHCR paketi javni → `SPAAS_PAGES_ENABLED=true` i Pages izvor „GitHub Actions“ → ručno pokrenuti `site.yml` ili tag `v*`.

## Prije objave provjeriti
- Cijene u `site/src/data/pricing.yml` (provjereno 2026-11-14): netcup cijena izvedena iz €9,50 s PDV-om, ugovor 12 mjeseci — provjeriti u pregledniku.
- Usporedba (`site/src/data/compare.yml`, provjereno 2026-11-14): test upozorava nakon 30 dana, pada nakon 180.
- Lighthouse na CI-ju (medijan 3 runa); mobilne performanse 0,99–1,00.
- Pregled screenshotova ako se GUI promijeni: `dev/demo/up.sh` → `site/scripts/screenshots.mjs` → `dev/demo/down.sh`.

## Odgođeno
- Kratki video (`deploy.webm`/`deploy.mp4`) nije ugrađen ni na jednu stranicu (samo GIF u README-u i press kit).
- Hrvatske poruke sa servera ostaju u koracima backupa/nadogradnje i u zaglavljima datoteka koje skripta pripreme piše na nodeove (namjerno, mijenjanje bi prepisalo konfiguraciju).
- Demo korisnica ana ima TOTP, pa se kao ona ne može prijaviti (README dema).
- Lokalni Lighthouse treba `CHROME_PATH` ako Playwrightov Chromium nije instaliran.

## Odluke
- Korisnik: SPAAS = simple PaaS; slogan i podnaslov; logo B (zvijezda); naslovnica C; slavus.github.io/spaas; Apache-2.0; autor samo @slavus; objava tek kad korisnik pregleda i sam pokrene.
- Moje: Astro + Starlight; `docs/guide` jedini izvor uputa; objava samo na `v*` tag i ručno; demo klaster na E2E infrastrukturi s povijesti punjenom testnim kodom; GUI prevodi ugrađene uloge, profile i predložak po id-u.

## Usput popravljeno u proizvodu
- Commitovi lokalno ispred remotea (npr. prekinut prvi push nakon setupa) sada se sami pošalju; gašenje čeka git operaciju do 40 s.
- Prijevod ugrađenih uloga, profila i predloška garage; komentari skripte pripreme na engleskom; stil polja email/url/search; „CPU“ umjesto „? cores“.

## Verifikacija
Site 85/85, build 41 stranica, copy-lint OK, Lighthouse ≥ 0,98 (medijan 3 runa), GUI vitest 620/620, svelte-check 0/0, Java unit 2578/0.
