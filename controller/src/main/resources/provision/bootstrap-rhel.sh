# ---------------------------------------------------------------------------------------------------------------
# RHEL obitelj (Rocky, Alma, RHEL 9): dnf, firewalld, SELinux (resurs provision/bootstrap-rhel.sh).
# ---------------------------------------------------------------------------------------------------------------

CHRONY_UNIT=chronyd

# Svaki poziv dnf-a (i kroz run) najprije jednom čeka cloud-init svježeg servera (wait_cloud_init).
dnf() {
  wait_cloud_init
  command dnf "$@"
}

# Paket ili paket koji ga pruža (npr. curl-minimal za curl), da dnf ne javlja sukob.
pkg_state() {
  if rpm -q --quiet --whatprovides "$1" 2>/dev/null; then echo installed; else echo missing; fi
}

pkg_install() {
  run dnf -y install -- "$@"
}

upgrade_system() {
  run dnf -y upgrade --refresh
}

is_rhel() {
  [ "$(os_field ID)" = rhel ]
}

# CRB (codeready-builder na RHEL-u) je uključen ako je u nekoj .repo datoteci sekcija s enabled=1 (zadano 1).
crb_state() {
  local f state=disabled
  for f in "$R"/etc/yum.repos.d/*.repo; do
    if [ -f "$f" ] && awk '
      /^\[/ {
        if (crb && on) ok = 1
        crb = ($0 ~ /^\[(crb|codeready-builder-for-rhel-9-[a-z0-9_]+-rpms)\]/); on = 1; next
      }
      crb && /^enabled[ \t]*=/ { v = $0; sub(/^enabled[ \t]*=[ \t]*/, "", v); on = (v == "1" || v == "yes" || v == "true") }
      END { if (crb && on) ok = 1; exit ok ? 0 : 1 }' "$f"; then
      state=enabled
    fi
  done
  printf '%s' "$state"
}

step_repos() {
  local docker_repo=centos
  ensure_packages repos dnf-plugins-core
  if need repos "repozitorij crb" enabled "$(crb_state)"; then
    if is_rhel; then
      run subscription-manager repos --enable "codeready-builder-for-rhel-9-$(uname -m)-rpms"
    else
      run dnf config-manager --set-enabled crb
    fi
  fi
  if need repos "paket epel-release" installed "$(pkg_state epel-release)"; then
    if is_rhel; then
      # paket s URL-a: ključ EPEL-a prvo, pa provjera potpisa (localpkg_gpgcheck)
      run rpm --import https://dl.fedoraproject.org/pub/epel/RPM-GPG-KEY-EPEL-9
      run dnf -y install --setopt=localpkg_gpgcheck=1 -- \
        https://dl.fedoraproject.org/pub/epel/epel-release-latest-9.noarch.rpm
    else
      pkg_install epel-release
    fi
  fi
  if docker_foreign; then
    log "repos: Docker je instaliran iz drugog izvora; repozitorij docker-ce se ne dodaje"
    return 0
  fi
  if is_rhel; then docker_repo=rhel; fi
  if need repos /etc/yum.repos.d/docker-ce.repo present \
    "$(if [ -s "$R/etc/yum.repos.d/docker-ce.repo" ]; then echo present; else echo missing; fi)"; then
    run dnf config-manager --add-repo "https://download.docker.com/linux/$docker_repo/docker-ce.repo"
  fi
}

