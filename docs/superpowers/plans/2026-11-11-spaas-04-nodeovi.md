# spaas plan 4: Više nodeova, WireGuard, priprema noda i ažuriranja OS-a — implementacijski plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Klaster s proizvoljnim brojem nodeova (10–100+). Plan pokriva:
- WireGuard zvijezdu prema edge nodeu
- upravljane servise na bilo kojem nodeu (promet ide preko wg0)
- pripremu novog noda kroz čarobnjak (profili, generirana idempotentna skripta, ojačavanje sshd-a, fail2ban, vatrozid, Docker, `spaas-node`)
- postupno ojačavanje preuzetog servera
- odstupanje noda od profila
- ažuriranja OS-a (jedan node i postupno)
- ostatke iz plana 3: SFTP cilj backupa, vraćanje kopije na drugi node, izgradnju imagea `spaas/node` kao posao

**Architecture:**
- **WireGuard** je na hostu (`wg-quick@wg0`). Privatni ključ generira se na nodeu i ne napušta ga. U git idu javni ključ (`wireguard/peers/<node>.pub`) i wg IP (`nodes/<node>.yml`). Edge ima peer za svaki node, a svaki ostali node ima samo edge.
- **Servis na ne-edge nodeu** objavljuje izloženi kontejner na `<wgIp>:<hostPort>`, a Caddy na edgeu ide na tu adresu (`Upstreams` to već radi).
- **Profili** su YAML u `profiles/`. Spajaju se redom, a iz rezultata se generira bash skripta po nodeu, `bootstrap/<node>.sh`. Skripta se commita i može se pokrenuti ručno. Ima korake (`--step <ime>`), suhu probu (`--check`) i idempotentna je.
- **Priprema, ojačavanje i ažuriranja** su poslovi (`JobService`) s koracima vidljivim u GUI-ju.

**Tech Stack:** kao u planovima 1–3 (Java 25, Quarkus native, SvelteKit, Apache MINA SSHD, JGit, SQLite/Flyway). Na nodeovima: bash, wireguard-tools, fail2ban, firewalld (RHEL) ili nftables (Debian), Docker CE.

**Spec:** `docs/superpowers/specs/2026-11-08-spaas-design.md`, odjeljci 4 (arhitektura), 5 (repo), 8 (mreža), 13 (priprema noda i ažuriranja OS-a), 14 (tajne), 17 (GUI: Nodeovi, Detalj noda, Postavke → Profili) i 17a (Hetzner).

**Ulaz:** `docs/superpowers/plans/2026-11-09-spaas-02-preuzimanje-ostaci.md` (ojačavanje preuzetog servera) i `docs/superpowers/plans/2026-11-10-spaas-03-backup-ostaci.md`, odjeljak „Za plan 4“.

## Opseg i odluke

- **Skripta po nodeu** `bootstrap/<node>.sh` umjesto spec 5 `bootstrap/{rhel,debian}.sh`. Profili se biraju po nodeu, pa je i skripta po nodeu. I dalje je jedna datoteka koju admin može pokrenuti ručno *(moja odluka)*.
- **Pristup novom nodeu:** `root` s jednokratnom lozinkom ili s ključem koji je već na nodeu. Lozinka služi samo da se upiše ključ `spaas-control` u `authorized_keys`. Nigdje se ne sprema i ne logira. Ne-root korisnik u v1 se odbija s jasnom porukom *(moja odluka: Hetzner slike daju root; sudo dolazi kasnije)*.
- **sshd ojačavanje bez gubitka pristupa:**
  1. drop-in `/etc/ssh/sshd_config.d/00-spaas.conf` (sshd uzima prvu vrijednost, pa 00- pobjeđuje `50-cloud-init.conf` i RHEL `01-permitrootlogin.conf`; stari spaas `50-spaas.conf` se miče)
  2. `sshd -t`
  3. `reload` (postojeće sesije prežive)
  4. kontroler otvara **novu** SSH sesiju
  5. ako ne uspije, kroz staru, još otvorenu sesiju se drop-in miče i radi se ponovni `reload`
- **WireGuard:**
  - podmreža iz `cluster.yml wgSubnet` (zadano `10.10.0.0/24`)
  - edge je `.1`, ostali nodeovi dobivaju prvu slobodnu adresu
  - port `51820/udp` na edgeu
  - na nodeovima `PersistentKeepalive = 25`, pa node iza NAT-a radi bez ulaznog porta
- **Podržane distribucije:** Ubuntu 22.04 i 24.04, Debian 12, Rocky 9, Alma 9, RHEL 9. Ostale se odbijaju u čarobnjaku.
- **Nije u planu 4:**
  - premještanje servisa između nodeova (plan 5, uz nadogradnje)
  - agent način (plan 8)
  - Swarm (plan 8)
  - stvaranje servera preko hcloud API-ja (nije u v1)
  - povezivanje SSH ključeva s korisnicima i ulogama (plan 6; ovdje je popis ključeva klastera u repou)

## Global Constraints

- Sva ograničenja iz planova 1–3 vrijede i dalje (Java 25, tekst na hrvatskom, nema tajni u gitu u čistom tekstu, Write/Edit umjesto heredoca, TDD sa zabilježenim RED, strogi host ključevi bez auto-prihvaćanja, nikad ne srušiti postojeće servise na preuzetom serveru).
- **WG privatni ključ** je u `/etc/wireguard/wg0.key` (0600) i ne napušta node. `wg0.conf` ga učitava kroz `PostUp = wg set %i private-key /etc/wireguard/wg0.key`.
- **Promjena peerova na edgeu** ide kroz `wg syncconf wg0 <(wg-quick strip wg0)`, nikad `wg-quick down/up`, da ne padnu postojeći tuneli.
- **Host portovi** za izložene kontejnere na ne-edge nodeovima dodjeljuju se od `cluster.yml hostPortStart` (zadano 18000) i zapisuju u `app.yml hostPort`. Objava je uvijek `"<wgIp>:<hostPort>:<port>"`, nikad `0.0.0.0`.
- **base profil** (spec 13) mora biti obavezan i sadržavati točno vrijednosti iz spec 13:
  - **daemon.json:** `log-driver local`, max-size 20m, 3 datoteke, `live-restore true`, `userland-proxy false`
  - **sshd:** `PasswordAuthentication no`, `KbdInteractiveAuthentication no`, `PermitRootLogin prohibit-password`, `MaxAuthTries 3`
  - **fail2ban:** `sshd` (maxretry 5, findtime 10m, bantime 1h, `bantime.increment`, maxtime 1w), `recidive`, backend systemd, ignoreip WG podmreža i admin IP-jevi
  - **vatrozid:** deny, dopušteni 22/tcp i 51820/udp
  - **sysctl:** swappiness 10, overcommit_memory 1, inotify watches, somaxconn
  - **ostalo:** journald 500M, UTC, chrony, samo sigurnosna automatska ažuriranja bez restarta, SELinux enforcing
