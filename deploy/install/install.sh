#!/bin/sh
# spaas: instalacija jednom naredbom na gateway (prilog GitHub releasea, POSIX sh).
#
#   curl -fsSL https://github.com/slavus/spaas/releases/latest/download/install.sh | sh
#
# Bez zastavica init-a kontroler se podiže u načinu postavljanja: čarobnjak je samo na 127.0.0.1:8080 (SSH tunel),
# uz jednokratni token u fragmentu URL-a. Sa zastavicama (--base-domain … --repo … --repo-host-key …) se izvodi
# `spaas init` odmah.
#
# Pravila (plan 9, Task 11):
#   - ponovno pokretanje na instaliranom serveru (postoji /apps/spaas/compose.yml, ili /opt/spaas/compose.yml
#     instalacije prije plana 13) ništa ne mijenja, samo ispiše stanje
#   - postojeći Docker se ne nadograđuje; postojeći Caddy, servisi i <bazna putanja>/* se ne diraju (put
#     „Existing server“): spaas Caddy se priprema samo kad <bazna putanja>/caddy ne postoji i portovi 80/443 su slobodni
#   - sve provjere (root, OS, portovi GUI-ja i agenta, sshd, curl/wget, arhiva) idu prije bilo kakve izmjene
#   - bez TOFU-a: otisci host ključeva iz /etc/ssh idu kontroleru (edge), ključ git poslužitelja se zadaje
#   - /apps/spaas/compose.yml održava spaas (instalacija i nadogradnja ga prepisuju); vlastite izmjene idu u
#     compose.override.yml, postavke u .env
#   - tajne (token postavljanja, lozinka admina, DNS token) idu samo u datoteke 0600, nikad u argumente naredbi
#   - cijeli tok je u main(), pozvan u zadnjem retku: kod `curl | sh` ljuska čita skriptu sa stdina, pa prekinut
#     download ne izvodi pola skripte, a naredbe koje čitaju stdin (docker compose run je zadano interaktivan, apt-get,
#     dnf) dobivaju </dev/null i ne „pojedu“ ostatak skripte
#
# Samo za testove: SPAAS_ROOT (prefiks svih putanja hosta), SPAAS_INSTALL_DRY_RUN=1 (instalacija paketa i systemctl se
# samo ispisuju).
set -eu
umask 077

# release.yml ovaj redak zamjenjuje verzijom izdanja (npr. ghcr.io/slavus/spaas-controller:0.9.0)
DEFAULT_IMAGE="ghcr.io/slavus/spaas-controller:latest"
DOCS_EXISTING="https://github.com/slavus/spaas/blob/main/docs/guide/install.md#existing-server"

R="${SPAAS_ROOT:-}"
DRY_RUN="${SPAAS_INSTALL_DRY_RUN:-0}"
SPAAS_DIR="$R/apps/spaas"
# instalacija prije plana 13 (kontroler u /opt/spaas, servisi u /services, mreža edge): ponovno pokretanje samo ispiše
# stanje, ništa se ne seli
LEGACY_SPAAS_DIR="$R/opt/spaas"
if [ ! -f "$SPAAS_DIR/compose.yml" ] && [ -f "$LEGACY_SPAAS_DIR/compose.yml" ]; then SPAAS_DIR=$LEGACY_SPAAS_DIR; fi
# putanja kako je vidi korisnik (bez SPAAS_ROOT testova)
SHOWN_DIR=${SPAAS_DIR#"$R"}
# Docker mreža gatewaya nove instalacije (Caddy, kontroler i izloženi kontejneri)
NETWORK=spaas-network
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
Usage: install.sh [--yes] [--base-path /apps] [--controller-image <ref>]
                  [--images-archive <tar> [--images-archive-sha256 <hex>]] [--agent-port <port>] [--gui-port <port>]
                  [--public-address <IPv4 or host name>]
                  [--base-domain <domain> --acme-email <e-mail> (--dns-provider <id> | --tls internal)
                   --repo <url> --repo-host-key "<type> <base64>"]

Without --base-domain/--repo the controller starts in setup mode: finish the setup in the browser through an SSH
tunnel (the command is printed at the end). With them, `spaas init` runs right away; DNS provider credentials are
read from the environment (DNS_API_TOKEN, or AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY/AWS_REGION for route53), and
the git server's SSH host key must be given with --repo-host-key (get it with `ssh-keyscan -t ed25519 <host>` and
compare its fingerprint with the one your git server publishes).

--public-address is the address other nodes use to reach this server (WireGuard endpoint, DNS records). By default
it is the source address of the default route (ip route get); pass it when that is not the public address (NAT).

