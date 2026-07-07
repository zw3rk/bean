#!/usr/bin/env Rscript
# ─────────────────────────────────────────────────────────────────────────────
# relay-wavefront-plot.R — the VISUAL half of the tip-diffusion wavefront
# (TW-1b / task #174). It reads the aligned wavefront CSV emitted by
# `TipWavefrontMain --csv` (one row per block × region — see TipWavefront.CSV_HEADER)
# and renders, PER NETWORK (preview / preprod / leios), how a tip DIFFUSES through
# the 6-region fly relay swarm (fra / iad / sjc / sin / nrt / gru):
#
#   Panel A — THE WAVEFRONT: one row per recent block; each region's arrival plotted
#             at x = Δms behind the FIRST-arriving (leader) region. The propagation
#             front spreads left→right — the leader sits at 0, laggards trail, a slow
#             hop is a visible gap. Coloured by region.
#   Panel B — CONVERGENCE over time: tip block-height per region vs wall-clock (one
#             line per region). A region stuck behind fleet-max (e.g. the live leios
#             44-block lag) pulls away as a line dropping below the leaders.
#   Panel C — per-region SLOWNESS: the distribution of arrival Δ per region (which
#             region is the consistent slow hop), split by whether the hop was
#             direct/anycast-fed (via=pull) or swarm-fed (push / swarm-hdr / reanchor).
#
# LOCAL render only — this is driven by `make relay-wavefront-pdf` on the dev box
# (nix R via the rWrapper shell), NEVER on the 256 MB fly relay machines, exactly
# like the forge PDFs (scripts/forge-metrics.R + scripts/regen-forge-pdfs.sh).
#
# OPTIONAL-SAFE: a missing / empty / header-only CSV (the relay arrival-emit is not
# deployed until phase 2) renders a valid, non-empty PDF carrying a note — never a
# crash. The CSV schema is tolerant: a column the renderer wants but the CSV lacks
# (an older emitter) degrades gracefully rather than erroring.
#
# Usage:
#   Rscript scripts/relay-wavefront-plot.R [wavefront.csv] [out.pdf]
# ─────────────────────────────────────────────────────────────────────────────

suppressPackageStartupMessages({
  library(ggplot2)
  library(dplyr)
  library(tidyr)
  library(scales)
})
have_patchwork <- requireNamespace("patchwork", quietly = TRUE)
if (have_patchwork) suppressPackageStartupMessages(library(patchwork))

args <- commandArgs(trailingOnly = TRUE)
csv  <- if (length(args) >= 1) args[[1]] else "reports/relay-wavefront/bean-relay-wavefront.csv"
out  <- if (length(args) >= 2) args[[2]] else "reports/bean-relay-wavefront.pdf"

# ── the swarm's networks + regions, in a fixed order (so panels read consistently) ──
net_order    <- c("preview", "preprod", "leios")
region_order <- c("fra", "iad", "sjc", "sin", "nrt", "gru")
# Okabe–Ito colourblind-safe palette, one hue per swarm region; anything else → grey.
region_colors <- c(fra = "#E69F00", iad = "#56B4E9", sjc = "#009E73",
                   sin = "#F0E442", nrt = "#0072B2", gru = "#D55E00")
OTHER_COLOR <- "#999999"
# Feed classes (Panel C): the leader/anycast-fed hop (pull, straight off the upstream) vs a
# swarm-fed hop (a sibling relay pushed/gossiped it). Shape encodes the feed; colour stays region.
feed_shapes <- c("direct/anycast-fed" = 16, "swarm-fed" = 17, "unknown" = 4)

