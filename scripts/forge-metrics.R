#!/usr/bin/env Rscript
# ─────────────────────────────────────────────────────────────────────────────
# forge-metrics.R — visualize cardano-bean's per-forge stage timing.
#
# Reads forge-metrics.csv (written by ProducerService, one row per forged block)
# and produces a polished, two-panel figure that answers the question we keep
# asking: "when bean forges a block, where does the slot→bytes time actually go?"
#
#   Panel A — one stacked bar per forged block, decomposed into its stages
#             (bottom→top = execution order), so you see both the composition
#             and how it varies forge-to-forge.
#   Panel B — the mean time per stage, ranked, with ms + % labels, so the
#             dominant cost is obvious at a glance.
#
# Usage:
#   Rscript scripts/forge-metrics.R [forge-metrics.csv] [forge-metrics.pdf]
#
# Dependencies (install once):
#   install.packages(c("ggplot2", "dplyr", "tidyr", "scales", "patchwork"))
# patchwork is optional — without it the panels are written as a 2-page PDF.
# ─────────────────────────────────────────────────────────────────────────────

suppressPackageStartupMessages({
  library(ggplot2)
  library(dplyr)
  library(tidyr)
  library(scales)
})

args <- commandArgs(trailingOnly = TRUE)
csv  <- if (length(args) >= 1) args[[1]] else "forge-metrics.csv"
out  <- if (length(args) >= 2) args[[2]] else "forge-metrics.pdf"
# The diffusion CSV (forge→network propagation) is optional: 3rd arg, else derived from the forge
# CSV path (forge-metrics → forge-diffusion), else the conventional name next to it.
dcsv <- if (length(args) >= 3) args[[3]] else sub("forge-metrics", "forge-diffusion", csv)
# Per-forge on-chain outcome (landed/orphaned via Koios) — optional 4th arg, else derived next to the
# forge CSV (forge-metrics → forge-outcomes). Lets the figure show which forges actually made the
# canonical chain, not just how fast they were built. CSV columns: block,hash,outcome.
ocsv <- if (length(args) >= 4) args[[4]] else sub("forge-metrics", "forge-outcomes", csv)
outcomes <- if (file.exists(ocsv)) read.csv(ocsv, stringsAsFactors = FALSE) else NULL

if (!file.exists(csv)) stop(sprintf("no such file: %s (run a forge first)", csv))
f <- read.csv(csv, stringsAsFactors = FALSE)
if (nrow(f) == 0) stop("forge-metrics.csv has no rows yet — wait for a forge.")

# ── stage model ──────────────────────────────────────────────────────────────
# total = wake + work;  work ≈ sigma + vrf + kes + enc + append + residual.
# Listed in execution order so the stacked bar reads like a timeline (wake first).
stage_levels <- c("wake", "sigma", "vrf", "kes", "enc", "append", "residual")
stage_labels <- c(
  wake     = "wake — thread wakeup jitter",
  sigma    = "σ-lookup — pool-distribution stream",
  vrf      = "VRF — leader eval",
  kes      = "KES sign",
  enc      = "encode + hash + era-wrap",
  append   = "ChainDB append",
  residual = "residual — nonce / mempool / dispatch"
)
# Okabe–Ito colourblind-safe palette, one colour per stage.
stage_colors <- c(
  wake = "#999999", sigma = "#E69F00", vrf = "#56B4E9", kes = "#D55E00",
  enc = "#009E73", append = "#0072B2", residual = "#CC79A7"
)

# Keep forges in chronological (slot) order on the x axis.
forge_order <- f %>% arrange(slot) %>% pull(block_no) %>% unique() %>% as.character()

# Join each forge's on-chain outcome (landed/orphaned) onto the x-axis order, for the Panel A strip
# + the landing-rate summary. Unknown when the outcomes CSV is absent or lacks the block.
outc <- data.frame(
  forge = factor(forge_order, levels = forge_order),
  outcome = factor("unknown", levels = c("landed", "orphaned", "unknown"))
)
land_rate <- ""
if (!is.null(outcomes)) {
  om <- setNames(as.character(outcomes$outcome), as.character(outcomes$block))
  outc$outcome <- factor(
    ifelse(forge_order %in% names(om), om[forge_order], "unknown"),
    levels = c("landed", "orphaned", "unknown")
  )
  nl <- sum(outc$outcome == "landed")
  land_rate <- sprintf(" · on-chain: %d/%d landed (%.0f%%)", nl, length(forge_order),
                       100 * nl / length(forge_order))
}

