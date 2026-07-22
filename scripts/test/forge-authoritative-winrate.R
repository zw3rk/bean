#!/usr/bin/env Rscript
# ─────────────────────────────────────────────────────────────────────────────
# forge-authoritative-winrate.R — golden test for task #152: the forge report's
# HEADLINE win rate is sourced from the AUTHORITATIVE on-chain verdicts
# (forge-adoption-authoritative-<net>.csv, written by the Java
# ForgeAdoptionAuthoritativeMain via the #150 oracle), NOT the proven-broken
# follow-back ledger — and the loss split (inherent VRF vs fixable propagation)
# and the superseded follow-back number are surfaced correctly.
#
# Synthetic fixtures are driven through the REAL production script
# (scripts/forge-metrics.R) — the "synthetic ground truth through the production
# path" discipline (CLAUDE.md). Acceptance: preprod-like → 80%, leios-like → 50%.
#
# Run:  nix develop -c make forge-authoritative-test
# ─────────────────────────────────────────────────────────────────────────────

this_file <- sub("^--file=", "", grep("^--file=", commandArgs(FALSE), value = TRUE))
script_dir <- if (length(this_file)) dirname(normalizePath(this_file)) else getwd()
repo_root <- normalizePath(file.path(script_dir, "..", ".."))
forge_metrics_R <- file.path(repo_root, "scripts", "forge-metrics.R")
stopifnot("forge-metrics.R not found" = file.exists(forge_metrics_R))
rscript <- file.path(R.home("bin"), "Rscript")

# ── tiny assertion harness ─────────────────────────────────────────────────────
fails <- 0L
check <- function(desc, ok) {
  cat(sprintf("  [%s] %s\n", if (isTRUE(ok)) "PASS" else "FAIL", desc))
  if (!isTRUE(ok)) fails <<- fails + 1L
}
has <- function(text, needle) grepl(needle, text, fixed = TRUE)
run <- function(script, args) {
  res <- suppressWarnings(system2(rscript, c(script, args), stdout = TRUE, stderr = TRUE))
  status <- attr(res, "status")
  list(text = paste(res, collapse = "\n"), status = if (is.null(status)) 0L else status)
}

tmp <- tempfile("forge-auth-"); dir.create(tmp)
p <- function(name) file.path(tmp, name)
h64 <- function(i) sprintf("%064x", as.integer(i))

# ── a metrics CSV of `n` forges (the frozen 14-col layout) ─────────────────────
write_metrics <- function(net, n, hashes) {
  i <- seq_len(n)
  m <- data.frame(
    ts_iso = sprintf("2026-07-06T09:%02d:00Z", i - 1),
    slot = 2000L + (i - 1) * 20L, block_no = 5000L + (i - 1), pool = "beanAAA0000000aa",
    total_ms = 6, wake_ms = 1, work_ms = 5, sigma_ms = 0.02, vrf_ms = 0.4, kes_ms = 1.0,
    enc_ms = 0.1, append_ms = 0.05, residual_ms = 0.5, hash = hashes, stringsAsFactors = FALSE)
  write.csv(m, p(sprintf("forge-metrics-%s.csv", net)), row.names = FALSE)
  m
}

# ══════════════════════════════════════════════════════════════════════════════
# (a) preprod-like: authoritative 8 ADOPTED / 2 ORPHANED  → win rate 80% (NOT ~0%)
# ══════════════════════════════════════════════════════════════════════════════
cat("(a) preprod-like — authoritative headline 80%, loss split, superseded follow-back:\n")
pp_hash <- vapply(1000L + seq_len(10L), h64, character(1))
write_metrics("preprod", 10L, pp_hash)

# The authoritative CSV: 8 landed, 2 orphaned. THIS is the headline source of truth.
auth <- data.frame(
  block_no = 5000L + 0:9, hash = pp_hash,
  status = c(rep("ADOPTED", 8), "ORPHANED", "ORPHANED"),
  checked_at = "2026-07-06T10:00:00Z", stringsAsFactors = FALSE)
write.csv(auth, p("forge-adoption-authoritative-preprod.csv"), row.names = FALSE)

# forge-outcomes provides the loss_kind for the two orphans: one VRF (inherent), one propagation.
outc <- data.frame(
  block = 5008L:5009L, hash = pp_hash[9:10], outcome = c("slot_battle", "height_battle"),
  slot_gap = c(0, 8), loss_kind = c("vrf", "propagation"), stringsAsFactors = FALSE)
