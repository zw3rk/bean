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
#             line per region). Built from the REGULAR 💓 heartbeat series (TW-1d /
#             #180 — a companion `<csv>-hb.csv` written by `--hb-csv`), which covers
#             ALL 6 relay machines every ~15 s, so every region is drawn cleanly (the
#             sparse per-block arrivals only sample a subset). A dashed IDEAL-FRONTIER
#             reference line (block-height a fully-caught-up region would show) is
#             overlaid from the arrival CSV's `forge_ms_abs` = slot→wall-clock, so each
#             region's lag behind the ideal is visible. Falls back to the arrival series
#             when no heartbeat CSV is present (older runs stay valid).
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
  # forge_ms_abs (TW-1d / #180): the block's IDEAL forge wall-clock (epoch ms) = slot-0 anchor +
  # slot×1s, per block. Panel B draws it as the dashed ideal-frontier reference. Absent/blank in an
  # older CSV (or an unfittable net) ⇒ NA, and the reference line is simply omitted (schema-safe).
  d$forge_ms_abs <- suppressWarnings(as.numeric(col_or(d, "forge_ms_abs", NA)))
  il <- tolower(trimws(as.character(col_or(d, "is_leader", "false"))))
  d$is_leader <- il %in% c("true", "t", "1")
  via <- tolower(trimws(as.character(col_or(d, "via", "unknown"))))
  d$feed <- ifelse(via == "pull", "direct/anycast-fed",
             ifelse(via %in% c("", "unknown", "?"), "unknown", "swarm-fed"))
  d <- d[is.finite(d$block_no), , drop = FALSE]
  if (nrow(d) == 0) return(NULL)
  d
}

# ── read + normalise the companion HEARTBEAT CSV (TW-1d / #180; NULL ⇒ Panel B falls back) ────────
# One row per (machine, ~15 s tick): net,region,machine,ts_ms,iso_ts,blk,slot (HeartbeatWavefront.
# HB_CSV_HEADER). This is the regular, ALL-region convergence source for Panel B. Same banner-tolerant
# leading-line skip as read_wavefront. NULL when the file is missing/empty/header-only (older runs).
read_heartbeats <- function(path) {
  if (is.null(path) || !file.exists(path)) return(NULL)
  lines <- tryCatch(readLines(path, warn = FALSE), error = function(e) character(0))
  hdr <- which(grepl('^"?net"?,\\s*"?region"?,\\s*"?machine', lines))
  if (length(hdr) == 0) return(NULL)
  h <- tryCatch(read.csv(text = paste(lines[hdr[1]:length(lines)], collapse = "\n"),
                         stringsAsFactors = FALSE),
                error = function(e) NULL)
  if (is.null(h) || nrow(h) == 0 || !all(c("net", "region", "blk", "ts_ms") %in% names(h))) return(NULL)
  h$net    <- as.character(h$net)
  h$region <- as.character(h$region)
  h$blk    <- suppressWarnings(as.numeric(h$blk))
  h$ts_ms  <- suppressWarnings(as.numeric(h$ts_ms))
  h <- h[is.finite(h$blk) & is.finite(h$ts_ms), , drop = FALSE]
  if (nrow(h) == 0) return(NULL)
  h
}

# An empty-but-typed arrival frame, so a heartbeat-only render (no arrival CSV) still flows through
# net_section uniformly (Panel A/C then show their own "no arrivals" notes, Panel B uses heartbeats).
empty_arrival_df <- function() {
  data.frame(net = character(0), region = character(0), block_no = numeric(0),
             delta_ms = numeric(0), arrival_ms_abs = numeric(0), slowest_hop_ms = numeric(0),
             is_leader = logical(0), feed = character(0), forge_ms_abs = numeric(0),
             stringsAsFactors = FALSE)
}

