#!/bin/sh
# Prepares a release commit and tag; pushing is left to you (docs/guide/release.md):
#
#   dev/release/prepare.sh <version>      e.g. 0.2.0 or 0.2.0-rc.1
#
# 1. sets <version> in controller/pom.xml, pom.xml (logchange) and the GUI package.json / package-lock.json
#    (a pre-release keeps the base version, 0.2.0 for 0.2.0-rc.1, as release.yml expects);
# 2. except for pre-releases: logchange:release moves changelog/unreleased/ to changelog/v<version>/ (with
#    release-date.txt and version-summary.md, the GitHub release notes) and regenerates CHANGELOG.md;
# 3. commits "chore(release): <version>" and creates the annotated tag v<version>.
#
# Refuses a dirty working tree, an existing tag and a release without entries in changelog/unreleased/.
# SPAAS_MVN overrides the Maven command (default: controller/mvnw -q).
set -eu

die() {
    echo "prepare.sh: $*" >&2
    exit 1
}

version="${1:-}"
printf '%s\n' "$version" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$' \
    || die "usage: dev/release/prepare.sh <version> (for example 0.2.0 or 0.2.0-rc.1, without the leading v)"
base="${version%%-*}"
tag="v$version"

cd "$(dirname "$0")/../.."
[ -z "$(git status --porcelain)" ] || die "the working tree has uncommitted changes; commit or stash them first"
if git rev-parse -q --verify "refs/tags/$tag" >/dev/null; then
    die "tag $tag already exists"
fi
prerelease=false
case "$version" in *-*) prerelease=true ;; esac
if [ "$prerelease" = false ] && ! ls changelog/unreleased/*.yml >/dev/null 2>&1; then
    die "no entries in changelog/unreleased/: a release needs at least one (see CONTRIBUTING.md)"
fi

# set_first <file> <count> <sed address regex> <replacement>: replaces the first <count> matching lines
set_first() {
    awk -v n="$2" -v re="$3" -v rep="$4" '
        n > 0 && $0 ~ re { sub(re, rep); n-- }
        { print }
    ' "$1" > "$1.tmp" && mv "$1.tmp" "$1"
}
# the project's own <version> is the first one in both poms (before dependencies and plugins)
set_first controller/pom.xml 1 '<version>[^<]*</version>' "<version>$base</version>"
set_first pom.xml 1 '<version>[^<]*</version>' "<version>$base</version>"
webui=controller/src/main/webui
set_first "$webui/package.json" 1 '"version": "[^"]*"' "\"version\": \"$base\""
# package-lock.json: the top-level version and packages[""].version
set_first "$webui/package-lock.json" 2 '"version": "[^"]*"' "\"version\": \"$base\""

if [ "$prerelease" = false ]; then
    # shellcheck disable=SC2086 # SPAAS_MVN may hold a command with arguments
    ${SPAAS_MVN:-controller/mvnw -q} logchange:release "-DversionToRelease=$version"
    [ -f "changelog/v$version/version-summary.md" ] \
        || die "logchange did not create changelog/v$version/version-summary.md"
fi

git add -A
if ! git diff --cached --quiet; then
    git commit -q -m "chore(release): $version"
fi
git tag -a "$tag" -m "spaas $version"
echo "Prepared $tag at $(git rev-parse --short HEAD). Check it, then push the commit and the tag:"
echo "  git push origin HEAD && git push origin $tag"
