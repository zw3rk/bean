#!/usr/bin/env Rscript
# ─────────────────────────────────────────────────────────────────────────────
# forge-report-hardening.R — golden test for the forge-report pipeline hardening
# (WP1 provenance, WP3b body+KES split, WP5 report-pipeline hardening).
# See lode/handoff/2026-07-04-forge-telemetry-deployment-todo.md +
#     lode/reports/2026-07-04-forge-aggregate-rca.md.
#
# The hard constraint under test: the OLD CSV set (forge-metrics / forge-diffusion /
# forge-restarts only — NO forge-run / forge-stage-detail) MUST still render exactly
# as before, no errors; the NEW files are OPTIONAL and, WHEN PRESENT, add the
# provenance block + the body+KES split. Two synthetic fixture sets are driven through
# the REAL production scripts (forge-metrics.R + forge-aggregate.R) — the
# "synthetic ground truth through the production path" discipline (CLAUDE.md).
#
#   (a) OLD-only  → both scripts render a PDF, exit 0, and DO NOT emit the provenance
#                   / split console markers; the leios-shaped column (no outcome CSV,
#                   duplicate block_no, a big-total row) still renders and reports
#                   "no Leios outcome source" (WP5.2) + the unattributed-total warning
#                   (WP5.4) — proving the duplicate-height hash join (WP5.3) is safe.
#   (b) NEW       → adding forge-run + forge-stage-detail makes the SAME inputs render
#                   the provenance line (WP1; leios explicitly major=11 / Conway /
#                   leios_produce=false) and take the body+KES split path (WP3b).
#
# It also covers the three owner-requested LAYOUT changes:
#   CHANGE 1 — the aggregate's Row 2 is ONE cross-network mean-time GRID (rows = stages in fixed
#              execution order, cols = networks, shared x-scale). The "mean-time grid:" console marker
#              proves the grid path in BOTH phases (it uses the coarse means, always present).
#   CHANGE 2 — the block FILL% is a per-row TIMELINE column between the pool TICKER and the bars,
#              present only when stage-detail carries fullness (NEW phase) and gracefully ABSENT on
#              the old CSVs — asserted via the "block fullness gutter:" marker.
#   CHANGE 3 — tightened gutter spacing (visual; the geometry constants live in forge-plots.R).
#
# …and the FOUR owner-requested forge-PDF fixes on top:
#   FIX 1 — THINNER stage-grid bars (geom_rect height 0.32, not the old width-0.72 blocks) — phase (d).
#   FIX 2 — the grid's shared mean-time x-scale is LOG10, clamping 0/tiny stages to a floor — phase (d)
#           + the "shared LOG x-scale" console marker.
#   FIX 3 — (i) the LEIOS on-chain outcome is COMPUTED from forge-adoption-decided-leios.csv (KleioScan
#           verdicts: ADOPTED→landed / ORPHANED→orphaned) — phase (c); (ii) the old "unknown (too
#           recent)" and "no Leios outcome source" roll into ONE unified "outcome pending" label so the
#           legend is IDENTICAL across networks — phases (a)/(b)/(c).
#   FIX 4 — the grid shows the FINER body+KES sub-stage rows (13) when every network has stage-detail,
#           and falls back to the coarse 7 stages otherwise — phase (d) + the aggregate "N stage rows
#           (fine|coarse …)" markers in the OLD/NEW phases.
#
# Run:  nix develop -c make forge-hardening-test   (or via the rWrapper nix shell)
# ─────────────────────────────────────────────────────────────────────────────

# ── locate the repo root + the scripts under test (relative to THIS file) ─────
this_file <- sub("^--file=", "", grep("^--file=", commandArgs(FALSE), value = TRUE))
script_dir <- if (length(this_file)) dirname(normalizePath(this_file)) else getwd()
repo_root <- normalizePath(file.path(script_dir, "..", ".."))
forge_metrics_R   <- file.path(repo_root, "scripts", "forge-metrics.R")
forge_aggregate_R <- file.path(repo_root, "scripts", "forge-aggregate.R")
stopifnot("forge-metrics.R not found"   = file.exists(forge_metrics_R),
          "forge-aggregate.R not found" = file.exists(forge_aggregate_R))
rscript <- file.path(R.home("bin"), "Rscript")