# Ulaz filtrira firewalld: zona spaas (profil + port SSH-a noda + WireGuard) je zadana, a wg0 je u zoni trusted.
# Ako firewalld dosad nije radio, zona se postavlja prije pokretanja (port SSH-a je otvoren od prve sekunde), a
# Docker se nakon prvog pokretanja restarta (live-restore čuva kontejnere) da u firewalldu dobije zonu docker;
# bez toga firewalld odbija promet kontejnera.
firewall_family() {
  local active=0 reload=0 started=0 default_zone trusted=no
  if [ "$CHECK" = 0 ] && ! command -v firewall-cmd >/dev/null 2>&1; then
    die "firewalld nije instaliran (paket firewalld iz profila base)"
  fi
  if svc_active firewalld; then active=1; fi
  b64file spaas.xml "$FIREWALLD_ZONE_B64"
  ensure_file firewall /etc/firewalld/zones/spaas.xml 0644 "$TMPD/spaas.xml"
  if [ "$FILE_CHANGED" = 1 ] && [ "$active" = 1 ]; then run firewall-cmd --reload; fi
  default_zone="$(conf_value "$R/etc/firewalld/firewalld.conf" DefaultZone)"
  if need firewall "firewalld DefaultZone" spaas "${default_zone:-missing}"; then
    if [ "$active" = 1 ]; then
      run firewall-cmd --set-default-zone=spaas
    else
      run firewall-offline-cmd --set-default-zone=spaas
    fi
  fi
  if grep -q -F '<interface name="wg0"/>' "$R/etc/firewalld/zones/trusted.xml" 2>/dev/null; then trusted=yes; fi
  if need firewall "wg0 u zoni trusted" yes "$trusted"; then
    if [ "$active" = 1 ]; then
      run firewall-cmd --permanent --zone=trusted --add-interface=wg0
      reload=1
    else
      run firewall-offline-cmd --zone=trusted --add-interface=wg0
    fi
  fi
  if need firewall "firewalld enabled" enabled "$(svc_state is-enabled firewalld)"; then
    run systemctl enable firewalld
  fi
  if [ "$active" = 0 ]; then
    if need firewall "firewalld active" active "$(svc_state is-active firewalld)"; then
      run systemctl start firewalld
      started=1
    fi
  elif [ "$reload" = 1 ]; then
    run firewall-cmd --reload
  fi
  if [ "$started" = 1 ] && svc_active docker; then
    if has_containers && [ "$(docker_live_restore)" != true ]; then
      warn "firewalld je prvi put pokrenut, ali Docker nema live-restore; Docker se ne restarta (kontejneri bi stali), pa promet kontejnera može biti odbijen dok se Docker ručno ne restarta"
    else
      log "firewall: firewalld je prvi put pokrenut; Docker se restarta da dobije svoju zonu (kontejneri rade dalje)"
      restart_docker_after_firewalld
    fi
  fi
  default_route_zone
}

# Docker 29+ i sam reagira na pokretanje firewalld-a: dodaje trajnu zonu docker i zatim radi reload. Ako ga restart
# prekine između ta dva poziva, zona docker postoji samo u trajnoj konfiguraciji. Svaki novi dockerd tada pada
# ("INVALID_ZONE: docker", sve dok firewalld ne napravi reload), a ni systemctl reset-failed ni ponovni restart sami ne
# pomažu. Zato se nakon neuspjelog restarta radi reload firewalld-a i Docker se pokreće još jednom. Ako ni tada ne
# krene, ispisuje se njegov journal i skripta staje.
restart_docker_after_firewalld() {
  if run systemctl restart docker; then return 0; fi
  warn "Docker se nakon prvog pokretanja firewalld-a nije pokrenuo (npr. INVALID_ZONE: docker, zona docker samo u trajnoj konfiguraciji); firewalld radi reload i Docker se pokreće još jednom"
  journalctl -u docker -n 20 --no-pager >&2 || true
  run firewall-cmd --reload || true
  run systemctl reset-failed docker || true
  if run systemctl restart docker; then return 0; fi
  journalctl -u docker -n 80 --no-pager >&2 || true
  systemctl status docker --no-pager -l >&2 || true
  die "Docker se ni nakon reloada firewalld-a i ponovnog pokušaja nije pokrenuo (journal Dockera je iznad)"
}

# Sučelje zadane rute mora biti u zoni spaas; sučelje izričito vezano uz drugu zonu (npr. connection.zone u
# NetworkManageru) zaobilazi zonu iz profila. Ne mijenja se automatski, samo se javlja.
default_route_zone() {
  local iface zone
  if ! svc_active firewalld; then return 0; fi
  iface="$(ip route show default 2>/dev/null | awk '!f { for (i = 1; i < NF; i++) if ($i == "dev") { print $(i + 1); f = 1 } }')" \
    || iface=""
  if [ -z "$iface" ]; then return 0; fi
  zone="$(firewall-cmd --get-zone-of-interface="$iface" 2>/dev/null)" || zone=""
  # sučelje bez zone ide u zadanu zonu
  zone="${zone:-$(conf_value "$R/etc/firewalld/firewalld.conf" DefaultZone)}"
  if need firewall "$iface u zoni" spaas "${zone:-nepoznata}"; then
    warn "sučelje $iface je u zoni $zone, ne u zoni spaas; veži ga uz zonu spaas (npr. nmcli connection modify <veza> connection.zone spaas)"
  fi
}

