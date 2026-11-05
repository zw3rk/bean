# E34 leadership conformance

- [x] Fix scheduled leadership for zero-stake distribution members at `f = 1`; cover direct and scheduled election, certificates, and the `f < 1` control.
- [x] Add independently sourced E34 primitive and exponential comparator boundary regressions.
- [x] Add independent fractional-stake leader threshold boundary vectors.
- [x] Add an applicable independent complete Praos schedule fixture, with provenance. TPraos scheduling is not exposed by Bean’s schedule API.
- [x] Run affected checks and obtain independent Astra review before fast-forward merge to master.

# Locli BlockProp emissions

Checklist `lode/plan/2026-11-04-locli-trace-events-todo.md`. Spec
`lode/plan/2026-11-04-locli-trace-events.md`.

- [x] Emit the checklist seams. The last `gpt-6-astra` review (`codex exec -m gpt-6-astra`, xhigh, read-only) returned RIGHT after the emitter moved ahead of relay clients. `LedgerMetrics` stays silent until both utxo size and `fragmentChainDensity` exist. The workbench shim, peerless boot, and bench tools stay off this commit.
- [ ] Run the Q11 locli BlockProp smoke. `locli` was not available, so that box stays open.
