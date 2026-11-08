FROM caddy:2.10.0-builder AS builder

RUN xcaddy build \
    --with github.com/slavus/caddy-json-schema
    #--with github.com/caddy-dns/hetzner
    #--with github.com/greenpau/caddy-security
    #--with github.com/greenpau/caddy-auth-portal@v1.4.1 \
    #--with github.com/greenpau/caddy-auth  \
    #--with github.com/greenpau/caddy-auth-saml  \
    #--with github.com/greenpau/caddy-auth-portal \
    #--with github.com/greenpau/caddy-auth-jwt

    #--with github.com/greenpau/caddy-auth-jwt \

   # --with github.com/RussellLuo/caddy-ext/ratelimit

FROM caddy:2.10.0

COPY --from=builder /usr/bin/caddy /usr/bin/caddy