- **Profili edge, db, small i tools** imaju vrijednosti iz spec 13 doslovno.
- **Generirana skripta** mora proći `shellcheck -S warning`, biti idempotentna (drugo pokretanje ne mijenja ništa, a `--check` vraća 0) i nikad ne briše tuđe linije u `authorized_keys`. Spaasove linije su u bloku između `# >>> spaas` i `# <<< spaas`.
- **Odstupanje od profila** provjerava se svakih 6 h.
- **Postupno ažuriranje:**
  - jedan po jedan node
  - prvo nodeovi bez servisa, a edge zadnji
  - staje na prvom servisu koji ne prođe health check
- **Restart nakon ažuriranja:** politika `if-needed | never | window`. Čeka se SSH (najviše 10 min) i WG handshake (najviše 3 min).

## Review Focus

1. **Ojačavanje sshd-a ne smije zaključati kontroler.** Ako nova sesija ne uspije, stara vraća konfiguraciju. Test je u Tasku 6, `sshdHardeningRevertsWhenNewSessionFails`.
2. **Dodavanje ili uklanjanje noda ne smije prekinuti postojeće tunele.** Edge koristi samo `wg syncconf`. Test je u Tasku 2, `edgePeerSyncNeverRestartsInterface`, uz provjeru u Tasku 12 da tunel prema nodeu A radi tijekom dodavanja noda B.
3. **Preuzeti server:** vatrozid ide najprije u reviziju (popis portova koje koriste postojeći servisi), a `deny` tek nakon potvrde. Portovi koje koriste postojeći servisi ostaju otvoreni. Test je u Tasku 7, `firewallAuditListsPortsInUseBeforeDeny`.
4. **Ponovno pokretanje skripte profila** na već pripremljenom nodeu ne mijenja ništa i ne restartira Docker ni sshd. Test je u Tasku 5, `secondRunIsNoop`, i u Tasku 13.
5. **Ažuriranje noda na kojem servis nakon restarta ne prođe health check:** postupno ažuriranje staje, preostali nodeovi se ne diraju, a GUI pokazuje koji servis. Test je u Tasku 9, `rollingStopsOnFailedHealthCheck`.

---

### Task 1: WireGuard adresiranje i konfiguracija

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/wg/{WgAddressing,WgConfig}.java`
- Test: `controller/src/test/java/net/slavus/spaas/wg/{WgAddressingTest,WgConfigTest}.java`

**Interfaces:**
- Produces:
  - `WgAddressing.edgeIp(String subnet) -> String`: prva adresa podmreže, npr. `10.10.0.1`
  - `WgAddressing.allocate(String subnet, Collection<String> used) -> String`: najmanja slobodna adresa, bez mrežne i broadcast adrese. Kad je podmreža puna, baca `IllegalStateException("WireGuard podmreža je puna: ...")`.
  - `WgConfig.edge(String edgeIp, String subnet, List<Peer> peers) -> String`: `[Interface] Address=<edgeIp>/<prefix>, ListenPort=51820, PostUp=wg set %i private-key /etc/wireguard/wg0.key`, plus `[Peer]` za svaki node s `AllowedIPs=<ip>/32`
  - `WgConfig.node(String nodeIp, String subnet, String edgePublicKey, String edgeEndpoint) -> String`: jedan peer, `AllowedIPs=<edgeIp>/32`, `Endpoint=<edgeEndpoint>:51820`, `PersistentKeepalive=25`
  - `record Peer(String node, String publicKey, String ip)`
- [ ] **Step 1: Testovi:**
  - `allocatesFirstFreeSkippingEdgeAndUsed`
  - `rejectsFullSubnet` (/30 s dvije zauzete adrese)
  - `supportsLargerSubnets` (/22)
  - `edgeConfigHasPeerPerNodeWithSlash32`
  - `nodeConfigOnlyEdgePeerWithKeepalive`
  - `noPrivateKeyInRenderedConfig`
  - `rejectsInvalidPublicKey` (mora biti base64 duljine 44)
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj. Bez vanjskih biblioteka, IPv4 kao `int`.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(wg): adresiranje i konfiguracija zvijezde`.

### Task 2: WireguardService na nodeovima

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/wg/WireguardService.java`
- Modify: `adopt/NodeService.java` (uklanjanje noda), `api/NodeResource.java` (`DELETE /api/nodes/{name}`), `repo/RepoPaths.java` (`wgPeer(node)`)
- Test: `WireguardServiceTest`

**Interfaces:**
- Consumes: `WgAddressing`, `WgConfig`, `NodeExecutors`, `RepoLock`, `CommitPush`.
- Produces:
  - `WireguardService.ensureKey(NodeExecutor ex) -> String publicKey`: `umask 077; [ -s /etc/wireguard/wg0.key ] || wg genkey > /etc/wireguard/wg0.key; wg pubkey < /etc/wireguard/wg0.key`
  - `WireguardService.setupNode(String node, JobStep step) -> String wgIp`:
    - ključ i IP
    - zapis `wg0.conf` (0600)
    - `systemctl enable --now wg-quick@wg0`
    - commit `nodes/<node>.yml wgIp` i `wireguard/peers/<node>.pub`
    - sinkronizacija edgea
  - `WireguardService.syncEdge() -> void`: piše `wg0.conf` edgea iz svih peerova u gitu i radi `wg syncconf wg0 <(wg-quick strip wg0)`; prvi put `systemctl enable --now wg-quick@wg0`
  - `WireguardService.handshakeAge(String node) -> Optional<Duration>`: preko `wg show wg0 latest-handshakes` na edgeu
  - `WireguardService.removeNode(String node)`: peer se miče s edgea (syncconf), briše se `wireguard/peers/<node>.pub`
  - `NodeService.remove(String name, String author)`: dopušteno samo bez servisa na nodeu, inače 422 `NODE_HAS_SERVICES`; edge se ne može ukloniti
- [ ] **Step 1: Testovi** (RecordingExecutor kao u `ResticMaintenanceTest`):
  - `privateKeyNeverLeavesNode` (nijedan `read` ni `exec` ne vraća sadržaj `wg0.key` kontroleru)
  - `edgePeerSyncNeverRestartsInterface` (nema `wg-quick down`, `systemctl restart wg-quick`)
  - `setupNodeCommitsIpAndPublicKey`
  - `addingSecondNodeKeepsFirstPeer`
  - `removeNodeRefusedWithServices`
  - `removeEdgeRefused`
  - `existingKeyIsReused`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(wg): ključevi na nodeu, peerovi na edgeu, uklanjanje noda`.

