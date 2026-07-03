#!/usr/bin/env Rscript
# ─────────────────────────────────────────────────────────────────────────────
# forge-metrics.R — visualize cardano-bean's per-forge timing AND propagation.
#
# Reads forge-metrics.csv (one row per forged block, written by ProducerService)
# and forge-diffusion.csv (forge→network propagation) and produces a figure that
# answers two questions on ONE timeline: "where does the slot→bytes time go?" and
# "did the block then propagate and survive on-chain?"
#
#   Panel A — the merged timeline: one row per forged block on a LOGARITHMIC ms
#             axis (so the first few ms — where the fast modern forges live — are
#             readable, not a sliver). Each row is the stacked stage decomposition
#             (slot start → bytes ready, the build) flowing into a dotted
#             propagation line with a "*" at each peer pull. The forge instant is
#             implicit: it's the right edge of the stacked bar. A coloured chip in
#             the left lane carries the on-chain fate (landed / slot battle /
#             height battle / orphaned).
#   Panel B — mean time per stage, RECENCY-WEIGHTED (exponential decay, half-life
#             a few forges) so recent production dominates the average, plus the
#             share donut.
#
# Usage:
#   Rscript scripts/forge-metrics.R [forge-metrics.csv] [out.pdf] [forge-diffusion.csv] [forge-outcomes.csv]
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

args <- commandArgs(trailingOnly = TRUE)
csv  <- if (length(args) >= 1) args[[1]] else "forge-metrics.csv"
out  <- if (length(args) >= 2) args[[2]] else "forge-metrics.pdf"
dcsv <- if (length(args) >= 3) args[[3]] else sub("forge-metrics", "forge-diffusion", csv)
ocsv <- if (length(args) >= 4) args[[4]] else sub("forge-metrics", "forge-outcomes", csv)
# forge-restarts.csv (ts_iso,network,version) — one row per node startup, path derived from the
# metrics CSV exactly like the diffusion/outcomes siblings. Each restart is annotated on Panel A as
# a horizontal marker at the chronological row boundary between the forge before it and after it
# (Panel A's x-axis is ms-after-slot, not wall-clock, so a wall-clock restart maps to the Y/row
# axis). Absent/empty ⇒ rendered exactly as before (guarded throughout).
rcsv <- if (length(args) >= 5) args[[5]] else sub("forge-metrics", "forge-restarts", csv)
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

# ── on-chain fate model ──────────────────────────────────────────────────────
# Produced by scripts/forge-outcomes.sh: landed, or *why* orphaned — slot battle
# (lost the VRF tiebreak at our own slot) vs height battle (a competing fork won
# our height at a different slot, i.e. we forged on a shorter/behind chain).
# The meaningful split (forge-outcomes.sh loss_kind): VRF losses are irreducible luck (a slot
# battle, or a height battle within Δ=5 slots — still VRF-decided); PROPAGATION losses are the
# fixable forge-on-fork (a height battle beyond Δ — we forged on a stale/late tip). See
# lode/research/consensus/chain-order-tiebreak.md.
outcome_levels <- c("landed", "vrf_lost", "prop_lost", "orphaned", "unknown")
outcome_colors <- c(
  landed = "#009E73", vrf_lost = "#E69F00", prop_lost = "#D55E00",
  orphaned = "grey40", unknown = "grey80"
)
outcome_labels <- c(
  landed = "landed", vrf_lost = "lost VRF tiebreak (luck)",
  prop_lost = "lost propagation race (forge-on-fork)", orphaned = "orphaned",
  unknown = "unknown (too recent)"
)

# Full chronological set — drives the recency-weighted means (Panel B/donut), the console summary,
# and the headline land-rate (ALL forges). The timeline (Panel A) is windowed to the most recent
# FORGE_TIMELINE_N forges for on-screen readability; the means still see the whole history.
ord_all <- f %>% arrange(slot) %>% mutate(row = row_number())
forge_order_all <- as.character(ord_all$block_no)

# Timeline window: most recent N forges, re-numbered row 1..N (oldest-in-window at the bottom).
# FORGE_TIMELINE_N=0 (or unset→40) shows them all. Means/donut are unaffected (always full history).
TIMELINE_N <- suppressWarnings(as.integer(Sys.getenv("FORGE_TIMELINE_N", "40")))
if (is.na(TIMELINE_N) || TIMELINE_N <= 0) TIMELINE_N <- nrow(ord_all)
ord <- ord_all %>% tail(TIMELINE_N) %>% mutate(row = row_number())
forge_order <- as.character(ord$block_no)
rowmap   <- setNames(ord$row, forge_order)
totalmap <- setNames(ord$total_ms, forge_order)