# The four owner-requested forge-PDF fixes also get IN-PROCESS geometry checks (phase d): source the
# plot library directly and inspect the grid's ggplot object (bar thickness = FIX 1, log x-scale =
# FIX 2, fine vs coarse rows = FIX 4). The rWrapper nix shell provides these packages.
suppressPackageStartupMessages({
  library(ggplot2); library(dplyr); library(tidyr); library(scales); library(patchwork)
})
source(file.path(repo_root, "scripts", "forge-plots.R"))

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

# ── fixture dir + helpers ──────────────────────────────────────────────────────
tmp <- tempfile("forge-hard-"); dir.create(tmp)
p <- function(name) file.path(tmp, name)
h64 <- function(i) sprintf("%064x", as.integer(i))      # distinct 64-hex "hashes"

# ── preview-like network: 10 forges, UNIQUE block_no, WITH a Koios outcomes CSV ─
n <- 10L; i <- seq_len(n)
prev_hash <- vapply(43776L + i, h64, character(1))
prev <- data.frame(
  ts_iso = sprintf("2026-07-04T09:%02d:00Z", i - 1),
  slot = 2000L + (i - 1) * 20L, block_no = 5000L + (i - 1), pool = rep(c("beanAAA0000000aa", "beanBBB0000000bb"), length.out = n),
  total_ms = c(6, 5, 7, 4, 8, 5, 6, 4, 9, 5), wake_ms = c(1, 1, 2, 1, 1, 1, 1, 1, 2, 1),
  work_ms = c(5, 4, 5, 3, 7, 4, 5, 3, 7, 4), sigma_ms = 0.02,
  vrf_ms = c(.40, .45, .50, .42, .60, .44, .41, .40, .55, .43),
  kes_ms = c(1.0, 0.9, 1.2, 0.8, 1.5, 0.95, 1.1, 0.85, 1.3, 0.92), enc_ms = 0.10, append_ms = 0.05,
  residual_ms = c(.5, .4, .6, .3, .7, .4, .5, .3, .8, .4), hash = prev_hash, stringsAsFactors = FALSE)
write.csv(prev, p("forge-metrics-preview.csv"), row.names = FALSE)

prev_diff <- data.frame(
  forged_iso = prev$ts_iso, slot = prev$slot, block_no = prev$block_no, hash = prev_hash,
  announce_ms = c(20, NA, 18, NA, 22, NA, 19, NA, 25, NA), n_pulls = c(2, 0, 1, 0, 3, 0, 1, 0, 2, 0),
  pull1_ms = c(40, NA, 45, NA, 38, NA, 42, NA, 50, NA), pull2_ms = c(55, NA, NA, NA, 48, NA, NA, NA, 60, NA),
  pull3_ms = c(NA, NA, NA, NA, 70, NA, NA, NA, NA, NA), pull4_ms = NA, pull5_ms = NA, pull6_ms = NA,
  pull7_ms = NA, pull8_ms = NA, pull9_ms = NA, pull10_ms = NA, ready_consumers = c(1, 0, 1, 0, 2, 0, 1, 0, 1, 0),
  relay_announce_ms = c(30, NA, 28, NA, 33, NA, 29, NA, 40, NA), relay_n_pulls = c(1, 0, 1, 0, 2, 0, 1, 0, 1, 0),
  stringsAsFactors = FALSE)
write.csv(prev_diff, p("forge-diffusion-preview.csv"), row.names = FALSE)

prev_outc <- data.frame(
  block = prev$block_no, hash = prev_hash,
  outcome = c("landed", "landed", "height_battle", "landed", "landed", "landed", "height_battle", "landed", "landed", "landed"),
  slot_gap = c(0, 0, 2, 0, 0, 0, 8, 0, 0, 0),
  loss_kind = c(NA, NA, "vrf", NA, NA, NA, "propagation", NA, NA, NA), stringsAsFactors = FALSE)
write.csv(prev_outc, p("forge-outcomes-preview.csv"), row.names = FALSE)

write.csv(data.frame(ts_iso = "2026-07-04T09:04:30Z", network = "preview", version = "c3c35289e-fixture",
                     stringsAsFactors = FALSE), p("forge-restarts-preview.csv"), row.names = FALSE)

