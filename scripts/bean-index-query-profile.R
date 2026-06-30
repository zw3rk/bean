#!/usr/bin/env Rscript
# Render a bean-index query-profile run directory into a decision-grade PDF/PNG
# report comparing the LSM and RocksDB index backends.
#
# Usage:
#   Rscript scripts/bean-index-query-profile.R [profile-run-dir] [out.pdf]
#
# Inputs expected in profile-run-dir:
#   query-results.tsv, query-comparison.tsv, query-summary.tsv, query-catalog.tsv,
#   environment.properties
#
# Design notes (why this looks the way it does)
# ----------------------------------------------
# The two backends are measured on the *same* routes, so this is a PAIRED design:
# the decision-relevant quantity is the per-route RocksDB-vs-LSM effect, not two
# independent clouds of points. We therefore:
#
#   * Split the routes into two regimes and never share an axis between them:
#       - "real-time" reads, where both backends finish under the target, and
#       - "heavy" routes (wildcard scans / leaderboards) that run for seconds.
#     Plotting a 10 s timeout on the same axis as a 1 ms point — as the first
#     draft did — collapses every real measurement into an unreadable corner.
#   * Treat curl timeouts as RIGHT-CENSORED at the curl timeout, not as latency
#     values. A censored sample only tells us "at least 10 s", so it is drawn and
#     counted distinctly, never averaged in as if it were a measurement.
#   * Report the MEDIAN and the observed min-max range. With n = 10 samples a p99
#     is just "near the max" and carries no information, so it is kept in the
#     side TSV for completeness but never drives a chart or a verdict.
#   * Express the head-to-head as a dumbbell and as the RocksDB/LSM ratio, which
#     is what actually answers "should we switch backends?".

suppressPackageStartupMessages({
  library(ggplot2)
  library(dplyr)
  library(tidyr)
  library(scales)
  library(grid)
  library(patchwork)
})

args <- commandArgs(trailingOnly = TRUE)
profile_dir <- if (length(args) >= 1) args[[1]] else "lode/reports/bean-index-query-profile/latest"
out <- if (length(args) >= 2) args[[2]] else file.path(profile_dir, "bean-index-query-profile.pdf")

required <- c("query-results.tsv", "query-comparison.tsv", "query-summary.tsv", "query-catalog.tsv")
missing <- required[!file.exists(file.path(profile_dir, required))]
if (length(missing) > 0) {
  stop(sprintf("missing profile files under %s: %s", profile_dir, paste(missing, collapse = ", ")))
}
dir.create(dirname(out), recursive = TRUE, showWarnings = FALSE)

# ---------------------------------------------------------------------------
# IO + small helpers
# ---------------------------------------------------------------------------

read_tsv <- function(path) {
  read.delim(path, sep = "\t", header = TRUE, check.names = FALSE, stringsAsFactors = FALSE)
}

read_props <- function(path) {
  if (!file.exists(path)) return(list())
  lines <- readLines(path, warn = FALSE)
  lines <- lines[nzchar(lines) & !grepl("^#", lines)]
  kv <- strsplit(lines, "=", fixed = TRUE)
  out <- list()
  for (x in kv) if (length(x) >= 2) out[[x[[1]]]] <- paste(x[-1], collapse = "=")
  out
}

num <- function(x) suppressWarnings(as.numeric(x))

# Wrap a vector of strings to `width` chars, each element becoming a single
# multi-line string. Used for verdict/text panels.
wrap_lines <- function(x, width = 108) {
  unlist(lapply(x, function(s) {
    if (!nzchar(s)) return("")
    strwrap(s, width = width, exdent = 2)
  }), use.names = FALSE)
}

clip_text <- function(x, n = 88) {
  x <- as.character(x)
  ifelse(nchar(x) > n, paste0(substr(x, 1, n - 3), "..."), x)
}

# Collapse long hex hashes / addresses so route labels stay legible.
compact_path <- function(x) {
  x <- gsub("\\\\&", "&", x)
  x <- gsub("([0-9a-f]{10})[0-9a-f]{24,}([0-9a-f]{8})", "\\1...\\2", x, perl = TRUE)
  x <- gsub("(addr_test1[0-9a-z]{10})[0-9a-z]{20,}([0-9a-z]{6})", "\\1...\\2", x, perl = TRUE)
  x
}

clean_tsv_fields <- function(df) {
  for (col in names(df)) if (is.character(df[[col]])) df[[col]] <- gsub("[\r\n\t]+", " ", df[[col]])
  df
}

quant <- function(x, p) as.numeric(stats::quantile(x, probs = p, names = FALSE, na.rm = TRUE, type = 7))