# ── device helpers (mirror forge-plots.R: cairo when available, else base) ────────
has_cairo <- isTRUE(capabilities("cairo"))
# save_pdf: cairo_pdf (nicer AA/fonts) when available, else let ggsave INFER the base pdf device from
# the .pdf extension. We must NOT pass the bare `grDevices::pdf` function to ggsave(device=): its arg
# is `file`, not the `filename` ggsave forwards, so it falls back to its default and litters an
# Rplots.pdf in the CWD. Letting ggsave infer maps the path correctly and leaves no stray file.
save_pdf <- function(file, plot, ...) {
  if (has_cairo) ggsave(file, plot, ..., device = grDevices::cairo_pdf)
  else ggsave(file, plot, ...)
}
# The device FUNCTION for the (patchwork-absent) direct multi-page fallback, where we call it with an
# explicit file argument — so the base pdf is safe there.
pdf_dev_fn <- if (has_cairo) grDevices::cairo_pdf else grDevices::pdf
save_png <- function(file, plot, ...) {
  tryCatch(
    if (has_cairo) ggsave(file, plot, ..., dpi = 150, bg = "white", device = "png", type = "cairo")
    else ggsave(file, plot, ..., dpi = 150, bg = "white"),
    error = function(e) invisible(NULL))  # a PNG hiccup must never fail the PDF render
}

# A per-net region palette covering every region actually present (known → Okabe-Ito, else grey).
mk_region_pal <- function(regs) {
  regs <- unique(as.character(regs))
  pal <- setNames(rep(OTHER_COLOR, length(regs)), regs)
  known <- intersect(regs, names(region_colors))
  pal[known] <- region_colors[known]
  pal
}

# Tolerant column read: a column the CSV lacks yields `default` (schema-optional-safe).
col_or <- function(d, name, default) if (name %in% names(d)) d[[name]] else rep(default, nrow(d))

theme_wavefront <- function() {
  theme_minimal(base_size = 11) +
    theme(panel.grid.minor = element_blank(),
          plot.title = element_text(face = "bold", size = 11),
          plot.subtitle = element_text(colour = "grey40", size = 9),
          legend.position = "right")
}

# ── empty-but-VALID PDF (no arrival data yet) ────────────────────────────────────
render_empty <- function(out, note) {
  dir.create(dirname(out), showWarnings = FALSE, recursive = TRUE)
  g <- ggplot() +
    annotate("text", x = 0, y = 0.15, label = "bean relay tip-diffusion wavefront",
             size = 6, fontface = "bold", colour = "grey20") +
    annotate("text", x = 0, y = -0.15, label = note, size = 4, colour = "grey45") +
    scale_x_continuous(limits = c(-1, 1)) + scale_y_continuous(limits = c(-1, 1)) +
    theme_void()
  save_pdf(out, g, width = 11, height = 6)
  save_png(sub("\\.pdf$", ".png", out), g, width = 11, height = 6)
  cat(sprintf("wavefront: no arrival data - wrote empty-but-valid PDF %s (%s)\n", out, note))
}

# ── read + normalise the CSV (NULL ⇒ take the empty-safe path) ────────────────────
read_wavefront <- function(path) {
  if (!file.exists(path)) return(NULL)
  # Robustness: the collector runs the Java aggregator under `nix develop -c`, whose shellHook echoes
  # a one-line banner to stdout ahead of the CSV. Skip any leading lines before the real header so a
  # banner (or other pre-header noise) never mis-parses the columns.
  lines <- tryCatch(readLines(path, warn = FALSE), error = function(e) character(0))
  # Match the header whether it is unquoted (the Java aggregator's output) or quoted (R's write.csv,
  # `"net","block_no",…`), and never a data row (which starts with the net VALUE, e.g. `preview,`).
  hdr <- which(grepl('^"?net"?,\\s*"?block_no', lines))
  if (length(hdr) == 0) return(NULL)
  d <- tryCatch(read.csv(text = paste(lines[hdr[1]:length(lines)], collapse = "\n"),
                         stringsAsFactors = FALSE),
                error = function(e) NULL)
  if (is.null(d) || nrow(d) == 0 || !("net" %in% names(d)) || !("block_no" %in% names(d))) return(NULL)
  d$net       <- as.character(d$net)
  d$region    <- as.character(col_or(d, "region", "?"))
  d$block_no  <- suppressWarnings(as.numeric(d$block_no))
  d$delta_ms  <- suppressWarnings(as.numeric(col_or(d, "delta_ms", 0)))
  d$arrival_ms_abs <- suppressWarnings(as.numeric(col_or(d, "arrival_ms_abs", NA)))
  d$slowest_hop_ms <- suppressWarnings(as.numeric(col_or(d, "slowest_hop_ms", NA)))
  il <- tolower(trimws(as.character(col_or(d, "is_leader", "false"))))
  d$is_leader <- il %in% c("true", "t", "1")
  via <- tolower(trimws(as.character(col_or(d, "via", "unknown"))))
  d$feed <- ifelse(via == "pull", "direct/anycast-fed",
             ifelse(via %in% c("", "unknown", "?"), "unknown", "swarm-fed"))
  d <- d[is.finite(d$block_no), , drop = FALSE]
  if (nrow(d) == 0) return(NULL)
  d
}

