#!/bin/sh
# Ulaz testnog noda za ProvisionE2EIT (systemd kao PID 1 u privilegiranom kontejneru).
#
# Privilegirani kontejner može pisati u /proc/sys, a sysctl izvan net.* (vm.*, fs.*, kernel.*) nisu odvojeni po
# kontejneru: vrijede za cijeli kernel računala na kojem se test izvodi. Skripta pripreme (sysctl iz profila base:
# vm.swappiness, vm.overcommit_memory, fs.inotify.max_user_watches) i systemd ne smiju ih mijenjati na tom računalu,
# pa je /proc/sys samo za čitanje, osim /proc/sys/net (mrežni imenski prostor kontejnera; treba ga Docker na nodeu).
# Zato u kontejneru `sysctl -p` uspije samo za net.core.somaxconn, a skripta za ostalo javlja upozorenje.
set -eu
mount --bind /proc/sys /proc/sys
mount --bind /proc/sys/net /proc/sys/net
mount -o remount,bind,ro /proc/sys
exec /sbin/init