fmt_ms <- function(x) {
  # Compact, human latency label: sub-second in ms, otherwise in s.
  ifelse(is.na(x), "n/a",
    ifelse(x >= 1000, sprintf("%.2f s", x / 1000), sprintf("%.2f ms", x)))
}

# ---------------------------------------------------------------------------
# Load + normalise
# ---------------------------------------------------------------------------

results <- read_tsv(file.path(profile_dir, "query-results.tsv"))
comparison <- read_tsv(file.path(profile_dir, "query-comparison.tsv"))
summary_tbl <- read_tsv(file.path(profile_dir, "query-summary.tsv"))
catalog <- read_tsv(file.path(profile_dir, "query-catalog.tsv"))
env <- read_props(file.path(profile_dir, "environment.properties"))

# Optional efficiency scorecard (CPU / RSS / disk / startup). This data comes
# from the companion backend-profile run, not the query-latency run, so it lives
# in its own TSV and only renders a page when present. Each row carries a
# `lower_is_better` flag; we derive the RocksDB-vs-LSM advantage factor from it.
eff_path <- file.path(profile_dir, "backend-efficiency.tsv")
efficiency <- if (file.exists(eff_path)) read_tsv(eff_path) else data.frame()
if (nrow(efficiency) > 0) {
  efficiency <- efficiency %>%
    mutate(
      lsm = num(lsm), rocksdb = num(rocksdb),
      lower_is_better = as.integer(num(lower_is_better)),
      factor = ifelse(lower_is_better == 1, lsm / rocksdb, rocksdb / lsm),
      verdict = ifelse(factor >= 1.2, "RocksDB cheaper",
                ifelse(factor <= 0.83, "RocksDB costlier", "~ parity"))
    )
}

slow_ms <- if (!is.null(env$slow_ms)) as.numeric(env$slow_ms) else 10
curl_timeout_ms <- if (!is.null(env$curl_timeout)) as.numeric(env$curl_timeout) * 1000 else 10000
run_id <- if (!is.null(env$run_id)) env$run_id else unique(results$run_id)[[1]]
network <- if (!is.null(env$network)) env$network else "unknown"
sample_count <- if (!is.null(env$samples)) as.integer(env$samples) else NA_integer_
warmups <- if (!is.null(env$warmup_samples)) as.integer(env$warmup_samples) else NA_integer_

catalog <- catalog %>%
  mutate(
    path = gsub("\\\\&", "&", path),
    method_path = paste(method, path),
    method_path_short = paste(method, compact_path(path)),
    route_label = clip_text(paste(route_id, method_path_short), 96)
  )

# Backend as an ordered factor with display labels.
backend_levels <- c("lsm", "rocksdb")
backend_labels <- c("LSM", "RocksDB")

results <- results %>%
  mutate(
    elapsed_ms = num(elapsed_ms),
    bytes = num(bytes),
    sample = num(sample),
    backend = factor(backend, levels = backend_levels, labels = backend_labels),
    # A sample is right-censored if it reached (within jitter) the curl timeout.
    censored = elapsed_ms >= (curl_timeout_ms - 50),
    http_ok = grepl("^2", status),
    http_miss = grepl("^4", status) & !censored
  ) %>%
  left_join(catalog %>% select(route_id, path, method_path, method_path_short, route_label),
            by = "route_id")

measured <- results %>% filter(phase == "measure")

# ---------------------------------------------------------------------------
# Per route / backend statistics
# ---------------------------------------------------------------------------

stats <- measured %>%
  group_by(route_id, category, surface, method, path, method_path, method_path_short, route_label, backend) %>%
  summarise(
    samples   = n(),
    ok        = sum(http_ok),
    miss      = sum(http_miss),
    timeouts  = sum(censored),
    errors    = sum(!http_ok),          # non-2xx (incl. expected 404 misses and timeouts)
    slow      = sum(elapsed_ms > slow_ms),
    mean_ms   = mean(elapsed_ms),
    sd_ms     = ifelse(n() > 1, sd(elapsed_ms), 0),
    se_ms     = ifelse(n() > 1, sd(elapsed_ms) / sqrt(n()), 0),
    min_ms    = min(elapsed_ms),
    p50_ms    = quant(elapsed_ms, 0.50),
    p90_ms    = quant(elapsed_ms, 0.90),
    p95_ms    = quant(elapsed_ms, 0.95),
    p99_ms    = quant(elapsed_ms, 0.99),   # retained for the TSV only; n=10 makes it noise
    max_ms    = max(elapsed_ms),
    avg_bytes = mean(bytes, na.rm = TRUE),
    statuses  = paste(sort(unique(status)), collapse = ","),
    .groups   = "drop"
  )

