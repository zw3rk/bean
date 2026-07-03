#!/usr/bin/env Rscript
# ─────────────────────────────────────────────────────────────────────────────
# forge-outcome-attribution.R — TDD/golden test for Package D (relay-vs-direct
# attribution) in scripts/forge-metrics.R (#88, lode/plan/relay-metrics-tracking.md §D).
#
# Drives a tiny SYNTHETIC forge-metrics + forge-diffusion (with A1's trailing
# relay_announce_ms / relay_n_pulls columns) + forge-outcomes through the REAL
# production script and asserts the printed relay-attribution summary matches
# HAND-COMPUTED values — the "synthetic ground truth through the production path"
# discipline (CLAUDE.md), no external oracle.
#
#   POSITIVE — a diffusion CSV WITH the relay_* columns yields the exact
#              relay-carried / direct-only / both / no-path breakdown among landed
#              blocks, plus the Δ>5 propagation-loss attribution.
#   NEGATIVE — a diffusion CSV WITHOUT the relay_* columns (a pre-A1 file) degrades
#              to path="unknown" and still renders, rather than erroring.
#
# Run:  nix develop -c make forge-attribution-test
#   (or, inside the nix R wrapper, Rscript scripts/test/forge-outcome-attribution.R)
# ─────────────────────────────────────────────────────────────────────────────

# ── locate the repo root + the script under test (relative to THIS file) ──────
this_file <- sub("^--file=", "", grep("^--file=", commandArgs(FALSE), value = TRUE))
script_dir <- if (length(this_file)) dirname(normalizePath(this_file)) else getwd()
repo_root <- normalizePath(file.path(script_dir, "..", ".."))
forge_metrics_R <- file.path(repo_root, "scripts", "forge-metrics.R")
stopifnot("forge-metrics.R not found" = file.exists(forge_metrics_R))
rscript <- file.path(R.home("bin"), "Rscript") # same R + library path as this test

# ── tiny assertion harness (tally + non-zero exit on any failure) ─────────────
fails <- 0L
check <- function(desc, ok) {
  cat(sprintf("  [%s] %s\n", if (isTRUE(ok)) "PASS" else "FAIL", desc))
  if (!isTRUE(ok)) fails <<- fails + 1L
}
has <- function(text, needle) grepl(needle, text, fixed = TRUE)

# ── run forge-metrics.R against explicit metrics/out/diffusion/outcomes args ──
run_forge <- function(metrics, out, diffusion, outcomes) {
  res <- suppressWarnings(system2(
    rscript, c(forge_metrics_R, metrics, out, diffusion, outcomes),
    stdout = TRUE, stderr = TRUE))
  status <- attr(res, "status")
  list(text = paste(res, collapse = "\n"), status = if (is.null(status)) 0L else status)
}

# ── synthetic fixtures (5 forged blocks, one per diffusion-path category) ─────
# block 100: relay-only pulls (2) → relay ;    landed
# block 101: direct pulls (3), no relay      → direct ; landed
# block 102: both a relay pull (1) and direct (1) → both ; landed
# block 103: no pulls, no announce anywhere  → none  ; landed
# block 104: relay-only pulls (2)            → relay ; prop_lost (Δ=7 height battle)
# ⇒ of 4 landed: 2 relay-carried (50%) [1 relay-only, 1 both], 1 direct-only, 1 no-path.
tmp <- tempfile("forge-attr-"); dir.create(tmp)
metrics_csv <- file.path(tmp, "forge-metrics-testD.csv")
diff_csv <- file.path(tmp, "forge-diffusion-testD.csv")
diff_pre_a1_csv <- file.path(tmp, "forge-diffusion-testD-prea1.csv")
outc_csv <- file.path(tmp, "forge-outcomes-testD.csv")
out_pdf <- file.path(tmp, "out.pdf")

blocks <- 100:104
metrics <- data.frame(
  ts_iso = sprintf("2026-07-03T10:%02d:00", seq_along(blocks)),
  slot = 1000 + seq_along(blocks), block_no = blocks,
  total_ms = c(5, 4, 6, 3, 7),
  wake_ms = 1, sigma_ms = 1, vrf_ms = 1, kes_ms = 1, enc_ms = 1, append_ms = 1,
  residual_ms = c(0.5, 0.4, 0.6, 0.3, 0.7), stringsAsFactors = FALSE)
write.csv(metrics, metrics_csv, row.names = FALSE)

# full A1-shaped diffusion frame (relay_* trailing columns present)
mk_diff <- function() data.frame(
  forged_iso = metrics$ts_iso, slot = metrics$slot, block_no = blocks,
  hash = sprintf("h%d", blocks),
  announce_ms = c(NA, 20, 15, NA, NA),
  n_pulls = c(0, 3, 1, 0, 0),
  pull1_ms = c(NA, 50, 45, NA, NA), pull2_ms = c(NA, 60, NA, NA, NA),
  pull3_ms = c(NA, 70, NA, NA, NA), pull4_ms = NA, pull5_ms = NA,
  pull6_ms = NA, pull7_ms = NA, pull8_ms = NA, pull9_ms = NA, pull10_ms = NA,
  ready_consumers = c(0, 1, 0, 0, 0),
  relay_announce_ms = c(30, NA, 25, NA, 40),
  relay_n_pulls = c(2, 0, 1, 0, 2),
  stringsAsFactors = FALSE)
write.csv(mk_diff(), diff_csv, row.names = FALSE)

