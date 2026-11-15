# Security policy

spaas manages SSH keys, encrypted secrets and root access to your servers, so security reports are taken seriously.

## Reporting a vulnerability

Please do not open a public issue. Report it privately through GitHub:
[Report a vulnerability](https://github.com/slavus/spaas/security/advisories/new) (Security tab, "Report a
vulnerability").

Include what you found, the affected version, steps to reproduce and the impact you expect. You will get an answer
within 7 days. Once a fix is released, the advisory is published with credit to you, unless you prefer otherwise.

## Supported versions

spaas is before 1.0. Security fixes are made for the latest release only; upgrade to it with the steps in
[Upgrade](docs/guide/upgrade.md).

| Version | Supported |
|---|---|
| latest release | yes |
| older releases | no |

## Scope

In scope: the controller and its GUI, `install.sh`, the `spaas-node` and `spaas-caddy` images, the files in
`deploy/`, and the catalogue templates in `catalog/`. Vulnerabilities in the apps that the templates install should
be reported to those projects.
