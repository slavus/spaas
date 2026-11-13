#!/bin/sh
# spaas: instalacija jednom naredbom na edge node (prilog GitHub releasea, POSIX sh).
#
#   curl -fsSL https://github.com/slavus/spaas/releases/latest/download/install.sh | sh
#
# Bez zastavica init-a kontroler se podiže u načinu postavljanja: čarobnjak je samo na 127.0.0.1:8080 (SSH tunel),
# uz jednokratni token u fragmentu URL-a. Sa zastavicama (--base-domain … --repo …) se izvodi `spaas init` odmah.
#
# Pravila (plan 9, Task 11):
#   - ponovno pokretanje na instaliranom serveru (postoji /opt/spaas/compose.yml) ništa ne mijenja, samo ispiše stanje
#   - postojeći Docker se ne nadograđuje; postojeći Caddy, servisi i <bazna putanja>/* se ne diraju (put
#     „Existing server“): spaas Caddy se priprema samo kad <bazna putanja>/caddy ne postoji i portovi 80/443 su slobodni
#   - sve provjere (root, OS, portovi 8080 i agenta, sshd) idu prije bilo kakve izmjene
#   - /opt/spaas/compose.yml održava spaas (instalacija i nadogradnja ga prepisuju); vlastite izmjene idu u
#     compose.override.yml
#   - tajne (token postavljanja, lozinka admina, DNS token) idu samo u datoteke 0600, nikad u argumente naredbi
#
# Samo za testove: SPAAS_ROOT (prefiks svih putanja hosta), SPAAS_INSTALL_DRY_RUN=1 (instalacija paketa i systemctl se
# samo ispisuju).
set -eu
umask 077

DEFAULT_IMAGE="ghcr.io/slavus/spaas-controller:latest"
DOCS_EXISTING="https://github.com/slavus/spaas/blob/main/docs/guide/install.md#existing-server"

R="${SPAAS_ROOT:-}"
DRY_RUN="${SPAAS_INSTALL_DRY_RUN:-0}"
SPAAS_DIR="$R/opt/spaas"
CID=""

say() { printf '%s\n' "$*"; }
die() {
	code=$1
	shift
	printf 'spaas install: %s\n' "$*" >&2
	exit "$code"
}

usage() {
	cat <<'EOF'
Usage: install.sh [--yes] [--base-path /services] [--controller-image <ref>] [--images-archive <tar>]
                  [--agent-port <port>]
                  [--base-domain <domain> --acme-email <e-mail> (--dns-provider <id> | --tls internal) --repo <url>]

Without --base-domain/--repo the controller starts in setup mode: finish the setup in the browser through an SSH
tunnel (the command is printed at the end). With them, `spaas init` runs right away; DNS provider credentials are
read from the environment (DNS_API_TOKEN, or AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY/AWS_REGION for route53).
EOF
}

# ------------------------------------------------------------------ argumenti

YES=0
BASE_PATH=/services
IMAGE=""
ARCHIVE=""
AGENT_PORT=""
BASE_DOMAIN=""
ACME_EMAIL=""
DNS_PROVIDER=""
REPO=""
TLS=""

need_value() {
	[ "$2" -ge 2 ] || die 2 "$1 needs a value"
}

while [ $# -gt 0 ]; do
	case "$1" in
	-y | --yes)
		YES=1
		shift
		;;
	-h | --help)
		usage
		exit 0
		;;
	--base-path | --controller-image | --images-archive | --agent-port | --base-domain | --acme-email | \
		--dns-provider | --repo | --tls)
		need_value "$1" $#
		case "$1" in
		--base-path) BASE_PATH=$2 ;;
		--controller-image) IMAGE=$2 ;;
		--images-archive) ARCHIVE=$2 ;;
		--agent-port) AGENT_PORT=$2 ;;
		--base-domain) BASE_DOMAIN=$2 ;;
		--acme-email) ACME_EMAIL=$2 ;;
		--dns-provider) DNS_PROVIDER=$2 ;;
		--repo) REPO=$2 ;;
		--tls) TLS=$2 ;;
		esac
		shift 2
		;;
	*)
		usage >&2
		die 2 "unknown argument: $1"
		;;
	esac