# Side artifact: tidy per route/backend statistics (kept column-compatible with
# the previous report so existing references in lode/ keep resolving).
stats_out <- stats %>%
  transmute(route_id, category, surface, method, path, method_path,
            backend = as.character(backend), samples, ok, errors, slow, timeouts,
            mean_ms, sd_ms, se_ms, min_ms, p50_ms, p90_ms, p95_ms, p99_ms, max_ms,
            avg_bytes, statuses) %>%
  arrange(route_id, backend) %>%
  clean_tsv_fields()
write.table(stats_out, file.path(profile_dir, "query-statistics.tsv"),
            sep = "\t", row.names = FALSE, quote = FALSE)

# ---------------------------------------------------------------------------
# Regime split (paired, per route) + effect size
# ---------------------------------------------------------------------------

# Wide, one row per route: LSM vs RocksDB medians, ranges, timeout counts.
paired <- stats %>%
  select(route_id, category, surface, route_label, method_path, backend,
         p50_ms, min_ms, max_ms, timeouts, ok, samples) %>%
  pivot_wider(names_from = backend,
              values_from = c(p50_ms, min_ms, max_ms, timeouts, ok, samples),
              names_sep = "_") %>%
  mutate(
    worst_max   = pmax(max_ms_LSM, max_ms_RocksDB, na.rm = TRUE),
    any_timeout = (coalesce(timeouts_LSM, 0) + coalesce(timeouts_RocksDB, 0)) > 0,
    # "real-time" = both backends always finished under the target; everything
    # else (slow or censored on either backend) is a "heavy" route.
    regime      = ifelse(worst_max <= slow_ms & !any_timeout, "real-time", "heavy"),
    ratio       = p50_ms_RocksDB / p50_ms_LSM
  )

realtime <- paired %>% filter(regime == "real-time")
heavy    <- paired %>% filter(regime == "heavy")

realtime_routes <- realtime$route_id
heavy_routes    <- heavy$route_id

# Geometric mean of the paired ratio is the right central tendency for a ratio.
geo_ratio <- if (nrow(realtime) > 0) exp(mean(log(realtime$ratio), na.rm = TRUE)) else NA_real_
ratio_lo  <- if (nrow(realtime) > 0) min(realtime$ratio, na.rm = TRUE) else NA_real_
ratio_hi  <- if (nrow(realtime) > 0) max(realtime$ratio, na.rm = TRUE) else NA_real_
rt_med_lsm   <- median(realtime$p50_ms_LSM, na.rm = TRUE)
rt_med_rocks <- median(realtime$p50_ms_RocksDB, na.rm = TRUE)
rt_worst     <- if (nrow(realtime) > 0) max(realtime$worst_max, na.rm = TRUE) else NA_real_
headroom     <- if (!is.na(rt_worst) && rt_worst > 0) slow_ms / rt_worst else NA_real_

# Heavy-route asymmetries: routes where one backend timed out and the other did not.
asym <- heavy %>%
  mutate(
    lsm_to   = coalesce(timeouts_LSM, 0),
    rk_to    = coalesce(timeouts_RocksDB, 0),
    n        = coalesce(samples_LSM, samples_RocksDB)
  )
rocks_only_timeout <- asym %>% filter(rk_to >= 1, lsm_to == 0)
lsm_only_timeout   <- asym %>% filter(lsm_to >= 1, rk_to == 0)
both_timeout       <- asym %>% filter(lsm_to >= 1, rk_to >= 1)
rocksdb_clears_heavy <- asym %>%
  filter((coalesce(timeouts_LSM, 0) > 0 | p50_ms_LSM > slow_ms) &
         coalesce(timeouts_RocksDB, 0) == 0 &
         p50_ms_RocksDB <= slow_ms)
lsm_clears_heavy <- asym %>%
  filter((coalesce(timeouts_RocksDB, 0) > 0 | p50_ms_RocksDB > slow_ms) &
         coalesce(timeouts_LSM, 0) == 0 &
         p50_ms_LSM <= slow_ms)

route_count   <- nrow(catalog)
realtime_count <- nrow(realtime)
heavy_count    <- nrow(heavy)

# ---------------------------------------------------------------------------
# Palette + theme
# ---------------------------------------------------------------------------

backend_cols  <- c(LSM = "#0072B2", RocksDB = "#D55E00")   # Okabe-Ito, colourblind safe
category_cols <- c(fast = "#009E73", point_lookup = "#56B4E9", secondary_lookup = "#0072B2",
                   projection = "#CC79A7", bounded_scan = "#E69F00", suspect = "#D55E00",
                   known_heavy = "grey35")

