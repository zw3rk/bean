#!/usr/bin/env Rscript
# ─────────────────────────────────────────────────────────────────────────────
# relay-wavefront-plot-test.R — golden smoke test for the tip-diffusion wavefront
# renderer (TW-1b / task #174, scripts/relay-wavefront-plot.R). Mirrors
# scripts/test/forge-report-hardening.R: synthetic wavefront CSVs are driven
# through the REAL production R script and we assert it renders a valid, non-empty
# PDF with the expected console markers — the "synthetic ground truth through the
# production path" discipline (CLAUDE.md), so the renderer is verifiable WITHOUT
# any live fly / gradle / network data.
#
# Coverage:
#   (a) POPULATED — a CSV mirroring TW-1's synthetic fixture arrivals (fra leader,
#       iad/gru laggards over two preview blocks) PLUS a leios net with a badly
#       lagging region (the live 44-block-lag analogue) and a preprod net. All three
#       net sections render; a non-empty PDF is written; per-net markers are emitted.
#   (b) EMPTY — a header-only CSV, and a MISSING file, each render the empty-but-valid
#       "no arrival data — deploy the relay arrival-emit (phase 2)" PDF, exit 0.
#   (c) SCHEMA-OPTIONAL-SAFE — a minimal CSV missing the `via` and `slowest_hop_ms`
#       columns (an older emitter) still renders, proving R tolerates missing cols.
#
# Run:  nix develop -c make relay-wavefront-plot-test   (or via the rWrapper nix shell)
# ─────────────────────────────────────────────────────────────────────────────

this_file  <- sub("^--file=", "", grep("^--file=", commandArgs(FALSE), value = TRUE))
script_dir <- if (length(this_file)) dirname(normalizePath(this_file)) else getwd()
repo_root  <- normalizePath(file.path(script_dir, "..", ".."))
plot_R     <- file.path(repo_root, "scripts", "relay-wavefront-plot.R")
stopifnot("relay-wavefront-plot.R not found" = file.exists(plot_R))
rscript <- file.path(R.home("bin"), "Rscript")

# ── tiny assertion harness (same shape as forge-report-hardening.R) ──────────────
fails <- 0L
check <- function(desc, ok) {
  cat(sprintf("  [%s] %s\n", if (isTRUE(ok)) "PASS" else "FAIL", desc))
  if (!isTRUE(ok)) fails <<- fails + 1L
}
has <- function(text, needle) grepl(needle, text, fixed = TRUE)
run <- function(args) {
  res <- suppressWarnings(system2(rscript, c(plot_R, args), stdout = TRUE, stderr = TRUE))
  status <- attr(res, "status")
  list(text = paste(res, collapse = "\n"), status = if (is.null(status)) 0L else status)
}
nonempty_pdf <- function(path) file.exists(path) && file.size(path) > 1000

# Write large epoch-ms (heartbeat ts_ms / forge_ms_abs) as FULL integers, not scientific — faithful
# to the Java aggregator's Long.toString output (which the real renderer parses).
options(scipen = 999)

tmp <- tempfile("relay-wf-"); dir.create(tmp)
p <- function(name) file.path(tmp, name)

# ── CSV builder: one block's arrivals → rows in the TipWavefront.CSV_HEADER schema ──
CSV_COLS <- c("net", "block_no", "slot", "hash", "region", "machine", "via",
              "arrival_ms_abs", "delta_ms", "is_leader", "slowest_hop_ms", "spread_ms")
mk_block <- function(net, blk, slot, hash, base, regions, deltas, vias) {
  ord <- order(deltas)                                  # leader-first, like TipWavefront.align
  regions <- regions[ord]; deltas <- deltas[ord]; vias <- vias[ord]
  gaps <- diff(deltas)                                  # consecutive hop sizes
  slowest <- if (length(gaps)) max(gaps) else 0
  spread  <- max(deltas)
  data.frame(
    net = net, block_no = blk, slot = slot, hash = hash, region = regions,
    machine = sprintf("%smachine0", regions), via = vias,
    arrival_ms_abs = base + deltas, delta_ms = deltas,
    is_leader = ifelse(deltas == 0, "true", "false"),
    slowest_hop_ms = slowest, spread_ms = spread, stringsAsFactors = FALSE)
}