For unattended installs (cloud-init, no terminal) pass --yes:  curl -fsSL …/install.sh | sh -s -- --yes
An images archive must come with its checksum: --images-archive-sha256, or a SHA256SUMS file next to the archive.
EOF
}

# vrijednost bez razmaka, navodnika, obrnute kose crte i znakova ljuske (ide u .env i u argumente docker compose run)
safe() {
	printf '%s' "$1" | grep -Eq '^[A-Za-z0-9@%+=:,./_~-]+$'
}

# javna adresa edgea: IPv4 ili ime hosta, ne adresa koju vidi samo ovaj host (isto kao NodeConfig.isValidPublicAddress)
valid_public() {
	printf '%s' "$1" | grep -Eq '^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$' || return 1
	case "$1" in *..*) return 1 ;; esac
	l=$(printf '%s' "$1" | tr 'A-Z' 'a-z')
	case "$l" in
	host.docker.internal | localhost | *.localhost | 127.* | 0.0.0.0) return 1 ;;
	esac
	if printf '%s' "$l" | grep -Eq '^[0-9.]+$'; then
		printf '%s' "$l" | grep -Eq '^[0-9]{1,3}(\.[0-9]{1,3}){3}$' || return 1
		for o in $(printf '%s' "$l" | tr '.' ' '); do [ "$o" -le 255 ] || return 1; done
	fi
	return 0
}

valid_port() {
	printf '%s' "$1" | grep -Eq '^[0-9]{1,5}$' && [ "$1" -ge 1 ] && [ "$1" -le 65535 ]
}

parse_args() {
	YES=0
	BASE_PATH=/apps
	IMAGE=""
	ARCHIVE=""
	ARCHIVE_SHA=""
	AGENT_PORT=""
	GUI_PORT=""
	BASE_DOMAIN=""
	ACME_EMAIL=""
	DNS_PROVIDER=""
	REPO=""
	REPO_HOST_KEY=""
	TLS=""
	PUBLIC_ADDRESS=""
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
		--base-path | --controller-image | --images-archive | --images-archive-sha256 | --agent-port | --gui-port | \
			--base-domain | --acme-email | --dns-provider | --repo | --repo-host-key | --tls | --public-address)
			[ $# -ge 2 ] || die 2 "$1 needs a value"
			case "$1" in
			--base-path) BASE_PATH=$2 ;;
			--controller-image) IMAGE=$2 ;;
			--images-archive) ARCHIVE=$2 ;;
			--images-archive-sha256) ARCHIVE_SHA=$2 ;;
			--agent-port) AGENT_PORT=$2 ;;
			--gui-port) GUI_PORT=$2 ;;
			--base-domain) BASE_DOMAIN=$2 ;;
			--acme-email) ACME_EMAIL=$2 ;;
			--dns-provider) DNS_PROVIDER=$2 ;;
			--repo) REPO=$2 ;;
			--repo-host-key) REPO_HOST_KEY=$2 ;;
			--tls) TLS=$2 ;;
			--public-address) PUBLIC_ADDRESS=$2 ;;
			esac
			shift 2
			;;
		*)
			usage >&2
			die 2 "unknown argument: $1"
			;;
		esac
	done
}

