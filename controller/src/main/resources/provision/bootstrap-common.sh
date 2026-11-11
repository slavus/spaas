# ---------------------------------------------------------------------------------------------------------------
# Zajednički dio skripte pripreme (resurs provision/bootstrap-common.sh, BootstrapRenderer).
#
# Svaki korak uspoređuje željeno i postojeće stanje prije bilo kakve promjene, pa drugo pokretanje ne mijenja ništa
# i ne restartira nijednu uslugu. S --check se ništa ne mijenja (ni paketi ni repozitoriji): za svaku razliku
# ispisuje se JSON linija {"step","item","want","have"} na stdout, a izlaz je 0 (nema razlika) ili 3 (ima ih).
# Ostali izlazni kodovi su greške.
#
# Varijable okoline:
#   SPAAS_IN_CONTAINER=1  node je kontejner sa systemd-om (e2e test): zram, timedatectl i SELinux se preskaču i
#                         bilježe kao preskočeni ("skipped": true u --check).
#   SPAAS_ROOT            prefiks svih putanja na disku. Postoji SAMO zbog testova (BootstrapScriptRunTest, lažni
#                         alati u PATH-u); u produkciji je prazan i kontroler ga nikad ne postavlja. Naredbe
#                         sustava (systemctl, dnf, nft...) ga ne poznaju, pa izvan testova nema smisla.
# ---------------------------------------------------------------------------------------------------------------

umask 022
PATH="$PATH:/usr/local/sbin:/usr/sbin:/sbin"

R="${SPAAS_ROOT:-}"
IN_CONTAINER="${SPAAS_IN_CONTAINER:-0}"

CHECK=0
ONLY=""
SKIP_UPGRADE=0
DIFF=0
FILE_CHANGED=0
TMPD=""

# 00-: sshd uzima prvu vrijednost, a drop-inovi se čitaju abecedno (50-cloud-init.conf, RHEL 01-permitrootlogin.conf)
SSHD_DROPIN=/etc/ssh/sshd_config.d/00-spaas.conf
SSHD_DROPIN_OLD=/etc/ssh/sshd_config.d/50-spaas.conf
SSHD_HEADER='# spaas: ojačavanje sshd-a iz profila (generirano; ne mijenjaj ručno)'
NFT_FILE=/etc/nftables.d/spaas.nft
NFT_STATE=/etc/spaas/firewall.sha256
UPGRADE_DONE=/etc/spaas/first-upgrade.done
SHA_FILE=/etc/spaas/bootstrap.sha256
# Odstupanja prihvaćena u git (driftAccepted u nodes/<n>.yml): korak, stavka i vrijednost na nodeu odvojeni
# tabulatorom, redak po stavci. Zapisuje ih kontroler prije ponovne primjene; primjena ih ne vraća.
ACCEPTED_FILE=/etc/spaas/drift-accepted.tsv
DOCKER_PACKAGES=(docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin)

# --- ispis ------------------------------------------------------------------------------------------------------

# U --check je stdout rezerviran za JSON linije, pa poruke idu na stderr.
log() {
  if [ "$CHECK" = 1 ]; then printf 'spaas: %s\n' "$*" >&2; else printf 'spaas: %s\n' "$*"; fi
}

warn() {
  printf 'spaas: UPOZORENJE: %s\n' "$*" >&2
}

die() {
  printf 'spaas: GREŠKA: %s\n' "$*" >&2
  exit 1
}

run() {
  log "+ $*"
  "$@"
}

# Svjež cloud server: cloud-init u prvim minutama sam pokreće apt/dnf (paketi, ažuriranja) i drži bravu paketa.
# Prije prvog poziva upravitelja paketa čeka se da završi (najviše 10 min; greška cloud-inita ne zaustavlja skriptu).
# U --check se ne čeka (provjera ne zove upravitelja paketa).
CLOUD_INIT_WAITED=0
wait_cloud_init() {
  if [ "$CHECK" = 1 ] || [ "$CLOUD_INIT_WAITED" = 1 ]; then return 0; fi
  CLOUD_INIT_WAITED=1
  if command -v cloud-init >/dev/null 2>&1; then
    log "čekam da cloud-init završi (najviše 10 min)"
    timeout 600 cloud-init status --wait >/dev/null 2>&1 || true
  fi
}