# ── node restarts → row-boundary markers (optional) ──────────────────────────
# Panel A's x-axis is ms-after-slot (NOT wall-clock), so a restart — a wall-clock event — maps to
# the chronological Y/ROW axis: it sits BETWEEN the last forge before it and the first forge after
# it. We count WINDOWED forges (ord) whose wall-clock ts is at-or-before the restart; n_before of
# them ⇒ the marker at y = n_before + 0.5 (the boundary just above row n_before). Mapping over the
# windowed ord with the nrow(ord)+0.5 clamp means a restart outside the rendered recent-N window
# simply clamps out (drawn only if its boundary lands inside the window). Robust to missing columns
# / CRLF / extra whitespace; absent or empty file ⇒ no markers (the plot is identical to before).
restarts <- NULL          # data.frame(y, version, short, ts) for the markers
running_version <- NULL   # the latest deployed version, appended to the caption
if (file.exists(rcsv) && "ts_iso" %in% names(ord)) {
  rr <- tryCatch(read.csv(rcsv, stringsAsFactors = FALSE, strip.white = TRUE), error = function(e) NULL)
  has_cols <- !is.null(rr) && all(c("ts_iso", "version") %in% names(rr)) && nrow(rr) > 0
  if (has_cols) {
    # trim stray whitespace / CRLF that survives strip.white (e.g. a \r on the last field).
    trim <- function(x) gsub("[[:space:]]+$", "", gsub("^[[:space:]]+", "", as.character(x)))
    rr$ts_iso  <- trim(rr$ts_iso)
    rr$version <- trim(rr$version)
    rt <- as.POSIXct(rr$ts_iso, format = "%Y-%m-%dT%H:%M:%OS", tz = "UTC")
    ft <- as.POSIXct(trim(ord$ts_iso), format = "%Y-%m-%dT%H:%M:%OS", tz = "UTC")
    ok <- !is.na(rt)
    if (any(ok) && all(!is.na(ft))) {
      # the running (latest) version = the most recent PARSEABLE restart row (whole file, not just
      # the windowed ones — the caption reports the deployed version regardless of the window).
      running_version <- rr$version[ok][which.max(rt[ok])]
      ys <- sapply(rt[ok], function(t) sum(ft <= t) + 0.5) # boundary row just above the prior forge
      df <- data.frame(
        y = ys,
        version = rr$version[ok],
        ts = format(rt[ok], "%H:%M", tz = "UTC"),
        stringsAsFactors = FALSE
      )
      # short hash for the label (git-describe shas can carry a -dirty/-<n>-g suffix; take the head).
      df$short <- substr(sub("-.*$", "", df$version), 1, 9)
      # keep only markers inside the rendered window (between the bottom and top forge rows).
      df <- df[df$y > 0.5 & df$y < nrow(ord) + 0.5, , drop = FALSE]
      if (nrow(df) > 0) restarts <- df
    }
  }
}