validate_args() {
	while [ "${#BASE_PATH}" -gt 1 ] && [ "${BASE_PATH%/}" != "$BASE_PATH" ]; do BASE_PATH=${BASE_PATH%/}; done
	case "$BASE_PATH" in
	/*) ;;
	*) die 2 "--base-path must be an absolute path (e.g. /apps)" ;;
	esac
	if [ "$BASE_PATH" = / ] || ! printf '%s' "$BASE_PATH" | grep -Eq '^(/[A-Za-z0-9._-]+)+$' ||
		printf '%s/' "$BASE_PATH" | grep -Eq '/\.\.?/'; then
		die 2 "--base-path must be an absolute path without '..' (e.g. /apps)"
	fi
	[ -z "$IMAGE" ] && IMAGE=$DEFAULT_IMAGE
	printf '%s' "$IMAGE" | grep -Eq '^[a-z0-9][a-z0-9._/:@-]*$' || die 2 "--controller-image is not a valid image reference"
	if [ -n "$AGENT_PORT" ]; then
		valid_port "$AGENT_PORT" || die 2 "--agent-port must be a number from 1 to 65535"
	fi
	if [ -n "$GUI_PORT" ]; then
		valid_port "$GUI_PORT" || die 2 "--gui-port must be a number from 1 to 65535"
	fi
	GUI=${GUI_PORT:-8080}
	if [ -n "$PUBLIC_ADDRESS" ] && ! valid_public "$PUBLIC_ADDRESS"; then
		die 2 "--public-address must be an IPv4 address or host name that other nodes can reach (not localhost," \
			"127.x or host.docker.internal)"
	fi
	if [ -n "$ARCHIVE" ]; then check_archive; fi
	INIT=0
	if [ -n "$BASE_DOMAIN$ACME_EMAIL$DNS_PROVIDER$REPO$TLS$REPO_HOST_KEY" ]; then
		INIT=1
		[ -n "$BASE_DOMAIN" ] || die 2 "missing --base-domain"
		[ -n "$ACME_EMAIL" ] || die 2 "missing --acme-email"
		[ -n "$REPO" ] || die 2 "missing --repo"
		printf '%s' "$BASE_DOMAIN" | grep -Eq '^[A-Za-z0-9.-]+$' || die 2 "--base-domain is not a valid domain"
		safe "$ACME_EMAIL" || die 2 "--acme-email is not valid"
		safe "$REPO" || die 2 "--repo must be an SSH url without spaces (git@host:path or ssh://...)"
		if [ -z "$REPO_HOST_KEY" ]; then
			die 2 "--repo-host-key is required (no trust on first use): get the git server's key with" \
				"'ssh-keyscan -t ed25519 <git host>', check its fingerprint ('ssh-keygen -lf -') against the one your" \
				"git server publishes, and pass the line as --repo-host-key \"ssh-ed25519 AAAA…\"; nothing was changed."
		fi
		REPO_HOST_KEY=$(printf '%s' "$REPO_HOST_KEY" | awk '{print $1" "$2}')
		printf '%s' "$REPO_HOST_KEY" |
			grep -Eq '^(ssh-ed25519|ssh-rsa|ecdsa-sha2-nistp(256|384|521)|sk-[a-z0-9@.-]+) [A-Za-z0-9+/]+=*$' ||
			die 2 "--repo-host-key must be a public key line \"<type> <base64>\" (as printed by ssh-keyscan)"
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

# arhiva imageova (server bez registryja) samo uz provjereni sažetak: zadan, ili iz SHA256SUMS uz arhivu
check_archive() {
	[ -f "$ARCHIVE" ] || die 2 "--images-archive: $ARCHIVE does not exist"
	if [ -z "$ARCHIVE_SHA" ]; then
		sums="$(dirname "$ARCHIVE")/SHA256SUMS"
		[ -f "$sums" ] && ARCHIVE_SHA=$(awk -v f="$(basename "$ARCHIVE")" '$2 == f || $2 == "*" f {print $1; exit}' "$sums")
	fi
	[ -n "$ARCHIVE_SHA" ] || die 2 "--images-archive needs its checksum: pass --images-archive-sha256 <hex> or put the" \
		"release SHA256SUMS next to the archive"
	printf '%s' "$ARCHIVE_SHA" | grep -Eq '^[0-9a-fA-F]{64}$' || die 2 "--images-archive-sha256 must be 64 hex digits"
	got=$(sha256sum "$ARCHIVE" | awk '{print $1}')
	[ "$got" = "$(printf '%s' "$ARCHIVE_SHA" | tr 'A-F' 'a-f')" ] ||
		die 2 "--images-archive: checksum does not match ($got); nothing was changed"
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

# čekanje spremnosti kontrolera treba curl ili wget (provjera prije izmjena, ne nakon 3 minute čekanja)
check_http_client() {
	if command -v curl >/dev/null 2>&1; then
		HTTP=curl
	elif command -v wget >/dev/null 2>&1; then
		HTTP=wget
	else
		die 2 "curl or wget is required; nothing was changed"
	fi
}

http_ok() {
	if [ "$HTTP" = curl ]; then
		curl -fsS -o /dev/null "$1" 2>/dev/null
	else
		wget -q -O /dev/null "$1" 2>/dev/null
	fi
}

port_busy() {
	# $1 = t|u, $2 = port; ss je u iproute2 na svim podržanim distribucijama
	[ -n "$(ss "-Hln$1" "sport = :$2" 2>/dev/null)" ]
}

check_ports() {
	command -v ss >/dev/null 2>&1 || die 2 "ss (iproute2) is required"
	if port_busy t "$GUI"; then
		die 5 "port $GUI is in use: the controller publishes 127.0.0.1:$GUI (web interface and setup wizard, SSH" \
			"tunnel only). Choose a free one with --gui-port <port>; nothing was changed."
	fi
	AP=${AGENT_PORT:-7080}
	if port_busy t "$AP"; then
		die 5 "port $AP is in use: nodes in agent mode send metrics to the gateway on this port. Choose a free one" \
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
	# otisci host ključeva ovog hosta: kontroler prihvaća samo ove ključeve edgea (bez TOFU-a). Putanje su iz
	# `sshd -T` (HostKey, i nestandardne), a bez njih zadane /etc/ssh/ssh_host_*_key
	paths=$(printf '%s\n' "$cfg" | awk 'tolower($1)=="hostkey"{print $2}')
	[ -n "$paths" ] || paths=$(for f in "$R"/etc/ssh/ssh_host_*_key.pub; do printf '%s\n' "${f#"$R"}"; done | sed 's/\.pub$//')
	HOSTKEYS=""
	for p in $paths; do
		f="$R$p.pub"
		[ -f "$f" ] || continue
		fp=$(ssh-keygen -lf "$f" 2>/dev/null </dev/null | awk '{print $2}')
		case "$fp" in SHA256:*) HOSTKEYS="${HOSTKEYS:+$HOSTKEYS,}$fp" ;; esac
	done
	[ -n "$HOSTKEYS" ] || die 4 "no SSH host keys found (/etc/ssh/ssh_host_*_key.pub, ssh-keygen); nothing was changed"
}

# javna adresa edgea (WireGuard endpoint ostalih nodeova): --public-address ili izvor zadane rute. Bez nje se uz --yes
# ili zastavice inita ne instalira (čarobnjak je inače traži)
check_public_address() {
	PUBLIC=$PUBLIC_ADDRESS
	if [ -z "$PUBLIC" ]; then
		PUBLIC=$(ip -4 route get 1.1.1.1 2>/dev/null </dev/null | sed -n 's/.* src \([0-9.]*\).*/\1/p' | head -n 1)
		valid_public "${PUBLIC:-x}" || PUBLIC=""
	fi
	if [ -z "$PUBLIC" ] && { [ "$INIT" = 1 ] || [ "$YES" = 1 ]; }; then
		die 2 "the public address of this server could not be detected (no default route): pass" \
			"--public-address <IPv4 or host name> (other nodes reach this server there over WireGuard); nothing was changed."
	fi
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

# potvrda na terminalu; bez terminala (cloud-init, CI) traži se --yes
confirm() {
	[ "$YES" = 1 ] && return 0
	[ -z "$R" ] || return 0
	if ! (exec </dev/tty) 2>/dev/null; then
		die 1 "no terminal to confirm the installation; for unattended installs pass --yes" \
			"(curl -fsSL …/install.sh | sh -s -- --yes); nothing was changed"
	fi
	printf 'Continue? [y/N] '
	answer=""
	read -r answer </dev/tty || answer=""
	case "$answer" in y | Y | yes | d | D | da) ;; *) die 1 "cancelled; nothing was changed" ;; esac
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
	say "  1. on your computer open an SSH tunnel:  ssh -L 8080:127.0.0.1:$2 root@$(server_ip)"
	say "  2. open  http://localhost:8080/setup#$1"
	say "The wizard is reachable only through the tunnel; the token is valid until the setup is finished."
}