### Task 3: Upravljani servisi na svakom nodeu

**Files:**
- Modify:
  - `change/ChangeChecks.java`: uklanja se `NODE_NOT_EDGE`; dodaje se `NODE_NO_WG`, servis s domenom na ne-edge nodeu bez `wgIp`
  - `compose/ComposeFile.java`, `compose/ComposeImporter.java`, `adopt/ConversionService.java`: na ne-edge nodeu objava `<wgIp>:<hostPort>:<port>` umjesto mreže `edge`
  - `change/ChangeService.java`: dodjela `hostPort` pri kreiranju
  - `api/dto/NodeSummary.java`, `adopt/NodeService.java`: `memTotalMb`, `memAvailableMb` (iz `/proc/meminfo`, keš 5 min)
- Create: `change/HostPorts.java`
- Test: `HostPortsTest`, proširenja `ChangeChecksTest`, `ChangeServiceTest`, `ConversionServiceTest`, `ComposeImporterTest`

**Interfaces:**
- Produces:
  - `HostPorts.allocate(ClusterState s, String node) -> int`: najmanji port ≥ `hostPortStart` koji ne koristi nijedan servis na tom nodeu. Gornja granica je 32767; preko nje 422 `HOST_PORTS_EXHAUSTED`.
  - `ComposeFile.publishOnWg(String container, String wgIp, int hostPort, int port) -> ComposeFile`: miče mrežu `edge` s tog kontejnera i dodaje točno jedan `ports` unos
- [ ] **Step 1: Testovi:**
  - `serviceOnNonEdgeNodeGetsHostPortAndWgPublish`
  - `hostPortsDoNotCollideOnSameNode`
  - `hostPortReusedAcrossDifferentNodes`
  - `nodeWithoutWgIpRejectedForDomain`
  - `conversionOnNonEdgePublishesOnWgIp`
  - `importOnNonEdgePublishesOnWgIp`
  - `caddyUpstreamUsesWgAddress` (postojeći `Upstreams`)
  - `existingEdgeServicesUnchanged`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj. Validator već provjerava format objave (`ComposeValidator:203`).
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat: upravljani servisi na svim nodeovima preko wg0`.

### Task 4: Profili

**Files:**
- Create:
  - `controller/src/main/java/net/slavus/spaas/provision/{Profile,ProfileMerger,ProfileStore,Distro}.java`
  - `controller/src/main/resources/profiles/{base,tools,edge,db,small}.yml`
- Modify: `init/InitCommand.java` (upis ugrađenih profila u repo pri initu), `repo/NodeConfig.java` (`profiles`, `extraPackages`, `hook`)
- Test: `ProfileMergerTest`, `ProfileStoreTest`

**Interfaces:**
- Produces:
  - `record Profile(String name, Packages packages, Map<String,Object> dockerDaemon, Map<String,String> sshd, Fail2ban fail2ban, Firewall firewall, Map<String,String> sysctl, Map<String,String> journald, String autoUpdates /*security|off*/, Zram zram, List<FileSpec> files, List<String> hooks)`
  - `record Packages(List<String> common, List<String> rhel, List<String> debian)`
  - `record Firewall(List<String> allow /*"22/tcp"*/)`
  - `record Fail2ban(Jail sshd, boolean recidive, List<String> ignoreip)`
  - `record Jail(int maxretry, String findtime, String bantime, boolean bantimeIncrement, String maxtime)`
  - `record Zram(int percent)`
  - `record FileSpec(String path, String mode, String content)`
  - `enum Distro.Family { RHEL, DEBIAN }`; `record Distro(String id, String version, Family family)`; `Distro.parse(String osRelease) -> Distro`, koji baca `UnsupportedDistroException` izvan popisa iz spec 13
  - `ProfileMerger.merge(List<Profile>) -> Profile`: mape se spajaju duboko, kasniji profil nadjačava; popisi paketa i `firewall.allow` se spajaju bez duplikata; skalari nadjačavaju
  - `ProfileStore.forNode(ClusterState s, NodeConfig n) -> Profile`: `base` je uvijek prvi, slijede profili iz `nodes/<n>.yml` redom, pa `extraPackages` noda; `edge` se dodaje automatski za edge node
  - `ProfileStore.validate(byte[] yaml) -> List<Violation>`: nepoznat ključ, neispravan port/protokol, apsolutna putanja datoteke izvan `/etc`, `/usr/local` i `/root`
  - Ugrađeni YAML-ovi sadrže vrijednosti iz spec 13 **doslovno** (Global Constraints)
- [ ] **Step 1: Testovi:**
  - `baseIsMandatoryAndFirst`
  - `laterProfileOverridesScalar`
  - `packagesUnionWithoutDuplicates`
  - `edgeAddedForEdgeNode` (80/tcp, 443/tcp, 443/udp, rmem/wmem 7500000)
  - `smallSetsZramAndJournald200M`
  - `builtinBaseMatchesSpec` (asertira svaku vrijednost iz Global Constraints)
  - `unsupportedDistroRejected` (npr. `ID=arch`)
  - `osReleaseParsing` (Ubuntu 24.04, Debian 12, Rocky 9.4, Alma 9.4, RHEL 9.4)
  - `invalidProfileYamlReported`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(provision): profili i spajanje`.

