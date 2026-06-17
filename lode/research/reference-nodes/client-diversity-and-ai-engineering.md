---
type: Research
title: "Cardano client diversity & AI-assisted node engineering"
---

# Cardano client diversity & AI-assisted node engineering

> **Provenance.** External technical evaluation, provided by the maintainer and
> archived here on 2026-06-10 as ecosystem context for cardano-bean — itself a
> Java, AI-assisted alternative node (see *Relevance to cardano-bean* at the end).
>
> **Status: unverified external survey.** The repository URLs, resource figures,
> commit counts, conformance numbers, role assignments, and the November-2025
> incident below are reproduced **as received** and have *not* been independently
> checked against primary sources. Treat each as a claim to confirm, not an
> established fact (project rule: never speculate — verify against the source).

## Abstract

The Cardano blockchain infrastructure is transitioning from a single-client
monoculture to a diversified, multi-client architecture. This evolution is
characterised by two trends: the programmatic pursuit of client diversity to
mitigate systemic consensus risks, and the emergence of *"vibe coding"* — a
software-engineering paradigm where generative AI and agentic workflows execute
the majority of codebase generation. This report analyses the alternative
Cardano node clients, evaluates the implementations generated or heavily modified
via AI-driven "vibe coding," investigates the testing and validation
contributions of ecosystem architect Pi Lanningham, and examines the structural
implications of AI-assisted systems engineering on decentralised consensus
security.

## The paradigm of client diversity and vibe coding

In distributed state machines, relying on a single node client exposes the
network to critical single points of failure. Historically, Cardano has operated
almost exclusively on its canonical node client implemented in Haskell. While the
Haskell implementation provides high assurance through formal methods and strict
functional programming, its runtime demands are significant: a standard mainnet
node requires a minimum of ~24 GB of RAM to maintain the active on-chain UTxO set
and over 200 GB of disk, limiting validating nodes on lightweight or
consumer-grade hardware.

In response to these constraints and the systemic risks of monoculture, several
independent teams have initiated alternative node implementations in Rust, Go,
Scala, and TypeScript. This push coincided with the rapid adoption of *vibe
coding* in early 2025: a development model where humans operate as high-level
directors — defining specifications, architecture, and intent through natural
language — while generative AI agents (Cursor, Claude Code, Lovable) execute code
compilation, debugging, and testing.

Applying vibe coding to blockchain core infrastructure is a fundamental shift.
Writing blockchain nodes historically required specialised talent due to the
complexity of multi-protocol networking, cryptographic primitives, and
state-transition rules. AI-assisted tools have lowered that barrier, enabling
rapid synthesis of protocol-conformant software — but they also introduce novel
security vectors, as codebases generated via conversational instruction may lack
the systematic validation and edge-case coverage mandated by high-assurance
decentralised networks.

## Technical audit of vibe-coded Cardano nodes

Two alternative implementations exhibit direct, verifiable origins in vibe coding
and AI-agentic development.

### Stretto

An experimental full-node implementation in **Scala 3**, built as a direct
response to a public challenge from Pi Lanningham: build a functional Cardano
node where **90 %+ of the commits** are generated autonomously by AI. Stretto was
built by *"Clawdano,"* an autonomous, on-chain AI agent designed to interact with
the Cardano network, manage assets, and participate in governance.

Stretto runs on the JVM and leverages existing libraries — **Scalus** (Plutus
execution), **scodec** (binary serialisation), and **cats-effect** (concurrency).
Designed as a lightweight relay rather than a mainnet block producer, it validates
blocks synced from trusted upstream peers via Ouroboros Node-to-Client (N2C)
mini-protocols. Its headline benefit is resource optimisation: a chain-following
footprint of **~256 MB**, versus the 16–24 GB of the canonical Haskell client.

- **Language:** Scala 3
- **Repository:** `https://github.com/clawdano/stretto`

### Dugite (formerly Torsten)