done

# vrijednost bez razmaka, navodnika, obrnute kose crte i znakova ljuske (ide u .env i u argumente docker compose run)
safe() {
	printf '%s' "$1" | grep -Eq '^[A-Za-z0-9@%+=:,./_~-]+$'
}

validate_args() {
	while [ "${#BASE_PATH}" -gt 1 ] && [ "${BASE_PATH%/}" != "$BASE_PATH" ]; do BASE_PATH=${BASE_PATH%/}; done
	case "$BASE_PATH" in
	/*) ;;
	*) die 2 "--base-path must be an absolute path (e.g. /services)" ;;
	esac
	if [ "$BASE_PATH" = / ] || ! printf '%s' "$BASE_PATH" | grep -Eq '^(/[A-Za-z0-9._-]+)+$' ||
		printf '%s/' "$BASE_PATH" | grep -Eq '/\.\.?/'; then
		die 2 "--base-path must be an absolute path without '..' (e.g. /services)"
	fi
	[ -z "$IMAGE" ] && IMAGE=$DEFAULT_IMAGE
	printf '%s' "$IMAGE" | grep -Eq '^[a-z0-9][a-z0-9._/:@-]*$' || die 2 "--controller-image is not a valid image reference"
	if [ -n "$ARCHIVE" ] && [ ! -f "$ARCHIVE" ]; then die 2 "--images-archive: $ARCHIVE does not exist"; fi
	if [ -n "$AGENT_PORT" ]; then
		valid_port "$AGENT_PORT" || die 2 "--agent-port must be a number from 1 to 65535"
	fi
	INIT=0
	if [ -n "$BASE_DOMAIN$ACME_EMAIL$DNS_PROVIDER$REPO$TLS" ]; then
		INIT=1
		[ -n "$BASE_DOMAIN" ] || die 2 "missing --base-domain"
		[ -n "$ACME_EMAIL" ] || die 2 "missing --acme-email"
		[ -n "$REPO" ] || die 2 "missing --repo"
		printf '%s' "$BASE_DOMAIN" | grep -Eq '^[A-Za-z0-9.-]+$' || die 2 "--base-domain is not a valid domain"
		safe "$ACME_EMAIL" || die 2 "--acme-email is not valid"
		safe "$REPO" || die 2 "--repo must be an SSH url without spaces (git@host:path or ssh://...)"
		if [ -n "$TLS" ] && [ "$TLS" != internal ]; then die 2 "--tls only supports the value internal"; fi
		if [ -z "$TLS" ]; then
			[ -n "$DNS_PROVIDER" ] || die 2 "missing --dns-provider (or --tls internal)"
			case "$DNS_PROVIDER" in
			hetzner | cloudflare) DNS_KEYS="DNS_API_TOKEN" ;;
			route53) DNS_KEYS="AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_REGION" ;;
			*) die 2 "--dns-provider must be hetzner, cloudflare or route53" ;;
			esac
		fi
	fi
}

valid_port() {
	printf '%s' "$1" | grep -Eq '^[0-9]{1,5}$' && [ "$1" -ge 1 ] && [ "$1" -le 65535 ]
}

# ------------------------------------------------------------------ provjere (ništa se ne mijenja)

check_root_and_os() {
	[ "$(id -u)" = 0 ] || die 2 "run as root (e.g. curl -fsSL …/install.sh | sudo sh)"
	[ -r "$R/etc/os-release" ] || die 2 "unsupported OS: $R/etc/os-release is missing"
	OS_ID=$(. "$R/etc/os-release" && printf '%s' "${ID:-}")
	OS_VERSION=$(. "$R/etc/os-release" && printf '%s' "${VERSION_ID:-}")
	OS_CODENAME=$(. "$R/etc/os-release" && printf '%s' "${UBUNTU_CODENAME:-${VERSION_CODENAME:-}}")
	case "$OS_ID:$OS_VERSION" in
	ubuntu:22.04 | ubuntu:24.04 | debian:12) OS_FAMILY=deb ;;
	rocky:9 | rocky:9.* | almalinux:9 | almalinux:9.*) OS_FAMILY=rpm ;;
	*) die 2 "unsupported OS: ${OS_ID:-?} ${OS_VERSION:-?} (supported: Ubuntu 22.04/24.04, Debian 12, Rocky/Alma 9)" ;;
	esac
}

port_busy() {
	# $1 = t|u, $2 = port; ss je u iproute2 na svim podržanim distribucijama
	[ -n "$(ss "-Hln$1" "sport = :$2" 2>/dev/null)" ]
}

check_ports() {
	command -v ss >/dev/null 2>&1 || die 2 "ss (iproute2) is required"
	if port_busy t 8080; then
		die 5 "port 8080 is in use: the controller publishes 127.0.0.1:8080 (setup wizard and SSH tunnel). Free the" \
			"port and run the installer again; nothing was changed."
	fi
	ap=${AGENT_PORT:-7080}
	if port_busy t "$ap"; then
		die 5 "port $ap is in use: nodes in agent mode send metrics to the edge on this port. Choose a free one" \
			"with --agent-port <port>; nothing was changed."
	fi
	CADDY=1
	CADDY_DIR="$R$BASE_PATH/caddy"
	if [ -e "$CADDY_DIR" ]; then
		CADDY=0
		CADDY_REASON="$BASE_PATH/caddy already exists"
	else
		for p in t:80 t:443 u:443; do
			if port_busy "${p%%:*}" "${p#*:}"; then
				CADDY=0
				CADDY_REASON="port ${p#*:}/$([ "${p%%:*}" = t ] && echo tcp || echo udp) is in use"
				break
			fi
		done
	fi
}

check_sshd() {
	command -v sshd >/dev/null 2>&1 || die 4 "sshd (openssh-server) is required: the controller manages this host over SSH"
	cfg=$(sshd -T 2>/dev/null) || die 4 "sshd -T failed: check the sshd configuration"
	permit=$(printf '%s\n' "$cfg" | awk 'tolower($1)=="permitrootlogin"{print tolower($2); exit}')
	pubkey=$(printf '%s\n' "$cfg" | awk 'tolower($1)=="pubkeyauthentication"{print tolower($2); exit}')
	case "$permit" in
	yes | prohibit-password | without-password) ;;
	*)
		die 4 "sshd does not allow key login for root (PermitRootLogin ${permit:-?}). The controller manages" \
			"this host as root over SSH with its own key. Set 'PermitRootLogin prohibit-password' in" \
			"/etc/ssh/sshd_config, reload sshd and run the installer again; nothing was changed."
		;;
	esac
	if [ "$pubkey" = no ]; then
		die 4 "sshd has PubkeyAuthentication no; the controller needs key login for root. Nothing was changed."
	fi
	EDGE_PORT=$(printf '%s\n' "$cfg" | awk 'tolower($1)=="port"{print $2; exit}')
	valid_port "${EDGE_PORT:-x}" || EDGE_PORT=22
}

check_dns_env() {
	[ "$INIT" = 1 ] && [ -z "$TLS" ] && [ "$CADDY" = 1 ] || return 0
	for k in $DNS_KEYS; do
		eval "v=\${$k:-}"
		[ -n "$v" ] || die 2 "export $k with the $DNS_PROVIDER credentials before running the installer" \
			"(it is never passed on the command line); nothing was changed."
		safe "$v" || die 2 "$k contains unsupported characters (spaces, quotes, backslashes or shell characters)"
	done
}

# ------------------------------------------------------------------ stanje (ponovno pokretanje)

get_env() {
	[ -f "$1" ] || return 0
	sed -n "s/^$2=//p" "$1" | tail -n 1
}

server_ip() {
	ip=$(hostname -I 2>/dev/null | awk '{print $1}')
	printf '%s' "${ip:-<server>}"
}

print_tunnel() {
	say ""
	say "Finish the setup in your browser:"
	say "  1. on your computer open an SSH tunnel:  ssh -L 8080:127.0.0.1:8080 root@$(server_ip)"
	say "  2. open  http://localhost:8080/setup#$1"
	say "The wizard is reachable only through the tunnel; the token is valid until the setup is finished."
}

status() {
	say "spaas is already installed in /opt/spaas; nothing was changed."
	if docker compose -f "$SPAAS_DIR/compose.yml" ps --status running --services 2>/dev/null | grep -qx controller; then
		say "Controller: running ($(get_env "$SPAAS_DIR/.env" SPAAS_CONTROLLER_IMAGE))."
	else
		say "Controller: not running. Start it with: cd /opt/spaas && docker compose up -d"
		say "Logs: cd /opt/spaas && docker compose logs controller"
	fi
	token=$(get_env "$SPAAS_DIR/.env" SPAAS_SETUP_TOKEN)
	if [ -n "$token" ] && [ ! -f "$SPAAS_DIR/_data/state/setup.done" ]; then
		print_tunnel "$token"
	fi
	say "Upgrades: Settings → spaas in the web interface."
}

# ------------------------------------------------------------------ izmjene

run() {
	if [ "$DRY_RUN" = 1 ]; then
		say "[dry-run] $*"
	else
		"$@"
	fi
}

install_docker() {
	if command -v docker >/dev/null 2>&1; then
		docker compose version >/dev/null 2>&1 ||
			die 2 "Docker is installed but the compose plugin is missing; install docker-compose-plugin (the existing" \
				"Docker is not modified by this installer)."
		return 0
	fi
	say "Installing Docker from the official Docker repository for $OS_ID…"
	if [ "$OS_FAMILY" = deb ]; then
		run apt-get update
		run apt-get install -y ca-certificates curl
		run install -m 0755 -d /etc/apt/keyrings
		run curl -fsSL "https://download.docker.com/linux/$OS_ID/gpg" -o /etc/apt/keyrings/docker.asc
		run chmod a+r /etc/apt/keyrings/docker.asc
		src="Types: deb
URIs: https://download.docker.com/linux/$OS_ID
Suites: $OS_CODENAME
Components: stable
Architectures: $(dpkg --print-architecture 2>/dev/null || echo amd64)
Signed-By: /etc/apt/keyrings/docker.asc"
		if [ "$DRY_RUN" = 1 ]; then
			say "[dry-run] /etc/apt/sources.list.d/docker.sources:"
			say "$src"
		else
			(umask 022 && printf '%s\n' "$src" >/etc/apt/sources.list.d/docker.sources)
		fi
		run apt-get update
		run apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
	else
		run dnf -y install dnf-plugins-core
		run dnf config-manager --add-repo https://download.docker.com/linux/centos/docker-ce.repo
		run dnf -y install docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
	fi
	run systemctl enable --now docker
	command -v docker >/dev/null 2>&1 || die 1 "docker is still not available after the installation"
}

# image s točnom verzijom u .env (nadogradnja spaasa čita verziju iz taga), i kad je zadan :latest
images() {
	if [ -n "$ARCHIVE" ]; then
		say "Loading images from $ARCHIVE…"
		docker load -i "$ARCHIVE" >/dev/null
	else
		say "Pulling $IMAGE…"
		docker pull -q "$IMAGE" >/dev/null
	fi
	PINNED=$IMAGE
	case "$IMAGE" in
	*:latest)
		ver=$(docker image inspect -f '{{index .Config.Labels "org.opencontainers.image.version"}}' "$IMAGE" 2>/dev/null || true)
		if printf '%s' "$ver" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+([.-][A-Za-z0-9.-]+)?$' && [ "$ver" != 0.0.0-dev ]; then
			PINNED="${IMAGE%:latest}:$ver"
			docker tag "$IMAGE" "$PINNED"
		fi
		;;
	esac
	# prefiks registryja imageova spaas-node i spaas-caddy (spaas.images.prefix): onaj s kojim je kontroler izgrađen
	# (ENV SPAAS_IMAGES_PREFIX u imageu, fork ga postavlja na svoj), inače iz imena imagea kontrolera
	PREFIX=$(docker image inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$PINNED" 2>/dev/null |
		sed -n 's/^SPAAS_IMAGES_PREFIX=//p' | tail -n 1 || true)
	if [ -z "$PREFIX" ]; then
		case "$IMAGE" in
		*/spaas-controller:* | */spaas-controller@*) PREFIX=${IMAGE%/spaas-controller*} ;;
		*) PREFIX=ghcr.io/slavus ;;
		esac
	fi
	PREFIX=${PREFIX%/}
	printf '%s' "$PREFIX" | grep -Eq '^[a-z0-9][a-z0-9._:/-]*$' || die 1 "invalid image registry prefix: $PREFIX"
}