# ── leios-like network: 8 forges, DUPLICATE block_no (private forks), NO outcomes ─
# One row (idx 3) has total_ms=50 with small named stages ⇒ a big unattributed total (WP5.4);
# duplicate block_no 130001 at distinct slots/hashes ⇒ the hash join must not collapse them (WP5.3).
ln <- 8L; j <- seq_len(ln)
leios_hash <- vapply(48000L + j, h64, character(1))
leios <- data.frame(
  ts_iso = sprintf("2026-07-04T05:%02d:00Z", j - 1),
  slot = 3000000L + (j - 1) * 100L, block_no = c(130000L, 130001L, 130001L, 130002L, 130003L, 130004L, 130005L, 130006L),
  pool = rep(c("8a89d4ba2793a1e9", "271e1e538b139876"), length.out = ln),
  total_ms = c(35, 5, 50, 6, 4, 10, 7, 5), wake_ms = c(7, 6, 5, 10, 3, 4, 3, 3),
  work_ms = c(28, 4, 3, 2, 1, 6, 4, 2), sigma_ms = 0.017,
  vrf_ms = c(.667, .675, .600, .633, .294, .500, .400, .300),
  kes_ms = c(33.5, 3.2, 2.5, 2.6, 0.96, 6.0, 3.0, 1.5), enc_ms = 0.13, append_ms = 0.05,
  residual_ms = c(.8, 1.2, .9, 2.7, .55, 1.0, .9, .6), hash = leios_hash, stringsAsFactors = FALSE)
write.csv(leios, p("forge-metrics-leios.csv"), row.names = FALSE)

leios_diff <- data.frame(
  forged_iso = leios$ts_iso, slot = leios$slot, block_no = leios$block_no, hash = leios_hash,
  announce_ms = c(50, NA, 60, NA, NA, 40, NA, NA), n_pulls = c(1, 0, 1, 0, 0, 1, 0, 0),
  pull1_ms = c(120, NA, 140, NA, NA, 90, NA, NA), pull2_ms = NA, pull3_ms = NA, pull4_ms = NA,
  pull5_ms = NA, pull6_ms = NA, pull7_ms = NA, pull8_ms = NA, pull9_ms = NA, pull10_ms = NA,
  ready_consumers = c(0, 0, 0, 0, 0, 0, 0, 0), stringsAsFactors = FALSE)
write.csv(leios_diff, p("forge-diffusion-leios.csv"), row.names = FALSE)
# NOTE: deliberately NO forge-outcomes-leios.csv (Koios is skipped for leios).

# ── stage-detail + run builders (written only in the NEW phase) ─────────────────
write_stage_detail <- function(net, met, hashes, big_row = NULL) {
  m <- nrow(met)
  # Seven kes sub-stages; kes_sign small, body_build carries the long tail (big_row) so the split
  # bar's median and weighted mean diverge — the WP3b median+wmean quote is the point.
  body_build <- rep(0.4, m); if (!is.null(big_row)) body_build[big_row] <- 30.0
  # Fullness columns APPENDED at the END (producer contract): body bytes vary per row, fullness_pct
  # is the producer's own 100·block_bytes/maxBlockBodySize against the deployed 90112-byte parameter.
  max_body <- 90112
  block_bytes <- as.integer(round(seq(1200, 45000, length.out = m)))
  tx_count <- as.integer(pmax(0, round(block_bytes / 3000)))
  fullness_pct <- round(100 * block_bytes / max_body, 3)
  det <- data.frame(
    ts_iso = met$ts_iso, slot = met$slot, block_no = met$block_no, pool = met$pool, hash = hashes,
    vrf_cache_status = "hit", vrf_cache_hit = "true", schedule_epoch = 500L, schedule_present = "true",
    schedule_covers_slot = "true", schedule_build_inflight = "false", vrf_ms = met$vrf_ms,
    kes_evolve_ms = 0.05, forge_gate_ms = 0.02, tip_read_ms = 0.03, body_build_ms = body_build,
    body_hash_or_cert_ms = 0.06, header_body_ms = 0.20, kes_sign_ms = 0.30,
    enc_ms = met$enc_ms, append_ms = met$append_ms,
    block_bytes = block_bytes, tx_count = tx_count, fullness_pct = fullness_pct,
    stringsAsFactors = FALSE)
  write.csv(det, p(sprintf("forge-stage-detail-%s.csv", net)), row.names = FALSE)
}
write_run <- function(net, veto, port, pools) {
  # Two rows (a start + a restart) so the reader must take the LAST/most-recent one.
  run <- data.frame(
    ts_iso = c("2026-07-04T00:00:00Z", "2026-07-04T04:00:00Z"), network = net,
    bundle_sha = c("aaaaaaaaaadeadbeef", "c3c35289edeadbeef"), git_sha = c("gitaaa", "gitc3c"),
    protocol_major = 11L, resolved_era = "Conway", leios_wire = "false", leios_produce = "false",
    forge_dijkstra = "false", forge_veto_mode = veto, pool_count = pools, listen_port = port,
    peer_mode = "relay-backed", jvm_xmx = "5g", cmdline_hash = c("cmdaaa", "cmdc3c"),
    stringsAsFactors = FALSE)
  write.csv(run, p(sprintf("forge-run-%s.csv", net)), row.names = FALSE)
}

