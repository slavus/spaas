# Native smoke test

Ručna provjera native imagea na putevima koje JVM testovi ne pokrivaju: SSH prijava na node (MINA SSHD)
i git preko `ssh://` (JGit + MINA), oboje s refleksijom i inicijalizacijom u runtimeu iz
`application.properties` i `NativeReflection`.

## Pokretanje

Iz korijena repoa:

```sh
controller/mvnw -f controller/pom.xml package -Dnative -Dquarkus.native.container-build=true -DskipTests
controller/src/test/native-smoke/smoke.sh
```

Treba Docker (privilegirani kontejner), `curl` i `jq`. Varijable: `BIN` (native binarni, zadano
`controller/target/*-runner`), `WORK` (radni direktorij), `SSH_PORT` (2222), `HTTP_PORT` (18080),
`KEEP=1` (node kontejner ostaje nakon testa).

## Što radi

1. Pokreće testni node (`controller/src/test/docker/node`, docker:dind + sshd) i u njemu bare repo
   `/srv/repo.git`, dostupan kao `ssh://root@127.0.0.1:<port>/srv/repo.git`.
2. Native `init` bez ovlaštenog ključa: TOFU host ključa git poslužitelja, izlaz 3 i ispis javnog ključa.
   Ključ se dodaje u `authorized_keys` na nodeu.
3. Native `init` ponovno: clone i push preko `ssh://`, otisak host ključa edge noda.
4. Caddy na nodeu kao u `SingleNodeE2EIT` (`caddy:2.10` umjesto `spaas-caddy`).
5. Native poslužitelj sa `SPAAS_REPO_URL`, prijava, `PUT /api/services/whoami` s `apply=true`
   (`traefik/whoami`, domena `who.test.local`).
6. Provjera: kontejner `whoami-whoami-1` radi na nodeu i odgovara kroz Caddy, commit je u repou.

Izlaz 0 i zadnja linija `SMOKE PROŠAO` znače uspjeh.