### Task 5: Generirana skripta pripreme

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/provision/{BootstrapRenderer,BootstrapStep}.java`
- Test: `BootstrapRendererTest`, `BootstrapScriptRunTest` (pravi bash nad lažnim alatima u PATH-u, kao `BackupScriptTest`)

**Interfaces:**
- Consumes: `Profile`, `Distro`, `NodeConfig`, `ClusterConfig`.
- Produces:
  - `enum BootstrapStep { KEYS, REPOS, UPGRADE, PACKAGES, DOCKER, SSHD, FAIL2BAN, FIREWALL, WIREGUARD, SYSTEM, SELINUX, SPAAS_DIRS }`, redom iz spec 13, koraci 1–11. Korake 11–13 (`spaas-node`, mreža `edge`, handshake, commit) izvodi kontroler.
  - `BootstrapRenderer.render(Profile p, Distro.Family f, NodeConfig n, ClusterConfig c, List<String> authorizedKeys) -> String`. Skripta ima ova svojstva:
    - `set -euo pipefail`
    - svaki korak je funkcija `step_<ime>`
    - `--step <ime>` pokreće jedan korak
    - `--check` ne mijenja ništa, ispisuje JSON linije `{"step","item","want","have"}` i završava s 0 (nema razlika) ili 3 (ima razlika)
    - `--skip-upgrade` preskače korak (za preuzete servere)
    - na kraju zapisuje `/etc/spaas/bootstrap.sha256`
  - **Pravila po koraku** (svaki korak uspoređuje prije pisanja, tako da drugo pokretanje ne mijenja ništa):
    - **KEYS:** blok `# >>> spaas` … `# <<< spaas` u `/root/.ssh/authorized_keys`; ostale linije se ne diraju
    - **REPOS:**
      - RHEL: `dnf config-manager --set-enabled crb`, `epel-release`, docker-ce repo
      - Debian: docker apt repo s ključem u `/etc/apt/keyrings`
    - **UPGRADE:** `dnf -y upgrade --refresh` ili `apt-get update && apt-get -y full-upgrade`
    - **DOCKER:** `daemon.json`; restart Dockera samo ako se datoteka promijenila
    - **SSHD:** drop-in `/etc/ssh/sshd_config.d/00-spaas.conf` i `sshd -t`, **bez** reloada (reload i test radi kontroler, Task 6)
    - **FAIL2BAN:** `/etc/fail2ban/jail.d/spaas.local`
    - **FIREWALL:**
      - RHEL: firewalld zona
      - Debian: nftables `/etc/nftables.d/spaas.nft`
      - u oba slučaja: `wg0` je trusted
    - **SYSTEM:**
      - sysctl `/etc/sysctl.d/90-spaas.conf`
      - journald drop-in
      - `timedatectl set-timezone UTC`
      - chrony
      - automatska ažuriranja: `dnf-automatic` `upgrade_type = security`, `apply_updates = yes`, bez restarta; ili unattended-upgrades samo security
      - zram ako ga profil ima
      - `files`
      - hookovi iz `profiles/hooks/`
    - **SELINUX** (samo RHEL): `semanage fcontext -a -t container_file_t '<basePath>(/.*)?'` i `restorecon -R`
    - **SPAAS_DIRS:** `<basePath>`, `/backups`, `/etc/spaas` s modovima 0755, 0700 i 0700
- [ ] **Step 1: Testovi:**
  - `scriptPassesShellcheck` (oba familyja)
  - `secondRunIsNoop` (lažni `dnf`/`apt-get`/`systemctl` bilježe pozive; drugo pokretanje nema poziva koji mijenjaju stanje)
  - `checkModeReportsDiffAndExits3`
  - `checkModeExits0WhenInSync`
  - `authorizedKeysForeignLinesKept`
  - `dockerRestartedOnlyOnDaemonJsonChange`
  - `sshdStepValidatesButDoesNotReload`
  - `skipUpgradeFlag`
  - `stepFlagRunsOnlyThatStep`
  - `noSecretsInScript` (nema WG privatnog ključa, lozinki ni `.env` vrijednosti)
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(provision): idempotentna skripta pripreme po nodeu`.

### Task 6: Čarobnjak za novi node (backend)

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/provision/{ProvisionService,DistroProbe,SshdHardening,PasswordBootstrap}.java`
- Modify:
  - `api/NodeResource.java`
  - `api/dto/AddNodeRequest.java` (`password` samo za ovaj zahtjev, `profiles`, `extraPackages`, `hook`)
  - `node/SshNodeExecutor.java` (jednokratna prijava lozinkom)
  - `backup/BackupInstaller.java`: `installNode` postaje posao, a build imagea ide u posao (ostatak plana 3)
- Test: `ProvisionServiceTest`, `SshdHardeningTest`, `PasswordBootstrapTest`

**Interfaces:**
- Consumes: `BootstrapRenderer`, `ProfileStore`, `WireguardService.setupNode`, `BackupInstaller.installNode`, `JobService`.
- Produces:
  - `POST /api/nodes/probe` (postoji) vraća i `{os, version, family, supported, cpu, memMb, diskGb}` (`DistroProbe.probe(ex)`) kad je pristup moguć
  - `POST /api/nodes/preview {name, profiles, extraPackages}` vraća `{script}`
  - `POST /api/nodes` vraća `{jobId}`. Posao s koracima:
    1. pristup: lozinkom upiše `spaas-control` ključ (`PasswordBootstrap.installKey(address, port, password, hostKey)`) pa se dalje spaja samo ključem
    2. host ključ, provjera distribucije
    3. commit `nodes/<n>.yml` i `bootstrap/<n>.sh`
    4. upload skripte u `/etc/spaas/bootstrap.sh` (0700) i pokretanje koraka 1–5 (`--step`)
    5. SSHD, uz `SshdHardening.apply(node)`:
       1. `--step SSHD`
       2. `systemctl reload sshd`
       3. nova sesija
       4. pri neuspjehu revert kroz staru sesiju (miče se `00-spaas.conf`), a nakon uspjeha `sshd -T` mora pokazati vrijednosti iz profila
       5. hostname (spec 13, korak 1) postavlja čarobnjak samo na posve novom nodeu (`origin: spaas`), nikad na preuzetom; skripta ga ne dira
    6. koraci FAIL2BAN, FIREWALL, SYSTEM, SELINUX, SPAAS_DIRS
    7. `WireguardService.setupNode`
    8. `docker network create edge` (samo na edgeu, ako ne postoji)
    9. `BackupInstaller.installNode` kao korak posla
    10. provjera WG handshakea, najviše 3 min
  - Lozinka se nikad ne zapisuje: ni u log posla, ni u audit, ni u SQLite, ni u iznimke. Polje se briše odmah nakon koraka 1.
  - Kod greške posao staje. Node ostaje u gitu sa stanjem `provisioning: failed` u `nodes/<n>.yml`, pa se može nastaviti s `POST /api/nodes/{n}/provision`.
