---
type: ADR
title: "ADR-0005: Java 25 LTS + Gradle 9, provisioned by nix"
---

# ADR-0005: Java 25 LTS + Gradle 9, provisioned by nix

- **Status:** Accepted
- **Date:** 2026-06-07

## Context

We want the latest Java for a high-performance, low-footprint node. Java 25 LTS
(Sept 2025) finalizes the features we lean on: virtual threads (concurrent
mini-protocols), the FFM API (native crypto + off-heap mmap), and sealed types +
pattern matching + records (ledger/CBOR ADTs). Project Valhalla value classes are
still preview and are deliberately **not** relied upon.

## Decision

- **JDK 25 LTS** (Temurin), provided by nix as `temurin-bin-25` (25.0.3).
- **Gradle 9.4** (`gradle_9`), which runs natively on JDK 25; the Makefile drives
  it via `nix develop -c gradle …`. Toolchain discovery via the `JDK25` env var
  (`org.gradle.java.installations.fromEnv=JDK25`); auto-download disabled.
- **G1** as the default GC (small live set; UTxO is off-heap, not in heap).
- **No GraalVM native-image** — a long-running validator wants JIT peak
  throughput over fast startup.

## Consequences

- Single JDK for build + compile + test (Gradle 9 supports running on JDK 25).
- Reproducible env; no host JDK needed.

## Alternatives considered

- Java 21 LTS — rejected: 25 is the latest LTS and the brief asks for the latest.
- Java 26 (non-LTS, Mar 2026) — rejected: LTS matters for a long-running node.
- Maven — rejected: Gradle's multi-module + toolchain + codegen ergonomics fit better.