# ══════════════════════════════════════════════════════════════════════════════
# (a) POPULATED — fixture-mirroring preview + a lagging leios + preprod
# ══════════════════════════════════════════════════════════════════════════════
cat("(a) POPULATED — fixture-mirroring arrivals across 3 nets:\n")

rows <- list(
  # preview, mirroring the TW-1 fixture: fra leads @1000; iad +300 (push); gru +900 (swarm-hdr).
  mk_block("preview", 50000, 1000000, "aabbccdd", 1000,
           c("fra", "iad", "gru"), c(0, 300, 900), c("pull", "push", "swarm-hdr")),
  mk_block("preview", 50001, 1000020, "bbccddee", 3000,
           c("fra", "iad", "gru"), c(0, 200, 900), c("push", "pull", "swarm-hdr")),
  # preprod, a small two-block section.
  mk_block("preprod", 90000, 1800000, "11223344", 5000,
           c("fra", "iad", "sjc"), c(0, 150, 500), c("pull", "push", "swarm-hdr")),
  mk_block("preprod", 90001, 1800020, "22334455", 7000,
           c("fra", "iad", "sjc"), c(0, 250, 450), c("pull", "swarm-hdr", "swarm-hdr")))
# leios — several blocks where `sin` is a badly lagging region (the 44-block-lag analogue): it
# trails the fra leader by ~8 s every block, so Panel B shows it pulling away + Panel C flags it.
for (k in 0:6) {
  rows[[length(rows) + 1]] <- mk_block(
    "leios", 130000 + k, 3000000 + k * 100, sprintf("%08x", 48000 + k), 4000 + k * 20000,
    c("fra", "iad", "nrt", "sin"), c(0, 150, 400, 8000),
    c("pull", "push", "swarm-hdr", "swarm-hdr"))
}
wf <- do.call(rbind, rows)
stopifnot(all(CSV_COLS %in% names(wf)))
write.csv(wf, p("wavefront.csv"), row.names = FALSE)

r <- run(c(p("wavefront.csv"), p("out.pdf")))
check("populated: renders, exit 0", r$status == 0L)
check("populated: non-empty PDF written", nonempty_pdf(p("out.pdf")))
check("populated: all 3 net sections rendered", has(r$text, "rendered 3 net section(s): preview preprod leios"))
# No heartbeat CSV here ⇒ 0 heartbeat-region(s), and Panel B FALLS BACK to the arrival series
# (still a valid render). The heartbeat path is exercised in (a2)/(b2) below.
check("populated: preview per-net marker (2 blocks, 3 arrival-regions, 0 heartbeat)",
      has(r$text, "net preview: 2 block(s), 3 arrival-region(s), 0 heartbeat-region(s)"))
check("populated: leios per-net marker (7 blocks, 4 arrival-regions, 0 heartbeat)",
      has(r$text, "net leios: 7 block(s), 4 arrival-region(s), 0 heartbeat-region(s)"))
# The direct/anycast-fed vs swarm-fed feed split is derived from `via` and surfaces in the marker.
check("populated: leios feed split reported (Panel C signal)", has(r$text, "hops direct/anycast="))
check("populated: leios slowest hop surfaced", has(r$text, "max slowest-hop"))

# ══════════════════════════════════════════════════════════════════════════════
# (a2) HEARTBEAT CONVERGENCE (TW-1d / #180) — Panel B from 💓 heartbeats: ALL 6 regions +
#      the dashed ideal-frontier reference line. A coherent preview scenario in REAL epoch-ms so
#      the heartbeat series (ts_ms) and the arrival reference (forge_ms_abs) share one wall-clock.
# ══════════════════════════════════════════════════════════════════════════════
cat("(a2) HEARTBEAT CONVERGENCE — Panel B all-6-regions + ideal-frontier line:\n")