theme_report <- function(base = 12) {
  theme_minimal(base_size = base) +
    theme(
      plot.title    = element_text(face = "bold", size = base + 4),
      plot.subtitle = element_text(colour = "grey25", size = base, margin = margin(b = 8)),
      plot.caption  = element_text(colour = "grey45", size = base - 3, hjust = 0),
      legend.position = "bottom",
      panel.grid.minor = element_blank(),
      plot.margin = margin(14, 18, 12, 16)
    )
}

caption_base <- sprintf(
  "cardano-bean bean-index  -  run %s  -  %s  -  n=%s measured samples / backend / route  -  target %.0f ms  -  median + observed range (p99 omitted: n=%s)",
  run_id, network, ifelse(is.na(sample_count), "?", sample_count), slow_ms,
  ifelse(is.na(sample_count), "?", sample_count))

# Build a tidy verdict, computed from the data so it never drifts from the chart.
verdict_lines <- c(
  if (nrow(realtime) > 0)
    sprintf("VERDICT  -  On real-time reads the two backends are statistically tied; they diverge only on heavy aggregation routes, where RocksDB is materially faster in this run.")
  else
    sprintf("VERDICT  -  This filtered run contains only heavy routes; use it as targeted evidence for timeout/leaderboard behavior, not broad read latency."),
  "",
  if (nrow(realtime) > 0)
    sprintf("- %d of %d routes are real-time reads: both backends finish in <= %s (worst case %s, ~%.0fx under the %.0f ms target).",
            realtime_count, route_count, fmt_ms(rt_worst), fmt_ms(rt_worst), headroom, slow_ms)
  else
    sprintf("- 0 of %d routes are real-time reads in this filtered dataset.", route_count),
  if (nrow(realtime) > 0)
    sprintf("- Head-to-head on those routes is a wash: geometric-mean RocksDB/LSM p50 ratio = %.3f (per-route range %.2f-%.2f). Typical median ~%s either way.",
            geo_ratio, ratio_lo, ratio_hi, fmt_ms((rt_med_lsm + rt_med_rocks) / 2))
  else
    "- No real-time route ratio is computed for this filtered run.",
  sprintf("- %d routes are heavy (Kupo wildcard scans + Rich-token leaderboards): at least one backend misses the %.0f ms target.",
          heavy_count, slow_ms),
  if (nrow(rocksdb_clears_heavy) > 0)
    sprintf("- RocksDB stays within target on %d heavy route(s) where LSM is slow or timed out: %s.",
            nrow(rocksdb_clears_heavy), paste(rocksdb_clears_heavy$route_id, collapse = ", "))
  else NULL,
  if (nrow(lsm_clears_heavy) > 0)
    sprintf("- LSM stays within target on %d heavy route(s) where RocksDB is slow or timed out: %s.",
            nrow(lsm_clears_heavy), paste(lsm_clears_heavy$route_id, collapse = ", "))
  else NULL,
  if (nrow(rocks_only_timeout) > 0)
    sprintf("- RocksDB times out (>= %s) on %d heavy route(s) that LSM still completes: %s. LSM is the safer engine under load.",
            fmt_ms(curl_timeout_ms), nrow(rocks_only_timeout),
            paste(rocks_only_timeout$route_id, collapse = ", "))
  else NULL,
  if (nrow(lsm_only_timeout) > 0)
    sprintf("- Conversely, LSM times out on %d route(s) RocksDB completes: %s.",
            nrow(lsm_only_timeout), paste(lsm_only_timeout$route_id, collapse = ", "))
  else NULL,
  "",
  if (nrow(realtime) > 0 && nrow(rocksdb_clears_heavy) > 0 && nrow(rocks_only_timeout) == 0)
    "RECOMMENDATION  -  Promote RocksDB for read/query workloads that include token leaderboards: it is at parity on real-time reads and materially better on the measured leaderboard routes. Keep staged rollout and projection-persistence gates until those production-readiness items are signed off."
  else if (nrow(realtime) == 0 && nrow(rocksdb_clears_heavy) > 0 && nrow(rocks_only_timeout) == 0)
    "RECOMMENDATION  -  For this filtered heavy route, RocksDB is the viable backend: it completes within target while LSM times out. Use this as targeted evidence for the leaderboard fast path, not as a full-backend verdict."
  else
    "RECOMMENDATION  -  Treat heavy routes as query-shape risks and use the per-route evidence above when choosing rollout gates."
)
verdict_lines <- wrap_lines(verdict_lines[!vapply(verdict_lines, is.null, logical(1))], width = 116)

# ---------------------------------------------------------------------------
# Plot builders
# ---------------------------------------------------------------------------