# docker compose kontrolera s istim skupom datoteka kao nadogradnja spaasa (spaas-self-upgrade, bez -f u $SPAAS_DIR):
# $1 (compose.yml ili compose.yml.install) i compose.override.yml kad postoji
spaas_compose() {
	compose_main=$1
	shift
	if [ -f "$SPAAS_DIR/compose.override.yml" ]; then
		docker compose -f "$compose_main" -f "$SPAAS_DIR/compose.override.yml" "$@" </dev/null
	else
		docker compose -f "$compose_main" "$@" </dev/null
	fi
}

status() {
	say "spaas is already installed in $SHOWN_DIR; nothing was changed."
	if spaas_compose "$SPAAS_DIR/compose.yml" ps --status running --services 2>/dev/null |
		grep -qx controller; then
		say "Controller: running ($(get_env "$SPAAS_DIR/.env" SPAAS_CONTROLLER_IMAGE))."
	else
		say "Controller: not running. Start it with: cd $SHOWN_DIR && docker compose up -d"
		say "Logs: cd $SHOWN_DIR && docker compose logs controller"
	fi
	token=$(get_env "$SPAAS_DIR/.env" SPAAS_SETUP_TOKEN)
	if [ -n "$token" ] && [ ! -f "$SPAAS_DIR/_data/state/setup.done" ]; then
		gp=$(get_env "$SPAAS_DIR/.env" SPAAS_GUI_PORT)
		print_tunnel "$token" "${gp:-8080}"
	fi
	say "Upgrades: Settings → Cluster → spaas version in the web interface."
}

# ------------------------------------------------------------------ izmjene

run() {
	if [ "$DRY_RUN" = 1 ]; then
		say "[dry-run] $*"
	else
		"$@" </dev/null
	fi
}