# On-chain fate map (block_no → refined outcome). Refines the raw outcome (landed/slot_battle/
# height_battle) by loss_kind into the luck-vs-fixable split; guarded so an old forge-outcomes.csv
# without a loss_kind column still renders. Applied to ALL forges (the headline land-rate) and to the
# windowed forges (the Panel-A chips), so the rate reflects the whole history, not just the window.
to_outcome <- function(ids) {
  if (is.null(outcomes)) return(factor(rep("unknown", length(ids)), levels = outcome_levels))
  refine <- function(o, k) {
    ifelse(o == "landed", "landed",
      ifelse(k == "vrf", "vrf_lost",
        ifelse(k == "propagation", "prop_lost",
          ifelse(o == "unknown", "unknown", "orphaned"))))
  }
  kind <- if ("loss_kind" %in% names(outcomes)) as.character(outcomes$loss_kind) else rep(NA, nrow(outcomes))
  om <- setNames(refine(as.character(outcomes$outcome), kind), as.character(outcomes$block))
  raw <- ifelse(ids %in% names(om), om[ids], "unknown")
  raw[!(raw %in% outcome_levels)] <- "orphaned" # any other non-landed value ⇒ generic orphan
  factor(raw, levels = outcome_levels)
}
land_rate <- ""
if (!is.null(outcomes)) {
  fate_all <- to_outcome(forge_order_all)
  nl <- sum(fate_all == "landed")
  nfo <- length(forge_order_all)
  # Recency-weighted landed rate + sparkline. The all-time %d/%d blends the early broken period into
  # the figure, so also surface where we are NOW: a trailing-window rate, an exponentially-weighted
  # (half-life) rate, and a unicode sparkline of the rolling landed-% trend. fate_all is oldest→newest
  # (ord_all is arrange(slot)), so tail()/the largest weights are the most recent forges.
  landed_ind <- as.integer(fate_all == "landed")
  RECENT_N <- min(20L, nfo)          # trailing-window size for the "recent" rate
  LANDED_HALF_LIFE <- 15             # EWMA half-life in forges (landed/orphan is noisier than timing)
  recent_rate <- 100 * mean(tail(landed_ind, RECENT_N))
  wj <- 0.5 ^ ((nfo - seq_len(nfo)) / LANDED_HALF_LIFE)   # newest forge weight 1, older decays
  ewma_rate <- 100 * sum(wj * landed_ind) / sum(wj)
  spark_lvls <- c("▁", "▂", "▃", "▄", "▅", "▆", "▇", "█")
  sparkline <- function(v) {         # v: numeric in [0,1] → ▁▂▃▄▅▆▇█
    if (!length(v)) return("")
    paste(spark_lvls[pmin(8L, pmax(1L, ceiling(v * 8)))], collapse = "")
  }
  roll_w <- max(5L, RECENT_N)        # rolling landed-% over a sliding window, sampled to ≤28 cells
  spark <- if (nfo >= roll_w) {
    ends <- unique(round(seq(roll_w, nfo, length.out = min(28L, nfo - roll_w + 1L))))
    sparkline(vapply(ends, function(e) mean(landed_ind[(e - roll_w + 1L):e]), numeric(1)))
  } else {
    sparkline(cumsum(landed_ind) / seq_len(nfo))
  }
  land_rate <- sprintf(
    "on-chain: %d/%d landed  ·  all-time %.0f%%  ·  recent-%d %.0f%%  ·  ewma %.0f%%  %s",
    nl, nfo, 100 * nl / nfo, RECENT_N, recent_rate, ewma_rate, spark)
  cat(sprintf(
    paste0("\nforge landed-rate: all-time %.0f%% (%d/%d)  ·  recent-%d %.0f%%  ·  ",
           "ewma(hl=%d) %.0f%%\n  trend %s\n"),
    100 * nl / nfo, nl, nfo, RECENT_N, recent_rate, LANDED_HALF_LIFE, ewma_rate, spark))
}
# Panel-A left-lane chips: the fate of the windowed forges only.
outc <- data.frame(row = ord$row, outcome = to_outcome(forge_order))

# ── relay-vs-direct diffusion attribution (Package D, #88) ────────────────────
# Join each forged block's diffusion PATH — A1's trailing relay_announce_ms / relay_n_pulls columns in
# forge-diffusion-<net>.csv, which break out the producer→fly-relay egress from the direct-peer serve
# (the legacy announce_ms / n_pulls stay direct-only) — with its on-chain fate, so we can watch the
# relay's share of LANDED blocks rise as we retire the socat forwarder, and catch a regression (relay
# share → 0 ⇒ the producer→relay backhaul stalled). See lode/plan/relay-metrics-tracking.md §D.
#
# The relay_* columns are ADDITIVE/TRAILING (#48), so we read every column BY NAME: an OLD
# forge-diffusion.csv predating A1 lacks them and degrades to path="unknown" rather than erroring
# (the same guard discipline as the loss_kind guard above).
path_levels <- c("relay", "both", "direct", "none", "unknown")
path_colors <- c(relay = "#009E73", both = "#CC79A7", direct = "#0072B2",
                 none = "grey60", unknown = "grey80")
path_labels <- c(relay = "relay-egress", both = "relay + direct", direct = "direct-peer",
                 none = "no recorded path", unknown = "unknown (pre-A1 CSV)")