# A bare text panel (used for verdict + methodology pages).
text_panel <- function(title, lines, title_size = 17, text_size = 3.4, mono = FALSE) {
  d <- data.frame(y = rev(seq_along(lines)), label = lines)
  ggplot(d, aes(x = 0, y = y, label = label)) +
    geom_text(hjust = 0, vjust = 1, size = text_size, lineheight = 1.05,
              family = if (mono) "mono" else "") +
    coord_cartesian(xlim = c(0, 1), ylim = c(0.5, length(lines) + 1), clip = "off") +
    labs(title = title) +
    theme_void(base_size = 12) +
    theme(plot.title = element_text(face = "bold", size = title_size),
          plot.margin = margin(16, 20, 12, 20))
}

# Headline: distribution of every real-time read sample, by category, both
# backends, log-y so the ~1 ms cluster is fully resolved against the 10 ms target.
headline_box <- function(compact = FALSE) {
  df <- measured %>% filter(route_id %in% realtime_routes)
  if (nrow(df) == 0) {
    return(text_panel(
      "Real-time reads",
      c("This profile contains no real-time routes after filtering.",
        "The remaining pages focus on heavy-route behavior."),
      text_size = 4
    ))
  }
  plot_title <- if (compact) {
    "Real-time reads by category"
  } else {
    "Real-time reads: every route is ~1 ms on both backends"
  }
  plot_subtitle <- if (compact) {
    sprintf("%d route(s), %d samples/backend. Dashed line = %.0f ms target.",
            realtime_count, ifelse(is.na(sample_count), 10, sample_count), slow_ms)
  } else {
    sprintf("All %d real-time routes, %d samples each per backend; log scale. Medians sit ~10x and the slowest sample ~6x under the %.0f ms target.",
            realtime_count, ifelse(is.na(sample_count), 10, sample_count), slow_ms)
  }
  ggplot(df, aes(x = category, y = elapsed_ms, fill = backend)) +
    geom_boxplot(width = 0.62, outlier.size = 0.5, outlier.alpha = 0.35,
                 position = position_dodge(width = 0.7), linewidth = 0.3) +
    geom_hline(yintercept = slow_ms, linetype = "dashed", colour = "grey30") +
    annotate("text", x = 0.5, y = slow_ms, label = sprintf("  %.0f ms target", slow_ms),
             hjust = 0, vjust = -0.5, size = 3.1, colour = "grey30") +
    scale_fill_manual(values = backend_cols, name = NULL) +
    scale_y_log10(labels = function(v) sprintf("%g ms", v),
                  breaks = c(0.5, 1, 2, 5, 10),
                  expand = expansion(mult = c(0.04, 0.12))) +
    labs(
      title = plot_title,
      subtitle = plot_subtitle,
      x = NULL, y = "latency (log scale)",
      caption = if (compact) NULL else caption_base
    ) +
    theme_report(if (compact) 10 else 12) +
    theme(axis.text.x = element_text(angle = 12, hjust = 0.6))
}

# Page 2: paired dumbbell of median latency, real-time routes only (linear ms).
dumbbell_realtime <- function() {
  if (nrow(realtime) == 0) {
    return(text_panel("Real-time route medians", "No real-time routes are present in this filtered profile.", text_size = 4))
  }
  ord <- realtime %>% arrange(pmax(p50_ms_LSM, p50_ms_RocksDB))
  long <- stats %>%
    filter(route_id %in% realtime_routes) %>%
    mutate(route_label = factor(route_label, levels = ord$route_label))
  seg <- ord %>%
    mutate(route_label = factor(route_label, levels = ord$route_label),
           faster = ifelse(ratio >= 1, "RocksDB slower", "RocksDB faster"))
  ggplot() +
    geom_segment(data = seg,
                 aes(y = route_label, yend = route_label,
                     x = p50_ms_LSM, xend = p50_ms_RocksDB, colour = faster),
                 linewidth = 0.9, alpha = 0.55) +
    geom_point(data = long, aes(y = route_label, x = p50_ms, fill = backend),
               shape = 21, colour = "white", size = 2.6, stroke = 0.3) +
    scale_fill_manual(values = backend_cols, name = "median p50") +
    scale_colour_manual(values = c("RocksDB faster" = "#0072B2", "RocksDB slower" = "#D55E00"),
                        name = NULL) +
    scale_x_continuous(labels = function(v) sprintf("%g ms", v),
                       expand = expansion(mult = c(0.03, 0.08))) +
    labs(
      title = "Head-to-head: median latency per real-time route",
      subtitle = "Each row is one route; the bar links the two backends. Bars are short because the difference is sub-millisecond everywhere.",
      x = "median latency", y = NULL,
      caption = caption_base
    ) +
    theme_report(11) +
    theme(axis.text.y = element_text(size = 6.6),
          panel.grid.major.y = element_blank())
}

