<!-- @formatter:off -->
<!-- noinspection -->
<!-- Prevents auto format, for JetBrains IDE File > Settings > Editor > Code Style (Formatter Tab) > Turn formatter on/off with markers in code comments  -->

<!-- This file is automatically generate by logchange tool 🌳 🪓 => 🪵 -->
<!-- Visit https://github.com/logchange/logchange and leave a star 🌟 -->
<!-- !!! ⚠️ DO NOT MODIFY THIS FILE, YOUR CHANGES WILL BE LOST ⚠️ !!! -->


[0.2.0] - 2026-12-28
--------------------

### Added (1 change)

- Keep your own Caddy: on a server that already runs Caddy, spaas can add its routes through one import line and leave your container, image and Caddyfile unchanged. Taking over an existing Caddy now validates the new configuration before the old Caddy is stopped. 

### Security (1 change)

- Taking over an existing Caddy no longer writes the environment variables of the old Caddy container to the job output. If you took over a Caddy with version 0.1.0 and its Caddyfile uses variables, replace those tokens. 