attrib_landed <- NULL          # chronological landed forges + cumulative relay-carried share (pShare)
relay_share_headline <- ""     # e.g. "relay carried 3/8 landed (38%)" — pShare subtitle
have_relay_cols <- FALSE       # did forge-diffusion.csv carry A1's relay_* columns?
if (file.exists(dcsv)) {
  da <- tryCatch(read.csv(dcsv, stringsAsFactors = FALSE, fill = TRUE), error = function(e) NULL)
  if (!is.null(da) && nrow(da) > 0 && "block_no" %in% names(da)) {
    have_relay_cols <- all(c("relay_n_pulls", "relay_announce_ms") %in% names(da))
    # Read a column BY NAME, coerced to numeric (blank/absent ⇒ NA) — never a positional guess, since
    # the relay_* columns are appended at the END and older rows may not have them.
    numcol <- function(df, nm) {
      if (nm %in% names(df)) suppressWarnings(as.numeric(df[[nm]])) else rep(NA_real_, nrow(df))
    }
    dp <- numcol(da, "n_pulls");       dp[is.na(dp)] <- 0   # direct-peer pulls (INBOUND + OUTBOUND_DUPLEX)
    rp <- numcol(da, "relay_n_pulls"); rp[is.na(rp)] <- 0   # relay-egress pulls (RELAY_EGRESS)
    d_ann <- !is.na(numcol(da, "announce_ms"))              # a direct peer was served the header
    r_ann <- !is.na(numcol(da, "relay_announce_ms"))        # the relay was served the header
    # Dominant diffusion path per block: a PULL is the strongest evidence a path actually carried the
    # block; if neither path pulled it, fall back to which path we at least announced to; with no relay
    # columns at all we cannot tell → unknown.
    path <- if (!have_relay_cols) rep("unknown", nrow(da)) else
      ifelse(rp > 0 & dp > 0, "both",
        ifelse(rp > 0, "relay",
          ifelse(dp > 0, "direct",
            ifelse(r_ann & !d_ann, "relay",
              ifelse(d_ann, "direct", "none")))))
    pathmap <- setNames(path, as.character(da$block_no))
    # Attach path + on-chain fate to the FULL chronological forge set (all history, not the window).
    base_attr <- ord_all %>% transmute(block_no = as.character(block_no), row)
    base_attr$path <- ifelse(base_attr$block_no %in% names(pathmap), pathmap[base_attr$block_no],
                             if (have_relay_cols) "none" else "unknown")
    base_attr$fate <- as.character(to_outcome(base_attr$block_no))
    if (have_relay_cols) {
      landed_attr <- base_attr %>%
        filter(fate == "landed") %>%
        arrange(row) %>%
        mutate(k = row_number(), carried = path %in% c("relay", "both"),
               cum_share = 100 * cumsum(carried) / k, path = factor(path, levels = path_levels))
      if (nrow(landed_attr) > 0) {
        nrelay <- sum(landed_attr$path == "relay"); nboth <- sum(landed_attr$path == "both")
        ndirect <- sum(landed_attr$path == "direct"); nnone <- sum(landed_attr$path == "none")
        ncarr <- nrelay + nboth; nL <- nrow(landed_attr)
        relay_share_headline <- sprintf("relay carried %d/%d landed (%.0f%%)", ncarr, nL, 100 * ncarr / nL)
        cat(sprintf(paste0("\nrelay attribution: of %d landed block(s): %d relay-carried (%.0f%%) ",
                           "[%d relay-only, %d both], %d direct-only, %d no-recorded-path\n"),
                    nL, ncarr, 100 * ncarr / nL, nrelay, nboth, ndirect, nnone))
        attrib_landed <- landed_attr
      } else {
        cat("\nrelay attribution: no landed forges yet to attribute\n")
      }
      # Δ>5 propagation-loss attribution: does relay-only diffusion correlate with the FIXABLE
      # forge-on-fork losses (prop_lost, from forge-outcomes' loss_kind)? Only printed when present.
      lost_attr <- base_attr %>% filter(fate == "prop_lost")
      if (nrow(lost_attr) > 0) {
        cat(sprintf(paste0("  Δ>5 propagation losses: %d total — %d relay-only, %d direct-only, ",
                           "%d both, %d no-path\n"),
                    nrow(lost_attr), sum(lost_attr$path == "relay"), sum(lost_attr$path == "direct"),
                    sum(lost_attr$path == "both"), sum(lost_attr$path == "none")))
      }
    } else {
      cat(paste0("\nrelay attribution: forge-diffusion.csv has no relay_announce_ms/relay_n_pulls ",
                 "columns (pre-A1) — path unknown\n"))
    }
  }
}

# ── recency weights (exponential decay) ──────────────────────────────────────
# Recent forges should dominate the stage means: weight = 0.5^(age / HALF_LIFE),
# age = number of forges newer than this one (newest age 0 ⇒ weight 1).
HALF_LIFE <- 8
ages <- rev(seq_len(nrow(ord_all)) - 1) # ord_all is oldest→newest; newest gets age 0
wmap <- setNames(0.5^(ages / HALF_LIFE), forge_order_all)

long <- f %>%
  transmute(
    forge = factor(as.character(block_no), levels = forge_order_all),
    slot, total_ms,
    wake = wake_ms, sigma = sigma_ms, vrf = vrf_ms, kes = kes_ms,
    enc = enc_ms, append = append_ms, residual = residual_ms
  ) %>%
  mutate(w = wmap[as.character(forge)]) %>%
  pivot_longer(all_of(stage_levels), names_to = "stage", values_to = "ms") %>%
  mutate(stage = factor(stage, levels = stage_levels))

# ── console summary (numbers, not just a picture) ────────────────────────────
wsd <- function(x, w) {
  m <- weighted.mean(x, w)
  sqrt(sum(w * (x - m)^2) / sum(w))
}
summ <- long %>%
  group_by(stage) %>%
  summarise(wmean = weighted.mean(ms, w), mean = mean(ms), max = max(ms), .groups = "drop") %>%
  arrange(factor(stage, levels = stage_levels)) %>%
  mutate(pct_of_total = round(100 * wmean / sum(wmean), 1))