# ── Panel A — the wavefront: region arrivals along x = Δms, one row per recent block ──
RECENT_BLOCKS <- 25L
panel_wavefront <- function(dn, pal) {
  blocks <- sort(unique(dn$block_no))
  keep <- tail(blocks, RECENT_BLOCKS)
  d <- dn[dn$block_no %in% keep, , drop = FALSE]
  d$blk <- factor(d$block_no, levels = keep)          # oldest at bottom, newest at top
  # Per-block spread segment (leader 0 → slowest arrival) so the eye reads the front width.
  seg <- d %>% group_by(blk) %>% summarise(xmax = max(delta_ms, na.rm = TRUE), .groups = "drop")
  ggplot(d, aes(x = delta_ms, y = blk)) +
    geom_segment(data = seg, aes(x = 0, xend = xmax, y = blk, yend = blk),
                 inherit.aes = FALSE, colour = "grey80", linewidth = 0.5) +
    geom_point(aes(colour = region, shape = is_leader, size = is_leader)) +
    scale_shape_manual(values = c(`TRUE` = 18, `FALSE` = 16), guide = "none") +
    scale_size_manual(values = c(`TRUE` = 3.2, `FALSE` = 2.2), guide = "none") +
    scale_colour_manual(values = pal, name = "region") +
    labs(title = "Panel A - diffusion wavefront (ms behind the leader region)",
         subtitle = "leader (diamond) at 0; each region's arrival trails right - a slow hop is a visible gap",
         x = "arrival delta (ms) behind the first region", y = "block") +
    theme_wavefront()
}

# ── Panel B — convergence: block-height per region vs wall-clock (a laggard pulls away) ──
panel_convergence <- function(dn, pal) {
  if (all(is.na(dn$arrival_ms_abs))) {
    return(ggplot() + annotate("text", x = 0, y = 0, label = "no arrival timestamps", colour = "grey50") +
             theme_void() + labs(title = "Panel B - convergence over time"))
  }
  d <- dn[is.finite(dn$arrival_ms_abs), , drop = FALSE]
  t0 <- min(d$arrival_ms_abs, na.rm = TRUE)
  d$t_s <- (d$arrival_ms_abs - t0) / 1000                     # seconds since the first observation
  d <- d %>% arrange(region, t_s)
  ggplot(d, aes(x = t_s, y = block_no, colour = region, group = region)) +
    geom_line(linewidth = 0.6) + geom_point(size = 1.6) +
    scale_colour_manual(values = pal, name = "region") +
    labs(title = "Panel B - convergence: tip height per region over time",
         subtitle = "a region trailing fleet-max pulls away below the leaders (SW-1 should keep them converged)",
         x = "seconds since first observation", y = "tip block-height") +
    theme_wavefront()
}

# ── Panel C — per-region slowness: Δ distribution per region, split by feed class ──
panel_slowness <- function(dn, pal) {
  d <- dn[!dn$is_leader, , drop = FALSE]            # the leader is 0 by construction — drop it
  if (nrow(d) == 0) {
    return(ggplot() + annotate("text", x = 0, y = 0, label = "single-region - no hops to rank", colour = "grey50") +
             theme_void() + labs(title = "Panel C - per-region slowness"))
  }
  d$region <- factor(d$region, levels = intersect(region_order, unique(d$region)))
  ggplot(d, aes(x = region, y = delta_ms)) +
    geom_boxplot(aes(fill = region), alpha = 0.35, outlier.shape = NA, colour = "grey40") +
    geom_jitter(aes(colour = region, shape = feed), width = 0.18, height = 0, size = 1.8, alpha = 0.9) +
    scale_fill_manual(values = pal, guide = "none") +
    scale_colour_manual(values = pal, name = "region") +
    scale_shape_manual(values = feed_shapes, name = "feed") +
    labs(title = "Panel C - per-region slowness (arrival delta distribution)",
         subtitle = "which region is the consistent slow hop; circle=direct/anycast-fed, triangle=swarm-fed",
         x = "region", y = "arrival delta (ms) behind leader") +
    theme_wavefront()
}

