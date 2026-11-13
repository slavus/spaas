# Plan 9: odluke i odgođene stavke

Izvučeno iz SDD ledgera pri završetku plana 9 (grana feat/plan-9-dorada). Ulaz za plan 10 i prvi javni release.

## Blokatori za 1.0 / prvi release
- **Povjerenje u imageove (sigurnosna provjera M1):** imageovi se prihvaćaju po tagu i labeli `net.slavus.spaas.context-sha256`. Prije 1.0: potpisivanje (cosign) i provjera, ili povlačenje po digestu (`SpaasImages` s digestima nakon prvog publisha).
- **Prvi release:** repo varijabla `SPAAS_FIRST_RELEASE=true` samo za prvi release, zatim je maknuti; GHCR paketi javni; release push tagova jedan po jedan (zajednička concurrency grupa); actionlint nad `release.yml`; potvrditi da GHCR za nepostojeći paket vraća 403.
- `SHA256SUMS` je u istom releaseu kao `install.sh` — štiti od oštećenja, ne od podmetanja.

## Treba provjeriti na pravim serverima
- `install.sh` na čistom Ubuntu 24.04 i Rocky 9 (instalacija Dockera kroz apt/dnf nije pokrivena testom), `curl | sh` i `| sudo bash`.
- `--repo-host-key` s pravim git serverom (JGit/MINA pregovara tip ključa).
- Swarm na pravim nodeovima: MTU, firewalld/nftables, wg0 mora biti gore prije Dockera nakon reboota, povratak s ugašenim nodeom.
- Agent: izvorna IP nakon Docker DNAT-a (ne radi s userland-proxy, `iptables:false`, rootless Dockerom); nft tablica `inet spaas_agent`; `DOCKER-USER` pravilo ne preživljava reboot.
- Samonadogradnja na pravom `/opt/spaas` u native imageu (pomoćni kontejner, zamjena, povratak).
- SMTP prema javnom CA i poslužitelju koji bira certifikat po SNI-ju; backup s noda na S3/garage.
- arm64 native build na `ubuntu-24.04-arm`, multi-arch manifest.
- Pregled strojnih prijevoda (10 jezika, beta).

## Odgođeno
- Ponavljanje agent zahtjeva unutar ±300 s riješeno pamćenjem zadnjeg timestampa; potpis i dalje pokriva samo `ts.body` (v2 s putanjom i nodeom kasnije).
- Mala utrka između `JobService.start` i uključivanja blokade restarta (N4, Task 12); druga provjera prije zamjene hvata gotovo sve.
- Upozorenje o neuspjeloj rotaciji swarm tokena čuva se samo u memoriji.
- Promjena `publicAddress` edgea radi se ručno u `nodes/edge.yml` + ponovno postavljanje WireGuarda (nema polja u postavkama).
- `/api/nodes/{n}/fail2ban` vraća 500 kad fail2ban nije instaliran (bolje 422).
- `user_prefs` po samom korisničkom imenu (lokalni i LDAP korisnik istog imena dijele jezik).
- Probe git remotea prijavljuje se deploy ključem prije potvrde host ključa (prihvaćeno, ništa ne curi).
- Setup provjera izvora (L4) pretpostavlja da je kontroler na jednoj mreži; dodatne mreže u overrideu mogu dati 404.
- Usporedba objavljenih portova novog i postojećeg composea pri samonadogradnji (provjeravaju se samo GUI i agent port).
- Sat preglednika vs poslužitelja za LED načina rada i „sync prije …“.

## Odluke
- Korisnik: repo github.com/slavus/spaas, imageovi ghcr.io/slavus/spaas-{controller,node,caddy} (amd64+arm64), dokumentacija na engleskom, drugi native build na kraju, setup wizard samo kroz SSH tunel, sigurnosna provjera cijele grane prije merga.
- Moje: limit setupa broji samo neuspjele tokene; nodeovi u Swarm načinu pridružuju se u pripremi, uklanjanje = leave + node rm, `NODE_NOT_IN_SWARM`; `spaas init` bez provjerenih host ključeva odbija (nema TOFU); javna adresa edgea zasebno polje `publicAddress`; digest pinning odgođen do prvog publisha; potpuna blokada pisanja kod novijeg formata repoa (osim prijave, jezika, vlastite lozinke, view-asa, samonadogradnje).

## Rezultati verifikacije
- Drugi native build `0.9.0-native4`: 194 MB, spreman za 4,3–5,3 s, 80–89 MiB u mirovanju, NativeImageSmokeIT 18/18.

### Završna verifikacija (HEAD dd41b3d)
- Unit 2571/0, vitest 611/0, svelte-check 0/0, i18n 12/12.
- InstallUpgradeE2EIT 7/7, NetworkAgentE2EIT 6/6 (prvi pokušaj 1 pad, ponovno 6/6), MonitoringE2EIT 7/7, UsersRbacE2EIT 9/9, UpgradeMoveE2EIT 9/9, ServiceLifecycleE2EIT 9/9, BackupE2EIT 2/2, MultiNodeE2EIT 1/1, SingleNodeE2EIT 1/1, NodeImageIT 10/10, NativeImageSmokeIT 18/18 (0.9.0-native4).
- Nestabilno: `NetworkAgentE2EIT.agentMetrics` — rupa > 8 s u točkama noda dok je push blokiran (tajming SSH rezerve nakon `AGENT_FRESH`, `MetricsCollector.pushCovers`); istražiti.
- Native image 0.9.0-native4 izgrađen prije sigurnosnih popravaka L2–L4 (Caddy provjera, webhook, setup peer): u native imageu nisu provjereni; sljedeći native build ih pokriva.