install_docker() {
	if command -v docker >/dev/null 2>&1; then
		docker compose version >/dev/null 2>&1 </dev/null ||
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
		docker load -i "$ARCHIVE" >/dev/null </dev/null
	else
		say "Pulling $IMAGE…"
		if ! docker pull -q "$IMAGE" >/dev/null </dev/null; then
			case "$IMAGE" in
			*:latest)
				# skripta s main grane (bez releasea) ima :latest; release.yml ga zamjenjuje verzijom
				die 1 "pulling $IMAGE failed. This install.sh is not from a release (it uses :latest); download" \
					"install.sh from https://github.com/slavus/spaas/releases or pass --controller-image <image:version>." ;;
			*) die 1 "pulling $IMAGE failed (check the image name and access to the registry)" ;;
			esac
		fi
	fi
	PINNED=$IMAGE
	case "$IMAGE" in
	*:latest)
		ver=$(docker image inspect -f '{{index .Config.Labels "org.opencontainers.image.version"}}' "$IMAGE" \
			2>/dev/null </dev/null || true)
		if printf '%s' "$ver" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+([.-][A-Za-z0-9.-]+)?$' && [ "$ver" != 0.0.0-dev ]; then
			PINNED="${IMAGE%:latest}:$ver"
			docker tag "$IMAGE" "$PINNED" </dev/null
		fi
		;;
	esac
	# prefiks registryja imageova spaas-node i spaas-caddy (spaas.images.prefix): onaj s kojim je kontroler izgrađen
	# (ENV SPAAS_IMAGES_PREFIX u imageu, fork ga postavlja na svoj), inače iz imena imagea kontrolera
	PREFIX=$(docker image inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$PINNED" 2>/dev/null </dev/null |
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
	if [ -n "$CID" ]; then docker rm -f "$CID" >/dev/null 2>&1 </dev/null || true; fi
	rm -f "$SPAAS_DIR/compose.yml.install" "$SPAAS_DIR/caddy-compose.yml.install" 2>/dev/null || true
}

