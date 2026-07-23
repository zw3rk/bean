---
type: Report
title: "PKG-07 proposed zw3rk API census at 6ed2bc236"
date: 2026-07-23
---

# PKG-07 proposed zw3rk API census at `6ed2bc236`

## Result and authority boundary

PKG-07 records a reproducible proposal for the zw3rk types currently consumed by the Kalxas and
Bitgongjakso path sets. It does not accept D-02B, define durable publication coordinates, authorize a
source cut, or grant publication, remote, deployment, or live-system authority.

The pinned census base is
`6ed2bc236da11e011dbfedf4f6b228a4eee613ec`. The machine table is
[`config/architecture/bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv);
the checker always emits:

    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

The table uses `proposed-supported`, never `supported` or `accepted`. Its
`project::<project>@0.0.1-SNAPSHOT` cells describe the current monorepo only. D-06 remains blocked,
so these are not durable coordinates.

## Recomputed source baselines

The checker expands the committed three-owner manifest at the pinned base; it does not use a
hand-written consumer-project list. The source observations reproduce both independent inventories:

| Consumer set | Explicit clauses | Exact imported symbols | Provider source types | Consumer files |
|---|---:|---:|---:|---:|
| Kalxas definite | 596 | 142 | 122 | 192 |
| conditional `from-genesis-indexer` | 10 | 10 | 10 | 1 |
| Kalxas combined | 606 | 151 | 131 | 193 |
| Bitgongjakso definite + conditional | 310 | 110 nested-aware symbols | 107 | 82 with explicit clauses |
| Bitgongjakso same-package supplement | 26 | 23 | 23 | 15 |
| Bitgongjakso combined source-type closure | — | — | 126 | 177 total production sources |

There are zero cross-owner wildcard imports. The nested-aware symbol count is intentionally larger
than the provider-source count: imports such as `Outer.Nested` remain separate Java symbols while
mapping to the same source/class artifact.

The source lexer also found 25 fully-qualified references outside import clauses: 10 Kalxas and 15
Bitgongjakso. Those are evidence only; compiled bytecode is authoritative for executable
same-package and fully-qualified dependencies.

## Compiled dependency and signature evidence

After `gradle classes`, `jdeps -verbose:class -filter:none` runs over each current downstream
project and filters origin classes back through the manifest-selected source paths. The resulting
table has 1,625 exact `(consumer owner, current project, consumer source, provider symbol)` rows:

| Evidence attached to row | Rows |
|---|---:|
| explicit import + compiled bytecode | 915 |
| compiled bytecode only | 658 |
| same-package lexical finding + compiled bytecode | 26 |
| fully-qualified lexical finding + compiled bytecode | 25 |
| explicit import only | 1 |

Those rows cover 433 distinct provider symbols and 538 owner/symbol pairs. Test, property-test, and
integration-test source are excluded from the production type rows.

The proposed-supported provider set is separately checked with
`jdeps --api-only -verbose:class -filter:none`. After the policy corrections below, it checks 61
exact proposed class files—43 top-level and 18 nested—and 70 zw3rk signature edges. It also
enumerates all top-level and `$*.class` files under every proposed provider source: 62 generated
classes and 70 zw3rk edges at this base. Every generated nested class must have an exact type or
closure classification even when `jdeps` emits no edge for it.

The first pass exposed adapter or internal types from `ProtocolViolationLog`, peer-selection types,
`RelayServer`, `TxSubmission2`, `Responders`, and several protocol servers. Exact nested scanning
then exposed the public `Blake2b.Backend` and `Ed25519.Backend` signature dependencies; both now
have explicit proposed closure rows. The remaining generated nested class is private
`KeepAliveClient.Probe` and has an exact internal-closure row. The checker fails if a
`proposed-supported` public/protected signature reaches an adapter-needed, prohibited,
hard-denied, or unclassified zw3rk symbol. Same-source nested siblings receive no implicit
exemption.

`jdeps --api-only` covers public/protected superclasses and interfaces, fields, method parameters and
returns, checked exceptions, annotations, record components, arrays, and generic Signature
attributes. Synthetic negative fixtures exercise those forms.

## Proposed classifications

| Classification | Rows | Meaning |
|---|---:|---|
| `proposed-supported` | 457 | Candidate lockstep `0.x` core type under D-02A; still awaiting D-02B |
| `adapter-needed` | 1,034 | Current use must move behind a narrower facade/SPI |
| `prohibited` | 134 | Application/internal type cannot become zw3rk API |

The main remediation families are:

- 838 ledger rows: `PKG-14` must close transaction/ledger signatures rather than publish the whole
  current implementation surface.
- 68 raw N2C lifecycle rows: `PKG-13A` must provide the supported N2C session facade. This includes
  all 20 wallet/fuzzer mux-plus-handshake rows and all six Kalxas `N2cClient` mux-plus-handshake
  rows. N2N uses of the same mux types remain separately eligible; they do not legitimize raw N2C.
- 58 storage/settled-block rows and five unresolved from-genesis seams: `PKG-10B` or `LEAN-01`
  must provide the owner-specific seam.
- 11 consensus-observation rows and 32 provider-signature rows: `PKG-07B`/`LEAN-01` must introduce
  the narrow observation/follow contracts.
- 22 non-demo Leios wire/client rows: 12 require a `PKG-07B` observation seam and ten require a
  `PKG-14` owner-side wire projection. The best-effort Leios protocol is not a frozen D-02A API.
- 134 prohibited rows: 95 `node-app`, 24 Leios demo/producer protocol, six Mempool, six ChainDb,
  and three ForgeLoop occurrences. Active follower/adoption internals are also denied through the
  blanket `node-app` rule.

The 15 compiled rows for conditional `from-genesis-indexer` remain adapter-needed or prohibited and
blocked on D-04B/`PKG-10B`. Nothing in the census turns `node-app` into an artifact.

The table also contains ten provider-artifact metadata rows, one for every zw3rk project reached by
the compiled census. `cbor`, `crypto`, `crypto-ffi-sodium`, `network-mux`, and
`network-protocols` are candidate lockstep artifacts; consensus, ledger, and storage artifacts stay
adapter-gated; and the `node-app` artifact row is explicitly prohibited and coordinate-free. All
otherwise-candidate artifact metadata remains `BLOCKED-D06`.

## Closure evidence and deliberate limitations

The checker pins SHA-256 hashes for:

- `kalxas-extraction.paths`:
  `5f756f368556639d1af0cc063db870bb28cff2c03de512dc0f30952fb92ee6ad`;
- `bitgongjakso-extraction.paths`:
  `956c886ac7f2e41dc993b3e9cc6e3f1a7a2c4076fefc944bbd603fe99749f17d`;
- `zw3rk-bean-retained.paths`:
  `d941e915da816e079138daa97eb9a207e057a1090c085899e99d30946e6f5a9a`; and
- `module-layers.tsv`:
  `9d6ced3d668e70c30717e63c2e0692f14a27a498bd358fe6a8c57c8a8621298d`.

It also reruns the complete declared project-edge checker: 29 projects, 82 direct main edges, 13
declared test/integration edges. It hashes `settings.gradle.kts` and every current
`build.gradle.kts`, and names compile, runtime, compile-only, runtime-only, annotation-processor,
test, property-test, and integration-test configuration families.

The census continues to read these inputs from the pinned base after coordination-only rebases.
Current `src/main`, Gradle/buildSrc, module-layer, or unexpected extraction-manifest drift fails.
The only permitted universal-manifest delta is the exact three generated/shared literal rows for
this report and its two checker scripts; unrelated coordination documentation does not invalidate
the pinned source census.

There are 64 project/configuration metadata rows: `compileClasspath`, `runtimeClasspath`,
`annotationProcessor`, and an explicitly test-only `test-family` row for each of the 14 whole
downstream projects plus current mixed `node-app` and `benchmark`. Test-only `testkit`,
`plutus-uplc`, `sentry-protocol`, and `tx-fuzzer -> node-app` edges are named in those rows rather
than entering the production API type census.

The resolved Gradle closure is deliberately marked `OVERAPPROXIMATION` and
`declared-only-resolved-not-measured`. Current mixed `node-app`/`benchmark` classpaths cannot express
the final path-selected Bitgongjakso runtime. PKG-07 therefore makes no resolved final-artifact
claim; `PKG-07C`, `PKG-16C`, `PKG-16D`, and the later split builds must replace this row with
named, machine-resolved configurations. `PKG-16C` owns Kalxas coordinate conversion and `PKG-16D`
owns Bitgongjakso coordinate conversion; the global closure row therefore names both.

Likewise:

- native rows explicitly retain the libsodium/blst/ed25519-batch/libsecp256k1 and storage FFM
  requirements but stay `BLOCKED-D06`; the crypto row is backed by the base source scan and
  `flake.nix` native bundle, and a source scan fails if a retained, non-prohibited native project
  lacks a row;
- no production `META-INF/services` or `ServiceLoader` site exists at the base, and a new one makes
  the current zero-service row fail; arbitrary dynamically constructed reflection targets are not
  statically provable;
- current `application`, `installDist`, and `JavaExec` roots are recorded from the LEAN-05
  executable inventory, but both destination distribution rows remain `OVERAPPROXIMATION`;
  coordinate conversion is owner-specific (`PKG-16C` for Kalxas, `PKG-16D` for Bitgongjakso), and
  the checker rejects swapping those packages; and
- OS/architecture runtime and immutable-publication evidence remains PKG-16/D-06 work.

These limitations are fail-closed for remediation mode. They are not silently promoted into
publication evidence.

## Verification

The focused commands are:

    nix develop --accept-flake-config -c gradle classes --offline \
      --console=plain --max-workers=1
    bash scripts/test/bean-supported-api-test.sh
    nix develop --accept-flake-config -c bash scripts/check-bean-supported-api.sh
    nix develop --accept-flake-config -c bash scripts/check-bean-supported-api.sh
    nix develop --accept-flake-config -c bash scripts/check-bean-supported-api.sh \
      --require-remediated

Both real checker runs were byte-identical and reported:

    types=1625 distinct_symbols=433 owner_symbols=538 test_sources=EXCLUDED_NOT_SCANNED
    proposed_api_symbols=61 nested_api_symbols=18
    bytecode_api_types=61 bytecode_api_edges=70
    source_api_classes=62 source_api_edges=70
    adapter-needed=1034
    prohibited=134
    proposed-supported=457
    remediation_rows=1247
    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

`--require-remediated` fails by design while emitting
`NOT_D02B_NOT_PUBLICATION_AUTHORITY`. The fixture suite covers deterministic output; new, stale, and
duplicate rows; malformed and unsorted TSV; wrong base and manifest hash; test-only separation;
wildcard and static imports; fully-qualified and same-package dependencies; nested types; hard
denies (including an otherwise innocuous `node-app` type); raw-N2C versus N2N mux policy; unfrozen
Leios policy; nested exact-class mapping and signature leaks; signature forms; missing remediation;
source/build/manifest drift; the exact allowed coordination-manifest delta; and
closure/native/service/distribution drift.

The coordinator must add the three pending literal generated/shared manifest classifications and
refresh generated `lode` indexes after integration. Those coordinator-owned paths are intentionally
outside this package.

## Next safe move

Use this table as the input to bounded `PKG-07B` remediation children and `PKG-07C` dependency
cleanup. Rerun the census after every accepted seam. D-02B remains blocked until remediation is
complete, resolved artifact/runtime closure exists, D-06 is decided, and the owner explicitly
accepts the final allowlist and dependency budget.