# forge-aggregate.R auto-discovers forge-metrics-*.csv here.
Sys.setenv(FORGE_CSV_DIR = tmp)

# ── pool→ticker map fixture ─────────────────────────────────────────────────────
# Map the two leios fixture pools (their real 16-hex cold-vkey prefixes) to DISTINCTIVE tickers, so
# an assertion on the resolved ticker proves the report read THIS fixture (not the committed CSV) and
# matched on the 16-hex prefix. FORGE_TICKERS_CSV overrides the default scripts/pool-tickers.csv, and
# the env inherits into the Rscript subprocesses (same mechanism as FORGE_CSV_DIR). Ticker resolution
# is NOT gated on the new CSVs — it applies to the existing `pool` column, so it works in BOTH phases.
write.csv(data.frame(
  pool_id_hex = c("8a89d4ba2793a1e9", "271e1e538b139876"),
  ticker = c("LEIOSA", "LEIOSB"), stringsAsFactors = FALSE),
  p("pool-tickers.csv"), row.names = FALSE)
Sys.setenv(FORGE_TICKERS_CSV = p("pool-tickers.csv"))

# ══════════════════════════════════════════════════════════════════════════════
# (a) OLD-ONLY — no forge-run / forge-stage-detail present
# ══════════════════════════════════════════════════════════════════════════════
cat("(a) OLD-only — forge-metrics/diffusion/restarts only (NO detail/provenance):\n")

pv_old <- run(forge_metrics_R, c(p("forge-metrics-preview.csv"), p("out-preview-old.pdf")))
check("preview renders, exit 0", pv_old$status == 0L)
check("preview PDF written", file.exists(p("out-preview-old.pdf")))
check("preview: NO provenance block (old CSV)", !has(pv_old$text, "run provenance:"))
check("preview: NO body+KES split (old CSV)", !has(pv_old$text, "body+KES split:"))

le_old <- run(forge_metrics_R, c(p("forge-metrics-leios.csv"), p("out-leios-old.pdf")))
check("leios renders (dup block_no, no outcomes), exit 0", le_old$status == 0L)
check("leios PDF written", file.exists(p("out-leios-old.pdf")))
# FIX 3(ii): with NO outcome source, leios no longer says "no Leios outcome source" — its undecided
# forges use the SAME unified "outcome pending" label as preview/preprod (identical legend).
check("leios: unified 'outcome pending' label (no source)",
      has(le_old$text, "undecided forges labelled 'outcome pending'"))
check("leios: old 'no Leios outcome source' label retired", !has(le_old$text, "no Leios outcome source"))
check("leios: NO adoption verdicts without a decided CSV", !has(le_old$text, "adoption verdicts:"))
check("leios: WP5.4 unattributed-total warning", has(le_old$text, "stage denominator:"))
check("leios: NO provenance block (old CSV)", !has(le_old$text, "run provenance:"))
check("leios: NO body+KES split (old CSV)", !has(le_old$text, "body+KES split:"))
# FIX 3(ii): preview uses the SAME unified label — proving the legend is identical across networks.
check("preview: same unified 'outcome pending' label",
      has(pv_old$text, "undecided forges labelled 'outcome pending'"))