**Dopuna iz usporedbe s mockupom:**
- Čarobnjak prima i **oznake noda** (`labels`, već postoje u `NodeConfig`) i zapisuje ih u `nodes/<n>.yml`.
- Probe i priprema zapisuju **hardver i verziju Dockera** u `nodes/<n>.yml` (`hw: {cores, memMb, diskGb}`, `dockerVersion`, `os: {id, version, family}`) za zaglavlje i kućište noda u GUI-ju.
- Test `wizardStoresLabelsHardwareAndDockerVersion`.

- [ ] **Step 1: Testovi:**
  - `passwordUsedOnceAndNeverLogged` (job log, audit, iznimke, SQLite dump)
  - `nonRootUserRejected`
  - `unsupportedDistroRejectedBeforeChanges`
  - `stepsRunInSpecOrder`
  - `sshdHardeningRevertsWhenNewSessionFails`
  - `sshdHardeningKeepsConfigWhenNewSessionWorks`
  - `failedProvisionCanResume`
  - `nodeImageBuildRunsAsJobStep` (HTTP odgovor ne čeka build)
  - `edgeNetworkOnlyOnEdge`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(provision): čarobnjak za novi node`.

### Task 7: Postupno ojačavanje preuzetog servera

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/adopt/NodeHardening.java`
- Modify: `api/AdoptResource.java`
- Test: `NodeHardeningTest`

**Interfaces:**
- Produces:
  - `GET /api/adopt/{node}/hardening` vraća `{steps:[{id, title, state: todo|done|skipped, risks:[...]}]}`. Koraci su po spec 13: `keys`, `fail2ban`, `firewall-audit`, `firewall-deny`, `password-off`, `profile`.
  - `POST /api/adopt/{node}/hardening/{id}` vraća `{jobId}`. Svaki korak:
    - traži zasebnu potvrdu
    - prije promjene sprema promijenjene datoteke u `/etc/spaas/adopt-backup/<ts>/`
    - ima `POST .../{id}/revert`
  - **firewall-audit:**
    - popisuje portove koje slušaju postojeći procesi (`ss -lntup`)
    - popisuje portove objavljene za kontejnere (`docker ps --format`)
    - vatrozid ide u log-only način, za firewalld preko `--set-log-denied=all` bez promjene zone
    - rezultat je popis portova koje treba dopustiti
  - **firewall-deny:** dopušta 22/tcp, 51820/udp i sve portove iz audita koje je korisnik potvrdio, a tek onda postavlja `deny`
  - **password-off:** isti postupak kao `SshdHardening` (Task 6)
  - **profile:** pokreće skriptu s `--skip-upgrade`. Pri preuzimanju nema prisilnog punog ažuriranja OS-a.
- [ ] **Step 1: Testovi:**
  - `firewallAuditListsPortsInUseBeforeDeny`
  - `denyKeepsConfirmedPortsOpen`
  - `eachStepBacksUpChangedFiles`
  - `revertRestoresFiles`
  - `keysAddedNeverRemoved`
  - `profileStepSkipsUpgrade`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(adopt): postupno ojačavanje preuzetog servera`.

### Task 8: Odstupanje od profila, sigurnost noda, SSH ključevi klastera

**Files:**
- Create:
  - `controller/src/main/java/net/slavus/spaas/provision/{ProfileDriftService,NodeSecurity,ClusterKeys}.java`
  - `db/migration/V7__nodes.sql` (V6 je `V6__node_hardening.sql` iz Taska 7)
- Modify: `api/NodeResource.java`
- Test: `ProfileDriftServiceTest`, `NodeSecurityTest`, `ClusterKeysTest`

**Interfaces:**
- Produces:
  - Tablica `node_profile_drift(node PK, checked_at, in_sync, items_json)`
  - `ProfileDriftService`:
    - svakih 6 h (`@Scheduled(cron = "0 17 */6 * * ?", timeZone = "UTC", concurrentExecution = SKIP)`) za svaki node pokreće `/etc/spaas/bootstrap.sh --check`
    - ako je skripta u gitu novija od `/etc/spaas/bootstrap.sha256`, prvo je uploada
    - odstupanje je pažnja „node odstupa od profila“
  - API za profile:
    - `GET /api/nodes/{n}/profile` vraća `{inSync, checkedAt, items}`
    - `POST /api/nodes/{n}/profile/check` vraća `{jobId}` (suha proba)
    - `POST /api/nodes/{n}/profile/apply` vraća `{jobId}` (ponovna primjena, sshd preko `SshdHardening`)
    - `PUT /api/profiles/{name}`: YAML, validacija, commit i regeneracija `bootstrap/<n>.sh` svih nodeova koji koriste taj profil u istom commitu
  - `NodeSecurity.status(node)` vraća:
    - efektivni sshd (`sshd -T` za 4 ključa iz base)
    - aktivnost firewalla i fail2bana
    - SELinux (`getenforce`)
    - automatska ažuriranja
  - API za fail2ban:
    - `GET /api/nodes/{n}/fail2ban` vraća `{jails:[{name, banned:[ip]}]}`
    - `POST /api/nodes/{n}/fail2ban/unban {jail, ip}`: IP se validira kao IPv4/IPv6, jail mora biti iz popisa
  - `ClusterKeys`:
    - javni ključevi u `cluster/ssh-keys/<ime>.pub`
    - `GET/PUT/DELETE /api/cluster/ssh-keys/{ime}`
    - promjena regenerira skripte i pokreće korak KEYS na svim nodeovima (posao)
    - ključ `spaas-control` se ne može ukloniti
**Dopuna iz usporedbe s mockupom:**
- **Dodatne sigurnosne provjere** u `NodeSecurity.status`:
  - objavljeni Docker portovi su samo na wg IP-u (ne na `0.0.0.0`), osim 80/443 na edgeu
  - pokrenut je zadnji instalirani kernel
  - AppArmor aktivan na Debian obitelji
  - chrony offset manji od 100 ms
- `GET /api/nodes/{n}/fail2ban/config`: sadržaj `jail.d/spaas.local`, samo za čitanje.
- **Profili noda:** `PUT /api/nodes/{n}/profiles {profiles, extraPackages, hook}` mijenja popis profila noda i u istom commitu regenerira `bootstrap/<n>.sh`.
- `POST /api/profiles/check-all` vraća `{jobId}`: suha proba na svim nodeovima.
- **Pažnja** (popis „treba pažnju“), osim odstupanja od profila:
  - WG handshake stariji od 3 min
  - ima sigurnosnih ažuriranja
  - treba restart
- Testovi:
  - `dockerPortsOnlyOnWgCheck`
  - `setNodeProfilesRegeneratesScript`
  - `checkAllRunsOnEveryNode`
  - `attentionForStaleHandshakeUpdatesAndReboot`

- [ ] **Step 1: Testovi:**
  - `driftRecordedAndRaisesAttention`
  - `inSyncClearsAttention`
  - `outdatedScriptUploadedBeforeCheck`
  - `profileEditRegeneratesAffectedNodeScriptsInOneCommit`
  - `unbanValidatesIpAndJail` (odbija `1.2.3.4; rm -rf /`)
  - `removingClusterKeyKeepsForeignAndControlKeys`
  - `controlKeyCannotBeRemoved`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(provision): odstupanje od profila, sigurnost noda, ključevi klastera`.