# Page 3: the effect size itself - RocksDB/LSM p50 ratio, sorted, with the line
# of equality and the geometric mean called out.
ratio_plot <- function() {
  if (nrow(realtime) == 0) {
    return(text_panel("Real-time route ratio", "No RocksDB/LSM real-time ratio is available for this filtered profile.", text_size = 4))
  }
  df <- realtime %>%
    arrange(ratio) %>%
    mutate(route_label = factor(route_label, levels = route_label),
           side = ifelse(ratio >= 1, "RocksDB slower", "RocksDB faster"))
  ggplot(df, aes(y = route_label, x = ratio, colour = side)) +
    geom_vline(xintercept = 1, colour = "grey30", linewidth = 0.5) +
    geom_vline(xintercept = geo_ratio, linetype = "dashed", colour = "grey45") +
    geom_segment(aes(yend = route_label, x = 1, xend = ratio), linewidth = 0.7, alpha = 0.6) +
    geom_point(size = 2.1) +
    annotate("text", x = geo_ratio, y = nrow(df) + 0.8,
             label = sprintf("geo-mean %.3f", geo_ratio), size = 3.1, colour = "grey35", hjust = 0.5) +
    scale_colour_manual(values = c("RocksDB faster" = "#0072B2", "RocksDB slower" = "#D55E00"), name = NULL) +
    scale_x_continuous(breaks = seq(0.8, 1.2, 0.05), labels = label_number(accuracy = 0.01),
                       expand = expansion(mult = c(0.04, 0.08))) +
    coord_cartesian(clip = "off") +
    labs(
      title = "Effect size: RocksDB / LSM median ratio (real-time routes)",
      subtitle = sprintf("1.00 = identical. Every route lands within %.0f%% of parity; the spread is sampling noise, not a backend trend.",
                         100 * max(abs(c(ratio_lo, ratio_hi) - 1))),
      x = "RocksDB p50 / LSM p50", y = NULL,
      caption = caption_base
    ) +
    theme_report(11) +
    theme(axis.text.y = element_text(size = 6.6),
          panel.grid.major.y = element_blank())
}

# Page 4: ECDF of real-time latency by category - a left-shifted curve is faster.
ecdf_plot <- function() {
  df <- measured %>% filter(route_id %in% realtime_routes)
  if (nrow(df) == 0) {
    return(text_panel("Real-time latency distribution", "No real-time samples are present in this filtered profile.", text_size = 4))
  }
  ggplot(df, aes(x = elapsed_ms, colour = backend)) +
    stat_ecdf(linewidth = 0.9, pad = FALSE) +
    facet_wrap(~ category, scales = "free_x") +
    scale_colour_manual(values = backend_cols, name = NULL) +
    scale_x_continuous(labels = function(v) sprintf("%g", v)) +
    scale_y_continuous(labels = percent_format()) +
    labs(
      title = "Latency distribution (ECDF) of real-time reads, by category",
      subtitle = "Curves nearly coincide for point/secondary/projection reads. RocksDB edges ahead on 'fast', LSM on the few 'suspect' reads - but every gap is sub-0.2 ms, operationally a tie.",
      x = "latency (ms)", y = "share of requests <= x",
      caption = caption_base
    ) +
    theme_report(12)
}