cleanup() {
	if [ -n "$CID" ]; then docker rm -f "$CID" >/dev/null 2>&1 || true; fi
	rm -f "$SPAAS_DIR/compose.yml.install" "$SPAAS_DIR/caddy-compose.yml.install" 2>/dev/null || true
}

# compose datoteke iz imagea kontrolera (uvijek odgovaraju njegovoj verziji); u mjesto idu tek na kraju
deploy_files() {
	docker network inspect edge >/dev/null 2>&1 || docker network create edge >/dev/null
	mkdir -p "$SPAAS_DIR/_data/state" "$SPAAS_DIR/_data/keys"
	chmod 700 "$SPAAS_DIR" "$SPAAS_DIR/_data/keys"
	# kontroler radi kao korisnik 1001; ključevi su samo njegovi
	chown -R 1001 "$SPAAS_DIR/_data"
	CID=$(docker create "$PINNED")
	docker cp "$CID:/work/deploy/edge/spaas/compose.yml" "$SPAAS_DIR/compose.yml.install"
	if [ "$CADDY" = 1 ]; then
		docker cp "$CID:/work/deploy/edge/caddy/compose.yml" "$SPAAS_DIR/caddy-compose.yml.install"
	fi
	docker rm "$CID" >/dev/null
	CID=""
	if [ "$CADDY" = 1 ] && [ -z "$ARCHIVE" ]; then
		caddy_image=$(sed -n 's/^[[:space:]]*image:[[:space:]]*//p' "$SPAAS_DIR/caddy-compose.yml.install" | head -n 1 |
			sed "s|\${SPAAS_IMAGES_PREFIX[^}]*}|$PREFIX|")
		if [ -n "$caddy_image" ]; then
			say "Pulling $caddy_image…"
			docker pull -q "$caddy_image" >/dev/null
		fi
	fi
}