# compose datoteke iz imagea kontrolera (uvijek odgovaraju njegovoj verziji); u mjesto idu tek nakon uspjeha
deploy_files() {
	docker network inspect "$NETWORK" >/dev/null 2>&1 </dev/null || docker network create "$NETWORK" >/dev/null </dev/null
	mkdir -p "$SPAAS_DIR/_data/state" "$SPAAS_DIR/_data/keys"
	chmod 700 "$SPAAS_DIR" "$SPAAS_DIR/_data/keys"
	# kontroler radi kao korisnik 1001; ključevi su samo njegovi
	chown -R 1001 "$SPAAS_DIR/_data"
	CID=$(docker create "$PINNED" </dev/null)
	# images older than the deploy/edge -> deploy/gateway rename only have /work/deploy/edge
	gw=gateway
	if ! docker cp "$CID:/work/deploy/gateway/spaas/compose.yml" "$SPAAS_DIR/compose.yml.install" </dev/null 2>/dev/null; then
		gw=edge
		docker cp "$CID:/work/deploy/edge/spaas/compose.yml" "$SPAAS_DIR/compose.yml.install" </dev/null
	fi
	if [ "$CADDY" = 1 ]; then
		docker cp "$CID:/work/deploy/$gw/caddy/compose.yml" "$SPAAS_DIR/caddy-compose.yml.install" </dev/null
	fi
	docker rm "$CID" >/dev/null </dev/null
	CID=""
	if [ "$CADDY" = 1 ] && [ -z "$ARCHIVE" ]; then
		caddy_image=$(sed -n 's/^[[:space:]]*image:[[:space:]]*//p' "$SPAAS_DIR/caddy-compose.yml.install" | head -n 1 |
			sed "s|\${SPAAS_IMAGES_PREFIX[^}]*}|$PREFIX|")
		if [ -n "$caddy_image" ]; then
			say "Pulling $caddy_image…"
			docker pull -q "$caddy_image" >/dev/null </dev/null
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

unset_env() {
	f=$1
	shift
	[ -f "$f" ] || return 0
	for k in "$@"; do
		tmp="$f.tmp.$$"
		{ grep -v "^$k=" "$f" || true; } >"$tmp"
		chmod 600 "$tmp"
		mv "$tmp" "$f"
	done
}

random_token() {
	head -c "$1" /dev/urandom | base64 | tr '+/' '-_' | tr -d '=\n'
}

write_env() {
	ENV="$SPAAS_DIR/.env"
	set_env "$ENV" SPAAS_CONTROLLER_IMAGE "$PINNED"
	set_env "$ENV" SPAAS_IMAGES_PREFIX "$PREFIX"
	# nova instalacija: mreža gatewaya i direktorij kontrolera za nadogradnju spaasa (bez njih vrijede stari edge i
	# /opt/spaas, za instalacije prije plana 13)
	set_env "$ENV" SPAAS_NETWORK "$NETWORK"
	set_env "$ENV" SPAAS_SELF_COMPOSE_DIR "$SHOWN_DIR"
	if [ -n "$AGENT_PORT" ]; then set_env "$ENV" SPAAS_AGENT_PORT "$AGENT_PORT"; fi
	if [ -n "$GUI_PORT" ]; then set_env "$ENV" SPAAS_GUI_PORT "$GUI_PORT"; fi
	if [ "$INIT" = 1 ]; then
		# ostaci prekinutog načina postavljanja
		unset_env "$ENV" SPAAS_SETUP_TOKEN SPAAS_SETUP_BASE_PATH SPAAS_SETUP_EDGE_PORT SPAAS_SETUP_EDGE_HOSTKEYS \
			SPAAS_SETUP_PUBLIC_ADDRESS
		set_env "$ENV" SPAAS_REPO_URL "$REPO"
		ADMIN_PASSWORD=$(get_env "$ENV" SPAAS_ADMIN_PASSWORD)
		if [ -z "$ADMIN_PASSWORD" ]; then
			ADMIN_PASSWORD=$(random_token 24)
			set_env "$ENV" SPAAS_ADMIN_PASSWORD "$ADMIN_PASSWORD"
		fi
	else
		# ostaci prekinutog pokretanja sa zastavicama: s njima kontroler ne bi ušao u način postavljanja
		unset_env "$ENV" SPAAS_REPO_URL SPAAS_ADMIN_PASSWORD
		TOKEN=$(get_env "$ENV" SPAAS_SETUP_TOKEN)
		if [ -z "$TOKEN" ]; then
			TOKEN=$(random_token 32)
			set_env "$ENV" SPAAS_SETUP_TOKEN "$TOKEN"
		fi
		set_env "$ENV" SPAAS_SETUP_BASE_PATH "$BASE_PATH"
		set_env "$ENV" SPAAS_SETUP_EDGE_HOSTKEYS "$HOSTKEYS"
		if [ -n "$PUBLIC" ]; then set_env "$ENV" SPAAS_SETUP_PUBLIC_ADDRESS "$PUBLIC"; fi
		if [ "$EDGE_PORT" != 22 ]; then set_env "$ENV" SPAAS_SETUP_EDGE_PORT "$EDGE_PORT"; fi
	fi
	chmod 600 "$ENV"
}

compose_install() {
	spaas_compose "$SPAAS_DIR/compose.yml.install" "$@"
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
	if [ -z "$R" ] && command -v restorecon >/dev/null 2>&1; then restorecon -R "$sshdir" </dev/null || true; fi
}

wait_ready() {
	i=0
	while [ "$i" -lt 90 ]; do
		if http_ok "http://127.0.0.1:$GUI/q/health/ready"; then return 0; fi
		i=$((i + 1))
		sleep 2
	done
	die 1 "the controller did not become ready in 3 minutes; see: cd $SHOWN_DIR && docker compose logs controller"
}

place_controller() {
	mv "$SPAAS_DIR/compose.yml.install" "$SPAAS_DIR/compose.yml"
	chmod 644 "$SPAAS_DIR/compose.yml"
}

place_caddy() {
	[ "$CADDY" = 1 ] || return 0
	base_created=0
	[ -d "$R$BASE_PATH" ] || base_created=1
	mkdir -p "$CADDY_DIR/conf"
	# postojeća bazna putanja zadržava svoja prava; mijenja se samo ono što je instalacija stvorila
	if [ "$base_created" = 1 ]; then chmod 755 "$R$BASE_PATH"; fi
	chmod 755 "$CADDY_DIR" "$CADDY_DIR/conf"
	mv "$SPAAS_DIR/caddy-compose.yml.install" "$CADDY_DIR/compose.yml"
	chmod 644 "$CADDY_DIR/compose.yml"
	# env_file compose.yml Caddyja: bez nje `docker compose` ne radi (ni `ps`, kojim čarobnjak prepoznaje pripremljen
	# Caddy); ${SPAAS_IMAGES_PREFIX:-…} u compose.yml: isti registry kao kontroler i node. DNS varijable dodaje init
	# sa zastavicama, odnosno čarobnjak (koji je prepisuje).
	: >"$CADDY_DIR/.env"
	chmod 600 "$CADDY_DIR/.env"
	printf 'SPAAS_IMAGES_PREFIX=%s\n' "$PREFIX" >>"$CADDY_DIR/.env"
}

start_controller() {
	spaas_compose "$SPAAS_DIR/compose.yml" up -d
	wait_ready
}

# Port agenta je objavljen na svim sučeljima (Docker DNAT), a nodeovi u agent načinu šalju samo preko wg0: nove veze
# na taj port primaju se samo s wg0 (te lokalno i iz kontejnera). Dockerov DNAT zaobilazi ulazni lanac, pa ufw i
# firewalld ulazna pravila tu ne vrijede: pravilo ide u forward hook (zasebna nft tablica, uz ufw/firewalld/Docker),
# a bez nft-a u Dockerov lanac DOCKER-USER. Bez ijednog alata ostaje upozorenje.
AGENT_FW=""
agent_firewall() {
	if command -v nft >/dev/null 2>&1; then
		mkdir -p "$R/etc/spaas"
		rules="$R/etc/spaas/agent-firewall.nft"
		cat >"$rules" <<EOF
#!/usr/sbin/nft -f
# spaas: port agenta ${AP}/tcp samo s wg0 dok spaas ne primijeni vatrozid gatewaya (install.sh; docs/guide/install.md)
table inet spaas_agent
delete table inet spaas_agent
table inet spaas_agent {
	chain forward {
		type filter hook forward priority filter - 6; policy accept;
		ct state new ct status dnat meta l4proto tcp ct original proto-dst ${AP} jump agent
	}

	chain agent {
		iifname "wg0" return
		iifname "lo" return
		iifname "docker0" return
		iifname "br-*" return
		drop
	}
}
EOF
		chmod 644 "$rules"
		if ! run nft -f "$rules"; then
			say "Warning: the firewall rule for the agent port could not be loaded ($rules)."
			return 0
		fi
		AGENT_FW=nft
		if command -v systemctl >/dev/null 2>&1; then
			mkdir -p "$R/etc/systemd/system"
			cat >"$R/etc/systemd/system/spaas-agent-firewall.service" <<EOF
[Unit]
Description=spaas: agent port ${AP}/tcp only from wg0
Before=docker.service
Wants=network-pre.target
After=network-pre.target

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=$(command -v nft) -f /etc/spaas/agent-firewall.nft

[Install]
WantedBy=multi-user.target
EOF
			chmod 644 "$R/etc/systemd/system/spaas-agent-firewall.service"
			run systemctl enable spaas-agent-firewall.service ||
				say "Warning: spaas-agent-firewall.service is not enabled."
		fi
	elif command -v iptables >/dev/null 2>&1; then
		# DOCKER-USER: Docker ga stvara i ne prazni; pravilo ne preživi restart hosta (upute u install.md)
		iptables -N DOCKER-USER >/dev/null 2>&1 </dev/null || true
		if ! iptables -C DOCKER-USER -p tcp -m conntrack --ctstate NEW --ctorigdstport "$AP" ! -i wg0 -j DROP \
			>/dev/null 2>&1 </dev/null; then
			if ! run iptables -I DOCKER-USER -p tcp -m conntrack --ctstate NEW --ctorigdstport "$AP" ! -i wg0 -j DROP; then
				say "Warning: the iptables rule for the agent port could not be added."
				return 0
			fi
		fi
		AGENT_FW=iptables
	fi
}

agent_port_note() {
	say ""
	case "$AGENT_FW" in
	nft)
		say "The agent port ${AP}/tcp accepts connections only from wg0 (nft table inet spaas_agent, loaded at boot by"
		say "spaas-agent-firewall.service)."
		;;
	iptables)
		say "The agent port ${AP}/tcp accepts connections only from wg0 (iptables chain DOCKER-USER; the rule does not"
		say "survive a reboot, see docs/guide/install.md)."
		;;
	*)
		say "Note: the agent port ${AP}/tcp is published on all interfaces until spaas applies its firewall to this node"
		say "(Nodes → gateway → firewall). Until then restrict it with your firewall or SPAAS_AGENT_BIND in $SHOWN_DIR/.env."
		;;
	esac
}

