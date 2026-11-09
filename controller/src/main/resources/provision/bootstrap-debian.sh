# ---------------------------------------------------------------------------------------------------------------
# Debian obitelj (Debian 12, Ubuntu 22.04 i 24.04): apt, nftables (resurs provision/bootstrap-debian.sh).
# ---------------------------------------------------------------------------------------------------------------

CHRONY_UNIT=chrony
APT_UPDATED=0

pkg_state() {
  local s=""
  s="$(dpkg-query -W -f='${db:Status-Status}' "$1" 2>/dev/null)" || true
  if [ "$s" = installed ]; then echo installed; else echo missing; fi
}

# needrestart samo ispisuje (NEEDRESTART_MODE=l, NEEDRESTART_SUSPEND=1): apt iz skripte nikad ne restartira usluge
# (Docker, sshd); confold zadržava lokalne izmjene konfiguracije.
apt_get() {
  run env DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l NEEDRESTART_SUSPEND=1 \
    apt-get -q -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold "$@"
}

apt_update_once() {
  if [ "$APT_UPDATED" = 0 ]; then
    apt_get update
    APT_UPDATED=1
  fi
}

pkg_install() {
  apt_update_once
  apt_get install -y -- "$@"
}

upgrade_system() {
  apt_update_once
  apt_get -y full-upgrade
}

step_repos() {
  local id codename arch have=missing
  ensure_packages repos ca-certificates curl
  id="$(os_field ID)"
  codename="$(os_field VERSION_CODENAME)"
  case "$id" in
    debian | ubuntu) ;;
    *) die "nepodržana distribucija za Docker repozitorij: $id" ;;
  esac
  if ! [[ "$codename" =~ ^[a-z]+$ ]]; then die "neispravan VERSION_CODENAME u /etc/os-release: $codename"; fi
  if [ -s "$R/etc/apt/keyrings/docker.asc" ]; then have=present; fi
  if need repos /etc/apt/keyrings/docker.asc present "$have"; then
    install -d -m 0755 "$R/etc/apt/keyrings"
    run curl -fsSL "https://download.docker.com/linux/$id/gpg" -o "$R/etc/apt/keyrings/docker.asc"
    chmod a+r "$R/etc/apt/keyrings/docker.asc"
  fi
  arch="$(dpkg --print-architecture)"
  printf 'deb [arch=%s signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/%s %s stable\n' \
    "$arch" "$id" "$codename" > "$TMPD/docker.list"
  ensure_file repos /etc/apt/sources.list.d/docker.list 0644 "$TMPD/docker.list"
  if [ "$FILE_CHANGED" = 1 ]; then
    APT_UPDATED=0
    apt_update_once
  fi
}

# Ulaz filtrira tablica inet spaas (zajednički korak); firewalld na Debianu se ne koristi.
firewall_family() {
  :
}

# needrestart (i iz unattended-upgrades i iz ručnog apt-a) samo popisuje usluge za restart.
system_family() {
  printf '%s\n' \
    '# spaas: needrestart samo ispisuje usluge za restart, ne restartira ih (generirano)' \
    "\$nrconf{restart} = 'l';" > "$TMPD/needrestart.conf"
  ensure_file system /etc/needrestart/conf.d/50-spaas.conf 0644 "$TMPD/needrestart.conf"
}

# unattended-upgrades: samo sigurnosni izvori (popis izvora se briše i postavlja iznova), bez ponovnog pokretanja.
# Docker repozitorij nije među izvorima, pa se Docker ovdje ne ažurira.
auto_updates() {
  printf '%s\n' \
    '// spaas: automatska ažuriranja (generirano; ne mijenjaj ručno)' \
    'APT::Periodic::Update-Package-Lists "1";' \
    'APT::Periodic::Unattended-Upgrade "1";' > "$TMPD/20auto-upgrades"
  ensure_file system /etc/apt/apt.conf.d/20auto-upgrades 0644 "$TMPD/20auto-upgrades"
  # shellcheck disable=SC2016 # ${distro_codename} širi unattended-upgrades, ne bash
  printf '%s\n' \
    '// spaas: samo sigurnosna ažuriranja, bez ponovnog pokretanja (generirano; ne mijenjaj ručno)' \
    '#clear Unattended-Upgrade::Allowed-Origins;' \
    '#clear Unattended-Upgrade::Origins-Pattern;' \
    'Unattended-Upgrade::Origins-Pattern {' \
    '        "origin=Debian,codename=${distro_codename}-security,label=Debian-Security";' \
    '        "origin=Ubuntu,archive=${distro_codename}-security,label=Ubuntu";' \
    '};' \
    'Unattended-Upgrade::Automatic-Reboot "false";' > "$TMPD/52spaas-unattended-upgrades"
  ensure_file system /etc/apt/apt.conf.d/52spaas-unattended-upgrades 0644 "$TMPD/52spaas-unattended-upgrades"
}

step_selinux() {
  log "selinux: samo RHEL obitelj"
}

base_path_created() {
  :
}