cat(sprintf("\nforge-metrics: %d forge(s) from %s (recency half-life %d forges)\n",
            nrow(f), csv, HALF_LIFE))
cat(sprintf("total: mean %.1f ms  median %.1f ms  max %.0f ms\n\n",
            mean(f$total_ms), median(f$total_ms), max(f$total_ms)))
print(as.data.frame(summ), row.names = FALSE, digits = 3)

# ── panel A: the merged log-time timeline (build + propagation + fate) ────────
# The wake stage starts at the slot boundary (t=0), which a log axis can't show, so it is floored to
# FLOOR ms; every later stage starts > 0 already. A chip lane to the left of FLOOR carries the fate.
FLOOR  <- 0.3
chip_x <- FLOOR * 0.42 # reserved fate-chip lane, well left of where the bars start (FLOOR)
xlo    <- FLOOR * 0.28

# Stacked stage segments: cumulative [start,end] per forge, on the slot-start axis.
stage_dur <- ord %>%
  select(block_no, row, wake = wake_ms, sigma = sigma_ms, vrf = vrf_ms, kes = kes_ms,
         enc = enc_ms, append = append_ms, residual = residual_ms) %>%
  pivot_longer(all_of(stage_levels), names_to = "stage", values_to = "dur") %>%
  mutate(stage = factor(stage, levels = stage_levels)) %>%
  arrange(row, stage) %>%
  group_by(row) %>%
  mutate(end = cumsum(dur), start = end - dur) %>%
  ungroup() %>%
  mutate(start = pmax(start, FLOOR), end = pmax(end, FLOOR))

# Propagation events (optional): forge-relative announce/pull times shifted onto the slot-start axis
# by + total_ms, so a row reads slot start → (stacked build) → forge end → announce → pulls.
prop_pts <- NULL
prop_line <- NULL
xmax_data <- max(stage_dur$end)
if (file.exists(dcsv)) {
  # fill = TRUE so a file mixing the old 16-col rows with the new 17-col ones (e.g. spanning a
  # redeploy) still reads — short rows are NA-padded rather than erroring.
  d <- read.csv(dcsv, stringsAsFactors = FALSE, fill = TRUE) %>%
    filter(as.character(block_no) %in% forge_order)
  if (nrow(d) > 0) {
    d$row <- rowmap[as.character(d$block_no)]
    # Floor the forge-end x at FLOOR so instant (0 ms) forges don't push their propagation line /
    # markers / rdy label to log(0) = -Inf (the #102-race forges log announce_ms=0.000). FLOOR
    # renders as the "0" tick, consistent with the floored build-stage bars.
    d$total_ms <- pmax(FLOOR, totalmap[as.character(d$block_no)])
    pull_cols <- grep("^pull[0-9]+_ms$", names(d), value = TRUE)
    pulls <- d %>%
      select(row, total_ms, all_of(pull_cols)) %>%
      pivot_longer(all_of(pull_cols), names_to = "which", values_to = "rel", values_drop_na = TRUE) %>%
      transmute(row, x = total_ms + rel, event = "pull")
    ann <- d %>%
      filter(!is.na(announce_ms)) %>%
      transmute(row, x = total_ms + announce_ms, event = "announce")
    prop_pts <- bind_rows(ann, pulls) %>%
      mutate(event = factor(event, levels = c("announce", "pull")))
    # the dotted "----*----*" line: from forge end (total_ms) to the last pull.
    prop_line <- pulls %>%
      group_by(row) %>%
      summarise(xmax = max(x), .groups = "drop") %>%
      left_join(distinct(d, row, total_ms), by = "row")
    if (nrow(prop_pts) > 0) xmax_data <- max(xmax_data, max(prop_pts$x))
    # #48 consumer readiness: the trailing ready_consumers column (parked-at-tip count at the forge
    # instant). The per-forge "rdy=N" plot marker was dropped (mostly rdy=0 — low signal); only the
    # one-line console summary below is kept. TOLERANT — absent/blank column ⇒ nothing printed.
    if ("ready_consumers" %in% names(d)) {
      rc <- suppressWarnings(as.integer(d$ready_consumers))
      ok_rdy <- !is.na(rc)
      if (any(ok_rdy)) {
        cat(sprintf(
          "consumer readiness: ready_consumers present on %d/%d forged block(s); mean parked-at-tip %.1f\n",
          sum(ok_rdy), nrow(d), mean(rc[ok_rdy])))
      }
    }
    cat(sprintf("\ndiffusion: %d forged block(s) from %s\n", nrow(d), dcsv))
  }
}