long <- f %>%
  transmute(
    forge = factor(as.character(block_no), levels = forge_order),
    slot, pool, total_ms,
    wake = wake_ms, sigma = sigma_ms, vrf = vrf_ms, kes = kes_ms,
    enc = enc_ms, append = append_ms, residual = residual_ms
  ) %>%
  pivot_longer(all_of(stage_levels), names_to = "stage", values_to = "ms") %>%
  # rev() so the first execution stage (wake) stacks at the bottom of the bar.
  mutate(stage = factor(stage, levels = rev(stage_levels)))

# ── console summary (numbers, not just a picture) ────────────────────────────
summ <- long %>%
  group_by(stage) %>%
  summarise(
    mean = mean(ms), median = median(ms), max = max(ms), .groups = "drop"
  ) %>%
  arrange(factor(stage, levels = stage_levels)) %>%
  mutate(pct_of_total = round(100 * mean / sum(mean), 1))
cat(sprintf("\nforge-metrics: %d forge(s) from %s\n", nrow(f), csv))
cat(sprintf("total: mean %.1f ms  median %.1f ms  max %.0f ms\n\n",
            mean(f$total_ms), median(f$total_ms), max(f$total_ms)))
print(as.data.frame(summ), row.names = FALSE, digits = 3)

# ── panel A: per-forge stacked decomposition ─────────────────────────────────
totals <- f %>% mutate(forge = factor(as.character(block_no), levels = forge_order))
pA <- ggplot(long, aes(forge, ms, fill = stage)) +
  geom_col(width = 0.72, colour = "white", linewidth = 0.15) +
  geom_text(
    data = totals, inherit.aes = FALSE,
    aes(forge, total_ms, label = sprintf("%d", total_ms)),
    vjust = -0.5, size = 3.1, colour = "grey25"
  ) +
  scale_fill_manual(
    values = stage_colors, breaks = stage_levels, labels = stage_labels,
    name = NULL
  ) +
  scale_y_continuous(expand = expansion(mult = c(0, 0.12))) +
  labs(
    title = "cardano-bean forge latency: slot start → block bytes ready",
    subtitle = sprintf(
      "one bar per forged block · stacked bottom→top in execution order · number = total ms%s",
      land_rate),
    x = "forged block (chronological)", y = "milliseconds"
  ) +
  theme_minimal(base_size = 12) +
  theme(
    plot.title = element_text(face = "bold"),
    panel.grid.major.x = element_blank(),
    legend.position = "right",
    legend.key.size = unit(0.9, "lines")
  )

# On-chain outcome strip: a coloured square under each bar — green landed, red orphaned — so the
# figure shows not just how fast we forged but whether the block actually made the canonical chain.
if (!is.null(outcomes)) {
  ymark <- -max(totals$total_ms) * 0.07
  pA <- pA +
    geom_point(
      data = outc, inherit.aes = FALSE,
      aes(forge, ymark, colour = outcome), shape = 15, size = 3.2
    ) +
    scale_colour_manual(
      values = c(landed = "#009E73", orphaned = "#D55E00", unknown = "grey75"),
      name = "on-chain", drop = FALSE
    ) +
    expand_limits(y = ymark * 1.5)
}

# ── panel B: mean time per stage, ranked ─────────────────────────────────────
means <- long %>%
  group_by(stage) %>%
  summarise(mean_ms = mean(ms), sd_ms = sd(ms), n = n(), .groups = "drop") %>%
  # sd() is NA for a single sample; treat as 0 so the bar still renders (no error bar).
  mutate(sd_ms = ifelse(is.na(sd_ms), 0, sd_ms))
mean_total <- sum(means$mean_ms)
means <- means %>%
  mutate(pct = 100 * mean_ms / mean_total,
         lo = pmax(0, mean_ms - sd_ms), hi = mean_ms + sd_ms)