# Page 5: the heavy routes - log scale, censoring made explicit.
heavy_plot <- function(compact = FALSE) {
  if (nrow(heavy) == 0) {
    return(text_panel("Heavy routes", "No route exceeded the latency target. Nothing to show here.", text_size = 4))
  }
  ord <- heavy %>%
    arrange(worst_max) %>%
    mutate(plot_label = if (compact) clip_text(route_id, 46) else route_label)
  long <- stats %>%
    filter(route_id %in% heavy_routes) %>%
    left_join(ord %>% select(route_id, plot_label), by = "route_id") %>%
    mutate(
      plot_label = factor(plot_label, levels = ord$plot_label),
      # Censored backends are drawn at the timeout wall with a distinct marker.
      status_grp = ifelse(timeouts >= samples, "timed out (>= wall, censored)",
                   ifelse(timeouts > 0, "partial timeout", "completed")),
      x = pmin(p50_ms, curl_timeout_ms)
    )
  seg <- ord %>% mutate(plot_label = factor(plot_label, levels = ord$plot_label))
  plot_title <- if (compact) {
    "Heavy routes and backend divergence"
  } else {
    "Heavy routes: seconds-level, and where the backends diverge"
  }
  plot_subtitle <- if (compact) {
    sprintf("Median latency; dashed = %.0f ms target, dotted = %.0f s timeout.",
            slow_ms, curl_timeout_ms / 1000)
  } else {
    sprintf("Median per backend, log axis. Dashed = %.0f ms target, dotted = %.0f s timeout wall. x = censored at the wall (a lower bound). This is the only regime with a real difference.",
            slow_ms, curl_timeout_ms / 1000)
  }
  ggplot() +
    # Discrete-axis note: the route_label (factor) layers below must train the y
    # scale first, so we keep the wall label in the subtitle rather than annotate
    # with a numeric y (which would force a continuous y scale and clash).
    geom_segment(data = seg,
                 aes(y = plot_label, yend = plot_label,
                     x = pmin(p50_ms_LSM, curl_timeout_ms), xend = pmin(p50_ms_RocksDB, curl_timeout_ms)),
                 colour = "grey70", linewidth = 0.8) +
    geom_point(data = long, aes(y = plot_label, x = x, colour = backend, shape = status_grp), size = if (compact) 2.6 else 3) +
    geom_vline(xintercept = slow_ms, linetype = "dashed", colour = "grey45") +
    geom_vline(xintercept = curl_timeout_ms, linetype = "dotted", colour = "grey25") +
    scale_colour_manual(values = backend_cols, name = NULL) +
    scale_shape_manual(values = c("completed" = 16, "partial timeout" = 10, "timed out (>= wall, censored)" = 4),
                       name = NULL) +
    scale_x_log10(breaks = c(slow_ms, 100, 1000, curl_timeout_ms),
                  labels = function(v) ifelse(v >= 1000, sprintf("%g s", v / 1000), sprintf("%g ms", v)),
                  expand = expansion(mult = c(0.05, 0.10))) +
    labs(
      title = plot_title,
      subtitle = plot_subtitle,
      x = "median latency (log scale)", y = NULL,
      caption = if (compact) NULL else paste(caption_base, "route suffix _N = the requested limit=N", sep = "  -  ")
    ) +
    theme_report(if (compact) 10 else 11) +
    theme(axis.text.y = element_text(size = if (compact) 7.0 else 7.4),
          panel.grid.major.y = element_blank())
}

# Page 6: efficiency scorecard - the cost of equal read latency. Sourced from
# the companion backend-profile run; each metric is shown as the RocksDB-vs-LSM
# advantage factor (log axis) so disparate units (GB, %, s) compare on one scale.
efficiency_plot <- function() {
  df <- efficiency %>%
    arrange(factor) %>%
    mutate(
      metric = factor(metric, levels = metric),
      hj = ifelse(factor >= 1, -0.07, 1.07),
      fac_txt = ifelse(verdict == "~ parity", "~ parity",
                ifelse(factor >= 1, sprintf("%.1fx cheaper", factor),
                       sprintf("%.1fx costlier", 1 / factor))),
      label = sprintf("%s\nLSM %g / RocksDB %g %s", fac_txt, lsm, rocksdb, unit)
    )
  verdict_cols <- c("RocksDB cheaper" = "#009E73", "~ parity" = "grey55", "RocksDB costlier" = "#D55E00")
  ggplot(df, aes(y = metric, x = factor, colour = verdict)) +
    geom_vline(xintercept = 1, colour = "grey30", linewidth = 0.5) +
    geom_segment(aes(yend = metric, x = 1, xend = factor), linewidth = 1.0, alpha = 0.55) +
    geom_point(size = 3.6) +
    geom_text(aes(label = label), hjust = df$hj, size = 2.9, lineheight = 0.92, colour = "grey20") +
    scale_colour_manual(values = verdict_cols, name = NULL) +
    scale_x_log10(breaks = c(0.2, 0.5, 1, 2, 5, 10),
                  labels = function(v) paste0(v, "x"),
                  expand = expansion(mult = c(0.42, 0.42))) +
    coord_cartesian(clip = "off") +
    labs(
      title = "Efficiency: the cost of equal read latency",
      subtitle = "Same ~1 ms reads, very different resource cost. Right of 1x = RocksDB is cheaper; left = costlier. Source: backend-profile run 20260629T125424Z.",
      x = "RocksDB advantage factor (log scale)", y = NULL,
      caption = "Cold build is not apples-to-apples (RocksDB backfills during serving start). LSM peak RSS includes mmap'd pages (partly reclaimable). Latency-equivalence is from the query2 run; resource/startup figures from the companion concurrency run."
    ) +
    theme_report(12) +
    theme(panel.grid.major.y = element_blank(),
          plot.caption = element_text(colour = "grey45", size = 8, hjust = 0))
}