# Ticker resolution works on OLD CSVs too (the `pool` column has always been present): both leios
# pools resolve to the fixture tickers, proving the 16-hex-prefix match against pool-tickers.csv.
check("leios: ticker resolution on old CSV (2/2)", has(le_old$text, "pool tickers: resolved 2/2"))
check("leios: resolved ticker name shown", has(le_old$text, "LEIOSA"))
# Fullness is NEW-CSV only: no stage-detail file in phase (a) ⇒ no fullness headline AND no FILL%
# gutter column — CHANGE 2's graceful fallback (the row stays "BLOCKNUM [chip] TICKER |bars|").
check("leios: NO fullness summary (old CSV)", !has(le_old$text, "block fullness:"))
check("leios: NO FILL% gutter column (old CSV)", !has(le_old$text, "block fullness gutter:"))

ag_old <- run(forge_aggregate_R, c(p("agg-old.pdf")))
check("aggregate renders (old CSVs), exit 0", ag_old$status == 0L)
check("aggregate PDF written", file.exists(p("agg-old.pdf")))
# CHANGE 1: the aggregate's Row 2 is the cross-network mean-time GRID (coarse means, always present),
# so the grid path is taken even with OLD CSVs (no stage-detail needed).
check("aggregate: mean-time grid rendered (old CSVs)", has(ag_old$text, "mean-time grid:"))
# FIX 4: no stage-detail ⇒ the grid uses the COARSE 7 stages. FIX 2: shared LOG x-scale either way.
check("aggregate: grid is COARSE (7 rows) without stage-detail", has(ag_old$text, "7 stage rows (coarse"))
check("aggregate: grid x-scale is LOG (old CSVs)", has(ag_old$text, "shared LOG x-scale"))

# ══════════════════════════════════════════════════════════════════════════════
# (b) NEW — add forge-run + forge-stage-detail; SAME metrics/diffusion inputs
# ══════════════════════════════════════════════════════════════════════════════
cat("(b) NEW — add forge-run + forge-stage-detail siblings:\n")
write_run("preview", veto = "monitor", port = 3001L, pools = 20L)
write_run("leios",   veto = "off",     port = 3003L, pools = 2L)
write_stage_detail("preview", prev, prev_hash, big_row = 5L)
write_stage_detail("leios",   leios, leios_hash, big_row = 3L)

pv_new <- run(forge_metrics_R, c(p("forge-metrics-preview.csv"), p("out-preview-new.pdf")))
check("preview renders, exit 0", pv_new$status == 0L)
check("preview PDF written", file.exists(p("out-preview-new.pdf")))
check("preview: WP1 provenance line present", has(pv_new$text, "run provenance:"))
check("preview: provenance bundle short-sha", has(pv_new$text, "bundle c3c35289"))
check("preview: provenance veto=monitor", has(pv_new$text, "veto=monitor"))
check("preview: WP3b body+KES split taken", has(pv_new$text, "body+KES split:"))

le_new <- run(forge_metrics_R, c(p("forge-metrics-leios.csv"), p("out-leios-new.pdf")))
check("leios renders, exit 0", le_new$status == 0L)
check("leios PDF written", file.exists(p("out-leios-new.pdf")))
check("leios: WP1 explicit major=11", has(le_new$text, "major 11"))
check("leios: WP1 explicit era Conway", has(le_new$text, "era Conway"))
check("leios: WP1 explicit leios_produce=false", has(le_new$text, "leios_produce=false"))
check("leios: WP1 veto=off", has(le_new$text, "veto=off"))
check("leios: WP3b body+KES split taken", has(le_new$text, "body+KES split:"))
# FIX 3(ii): stage-detail present but STILL no decided CSV ⇒ leios's undecided forges keep the unified
# "outcome pending" label (the old "no Leios outcome source" wording is gone).
check("leios: unified 'outcome pending' with detail, no decided CSV",
      has(le_new$text, "undecided forges labelled 'outcome pending'"))
check("leios: still NO adoption verdicts (no decided CSV yet)", !has(le_new$text, "adoption verdicts:"))
# Fullness: the NEW stage-detail carries block_bytes/tx_count/fullness_pct ⇒ a median/max summary.
check("preview: WP fullness summary present", has(pv_new$text, "block fullness: median"))
check("preview: fullness quotes maxBlockBodySize basis", has(pv_new$text, "maxBlockBodySize"))
check("leios: WP fullness summary present", has(le_new$text, "block fullness: median"))
# CHANGE 2: with fullness present, the FILL% is a per-row gutter column (ticker → FILL% → bars) —
# the stage-detail fullness now drives a timeline column, not the y-axis block_no suffix.
check("preview: FILL% gutter column present (new CSV)", has(pv_new$text, "block fullness gutter:"))
check("preview: FILL% column ordered ticker→FILL%→bars", has(pv_new$text, "ticker → FILL% → bars"))
check("leios: FILL% gutter column present (new CSV)", has(le_new$text, "block fullness gutter:"))
# Ticker resolution still holds with the NEW CSVs present.
check("leios: ticker resolution on new CSV (2/2)", has(le_new$text, "pool tickers: resolved 2/2"))

