plugins {
    id("cardano-bean.java-conventions")
}

// bean-sentry local spool: an append-only, bounded, crash-recoverable segment store for the edge
// agent's upload queue. Pure JDK (java.nio) — operates on opaque byte records, no bean deps.
// See lode/plan/bean-sentry-design.md §6.2.
