#!/bin/sh
# Pokreće dockerd (preko izvornog dind entrypointa) i sshd; spreman je kad `docker info` uspije.
set -eu

printf '%s\n' "${AUTHORIZED_KEY:?AUTHORIZED_KEY nije postavljen}" > /root/.ssh/authorized_keys
chmod 600 /root/.ssh/authorized_keys

# DOCKERD_ARGS: dodatni argumenti dockerda iz testa (npr. --insecure-registry=<ip>:5000); namjerno bez navodnika
# shellcheck disable=SC2086
dockerd-entrypoint.sh dockerd ${DOCKERD_ARGS:-} >/var/log/dockerd.log 2>&1 &

i=0
until docker info >/dev/null 2>&1; do
    i=$((i + 1))
    if [ "$i" -gt 120 ]; then
        echo "dockerd se nije pokrenuo" >&2
        cat /var/log/dockerd.log >&2
        exit 1
    fi
    sleep 1
done
echo "spaas-node: docker spreman"

exec /usr/sbin/sshd -D -e
