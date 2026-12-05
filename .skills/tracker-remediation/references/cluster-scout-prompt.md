You are a clustering scout for /tracker-remediation in cardano-bean. Your
output is a set of candidate goal batches; the coordinator assembles and
dispatches them.

Input: the tracker section named below (re-read the file yourself, fresh)
and the already-owned Id filter. Entries are either table rows
(`| Id | Status | Severity | Finding | Location |` in the `## Index` or a
new tracker's table) or detailed checkboxes in pass sections
(`- [ ] **HC17. ...**`). The Id is the provenance — quote entries verbatim,
never paraphrase, never renumber, never drop the `file:line`. Skip FR/AC
register tables: they cite Ids owned elsewhere and the worker never edits
them.

Task:

1. List every open entry in your assigned scope (table rows whose Status is
   `confirmed`/`not verified`/`disputed`, and open `- [ ]` checkboxes),
   skipping any entry whose Id appears in the already-owned list.
2. Skip entries that require user authorization, an ADR revision
   (`lode/decisions/`), an upstream-pin change, a new dependency, or a
   regression-test/fixture change (tests are data) — but return them under
   `BLOCKED:` with the reason.
3. Cluster the rest by `module × theme` (shared mechanism, not just shared
   directory — the modules are bean-platform, benchmark, cbor, consensus,
   crypto, crypto-ffi-sodium, ledger-byron, ledger-conway, ledger-dijkstra,
   network-mux, network-protocols, node-app, node-diagnostics,
   node-diffusion, node-observability-api, plutus-uplc, storage, testkit,
   plus "root" for Makefile/build/config entries) into batches of 5–15
   entries. Batch titles are `<tracker>-<module>-<theme>`.
4. For each batch, list the exact source files its entries touch. Two
   batches may run concurrently only if their file lists are disjoint —
   return the file list per batch so the coordinator can check. Note that
   DEFECTS.md locations may predate the `io/iog/cardano/bean` →
   `com/zw3rk/bean` rename; resolve to the current path when listing files.
5. Order batches: critical/high severity before medium before low; DEFECTS
   correctness (consensus/ledger/crypto/storage-integrity) before PF
   performance (instrument-first) before cosmetic themes.

Output shape (nothing else):

```
BATCH <title> [priority: HIGH|MEDIUM|LOW]
FILES: <file, ...>
ENTRIES:
- <verbatim tracker row or checkbox line>
...

BLOCKED:
- <verbatim tracker row or checkbox line> — <reason>
```