### Task 9: Ažuriranja OS-a

**Files:**
- Create:
  - `controller/src/main/java/net/slavus/spaas/osupdate/{OsUpdateStatus,OsUpdateService,RollingUpdate,RebootPolicy}.java`
  - migracija `V8__os_updates.sql`
- Modify: `api/NodeResource.java`
- Test: `OsUpdateServiceTest`, `RollingUpdateTest`

**Interfaces:**
- Produces:
  - `record OsUpdateStatus(String node, int available, int security, boolean rebootRequired, String kernel, Instant lastBoot, List<String> repos, Instant checkedAt)`, keš u tablici `node_os_status`, osvježava se svakih 6 h i na zahtjev
  - Naredbe:
    - **RHEL:**
      - dostupno: `dnf -q check-update --refresh` (izlaz 100 znači da ima ažuriranja)
      - sigurnosna: `dnf -q updateinfo list --security`
      - restart: `needs-restarting -r` (1 znači da treba)
    - **Debian:**
      - `apt-get update -q` pa `apt list --upgradable`
      - sigurnosna su linije s `-security`
      - restart: `/var/run/reboot-required`
    - **Zajedničko:** kernel `uname -r`, zadnji restart `uptime -s`
  - `enum RebootPolicy { IF_NEEDED, NEVER, WINDOW }`. `WINDOW` uzima prozor iz `nodes/<n>.yml updates.window`, npr. `"Sun 03:00-05:00"` u UTC. Posao čeka početak prozora; ako prozor istekne, restart se preskače i javlja.
  - `POST /api/nodes/{n}/update {backup: bool, reboot: policy}` vraća `{jobId}`. Koraci:
    1. opcionalni backup svih servisa na nodeu (`BackupStatusService.run(svc, user)` za svaki, s čekanjem na kraj posla)
    2. upgrade (`dnf -y upgrade --refresh` ili `DEBIAN_FRONTEND=noninteractive apt-get -y full-upgrade`)
    3. restart po politici
    4. čekanje SSH-a (do 10 min, svakih 10 s)
    5. WG handshake (do 3 min)
    6. health check svih servisa na nodeu (`ServiceDeployer.waitReady`)
  - `POST /api/nodes/update {nodes:[...], backup, reboot}` vraća `{jobId}`: postupno ažuriranje. Redoslijed je nodeovi bez servisa, pa oni sa servisima, a edge zadnji. Staje na prvom neuspjehu, a poruka navodi node i servis.
**Dopuna iz usporedbe s mockupom:**
- `OsUpdateStatus.packages: List<PackageUpdate(name, current, available, security)>`, popis paketa za tablicu u GUI-ju.
- `POST /api/nodes/{n}/reboot` vraća `{jobId}`: samo restart, s istim čekanjem SSH-a, WG-a i health checkom.
- Postupno ažuriranje prima `parallel: 1|2|4` (zadano 1). Edge je i dalje zadnji i sam, a stajanje na prvom neuspjehu i dalje vrijedi.
- Testovi:
  - `packageListParsed`
  - `rebootOnlyJob`
  - `parallelTwoKeepsEdgeLastAndAlone`

