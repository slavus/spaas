#!/bin/sh
# Zamjena za systemctl u testnom nodeu bez systemd-a (Dockerfile.wg). Podržava samo jedinicu wg-quick@<if>:
#   systemctl enable --now wg-quick@wg0  -> wg-quick up wg0 (ako sučelje ne postoji)
#   systemctl enable wg-quick@wg0        -> ništa (pokretanje pri bootu nema smisla u kontejneru)
# Svaki drugi poziv završava s greškom, da test ne prođe slučajno. Svaki poziv se bilježi u
# /var/log/systemctl-shim.log (test provjerava da edge nikad nije restartan).
set -eu

echo "$*" >> /var/log/systemctl-shim.log

now=0
if [ "${1:-}" = "enable" ]; then
    shift
    if [ "${1:-}" = "--now" ]; then
        now=1
        shift
    fi
    unit="${1:-}"
    case "$unit" in
        wg-quick@*)
            iface="${unit#wg-quick@}"
            if [ "$now" = 1 ] && ! ip link show dev "$iface" >/dev/null 2>&1; then
                exec wg-quick up "$iface"
            fi
            exit 0
            ;;
    esac
fi

echo "systemctl-shim: nepodržano: $*" >&2
exit 1
