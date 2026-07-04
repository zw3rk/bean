#!/usr/bin/env Rscript
# ─────────────────────────────────────────────────────────────────────────────
# forge-metrics.R — visualize cardano-bean's per-forge timing AND propagation for
# ONE network. Reads forge-metrics.csv (one row per forged block, written by
# ProducerService) + forge-diffusion.csv (forge→network propagation) and produces
# a figure answering two questions on ONE timeline: "where does the slot→bytes
# time go?" and "did the block then propagate and survive on-chain?".
#
#   Panel A — the merged timeline: one row per forged block on a LOGARITHMIC ms
#             axis. Each row is the stacked stage decomposition flowing into a
#             dotted propagation line with a "*" at each peer pull; a coloured chip
#             in the left lane carries the on-chain fate (landed / VRF-lost /
#             prop-lost / orphaned). A small ggplot SPARKLINE of the rolling
#             landed-% is inset near the landed-rate headline (Task 1 — the unicode
#             ▁▂▃ sparkline is kept for the console, but the PDF gets a real geom).
#   Right column — recency-weighted mean time per stage, the share donut, and the
#             relay-share-of-landed trend (Package D).
#
# The per-network plot construction lives in scripts/forge-plots.R (shared with
# scripts/forge-aggregate.R, which lays out one column per network in one PDF).
#
# Usage:
#   Rscript scripts/forge-metrics.R [forge-metrics.csv] [out.pdf] [forge-diffusion.csv] [forge-outcomes.csv] [forge-restarts.csv]
#
# Dependencies (install once):
#   install.packages(c("ggplot2", "dplyr", "tidyr", "scales", "patchwork"))
# ─────────────────────────────────────────────────────────────────────────────

suppressPackageStartupMessages({
  library(ggplot2)
  library(dplyr)
  library(tidyr)
  library(scales)
})

# Locate + source the shared plot library (relative to THIS script).
.this <- sub("^--file=", "", grep("^--file=", commandArgs(FALSE), value = TRUE))
.dir  <- if (length(.this)) dirname(normalizePath(.this)) else "scripts"
source(file.path(.dir, "forge-plots.R"))

args <- commandArgs(trailingOnly = TRUE)
csv  <- if (length(args) >= 1) args[[1]] else "forge-metrics.csv"
out  <- if (length(args) >= 2) args[[2]] else "forge-metrics.pdf"
dcsv <- if (length(args) >= 3) args[[3]] else sub("forge-metrics", "forge-diffusion", csv)
ocsv <- if (length(args) >= 4) args[[4]] else sub("forge-metrics", "forge-outcomes", csv)
rcsv <- if (length(args) >= 5) args[[5]] else sub("forge-metrics", "forge-restarts", csv)

# Read + compute everything (prints the console summaries the golden test asserts).
P <- forge_prepare(csv, dcsv = dcsv, ocsv = ocsv, rcsv = rcsv, verbose = TRUE)

# Panel A: windowed timeline, with the landed-rate headline as the subtitle (note when windowed)
# and the ggplot sparkline inset near it.
sub_a <- if (nrow(P$ord) < nrow(P$ord_all)) {
  sprintf("%s   ·   timeline: most recent %d of %d forges", P$land_rate, nrow(P$ord), nrow(P$ord_all))
} else {
  P$land_rate
}
pA <- forge_timeline_plot(
  P, title = "cardano-bean forge timeline: slot start → bytes → propagation → fate",
  subtitle = sub_a, legends = TRUE)
pA <- forge_attach_sparkline(pA, forge_sparkline_plot(P))

pB     <- forge_stage_means_plot(P)                 # stage identity stays in the donut (legend off)
pPie   <- forge_donut_plot(P)
pShare <- forge_relay_share_plot(P)
# WP1: a compact run-provenance block, ONLY when forge-run-<net>.csv is present (else NULL — the
# right column is composed exactly as before). Placed above the stage/donut/share stack, outside
# the dense timeline.
pProv  <- forge_provenance_plot(list(P$provenance), P$net_label)

cap <- sprintf("cardano-bean · forge-metrics.csv · n=%d · generated %s",
               P$n_forges, format(Sys.time(), "%Y-%m-%d %H:%M"))
if (!is.null(P$running_version)) cap <- paste0(cap, " · v", P$running_version)

# ── compose + save (PDF is vector/pretty; also a PNG for quick viewing) ───────
png_out <- sub("\\.pdf$", ".png", out)
cap_theme <- theme(plot.caption = element_text(colour = "grey50"))
# Landscape: the windowed timeline (Panel A) on the LEFT, the full-history stage means over the
# donut over the relay-share trend on the RIGHT. Page height grows gently with the timeline window.
PAGE_W <- 17
PAGE_H <- max(8.5, 0.2 * nrow(P$ord) + 3.0)
if (requireNamespace("patchwork", quietly = TRUE)) {
  library(patchwork)
  # Right column: ranked stage-mean bars over the share donut over the relay-share-of-landed trend.
  # wrap_elements isolates it so its inner grid does not pull Panel A's width. When provenance is
  # present it rides at the TOP of the column (a thin metadata strip); absent ⇒ column is as before.
  rightCol <- if (!is.null(pProv)) {
    pProv / pB / pPie / pShare + plot_layout(heights = c(0.4, 1, 1.35, 1.1))
  } else {
    pB / pPie / pShare + plot_layout(heights = c(1, 1.35, 1.1))
  }
  fig <- pA | wrap_elements(rightCol)
  fig <- fig + plot_layout(widths = c(1.7, 1)) + plot_annotation(caption = cap, theme = cap_theme)
  ggsave(out, fig, width = PAGE_W, height = PAGE_H, device = forge_pdf_device(), limitsize = FALSE)
  forge_save_png(png_out, fig, width = PAGE_W, height = PAGE_H, limitsize = FALSE)
} else {
  message("patchwork not installed — writing a multi-page PDF instead.")
  pdf_dev <- forge_pdf_device()
  pdf_dev(out, width = PAGE_W, height = PAGE_H)
  print(pA + labs(caption = cap)); print(pB); print(pPie); print(pShare)
  dev.off()
  forge_save_png(png_out, pB, width = PAGE_W, height = PAGE_H)
}
cat(sprintf("\nwrote %s and %s\n", out, png_out))
