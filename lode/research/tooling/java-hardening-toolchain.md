---
type: Research
title: "Java code-hardening toolchain — the ASan/UBSan analogues, and what to deploy"
---

# Java code-hardening toolchain — the ASan/UBSan analogues, and what to deploy

> **Purpose.** Decide which static-analysis / dynamic-analysis / quality tools to
> deploy on cardano-bean — i.e. the **Java answer to C/C++'s ASan/UBSan/TSan/
> libFuzzer** — with a hard filter for **what actually works on JDK 25 today**.
> A recommendation for the team to ratify (an ADR should follow).
>
> **Companion to** the hardening plan [../../plan/hardening-implementation-plan.md](../../plan/hardening-implementation-plan.md),
> [../plutus/uplc-evaluator-resilience.md](../plutus/uplc-evaluator-resilience.md),
> [../ouroboros-network/network-resilience-and-hardening.md](../ouroboros-network/network-resilience-and-hardening.md),
> and ADR-0008/0009 ([../../decisions/0008-confine-native-access.md](../../decisions/0008-confine-native-access.md)).
>
> **Provenance.** 3-agent research pass (rule 11), **versions/compat verified June
> 2026** (links at end). cardano-bean facts: Java 25 (Temurin 25.0.3), Gradle 9.4
> Kotlin DSL, nix dev shell; FFM/MemorySegment off-heap + mmap; virtual threads;
> concurrent mempool + KES evolution; crypto-only runtime deps; already runs
> google-java-format + Checkstyle via Spotless.

---

## 1. The C-sanitizer → JVM map (the framing)

Java is **safe-by-construction** where C needs a sanitizer (GC heap, checked
casts, defined init), so several sanitizers have **no analogue needed**. The
hardening value concentrates where bean *leaves* that safety: **native code
(libsodium), off-heap memory (FFM/mmap), integer wrap, and the JMM**.

| C/C++ sanitizer | Catches | Java reality | Tool(s) for bean |
|---|---|---|---|
| **ASan** (spatial+temporal mem) | OOB / use-after-free | On-heap: GC-safe. Off-heap: **FFM is the ASan** — `MemorySegment` bounds-checks every access; a confined `Arena` invalidates all its segments on `close()` (use-after-close → `IllegalStateException`, not corruption); cross-thread access → `WrongThreadException`. **Native libsodium is NOT covered.** | FFM hygiene (try-with-resources arenas) + **libsodium built with `-fsanitize=address,undefined`, driven out-of-process** by a C replay harness |
| **LeakSanitizer** | unfreed native mem | FFM prevents UAF but **not arena leaks** | **Native Memory Tracking** (`-XX:NativeMemoryTracking=summary` + `jcmd … baseline/diff`); JDK 22+ has an Arena/FFM category |
| **UBSan** | signed overflow, misalignment | Mostly *defined* in Java. The latent trap: **integer overflow silently wraps** (a CBOR/budget length that wraps to a small positive → under-allocation). Misalignment → FFM `VarHandle` checks. | **`Math.addExact`/`multiplyExact`/`toIntExact`** on every length/size/slot/coin/budget computation; Error Prone; `-Xlint:all -Werror` |
| **TSan** (data races) | races | No direct equivalent (JMM defines "race" at the model level) | **jcstress** (stress the JMM — KES) + **Lincheck** (model-check linearizability — mempool) + **JFR** virtual-thread/pinning events |
| **MSan** (uninit reads) | reads of uninit mem | **N/A** — Java defines initialization | — |
| **libFuzzer / AFL** (coverage-guided) | crash/hang on hostile input | direct port exists | **Jazzer** (embeds libFuzzer) in a `src/fuzzTest` set, feeding bytes into our jqwik generators |

**Bottom line:** the off-heap UTxO store + the one native dep (`crypto-ffi-sodium`)
are the only true "ASan territory," and they map cleanly onto **FFM discipline +
NMT + an out-of-process ASan'd libsodium harness**. Everything else is fuzzing
(Jazzer), concurrency (jcstress/Lincheck), and overflow discipline (`Math.*Exact`).
(Aside: FFM has been **final since JDK 22**, stable/non-preview in 25 — the
convention-plugin comment saying "finalized in JDK 25" is slightly off.)