# ── compose one network's section (A on top, B | C below) ─────────────────────────
net_section <- function(dn, net) {
  pal <- mk_region_pal(dn$region)
  nblocks  <- length(unique(dn$block_no))
  nregions <- length(unique(dn$region))
  nfeed_direct <- sum(dn$feed == "direct/anycast-fed" & !dn$is_leader)
  nfeed_swarm  <- sum(dn$feed == "swarm-fed")
  slow <- if (all(is.na(dn$slowest_hop_ms))) NA else max(dn$slowest_hop_ms, na.rm = TRUE)
  cat(sprintf("net %s: %d block(s), %d region(s); hops direct/anycast=%d swarm=%d; max slowest-hop %s ms\n",
              net, nblocks, nregions, nfeed_direct, nfeed_swarm,
              if (is.na(slow)) "?" else format(slow)))
  pA <- panel_wavefront(dn, pal)
  pB <- panel_convergence(dn, pal)
  pC <- panel_slowness(dn, pal)
  title <- sprintf("%s - tip-diffusion wavefront across the relay swarm (%d block(s), %d region(s))",
                   net, nblocks, nregions)
  if (have_patchwork) {
    (pA / (pB | pC)) +
      plot_layout(heights = c(1.3, 1)) +
      plot_annotation(title = title,
                      theme = theme(plot.title = element_text(face = "bold", size = 13)))
  } else {
    list(pA + labs(caption = title), pB, pC)   # multi-page fallback
  }
}

# ══════════════════════════════════════════════════════════════════════════════
d <- read_wavefront(csv)
if (is.null(d)) {
  render_empty(out, "no arrival data - deploy the relay arrival-emit (phase 2)")
  quit(status = 0)
}

nets <- intersect(net_order, unique(d$net))
nets <- c(nets, setdiff(unique(d$net), nets))     # known nets first, then any extra, all rendered
dir.create(dirname(out), showWarnings = FALSE, recursive = TRUE)

sections <- lapply(nets, function(n) net_section(d[d$net == n, , drop = FALSE], n))
cat(sprintf("wavefront: rendered %d net section(s): %s\n", length(nets), paste(nets, collapse = " ")))

PAGE_W <- 15
PAGE_H_PER_NET <- 8.0
if (have_patchwork) {
  # ONE NET PER PAGE (multi-page PDF). A single tall stacked page (height = PAGE_H_PER_NET × nnets)
  # made PDF viewers fit-to-width and show only the TOP net, so all three nets looked like just one.
  # A multi-page PDF renders preview on page 1, preprod on page 2, leios on page 3; each net's section
  # is a self-contained patchwork (with its own title), so one print() per section = one page.
  dev <- pdf_dev_fn
  dev(out, width = PAGE_W, height = PAGE_H_PER_NET, onefile = TRUE)
  for (s in sections) print(s)
  dev.off()
  # PNG cannot be multi-page: keep the vertically-stacked single image for a one-glance all-nets view.
  stacked <- if (length(sections) == 1) sections[[1]] else wrap_plots(sections, ncol = 1)
  save_png(sub("\\.pdf$", ".png", out), stacked, width = PAGE_W,
           height = PAGE_H_PER_NET * length(sections), limitsize = FALSE)
} else {
  # patchwork absent: a plain multi-page PDF (one page per panel), still valid + non-empty.
  dev <- pdf_dev_fn
  dev(out, width = PAGE_W, height = PAGE_H_PER_NET, onefile = TRUE)
  for (s in sections) for (p in s) print(p)
  dev.off()
}
cat(sprintf("wrote %s\n", out))