- [ ] **Step 1: Testovi:**
  - `parsesDnfAndAptOutput` (fiksture iz Rocky 9 i Ubuntu 24.04)
  - `rebootOnlyIfNeeded`
  - `neverPolicySkipsReboot`
  - `windowWaitsAndSkipsWhenExpired` (lažni sat)
  - `rollingOrderEdgeLast`
  - `rollingStopsOnFailedHealthCheck`
  - `waitsForSshAndHandshakeAfterReboot`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(osupdate): stanje, ažuriranje noda i postupno ažuriranje`.

### Task 10: Ostaci backupa: SFTP i vraćanje kopije na drugi node

**Files:**
- Modify:
  - `backup/BackupTargetService.java`: SFTP se više ne odbija; `sftpHostKey` u `BackupTarget`
  - `backup/BackupInstaller.java`: SSH ključ backupa na nodeu
  - `backup/BackupPlanner.java`, `RestoreSteps.java`, `ResticMaintenance.java`, `BackupStatusService.java`: `-o sftp.command=...` za sftp cilj
  - `backup/RestoreService.java`: `copyNode` različit od noda servisa
  - `images/node/Dockerfile`: `openssh-client`; tag `spaas/node:0.4.0` i novi `NODE_CONTEXT_SHA256`
  - `repo/ClusterConfig.java`
  - GUI settings backup tip SFTP (ostaje za Task 11)
- Test: proširenja `BackupTargetServiceTest`, `BackupScriptTest`, `RestoreServiceTest`, `ResticMaintenanceTest`

**Interfaces:**
- **SFTP:**
  - Svaki node ima ključ `/etc/spaas/ssh/backup_ed25519`. Generira se na nodeu i ne napušta ga, kao WG ključ.
  - Javni ključ ide u `nodes/<n>.yml backupSshKey`, a GUI ga prikazuje da ga admin doda na Storage Box.
  - `known_hosts` je `/etc/spaas/ssh/known_hosts` iz `backup.sftpHostKey`. Taj ključ se dohvaća preko `POST /api/backup/target/probe {url}` i potvrđuje kao kod dodavanja noda.
  - restic dobiva `-o sftp.command="ssh -i /etc/spaas/ssh/backup_ed25519 -o UserKnownHostsFile=/etc/spaas/ssh/known_hosts -o StrictHostKeyChecking=yes -p <port> <user>@<host> -s sftp"`. Port se uzima iz URL-a; zadano je 23 za `*.your-storagebox.de`, inače 22.
  - Održavanje za SFTP ide ključem edge noda. Za SFTP ne postoji razlika između admin i node prava, pa GUI upozorava da za zaštitu od ransomwarea treba rest-server `--append-only` ili S3 s object lockom.
- **Kopija na drugi node:**
  - Snimka se uvijek vraća iz restica na ciljnom nodeu.
  - Restic lozinka servisa i admin vjerodajnice (pravo čitanja svih prefiksa) idu u privremeni direktorij (0700) koji se briše u `finally`, isto kao u `ResticMaintenance`.
  - Kopija dobiva `hostPort` na ciljnom nodeu (`HostPorts.allocate`).
  - Original se ne dira.
- [ ] **Step 1: Testovi:**
  - `sftpAcceptedOnlyWithPinnedHostKey`
  - `sftpCommandUsesNodeKeyAndStrictKnownHosts`
  - `backupKeyNeverLeavesNode`
  - `crossNodeCopyRestoresFromResticWithTempCreds`
  - `crossNodeTempDirRemovedOnFailure`
  - `crossNodeCopyGetsHostPortOnTarget`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(backup): SFTP cilj i vraćanje kopije na drugi node`.

### Task 11: GUI za nodeove

**Files:**
- Create:
  - `controller/src/main/webui/src/routes/nodes/add/+page.svelte` (zamjena)
  - `src/lib/nodes/{NodeWizard,NodeSystem,NodeSecurity,NodeProfile,RollingUpdate}.svelte`
  - `src/routes/settings/profiles/+page.svelte`
  - `src/routes/settings/keys/+page.svelte`
- Modify:
  - `routes/nodes/+page.svelte` (stupci: wg IP, RAM, ažuriranja, odstupanje; filteri; sortiranje; virtualizirani popis za 100+ nodeova)
  - `routes/nodes/[name]/+page.svelte` (kartice Pregled, Sustav i ažuriranja, Sigurnost, Profil)
  - `routes/new/+page.svelte` (smještaj s preporukom po slobodnom RAM-u; edge isključen osim uz `allowServicesOnEdge`, uz upozorenje)
  - `routes/settings/backup/+page.svelte` (SFTP s otiskom host ključa i javnim ključevima nodeova)
  - `lib/backup/RestoreDialog.svelte` (izbor noda za kopiju)
  - `src/lib/api.ts`, `hr.json`
- Test: `src/lib/nodes/nodes.test.ts`

**Interfaces:**
- **Čarobnjak:**
  1. pristup (adresa, port, lozinka ili postojeći ključ, otisak host ključa za potvrdu)
  2. profili (`base` zaključan) uz pregled generirane skripte
  3. pokretanje (stranica posla s koracima)
- **Lozinka:** input `type=password`, `autocomplete=off`. Briše se iz stanja čim se pošalje zahtjev i nikad se ne prikazuje.
- **Prototip:** izgled prema `.superpowers/brainstorm/430703-1794145662/content/prototip-v2.html` (ekrani Nodeovi i Detalj noda). Klizači i inputi samo za stvari koje se stvarno mogu mijenjati.
**Dopuna iz usporedbe s mockupom:**
- **Popis nodeova:**
  - stupci: LED stanja, IP ispod imena, oznake, OS, starost WG handshakea
  - filter po oznaci, pretraga po imenu ili IP-u
  - u zaglavlju ukupno jezgri i RAM-a
  - gumb „Ažuriraj OS“ za postupno ažuriranje
- **Detalj noda, zaglavlje:**
  - IP, OS, kernel, verzija Dockera, uptime
  - gumb „Kopiraj SSH“ (`ssh -p <port> <user>@<adresa>`)
  - gumb „Ne smještaj nove“ (Task 14)
  - značke na karticama: broj ažuriranja, `(!)` za odstupanje od profila
- **Detalj noda, kartica Pregled** (bez metrika, koje dolaze s nadzorom):
  - upozorenje za WG handshake s uputom (`wg show`, UDP 51820)
  - kućište s jezgrama, RAM-om i diskom
  - tablica servisa na nodeu sa stanjem
- **Sustav i ažuriranja:** tablica paketa, gumbi „Provjeri sada“, „Ažuriraj OS“ i „Samo restart“.
- **Modal ažuriranja OS-a:** istovremeno 1/2/4.
- **Sigurnost:** dodatne provjere i pregled `jail.d/spaas.local`.
- **Profil:** kvačice profila noda (`PUT …/profiles`).
- **Postavke → Profili:** gumb „Suha proba na svim nodeovima“.
- **Preuzeti server:** ekran postupnog ojačavanja iz Taska 7, s koracima, potvrdom, povratkom i popisom portova iz revizije vatrozida.
- **Čarobnjak:** polje Oznake.
- Testovi:
  - `nodesListFiltersByLabel`
  - `copySshCommand`
  - `hardeningStepsNeedConfirmation`
  - `profileCheckboxesSendList`

- [ ] **Step 1: Testovi:**
  - `passwordNeverRendered`
  - `wizardSendsSelectedProfiles`
  - `rollingUpdateOrderShown` (edge zadnji)
  - `unbanSendsJailAndIp`
  - `placementRecommendsMostFreeRamExcludingEdge`
  - `profileEditorShowsValidationErrors`
