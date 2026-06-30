---
type: Report
title: "bean-index query profile 20260630Trocksdb-promotion-df3eb0d0e-query-most-holders-s5-t15"
---

# bean-index query profile 20260630Trocksdb-promotion-df3eb0d0e-query-most-holders-s5-t15

Raw tidy samples:

```r
library(readr)
library(dplyr)
library(ggplot2)

samples <- read_tsv("query-results.tsv")
summary <- read_tsv("query-summary.tsv")
comparison <- read_tsv("query-comparison.tsv")

ggplot(samples |> filter(phase == "measure"),
       aes(x = backend, y = elapsed_ms, color = backend)) +
  geom_boxplot(outlier.alpha = 0.25) +
  facet_wrap(~ route_id, scales = "free_y") +
  geom_hline(yintercept = 10, linetype = "dashed") +
  coord_cartesian(ylim = c(0, NA))
```

Useful files:

- `query-results.tsv`: one row per backend/route/sample.
- `query-summary.tsv`: per backend/route percentile summary.
- `query-comparison.tsv`: LSM vs RocksDB side-by-side p50/p95/max/slow/error fields.
- `slow-samples.tsv`: measured requests exceeding 10 ms or returning non-2xx.
- `slow-routes.tsv`: route/backend summaries with at least one slow request or error.

Routes are measured from cheap categories to expensive categories. If a backend times out on a
route, it is restarted before the next route so one long synchronized handler does not contaminate
later measurements.