# KEY=vrijednost u .env (0600): stari redak istog ključa se zamjenjuje, ostali retci ostaju
set_env() {
	f=$1
	tmp="$f.tmp.$$"
	{
		if [ -f "$f" ]; then grep -v "^$2=" "$f" || true; fi
		printf '%s=%s\n' "$2" "$3"
	} >"$tmp"
	chmod 600 "$tmp"
	mv "$tmp" "$f"
}

random_token() {
	head -c "$1" /dev/urandom | base64 | tr '+/' '-_' | tr -d '=\n'
}

write_env() {
	ENV="$SPAAS_DIR/.env"
	set_env "$ENV" SPAAS_CONTROLLER_IMAGE "$PINNED"
	set_env "$ENV" SPAAS_IMAGES_PREFIX "$PREFIX"
	if [ -n "$AGENT_PORT" ]; then set_env "$ENV" SPAAS_AGENT_PORT "$AGENT_PORT"; fi
	if [ "$INIT" = 1 ]; then
		set_env "$ENV" SPAAS_REPO_URL "$REPO"
		ADMIN_PASSWORD=$(get_env "$ENV" SPAAS_ADMIN_PASSWORD)
		if [ -z "$ADMIN_PASSWORD" ]; then
			ADMIN_PASSWORD=$(random_token 24)
			set_env "$ENV" SPAAS_ADMIN_PASSWORD "$ADMIN_PASSWORD"
		fi
	else
		TOKEN=$(get_env "$ENV" SPAAS_SETUP_TOKEN)
		if [ -z "$TOKEN" ]; then
			TOKEN=$(random_token 32)
			set_env "$ENV" SPAAS_SETUP_TOKEN "$TOKEN"
		fi
		set_env "$ENV" SPAAS_SETUP_BASE_PATH "$BASE_PATH"
		if [ "$EDGE_PORT" != 22 ]; then set_env "$ENV" SPAAS_SETUP_EDGE_PORT "$EDGE_PORT"; fi
	fi
	chmod 600 "$ENV"
}