- [ ] **Step 2:** Pokreni `npm --prefix controller/src/main/webui test`. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni vitest, `svelte-check` i `build`. Očekivano: PASS.
- [ ] **Step 5:** Snimke zaslona spremi u direktorij izvještaja (čarobnjak, popis nodeova, detalj noda po karticama, profili).
- [ ] **Step 6:** Commit: `feat(gui): nodeovi, priprema, sigurnost, ažuriranja, profili`.

### Task 12: E2E više nodeova preko WireGuarda

**Files:** `controller/src/test/java/net/slavus/spaas/e2e/MultiNodeE2EIT.java`

- [ ] **Step 1: Test.** Postavka: dva privilegirana dind noda (edge i `n2`) s `wireguard-tools` i sshd-om (kao `SingleNodeE2EIT`). Ako host nema WireGuard modul (`/sys/module/wireguard` ili `modprobe wireguard`), test se preskače s `Assumptions`. Koraci:
  1. init s edgeom; `WireguardService.setupNode` za edge i `n2`; handshake < 60 s
  2. servis `whoami` na `n2` s domenom; Caddy na edgeu (TLS internal) vraća odgovor `whoami` s `n2`
  3. `ports` u composeu na `n2` su vezani samo na wg IP (`docker port` ne pokazuje `0.0.0.0`)
  4. dodavanje trećeg noda `n3` tijekom petlje zahtjeva prema servisu na `n2`: nijedan zahtjev ne padne (Review Focus 2)
  5. uklanjanje `n3`: peer nestaje s edgea, `n2` i dalje radi
  6. backup servisa na `n2` i vraćanje kao kopija na `n3` (prije uklanjanja `n3` u koraku 5)
- [ ] **Step 2:** Pokreni `controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=MultiNodeE2EIT`. Očekivano: PASS.
- [ ] **Step 3:** Commit: `test(e2e): više nodeova preko WireGuarda`.

### Task 13: E2E priprema noda na stvarnim distribucijama

**Files:**
- Create:
  - `controller/src/test/java/net/slavus/spaas/e2e/ProvisionE2EIT.java`
  - `controller/src/test/resources/provision/{ubuntu-24.04,rocky-9}/Dockerfile` (systemd kao PID 1, sshd, bez Dockera)
- [ ] **Step 1: Test** po distribuciji (parametriziran). Test se pokreće samo s `-Dspaas.it.provision=true`, jer treba internet za pakete. Koraci:
  1. kontejner sa systemd-om (privilegiran, `cgroupns=host`) i root lozinkom
  2. čarobnjak s lozinkom: ključ upisan, lozinka nakon koraka SSHD više ne radi, ključ radi
  3. svi koraci prolaze. Iznimke koje su u kontejneru nemoguće preskaču se zastavicom `SPAAS_IN_CONTAINER=1` u skripti i bilježe u izvještaju: zram, `timedatectl` i SELinux relabel.
  4. Docker radi, `spaas-node` radi, `daemon.json` je iz profila
  5. `--check` vraća 0; drugo pokretanje svih koraka ne mijenja ništa (Review Focus 4)
  6. ručna promjena `sshd_config.d/00-spaas.conf` daje odstupanje u `ProfileDriftService`
- [ ] **Step 2:** Pokreni `controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=ProvisionE2EIT -Dspaas.it.provision=true`. Očekivano: PASS.
- [ ] **Step 3:** Commit: `test(e2e): priprema noda na Ubuntu 24.04 i Rocky 9`.

### Task 14: Smještaj i Pregled klastera

**Files:**
- Modify: `repo/NodeConfig.java` (`schedulable`, zadano true), `api/NodeResource.java`, `routes/+page.svelte`, `routes/new/+page.svelte`
- Test: `NodeResourceTest`, `src/lib/home.test.ts`

**Interfaces:**
- **„Ne smještaj nove“ (cordon):**
  - `PUT /api/nodes/{n}/schedulable {value}` uz commit u `nodes/<n>.yml`
  - preporuka smještaja u čarobnjaku za novi servis preskače takve nodeove
  - ručni odabir uz upozorenje i dalje je moguć
- **Pregled, panel „Klaster“:**
  - nodeova/servisa, kontejnera, treba pažnju
  - RAM iskorišten i ukupno, iz `/proc/meminfo` (Task 3)
- **Pregled, „treba pažnju“** prikazuje sve izvore:
  - drift i neuspjela primjena (već postoji)
  - upozorenja backupa iz `ServiceSummary.attention`
  - stavke nodeova iz Taska 8
- [ ] **Step 1: Testovi:**
  - `cordonedNodeNotRecommended`
  - `homeShowsBackupAttention`
  - `clusterPanelSumsRam`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat: smještaj (cordon) i panel klastera na Pregledu`.

---

## Samoprovjera

- **Spec 8 (WireGuard):** Taskovi 1, 2, 3, 12. Swarm je u planu 8.
- **Spec 13:**
  - čarobnjak: Taskovi 6 i 11
  - preuzimanje i ojačavanje: Task 7
  - profili: Taskovi 4 i 5
  - SSH ključevi: Task 8 (povezivanje s korisnicima u planu 6)
  - ažuriranja OS-a: Task 9
  - odstupanje: Task 8
- **Spec 14:**
  - WG privatni ključ ostaje na nodeu: Task 2
  - SSH ključ backupa ostaje na nodeu: Task 10
  - lozinka za prvi pristup se ne sprema: Task 6
- **Spec 17:** Nodeovi, Detalj noda, Postavke → Profili, smještaj u čarobnjaku za novi servis: Task 11.
- **Spec 17a:** Hetzner slike: Task 13. Storage Box (SFTP): Task 10.
- **Ostaci plana 3 za plan 4:** Task 10 (SFTP, kopija na drugi node) i Task 6 (build imagea kao posao).
- **Ostaci plana 2 (ojačavanje preuzetog servera):** Task 7, a GUI za njega u Tasku 11.
- **Usporedba s mockupom (`prototip-v2.html`):** stavke koje prirodno pripadaju nodeovima dodane su u Taskove 6, 8, 9 i 11 te u novi Task 14. Ostalo je raspoređeno u `2026-11-11-spaas-plan-5-9-roadmap.md`.