# Clean log ticks: "0" (the slot-start floor) then 1,2,5,10,20,50,100,200,500 — drop only the
# sub-1ms steps. The wake stage starts at the slot boundary (t≈0), floored to FLOOR.
log_breaks <- c(1, 2, 5, 10, 20, 50, 100, 200, 500)
log_breaks <- log_breaks[log_breaks <= xmax_data * 1.4]
x_breaks <- c(FLOOR, log_breaks)
x_labels <- c("0", as.character(log_breaks))
pA <- ggplot() +
  # Propagation targets on the log-ms axis: peers should PULL our block within 100ms (orange = the
  # goal, no later); 200 & 500ms (red) are "too late" — a block that diffuses that slowly is likely to
  # lose the height race. Drawn first, so the bars/dots sit on top.
  geom_vline(xintercept = 100, colour = "orange", linetype = "dashed", linewidth = 0.25) +
  geom_vline(xintercept = c(200, 500), colour = "red", linetype = "dashed", linewidth = 0.25) +
  geom_rect(
    data = stage_dur,
    aes(xmin = start, xmax = end, ymin = row - 0.38, ymax = row + 0.38, fill = stage),
    colour = NA
  ) +
  # on-chain fate chip in the reserved left lane
  geom_point(data = outc, aes(x = chip_x, y = row, colour = outcome), shape = 15, size = 2.7) +
  # Seed one invisible (size-0) point per outcome level so EVERY category gets a coloured legend key
  # even when this run's data contains none of it (e.g. no "orphaned"/"unknown"). drop=FALSE/limits
  # alone is not enough: a level with no data row resolves its key colour to NA (bare text, no swatch).
  # With a seeded row per level each key resolves to its own colour; override.aes restores key size.
  geom_point(data = data.frame(outcome = factor(outcome_levels, levels = outcome_levels)),
             aes(x = chip_x, y = 1, colour = outcome), shape = 15, size = 0, na.rm = TRUE) +
  scale_fill_manual(values = stage_colors, guide = "none") + # stage identity is in Panel B's donut
  scale_colour_manual(values = outcome_colors, breaks = outcome_levels, labels = outcome_labels,
                      name = "on-chain", drop = FALSE) +
  guides(colour = guide_legend(override.aes = list(size = 3.2))) +
  scale_x_log10(
    limits = c(xlo, xmax_data * 1.4), breaks = x_breaks, labels = x_labels,
    expand = expansion(mult = c(0, 0.02)),
    sec.axis = dup_axis(name = NULL) # mirror the ticks/labels on top — the timeline is tall
  ) +
  scale_y_continuous(breaks = ord$row, labels = ord$block_no, expand = expansion(add = 0.7)) +
  labs(
    title = "cardano-bean forge timeline: slot start → bytes → propagation → fate",
    subtitle = if (TIMELINE_N < nrow(ord_all))
      sprintf("%s   ·   timeline: most recent %d of %d forges", land_rate, nrow(ord), nrow(ord_all))
    else land_rate,
    x = "milliseconds after slot start (log scale)", y = "forged block"
  ) +
  theme_minimal(base_size = 12) +
  theme(
    plot.title = element_text(face = "bold"),
    panel.grid.minor = element_blank(),
    panel.grid.major.y = element_blank(),
    panel.grid.major.x = element_line(colour = "grey90", linewidth = 0.3),
    legend.position = "bottom", # under Panel A so the bars span the full width
    legend.box = "vertical", # propagation + on-chain stacked, each its own full-width row
    legend.key.size = unit(0.85, "lines"),
    axis.text.y = element_text(size = 7)
  )