---

## 2. The JDK-25 reality (the practical filter — verified June 2026)

JDK 25 = class-file **major version 69**, plus two new integrity gates. **This
filter matters more than the feature comparison** — several well-known tools do
not yet run on 25.

**Three platform facts every tool must clear:**
- **ASM ≥ 9.8/9.9** to read v69 bytecode — else `IllegalArgumentException:
  Unsupported class file major version 69` (hit SpotBugs/JaCoCo/PIT/ArchUnit until
  recent bumps).
- **JEP 451** — dynamically-attached agents warn now, **deny in a future release**
  → agent-based tools want `-XX:+EnableDynamicAgentLoading` or static `-javaagent`.
- **JEP 472** — illegal native access warns now, **deny later** → set
  `--enable-native-access` explicitly (this is exactly ADR-0008's posture).

| Status | Tools (min version) |
|---|---|
| ✅ **Ready now** | ArchUnit ≥1.4.1 · Error Prone ≥2.44 (+ `--add-exports`) · NullAway 0.13.6 · Checker Framework 4.2 · SpotBugs ≥4.10.2 + FindSecBugs 1.14 · PMD ≥7.16 · Semgrep (JDK-agnostic) · JaCoCo ≥0.8.14 (use 0.8.16) · CycloneDX 3.2.4 · OSV-Scanner · **Gradle dependency-verification** (native) · **jcstress** · async-profiler 4.3 · **JFR/NMT/FFM + the JVM flags** (built-in) |
| ⚠️ **Verify-first** (smoke-test on v69 before investing) | **Jazzer** v0.30 (instrumentation agent; maintenance wound down) · **Lincheck** 3.6 (`org.jetbrains.lincheck`) · **PIT** (pin core ≥1.22.1 for ASM 9.9; confirm Gradle 9) · **JBMC** (verify it ingests v69, else `--release 21` the target) · jQAssistant · Meta Infer |
| ❌ **Not ready / skip** | **OpenJML** (JDK-21-bound) · **KeY** (parser reaches only Java 24) · SonarQube server + Snyk (infra/commercial, fight the nix+Makefile model) · OWASP Dependency-Check (use OSV instead; if needed, ≥12.2.2 for Gradle 9) |

---

## 3. Recommended layered toolchain (tiered & gated)

Mapped to bean's hardening targets. Gate philosophy matches our rules-as-gates
culture: **hard-fail** the cheap/high-signal ones, **advisory→promote** the noisy
ones, **periodic** the expensive ones.

### Tier 0 — adopt now (≈free, all JDK-25-clean, highest leverage)
| Tool | Why for bean | Gate |
|---|---|---|
| **ArchUnit** (`testImplementation`, JUnit5) | **Mechanically enforce ADR-0008/0009**: "FFM/`java.lang.foreign` only in `crypto-ffi-sodium`," "consensus→ledger-conway not reverse," "deps flow downward," cycle-free. *This is the dependency-direction gate the module-boundaries plan specified.* | **hard** (it's a test) |
| **JVM hardening flag set** on `node-app` run | DoS/runaway defense + ADR-0008 runtime enforcement: `-XX:+UseZGC` (generational, the only ZGC in 25) · `-Xmx<n>g -XX:+ExitOnOutOfMemoryError` (mem-runaway) · `-Xss<n>m` (recursive decoder stack-bomb) · `-XX:NativeMemoryTracking=summary` · **`--enable-native-access=<crypto-ffi-sodium>[,<storage>]` + `--illegal-native-access=deny`** (fail loud if any other module does a native downcall) | **hard** |
| **Gradle dependency verification** (`gradle/verification-metadata.xml`, pgp+sha256) | Strongest supply-chain control; native, no service; tiny dep surface (BouncyCastle, libsodium binding, JUnit5, jqwik) → small review-able metadata | **hard** |
| **JaCoCo 0.8.16** ratcheting floor | cheap always-on coverage signal (pairs with TDD) — modest floor that only rises; higher bar on cbor/budget/KES packages | **hard floor** |
| **`Math.*Exact` + FFM-arena hygiene** (policy + Semgrep rule) | the "UBSan" + arena-leak prevention: all length/size/coin/budget math overflow-throws; every native arena in try-with-resources; UTxO store on one lifecycle arena | reviewed |

### Tier 1 — adopt soon (low cost, high security value)
| Tool | Why for bean | Gate |
|---|---|---|
| **Error Prone ≥2.49 + NullAway 0.13.6** (compiler plugin) | semantic bug-finding at compile time; NullAway enforces the "avoid `null`/use `Optional`" rule; `@GuardedBy`/`@Immutable` help KES/mempool. Needs the `--add-exports/--add-opens jdk.compiler` block in the convention plugin. | default ERRORs **hard**; NullAway ramped per-module |
| **SpotBugs ≥4.10.2 + FindSecBugs 1.14** | bytecode security scan: crypto-misuse, deserialization, **`EI_EXPOSE_REP`** (matches our defensive-`byte[]`-copy rule) | advisory → promote security categories |
| **Semgrep CE (custom rules)** | JDK-agnostic; author rules for **rule-10 crypto policy** (no `Random` in crypto), record-defensive-copy, no-mutable-static | advisory → break on our high-severity rules |
| **Jazzer** in `src/fuzzTest`, feeding jqwik generators | the libFuzzer for our **byte[]→structure** attack surface — implements the fuzz tasks (UPLC B7, network C6). First targets: **UPLC/CEK evaluator** (timeout + `-rss_limit_mb` ⇒ proves the budget bounds CPU/mem), then **CBOR decoder**, then **mux/N2C codecs**. Crash reproducers → rule-9 regressions. | campaign nightly; corpus-replay **hard** in CI |
| **OSV-Scanner + CycloneDX 3.2.4 SBOM** | CVE watch (best signal/noise, no NVD key) + a shippable SBOM (we're a node others run) | advisory → promote |

### Tier 2 — periodic / milestone-gated (expensive or targeted)
| Tool | Why for bean | Cadence |
|---|---|---|
| **jcstress** (OpenJDK, agent-free) | JMM race-finder for **KES key evolution** (mutable evolving secret + zeroize-on-evolution = highest-value target) and a 2nd harness on the mempool | nightly / tech-debt ritual |
| **Lincheck 3.6** | linearizability of the **Mempool** as a concurrent structure (exact failing interleavings) | as above (smoke-test on 25 first) |
| **PIT mutation** (changed-classes via gitscm) | verify *test quality* on cbor/ledger-conway/UPLC arithmetic — the depth check JaCoCo can't give | the 50-commit tech-debt ritual |
| **Checker Framework — Index/Nullness on `cbor`** | *sound* array-bounds proof on adversarial offset arithmetic (truncated frames, SDU lengths) | advisory, one module |
| **libsodium-vrf under ASan/UBSan** (nix derivation + C replay harness) | the only true C-sanitizer coverage of our one native dep; scoped to `crypto-ffi-sodium` (ADR-0008) | `make vrf-sanitize` in CI |
| **JBMC** on UPLC budget/cost arithmetic (M5) | bounded model-check overflow/under-charge in the cost accounting | manual, M5 |
| **async-profiler 4.3 + JFR** | runaway detection (CPU/alloc) on the evaluator + decoders; JFR is the standing watchdog (VT-pinning events) | `make profile` / on the live node |

### Skip / defer (don't waste junior time)
**OpenJML, KeY** (not JDK-25-ready) · **SonarQube server, Snyk** (infra/commercial, conflict with nix+Makefile) · **OWASP Dependency-Check** (OSV covers it with less noise) · **jQAssistant** (ArchUnit covers our need far cheaper) · **Meta Infer** (RacerD on VT-concurrency is tempting but JDK-25 unconfirmed + non-Gradle capture). **PMD**: only **CPD** (duplicate detection) — its style rules duplicate Checkstyle. **Keep google-java-format + Checkstyle via Spotless unchanged.**

---

## 4. The synergy — these tools enforce the architecture we're already building

The standout finding: bean's highest-value tooling lands exactly on the module
boundaries and hardening targets already in flight.

- **ArchUnit ⇄ ADR-0008/0009** — the "FFM only in `crypto-ffi-sodium`" + downward-deps rules *are* the refactor's invariants, now a build-breaking test.
- **`--enable-native-access=… --illegal-native-access=deny` ⇄ ADR-0008** — turns the native-confinement boundary into an enforced runtime gate, forward-compatible with JEP 472's deny-by-default.
- **Jazzer ⇄ UPLC + network hardening** — the fuzzer the [UPLC](../plutus/uplc-evaluator-resilience.md) and [network](../ouroboros-network/network-resilience-and-hardening.md) docs call for; targets sit in `plutus-uplc` / `network-mux` / `network-protocols`.
- **jcstress (KES) + Lincheck (mempool) ⇄ consensus / ledger-conway** concurrency.
- **NMT + ASan'd-libsodium ⇄ off-heap UTxO store (ADR-0006/0010) + native VRF (`crypto-ffi-sodium`)**.
- **`Math.*Exact` + heap/stack caps + ExitOnOOM ⇄ UPLC runaway defense** — the runtime backstop *behind* the budget enforcement (the evaluator's cost model is the first line; the JVM caps are the second).
- **PIT + JaCoCo ⇄ the TDD culture** — verify the conformance vectors actually *pin* behaviour.

---

## 5. Integration (Gradle / nix / make / CI)

- **buildSrc convention plugin:** add the Error Prone `--add-exports/--add-opens
  jdk.compiler/*` block once; pin tool versions (ArchUnit, Error Prone, NullAway,
  SpotBugs/FindSecBugs, JaCoCo) explicitly — don't trust Gradle-bundled defaults.
- **Source sets:** new `src/fuzzTest` (Jazzer) alongside the existing
  `test`/`propertyTest`/`integrationTest`; jcstress in its own module/JVM.
- **nix dev shell:** add `semgrep`, `osv-scanner`; a separate derivation builds
  `libsodium-vrf` with `-fsanitize=address,undefined` for the VRF harness. Most
  others are Maven artifacts (no nix change).
- **Makefile / `verify-rules`:** grow `make analyze` (Error Prone via compile +
  SpotBugs + Semgrep; ArchUnit runs in `test`), `make fuzz`, `make jcstress`,
  `make coverage`, `make supply-chain`, `make vrf-sanitize`, `make profile`. Fold
  the hard gates into `verify-rules`/CI; run campaigns nightly; PIT/jcstress in the
  tech-debt ritual.
- **CI cadence:** per-PR = hard gates (ArchUnit, Error Prone, dep-verification,
  JaCoCo floor, fuzz-corpus replay); nightly = Jazzer campaigns + OSV; periodic =
  PIT + jcstress/Lincheck + VRF-ASan.

---

## 6. Adoption sequence

1. **Tier 0 first** — ArchUnit (locks in the just-landed ADR-0008/0009 refactor),
   the JVM flag set, dependency-verification, JaCoCo floor. Cheap, immediate,
   JDK-25-clean, and they cement work already done.
2. **Error Prone + NullAway** (per-module ramp) and **SpotBugs+FindSecBugs**.
3. **Jazzer `src/fuzzTest`** — UPLC evaluator first (the scariest surface), then
   CBOR, then mux. Wire crash reproducers as regressions.
4. **Semgrep custom rules + OSV/SBOM.**
5. **jcstress (KES) + Lincheck (mempool); libsodium-ASan harness; PIT in the
   ritual.** Checker-Index on `cbor` and JBMC on M5 budget arithmetic as targeted
   trials.

## 7. OPEN

- **OPEN:** ratify this toolchain in an **ADR** (the actual decision + the pinned
  versions + the gate matrix), then wire Tier 0 into the convention plugin +
  Makefile.
- **OPEN:** smoke-test the ⚠️ verify-first tools (Jazzer, Lincheck, PIT) against
  JDK-25 v69 bytecode in the nix shell before building corpora/harnesses on them.