HB_COLS <- c("net", "region", "machine", "ts_ms", "iso_ts", "blk", "slot")  # HeartbeatWavefront.HB_CSV_HEADER
T0 <- 1667649600000                                    # 2022-11-05T12:00:00Z, epoch ms
# Arrival CSV with forge_ms_abs (the ideal forge wall-clock per block = anchor + slot×1s), coherent
# with the heartbeat timestamps: three preview blocks ~20 s apart, fra leader + iad/gru laggards.
mk_block_forge <- function(blk, slot, forge_ms, base_ms, regions, deltas, vias) {
  ord <- order(deltas); regions <- regions[ord]; deltas <- deltas[ord]; vias <- vias[ord]
  gaps <- diff(deltas); slowest <- if (length(gaps)) max(gaps) else 0
  data.frame(net = "preview", block_no = blk, slot = slot, hash = sprintf("%08x", blk),
             region = regions, machine = sprintf("%smachine0", regions), via = vias,
             arrival_ms_abs = base_ms + deltas, delta_ms = deltas,
             is_leader = ifelse(deltas == 0, "true", "false"),
             slowest_hop_ms = slowest, spread_ms = max(deltas),
             forge_ms_abs = forge_ms, stringsAsFactors = FALSE)
}
arr <- do.call(rbind, lapply(0:2, function(k)
  mk_block_forge(50000 + k, 1000000 + k * 20, T0 + k * 20000, T0 + k * 20000,
                 c("fra", "iad", "gru"), c(0, 300, 900), c("pull", "push", "swarm-hdr"))))
write.csv(arr, p("wf2.csv"), row.names = FALSE)

# Heartbeat CSV covering ALL 6 regions (fra/iad/sjc/sin/nrt/gru), 3 ticks each; gru lags 1 block.
mk_hb <- function(region, blks, lag = 0) {
  ticks <- 0:(length(blks) - 1)
  data.frame(net = "preview", region = region, machine = sprintf("%smachine0", region),
             ts_ms = T0 + ticks * 15000,
             iso_ts = format(as.POSIXct((T0 + ticks * 15000) / 1000, origin = "1970-01-01", tz = "UTC"),
                             "%Y-%m-%dT%H:%M:%SZ"),
             blk = blks - lag, slot = 1000000 + ticks * 15, stringsAsFactors = FALSE)
}
base_blks <- c(50000, 50001, 50002)
hb <- do.call(rbind, c(
  lapply(c("fra", "iad", "sjc", "sin", "nrt"), function(r) mk_hb(r, base_blks)),
  list(mk_hb("gru", base_blks, lag = 1))))                # gru trails by 1 block every tick
stopifnot(all(HB_COLS %in% names(hb)))
write.csv(hb, p("wf2-hb.csv"), row.names = FALSE)         # the DERIVED companion path (<csv>-hb.csv)

r2 <- run(c(p("wf2.csv"), p("out2.pdf")))                 # hb auto-discovered next to the arrival CSV
check("heartbeat: renders, exit 0", r2$status == 0L)
check("heartbeat: non-empty PDF written", nonempty_pdf(p("out2.pdf")))
# The whole point of #180: Panel B covers ALL 6 heartbeat regions, even though arrivals sampled 3.
check("heartbeat: marker reports 3 arrival- but 6 HEARTBEAT-region(s)",
      has(r2$text, "net preview: 3 block(s), 3 arrival-region(s), 6 heartbeat-region(s)"))

# Same arrival CSV but with NO forge_ms_abs column (older emitter): Panel B still renders from the
# heartbeats, just without the reference line — no crash.
arr_noforge <- arr[, setdiff(names(arr), "forge_ms_abs")]
write.csv(arr_noforge, p("wf2b.csv"), row.names = FALSE)
write.csv(hb, p("wf2b-hb.csv"), row.names = FALSE)
r2b <- run(c(p("wf2b.csv"), p("out2b.pdf")))
check("heartbeat w/o forge_ms_abs: renders, exit 0 (no reference line, no crash)", r2b$status == 0L)
check("heartbeat w/o forge_ms_abs: non-empty PDF", nonempty_pdf(p("out2b.pdf")))
check("heartbeat w/o forge_ms_abs: still all 6 heartbeat-region(s)",
      has(r2b$text, "3 arrival-region(s), 6 heartbeat-region(s)"))