write.csv(outc, p("forge-outcomes-preprod.csv"), row.names = FALSE)

# The proven-broken follow-back ledger: reports ~0% (0 of 10 eligible adopted) — kept only to DISPLAY.
fl <- data.frame(
  ts_iso = auth$checked_at, network = "preprod", slot = 2000L + (0:9) * 20L, pool = "beanAAA0000000aa",
  eligible_led = "true", outcome_reason = "led", forged = "true", block_no = 5000L + 0:9, hash = pp_hash,
  verdict_source = "producer", adoption_status = "orphaned", adopted = "false", skip_reason = "",
  latency_slots = "", reorg_depth = "", slot_gap = "", loss_kind = "", stringsAsFactors = FALSE)
write.csv(fl, p("forge-adoption-ledger-preprod.csv"), row.names = FALSE)

pp <- run(forge_metrics_R, c(p("forge-metrics-preprod.csv"), p("out-preprod.pdf")))
check("preprod renders, exit 0", pp$status == 0L)
check("preprod: authoritative verdicts read (HEADLINE source of truth)",
      has(pp$text, "authoritative on-chain verdicts: 10 from"))
check("preprod: 8 landed / 2 orphaned from authoritative", has(pp$text, "8 landed, 2 orphaned"))
check("preprod: HEADLINE win rate is 80% (landed 8 / decided 10) — NOT ~0%",
      has(pp$text, "win rate (authoritative): 80% (landed 8 / decided 10)"))
check("preprod: follow-back shown but labelled superseded",
      has(pp$text, "follow-back 0% (0/10) (unreliable — superseded)"))

# ══════════════════════════════════════════════════════════════════════════════
# (b) leios-like: authoritative 4 ADOPTED / 4 ORPHANED  → win rate 50%
# ══════════════════════════════════════════════════════════════════════════════
cat("(b) leios-like — authoritative headline 50%:\n")
le_hash <- vapply(2000L + seq_len(8L), h64, character(1))
write_metrics("leios", 8L, le_hash)
auth_le <- data.frame(
  block_no = 5000L + 0:7, hash = le_hash,
  status = c(rep("ADOPTED", 4), rep("ORPHANED", 4)),
  checked_at = "2026-07-06T10:00:00Z", stringsAsFactors = FALSE)
write.csv(auth_le, p("forge-adoption-authoritative-leios.csv"), row.names = FALSE)

le <- run(forge_metrics_R, c(p("forge-metrics-leios.csv"), p("out-leios.pdf")))
check("leios renders, exit 0", le$status == 0L)
check("leios: HEADLINE win rate is 50% (landed 4 / decided 8)",
      has(le$text, "win rate (authoritative): 50% (landed 4 / decided 8)"))
# No follow-back ledger for leios ⇒ no superseded note (nothing fabricated).
check("leios: no fabricated follow-back note (no ledger CSV)", !has(le$text, "follow-back"))

# ══════════════════════════════════════════════════════════════════════════════
# (c) pending is EXCLUDED from the denominator (the exact follow-back bug)
# ══════════════════════════════════════════════════════════════════════════════
cat("(c) pending excluded — 8 landed / 0 orphaned / 2 pending → 100%, not 80%:\n")
pd_hash <- vapply(3000L + seq_len(10L), h64, character(1))
write_metrics("preview", 10L, pd_hash)
auth_pd <- data.frame(
  block_no = 5000L + 0:9, hash = pd_hash,
  status = c(rep("ADOPTED", 8), "UNKNOWN", "UNKNOWN"),   # 2 still pending (inside settle window)
  checked_at = c(rep("2026-07-06T10:00:00Z", 8), "", ""), stringsAsFactors = FALSE)
write.csv(auth_pd, p("forge-adoption-authoritative-preview.csv"), row.names = FALSE)

pd <- run(forge_metrics_R, c(p("forge-metrics-preview.csv"), p("out-preview.pdf")))
check("preview renders, exit 0", pd$status == 0L)
check("preview: win rate 100% (landed 8 / decided 8), pending 2 NOT in denominator",
      has(pd$text, "win rate (authoritative): 100% (landed 8 / decided 8)  ·  pending 2"))