ag_new <- run(forge_aggregate_R, c(p("agg-new.pdf")))
check("aggregate renders (new CSVs), exit 0", ag_new$status == 0L)
check("aggregate PDF written", file.exists(p("agg-new.pdf")))
# CHANGE 1: grid path taken with NEW CSVs too. FIX 4: every network now has stage-detail ⇒ the grid
# uses the FINER 13-row body+KES split (wake · σ · VRF · 7 kes sub-stages · encode · append · residual).
check("aggregate: mean-time grid rendered (new CSVs)", has(ag_new$text, "mean-time grid:"))
check("aggregate: grid is FINE (13 rows) when all nets have stage-detail",
      has(ag_new$text, "13 stage rows (fine"))
check("aggregate: grid x-scale is LOG (new CSVs)", has(ag_new$text, "shared LOG x-scale"))

# ══════════════════════════════════════════════════════════════════════════════
# (c) FIX 3(i) — add forge-adoption-decided-leios.csv; leios fate RESOLVES from KleioScan verdicts
# ══════════════════════════════════════════════════════════════════════════════
cat("(c) ADOPTION — leios reads forge-adoption-decided-leios.csv (KleioScan verdicts):\n")
# Real schema: block_no,verdict,slot,our_hash,canonical_hash (verdict ADOPTED|ORPHANED). Decide the
# FIRST 5 leios forges (2 ADOPTED, 3 ORPHANED) keyed by our_hash (== the metrics `hash`); leave the
# last 3 forges UNDECIDED (not in the CSV) so they must roll to the unified "outcome pending" label.
decided <- data.frame(
  block_no = leios$block_no[1:5],
  verdict = c("ADOPTED", "ORPHANED", "ADOPTED", "ORPHANED", "ORPHANED"),
  slot = leios$slot[1:5],
  our_hash = leios_hash[1:5],
  canonical_hash = vapply(60000L + (1:5), h64, character(1)),
  stringsAsFactors = FALSE)
write.csv(decided, p("forge-adoption-decided-leios.csv"), row.names = FALSE)

le_dec <- run(forge_metrics_R, c(p("forge-metrics-leios.csv"), p("out-leios-decided.pdf")))
check("leios renders with decided CSV, exit 0", le_dec$status == 0L)
check("leios PDF written", file.exists(p("out-leios-decided.pdf")))
# FIX 3(i): the decided verdicts are read + mapped (ADOPTED→landed, ORPHANED→orphaned).
check("leios: adoption verdicts read from decided CSV", has(le_dec$text, "adoption verdicts: 5 decided"))
check("leios: decided → 2 landed / 3 orphaned", has(le_dec$text, "→ 2 landed, 3 orphaned"))
check("leios: verdicts cite KleioScan", has(le_dec$text, "(KleioScan)"))
# The landed-rate block only prints when outcomes are non-NULL ⇒ leios now HAS an outcome source.
check("leios: landed-rate now computed (outcomes present)", has(le_dec$text, "forge landed-rate:"))
check("leios: 2/8 landed from the decided verdicts", has(le_dec$text, "2/8"))
check("leios: outcome source no longer absent", !has(le_dec$text, "no outcome source for 'leios'"))
# FIX 3(ii): the 3 UNDECIDED forges (not in the decided CSV) still roll to the unified label.
check("leios: undecided forges still 'outcome pending'",
      has(le_dec$text, "undecided forges labelled 'outcome pending'"))