# propagation overlays (only when forge-diffusion.csv had data)
if (!is.null(prop_line)) {
  pA <- pA + geom_segment(
    data = prop_line, aes(x = total_ms, xend = xmax, y = row, yend = row),
    inherit.aes = FALSE, colour = "grey55", linewidth = 0.4, linetype = "dotted"
  )
}
if (!is.null(prop_pts)) {
  pA <- pA +
    # Black, deliberately OUTSIDE the Okabe-Ito stage palette: the announce marker is placed at
    # x = total_ms + announce_ms — the right edge of the stacked bar, exactly where the `append`
    # segment ends. `append` is #0072B2, so sharing that blue made the announce diamond occlude
    # against it and vanish. A fixed colour (not an aes mapping) is required because the sole
    # colour *scale* is reserved for `outcome` (ggplot allows one colour scale per plot); announce
    # vs pull stay distinguished by shape (diamond vs star), not colour.
    geom_point(
      data = prop_pts, aes(x = x, y = row, shape = event),
      inherit.aes = FALSE, colour = "#000000", size = 1.9, stroke = 0.55
    ) +
    scale_shape_manual(
      values = c(announce = 18, pull = 8), name = "propagation",
      labels = c(announce = "announce (header out)", pull = "pull (peer fetched)")
    )
}
# (No "0 pulls" text label: a forge whose dotted "----*----*" propagation line doesn't extend past
# the forge end already reads as "nothing pulled it" — the label was redundant.)
# (rdy=N per-forge marker removed — it was mostly rdy=0, low signal; the dotted propagation line
# and the console readiness summary already convey diffusion state.)
# node-restart markers: a HORIZONTAL dashed line across Panel A at the row boundary, so a forge
# right after a restart (e.g. born-orphan because peers had not re-parked yet) reads as a cutover
# effect. Dark-violet + dashed — distinct from the grey grid and the dotted (grey) propagation
# lines. The version+time label rides at the left, just inside the axis (same xlo as the chips). y
# is a between-rows boundary, so it never collides with a forge row.
if (!is.null(restarts)) {
  # Group restarts by their ROW BOUNDARY (y): several restarts between the SAME two forges (a wedge
  # day — no block lands between them) share ONE dashed line, and their labels stack (line-broken) in
  # a single box aligned to THAT line, at the RHS. Restarts separated by a landed block sit at
  # different y's, each with its own dashed line + its own box — so a label always rides its own line
  # rather than all bunching at the top.
  rlab <- restarts %>%
    arrange(desc(ts)) %>%
    group_by(y) %>%
    summarise(label = paste(sprintf("%s · %s", short, ts), collapse = "\n"), .groups = "drop")
  pA <- pA +
    geom_hline(
      data = rlab, aes(yintercept = y),
      inherit.aes = FALSE, colour = "#9400D3", linewidth = 0.25, linetype = "dashed"
    ) +
    geom_text(
      data = rlab, aes(x = Inf, y = y, label = label),
      inherit.aes = FALSE, hjust = 1, vjust = 1, nudge_y = -0.28, colour = "#9400D3",
      size = 2.2, fontface = "bold", lineheight = 0.9
    )
}

# ── panel B: recency-weighted mean time per stage, ranked ────────────────────
means <- long %>%
  group_by(stage) %>%
  summarise(mean_ms = weighted.mean(ms, w), sd_ms = wsd(ms, w), .groups = "drop") %>%
  mutate(sd_ms = ifelse(is.na(sd_ms), 0, sd_ms))
mean_total <- sum(means$mean_ms)
means <- means %>%
  mutate(pct = 100 * mean_ms / mean_total,
         lo = pmax(0, mean_ms - sd_ms), hi = mean_ms + sd_ms)
pB <- ggplot(means, aes(reorder(stage, mean_ms), mean_ms, fill = stage)) +
  geom_col(width = 0.7) +
  geom_errorbar(aes(ymin = lo, ymax = hi), width = 0.25, colour = "grey30", linewidth = 0.45) +
  geom_text(aes(y = hi, label = sprintf("%.2f ± %.2f ms", mean_ms, sd_ms)),
            hjust = -0.1, size = 3.2, colour = "grey25") +
  coord_flip() +
  scale_fill_manual(values = stage_colors, guide = "none") +
  # Short labels here (the narrow right column has no room for the full descriptions — those stay in
  # the donut legend below).
  scale_x_discrete(labels = c(wake = "wake", sigma = "σ-lookup", vrf = "VRF", kes = "KES sign",
                              enc = "encode", append = "ChainDB append", residual = "residual")) +
  scale_y_continuous(expand = expansion(mult = c(0, 0.40))) +
  labs(
    title = "mean time per stage",
    x = NULL, y = "recency-weighted mean milliseconds"
  ) +
  theme_minimal(base_size = 12) +
  theme(plot.title = element_text(face = "bold"), panel.grid.major.y = element_blank())

# B-right: share donut (same recency-weighted means).
pie_df <- means %>%
  arrange(desc(pct)) %>%
  mutate(stage = factor(as.character(stage), levels = as.character(stage)),
         leg = sprintf("%s — %.0f%%", stage_labels[as.character(stage)], pct))
pPie <- ggplot(pie_df, aes(x = 2, y = pct, fill = stage)) +
  geom_col(width = 1, colour = "white", linewidth = 0.4) +
  coord_polar(theta = "y", direction = -1) +
  xlim(0.4, 2.5) +
  geom_text(aes(label = ifelse(pct >= 6, sprintf("%.0f%%", pct), "")),
            position = position_stack(vjust = 0.5), size = 3.3, colour = "white") +
  scale_fill_manual(values = stage_colors, breaks = as.character(pie_df$stage),
                    labels = pie_df$leg, name = NULL) +
  labs(title = "share of forge time") +
  # Legend BELOW the donut (2 columns), not to its right — otherwise it eats the narrow right
  # column's width and squeezes the donut into a tiny ring.
  guides(fill = guide_legend(ncol = 2, byrow = TRUE)) +
  theme_void(base_size = 12) +
  theme(plot.title = element_text(face = "bold", hjust = 0.5),
        legend.position = "bottom", legend.text = element_text(size = 8),
        legend.key.size = unit(0.85, "lines"),
        plot.margin = margin(t = 6, r = 8, b = 6, l = 8))

