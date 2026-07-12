#!/usr/bin/env Rscript
# ─────────────────────────────────────────────────────────────────────────────
# forge-aggregate.R — one PDF across ALL networks, a COLUMN per network.
#
# Data-driven: a network is included ONLY if its forge-metrics-<net>.csv exists
# (so leios is skipped until it forges; it slots in as a third column the moment
# its CSV appears — no code change). Layout (patchwork, shared legends collected
# per row):
#   Row 1 — the forge TIMELINE (landing log) per network, side by side, ONE shared
#           on-chain / propagation legend; the column header names the network and
#           carries that network's landed-rate headline + ggplot sparkline.
#   Row 1b — the DIRECT/RELAY diffusion attribution per network (relay-vs-direct share
#           of landed blocks — the same panel the single-network sheet carries, Package
#           D / #88), side by side, ONE shared "diffusion path" legend. A network with no
#           relay_* CSV columns renders a graceful note.
#   Row 2 — the recency-weighted mean-time-per-stage as ONE cross-network GRID
#           (rows = the seven stages in fixed execution order, columns = networks,
#           each cell a horizontal bar on a SHARED x-scale) so a stage reads straight
#           across networks. Uses the shared stage colours; the Row-3 bar carries the
#           single shared stage legend.
#   Row 3 — a SINGLE cross-network 100% stacked bar (one bar per network, segmented
#           by stage) so you can read straight across where each network spends its
#           forge time — this ONE chart replaces per-network pies (easier to
#           contrast). Its own shared stage legend.
#
# Usage:
#   Rscript scripts/forge-aggregate.R [out.pdf] [net|metrics.csv ...]
#     • no network args      → auto-discover every forge-metrics-*.csv in the CSV dir
#     • bare names (preview) → resolved under the CSV dir
#     • explicit CSV paths   → used as-is (network label taken from the filename)
#   FORGE_CSV_DIR overrides the CSV dir (default: <repo>/reports/forge-csv).
#
# The plot construction is the SAME per-network library the single-network figure
# uses (scripts/forge-plots.R) — this script only lays the columns out. PDFs are
# LOCAL artifacts (never pushed to the producer), same convention as forge-metrics.R.
# ─────────────────────────────────────────────────────────────────────────────

suppressPackageStartupMessages({
  library(ggplot2)
  library(dplyr)
  library(tidyr)
  library(scales)
  library(patchwork)
})

.this <- sub("^--file=", "", grep("^--file=", commandArgs(FALSE), value = TRUE))
.dir  <- if (length(.this)) dirname(normalizePath(.this)) else "scripts"
repo_root <- normalizePath(file.path(.dir, ".."))
source(file.path(.dir, "forge-plots.R"))

csv_dir <- Sys.getenv("FORGE_CSV_DIR", unset = file.path(repo_root, "reports", "forge-csv"))

# ── arg parsing: optional out.pdf (detected by the .pdf suffix), then networks ──
args <- commandArgs(trailingOnly = TRUE)
out <- file.path(repo_root, "reports", "bean-forge-aggregate.pdf")
if (length(args) >= 1 && grepl("\\.pdf$", args[[1]], ignore.case = TRUE)) {
  out <- args[[1]]; args <- args[-1]
}

# Resolve each token to a metrics-CSV path: an existing forge-metrics* file is used
# as-is; otherwise the token is a bare network name looked up under the CSV dir.
resolve_metrics <- function(tok) {
  if (file.exists(tok) && grepl("forge-metrics", basename(tok))) return(normalizePath(tok))
  cand <- file.path(csv_dir, sprintf("forge-metrics-%s.csv", tok))
  if (file.exists(cand)) return(normalizePath(cand))
  NA_character_
}
label_of <- function(metrics_path) sub("^forge-metrics-", "", sub("\\.csv$", "", basename(metrics_path)))

# Ordering the columns: prefer the canonical network order, then anything else A→Z.
canonical_order <- c("mainnet", "preview", "preprod", "leios")
order_nets <- function(labels) {
  known <- canonical_order[canonical_order %in% labels]
  rest  <- sort(setdiff(labels, canonical_order))
  c(known, rest)
}