# B-left: the ranked bars carry the absolute time (mean ± SD) — no percentage here, so the
# numbers stay legible; the share is the donut to the right.
pB <- ggplot(means, aes(reorder(stage, mean_ms), mean_ms, fill = stage)) +
  geom_col(width = 0.7) +
  geom_errorbar(aes(ymin = lo, ymax = hi), width = 0.25,
                colour = "grey30", linewidth = 0.45) +
  geom_text(
    aes(y = hi, label = sprintf("%.1f ± %.1f ms", mean_ms, sd_ms)),
    hjust = -0.1, size = 3.3, colour = "grey25"
  ) +
  coord_flip() +
  scale_fill_manual(values = stage_colors, guide = "none") +
  scale_x_discrete(labels = stage_labels) +
  scale_y_continuous(expand = expansion(mult = c(0, 0.34))) +
  labs(
    title = "mean time per stage",
    subtitle = sprintf("averaged over %d forge(s) · total ≈ %.0f ms · error bars = ±1 SD",
                       nrow(f), mean_total),
    x = NULL, y = "mean milliseconds"
  ) +
  theme_minimal(base_size = 12) +
  theme(
    plot.title = element_text(face = "bold"),
    panel.grid.major.y = element_blank()
  )

# B-right: a donut of the same colours showing each stage's share of the forge time. The legend
# carries the "stage — NN%" so the percentages read cleanly; large slices are also labelled.
pie_df <- means %>%
  arrange(desc(pct)) %>%
  mutate(stage = factor(as.character(stage), levels = as.character(stage)),
         leg = sprintf("%s — %.0f%%", stage_labels[as.character(stage)], pct))
pPie <- ggplot(pie_df, aes(x = 2, y = pct, fill = stage)) +
  geom_col(width = 1, colour = "white", linewidth = 0.4) +
  coord_polar(theta = "y", direction = -1) +
  xlim(0.4, 2.5) + # the hole that makes it a donut
  geom_text(aes(label = ifelse(pct >= 6, sprintf("%.0f%%", pct), "")),
            position = position_stack(vjust = 0.5), size = 3.3, colour = "white") +
  scale_fill_manual(values = stage_colors,
                    breaks = as.character(pie_df$stage),
                    labels = pie_df$leg, name = NULL) +
  labs(title = "share of forge time") +
  theme_void(base_size = 12) +
  theme(plot.title = element_text(face = "bold", hjust = 0.5),
        legend.position = "right",
        legend.text = element_text(size = 9),
        # nudge the donut + its centred title rightward so it clears the bars panel's title
        plot.margin = margin(t = 6, r = 6, b = 6, l = 24))

cap <- sprintf("cardano-bean · forge-metrics.csv · n=%d · generated %s",
               nrow(f), format(Sys.time(), "%Y-%m-%d %H:%M"))