compose_install() {
	docker compose -f "$SPAAS_DIR/compose.yml.install" "$@"
}

keygen() {
	out=$(compose_install run --rm --no-deps -T controller keygen) || die 1 "controller keygen failed: $out"
	PUBKEY=$(printf '%s\n' "$out" | grep '^ssh-ed25519 ' | tail -n 1 | awk '{print $1" "$2}')
	[ -n "$PUBKEY" ] || die 1 "controller keygen did not print a public key"
}

# javni ključ kontrolera jednom u authorized_keys roota (kontroler ulazi SSH-om na vlastiti host)
authorize_key() {
	sshdir="$R/root/.ssh"
	ak="$sshdir/authorized_keys"
	mkdir -p "$sshdir"
	chmod 700 "$sshdir"
	[ -f "$ak" ] || : >"$ak"
	chmod 600 "$ak"
	if grep -qF "${PUBKEY#* }" "$ak"; then
		return 0
	fi
	if [ -s "$ak" ] && [ -n "$(tail -c 1 "$ak")" ]; then printf '\n' >>"$ak"; fi
	printf '%s spaas-controller\n' "$PUBKEY" >>"$ak"
	if [ -z "$R" ] && command -v restorecon >/dev/null 2>&1; then restorecon -R "$sshdir" || true; fi
}