if (length(args) == 0) {
  # auto-discover every forge-metrics-*.csv in the CSV dir
  found <- list.files(csv_dir, pattern = "^forge-metrics-.*\\.csv$", full.names = TRUE)
  metrics_paths <- normalizePath(found)
  labels <- vapply(metrics_paths, label_of, character(1))
} else {
  resolved <- vapply(args, resolve_metrics, character(1))
  missing <- args[is.na(resolved)]
  if (length(missing) > 0) {
    cat(sprintf("forge-aggregate: skipping (no forge-metrics CSV): %s\n", paste(missing, collapse = ", ")))
  }
  metrics_paths <- resolved[!is.na(resolved)]
  labels <- vapply(metrics_paths, label_of, character(1))
}

if (length(metrics_paths) == 0) {
  stop(sprintf("forge-aggregate: no forge-metrics-*.csv found (looked in %s). Nothing to render.", csv_dir))
}

# de-dup + canonical column order
keep <- !duplicated(labels)
metrics_paths <- metrics_paths[keep]; labels <- labels[keep]
ord_lab <- order_nets(labels)
idx <- match(ord_lab, labels)
metrics_paths <- metrics_paths[idx]; labels <- ord_lab

cat(sprintf("forge-aggregate: %d network(s) → %s\n", length(labels), paste(labels, collapse = ", ")))

# ── prepare each network (quiet) + build its per-column plots ─────────────────
# Row 1 is per-network (pA_list); Row 2 is ONE cross-network grid built AFTER the loop from
# `prepared`, so there is no per-network Row-2 panel list any more (CHANGE 1).
prepared <- list(); pA_list <- list(); pShare_list <- list()
for (i in seq_along(metrics_paths)) {
  m <- metrics_paths[[i]]; net <- labels[[i]]
  P <- forge_prepare(m, verbose = FALSE)      # diffusion/outcomes/restarts derived from m's siblings
  prepared[[i]] <- P
  # Column header = the network name; the landed-rate headline rides as the subtitle.
  sub_a <- if (nrow(P$ord) < nrow(P$ord_all)) {
    sprintf("%s   ·   recent %d of %d", P$land_rate, nrow(P$ord), nrow(P$ord_all))
  } else {
    P$land_rate
  }
  # FIX 2: only the FIRST column carries the on-chain fate legend; patchwork's guides="collect" does
  # not reliably dedup N identical "on-chain" legends (it left 2 copies for 3 nets), so we emit it once
  # here and suppress it on the other columns. That single legend (drop=FALSE, all levels) still covers
  # every network's outcomes.
  pA <- forge_timeline_plot(P, title = net, subtitle = sub_a, legends = TRUE, onchain_legend = (i == 1))
  # Inline the sparkline on the TITLE line, immediately to the RIGHT of the network name (the column
  # header is the short network name, e.g. "preview"/"preprod" — both 7 chars, so a FIXED left offset
  # just past the name works across columns). align="full" measures the fractions against the WHOLE
  # column (title + subtitle + panel), so the y-band can hug the very top TITLE line; the x-band starts
  # just after the name — reading "preview <sparkline>" at one line-height. Tuned by rendering.
  pA_list[[i]] <- forge_attach_sparkline(
    pA, forge_sparkline_plot(P),
    left = 0.28, bottom = 0.976, right = 0.46, top = 0.996, align = "full")
  # Direct/relay diffusion attribution — the SAME per-network panel the single-network sheet carries
  # (relay-vs-direct share of landed blocks, Package D / #88). Self-contained per network (its own
  # title + "diffusion path" legend); a network without relay_* CSV columns (pre-A1 / no landed
  # forges) renders a graceful note instead, so leios slots in cleanly the moment it has data.
  pShare_list[[i]] <- forge_relay_share_plot(P)
  cat(sprintf("  %-8s %4d forge(s) from %s\n", net, P$n_forges, basename(m)))
}