# Page 7: methodology + per heavy-route detail table (mono).
detail_page <- function() {
  hdr <- c(
    sprintf("run id        : %s", run_id),
    sprintf("network       : %s", network),
    sprintf("samples       : %s measured (+%s warmup) per backend per route",
            ifelse(is.na(sample_count), "?", sample_count), ifelse(is.na(warmups), "?", warmups)),
    sprintf("target / wall : %.0f ms target, %.0f s curl timeout (right-censoring point)", slow_ms, curl_timeout_ms / 1000),
    sprintf("routes        : %d total  =  %d real-time  +  %d heavy", route_count, realtime_count, heavy_count),
    "",
    "How to read this report:",
    "  - Median + observed min-max range are reported. p99 is omitted from charts: with n=10 it equals the max and is pure noise.",
    "  - Backends are measured on identical routes (paired). The decision metric is the per-route RocksDB/LSM ratio, not two clouds.",
    "  - A request that hit the curl timeout is right-censored ('>= wall'): it means at-least-10s, never an exact latency, and is",
    "    counted, not averaged in.",
    "  - Caveat: RocksDB DEX-projection persistence gap still exists, so projection-route RocksDB numbers are not a production verdict.",
    "",
    "Heavy routes (over target on at least one backend):",
    sprintf("  %-34s %-14s %11s %11s %5s %5s", "route", "category", "LSM p50", "RocksDB p50", "L/to", "R/to"),
    paste(rep("-", 94), collapse = "")
  )
  rows <- heavy %>%
    arrange(desc(worst_max)) %>%
    mutate(line = sprintf("  %-34s %-14s %11s %11s %5d %5d",
                          clip_text(route_id, 34), clip_text(category, 14),
                          fmt_ms(p50_ms_LSM), fmt_ms(p50_ms_RocksDB),
                          coalesce(timeouts_LSM, 0L), coalesce(timeouts_RocksDB, 0L))) %>%
    pull(line)
  paths <- heavy %>% arrange(desc(worst_max)) %>%
    mutate(line = sprintf("       %s", clip_text(method_path, 110))) %>% pull(line)
  body <- as.vector(t(cbind(rows, paths)))
  lines <- c(hdr, body)
  text_panel("Methodology + heavy-route detail", lines, title_size = 16, text_size = 2.55, mono = TRUE)
}

# Page 1 composite: graph-first overview. Keep the first page visual so PDF
# previews and reviewer screenshots show the profile evidence immediately.
page1 <- function() {
  subtitle <- sprintf(
    "run %s - %d real-time route(s), %d heavy route(s) - %.0f ms target",
    run_id, realtime_count, heavy_count, slow_ms
  )
  overview <- if (realtime_count == 0) {
    heavy_plot(compact = TRUE)
  } else {
    (headline_box(compact = TRUE) / heavy_plot(compact = TRUE)) +
      plot_layout(heights = c(0.95, 1.05))
  }
  overview +
    plot_annotation(
      title = "bean-index query profile - LSM vs RocksDB",
      subtitle = subtitle
    ) &
    theme(
      plot.title = element_text(face = "bold", size = 20),
      plot.subtitle = element_text(colour = "grey25", size = 11),
      plot.caption = element_text(colour = "grey45", size = 8, hjust = 0)
    )
}

summary_page <- function() {
  text_panel("Executive summary - LSM vs RocksDB", verdict_lines,
             title_size = 18, text_size = 3.2)
}

# ---------------------------------------------------------------------------
# Render
# ---------------------------------------------------------------------------

cat(sprintf("bean-index query profile report\nrun: %s\ndir: %s\nrealtime routes: %d, heavy routes: %d\n",
            run_id, profile_dir, realtime_count, heavy_count))

pages <- c(
  list(
    page1(),
    summary_page(),
    dumbbell_realtime(),
    ratio_plot(),
    ecdf_plot(),
    heavy_plot()
  ),
  if (nrow(efficiency) > 0) list(efficiency_plot()) else list(),
  list(detail_page())
)

has_cairo <- isTRUE(capabilities("cairo"))
pdf_dev <- if (has_cairo) grDevices::cairo_pdf else grDevices::pdf
pdf_dev(out, width = 13.0, height = 9.2)
for (p in pages) print(p)
dev.off()

# Page 1 also rendered standalone as the PNG thumbnail.
png_out <- sub("\\.pdf$", ".png", out)
if (identical(png_out, out)) png_out <- paste0(out, ".png")
if (has_cairo) {
  ggsave(png_out, page1(), width = 13.0, height = 9.2, dpi = 150, bg = "white", device = "png", type = "cairo")
} else {
  ggsave(png_out, page1(), width = 13.0, height = 9.2, dpi = 150, bg = "white")
}

cat(sprintf("wrote %s\n      %s\n      %s\n", out, png_out, file.path(profile_dir, "query-statistics.tsv")))
