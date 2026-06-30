#!/usr/bin/env Rscript
# Render a bean-index query profile run directory into a statistical PDF report.
#
# Usage:
#   Rscript scripts/bean-index-query-profile.R [profile-run-dir] [out.pdf]
#
# Inputs expected in profile-run-dir:
#   query-results.tsv, query-comparison.tsv, query-summary.tsv, query-catalog.tsv,
#   environment.properties

suppressPackageStartupMessages({
  library(ggplot2)
  library(dplyr)
  library(scales)
  library(grid)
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

read_tsv <- function(path) {
  read.delim(path, sep = "\t", header = TRUE, check.names = FALSE, stringsAsFactors = FALSE)
}

read_props <- function(path) {
  if (!file.exists(path)) return(list())
  lines <- readLines(path, warn = FALSE)
  lines <- lines[nzchar(lines) & !grepl("^#", lines)]
  kv <- strsplit(lines, "=", fixed = TRUE)
  out <- list()
  for (x in kv) {
    if (length(x) >= 2) out[[x[[1]]]] <- paste(x[-1], collapse = "=")
  }
  out
}

num <- function(x) suppressWarnings(as.numeric(x))

wrap_label <- function(x, width = 42) {
  vapply(x, function(s) paste(strwrap(s, width = width), collapse = "\n"), character(1))
}

clip_text <- function(x, n = 90) {
  x <- as.character(x)
  ifelse(nchar(x) > n, paste0(substr(x, 1, n - 3), "..."), x)
}

compact_path <- function(x) {
  x <- gsub("\\\\&", "&", x)
  # Long hashes make labels unreadable. Keep enough prefix/suffix to identify the value.
  x <- gsub("([0-9a-f]{10})[0-9a-f]{24,}([0-9a-f]{8})", "\\1...\\2", x, perl = TRUE)
  x <- gsub("(addr_test1[0-9a-z]{10})[0-9a-z]{20,}([0-9a-z]{6})", "\\1...\\2", x, perl = TRUE)
  x
}

clean_tsv_fields <- function(df) {
  for (col in names(df)) {
    if (is.character(df[[col]])) {
      df[[col]] <- gsub("[\r\n\t]+", " ", df[[col]])
    }
  }
  df
}

quant <- function(x, p) {
  as.numeric(stats::quantile(x, probs = p, names = FALSE, na.rm = TRUE, type = 7))
}

results <- read_tsv(file.path(profile_dir, "query-results.tsv"))
comparison <- read_tsv(file.path(profile_dir, "query-comparison.tsv"))
summary <- read_tsv(file.path(profile_dir, "query-summary.tsv"))
catalog <- read_tsv(file.path(profile_dir, "query-catalog.tsv"))
env <- read_props(file.path(profile_dir, "environment.properties"))

catalog <- catalog %>%
  mutate(
    path = gsub("\\\\&", "&", path),
    method_path = paste(method, path),
    method_path_short = paste(method, compact_path(path)),
    route_label = paste(route_id, method_path_short, sep = "\n"),
    route_label_short = paste(route_id, clip_text(method_path_short, 88), sep = "\n")
  )

results <- results %>%
  mutate(
    elapsed_ms = num(elapsed_ms),
    bytes = num(bytes),
    slow_gt_10ms = num(slow_gt_10ms),
    sample = num(sample),
    backend = factor(backend, levels = c("lsm", "rocksdb"), labels = c("LSM", "RocksDB"))
  ) %>%
  left_join(catalog %>% select(route_id, path, method_path, method_path_short, route_label, route_label_short),
            by = "route_id")

numeric_cols <- c(
  "lsm_p50_ms", "rocksdb_p50_ms", "rocksdb_minus_lsm_p50_ms",
  "rocksdb_over_lsm_p50_ratio", "lsm_p95_ms", "rocksdb_p95_ms",
  "lsm_max_ms", "rocksdb_max_ms", "lsm_slow_gt_10ms", "rocksdb_slow_gt_10ms",
  "lsm_errors", "rocksdb_errors"
)
for (col in numeric_cols) comparison[[col]] <- num(comparison[[col]])
comparison <- comparison %>%
  left_join(catalog %>% select(route_id, path, method_path, method_path_short, route_label, route_label_short),
            by = "route_id")

for (col in c("samples", "errors", "slow_gt_10ms", "p50_ms", "p90_ms", "p95_ms", "p99_ms", "max_ms", "avg_ms", "avg_bytes")) {
  if (col %in% names(summary)) summary[[col]] <- num(summary[[col]])
}
summary <- summary %>%
  mutate(backend = factor(backend, levels = c("lsm", "rocksdb"), labels = c("LSM", "RocksDB"))) %>%
  left_join(catalog %>% select(route_id, path, method_path, method_path_short, route_label, route_label_short),
            by = "route_id")

backend_cols <- c(LSM = "#0072B2", RocksDB = "#D55E00")
category_cols <- c(
  fast = "#009E73",
  point_lookup = "#56B4E9",
  secondary_lookup = "#0072B2",
  projection = "#CC79A7",
  bounded_scan = "#E69F00",
  suspect = "#D55E00",
  known_heavy = "grey35"
)
stat_cols <- c(mean = "#000000", p50 = "#0072B2", p99 = "#D55E00", max = "grey35")

slow_ms <- if (!is.null(env$slow_ms)) as.numeric(env$slow_ms) else 10
run_id <- if (!is.null(env$run_id)) env$run_id else unique(results$run_id)[[1]]
network <- if (!is.null(env$network)) env$network else "unknown"
sample_count <- if (!is.null(env$samples)) as.integer(env$samples) else max(results$sample[results$phase == "measure"], na.rm = TRUE)
warmups <- if (!is.null(env$warmup_samples)) as.integer(env$warmup_samples) else max(results$sample[results$phase == "warmup"], na.rm = TRUE)

measured <- results %>% filter(phase == "measure")

stats <- measured %>%
  group_by(route_id, category, surface, method, path, method_path, method_path_short,
           route_label, route_label_short, backend) %>%
  summarise(
    samples = n(),
    ok = sum(grepl("^2", status)),
    errors = sum(!grepl("^2", status)),
    slow = sum(elapsed_ms > slow_ms),
    mean_ms = mean(elapsed_ms),
    sd_ms = ifelse(n() > 1, sd(elapsed_ms), 0),
    se_ms = ifelse(n() > 1, sd(elapsed_ms) / sqrt(n()), 0),
    p50_ms = quant(elapsed_ms, 0.50),
    p90_ms = quant(elapsed_ms, 0.90),
    p95_ms = quant(elapsed_ms, 0.95),
    p99_ms = quant(elapsed_ms, 0.99),
    max_ms = max(elapsed_ms),
    avg_bytes = mean(bytes, na.rm = TRUE),
    statuses = paste(sort(unique(status)), collapse = ","),
    .groups = "drop"
  )

stats_out <- stats %>%
  mutate(backend = as.character(backend)) %>%
  arrange(route_id, backend) %>%
  clean_tsv_fields()
write.table(
  stats_out,
  file.path(profile_dir, "query-statistics.tsv"),
  sep = "\t", row.names = FALSE, quote = FALSE
)

normal_categories <- c("fast", "point_lookup", "secondary_lookup", "projection")
normal_routes <- comparison %>%
  filter(
    category %in% normal_categories,
    lsm_errors == 0,
    rocksdb_errors == 0,
    lsm_slow_gt_10ms == 0,
    rocksdb_slow_gt_10ms == 0
  ) %>%
  pull(route_id)

normal_stats <- stats %>% filter(route_id %in% normal_routes)
normal_samples <- measured %>% filter(route_id %in% normal_routes)
slow_routes <- comparison %>%
  filter((lsm_slow_gt_10ms + rocksdb_slow_gt_10ms) > 0) %>%
  pull(route_id)
slow_stats <- stats %>% filter(route_id %in% slow_routes)
slow_samples <- measured %>% filter(route_id %in% slow_routes)

route_count <- nrow(catalog)
normal_count <- length(normal_routes)
slow_count <- length(slow_routes)
max_lsm_p95 <- normal_stats %>% filter(backend == "LSM") %>% pull(p95_ms) %>% max(na.rm = TRUE)
max_rocks_p95 <- normal_stats %>% filter(backend == "RocksDB") %>% pull(p95_ms) %>% max(na.rm = TRUE)
avg_ratio <- comparison %>% filter(route_id %in% normal_routes) %>% pull(rocksdb_over_lsm_p50_ratio) %>% mean(na.rm = TRUE)

cat("bean-index query profile statistical report\n")
cat(sprintf("run: %s\nprofile_dir: %s\n", run_id, profile_dir))
cat(sprintf("routes: %d; normal successful routes: %d; slow routes: %d\n", route_count, normal_count, slow_count))
cat(sprintf("writing %s\n", out))

caption <- function(extra = "") {
  base <- sprintf(
    "cardano-bean - run %s - %s - n=%d measured samples/backend/route - target %.0f ms",
    run_id, network, sample_count, slow_ms
  )
  if (nzchar(extra)) paste(base, extra, sep = " - ") else base
}

dashboard_plot <- function() {
  dash <- stats %>%
    mutate(
      p99_plot = pmax(p99_ms, 0.001),
      mean_plot = pmax(mean_ms, 0.001)
    )
  slow_label_df <- dash %>%
    filter(route_id %in% slow_routes, backend == "RocksDB") %>%
    arrange(desc(p99_ms), desc(mean_ms)) %>%
    slice_head(n = 6) %>%
    mutate(label = sprintf("%s\n%s", route_id, compact_path(path)))
  ggplot(dash, aes(x = mean_plot, y = p99_plot, colour = category, shape = backend)) +
    geom_vline(xintercept = slow_ms, linetype = "dashed", colour = "grey45") +
    geom_hline(yintercept = slow_ms, linetype = "dashed", colour = "grey45") +
    geom_point(size = 2.8, alpha = 0.88) +
    geom_text(
      data = slow_label_df,
      aes(label = label),
      size = 2.15, hjust = 1.02, vjust = 0.55, lineheight = 0.92,
      check_overlap = TRUE, show.legend = FALSE
    ) +
    scale_colour_manual(values = category_cols, name = "category") +
    scale_shape_manual(values = c(LSM = 16, RocksDB = 17), name = "backend") +
    scale_x_log10(breaks = c(0.5, 1, 2, 5, 10, 100, 1000, 10000),
                  labels = label_number(suffix = " ms")) +
    scale_y_log10(breaks = c(0.5, 1, 2, 5, 10, 100, 1000, 10000),
                  labels = label_number(suffix = " ms")) +
    labs(
      title = "bean-index query profile: mean vs p99 latency",
      subtitle = sprintf(
        "%d routes, %d successful normal routes, %d routes over %.0f ms; dashed lines mark the target",
        route_count, normal_count, slow_count, slow_ms
      ),
      x = "mean latency, log scale",
      y = "p99 latency, log scale",
      caption = caption("p99 is estimated from 10 samples, so timeout-heavy routes sit near max")
    ) +
    coord_cartesian(clip = "off") +
    theme_minimal(base_size = 12) +
    theme(
      plot.title = element_text(face = "bold", size = 18),
      legend.position = "bottom",
      panel.grid.minor = element_blank(),
      plot.margin = margin(16, 44, 12, 16)
    )
}

category_distribution_plot <- function() {
  ggplot(normal_samples, aes(x = backend, y = elapsed_ms, fill = backend)) +
    geom_boxplot(width = 0.58, outlier.alpha = 0.25) +
    geom_jitter(width = 0.10, height = 0, alpha = 0.18, size = 0.7) +
    facet_wrap(~ category, scales = "free_y") +
    scale_fill_manual(values = backend_cols, guide = "none") +
    scale_y_continuous(labels = label_number(suffix = " ms")) +
    labs(
      title = "normal successful read distributions",
      subtitle = "Suspect, known-heavy, bounded wildcard scans, and non-2xx routes excluded",
      x = NULL,
      y = "elapsed time",
      caption = caption()
    ) +
    theme_minimal(base_size = 12) +
    theme(plot.title = element_text(face = "bold"), panel.grid.minor = element_blank())
}

normal_errorbar_plot <- function() {
  df <- normal_stats %>%
    group_by(route_id, route_label_short) %>%
    mutate(route_max = max(p99_ms)) %>%
    ungroup() %>%
    arrange(route_max) %>%
    mutate(route_label_short = factor(route_label_short, levels = unique(route_label_short)))

  ggplot(df, aes(x = route_label_short, colour = backend)) +
    geom_linerange(
      aes(ymin = pmax(mean_ms - sd_ms, 0), ymax = mean_ms + sd_ms),
      position = position_dodge(width = 0.62),
      linewidth = 0.55
    ) +
    geom_point(aes(y = mean_ms), position = position_dodge(width = 0.62), size = 1.8) +
    geom_point(aes(y = p50_ms), position = position_dodge(width = 0.62), size = 1.5, shape = 1) +
    geom_point(aes(y = p99_ms), position = position_dodge(width = 0.62), size = 1.6, shape = 17) +
    coord_flip() +
    scale_colour_manual(values = backend_cols, name = NULL) +
    scale_x_discrete(labels = wrap_label) +
    scale_y_continuous(labels = label_number(suffix = " ms"), expand = expansion(mult = c(0, 0.12))) +
    labs(
      title = "normal routes: mean +/- standard deviation, p50 and p99",
      subtitle = "Dot = mean, open circle = p50, triangle = p99, vertical line = mean +/- sd",
      x = NULL,
      y = "latency",
      caption = caption()
    ) +
    theme_minimal(base_size = 8.5) +
    theme(
      plot.title = element_text(face = "bold", size = 14),
      legend.position = "bottom",
      panel.grid.major.y = element_blank(),
      axis.text.y = element_text(size = 6.2)
    )
}

ratio_plot <- function() {
  df <- comparison %>%
    filter(route_id %in% normal_routes) %>%
    mutate(
      route_label_short = factor(route_label_short, levels = route_label_short[order(rocksdb_over_lsm_p50_ratio)]),
      side = ifelse(rocksdb_over_lsm_p50_ratio >= 1, "RocksDB slower", "RocksDB faster")
    )
  ggplot(df, aes(x = route_label_short, y = rocksdb_over_lsm_p50_ratio, fill = side)) +
    geom_col(width = 0.72) +
    geom_hline(yintercept = 1, colour = "grey30", linetype = "dashed") +
    coord_flip() +
    scale_x_discrete(labels = wrap_label) +
    scale_y_continuous(labels = label_number(accuracy = 0.01)) +
    scale_fill_manual(values = c("RocksDB faster" = "#0072B2", "RocksDB slower" = "#D55E00"), name = NULL) +
    labs(
      title = "RocksDB / LSM p50 ratio for normal routes",
      subtitle = sprintf("Average ratio %.3f; values near 1 mean the backends are tied", avg_ratio),
      x = NULL,
      y = "RocksDB p50 / LSM p50",
      caption = caption()
    ) +
    theme_minimal(base_size = 8.5) +
    theme(
      plot.title = element_text(face = "bold", size = 14),
      legend.position = "bottom",
      panel.grid.major.y = element_blank(),
      axis.text.y = element_text(size = 6.2)
    )
}

slow_errorbar_plot <- function() {
  if (nrow(slow_stats) == 0) {
    return(ggplot() + annotate("text", 0, 0, label = "No route exceeded the latency target.", size = 5) + theme_void())
  }
  df <- slow_stats %>%
    group_by(route_id, route_label) %>%
    mutate(route_max = max(p99_ms)) %>%
    ungroup() %>%
    arrange(route_max) %>%
    mutate(route_label = factor(route_label, levels = unique(route_label)))
  ggplot(df, aes(x = route_label, colour = backend)) +
    geom_linerange(
      aes(ymin = pmax(mean_ms - sd_ms, 1), ymax = pmax(mean_ms + sd_ms, 1)),
      position = position_dodge(width = 0.62),
      linewidth = 0.55
    ) +
    geom_point(aes(y = mean_ms), position = position_dodge(width = 0.62), size = 2.0) +
    geom_point(aes(y = p50_ms), position = position_dodge(width = 0.62), size = 1.6, shape = 1) +
    geom_point(aes(y = p99_ms), position = position_dodge(width = 0.62), size = 1.8, shape = 17) +
    geom_hline(yintercept = slow_ms, colour = "grey25", linetype = "dashed") +
    coord_flip() +
    scale_colour_manual(values = backend_cols, name = NULL) +
    scale_x_discrete(labels = wrap_label) +
    scale_y_log10(
      breaks = c(1, 10, 100, 1000, 10000),
      labels = label_number(suffix = " ms"),
      expand = expansion(mult = c(0.02, 0.12))
    ) +
    labs(
      title = "slow routes: full path/query and statistical spread",
      subtitle = "Dot = mean, open circle = p50, triangle = p99, line = mean +/- sd; dashed line is the 10 ms target",
      x = NULL,
      y = "latency, log scale",
      caption = caption("route suffixes such as _1 map to limit=1 in the displayed query string")
    ) +
    theme_minimal(base_size = 9.5) +
    theme(
      plot.title = element_text(face = "bold", size = 14),
      legend.position = "bottom",
      panel.grid.major.y = element_blank(),
      axis.text.y = element_text(size = 7.0)
    )
}

token_leaderboard_plot <- function() {
  token_routes <- catalog %>% filter(grepl("^rich_tokens", route_id)) %>% pull(route_id)
  df <- measured %>%
    filter(route_id %in% token_routes) %>%
    mutate(route_label = factor(route_label, levels = catalog$route_label[catalog$route_id %in% token_routes]))
  stat <- stats %>%
    filter(route_id %in% token_routes) %>%
    mutate(route_label = factor(route_label, levels = catalog$route_label[catalog$route_id %in% token_routes]))
  ggplot(df, aes(x = route_label, y = pmax(elapsed_ms, 1), colour = backend)) +
    geom_jitter(width = 0.12, height = 0, alpha = 0.28, size = 1.2) +
    geom_point(data = stat, aes(y = p50_ms), position = position_dodge(width = 0.42), size = 2.2, shape = 1) +
    geom_point(data = stat, aes(y = p99_ms), position = position_dodge(width = 0.42), size = 2.4, shape = 17) +
    geom_hline(yintercept = slow_ms, colour = "grey25", linetype = "dashed") +
    coord_flip() +
    scale_colour_manual(values = backend_cols, name = NULL) +
    scale_x_discrete(labels = wrap_label) +
    scale_y_log10(
      breaks = c(1, 10, 100, 1000, 10000),
      labels = label_number(suffix = " ms")
    ) +
    labs(
      title = "Rich token leaderboard routes",
      subtitle = "The route id suffix is the requested limit: rich_tokens_most_holders_1 = GET /cnt/tokens?ranking=MOST_HOLDERS&limit=1",
      x = NULL,
      y = "sample latency, log scale",
      caption = caption("open circles are p50, triangles are p99")
    ) +
    theme_minimal(base_size = 9.5) +
    theme(
      plot.title = element_text(face = "bold", size = 14),
      legend.position = "bottom",
      panel.grid.major.y = element_blank(),
      axis.text.y = element_text(size = 7.0)
    )
}

ecdf_plot <- function() {
  ggplot(normal_samples, aes(x = elapsed_ms, colour = backend)) +
    stat_ecdf(linewidth = 0.8) +
    facet_wrap(~ category, scales = "free_x") +
    scale_colour_manual(values = backend_cols, name = NULL) +
    scale_x_continuous(labels = label_number(suffix = " ms")) +
    labs(
      title = "ECDF of successful normal read latency",
      subtitle = "A left-shifted curve is faster; all normal reads are far left of the 10 ms target",
      x = "elapsed time",
      y = "cumulative probability",
      caption = caption()
    ) +
    theme_minimal(base_size = 12) +
    theme(plot.title = element_text(face = "bold"), legend.position = "bottom")
}

slow_table_page <- function() {
  if (nrow(slow_stats) == 0) {
    lines <- "No measured samples exceeded the latency threshold."
  } else {
    df <- slow_stats %>%
      arrange(desc(p99_ms), route_id, backend) %>%
      mutate(
        line = sprintf(
          "%-9s %-42s n=%2d err=%2d slow=%2d mean=%8.1f sd=%7.1f se=%6.1f p50=%8.1f p95=%8.1f p99=%8.1f max=%8.1f",
          as.character(backend), substr(route_id, 1, 42), samples, errors, slow,
          mean_ms, sd_ms, se_ms, p50_ms, p95_ms, p99_ms, max_ms
        ),
        path_line = paste("          ", method_path)
      )
    lines <- c(
      "backend   route                                      n/err/slow and latency statistics (ms)",
      "---------------------------------------------------------------------------------------------------------------",
      as.vector(t(cbind(df$line, df$path_line)))
    )
  }
  d <- data.frame(y = rev(seq_along(lines)), label = lines)
  ggplot(d, aes(x = 0, y = y, label = label)) +
    geom_text(hjust = 0, vjust = 1, size = 2.15, family = "mono", lineheight = 0.95) +
    coord_cartesian(xlim = c(0, 1), ylim = c(0, length(lines) + 1), clip = "off") +
    labs(
      title = "slow route statistical table",
      subtitle = "Full method/path lines make suffixes explicit, e.g. _1 is limit=1 for the token leaderboard route"
    ) +
    theme_void(base_size = 10) +
    theme(
      plot.title = element_text(face = "bold", size = 15),
      plot.subtitle = element_text(colour = "grey35"),
      plot.margin = margin(18, 18, 18, 18)
    )
}

metadata_page <- function() {
  counts <- catalog %>% count(category, name = "routes") %>% arrange(desc(routes))
  count_lines <- paste(sprintf("  %-16s %3d", counts$category, counts$routes), collapse = "\n")
  lines <- c(
    sprintf("run id: %s", run_id),
    sprintf("network: %s", network),
    sprintf("profile dir: %s", profile_dir),
    sprintf("measured samples per route/backend: %d (warmups: %d)", sample_count, warmups),
    sprintf("slow threshold: %.0f ms", slow_ms),
    sprintf("routes: %d total, %d successful normal, %d over-threshold", route_count, normal_count, slow_count),
    sprintf("normal max p95: LSM %.3f ms, RocksDB %.3f ms", max_lsm_p95, max_rocks_p95),
    sprintf("normal average RocksDB/LSM p50 ratio: %.3f", avg_ratio),
    "",
    "route categories:",
    count_lines,
    "",
    "Side artifact:",
    "  query-statistics.tsv has backend/route mean, sd, se, p50, p90, p95, p99, max, errors, slow count, and full path."
  )
  d <- data.frame(y = rev(seq_along(lines)), label = lines)
  ggplot(d, aes(x = 0, y = y, label = label)) +
    geom_text(hjust = 0, vjust = 1, size = 3.0, family = "mono", lineheight = 1.0) +
    coord_cartesian(xlim = c(0, 1), ylim = c(0, length(lines) + 1), clip = "off") +
    labs(title = "profile metadata and generated artifacts") +
    theme_void(base_size = 11) +
    theme(plot.title = element_text(face = "bold", size = 16), plot.margin = margin(20, 20, 20, 20))
}

plots <- list(
  dashboard_plot(),
  normal_errorbar_plot(),
  category_distribution_plot(),
  ecdf_plot(),
  ratio_plot(),
  slow_errorbar_plot(),
  token_leaderboard_plot(),
  slow_table_page(),
  metadata_page()
)

has_cairo <- isTRUE(capabilities("cairo"))
pdf_dev <- if (has_cairo) grDevices::cairo_pdf else grDevices::pdf
pdf_dev(out, width = 12.5, height = 8.8)
for (p in plots) print(p)
dev.off()

png_out <- sub("\\.pdf$", ".png", out)
if (identical(png_out, out)) png_out <- paste0(out, ".png")
if (has_cairo) {
  ggsave(png_out, plots[[1]], width = 12.5, height = 8.8, dpi = 160, bg = "white", device = "png", type = "cairo")
} else {
  ggsave(png_out, plots[[1]], width = 12.5, height = 8.8, dpi = 160, bg = "white")
}

cat(sprintf("wrote %s, %s, and %s\n", out, png_out, file.path(profile_dir, "query-statistics.tsv")))