wait_ready() {
	i=0
	while [ "$i" -lt 90 ]; do
		if curl -fsS -o /dev/null http://127.0.0.1:8080/q/health/ready 2>/dev/null; then return 0; fi
		i=$((i + 1))
		sleep 2
	done
	die 1 "the controller did not become ready in 3 minutes; see: cd /opt/spaas && docker compose logs controller"
}

place_caddy() {
	[ "$CADDY" = 1 ] || return 0
	mkdir -p "$CADDY_DIR/conf"
	chmod 755 "$R$BASE_PATH" "$CADDY_DIR" "$CADDY_DIR/conf" 2>/dev/null || true
	mv "$SPAAS_DIR/caddy-compose.yml.install" "$CADDY_DIR/compose.yml"
	chmod 644 "$CADDY_DIR/compose.yml"
}

# ------------------------------------------------------------------ tijek

validate_args
check_root_and_os
if [ -f "$SPAAS_DIR/compose.yml" ]; then
	status
	exit 0
fi
check_ports
check_sshd
check_dns_env

say "spaas will be installed on this server:"
say "  controller:  /opt/spaas ($IMAGE), GUI and setup on 127.0.0.1:8080, agent port ${AGENT_PORT:-7080}"
say "  services:    $BASE_PATH"
if [ "$CADDY" = 1 ]; then
	say "  caddy:       $BASE_PATH/caddy (ports 80 and 443)"
