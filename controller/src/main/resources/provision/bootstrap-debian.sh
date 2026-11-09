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
# (Docker, sshd); confold zadržava lokalne izmjene konfiguracije. Brava dpkg-a (npr. unattended-upgrades) se čeka do
# 10 min umjesto odmah neuspjeha.
apt_get() {
  wait_cloud_init
  run env DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l NEEDRESTART_SUSPEND=1 \
    apt-get -q -o DPkg::Lock::Timeout=600 -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold "$@"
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

# Otisak ključa kojim Docker potpisuje apt repozitorij (docs.docker.com).
DOCKER_APT_FPR=9DC858229FC7DD38854AE2D88D81803C0EBFCD88

# Ključ se preuzima u privremenu datoteku i postavlja tek kad mu se otisak poklapa.
docker_apt_key() {
  local id=$1 fprs
  run curl -fsSL "https://download.docker.com/linux/$id/gpg" -o "$TMPD/docker.asc"
  mkdir -m 700 "$TMPD/gnupg"
  fprs="$(GNUPGHOME="$TMPD/gnupg" gpg --batch --show-keys --with-colons "$TMPD/docker.asc" 2>/dev/null \
    | awk -F: '$1 == "fpr" { print $10 }')" || fprs=""
  case $'\n'"$fprs"$'\n' in
    *$'\n'"$DOCKER_APT_FPR"$'\n'*) ;;
    *) die "ključ Docker repozitorija nema očekivani otisak $DOCKER_APT_FPR (dobiveno: ${fprs:-ništa}); ništa nije postavljeno" ;;
  esac
  install -D -m 0644 "$TMPD/docker.asc" "$R/etc/apt/keyrings/docker.asc"
}

step_repos() {
  local id codename arch have=missing
  ensure_packages repos ca-certificates curl gnupg
  if docker_foreign; then
    log "repos: Docker je instaliran iz drugog izvora; Docker repozitorij se ne dodaje"
    return 0
  fi
  id="$(os_field ID)"
  codename="$(os_field VERSION_CODENAME)"
  case "$id" in
    debian | ubuntu) ;;
    *) die "nepodržana distribucija za Docker repozitorij: $id" ;;
  esac
  if ! [[ "$codename" =~ ^[a-z]+$ ]]; then die "neispravan VERSION_CODENAME u /etc/os-release: $codename"; fi
  if [ -s "$R/etc/apt/keyrings/docker.asc" ]; then have=present; fi
  if need repos /etc/apt/keyrings/docker.asc present "$have"; then docker_apt_key "$id"; fi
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