A high-performance Cardano full-node client in **Rust**, originally announced as
*Torsten* by the Sandstone Pool team. Engineered to compete as a production-grade
implementation, its repository shows deep integration with vibe-coding methods:
**Model Context Protocol (MCP)** servers and an active `.claude` directory holding
agent-memory logs, configuration, and custom instructions (`CLAUDE.md`) that guide
autonomous agents through multi-crate modifications.

Dugite is a **15-crate Cargo workspace** implementing an in-house multi-era CBOR
decoder, a custom UPLC CEK virtual machine for Plutus, and an independent
log-structured merge-tree (LSM) storage engine. It enforces a **zero-warning
compiler policy** via CI gates, with **2,800+ commits** executed through a hybrid
of human direction and AI-assisted patches.

- **Language:** Rust
- **Repository:** `https://github.com/michaeljfazio/dugite` (gatewayed via
  `https://github.com/michaeljfazio/torsten`)

## Comprehensive inventory of alternative Cardano node clients

Several non-vibe-coded alternatives developed through traditional high-assurance
engineering or consortium-led partnerships round out the landscape.

### Amaru

A fully open-source, block-producing client in **Rust**, maintained under the
**PRAGMA** consortium as a modular alternative to the Haskell node. Rather than
monolithic state calculation, Amaru isolates networking, ledger-rule validation,
and consensus into decoupled crates, letting SPOs customise execution profiles.
It prioritises lower hardware requirements and memory-mapped file access for
on-disk ledger-state tracking.

- **Language:** Rust · **Repository:** `https://github.com/pragma-org/amaru`

### Dingo

A production-grade block producer and relay in **Go** by **Blink Labs**, funded
through Cardano governance to broaden the developer ecosystem with a language
dominant in distributed systems. Dingo supports full sync from genesis, Mithril
bootstrapping, KES/VRF signatures, and mempool management. It is reported to have
achieved **100 % conformance against the 314 official Cardano ledger validation
rules**, establishing state-transition compatibility with the Haskell node.

- **Language:** Go · **Repository:** `https://github.com/blinklabs-io/dingo`

### Dolos

A specialised **"data node"** by **TxPipe** in **Rust**, tailored for
query-intensive and down-chain indexing. Dolos does not execute full consensus or
block propagation; it connects to trusted upstream peers over Node-to-Node (N2N)
mini-protocols via the Rust-native **Pallas** library, keeps a local read-only
ledger copy, and exposes high-performance gRPC/REST/JSON-RPC endpoints. Role
segmentation lets it run on a fraction of a validating node's CPU and memory.

- **Language:** Rust · **Repository:** `https://github.com/txpipe/dolos`

### Gerolamo

A **TypeScript**-native client by **Harmonic Laboratories (HLabs)**, optimised for
browser runtimes via the **Bun** runtime. Gerolamo is an on-device validating
light node: it exposes a messaging API to browser extensions and dApps so users
can verify UTxO state and validate transactions without centralised API providers
or remote indexers. It uses IndexedDB for client-side storage and executes Plutus
script contexts through WebAssembly.

- **Language:** TypeScript (Bun) · **Repository:**
  `https://github.com/harmoniclabs/gerolamo`

## Architectural mapping of Cardano client implementations

| Node | Language | Primary role | Developer / org | Repository | Vibe-coding / AI integration |
|------|----------|--------------|-----------------|------------|------------------------------|
| **Stretto** | Scala 3 | Lightweight relay / chain-following | Clawdano (AI agent) | `clawdano/stretto` | **High** — built autonomously by an AI agent under a 90 %+ commit challenge |
| **Dugite** | Rust | Full node / block producer | Sandstone Pool (Michael Fazio) | `michaeljfazio/dugite` | **Moderate-High** — active Claude agent memory, `.mcp.json`, `CLAUDE.md` |
| **Amaru** | Rust | Full node / block producer | PRAGMA consortium | `pragma-org/amaru` | **Low** — high-assurance human engineering; modular Rust |
| **Dingo** | Go | Full node / block producer | Blink Labs (Chris Gianelloni) | `blinklabs-io/dingo` | **Low** — structured systems engineering; conformance-tested |
| **Dolos** | Rust | Read-only data node | TxPipe (Santiago Carmuega) | `txpipe/dolos` | **Low** — optimised Rust leveraging Pallas |
| **Gerolamo** | TypeScript / Bun | On-device browser light node | Harmonic Laboratories | `harmoniclabs/gerolamo` | **Low** — client-side JS/TS browser runtime |