# ══════════════════════════════════════════════════════════════════════════════
# (d) FIX 1/2/4 — in-process grid GEOMETRY: thin bars, log x-scale, fine vs coarse rows
# ══════════════════════════════════════════════════════════════════════════════
cat("(d) GRID GEOMETRY — thin bars (FIX 1), LOG x-scale (FIX 2), fine/coarse rows (FIX 4):\n")
# Minimal synthetic `prepared` bundles: forge_stage_grid_plot reads only $means (coarse) and
# $means_split (fine). means spans orders of magnitude (0.02 → 7 ms) so a LINEAR axis would hide the
# small stages — the point of FIX 2. A 0-ms sub-stage exercises the log-floor clamp.
mk_means <- function() data.frame(
  stage = stage_levels,
  mean_ms = c(1.2, 0.02, 0.5, 7.0, 0.10, 0.05, 0.4),
  med_ms  = c(1.0, 0.02, 0.5, 6.8, 0.10, 0.05, 0.4), stringsAsFactors = FALSE)
mk_split <- function() data.frame(
  stage = all_stage_levels,   # 13 rows: wake·σ·VRF · 7 kes sub-stages · encode·append·residual
  mean_ms = c(1.2, 0.02, 0.5,  0.0, 0.02, 0.03, 3.5, 0.06, 0.20, 0.30,  0.10, 0.05, 0.4),
  med_ms  = c(1.0, 0.02, 0.5,  0.0, 0.02, 0.03, 2.8, 0.06, 0.20, 0.30,  0.10, 0.05, 0.4),
  stringsAsFactors = FALSE)

xtrans_name <- function(g) {
  sc <- layer_scales(g)$x
  tr <- if (!is.null(sc$trans)) sc$trans else sc$transformation
  if (!is.null(tr) && !is.null(tr$name)) tr$name else NA_character_
}
bar_heights <- function(g) { d <- ggplot_build(g)$data[[1]]; d$ymax - d$ymin }

prep_coarse <- list(list(means = mk_means(), means_split = NULL),
                    list(means = mk_means(), means_split = NULL))
co <- capture.output(g_coarse <- forge_stage_grid_plot(prep_coarse, c("preview", "leios")))
check("grid: geom_rect bars, not geom_col (FIX 1)", inherits(g_coarse$layers[[1]]$geom, "GeomRect"))
check("grid: THIN bars — height 0.32 (FIX 1)",
      { h <- bar_heights(g_coarse); length(h) > 0 && all(abs(h - 0.32) < 1e-6) })
check("grid: LOG10 x-scale (FIX 2)", isTRUE(grepl("log", xtrans_name(g_coarse))))
check("grid: COARSE 7 rows without split (FIX 4)", any(has(co, "7 stage rows (coarse")))

prep_fine <- list(list(means = mk_means(), means_split = mk_split()),
                  list(means = mk_means(), means_split = mk_split()))
fo <- capture.output(g_fine <- forge_stage_grid_plot(prep_fine, c("preview", "leios")))
check("grid: FINE 13 rows when all have split (FIX 4)", any(has(fo, "13 stage rows (fine")))
check("grid: fine grid still LOG10 x-scale (FIX 2)", isTRUE(grepl("log", xtrans_name(g_fine))))
check("grid: fine bars still THIN — height 0.32 (FIX 1)",
      { h <- bar_heights(g_fine); length(h) > 0 && all(abs(h - 0.32) < 1e-6) })
check("grid: 0/tiny mean clamps to floor — no -Inf on log (FIX 2)",
      { d <- ggplot_build(g_fine)$data[[1]]; all(is.finite(d$xmin)) && all(is.finite(d$xmax)) })

# MIXED: only one network carries a split ⇒ a single shared row axis forces the COARSE fallback.
prep_mixed <- list(list(means = mk_means(), means_split = mk_split()),
                   list(means = mk_means(), means_split = NULL))
mo <- capture.output(g_mixed <- forge_stage_grid_plot(prep_mixed, c("preview", "leios")))
check("grid: MIXED (some split) falls back to coarse (FIX 4)", any(has(mo, "7 stage rows (coarse")))

# ── summary ─────────────────────────────────────────────────────────────────────
if (fails == 0L) {
  cat("\nforge-report-hardening: ALL CHECKS PASSED\n"); quit(status = 0)
} else {
  cat(sprintf("\nforge-report-hardening: %d CHECK(S) FAILED\n", fails))
  cat("---- last OLD leios output ----\n", le_old$text, "\n---- last NEW leios output ----\n", le_new$text, "\n", sep = "")
  quit(status = 1)
}
