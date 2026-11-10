# Plan 5: odluke i odgođene stavke

Izvučeno iz SDD ledgera pri završetku plana 5 (grana feat/plan-5-servisi). Ulaz za planove 6–9 (vidi 2026-11-11-spaas-plan-5-9-roadmap.md).

## Treba provjeriti na pravim serverima
- Vlastite domene i wildcard preko pravog Hetzner DNS-01 i ACME-a (u e2e je `tls internal`).
- Preuzeti Caddy s postojećom konfiguracijom: uređivanje ručnog dijela i pretvaranje blokova na stvarnom Caddyfileu korisnika.
- Vanjski WireGuard peer s pravim uređajem izvan klastera (u e2e je dind kontejner).
- L4 (caddy-l4 v0.1.2, `spaas/caddy:0.5.0`) na pravom edgeu iza firewalld/nftables vatrozida.

## Odgođeno
- Nacrti kataloga nextcloud, gitea, opencloud: slažu se na kraju (odluka korisnika). Gitea `postInstall` šalje lozinku kroz argv u kontejneru; ostaje nacrt dok se ne nađe način bez argv-a (test brani promociju u stabilno).
- Hookovi predložaka iz kataloga: dopušten samo oblik `docker compose exec -T [-u user] <kontejner> argv…`; predlošci kojima treba ljuska moraju se prepisati ili postati vlastiti (bez `.source.yml`).
- Novi servis na nodeu gdje postoji neprazan `<base>/<svc>/_data` se odbija; ponovna upotreba podataka traži ručno premještanje.
- Kontroler na edgeu s politikom `deny` sam commita `l4Allow` nakon pusha i prepisuje ručno gurnutu vrijednost.
- `ionice` nema u node imageu (renice se primjenjuje).
- Pregled uvoza `.env` pokriven samo vitestom (E2E provjerava poslužiteljsku stranu).
- `Spaas-Source` trailer se može krivotvoriti; služi samo za prikaz u Povijesti.
- PUT `/api/services/{n}` bez `create` i dalje može stvoriti servis bez provjera čarobnjaka (namjerno, za git-tok).
- Pregazivanje drifta renderira Caddyfile iz gita (kao watcher), ne primjenjuje točne commitane bajtove.
- `EdgeCaddyState` i memorija neuspjelih portova su u RAM-u (gube se restartom kontrolera).
- Watcher drži RepoLock za vrijeme rekreiranja Caddyja (do ~4 min blokade GUI spremanja).
- Prikaz tajne uz pravo, timovi, RBAC na svim novim endpointima (catalog, caddy manual, routes, webhook): plan 7.
- Nadogradnje, premještanje, drift za `.env`/Caddyfile/nodeove: plan 6. Metrike i veličine na disku: plan 8.

## Odluke i prihvaćena odstupanja
- Vlastite domene izvan bazne su dopuštene uz DNS upozorenje (vlastiti site blokovi, HTTP-01).
- Lakši postupak: zasebni review samo za rizične zadatke (2, 3b, 10, 11, 11b, 12), grupni za 1, 3, 4–9; završni review u tri dijela (edge, backend, frontend).
- Ugrađeni predlošci samo garage i openldap; katalog s interneta (HTTPS, zakucan commit, nacrti blokirani).
- L4: Caddy image bez L4 ne blokira HTTP; L4 slušatelji se ispuštaju pri primjeni uz pažnju `caddy-no-l4`; nove L4 rute na starom imageu se odbijaju (`L4_IMAGE_OUTDATED`).
- Čuvar L4 slušatelja (`L4_LISTENER_LOST`) odbija svaku GUI izmjenu koja bi tiho ugasila tuđi L4 slušatelj.
- „Samo commitaj“ ne mijenja vatrozid edgea dok se Caddy ne primijeni.
- Uređivanje bloka ručnog Caddyfilea veže se uz sha256 bloka (`BLOCK_CHANGED`).
- Provjera Caddyfilea je tipizirana (VALID/INVALID/UNAVAILABLE); nedostupan Caddy daje 503, ne „neispravna konfiguracija“.
- Zakazana provjera backupa bez lokalne snimke se preskače uz upozorenje (`verify-skipped`).

## Rezultati verifikacije
- Unit 1238/0, ServiceLifecycleE2EIT 9/9, BuiltinTemplatesIT 2/2, CaddyImageIT 3/3, vitest 224/224, svelte-check 0/0.
