# Testni node za ProvisionE2EIT: Rocky 9 sa systemd-om kao PID 1, sshd-om i lozinkom za root (postavlja je test),
# bez Dockera. Pokreće se privilegirano, s cgroupns=host i tmpfs na /run i /tmp.
#
# Samo za testno okruženje (produkcijski profili i skripta se ne mijenjaju):
# - paketi kao na cloud slici (python3, dbus, iproute, procps), bez Dockera, firewalld-a, fail2bana i chronyja
# - jedinice koje bi iz privilegiranog kontejnera dirale računalo na kojem se test izvodi su maskirane: sysctl,
#   binfmt, moduli kernela, udev (ponovno okidanje uređaja računala), audit, getty
# - chrony bez upravljanja satom (-x): u privilegiranom kontejneru bi mijenjao sat računala; /etc/sysconfig/chronyd
#   je %config(noreplace) paketa, pa ostaje
# - 50-cloud-init.conf kao na Hetzneru (lozinka i root dopušteni); 00-spaas.conf mora ga nadjačati
# - SetEnv SPAAS_IN_CONTAINER=1: svaka SSH naredba kontrolera (skripta pripreme, --check) vidi zastavicu kontejnera
# - /var/lib/docker i /var/lib/containerd su volumeni: overlayfs Dockera na nodeu ne radi na overlayfs korijenu
#   kontejnera (volumen je na disku računala), pa daemon.json profila ostaje kakav jest (bez vfs)
FROM rockylinux/rockylinux:9

ENV container=docker
RUN dnf -y install systemd dbus openssh-server openssh-clients iproute procps-ng python3 kmod util-linux \
        hostname \
    && dnf clean all \
    && systemctl mask systemd-sysctl.service systemd-binfmt.service proc-sys-fs-binfmt_misc.automount \
        proc-sys-fs-binfmt_misc.mount systemd-modules-load.service systemd-udevd.service \
        systemd-udevd-control.socket systemd-udevd-kernel.socket systemd-udev-trigger.service \
        systemd-udev-settle.service systemd-journald-audit.socket getty.target console-getty.service \
        systemd-remount-fs.service sys-kernel-config.mount sys-kernel-debug.mount sys-kernel-tracing.mount \
        sys-fs-fuse-connections.mount \
    && systemctl enable sshd.service \
    && printf 'PasswordAuthentication yes\nPermitRootLogin yes\n' > /etc/ssh/sshd_config.d/50-cloud-init.conf \
    && printf '\nSetEnv SPAAS_IN_CONTAINER=1\n' >> /etc/ssh/sshd_config \
    && printf 'OPTIONS="-F 2 -x"\n' > /etc/sysconfig/chronyd

COPY spaas-e2e-init.sh /usr/local/sbin/spaas-e2e-init
RUN chmod 755 /usr/local/sbin/spaas-e2e-init

VOLUME ["/var/lib/docker", "/var/lib/containerd"]
STOPSIGNAL SIGRTMIN+3
ENTRYPOINT ["/usr/local/sbin/spaas-e2e-init"]
