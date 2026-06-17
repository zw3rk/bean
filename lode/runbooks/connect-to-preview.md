---
type: Runbook
title: "Runbook — connect to Preview"
jupyter:
  jupytext:
    formats: md,ipynb
    text_representation:
      extension: .md
      format_name: markdown
      format_version: '1.3'
      jupytext_version: 1.18.1
  kernelspec:
    display_name: Bash
    language: bash
    name: bash
---

# Runbook — connect to Preview

Preview is the target network for M1 (small, fast, safe).

## Get the network config

```sh
nix develop -c ./scripts/fetch-network-config.sh preview
# -> config/preview/{config,topology,*-genesis}.json  (gitignored)
```

Key facts: **network magic = 2**, epoch length = 86400 slots, slot = 1s.
Relay addresses come from `config/preview/topology.json` (IOG public relays,
e.g. `preview-node.play.dev.cardano.org:3001`).

## Run the node (once M1 lands)

```sh
nix develop -c make run NETWORK=preview
```

## Integration test (gate)

```sh
nix develop -c make test-integration NETWORK=preview
```

`PreviewHandshakeIT` opens a TCP connection to a Preview relay, performs the N2N
handshake, and asserts a negotiated version with magic 2.

## Snapshots (M2)

For the validating-relay milestone, fetch a Conway ledger snapshot via Mithril
(preview) and place it under `snapshots/` (gitignored). See
[ADR-0004](../decisions/0004-conway-snapshot-bootstrap.md).
