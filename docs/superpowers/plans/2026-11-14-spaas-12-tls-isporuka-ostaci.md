# Plan 12: odluke i odgođene stavke

Isporuka certifikata iz Caddyja aplikacijama (labele `spaas.tls.*`).

## Odluke
- Korisnik: nakon obnove reload, inače restart.
- Moje: imena samo vlastita (domena, poddomene, L4 SNI; wildcard samo uz DNS-01); kopija (ne link); `.gen-*` + `.live` atomska zamjena; staging izvan mounta, `:ro` mount obavezan, drugi mountovi na `_data/certs` zabranjeni (TLS_CERTS_EXPOSED); PKCS12 gradi kontroler, lozinka `TLS_P12_PASSWORD` generirana; prvi deploy: kontejneri bez certifikata čekaju (izvan RepoLocka, ≤ 10 min, nastavlja se nakon restarta, V37); čitanje gatewaya u deploy kuki ograničeno na 10 s ukupno; provjera obnove svakih 10 min.
- Uz to: AGENTS.md i llms.txt / llms-full.txt / .md kopije uputa za LLM agente.

## Odgođeno / provjeriti
- Premještanje servisa s TLS-om pokriveno samo unit testom (demo nema offsite backup).
- Caddy storage mora biti čitljiv SSH korisniku gatewaya (root).
- E2E nadogradnje lldapa s LDAPS-om nije rađen.

## Verifikacija
Unit 2666/0, vitest 624/624, svelte-check 0/0, CertDeliveryE2EIT 1/1 (ponovljen nakon završnih popravaka), lldap CatalogTemplateE2EIT 1/1, site testovi i Lighthouse ≥ 0,98.