# ── compose: 3 rows. Row 1 collects its own on-chain/propagation legend; Rows 2 + 3 SHARE a SINGLE
# stage legend — only the Row-3 share bar emits it (Row-2 panels carry none), so exactly ONE stage
# legend is drawn, at the bottom, serving both rows (deterministic — no fuzzy legend merging). ─────
row1 <- wrap_plots(pA_list, nrow = 1, guides = "collect") & theme(legend.position = "bottom")
# Direct/relay diffusion row: the per-network relay-share panels side by side, ONE shared "diffusion
# path" legend collected to the bottom (guides="collect"), mirroring Row 1's timeline layout. Sits
# directly under the timelines so the per-network panels (WHEN a block landed · HOW it diffused) read
# together, above the cross-network stage-timing analysis.
rowShare <- wrap_plots(pShare_list, nrow = 1, guides = "collect") & theme(legend.position = "bottom")
# CHANGE 1: Row 2 is ONE cross-network mean-time grid (rows = stages in fixed order, cols = networks,
# shared LOG x-scale), replacing the per-network side-by-side ranked bars. Legend-free (Row 3 owns it).
# FIX 4: it uses the finer body+KES sub-stage rows when every network has stage-detail (13 rows) and
# the coarse 7 stages otherwise — grid_rows tells us which, so we can size the (now COMPACT, FIX 1)
# fine grid. The "mean-time grid:" console marker is emitted BY forge_stage_grid_plot (fine vs coarse).
grid_rows <- forge_stage_grid_rows(prepared)
row2 <- forge_stage_grid_plot(prepared, labels)
row3 <- forge_stage_share_bar(prepared, labels)      # single full-width bar; carries the shared legend

cap <- sprintf("cardano-bean · forge analytics · networks: %s · generated %s",
               paste(labels, collapse = ", "), format(Sys.time(), "%Y-%m-%d %H:%M"))

anno <- plot_annotation(
  title = "cardano-bean forge analytics — per-network",
  caption = cap,
  theme = theme(plot.title = element_text(face = "bold", size = 15),
                plot.caption = element_text(colour = "grey50")))

# WP1: a small run-provenance block above the timelines, ONE line per network that has a
# forge-run-<net>.csv (bundle/major/era/leios_produce/veto). When NO network has provenance the
# composition is exactly row1/row2/row3 as before — the old-CSV figure is unchanged.
provRow <- forge_provenance_plot(lapply(prepared, function(P) P$provenance), labels)
# Row 2 (the mean-time GRID). FIX 1 (compaction): the grid was over-tall — the per-cell y-range now
# hugs the thin bars (forge_stage_grid_plot Y_LO/Y_HI), so the row share is brought WELL DOWN from the
# earlier ~2.0 bump to a compact 1.1, packing the 13 rows densely. FIX 4: the fine body+KES split adds
# rows (7 → 13), so we still scale the share up a LITTLE per extra row (0.05, was 0.12) so the taller
# fine grid isn't squished — but far less aggressively than before.
row2_h <- 1.1 + 0.05 * max(0, grid_rows - 7L)
cat(sprintf("row-2 grid height alloc=%.2f (baseline 2.00) · %d rows · compact\n", row2_h, grid_rows))
# The direct/relay diffusion row sits between the timelines (row1) and the cross-network stage
# analysis (row2/row3); ~1.6 gives its per-network line charts + the shared bottom legend room.
share_h <- 1.6
if (!is.null(provRow)) {
  fig <- provRow / row1 / rowShare / row2 / row3 +
    plot_layout(heights = c(0.5, 3.0, share_h, row2_h, 0.65)) + anno
} else {
  fig <- row1 / rowShare / row2 / row3 +
    plot_layout(heights = c(3.0, share_h, row2_h, 0.65)) + anno
}

# ── save (PDF + PNG, LOCAL only) ──────────────────────────────────────────────
n_net <- length(labels)
max_rows <- max(vapply(prepared, function(P) nrow(P$ord), integer(1)))
PAGE_W <- max(12, 8.6 * n_net)                       # ~one column-width per network
# FIX 1 (compaction): the grid is now dense, so the per-extra-row page term is small (0.12, was 0.30) —
# just enough headroom for the fine 13-row body+KES split without re-inflating the page.
PAGE_H <- max(18, 0.18 * max_rows + 14.5 + 0.12 * max(0, grid_rows - 7L))  # +3.5 for the direct/relay row
png_out <- sub("\\.pdf$", ".png", out)
dir.create(dirname(out), showWarnings = FALSE, recursive = TRUE)
ggsave(out, fig, width = PAGE_W, height = PAGE_H, device = forge_pdf_device(), limitsize = FALSE)
forge_save_png(png_out, fig, width = PAGE_W, height = PAGE_H, limitsize = FALSE)
cat(sprintf("\nwrote %s and %s\n", out, png_out))