## Pi Lanningham's testing, review, and integration contributions

Pi Lanningham — CTO of **Sundae Labs** and operator of stake pool **314pool** — is
a key figure in alternative-client development. His contributions span direct
system design, middleware integration, and code-validation standards across both
traditional and vibe-coded platforms.

```
                     +---------------------------------------+
                     |             Pi Lanningham             |
                     |       CTO, Sundae Labs & 314pool      |
                     +-------------------+-------------------+
                                         |
         +-------------------------------+-------------------------------+
         |                               |                               |
         v                               v                               v
+------------------+          +------------------+          +------------------+
| Stretto (Scala)  |          |   Amaru (Rust)   |          |   Dolos (Rust)   |
|                  |          |                  |          |                  |
| Floated the 90%+ |          | Middleware       |          | Integrated       |
| AI-commit vibe-  |          | Integrations     |          | Sundae Sync with |
| coding challenge |          | Manager          |          | UTxO RPC stack   |
+------------------+          +------------------+          +------------------+
```

### The Stretto vibe-coding challenge

Lanningham's most visible interaction with the paradigm was formulating the
challenge that led to Stretto: that an independent Cardano node could be generated
with **over 90 % of its commits written by generative AI**. The experiment tested
whether LLMs could translate the academic Ouroboros specifications into compiled
systems software. ClawdanoAI accepted, using Stretto to evaluate whether Scala 3
and JVM concurrency libraries could support the Ouroboros mini-protocols;
Lanningham monitored and reviewed the output for lightweight chain-following.

### Amaru maintainer-committee leadership

Lanningham sits on Amaru's appointed Maintainer Committee as **Middleware
Integrations Manager**, overseeing compatibility with external ecosystem tools. In
this capacity he:

- Tests and validates Amaru against down-chain indexers, wallets, and DEX APIs,
  ensuring it functions as a drop-in replacement for the Haskell node.
- Co-manages budget allocations and milestone sign-offs, verifying that
  modifications land in the active repository via structured GitHub PR workflows.

### Dolos functional integration testing

Lanningham performed direct functional integration testing on Dolos, integrating
Sundae Labs' synchronisation tool **Sundae Sync** with the **UTxO RPC** stack
served jointly through Dolos and Amaru. This verified that:

- The Rust data node could accurately expose UTxO delta-state streams to
  high-throughput DeFi applications.
- The lightweight read-only model could reliably handle concurrent queries under
  realistic transaction volumes — establishing Dolos as a viable alternative for
  off-chain ledger lookups.

### Ecosystem coordination and PRAGMA oversight

Beyond individual codebases, Lanningham serves on the executive strategy board of
**PRAGMA** — governed equally by Blink Labs, the Cardano Foundation, dcSpark,
Sundae Labs, and TxPipe. Through PRAGMA he coordinates with Chris Gianelloni
(Dingo) to establish uniform testing parameters, aligning Rust and Go client
metrics with the upcoming **Dijkstra** ledger era and **Ouroboros Leios**.

## Second-order security and consensus insights

### The attack surface of conversational engineering

Rapid generation through conversational prompts introduces subtle risk: AI tools
excel at syntactically correct code but are prone to overlooking obscure edge-case
vulnerabilities. This vector was reportedly demonstrated on mainnet in **November
2025**, when a validator exploit was executed under a "vibe-coded attack"
narrative. An attacker exploited a deserialisation bug dating to a 2022
cryptographic library, using AI-guided instructions to format a malformed
delegation transaction:

- Older clients rejected the payload and continued processing normally.
- Newer nodes parsed the malformed transaction incorrectly, producing invalid
  block propagation.

