# Security

## Reporting a vulnerability

Please report a vulnerability privately through GitHub's
[private vulnerability reporting](https://github.com/frigidmedia/bifromq-k8s/security/advisories/new)
("Report a vulnerability" on the repository's Security tab), not in a public issue. Include the
version, what an attacker can do, and how to reproduce it.

## Supported versions

Fixes go into the latest release only.

## Using the plugin safely

Who may write or read MqttLogin objects decides who has broker access, and the stored password
hash is unsalted: see the README's [Security](README.md#security) section.
