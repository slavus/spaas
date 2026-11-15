#!/bin/sh
# Stanje taga spaas-node / spaas-caddy u registryju prije objave (release.yml, dev/release/release-images.sh):
#
#   dev/release/image-state.sh [--first-release] <image:tag> <sha256 konteksta>
#
# Ispiše:
#   absent     tag ne postoji (samo jasno "<ref>: not found" / "manifest unknown"; uz --first-release i 401/403/denied,
#              jer GHCR za paket koji još ne postoji odgovara kao za tuđi; release.yml odbija --first-release čim
#              spaas-controller već ima objavljen tag)
#   same       tag postoji i svaka arhitektura ima labelu net.slavus.spaas.context-sha256 jednaku <sha>
#   different  tag postoji, a labela (bilo koje arhitekture) nedostaje ili je drugačija: images/* se promijenio bez
#              novog taga (SpaasImages.NODE_TAG / CADDY_TAG)
# Svaka druga greška registryja: izlaz 1 (fail closed: nepromjenjiv tag se nikad ne prepisuje "na slijepo").
set -eu

first=false
if [ "${1:-}" = --first-release ]; then
    first=true
    shift
fi
ref="${1:-}"
sha="${2:-}"
if ! printf '%s\n' "$ref" | grep -Eq '^[a-z0-9]+([._-][a-z0-9]+)*(:[0-9]+)?(/[a-z0-9]+([._-][a-z0-9]+)*)+:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$' \
        || ! printf '%s\n' "$sha" | grep -Eq '^[0-9a-f]{64}$'; then
    echo "Upotreba: dev/release/image-state.sh [--first-release] <image:tag> <sha256 konteksta>" >&2
    exit 2
fi

if out="$(docker buildx imagetools inspect --format '{{json .Image}}' "$ref" 2>&1)"; then
    # indeks (platforma -> image; unknown/unknown su atestacije) ili jedan image; labele svih arhitektura
    labels="$(printf '%s' "$out" | jq -r '
        (if has("config") then [.] else [to_entries[] | select(.key | startswith("unknown") | not) | .value] end)
        | map(.config.Labels["net.slavus.spaas.context-sha256"] // "") | unique | join(" ")')"
    if [ "$labels" = "$sha" ]; then echo same; else echo different; fi
    exit 0
fi
# "not found" samo za ovaj image (ne npr. "sh: docker: not found")
if printf '%s' "$out" | grep -Fq "$ref: not found" \
        || printf '%s' "$out" | grep -Eiq 'manifest unknown|name unknown|no such manifest'; then
    echo absent
    exit 0
fi
if [ "$first" = true ] && printf '%s' "$out" | grep -Eiq '\b40[13]\b|denied|unauthorized|forbidden'; then
    echo absent
    exit 0
fi
printf '%s\n' "$out" >&2
exit 1
