# Plan 13: nazivi, /apps i nova dokumentacija — ostaci

## Odluke korisnika
- edge → gateway, ostali serveri → worker, controller ostaje; mreža `spaas-network`; sve pod `/apps` (`/apps/spaas`, `/apps/<servis>`, `/apps/caddy`).
- Dokumentacija: arhitektura s dijagramima na početku, priča „kreni s jednim serverom pa rasti“, primjeri od jednostavnog prema složenom, bez cijena (Hetzner/netcup samo kao preporuka na kraju), Caddy prilagodba, održavanje, role i prava.

## Moje odluke
- Stabilni ključevi ostaju (`edgeNode`, `allowServicesOnEdge`, `--edge-*`, kodovi grešaka, `deploy/edge/`) — bez migracije formata repoa.
- Mreža: novi ključ `gatewayNetwork` (`edge` | `spaas-network`), bez njega `edge`; postojeći klasteri se ne migriraju (Docker ne može preimenovati mrežu bez prekida); predlošci se pri stvaranju prilagode mreži klastera.
- Starije instalacije ostaju u `/opt/spaas` i `/services`; `SPAAS_NETWORK`, `SPAAS_SELF_COMPOSE_DIR`.
- Rezervirana imena servisa `spaas` i `caddy` (stvaranje, preuzimanje, pretvorba).

## Otvoreno
- GUI poruke o mreži govore `spaas-network` i na starim klasterima (poruka servera navodi stvarno ime).
- Nema alata za migraciju starog klastera na `spaas-network` i `/apps`.

## Verifikacija
Unit 2677/0, vitest 625/625, svelte-check 0/0, i18n 12/12, site 93/93, Lighthouse 1,00, InstallUpgradeE2EIT 7/7, SingleNodeE2EIT 1/1, CertDeliveryE2EIT 1/1, CatalogTemplateE2EIT (lldap, vaultwarden) 2/2.