system_family() {
  :
}

# dnf-automatic: samo sigurnosna ažuriranja, primjenjuju se, bez ponovnog pokretanja (reboot = never). Docker CE
# repo nema sigurnosnih obavijesti, pa se Docker ovdje ne ažurira.
auto_updates() {
  printf '%s\n' \
    '# spaas: samo sigurnosna ažuriranja, bez ponovnog pokretanja (generirano; ne mijenjaj ručno)' \
    '[commands]' \
    'upgrade_type = security' \
    'random_sleep = 0' \
    'network_online_timeout = 60' \
    'download_updates = yes' \
    'apply_updates = yes' \
    'reboot = never' \
    '' \
    '[emitters]' \
    'emit_via = stdio' \
    '' \
    '[base]' \
    'debuglevel = 1' > "$TMPD/automatic.conf"
  ensure_file system /etc/dnf/automatic.conf 0644 "$TMPD/automatic.conf"
  svc_ensure system dnf-automatic.timer
}

# SELinux: način u /etc/selinux/config (vrijedi nakon ponovnog pokretanja; isključeni SELinux se ne uključuje
# automatski jer traži relabel) i oznaka container_file_t za basePath.
step_selinux() {
  local cfg rule have
  if [ "$IN_CONTAINER" = 1 ]; then
    if [ -n "$SELINUX_MODE" ]; then skipped selinux "SELINUX u /etc/selinux/config" "$SELINUX_MODE"; fi
    skipped selinux "fcontext $BASE_PATH(/.*)?" container_file_t
    return 0
  fi
  if [ -n "$SELINUX_MODE" ]; then
    cfg="$(conf_value "$R/etc/selinux/config" SELINUX)"
    if [ "$cfg" = disabled ]; then
      if need selinux "SELINUX u /etc/selinux/config" "$SELINUX_MODE" "$cfg"; then
        warn "SELinux je isključen; uključivanje traži relabel i ponovno pokretanje, pa se radi ručno"
      fi
    elif need selinux "SELINUX u /etc/selinux/config" "$SELINUX_MODE" "${cfg:-missing}"; then
      run sed -i "s/^SELINUX=.*/SELINUX=$SELINUX_MODE/" "$R/etc/selinux/config"
      log "selinux: način $SELINUX_MODE vrijedi nakon ponovnog pokretanja"
    fi
  fi
  rule="$BASE_PATH(/.*)?"
  if ! command -v semanage >/dev/null 2>&1; then
    if [ "$CHECK" = 0 ]; then die "semanage nije instaliran (paket policycoreutils-python-utils iz profila base)"; fi
    need selinux "fcontext $rule" container_file_t "semanage nije instaliran" || true
    return 0
  fi
  have="$(semanage fcontext -l -C 2>/dev/null \
    | awk -v r="$rule" '$1 == r { n = split($NF, a, ":"); if (n >= 3) t = a[3] } END { print t }')" || have=""
  if need selinux "fcontext $rule" container_file_t "${have:-missing}"; then
    if [ -n "$have" ]; then
      run semanage fcontext -m -t container_file_t "$rule"
    else
      run semanage fcontext -a -t container_file_t "$rule"
    fi
    if [ -d "$R$BASE_PATH" ]; then run restorecon -R "$BASE_PATH"; fi
  fi
}

# Novi basePath dobiva oznaku iz pravila koraka SELINUX.
base_path_created() {
  if [ "$IN_CONTAINER" != 1 ] && command -v selinuxenabled >/dev/null 2>&1 && selinuxenabled; then
    run restorecon "$BASE_PATH"
  fi
}
