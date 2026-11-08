package net.slavus.spaas.caddy.config;

import net.slavus.spaas.caddy.config.apps.Events;
import net.slavus.spaas.caddy.config.apps.Http;
import net.slavus.spaas.caddy.config.apps.Pki;
import net.slavus.spaas.caddy.config.apps.Tls;

public record Apps(Events events, Http http, Pki pki, Tls tls) { }