else
	say "  caddy:       not set up ($CADDY_REASON); see \"Existing server\": $DOCS_EXISTING"
fi
if [ "$YES" != 1 ] && [ -r /dev/tty ] && [ -z "$R" ]; then
	printf 'Continue? [y/N] '
	read -r answer </dev/tty || answer=""
	case "$answer" in y | Y | yes | d | D | da) ;; *) die 1 "cancelled; nothing was changed" ;; esac
fi

trap cleanup EXIT
install_docker
images
deploy_files
write_env
keygen
authorize_key

if [ "$INIT" = 1 ]; then
	set -- init --base-domain "$BASE_DOMAIN" --acme-email "$ACME_EMAIL" --repo "$REPO" --base-path "$BASE_PATH" \
		--write-caddyfile /data/state/Caddyfile.init
	if [ -n "$TLS" ]; then set -- "$@" --tls internal; else set -- "$@" --dns-provider "$DNS_PROVIDER"; fi
	if [ "$EDGE_PORT" != 22 ]; then set -- "$@" --edge-port "$EDGE_PORT"; fi
	code=0
	compose_install run --rm --no-deps -T controller "$@" || code=$?
	if [ "$code" != 0 ]; then
		say ""
		say "spaas init did not finish (exit $code). If the repository rejected the key, add this key to the git"
		say "repository as a deploy key with write access and run the same install command again:"
		say "  $PUBKEY"
		exit "$code"
	fi
	if [ "$CADDY" = 1 ]; then
		place_caddy
		mv "$SPAAS_DIR/_data/state/Caddyfile.init" "$CADDY_DIR/conf/Caddyfile"
		chmod 644 "$CADDY_DIR/conf/Caddyfile"
		: >"$CADDY_DIR/.env"
		chmod 600 "$CADDY_DIR/.env"
		# ${SPAAS_IMAGES_PREFIX:-…} u compose.yml Caddyja: isti registry kao kontroler i node
		printf 'SPAAS_IMAGES_PREFIX=%s\n' "$PREFIX" >>"$CADDY_DIR/.env"
		for k in ${DNS_KEYS:-}; do
			eval "v=\${$k}"
			printf "%s='%s'\n" "$k" "$v" >>"$CADDY_DIR/.env"
		done
		docker compose -f "$CADDY_DIR/compose.yml" up -d
	fi
	rm -f "$SPAAS_DIR/_data/state/Caddyfile.init"
	mv "$SPAAS_DIR/compose.yml.install" "$SPAAS_DIR/compose.yml"
	chmod 644 "$SPAAS_DIR/compose.yml"
	docker compose -f "$SPAAS_DIR/compose.yml" up -d
	wait_ready
	say ""
	say "spaas is installed. The web interface: https://spaas.$BASE_DOMAIN"
	say "First login: admin / $ADMIN_PASSWORD"
	say "Change the password after the first login and remove SPAAS_ADMIN_PASSWORD from /opt/spaas/.env."
else
	place_caddy
	mv "$SPAAS_DIR/compose.yml.install" "$SPAAS_DIR/compose.yml"
	chmod 644 "$SPAAS_DIR/compose.yml"
	docker compose -f "$SPAAS_DIR/compose.yml" up -d
	wait_ready
	say ""
	say "The spaas controller is running in setup mode."
	print_tunnel "$TOKEN"
	if [ "$CADDY" != 1 ]; then
		say "Caddy was not set up ($CADDY_REASON): the existing web server keeps running. See \"Existing server\":"
		say "  $DOCS_EXISTING"
	fi
fi
say ""
say "Controller public key (git deploy key with write access; already added to /root/.ssh/authorized_keys):"
say "  $PUBKEY"
