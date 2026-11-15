#!/bin/sh
# Native image kontrolera u Dockeru (višefazni controller/src/main/docker/Dockerfile.native), iz korijena repoa.
#
#   dev/release/native-build.sh <tag>       → spaas/controller:<tag> (ime imagea: IMAGE, npr. ghcr.io/slavus/spaas-controller)
#
# Sloj builda, maven i npm cache (BuildKit cache mountovi spaas-m2, spaas-npm) su u Docker rootu, ne na /home.
# Prije builda provjerava mjesto i memoriju (izlaz 3 ako ih nema dovoljno). Log: controller/target/native-build.log.
# Okolina: NATIVE_XMX (zadano 5g), MIN_VAR_GB (15), MIN_MEM_GB (7), MIN_HOME_GB (3), IMAGE (spaas/controller),
# IMAGES_PREFIX (build argument, prefiks registryja spaas-node/spaas-caddy; zadano iz Dockerfilea).
#
# Čišćenje je namjerno usko: samo viseći imageovi ovog imagea (labela). Globalni `docker builder prune` ili
# `docker image prune` bez filtra brišu build cache i imageove drugih projekata na istom stroju; ne dodavati ih.
set -eu

tag="${1:-}"
if [ -z "$tag" ]; then
    echo "Upotreba: dev/release/native-build.sh <tag>" >&2
    exit 2
fi

root="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$root"
xmx="${NATIVE_XMX:-5g}"
image="${IMAGE:-spaas/controller}"
min_var="${MIN_VAR_GB:-15}"
min_mem="${MIN_MEM_GB:-7}"
min_home="${MIN_HOME_GB:-3}"

# slobodno mjesto u GB na datotečnom sustavu putanje
free_gb() {
    df -Pk "$1" | awk 'NR == 2 { printf "%d", $4 / 1048576 }'
}

docker_root="$(docker info -f '{{.DockerRootDir}}' 2>/dev/null || echo /var/lib/docker)"
[ -d "$docker_root" ] || docker_root=/var
var_gb="$(free_gb "$docker_root")"
home_gb="$(free_gb "$HOME")"
mem_gb="$(awk '/^MemAvailable:/ { printf "%d", $2 / 1048576 }' /proc/meminfo)"

if [ "$var_gb" -lt "$min_var" ]; then
    echo "Premalo mjesta za Docker ($docker_root): ${var_gb} GB, treba ${min_var} GB" >&2
    exit 3
fi
if [ "$home_gb" -lt "$min_home" ]; then
    echo "Premalo mjesta na $HOME: ${home_gb} GB, treba ${min_home} GB" >&2
    exit 3
fi
if [ "$mem_gb" -lt "$min_mem" ]; then
    echo "Premalo slobodne memorije: ${mem_gb} GB (MemAvailable), treba ${min_mem} GB" >&2
    exit 3
fi

mkdir -p controller/target
log=controller/target/native-build.log
: > "$log"
{
    echo "== $image:$tag, NATIVE_XMX=$xmx, $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "== docker system df (prije)"
    docker system df || true
} >> "$log" 2>&1

start=$(date +%s)
status=0
DOCKER_BUILDKIT=1 docker build \
    -f controller/src/main/docker/Dockerfile.native \
    --build-arg SPAAS_VERSION="$tag" \
    --build-arg NATIVE_XMX="$xmx" \
    ${IMAGES_PREFIX:+--build-arg IMAGES_PREFIX="$IMAGES_PREFIX"} \
    --progress=plain \
    -t "$image:$tag" \
    . >> "$log" 2>&1 || status=$?
end=$(date +%s)

{
    echo "== izlaz $status, trajanje $((end - start)) s"
    # samo viseći imageovi ovog imagea (labela); build cache i tuđi imageovi se NE diraju
    # (globalni `docker builder prune` bi obrisao cache drugih projekata na istom stroju)
    docker image prune -f --filter label=org.opencontainers.image.title=spaas-controller || true
    echo "== docker system df (poslije)"
    docker system df || true
} >> "$log" 2>&1
docker system df 2>/dev/null | grep -i 'build cache' || true
echo "Build cache se ne briše automatski (dijeli se s drugim projektima). Ručno i ciljano, ako treba mjesta:" \
    "'docker buildx du --verbose', pa 'docker builder prune --filter id=<id>' za zapise ovog builda."

if [ "$status" -ne 0 ]; then
    echo "Native build nije uspio (izlaz $status), vidi $log" >&2
    exit "$status"
fi
echo "$image:$tag ($((end - start)) s), log: $log"
docker image ls "$image:$tag"
