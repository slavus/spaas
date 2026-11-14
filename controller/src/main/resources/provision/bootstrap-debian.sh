# ---------------------------------------------------------------------------------------------------------------
# Debian family (Debian 12, Ubuntu 22.04 and 24.04): apt, nftables (resource provision/bootstrap-debian.sh).
# ---------------------------------------------------------------------------------------------------------------

CHRONY_UNIT=chrony
APT_UPDATED=0

pkg_state() {
  local s=""
  s="$(dpkg-query -W -f='${db:Status-Status}' "$1" 2>/dev/null)" || true
  if [ "$s" = installed ]; then echo installed; else echo missing; fi
}

# needrestart only lists (NEEDRESTART_MODE=l, NEEDRESTART_SUSPEND=1): apt from the script never restarts services
# (Docker, sshd); confold keeps local configuration changes. The dpkg lock (e.g. unattended-upgrades) is waited for up to
# 10 min instead of failing right away.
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

# Fingerprint of the key Docker signs its apt repository with (docs.docker.com).
DOCKER_APT_FPR=9DC858229FC7DD38854AE2D88D81803C0EBFCD88

# The key is downloaded into a temporary file and installed only when its fingerprint matches.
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

# Input is filtered by the inet spaas table (shared step); firewalld is not used on Debian.
firewall_family() {
  :
}

# needrestart (from unattended-upgrades and from manual apt) only lists services to restart.
system_family() {
  printf '%s\n' \
    '# spaas: needrestart samo ispisuje usluge za restart, ne restartira ih (generirano)' \
    "\$nrconf{restart} = 'l';" > "$TMPD/needrestart.conf"
  ensure_file system /etc/needrestart/conf.d/50-spaas.conf 0644 "$TMPD/needrestart.conf"
}

# unattended-upgrades: security sources only (the source list is cleared and set again), no reboot.
# The Docker repository is not among the sources, so Docker is not updated here.
auto_updates() {
  printf '%s\n' \
    '// spaas: automatska ažuriranja (generirano; ne mijenjaj ručno)' \
    'APT::Periodic::Update-Package-Lists "1";' \
    'APT::Periodic::Unattended-Upgrade "1";' > "$TMPD/20auto-upgrades"
  ensure_file system /etc/apt/apt.conf.d/20auto-upgrades 0644 "$TMPD/20auto-upgrades"
  # shellcheck disable=SC2016 # ${distro_codename} is expanded by unattended-upgrades, not bash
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