# ── panel C: block propagation (optional — only if forge-diffusion.csv exists) ─
# forge = 0 (bytes ready) → announce (we rolled the header to a peer) → the first peer pulls.
pC <- NULL
if (file.exists(dcsv)) {
  d <- read.csv(dcsv, stringsAsFactors = FALSE)
  if (nrow(d) > 0) {
    lvl <- as.character(unique(d[order(d$slot), "block_no"])) # rows, chronological
    # t=0 is the slot we were SELECTED for. The forge marker sits at total_ms (wake+work) after it;
    # the forge-relative announce/pull times are shifted by total_ms onto this slot-start axis, so a
    # row reads: slot start → forge (bytes ready) → announce → pulls.
    forge_t <- f %>% select(block_no, total_ms)
    dd <- left_join(d, forge_t, by = "block_no")
    pull_cols <- grep("^pull[0-9]+_ms$", names(dd), value = TRUE)
    forge_ev <- dd %>%
      transmute(block_no, ms = total_ms, event = "forge") %>%
      filter(!is.na(ms))
    ann <- dd %>%
      transmute(block_no, ms = total_ms + announce_ms, event = "announce") %>%
      filter(!is.na(ms))
    pulls <- dd %>%
      select(block_no, total_ms, all_of(pull_cols)) %>%
      pivot_longer(all_of(pull_cols), names_to = "which", values_to = "rel",
                   values_drop_na = TRUE) %>%
      transmute(block_no, ms = total_ms + rel, event = "pull")
    events <- bind_rows(forge_ev, ann, pulls) %>%
      mutate(forge = factor(as.character(block_no), levels = lvl),
             event = factor(event, levels = c("forge", "announce", "pull")))
    span <- events %>%
      group_by(forge) %>%
      summarise(maxms = max(ms), .groups = "drop")
    # A block that never propagated (0 pulls): the forge marker is there, nothing after it.
    orphans <- dd %>%
      filter(n_pulls == 0) %>%
      transmute(forge = factor(as.character(block_no), levels = lvl), ms = total_ms)
    pC <- ggplot(events, aes(ms, forge)) +
      geom_segment(data = span, aes(x = 0, xend = maxms, y = forge, yend = forge),
                   inherit.aes = FALSE, colour = "grey80", linewidth = 1.1) +
      geom_vline(xintercept = 0, colour = "grey60", linetype = "dashed") +
      geom_point(aes(colour = event, shape = event, size = event)) +
      geom_text(data = orphans, inherit.aes = FALSE,
                aes(x = ms, y = forge, label = "  0 pulls — never propagated"),
                hjust = 0, colour = "#D55E00", size = 3.1, fontface = "italic") +
      scale_colour_manual(
        values = c(forge = "#333333", announce = "#E69F00", pull = "#0072B2"), name = NULL) +
      scale_shape_manual(values = c(forge = 17, announce = 18, pull = 16), name = NULL) +
      scale_size_manual(values = c(forge = 3.0, announce = 3.6, pull = 2.2), guide = "none") +
      scale_y_discrete(drop = FALSE) + # keep a row for every block, even 0-event orphans
      scale_x_continuous(breaks = scales::breaks_width(100), # labelled gridline every 100ms
                         minor_breaks = scales::breaks_width(25), # 3 subdivisions between (25/50/75)
                         expand = expansion(mult = c(0.02, 0.12))) +
      labs(
        title = "block propagation: slot start → forge → announce → pulls",
        subtitle = "each row a forged block · t=0 is the slot we were selected for",
        x = "milliseconds after slot start", y = "forged block"
      ) +
      theme_minimal(base_size = 12) +
      theme(plot.title = element_text(face = "bold"),
            # vertical reference lines (50ms major / 25ms minor) make the 100ms range readable;
            # drop the horizontal ones (one per block row is just noise).
            panel.grid.major.y = element_blank(),
            panel.grid.minor.y = element_blank(),
            panel.grid.major.x = element_line(colour = "grey80"),
            panel.grid.minor.x = element_line(colour = "grey91", linewidth = 0.3))
    cat(sprintf("\ndiffusion: %d forged block(s) from %s\n", nrow(d), dcsv))
  }
}

# ── compose + save (PDF is vector/pretty; also a PNG for quick viewing) ───────
# Use cairo devices when available — they render the UTF-8 glyphs (σ, ≈, →, em-dash)
# the default pdf()/png() devices drop. Fall back to the plain devices otherwise.
png_out <- sub("\\.pdf$", ".png", out)
has_cairo <- isTRUE(capabilities("cairo"))
pdf_dev <- if (has_cairo) grDevices::cairo_pdf else grDevices::pdf
save_png <- function(file, plot, ...) {
  if (has_cairo) {
    ggsave(file, plot, ..., dpi = 150, bg = "white", device = "png", type = "cairo")
  } else {
    ggsave(file, plot, ..., dpi = 150, bg = "white")
  }
}
cap_theme <- theme(plot.caption = element_text(colour = "grey50"))
if (requireNamespace("patchwork", quietly = TRUE)) {
  library(patchwork)
  meanRow <- pB + pPie + plot_layout(widths = c(1.7, 1)) # bars (abs time) | donut (share)
  if (is.null(pC)) {
    fig <- pA / meanRow + plot_layout(heights = c(2, 1.3))
    h <- 9.5
  } else {
    fig <- pA / meanRow / pC + plot_layout(heights = c(2, 1.3, 1.4)) # + diffusion timeline
    h <- 13
  }
  fig <- fig + plot_annotation(caption = cap, theme = cap_theme)
  ggsave(out, fig, width = 11, height = h, device = pdf_dev)
  save_png(png_out, fig, width = 11, height = h)
} else {
  message("patchwork not installed — writing a multi-page PDF instead.")
  pA <- pA + labs(caption = cap)
  pdf_dev(out, width = 11, height = 6.5)
  print(pA)
  print(pB)
  print(pPie)
  if (!is.null(pC)) print(pC)
  dev.off()
  save_png(png_out, pA, width = 11, height = 6.5)
}
cat(sprintf("\nwrote %s and %s\n", out, png_out))