json_str() {
  local s=${1//\\/\\\\}
  s=${s//\"/\\\"}
  s=${s//$'\n'/\\n}
  s=${s//$'\r'/\\r}
  s=${s//$'\t'/\\t}
  printf '"%s"' "$(printf '%s' "$s" | tr -d '\000-\037')"
}

# need <korak> <stavka> <želi> <ima>: 0 ako stanje treba promijeniti (samo bez --check). U --check razliku ispisuje
# kao JSON liniju i vraća 1, pa pozivatelj nikad ne mijenja stanje.
need() {
  [ "$3" = "$4" ] && return 1
  if [ "$CHECK" != 1 ] && accepted "$1" "$2" "$4"; then
    log "$1: $2: $4 ostaje (prihvaćeno odstupanje u gitu)"
    return 1
  fi
  if [ "$CHECK" = 1 ]; then
    DIFF=1
    printf '{"step":%s,"item":%s,"want":%s,"have":%s}\n' "$(json_str "$1")" "$(json_str "$2")" \
      "$(json_str "$3")" "$(json_str "$4")"
    return 1
  fi
  log "$1: $2: $4 -> $3"
  return 0
}

# accepted <korak> <stavka> <ima>: je li ova vrijednost stavke prihvaćena u git ($ACCEPTED_FILE). Sigurnosni koraci
# se nikad ne prihvaćaju (i kad bi ih datoteka navodila); provjera (--check) ih uvijek ispisuje, a kontroler ih označava.
accepted() {
  case "$1" in
    sshd|firewall|fail2ban|keys|selinux|spaas_dirs|wireguard|repos|bootstrap) return 1 ;;
  esac
  [ -f "$R$ACCEPTED_FILE" ] || return 1
  grep -qxF -- "$1"$'\t'"$2"$'\t'"$3" "$R$ACCEPTED_FILE"
}

# skipped <korak> <stavka> <želi>: stavka koja se u kontejneru (SPAAS_IN_CONTAINER=1) ne može primijeniti.
skipped() {
  if [ "$CHECK" = 1 ]; then
    printf '{"step":%s,"item":%s,"want":%s,"have":%s,"skipped":true}\n' "$(json_str "$1")" "$(json_str "$2")" \
      "$(json_str "$3")" "$(json_str "preskočeno (SPAAS_IN_CONTAINER=1)")"
  else
    log "$1: $2: preskočeno (SPAAS_IN_CONTAINER=1)"
  fi
}

# --- datoteke ---------------------------------------------------------------------------------------------------

# b64file <ime> <base64>: sadržaj iz skripte u privremenu datoteku $TMPD/<ime> (bez heredoca i bez interpolacije).
b64file() {
  printf '%s' "$2" | base64 -d > "$TMPD/$1"
}

octal() {
  printf '%o' "$((8#$1))"
}

file_sig() {
  if [ -f "$1" ]; then
    printf 'sha256:%s mode:%s' "$(sha256sum < "$1" | cut -c1-16)" "$(stat -c %a "$1")"
  elif [ -e "$1" ]; then
    printf 'nije obična datoteka'
  else
    printf 'missing'
  fi
}

# ensure_file <korak> <putanja> <mode> <izvor>: datoteka mora imati sadržaj izvora i mode; FILE_CHANGED=1 ako je
# upisana.
ensure_file() {
  local step=$1 path=$2 mode=$3 src=$4
  FILE_CHANGED=0
  if need "$step" "$path" "sha256:$(sha256sum < "$src" | cut -c1-16) mode:$(octal "$mode")" "$(file_sig "$R$path")"
  then
    install -D -m "$mode" "$src" "$R$path"
    FILE_CHANGED=1
  fi
}

# ensure_file_validated <korak> <putanja> <mode> <izvor> <naredba...>: kao ensure_file, ali nakon upisa pokreće
# provjeru; ako ne prođe, vraća prethodnu datoteku (ili je briše) i prekida.
ensure_file_validated() {
  local step=$1 path=$2 mode=$3 src=$4 had=0 old
  shift 4
  old="$TMPD/old.$(printf '%s' "$path" | tr '/' '_')"
  if [ -f "$R$path" ]; then
    cp -p "$R$path" "$old"
    had=1
  fi
  ensure_file "$step" "$path" "$mode" "$src"
  if [ "$FILE_CHANGED" = 1 ] && ! run "$@"; then
    if [ "$had" = 1 ]; then cp -p "$old" "$R$path"; else rm -f "$R$path"; fi
    die "$path nije prošao provjeru ($*); vraćeno je prethodno stanje"
  fi
}

# dir_mode <korak> <putanja> <mode>
dir_mode() {
  local step=$1 path=$2 mode=$3 have=missing
  if [ -d "$R$path" ]; then
    have="dir mode:$(stat -c %a "$R$path")"
  elif [ -e "$R$path" ]; then
    have="nije direktorij"
  fi
  if need "$step" "$path" "dir mode:$(octal "$mode")" "$have"; then
    if [ "$have" = "nije direktorij" ]; then die "$path postoji, ali nije direktorij"; fi
    mkdir -p "$R$path"
    chmod "$mode" "$R$path"
  fi
}

# Vrijednost KLJUČ=vrijednost iz datoteke (os-release, selinux/config, firewalld.conf), bez navodnika.
conf_value() {
  local v=""
  if [ -f "$1" ]; then v="$(sed -n "s/^$2=//p" "$1" | head -n 1 | tr -d "\"'")"; fi
  printf '%s' "$v"
}

os_field() {
  conf_value "$R/etc/os-release" "$1"
}

# --- usluge i paketi --------------------------------------------------------------------------------------------

svc_state() {
  local s=""
  s="$(systemctl "$1" "$2" 2>/dev/null | head -n 1)" || true
  printf '%s' "${s:-unknown}"
}

svc_active() {
  systemctl is-active --quiet "$1" 2>/dev/null
}

# svc_ensure <korak> <jedinica>: omogućena i pokrenuta (bez restarta ako već radi).
svc_ensure() {
  if need "$1" "$2 enabled" enabled "$(svc_state is-enabled "$2")"; then run systemctl enable "$2"; fi
  if need "$1" "$2 active" active "$(svc_state is-active "$2")"; then run systemctl start "$2"; fi
}

# ensure_packages <korak> <paket...>: instalira samo pakete koji nedostaju, jednom naredbom.
ensure_packages() {
  local step=$1 p
  local missing=()
  shift
  for p in "$@"; do
    if need "$step" "paket $p" installed "$(pkg_state "$p")"; then missing+=("$p"); fi
  done
  if [ "${#missing[@]}" -gt 0 ]; then pkg_install "${missing[@]}"; fi
}

# --- koraci -----------------------------------------------------------------------------------------------------

# Blok spaas ključeva u authorized_keys: tuđe linije ostaju gdje jesu; blok se zamjenjuje na mjestu ili dodaje na
# kraj. Neispravan blok (nezatvoren, ponovljen) zaustavlja skriptu, jer bi zamjena mogla obrisati tuđe linije.
ak_merge() {
  local cur=$1 block=$2 starts ends
  if [ ! -s "$cur" ]; then
    cat "$block"
    return 0
  fi
  starts="$(grep -c -x -F '# >>> spaas' "$cur")" || true
  ends="$(grep -c -x -F '# <<< spaas' "$cur")" || true
  if [ "$starts" = 0 ] && [ "$ends" = 0 ]; then
    cat "$cur"
    if [ -n "$(tail -c 1 "$cur")" ]; then echo; fi
    cat "$block"
  elif [ "$starts" = 1 ] && [ "$ends" = 1 ] \
    && [ "$(grep -n -x -F '# >>> spaas' "$cur" | cut -d: -f1)" -lt "$(grep -n -x -F '# <<< spaas' "$cur" | cut -d: -f1)" ]
  then
    awk -v bf="$block" '
      $0 == "# >>> spaas" { while ((getline l < bf) > 0) print l; skip = 1; next }
      $0 == "# <<< spaas" { skip = 0; next }
      !skip { print }' "$cur"
  else
    die "/root/.ssh/authorized_keys ima neispravan spaas blok (oznake '# >>> spaas' i '# <<< spaas'); popravi ga ručno"
  fi
}

# Retci bloka spaas s ključem korisnika (komentar spaas-user:<ime>) bez sebe: upisuje ih kontroler mimo skripte.
ak_without_users() {
  awk '
    $0 == "# >>> spaas" { inb = 1; print; next }
    $0 == "# <<< spaas" { inb = 0; print; next }
    inb && $NF ~ /^spaas-user:/ { next }
    { print }' "$1"
}

# Pokretanje skripte zamjenjuje blok, pa privremeno uklanja ključeve korisnika (sljedeći upis kontrolera ih vraća).
# Provjera (--check) ih ne smatra odstupanjem.
step_keys() {
  local ak="/root/.ssh/authorized_keys"
  dir_mode keys /root/.ssh 700
  b64file keys.block "$AUTHORIZED_KEYS_B64"
  ak_merge "$R$ak" "$TMPD/keys.block" > "$TMPD/keys.want"
  if [ "$CHECK" = 1 ] && [ -f "$R$ak" ]; then
    ak_without_users "$R$ak" > "$TMPD/keys.have"
    chmod "$(stat -c %a "$R$ak")" "$TMPD/keys.have"
    need keys "$ak" "sha256:$(sha256sum < "$TMPD/keys.want" | cut -c1-16) mode:600" "$(file_sig "$TMPD/keys.have")" \
      || true
    return 0
  fi
  ensure_file keys "$ak" 0600 "$TMPD/keys.want"
}

upgrade_marker() {
  mkdir -p "$R/etc/spaas"
  chmod 700 "$R/etc/spaas"
  printf '%s %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$1" > "$R$UPGRADE_DONE"
}

# Prvo ažuriranje sustava (spec 13, korak 3) radi se jednom (oznaka $UPGRADE_DONE); kasnija ažuriranja idu kroz
# ažuriranja OS-a (kontroler) i automatska sigurnosna ažuriranja. --skip-upgrade (preuzeti server) ga trajno
# preskače i to bilježi u oznaci; izričit --step upgrade ga ipak radi.
step_upgrade() {
  if [ "$CHECK" = 1 ]; then
    if [ "$SKIP_UPGRADE" = 0 ] && [ ! -f "$R$UPGRADE_DONE" ]; then
      need upgrade "prvo ažuriranje sustava" napravljeno "nije napravljeno" || true
    fi
    return 0
  fi
  if [ "$SKIP_UPGRADE" = 1 ]; then
    log "upgrade: preskočeno (--skip-upgrade)"
    if [ ! -f "$R$UPGRADE_DONE" ]; then upgrade_marker "preskočeno (--skip-upgrade)"; fi
    return 0
  fi
  if [ -f "$R$UPGRADE_DONE" ] && [ "$ONLY" != upgrade ]; then
    log "upgrade: prvo ažuriranje je već napravljeno ili preskočeno ($UPGRADE_DONE)"
    return 0
  fi
  upgrade_system
  upgrade_marker napravljeno
}

step_packages() {
  ensure_packages packages "${PACKAGES[@]}"
}

# Putanja do dockerd ili prazno. Uz SPAAS_ROOT (samo testovi) traži se ispod njega, da Docker računala na kojem
# se testovi izvode ne utječe na ishod.
dockerd_bin() {
  if [ -n "$R" ]; then
    if [ -x "$R/usr/bin/dockerd" ]; then echo "$R/usr/bin/dockerd"; fi
  else
    command -v dockerd 2>/dev/null || true
  fi
}

# Docker iz drugog izvora (docker.io, moby): dockerd postoji, a paket docker-ce nije instaliran.
docker_foreign() {
  [ -n "$(dockerd_bin)" ] && [ "$(pkg_state docker-ce)" != installed ]
}

# Docker CE samo ako na nodeu nema Dockera; postojeći Docker iz drugog izvora se ne dira.
docker_install() {
  if docker_foreign; then
    log "docker: Docker je instaliran izvan paketa docker-ce; paketi se ne mijenjaju"
    return 0
  fi
  ensure_packages docker "${DOCKER_PACKAGES[@]}"
}

python_bin() {
  if command -v python3 >/dev/null 2>&1; then
    command -v python3
  elif [ -x /usr/libexec/platform-python ]; then
    echo /usr/libexec/platform-python
  fi
}

# Spajanje daemon.json: postojeći ključevi ostaju, ključevi profila pobjeđuju (mape se spajaju duboko). Argumenti:
# postojeći, profil, izlaz. Na stdout: "danger <ključ>" za promjenu ključa koji seli podatke ili mreže kontejnera i
# "restart <ključ>" za promjenu koju Docker ne preuzima reloadom (SIGHUP).
DOCKER_MERGE_PY='
import json, sys
DANGER = {"data-root", "storage-driver", "bip", "default-address-pools", "hosts"}
RELOADABLE = {"debug", "labels", "live-restore", "max-concurrent-downloads", "max-concurrent-uploads",
              "max-download-attempts", "default-runtime", "runtimes", "authorization-plugins",
              "insecure-registries", "registry-mirrors", "shutdown-timeout", "features"}
old_path, profile_path, out_path = sys.argv[1:4]
try:
    with open(old_path) as f:
        text = f.read()
except FileNotFoundError:
    text = ""
try:
    old = json.loads(text) if text.strip() else {}
except ValueError as e:
    sys.exit("postojeći /etc/docker/daemon.json nije ispravan JSON (%s); popravi ga ručno" % e)
if not isinstance(old, dict):
    sys.exit("postojeći /etc/docker/daemon.json nije JSON objekt; popravi ga ručno")
with open(profile_path) as f:
    profile = json.load(f)
def merge(a, b):
    out = dict(a)
    for k, v in b.items():
        out[k] = merge(out[k], v) if isinstance(v, dict) and isinstance(out.get(k), dict) else v
    return out
new = merge(old, profile)
with open(out_path, "w") as f:
    f.write(json.dumps(new, indent=2, sort_keys=True) + "\n")
for k in sorted(set(old) | set(new)):
    if old.get(k) != new.get(k):
        if k in DANGER:
            print("danger " + k)
        if k not in RELOADABLE:
            print("restart " + k)
'

PY=""
ROLLBACK=""

# data-root iz daemon.json (zadano /var/lib/docker), za provjeru kontejnera dok Docker ne radi.
docker_data_root() {
  local d="" py="${PY:-$(python_bin)}"
  if [ -n "$py" ] && [ -f "$1" ]; then
    d="$("$py" -I -c '
import json, sys
try:
    v = json.load(open(sys.argv[1])).get("data-root")
    print(v if isinstance(v, str) and v.startswith("/") else "")
except Exception:
    print("")
' "$1" 2>/dev/null)" || d=""
  fi
  printf '%s' "${d:-/var/lib/docker}"
}

# Ima li Docker kontejnera (i zaustavljenih). Ako se to ne može utvrditi (Docker radi, a docker ps ne), smatra
# se da ih ima (fail closed): Docker se tada ne restarta i opasni ključevi daemon.json se ne mijenjaju. Uz to se
# gleda direktorij kontejnera ispod data-root iz daemon.json ($1, zadano trenutni /etc/docker/daemon.json).
has_containers() {
  local ids="" dir
  if svc_active docker; then
    if ! command -v docker >/dev/null 2>&1 || ! ids="$(docker ps -aq 2>/dev/null)"; then
      warn "popis kontejnera (docker ps) nije dostupan; smatra se da kontejneri postoje"
      return 0
    fi
    if [ -n "$ids" ]; then return 0; fi
  fi
  dir="$(docker_data_root "${1:-$R/etc/docker/daemon.json}")/containers"
  [ -d "$R$dir" ] && [ -n "$(ls -A "$R$dir" 2>/dev/null)" ]
}

docker_live_restore() {
  local v=""
  v="$(docker info --format '{{.LiveRestoreEnabled}}' 2>/dev/null)" || v=""
  printf '%s' "${v:-unknown}"
}

# Povratak na stari daemon.json; ako je reload već uključio live-restore, stari dobiva i live-restore: true
# (ROLLBACK), da sljedeći restart ne zaustavi kontejnere.
docker_restore_config() {
  if [ -n "$ROLLBACK" ]; then
    cp "$ROLLBACK" "$R/etc/docker/daemon.json"
  elif [ -f "$TMPD/daemon.json.old" ]; then
    cp -p "$TMPD/daemon.json.old" "$R/etc/docker/daemon.json"
  else
    rm -f "$R/etc/docker/daemon.json"
  fi
}

docker_rollback_with_live_restore() {
  printf '{"live-restore": true}\n' > "$TMPD/live-restore.json"
  if "$PY" -I -c "$DOCKER_MERGE_PY" "$TMPD/daemon.json.old" "$TMPD/live-restore.json" "$TMPD/daemon.json.rollback" \
    > /dev/null; then
    ROLLBACK="$TMPD/daemon.json.rollback"
  fi
}

# Docker radi, a daemon.json je promijenjen. Promjene koje Docker preuzima reloadom idu samo reloadom. Za ostale
# treba restart: ako ima kontejnera, live-restore se najprije uključuje reloadom i provjerava (docker info), da
# restart ne zaustavi kontejnere. Neuspjeli restart vraća stari daemon.json i ponovno pokreće Docker.
docker_apply_config() {
  local restart=0 containers=0 lr
  if grep -q '^restart ' "$TMPD/daemon.changes"; then restart=1; fi
  if has_containers "$TMPD/daemon.json.old"; then containers=1; fi
  lr="$(docker_live_restore)"
  if [ "$lr" = unknown ]; then
    warn "stanje Dockera (docker info) nije dostupno; smatra se da kontejneri postoje"
    containers=1
  fi
  if [ "$restart" = 0 ] || [ "$lr" != true ]; then
    if ! run systemctl reload docker; then
      docker_restore_config
      run systemctl reload docker || true
      die "systemctl reload docker nije uspio; vraćen je stari /etc/docker/daemon.json"
    fi
    if [ "$lr" != true ] && [ "$(docker_live_restore)" = true ]; then docker_rollback_with_live_restore; fi
  fi
  if [ "$restart" = 0 ]; then return 0; fi
  if [ "$containers" = 1 ] && [ "$(docker_live_restore)" != true ]; then
    docker_restore_config
    run systemctl reload docker || true
    die "live-restore nije uključen ni nakon reloada; Docker se ne restarta jer bi zaustavio kontejnere (vraćen je stari /etc/docker/daemon.json)"
  fi
  if ! run systemctl restart docker; then
    docker_restore_config
    run systemctl restart docker || warn "Docker se ne pokreće ni sa starim daemon.json"
    die "Docker se nije pokrenuo s novim daemon.json; vraćen je stari i Docker je ponovno pokrenut"
  fi
}

# daemon.json: spojen s postojećim; Docker se dira samo kad se datoteka promijenila i Docker radi.
step_docker() {
  local danger dockerd k
  docker_install
  b64file daemon.profile.json "$DAEMON_JSON_B64"
  rm -f "$TMPD/daemon.json.old"
  ROLLBACK=""
  if [ -f "$R/etc/docker/daemon.json" ]; then cp -p "$R/etc/docker/daemon.json" "$TMPD/daemon.json.old"; fi
  PY="$(python_bin)"
  if [ -z "$PY" ]; then
    if [ "$CHECK" = 0 ]; then die "python3 nije dostupan za spajanje /etc/docker/daemon.json"; fi
    log "docker: python3 nije dostupan; daemon.json se uspoređuje sa samim profilom"
    cp "$TMPD/daemon.profile.json" "$TMPD/daemon.json"
    : > "$TMPD/daemon.changes"
  elif ! "$PY" -I -c "$DOCKER_MERGE_PY" "$R/etc/docker/daemon.json" "$TMPD/daemon.profile.json" "$TMPD/daemon.json" \
    > "$TMPD/daemon.changes" 2> "$TMPD/daemon.err"; then
    if [ "$CHECK" = 1 ]; then
      need docker /etc/docker/daemon.json "ispravan JSON spojen s profilom" \
        "neispravan: $(head -n 1 "$TMPD/daemon.err")" || true
      svc_ensure docker docker
      return 0
    fi
    die "$(head -n 1 "$TMPD/daemon.err"); daemon.json se ne može spojiti s profilom, ništa nije promijenjeno"
  fi
  danger="$(sed -n 's/^danger //p' "$TMPD/daemon.changes" | tr '\n' ' ')"
  if [ -n "$danger" ] && has_containers "$TMPD/daemon.json.old"; then
    if [ "$CHECK" = 0 ]; then
      die "profil mijenja ${danger% } u /etc/docker/daemon.json, a Docker već ima kontejnere (ili se to ne može provjeriti); podaci ili mreže kontejnera bi se izgubili, ništa nije promijenjeno"
    fi
    for k in $danger; do
      need docker "daemon.json $k" "nepromijenjen (Docker ima kontejnere)" "profil ga mijenja" || true
    done
  fi
  dockerd="$(dockerd_bin)"
  if [ "$CHECK" = 0 ] && [ -n "$dockerd" ] && "$dockerd" --help 2>/dev/null | grep -- '--validate' >/dev/null; then
    "$dockerd" --validate --config-file "$TMPD/daemon.json" >/dev/null || die "spojeni daemon.json nije ispravan"
  fi
  ensure_file docker /etc/docker/daemon.json 0644 "$TMPD/daemon.json"
  if [ "$FILE_CHANGED" = 1 ] && svc_active docker; then docker_apply_config; fi
  svc_ensure docker docker
}

# Učinkovite vrijednosti (sshd -T): sshd uzima prvu vrijednost, pa drop-in koji se čita prije 50-spaas.conf (npr.
# 50-cloud-init.conf) može nadjačati profil. Vremena (1m...) sshd -T ispisuje u sekundama, pa se ne uspoređuju.
sshd_effective() {
  local i key want have
  if ! command -v sshd >/dev/null 2>&1; then return 0; fi
  if ! sshd -T > "$TMPD/sshd.effective" 2>/dev/null; then
    log "sshd: sshd -T nije uspio; učinkovite vrijednosti se ne provjeravaju"
    return 0
  fi
  for ((i = 0; i < ${#SSHD_CONF[@]}; i += 2)); do
    key="${SSHD_CONF[i],,}"
    want="${SSHD_CONF[i + 1],,}"
    case "$want" in *[0-9][smhdw]) continue ;; esac
    have="$(awk -v k="$key" '$1 == k { $1 = ""; sub(/^ /, ""); print tolower($0); exit }' "$TMPD/sshd.effective")"
    if [ "$have" = without-password ]; then have=prohibit-password; fi
    if need sshd "sshd -T $key" "$want" "${have:-nije postavljeno}"; then
      warn "sshd: $key je '${have:-nije postavljeno}', a profil traži '$want'; vrijednost postavlja datoteka koju sshd čita prije $SSHD_DROPIN"
    fi
  done
}

# Drop-in i sshd -t; reload (i provjeru novom sesijom) radi kontroler, nikad ova skripta.
step_sshd() {
  local i old=missing
  printf '%s\n' "$SSHD_HEADER" > "$TMPD/sshd.conf"
  for ((i = 0; i < ${#SSHD_CONF[@]}; i += 2)); do
    printf '%s %s\n' "${SSHD_CONF[i]}" "${SSHD_CONF[i + 1]}" >> "$TMPD/sshd.conf"
  done
  ensure_file_validated sshd "$SSHD_DROPIN" 0600 "$TMPD/sshd.conf" sshd -t
  # stari spaas drop-in (50-spaas.conf) se miče samo ako je naš (zaglavlje); tuđa datoteka istog imena ostaje
  if [ -f "$R$SSHD_DROPIN_OLD" ] && [ "$(head -n 1 "$R$SSHD_DROPIN_OLD")" = "$SSHD_HEADER" ]; then
    old="stari spaas drop-in"
  fi
  if need sshd "$SSHD_DROPIN_OLD" missing "$old"; then
    cp -p "$R$SSHD_DROPIN_OLD" "$TMPD/sshd.old-dropin"
    rm -f "$R$SSHD_DROPIN_OLD"
    if ! run sshd -t; then
      cp -p "$TMPD/sshd.old-dropin" "$R$SSHD_DROPIN_OLD"
      die "sshd -t ne prolazi bez $SSHD_DROPIN_OLD; vraćen je"
    fi
  fi
  sshd_effective
}

F2B_LOG=/var/log/fail2ban.log

step_fail2ban() {
  b64file jail.local "$FAIL2BAN_B64"
  # Jail recidive čita log fail2bana. Paket na RHEL-u ne pokreće uslugu, pa na novom nodeu log još ne postoji, a
  # fail2ban-client -t (i pokretanje) bez njega ne prolazi; prazan log je ono što bi fail2ban sam stvorio.
  if [ "$CHECK" = 0 ] && grep -qx '\[recidive\]' "$TMPD/jail.local" && [ ! -e "$R$F2B_LOG" ]; then
    log "fail2ban: $F2B_LOG: missing -> prazan (za jail recidive)"
    install -D -m 0600 /dev/null "$R$F2B_LOG"
    if [ "$IN_CONTAINER" != 1 ] && command -v selinuxenabled >/dev/null 2>&1 && selinuxenabled; then
      run restorecon "$F2B_LOG"
    fi
  fi
  if [ "$CHECK" = 0 ] && command -v fail2ban-client >/dev/null 2>&1; then
    ensure_file_validated fail2ban /etc/fail2ban/jail.d/spaas.local 0644 "$TMPD/jail.local" fail2ban-client -t
  else
    ensure_file fail2ban /etc/fail2ban/jail.d/spaas.local 0644 "$TMPD/jail.local"
  fi
  if [ "$FILE_CHANGED" = 1 ] && svc_active fail2ban; then run systemctl reload fail2ban; fi
  svc_ensure fail2ban fail2ban
}

# Tablica inet spaas (nftables) postoji na obje obitelji: na Debianu filtrira ulaz, a na obje ograničava objavljene
# portove kontejnera (Docker ih DNAT-om šalje mimo ulaznog lanca). Učitava je vlastita jedinica spaas-firewall
# (nikad "flush ruleset" ni restart nftables.service, koji bi obrisali pravila Dockera).
nft_unit() {
  printf '%s\n' \
    '# spaas: vatrozid noda (tablica inet spaas); generirano, ne mijenjaj ručno' \
    '[Unit]' \
    'Description=spaas vatrozid (nftables tablica inet spaas)' \
    'DefaultDependencies=no' \
    'After=local-fs.target nftables.service firewalld.service' \
    'Before=network-pre.target docker.service shutdown.target' \
    'Wants=network-pre.target' \
    'Conflicts=shutdown.target' \
    '' \
    '[Service]' \
    'Type=oneshot' \
    'RemainAfterExit=yes' \
    "ExecStart=/usr/sbin/nft -f $NFT_FILE" \
    '' \
    '[Install]' \
    'WantedBy=multi-user.target' > "$TMPD/spaas-firewall.service"
}

# Portovi na kojima sshd stvarno sluša (sshd -T) moraju biti među dopuštenima, inače bi deny zaključao kontroler
# (npr. sshPort noda nije port sshd-a, ili je sshd iza NAT-a na drugom portu). Provjerava se prije svake promjene.
# Portovi SSH-a: uz aktivan ssh.socket (Ubuntu 24.04, socket activation) sluša socket (ListenStream), a Port iz
# sshd_config se ne koristi; inače sshd -T (port i listenaddress host:port ili [v6]:port).
ssh_listen_ports() {
  if svc_active ssh.socket; then
    systemctl show ssh.socket -p Listen --value 2>/dev/null | grep -oE ':[0-9]+ \(Stream' | grep -oE '[0-9]+' || true
    return 0
  fi
  sshd -T 2>/dev/null | awk '
    $1 == "port" { print $2 }
    $1 == "listenaddress" && match($2, /:[0-9]+$/) { print substr($2, RSTART + 1) }' || true
}

ssh_ports_guard() {
  local ports p a ok
  if [ "$FIREWALL_POLICY" != deny ]; then return 0; fi
  ports="$(ssh_listen_ports | sort -u)" || ports=""
  if [ -z "$ports" ]; then
    if [ "$CHECK" = 1 ]; then
      need firewall "sshd port" poznat "nije utvrđen (sshd -T / ssh.socket)" || true
      return 0
    fi
    die "port na kojem sshd sluša nije utvrđen (sshd -T / ssh.socket); vatrozid se ne mijenja da se ne zaključa pristup"
  fi
  for p in $ports; do
    ok=no
    for a in "${FW_TCP[@]}"; do
      if [ "$a" = "$p" ]; then ok=yes; fi
      # raspon od-do (portovi preuzetog servera iz revizije)
      case "$a" in
        *-*) if [ "$p" -ge "${a%-*}" ] && [ "$p" -le "${a#*-}" ]; then ok=yes; fi ;;
      esac
    done
    if [ "$ok" = yes ]; then continue; fi
    if [ "$CHECK" = 1 ]; then
      need firewall "sshd port $p" dopušten "nije u vatrozidu" || true
    else
      die "sshd sluša na portu $p koji vatrozid ne bi dopustio (tcp: ${FW_TCP[*]}); vatrozid se ne mijenja. Uskladi sshPort noda s portom sshd-a."
    fi
  done
}

nft_live_sum() {
  local t=""
  t="$(nft list table inet spaas 2>/dev/null)" || t=""
  if [ -z "$t" ]; then printf missing; else printf '%s\n' "$t" | sha256sum | cut -c1-16; fi
}

step_firewall() {
  local nft_changed live stored
  ssh_ports_guard
  firewall_family
  b64file spaas.nft "$NFT_B64"
  if [ "$CHECK" = 0 ] && ! cmp -s "$TMPD/spaas.nft" "$R$NFT_FILE"; then
    run nft -c -f "$TMPD/spaas.nft" || die "pravila vatrozida nisu ispravna (nft -c)"
  fi
  ensure_file firewall "$NFT_FILE" 0600 "$TMPD/spaas.nft"
  nft_changed=$FILE_CHANGED
  nft_unit
  ensure_file firewall /etc/systemd/system/spaas-firewall.service 0644 "$TMPD/spaas-firewall.service"
  if [ "$FILE_CHANGED" = 1 ]; then run systemctl daemon-reload; fi
  if need firewall "spaas-firewall.service enabled" enabled "$(svc_state is-enabled spaas-firewall.service)"; then
    run systemctl enable spaas-firewall.service
  fi
  # učitana tablica mora biti ona iz datoteke: sažetak ispisa (nft list) zapisuje se pri učitavanju, pa ručna
  # promjena pravila ili nedostajuća tablica daju odstupanje
  live="$(nft_live_sum)"
  stored="$(cat "$R$NFT_STATE" 2>/dev/null)" || stored=""
  if need firewall "nft tablica inet spaas" "${stored:-učitana iz $NFT_FILE}" "$live" || [ "$nft_changed" = 1 ]
  then
    run nft -f "$R$NFT_FILE"
    mkdir -p "$R/etc/spaas"
    chmod 700 "$R/etc/spaas"
    nft_live_sum > "$R$NFT_STATE"
  fi
}

# Ključ i wg0.conf piše kontroler (WireguardService); ovdje samo alat i direktorij.
step_wireguard() {
  if need wireguard "wg" installed "$(if command -v wg >/dev/null 2>&1; then echo installed; else echo missing; fi)"
  then
    pkg_install wireguard-tools
  fi
  dir_mode wireguard /etc/wireguard 700
}

system_zram() {
  if [ -z "$ZRAM_PERCENT" ]; then return 0; fi
  if [ "$IN_CONTAINER" = 1 ]; then
    skipped system /etc/systemd/zram-generator.conf "zram ${ZRAM_PERCENT}%"
    return 0
  fi
  printf '# spaas: zram swap iz profila (generirano)\n[zram0]\nzram-size = ram * %s / 100\n' "$ZRAM_PERCENT" \
    > "$TMPD/zram-generator.conf"
  ensure_file system /etc/systemd/zram-generator.conf 0644 "$TMPD/zram-generator.conf"
  if [ "$FILE_CHANGED" = 1 ]; then
    run systemctl daemon-reload
    if svc_active systemd-zram-setup@zram0.service; then
      log "system: zram već radi; nova veličina vrijedi nakon ponovnog pokretanja"
    elif ! run systemctl start systemd-zram-setup@zram0.service; then
      warn "zram se nije pokrenuo; vrijedi nakon ponovnog pokretanja"
    fi
  fi
}

# ROOT_SHELL (npr. fish) je shell za interaktivnu prijavu korisnika root: pokreće ga /root/.bashrc (blok između
# oznaka spaas), a login shell ostaje /bin/bash, jer kontroler i alati izvode naredbe kroz POSIX shell. Ako je stari
# profil postavio ROOT_SHELL kao login shell (usermod), vraća se na /bin/bash.
system_root_shell() {
  local have bashrc=/root/.bashrc
  if [ -z "$ROOT_SHELL" ]; then return 0; fi
  have="$(getent passwd root 2>/dev/null | cut -d: -f7)" || true
  if [ -n "$have" ] && [ "${have##*/}" = "$ROOT_SHELL" ]; then
    if need system "login shell korisnika root" /bin/bash "$have"; then
      run usermod -s /bin/bash root
    fi
  fi
  if [ -f "$R$bashrc" ]; then
    awk '/^# >>> spaas root-shell$/{skip=1} !skip{print} /^# <<< spaas root-shell$/{skip=0}' "$R$bashrc" \
      > "$TMPD/bashrc"
  else
    : > "$TMPD/bashrc"
  fi
  {
    echo '# >>> spaas root-shell'
    echo "[ -t 0 ] && case \$- in *i*) command -v $ROOT_SHELL >/dev/null && exec $ROOT_SHELL;; esac"
    echo '# <<< spaas root-shell'
  } >> "$TMPD/bashrc"
  ensure_file system "$bashrc" "$(if [ -f "$R$bashrc" ]; then stat -c %a "$R$bashrc"; else echo 0644; fi)" \
    "$TMPD/bashrc"
}

# Opcije mounta basePath (npr. noatime) samo kad je basePath zaseban mount: odmah (remount) i trajno (fstab).
system_mount_options() {
  local opts fopts o tmpf fstab="$R/etc/fstab"
  if [ "${#MOUNT_OPTIONS[@]}" -eq 0 ]; then return 0; fi
  opts="$(findmnt -n -o OPTIONS "$BASE_PATH" 2>/dev/null)" || opts=""
  if [ -z "$opts" ]; then
    log "system: $BASE_PATH nije zaseban mount; opcije mounta (${MOUNT_OPTIONS[*]}) se preskaču"
    return 0
  fi
  fopts="$(findmnt -s -n -o OPTIONS --tab-file "$fstab" "$BASE_PATH" 2>/dev/null)" || fopts=""
  for o in "${MOUNT_OPTIONS[@]}"; do
    if need system "mount $BASE_PATH $o" yes "$(if [[ ",$opts," == *",$o,"* ]]; then echo yes; else echo no; fi)"
    then
      run mount -o "remount,$o" "$BASE_PATH"
    fi
    if [ -z "$fopts" ]; then
      log "system: $BASE_PATH nije u /etc/fstab; opcija $o vrijedi do ponovnog pokretanja"
    elif need system "fstab $BASE_PATH $o" yes "$(if [[ ",$fopts," == *",$o,"* ]]; then echo yes; else echo no; fi)"
    then
      cp -p "$fstab" "$fstab.spaas-$(date -u +%Y%m%d%H%M%S)"
      # privremena datoteka u istom direktoriju pa mv: fstab je u svakom trenutku stari ili novi, nikad napola
      tmpf="$(mktemp "$R/etc/.fstab.spaas.XXXXXX")"
      awk -v mp="$BASE_PATH" -v opt="$o" '
        $1 !~ /^#/ && $2 == mp { $4 = $4 "," opt }
        { print }' "$fstab" > "$tmpf"
      chmod "$(stat -c %a "$fstab")" "$tmpf"
      mv -f "$tmpf" "$fstab"
      fopts="$fopts,$o"
    fi
  done
}

system_files() {
  local i
  for ((i = 0; i < ${#FILES[@]}; i += 3)); do
    b64file "file$i" "${FILES[i + 2]}"
    ensure_file system "${FILES[i]}" "${FILES[i + 1]}" "$TMPD/file$i"
  done
}

# Hookovi iz profiles/hooks/ izvode se zasebnim bashom (nikad source), pa ne mogu mijenjati stanje ove skripte.
# Moraju biti idempotentni; --check ih ne pokreće.
system_hooks() {
  local i
  for ((i = 0; i < ${#HOOKS[@]}; i += 2)); do
    if [ "$CHECK" = 1 ]; then
      log "system: hook ${HOOKS[i]} se u provjeri ne pokreće"
      continue
    fi
    b64file "hook$i" "${HOOKS[i + 1]}"
    log "system: hook ${HOOKS[i]}"
    SPAAS_NODE="$NODE" SPAAS_BASE_PATH="$BASE_PATH" bash "$TMPD/hook$i" || die "hook ${HOOKS[i]} nije uspio"
  done
}

step_system() {
  local tz
  if [ -n "$SYSCTL_B64" ]; then
    b64file sysctl.conf "$SYSCTL_B64"
    ensure_file system /etc/sysctl.d/90-spaas.conf 0644 "$TMPD/sysctl.conf"
    if [ "$FILE_CHANGED" = 1 ] && ! run sysctl -p "$R/etc/sysctl.d/90-spaas.conf"; then
      warn "sysctl -p nije uspio; vrijednosti vrijede nakon ponovnog pokretanja"
    fi
  fi
  if [ -n "$THP" ]; then
    printf '# spaas: transparent hugepages iz profila (generirano)\nw /sys/kernel/mm/transparent_hugepage/enabled - - - - %s\n' \
      "$THP" > "$TMPD/spaas-thp.conf"
    ensure_file system /etc/tmpfiles.d/spaas-thp.conf 0644 "$TMPD/spaas-thp.conf"
    if [ "$FILE_CHANGED" = 1 ] && ! run systemd-tmpfiles --create "$R/etc/tmpfiles.d/spaas-thp.conf"; then
      warn "transparent hugepages se nisu postavili; vrijedi nakon ponovnog pokretanja"
    fi
  fi
  if [ -n "$JOURNALD_B64" ]; then
    b64file journald.conf "$JOURNALD_B64"
    ensure_file system /etc/systemd/journald.conf.d/50-spaas.conf 0644 "$TMPD/journald.conf"
    if [ "$FILE_CHANGED" = 1 ]; then run systemctl restart systemd-journald; fi
  fi
  if [ -n "$TIMEZONE" ]; then
    if [ "$IN_CONTAINER" = 1 ]; then
      skipped system timezone "$TIMEZONE"
    else
      tz="$(timedatectl show -p Timezone --value 2>/dev/null)" || tz=""
      if need system timezone "$TIMEZONE" "${tz:-nepoznata}"; then run timedatectl set-timezone "$TIMEZONE"; fi
    fi
  fi
  if [ "$TIME_SYNC" = chrony ]; then svc_ensure system "$CHRONY_UNIT"; fi
  system_family
  if [ "$AUTO_UPDATES" = security ]; then auto_updates; fi
  system_zram
  system_root_shell
  system_mount_options
  system_files
  system_hooks
}

step_spaas_dirs() {
  local created=0
  if [ ! -d "$R$BASE_PATH" ]; then created=1; fi
  dir_mode spaas_dirs "$BASE_PATH" 755
  dir_mode spaas_dirs /backups 700
  dir_mode spaas_dirs /etc/spaas 700
  if [ "$CHECK" = 0 ] && [ "$created" = 1 ]; then base_path_created; fi
}

# Sažetak primijenjene skripte; kontroler ga uspoređuje sa skriptom u gitu (odstupanje od profila).
record_sha() {
  local self="${BASH_SOURCE[0]}"
  if [ ! -f "$self" ]; then
    log "skripta nije pokrenuta iz datoteke; $SHA_FILE se ne zapisuje"
    return 0
  fi
  sha256sum < "$self" | cut -d' ' -f1 > "$TMPD/bootstrap.sha256"
  if [ "$CHECK" = 0 ] && [ ! -d "$R/etc/spaas" ]; then
    mkdir -p "$R/etc/spaas"
    chmod 700 "$R/etc/spaas"
  fi
  ensure_file bootstrap "$SHA_FILE" 0600 "$TMPD/bootstrap.sha256"
}

usage() {
  printf '%s\n' \
    "Priprema noda $NODE (spaas; generirano iz profila, ne mijenjaj ručno)." \
    "Upotreba: bash bootstrap.sh [--check] [--step <korak>] [--skip-upgrade]" \
    "  --check           samo provjera: JSON linije razlika, izlaz 0 (u skladu) ili 3 (ima razlika)" \
    "  --step <korak>    samo jedan korak: ${STEPS[*]}" \
    "  --skip-upgrade    bez prvog ažuriranja sustava (preuzeti server)"
}

check_root() {
  if [ -n "$R" ]; then
    case "$R" in
      /*) ;;
      *) die "SPAAS_ROOT mora biti apsolutna putanja (služi samo testovima)" ;;
    esac
    if [ "$R" = / ] || [ ! -d "$R" ]; then die "SPAAS_ROOT mora biti postojeći direktorij (služi samo testovima)"; fi
    warn "SPAAS_ROOT=$R: putanje su preusmjerene (samo za testove)"
  elif [ "$(id -u)" != 0 ]; then
    die "skriptu pokreni kao root"
  fi
}

main() {
  local step found
  while [ "$#" -gt 0 ]; do
    case "$1" in
      --check) CHECK=1 ;;
      --skip-upgrade) SKIP_UPGRADE=1 ;;
      --step)
        if [ "$#" -lt 2 ]; then die "--step traži ime koraka (${STEPS[*]})"; fi
        ONLY="$2"
        shift
        ;;
      -h | --help)
        usage
        exit 0
        ;;
      *) die "nepoznat argument: $1 (vidi --help)" ;;
    esac
    shift
  done
  if [ -n "$ONLY" ]; then
    ONLY="${ONLY,,}"
    ONLY="${ONLY//-/_}"
    found=0
    for step in "${STEPS[@]}"; do
      if [ "$step" = "$ONLY" ]; then found=1; fi
    done
    if [ "$found" = 0 ]; then die "nepoznat korak: $ONLY (koraci: ${STEPS[*]})"; fi
  fi
  check_root
  TMPD="$(mktemp -d)"
  trap 'rm -rf "$TMPD"' EXIT
  log "node $NODE ($FAMILY)$(if [ "$CHECK" = 1 ]; then echo ', provjera'; fi)"
  for step in "${STEPS[@]}"; do
    if [ -z "$ONLY" ] || [ "$ONLY" = "$step" ]; then
      log "korak $step"
      "step_$step"
    fi
  done
  # sažetak skripte znači "cijela skripta primijenjena", pa samo nakon punog pokretanja (i u punoj provjeri)
  # skripta s dijelom koraka (preuzeti server prije revizije vatrozida) nema RECORD_SHA=1
  if [ -z "$ONLY" ] && [ "$RECORD_SHA" = 1 ]; then record_sha; fi
  if [ "$CHECK" = 1 ]; then
    if [ "$DIFF" = 1 ]; then exit 3; fi
    exit 0
  fi
  log "gotovo"
}