# init sa zastavicama; nakon uspješnog pusha compose kontrolera odmah ide na mjesto, a Caddy ne ruši instalaciju
init_flags() {
	set -- init --base-domain "$BASE_DOMAIN" --acme-email "$ACME_EMAIL" --repo "$REPO" --base-path "$BASE_PATH" \
		--write-caddyfile /data/state/Caddyfile.init --repo-host-key "$REPO_HOST_KEY" --edge-host-keys "$HOSTKEYS" \
		--public-address "$PUBLIC"
	if [ -n "$TLS" ]; then set -- "$@" --tls internal; else set -- "$@" --dns-provider "$DNS_PROVIDER"; fi
	if [ "$EDGE_PORT" != 22 ]; then set -- "$@" --edge-port "$EDGE_PORT"; fi
	code=0
	compose_install run --rm --no-deps -T controller "$@" || code=$?
	resumed=0
	if [ "$code" = 6 ]; then
		# init je dokazao da je klaster u repou naš (oznaka pusha ovog kontrolera i njegov age primatelj u repou):
		# prethodno pokretanje je pushalo pa je prekinuto
		say "The repository already contains this cluster (an earlier run pushed it); continuing."
		resumed=1
	elif [ "$code" = 5 ]; then
		say ""
		say "The repository already contains a cluster (cluster.yml) that this installation did not create."
		say "Use an empty repository; nothing was installed."
		exit 5
	elif [ "$code" = 7 ]; then
		say ""
		say "spaas init refused an unconfirmed SSH host key (see above); nothing was installed."
		exit 7
	elif [ "$code" != 0 ]; then
		say ""
		say "spaas init did not finish (exit $code). If the repository rejected the key, add this key to the git"
		say "repository as a deploy key with write access and run the same install command again:"
		say "  $PUBKEY"
		exit "$code"
	fi
	place_controller
	if [ "$CADDY" = 1 ]; then
		place_caddy
		for k in ${DNS_KEYS:-}; do
			eval "v=\${$k}"
			printf "%s='%s'\n" "$k" "$v" >>"$CADDY_DIR/.env"
		done
		if [ "$resumed" = 1 ] || [ ! -f "$SPAAS_DIR/_data/state/Caddyfile.init" ]; then
			CADDY_NOTE="Caddy was not started: copy caddy/Caddyfile from the repository to $BASE_PATH/caddy/conf/Caddyfile,
then run: cd $BASE_PATH/caddy && docker compose up -d"
		else
			mv "$SPAAS_DIR/_data/state/Caddyfile.init" "$CADDY_DIR/conf/Caddyfile"
			chmod 644 "$CADDY_DIR/conf/Caddyfile"
			if ! docker compose -f "$CADDY_DIR/compose.yml" up -d </dev/null; then
				CADDY_NOTE="Caddy did not start (see the error above). Fix it, then run: cd $BASE_PATH/caddy && docker compose up -d"
			fi
		fi
	fi
	rm -f "$SPAAS_DIR/_data/state/Caddyfile.init"
	start_controller
	say ""
	say "spaas is installed. The web interface: https://spaas.$BASE_DOMAIN"
	say "First login: admin / $ADMIN_PASSWORD"
	say "Change the password after the first login and remove SPAAS_ADMIN_PASSWORD from $SHOWN_DIR/.env."
	if [ -n "${CADDY_NOTE:-}" ]; then
		say ""
		say "$CADDY_NOTE"
	fi
}

