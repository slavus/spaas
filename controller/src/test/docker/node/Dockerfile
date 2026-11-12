# Testni node za SingleNodeE2EIT i NativeImageSmokeIT: Docker (dind) + sshd, prijava kao root samo ključem; git
# (NativeImageSmokeIT: bare repo klastera na nodeu, kontroler ga klonira preko ssh://).
# Javni ključ dolazi iz testa kroz varijablu AUTHORIZED_KEY.
FROM docker:27-dind

RUN apk add --no-cache --upgrade openssh-client-default openssh-server curl perl git \
    && ssh-keygen -A \
    && mkdir -p /root/.ssh \
    && chmod 700 /root/.ssh \
    && printf 'PermitRootLogin prohibit-password\nPasswordAuthentication no\nKbdInteractiveAuthentication no\n' \
        >> /etc/ssh/sshd_config

COPY node-entrypoint.sh /usr/local/bin/node-entrypoint.sh
RUN chmod 755 /usr/local/bin/node-entrypoint.sh

EXPOSE 22
ENTRYPOINT ["/usr/local/bin/node-entrypoint.sh"]