# ══════════════════════════════════════════════════════════════════════════════
# (d) backward compatibility: NO authoritative CSV ⇒ the OLD subtitle, unchanged
# ══════════════════════════════════════════════════════════════════════════════
cat("(d) backward compat — no authoritative CSV keeps the old landed-rate subtitle:\n")
bc_hash <- vapply(4000L + seq_len(6L), h64, character(1))
write_metrics("preprod2", 6L, bc_hash)
# only a plain forge-outcomes (the pre-#152 path), NO authoritative CSV.
write.csv(data.frame(block = 5000L + 0:5, hash = bc_hash,
                     outcome = c("landed", "landed", "landed", "orphaned", "landed", "landed"),
                     slot_gap = 0, loss_kind = c(NA, NA, NA, "vrf", NA, NA), stringsAsFactors = FALSE),
          p("forge-outcomes-preprod2.csv"), row.names = FALSE)
bc <- run(forge_metrics_R, c(p("forge-metrics-preprod2.csv"), p("out-bc.pdf")))
check("compat renders, exit 0", bc$status == 0L)
check("compat: NO authoritative verdicts line (no CSV)", !has(bc$text, "authoritative on-chain verdicts:"))
check("compat: NO 'win rate (authoritative)' headline", !has(bc$text, "win rate (authoritative)"))
check("compat: the old 'landed-rate' subtitle path is used", has(bc$text, "forge landed-rate:"))

# ══════════════════════════════════════════════════════════════════════════════
# (e) N2N wire is PRIMARY where confident; Koios/KleioScan is the per-block FALLBACK.
#     Authoritative(Koios) says the 2 tail blocks are ORPHANED; the N2N wire CSV
#     confidently says one of them is ADOPTED (wire beat the indexer) and leaves the
#     other UNKNOWN (→ keeps Koios's ORPHANED). So 8+1 = 9 landed / 1 orphaned = 90%.
# ══════════════════════════════════════════════════════════════════════════════
cat("(e) N2N wire PRIMARY + Koios fallback — wire flips one Koios-orphan to landed → 90%:\n")
e_hash <- vapply(5000L + seq_len(10L), h64, character(1))
write_metrics("preprodN", 10L, e_hash)
# Koios authoritative: 8 ADOPTED, 2 ORPHANED (the pre-N2N headline would be 80%).
write.csv(data.frame(
  block_no = 5000L + 0:9, hash = e_hash,
  status = c(rep("ADOPTED", 8), "ORPHANED", "ORPHANED"),
  checked_at = "2026-07-06T10:00:00Z", stringsAsFactors = FALSE),
  p("forge-adoption-authoritative-preprodN.csv"), row.names = FALSE)
# N2N wire: confidently ADOPTED for block 9 (Koios lag), UNKNOWN for block 10 (falls back to Koios).
write.csv(data.frame(
  block_no = c(5008L, 5009L), hash = e_hash[9:10],
  status = c("ADOPTED", "UNKNOWN"),
  checked_at = c("2026-07-06T10:05:00Z", ""), stringsAsFactors = FALSE),
  p("forge-adoption-n2n-preprodN.csv"), row.names = FALSE)
en <- run(forge_metrics_R, c(p("forge-metrics-preprodN.csv"), p("out-preprodN.pdf")))
check("N2N-merge renders, exit 0", en$status == 0L)
check("N2N-merge: log notes N2N wire PRIMARY + Koios fallback",
      has(en$text, "N2N wire PRIMARY [forge-adoption-n2n-preprodN.csv] + Koios/KleioScan fallback"))
check("N2N-merge: wire flips one Koios-orphan → 9 landed / 1 orphaned",
      has(en$text, "9 landed, 1 orphaned"))
check("N2N-merge: HEADLINE win rate 90% (landed 9 / decided 10) — wire beat the indexer",
      has(en$text, "win rate (authoritative): 90% (landed 9 / decided 10)"))

# ── summary ─────────────────────────────────────────────────────────────────────
if (fails == 0L) {
  cat("\nforge-authoritative-winrate: ALL CHECKS PASSED\n"); quit(status = 0)
} else {
  cat(sprintf("\nforge-authoritative-winrate: %d CHECK(S) FAILED\n", fails))
  cat("---- preprod output ----\n", pp$text, "\n", sep = "")
  quit(status = 1)
}