# pre-A1 diffusion: identical minus the two relay_* columns (positional readers unaffected).
pre <- mk_diff(); pre$relay_announce_ms <- NULL; pre$relay_n_pulls <- NULL
write.csv(pre, diff_pre_a1_csv, row.names = FALSE)

outcomes <- data.frame(
  block = blocks, hash = sprintf("h%d", blocks),
  outcome = c("landed", "landed", "landed", "landed", "height_battle"),
  slot_gap = c(0, 0, 0, 0, 7),
  loss_kind = c(NA, NA, NA, NA, "propagation"), stringsAsFactors = FALSE)
write.csv(outcomes, outc_csv, row.names = FALSE)

# ── POSITIVE: relay_* columns present → exact hand-computed attribution ────────
cat("positive — forge-diffusion.csv WITH relay_announce_ms/relay_n_pulls:\n")
pos <- run_forge(metrics_csv, out_pdf, diff_csv, outc_csv)
check("script exits 0", pos$status == 0L)
check("headline: 2 relay-carried (50%)", has(pos$text, "2 relay-carried (50%)"))
check("split: [1 relay-only, 1 both]", has(pos$text, "[1 relay-only, 1 both]"))
check("direct-only + no-path counts", has(pos$text, "1 direct-only, 1 no-recorded-path"))
check("Δ>5 loss attribution present", has(pos$text, "propagation losses: 1 total"))
check("Δ>5 loss is relay-only", has(pos$text, "1 relay-only, 0 direct-only, 0 both, 0 no-path"))
check("PDF rendered", file.exists(out_pdf))

# ── NEGATIVE: pre-A1 diffusion CSV → degrade to unknown, do not error ──────────
cat("negative — forge-diffusion.csv WITHOUT the relay_* columns (pre-A1):\n")
out_pdf2 <- file.path(tmp, "out-prea1.pdf")
neg <- run_forge(metrics_csv, out_pdf2, diff_pre_a1_csv, outc_csv)
check("script exits 0 (no error)", neg$status == 0L)
check("notes the pre-A1 CSV", has(neg$text, "(pre-A1)"))
check("degrades to path unknown", has(neg$text, "path unknown"))
check("no relay-carried headline emitted", !has(neg$text, "relay-carried"))
check("PDF still rendered", file.exists(out_pdf2))

# ── RELAY FAN-OUT (#99): a relay-diffusion-<net>.csv sibling → same-timeline overlay ─────────────
# forge-metrics.R derives the relay-diffusion sibling from the METRICS path (arg 1), so a copy of the
# metrics under a fresh name (testF) picks up relay-diffusion-testF.csv sitting next to it. Its rows
# are keyed by block HASH and join onto the forge-diffusion frame's forged_iso; first_seen_iso is 2s
# later (a synthetic forge→relay-follow latency). Blocks 100/101/102/104 have an external pull, 101
# also a swarm pull → the console must report "4 with an external pull, 1 with a swarm pull".
cat("relay fan-out — relay-diffusion-<net>.csv present → same-timeline overlay:\n")
metrics_f_csv <- file.path(tmp, "forge-metrics-testF.csv")
write.csv(metrics, metrics_f_csv, row.names = FALSE)
relay_f_csv <- file.path(tmp, "relay-diffusion-testF.csv") # derived sibling of metrics_f_csv
relay_diff <- data.frame(
  first_seen_iso = sprintf("2026-07-03T10:%02d:02", seq_along(blocks)), # +2s after forge
  slot = metrics$slot, hash = sprintf("h%d", blocks),
  announce_ms = 0,
  ext_announces = c(2, 3, 1, 1, 2), int_announces = c(1, 1, 0, 0, 1),
  n_pulls = c(1, 2, 1, 0, 1), ext_pulls = c(1, 1, 1, 0, 1), int_pulls = c(0, 1, 0, 0, 0),
  first_pull_ms = c(120, 50, 90, NA, 140),
  first_pull_class = c("ext", "int", "ext", "", "ext"),
  first_pull_peer = c("203.0.113.9", "203.0.113.9", "198.51.100.7", "", "203.0.113.9"),
  ext_first_pull_ms = c(120, 200, 90, NA, 140),
  int_first_pull_ms = c(NA, 50, NA, NA, NA),
  stringsAsFactors = FALSE)
write.csv(relay_diff, relay_f_csv, row.names = FALSE)
out_pdf3 <- file.path(tmp, "out-relayfanout.pdf")
rf <- run_forge(metrics_f_csv, out_pdf3, diff_csv, outc_csv)
check("script exits 0", rf$status == 0L)
check("relay fan-out summary present", has(rf$text, "relay fan-out: 5 block(s)"))
check("external-pull count", has(rf$text, "4 with an external pull"))
check("swarm-pull count", has(rf$text, "1 with a swarm pull"))
check("PDF rendered", file.exists(out_pdf3))

# NEGATIVE for #99: with NO relay-diffusion sibling (the testD runs), no relay fan-out line is emitted
# and the figure is unchanged — the overlay is strictly opt-in/data-driven.
check("no relay fan-out line when the sibling is absent", !has(pos$text, "relay fan-out:"))

# ── summary ───────────────────────────────────────────────────────────────────
if (fails == 0L) {
  cat("\nforge-outcome-attribution: ALL CHECKS PASSED\n")
  quit(status = 0)
} else {
  cat(sprintf("\nforge-outcome-attribution: %d CHECK(S) FAILED\n", fails))
  cat("---- last run output ----\n", neg$text, "\n", sep = "")
  quit(status = 1)
}
