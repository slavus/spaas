#!/bin/sh
# Lokalno isto što radi .github/workflows/release.yml, samo za arhitekturu ovog stroja i bez multi-arch manifesta:
#
#   dev/release/release-images.sh <verzija> [--push] [--skip-controller]
#
#   <prefiks>/spaas-controller:<verzija> (i :latest, osim za predizdanje s '-')  ← Dockerfile.native (dev/release/native-build.sh)
#   <prefiks>/spaas-node:<NODE_TAG>                                               ← images/node
#   <prefiks>/spaas-caddy:<CADDY_TAG>                                             ← images/caddy
#
# Prefiks: SPAAS_IMAGES_PREFIX (zadano ghcr.io/slavus, kao SpaasImages.DEFAULT_PREFIX); tagovi spaas-node i spaas-caddy
# iz SpaasImages.java (NODE_TAG, CADDY_TAG), kao u workflowu. Bez --push samo gradi i tagira. --push objavljuje samo
# ovu arhitekturu (na pravi registry izdanja ne: workflow objavljuje amd64 + arm64); već objavljen tag spaas-node ili
# spaas-caddy se ne prepisuje. --skip-controller: samo spaas-node i spaas-caddy (stroj bez ~7 GB slobodne memorije).
#
# Na kraju ispisuje imena koja je build stvorio (datoteka controller/target/release-images.created), da ih se može
# ukloniti ciljano: docker image rm $(cat controller/target/release-images.created). Globalni prune nikad.
set -eu

usage() {
    echo "Upotreba: dev/release/release-images.sh <verzija> [--push] [--skip-controller]" >&2
    exit 2
}

version="${1:-}"
[ -n "$version" ] || usage
shift
push=false
controller=true
for a in "$@"; do
    case "$a" in
        --push) push=true ;;
        --skip-controller) controller=false ;;
        *) usage ;;
    esac
done
if ! printf '%s\n' "$version" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$'; then
    echo "Neispravna verzija: $version (npr. 0.9.0 ili 0.9.0-rc.1)" >&2
    exit 2
fi

root="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$root"
src=controller/src/main/java/net/slavus/spaas/SpaasImages.java
node_tag="$(sed -n 's/.*NODE_TAG = "\(.*\)";/\1/p' "$src")"
caddy_tag="$(sed -n 's/.*CADDY_TAG = "\(.*\)";/\1/p' "$src")"
node_sha="$(sed -n '/NODE_CONTEXT_SHA256 =/{n;s/.*"\([0-9a-f]*\)".*/\1/p}' "$src")"
caddy_sha="$(sed -n '/CADDY_CONTEXT_SHA256 =/{n;s/.*"\([0-9a-f]*\)".*/\1/p}' "$src")"
for t in "$node_tag" "$caddy_tag"; do
    if ! printf '%s\n' "$t" | grep -Eq '^[0-9A-Za-z._-]+$'; then
        echo "NODE_TAG / CADDY_TAG u $src nisu ispravni: '$t'" >&2
        exit 1
    fi
done
for s in "$node_sha" "$caddy_sha"; do
    if ! printf '%s\n' "$s" | grep -Eq '^[0-9a-f]{64}$'; then
        echo "*_CONTEXT_SHA256 u $src nije ispravan: '$s'" >&2
        exit 1
    fi
done
prefix="${SPAAS_IMAGES_PREFIX:-ghcr.io/slavus}"
prefix="${prefix%/}"
source_url="https://github.com/slavus/spaas"

if [ "$push" = true ] && [ "$prefix" = ghcr.io/slavus ] && [ "${SPAAS_RELEASE_LOCAL_PUSH:-}" != 1 ]; then
    # jedna arhitektura pod tagom izdanja bi zamijenila multi-arch manifest workflowa
    echo "--push na ghcr.io/slavus objavljuje samo $(uname -m); izdanje ide kroz release.yml." \
        "Namjerno: SPAAS_RELEASE_LOCAL_PUSH=1" >&2
    exit 2
fi

controller_img="$prefix/spaas-controller"
node_img="$prefix/spaas-node:$node_tag"
caddy_img="$prefix/spaas-caddy:$caddy_tag"
controller_tags="$version"
case "$version" in *-*) ;; *) controller_tags="$version latest" ;; esac

mkdir -p controller/target
created=controller/target/release-images.created
: > "$created"

# tag koji prije builda nije postojao ide u popis stvorenih (postojeći, npr. iz NodeImageIT, ostaje kakav jest)
note_new() {
    docker image inspect "$1" >/dev/null 2>&1 || echo "$1" >> "$created"
}

if [ "$controller" = true ]; then
    for t in $controller_tags; do note_new "$controller_img:$t"; done
    echo "== $controller_img:$version (native, dev/release/native-build.sh)"
    IMAGE="$controller_img" IMAGES_PREFIX="$prefix" dev/release/native-build.sh "$version"
    for t in $controller_tags; do
        [ "$t" = "$version" ] || docker tag "$controller_img:$version" "$controller_img:$t"
    done
fi

# labela sha konteksta: kontroler nakon pulla provjerava da je image iz istog konteksta kao ugrađeni (ImageEnsure)
build_plain() {
    img="$1" ctx="$2" title="$3" tag="$4" sha="$5"
    note_new "$img"
    echo "== $img ($ctx)"
    DOCKER_BUILDKIT=1 docker build \
        --label org.opencontainers.image.title="$title" \
        --label org.opencontainers.image.version="$tag" \
        --label org.opencontainers.image.source="$source_url" \
        --label net.slavus.spaas.context-sha256="$sha" \
        -t "$img" "$ctx"
}
build_plain "$node_img" images/node spaas-node "$node_tag" "$node_sha"
build_plain "$caddy_img" images/caddy spaas-caddy "$caddy_tag" "$caddy_sha"

if [ "$push" = true ]; then
    # kao release.yml: samo jasno "nema ga" se objavljuje; drugi kontekst ili greška registryja: prekid (fail closed)
    for pair in "$node_img $node_sha" "$caddy_img $caddy_sha"; do
        img="${pair% *}" sha="${pair#* }"
        state="$(sh dev/release/image-state.sh "$img" "$sha")" || { echo "Stanje $img nije poznato, ništa se ne objavljuje" >&2; exit 1; }
        case "$state" in
            absent) docker push "$img" ;;
            same) echo "$img je već objavljen iz istog konteksta: ne prepisuje se" ;;
            *) echo "$img je objavljen iz drugog konteksta: povećaj tag u SpaasImages" >&2; exit 1 ;;
        esac
    done
    if [ "$controller" = true ]; then
        for t in $controller_tags; do docker push "$controller_img:$t"; done
    fi
fi

echo
echo "Imageovi (arhitektura $(uname -m)):"
[ "$controller" = true ] && for t in $controller_tags; do echo "  $controller_img:$t"; done
echo "  $node_img"
echo "  $caddy_img"
if [ -s "$created" ]; then
    echo "Novi tagovi ovog builda ($created):"
    sed 's/^/  /' "$created"
fi