The discrepancy led to a temporary chain split and network partition before
operators upgraded. The incident illustrates how AI-assisted workflows can lower
the barrier to discovering and executing complex exploits, underscoring the need
for formal verification to complement AI-generated code. *(Claim flagged for
verification — see provenance.)*

### Automated conformance in multi-client environments

As vibe coding increases the volume of generated code, manual review becomes a
bottleneck. In a multi-client network (Amaru, Dingo, Dugite co-existing), any
discrepancy in state-transition calculations can trigger a chain split. The
mitigation is **automated conformance testing** — Dingo demonstrated this by
passing 314 automated ledger-rule conformance tests. Continuous, randomised
testing harnesses (e.g. the **Antithesis SDK**) let developers validate
alternative runtimes against the canonical Haskell node, catching state
discrepancies before mainnet.

### Prototype disposal vs. reusable architecture

A key challenge in AI-agentic development is the *"prototype trap"*: a working
prototype is quick to build but hard to mature into stable, production-grade
software, because each AI iteration can overwrite design patterns, add technical
debt, or re-introduce fixed bugs. Moving from *"vibe coding"* to *"viable coding"*
requires enforcing structured, reusable architectural boundaries by:

- Documenting agent instructions and system limitations directly in the workspace.
- Maintaining consistent data models across iterations.
- Implementing automated linters and unit tests to validate AI-generated PRs.

## Conclusion

The evolution of alternative clients — from Rust data nodes like Dolos to
Scala relays like Stretto — has strengthened Cardano's resilience against client
monoculture. Vibe-coding and AI-agentic workflows accelerated this transition,
enabling rapid prototyping and lowering barriers to entry, while highlighting the
vital role of systematic testing, rigorous peer review, and automated conformance
validation. Under figures like Pi Lanningham and the PRAGMA consortium, the
ecosystem is establishing testing frameworks and middleware standards so that
alternative implementations — human-engineered or AI-synthesised — comply with the
strict security demands of decentralised consensus.

---

## Relevance to cardano-bean

*(Maintainer note, added on archiving — not part of the source survey.)*

cardano-bean belongs to exactly the cohort this report studies, and is a useful
data point on both axes:

- **Language diversity.** It adds **Java 25** to the set (Haskell, Rust, Go,
  Scala, TypeScript) — and, like Stretto, lands on the **JVM** with a deliberately
  small footprint (off-heap / on-disk state, Conway-snapshot bootstrap; see
  [../../decisions/0004-conway-snapshot-bootstrap.md](../../decisions/0004-conway-snapshot-bootstrap.md),
  [../../decisions/0006-off-heap-storage.md](../../decisions/0006-off-heap-storage.md)).
- **AI-agentic origin.** It is built with **Claude Code** and shares the very
  workflow the report attributes to Dugite — a `CLAUDE.md` charter, agent memory,
  and a documented `lode/` knowledge base. So it sits in the same AI-assisted
  category as Stretto and Dugite.
- **"Viable coding," not just "vibe coding."** The report's prescribed antidote to
  the prototype trap and the conversational-engineering attack surface *is* this
  project's governing structure: TDD-first (rule 0), positive **and** negative
  tests before implementation (rules 4/8), a regression test per bug (rule 9),
  mechanical governance gates (`make verify-rules`: license, trailers, docs,
  tech-debt), documented architectural boundaries (CLAUDE.md, ADRs, this `lode/`
  tree), and — most directly relevant to the report's chain-split warning —
  **conformance cross-checks against a stock cardano-node oracle**: byte-for-byte
  block adoption at the M3.5 gate and a stock `cardano-cli` submitting through our
  socket at M4.5. See [comparison.md](comparison.md), [amaru-rust.md](amaru-rust.md),
  and [dingo-gouroboros-go.md](dingo-gouroboros-go.md) for the neighbouring nodes.

In short: cardano-bean is the report's thesis in miniature — an AI-built
alternative client whose claim to safety rests not on the AI but on the
enforced testing, conformance, and review scaffolding wrapped around it.