# ── panel: relay share of landed blocks over time (Package D) ─────────────────
# A RISING step line = the relay is carrying more of what actually LANDS (retire-socat progress); a
# collapse toward 0 = the producer→relay backhaul stalled. Each landed forge is a point on the line,
# coloured by its dominant diffusion path (relay / relay+direct / direct / no-recorded-path). Degrades
# to a plain note when there is no attribution data (pre-A1 CSV or no landed forges) — never errors.
share_note <- function(msg) {
  ggplot() +
    annotate("text", x = 0, y = 0, label = msg, size = 3.1, colour = "grey40", lineheight = 0.95) +
    labs(title = "relay share of landed blocks") +
    theme_void(base_size = 12) +
    theme(plot.title = element_text(face = "bold", hjust = 0.5))
}
if (have_relay_cols && !is.null(attrib_landed) && nrow(attrib_landed) > 0) {
  pShare <- ggplot(attrib_landed, aes(k, cum_share)) +
    geom_step(colour = "grey45", linewidth = 0.5, direction = "hv") +
    geom_point(aes(colour = path), size = 2.4) +
    scale_colour_manual(values = path_colors, breaks = path_levels, labels = path_labels,
                        name = "diffusion path", drop = FALSE) +
    scale_y_continuous(limits = c(0, 100), expand = expansion(mult = c(0.02, 0.06))) +
    labs(title = "relay share of landed blocks", subtitle = relay_share_headline,
         x = "landed forge (chronological)", y = "cumulative relay-carried %") +
    theme_minimal(base_size = 12) +
    theme(plot.title = element_text(face = "bold"), panel.grid.minor = element_blank(),
          legend.position = "bottom", legend.text = element_text(size = 8),
          legend.key.size = unit(0.8, "lines")) +
    guides(colour = guide_legend(nrow = 2, byrow = TRUE, override.aes = list(size = 3)))
} else if (have_relay_cols) {
  pShare <- share_note("no landed forges to attribute yet")
} else {
  pShare <- share_note("forge-diffusion.csv has no relay_* columns\n(pre-A1 CSV) — path unknown")
}

cap <- sprintf("cardano-bean · forge-metrics.csv · n=%d · generated %s",
               nrow(f), format(Sys.time(), "%Y-%m-%d %H:%M"))
# Append the running (latest) deployed version, when forge-restarts.csv supplied one.
if (!is.null(running_version)) cap <- paste0(cap, " · v", running_version)

# ── compose + save (PDF is vector/pretty; also a PNG for quick viewing) ───────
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
# Landscape: the windowed timeline (Panel A) on the LEFT, the full-history stage means over the
# donut on the RIGHT — sized ~16x10 to fit a screen without scrolling. Page height grows gently with
# the timeline window so rows stay legible; width is fixed landscape.
PAGE_W <- 17
PAGE_H <- max(8.5, 0.2 * nrow(ord) + 3.0) # ~10.5in at N=40; shrinks for a smaller window
if (requireNamespace("patchwork", quietly = TRUE)) {
  library(patchwork)
  # Right column: ranked stage-mean bars over the share donut over the relay-share-of-landed trend.
  # wrap_elements isolates it so its inner grid does not pull Panel A's width (else patchwork shrinks
  # the timeline to the narrow column).
  rightCol <- pB / pPie / pShare + plot_layout(heights = c(1, 1.35, 1.1))
  fig <- pA | wrap_elements(rightCol)
  fig <- fig + plot_layout(widths = c(1.7, 1)) + plot_annotation(caption = cap, theme = cap_theme)
  ggsave(out, fig, width = PAGE_W, height = PAGE_H, device = pdf_dev, limitsize = FALSE)
  save_png(png_out, fig, width = PAGE_W, height = PAGE_H, limitsize = FALSE)
} else {
  message("patchwork not installed — writing a multi-page PDF instead.")
  pA <- pA + labs(caption = cap)
  pdf_dev(out, width = PAGE_W, height = PAGE_H)
  print(pA); print(pB); print(pPie); print(pShare)
  dev.off()
  save_png(png_out, pA, width = PAGE_W, height = PAGE_H)
}
cat(sprintf("\nwrote %s and %s\n", out, png_out))