setup_mode() {
	place_caddy
	place_controller
	start_controller
	say ""
	say "The spaas controller is running in setup mode."
	print_tunnel "$TOKEN" "$GUI"
	if [ "$CADDY" != 1 ]; then
		say "Caddy was not set up ($CADDY_REASON): the existing web server keeps running. See \"Existing server\":"
		say "  $DOCS_EXISTING"
	fi
}

# ------------------------------------------------------------------ tijek

main() {
	parse_args "$@"
	validate_args
	check_root_and_os
	if [ -f "$SPAAS_DIR/compose.yml" ]; then
		status
		exit 0
	fi
	check_http_client
	check_ports
	check_sshd
	check_public_address
	check_dns_env

	say "spaas will be installed on this server:"
	say "  controller:  $SHOWN_DIR ($IMAGE), web interface and setup on 127.0.0.1:$GUI, agent port $AP"
	say "  services:    $BASE_PATH"
	say "  public:      ${PUBLIC:-(set in the setup wizard)} (other nodes reach this server here over WireGuard)"
	if [ "$CADDY" = 1 ]; then
		say "  caddy:       $BASE_PATH/caddy (ports 80 and 443)"
	else
		say "  caddy:       not set up ($CADDY_REASON); see \"Existing server\": $DOCS_EXISTING"
	fi
	confirm

	trap cleanup EXIT
	install_docker
	agent_firewall
	images
	deploy_files
	write_env
	keygen
	authorize_key
	if [ "$INIT" = 1 ]; then
		init_flags
	else
		setup_mode
	fi
	agent_port_note
	say ""
	say "Controller public key (git deploy key with write access; already added to /root/.ssh/authorized_keys):"
	say "  $PUBKEY"
}

main "$@"