# ══════════════════════════════════════════════════════════════════════════════
# (b) EMPTY — header-only CSV + a missing file both render the empty-safe PDF
# ══════════════════════════════════════════════════════════════════════════════
cat("(b) EMPTY — header-only + missing file → empty-but-valid PDF:\n")

writeLines(paste(CSV_COLS, collapse = ","), p("empty.csv"))    # header only, no rows
r_hdr <- run(c(p("empty.csv"), p("out-empty.pdf")))
check("header-only: renders, exit 0", r_hdr$status == 0L)
check("header-only: non-empty PDF written", nonempty_pdf(p("out-empty.pdf")))
check("header-only: carries the phase-2 note", has(r_hdr$text, "no arrival data"))
check("header-only: names the deploy step", has(r_hdr$text, "deploy the relay arrival-emit (phase 2)"))

r_miss <- run(c(p("does-not-exist.csv"), p("out-missing.pdf")))
check("missing file: renders, exit 0", r_miss$status == 0L)
check("missing file: non-empty PDF written", nonempty_pdf(p("out-missing.pdf")))
check("missing file: carries the phase-2 note", has(r_miss$text, "no arrival data"))

# ── (b2) HEARTBEAT-ONLY — arrivals empty but heartbeats present ⇒ still render (Panel B), NOT empty ──
cat("(b2) HEARTBEAT-ONLY — header-only arrival CSV + a heartbeat CSV → renders Panel B:\n")
writeLines(paste(CSV_COLS, collapse = ","), p("empty2.csv"))   # header-only arrivals
write.csv(hb, p("hb-only.csv"), row.names = FALSE)             # but a full 6-region heartbeat CSV
# 3rd CLI arg overrides the derived companion path — points the renderer at the heartbeat CSV.
r_hbonly <- run(c(p("empty2.csv"), p("out-hbonly.pdf"), p("hb-only.csv")))
check("hb-only: renders, exit 0", r_hbonly$status == 0L)
check("hb-only: non-empty PDF written", nonempty_pdf(p("out-hbonly.pdf")))
check("hb-only: does NOT fall through to the empty note", !has(r_hbonly$text, "no arrival data"))
check("hb-only: marker reports 0 arrival- but 6 heartbeat-region(s)",
      has(r_hbonly$text, "net preview: 0 block(s), 0 arrival-region(s), 6 heartbeat-region(s)"))

# ══════════════════════════════════════════════════════════════════════════════
# (c) SCHEMA-OPTIONAL-SAFE — an older CSV missing `via` + `slowest_hop_ms` still plots
# ══════════════════════════════════════════════════════════════════════════════
cat("(c) SCHEMA-OPTIONAL-SAFE — CSV missing via + slowest_hop_ms columns:\n")

old <- wf[wf$net == "preview", setdiff(CSV_COLS, c("via", "slowest_hop_ms"))]
write.csv(old, p("old.csv"), row.names = FALSE)
r_old <- run(c(p("old.csv"), p("out-old.pdf")))
check("old CSV: renders, exit 0", r_old$status == 0L)
check("old CSV: non-empty PDF written", nonempty_pdf(p("out-old.pdf")))
check("old CSV: preview section still rendered", has(r_old$text, "rendered 1 net section(s): preview"))
# With no `via`, every hop's feed is 'unknown' — the split degrades gracefully (0 direct, 0 swarm).
check("old CSV: missing via → unknown feed (0/0), no crash", has(r_old$text, "direct/anycast=0 swarm=0"))
# With no slowest_hop_ms column the per-net marker reports '?' rather than erroring.
check("old CSV: missing slowest_hop_ms → '?'", has(r_old$text, "max slowest-hop ? ms"))

# ── summary ─────────────────────────────────────────────────────────────────────
if (fails == 0L) {
  cat("\nrelay-wavefront-plot-test: ALL CHECKS PASSED\n"); quit(status = 0)
} else {
  cat(sprintf("\nrelay-wavefront-plot-test: %d CHECK(S) FAILED\n", fails))
  cat("---- last populated output ----\n", r$text, "\n", sep = "")
  quit(status = 1)
}
