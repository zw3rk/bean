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
check("populated: preview per-net marker (2 blocks, 3 regions)", has(r$text, "net preview: 2 block(s), 3 region(s)"))
check("populated: leios per-net marker (7 blocks, 4 regions)", has(r$text, "net leios: 7 block(s), 4 region(s)"))
# The direct/anycast-fed vs swarm-fed feed split is derived from `via` and surfaces in the marker.
check("populated: leios feed split reported (Panel C signal)", has(r$text, "hops direct/anycast="))
check("populated: leios slowest hop surfaced", has(r$text, "max slowest-hop"))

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