# ── Panel A — the wavefront: region arrivals along x = Δms, one row per recent block ──
RECENT_BLOCKS <- 25L
panel_wavefront <- function(dn, pal) {
  if (nrow(dn) == 0) {
    return(ggplot() + annotate("text", x = 0, y = 0, label = "no [tip-arrival] observations", colour = "grey50") +
             theme_void() + labs(title = "Panel A - diffusion wavefront"))
  }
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
# TW-1d / #180: prefer the REGULAR 💓 heartbeat series (hbn: all 6 regions, ~15 s ticks) so every
# region is drawn; fall back to the sparse per-block arrivals only when no heartbeat CSV was
# collected (older runs / arrival-only). A dashed IDEAL-FRONTIER reference (block-height a fully
# caught-up region would show) is overlaid from the arrival CSV's forge_ms_abs = slot→wall-clock.
panel_convergence <- function(dn, hbn, pal) {
  use_hb <- !is.null(hbn) && nrow(hbn) > 0
  if (use_hb) {
    d <- data.frame(region = as.character(hbn$region), blk = hbn$blk, ts_ms = hbn$ts_ms,
                    stringsAsFactors = FALSE)
    src <- "heartbeats (all regions, ~15s)"
  } else if (any(is.finite(dn$arrival_ms_abs))) {
    a <- dn[is.finite(dn$arrival_ms_abs), , drop = FALSE]
    d <- data.frame(region = as.character(a$region), blk = a$block_no, ts_ms = a$arrival_ms_abs,
                    stringsAsFactors = FALSE)
    src <- "arrivals (sparse — no heartbeat CSV)"
  } else {
    return(ggplot() + annotate("text", x = 0, y = 0, label = "no heartbeat / arrival timestamps", colour = "grey50") +
             theme_void() + labs(title = "Panel B - convergence over time"))
  }

  # The ideal-frontier reference: one (block_no, forge_ms_abs) per block from the arrival CSV.
  ref <- NULL
  if ("forge_ms_abs" %in% names(dn) && nrow(dn) > 0) {
    ref <- unique(dn[is.finite(dn$forge_ms_abs), c("block_no", "forge_ms_abs")])
    if (nrow(ref) < 2) ref <- NULL     # need ≥2 points to draw a frontier line
  }

  # Common t0 across the plotted series AND the reference line, so both axes align.
  t0 <- min(c(d$ts_ms, if (!is.null(ref)) ref$forge_ms_abs), na.rm = TRUE)
  d$t_s <- (d$ts_ms - t0) / 1000                              # seconds since the first observation
  d <- d %>% arrange(region, t_s)

  g <- ggplot(d, aes(x = t_s, y = blk, colour = region, group = region)) +
    geom_line(linewidth = 0.6) + geom_point(size = 1.4) +
    scale_colour_manual(values = pal, name = "region")
  if (!is.null(ref)) {
    ref$t_s <- (ref$forge_ms_abs - t0) / 1000
    ref <- ref[order(ref$t_s), , drop = FALSE]
    g <- g + geom_line(data = ref, aes(x = t_s, y = block_no), inherit.aes = FALSE,
                       linetype = "dashed", colour = "grey25", linewidth = 0.7)
  }
  g + labs(title = "Panel B - convergence: tip height per region over time",
           subtitle = sprintf("lines = per-region served tip (%s); dashed = ideal forge frontier (slot->wall-clock)", src),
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
net_section <- function(dn, hbn, net) {
  # The palette must cover BOTH the arrival regions (Panels A/C) and the heartbeat regions (Panel B),
  # since heartbeats reach ALL 6 regions where arrivals sample only a few (TW-1d / #180).
  hb_regions <- if (!is.null(hbn)) as.character(hbn$region) else character(0)
  pal <- mk_region_pal(c(dn$region, hb_regions))
  nblocks  <- length(unique(dn$block_no))
  nregions <- length(unique(dn$region))
  nhb_regions <- length(unique(hb_regions))
  nfeed_direct <- sum(dn$feed == "direct/anycast-fed" & !dn$is_leader)
  nfeed_swarm  <- sum(dn$feed == "swarm-fed")
  slow <- if (all(is.na(dn$slowest_hop_ms))) NA else max(dn$slowest_hop_ms, na.rm = TRUE)
  cat(sprintf("net %s: %d block(s), %d arrival-region(s), %d heartbeat-region(s); hops direct/anycast=%d swarm=%d; max slowest-hop %s ms\n",
              net, nblocks, nregions, nhb_regions, nfeed_direct, nfeed_swarm,
              if (is.na(slow)) "?" else format(slow)))
  pA <- panel_wavefront(dn, pal)
  pB <- panel_convergence(dn, hbn, pal)
  pC <- panel_slowness(dn, pal)
  title <- sprintf("%s - tip-diffusion wavefront across the relay swarm (%d block(s), %d arrival- / %d heartbeat-region(s))",
                   net, nblocks, nregions, nhb_regions)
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
d  <- read_wavefront(csv)
# The companion heartbeat CSV (TW-1d / #180) lives next to the arrival CSV as `<csv>-hb.csv`, or is
# named by a 3rd arg. Panel B prefers it (all-region convergence); NULL ⇒ Panel B falls back to
# arrivals. An optional 3rd CLI arg overrides the derived path (used by the renderer test).
hb_csv <- if (length(args) >= 3) args[[3]] else sub("\\.csv$", "-hb.csv", csv)
hb <- read_heartbeats(hb_csv)

# Render when EITHER source has data. Only the truly-empty case (no arrivals AND no heartbeats) draws
# the empty-but-valid note. A heartbeat-only run still renders Panel B (arrivals coalesce to 0 rows).
if (is.null(d) && is.null(hb)) {
  render_empty(out, "no arrival data - deploy the relay arrival-emit (phase 2)")
  quit(status = 0)
}
if (is.null(d)) d <- empty_arrival_df()

# Union the nets across both sources (a net may heartbeat without a scraped arrival, and vice versa),
# known nets first for a consistent page order.
all_nets <- unique(c(d$net, if (!is.null(hb)) hb$net else character(0)))
nets <- intersect(net_order, all_nets)
nets <- c(nets, setdiff(all_nets, nets))          # known nets first, then any extra, all rendered
dir.create(dirname(out), showWarnings = FALSE, recursive = TRUE)

sections <- lapply(nets, function(n)
  net_section(d[d$net == n, , drop = FALSE],
              if (!is.null(hb)) hb[hb$net == n, , drop = FALSE] else NULL, n))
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
