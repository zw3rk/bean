# ─────────────────────────────────────────────────────────────────────────────
# forge-plots.R — the reusable per-network plot library behind the forge figures.
#
# BOTH entry points source this file and drive it:
#   • scripts/forge-metrics.R    — one network → one PDF (the historical figure).
#   • scripts/forge-aggregate.R  — many networks → ONE PDF, a column per network.
#
# The split keeps the plot construction in ONE place: `forge_prepare()` reads a
# network's CSVs and computes every data frame (stage decomposition, on-chain
# fate, relay attribution, recency-weighted means, the landed-rate sparkline),
# and the `forge_*_plot()` builders turn that prepared bundle into ggplot layers.
# The single-network script composes them exactly as before; the aggregator calls
# the SAME builders per network with shared-legend options and lays them out in a
# grid. Nothing here executes on `source()` — it only defines constants + funcs.
#
# The recency-weighted landed-rate keeps its TEXT headline (all-time / recent-N /
# ewma) and its UNICODE console sparkline; the PDF gets a PROPER ggplot sparkline
# (a mini area+line of the rolling landed-% with the last point marked) instead of
# the unicode blocks — see forge_sparkline_plot() (Task 1).
# ─────────────────────────────────────────────────────────────────────────────

# ── stage model ──────────────────────────────────────────────────────────────
# total = wake + work;  work ≈ sigma + vrf + kes + enc + append + residual.
# Listed in execution order so the stacked bar reads like a timeline (wake first).
stage_levels <- c("wake", "sigma", "vrf", "kes", "enc", "append", "residual")
stage_labels <- c(
  wake     = "wake — thread wakeup jitter",
  sigma    = "σ-lookup — pool-distribution stream",
  vrf      = "VRF — leader eval",
  kes      = "pre-sign/body + KES — evolve, gate, tip, body, header, then Sum6Kes.sign",
  enc      = "encode + hash + era-wrap",
  append   = "ChainDB append",
  residual = "residual — nonce / mempool / dispatch"
)
# Okabe–Ito colourblind-safe palette, one colour per stage.
stage_colors <- c(
  wake = "#999999", sigma = "#E69F00", vrf = "#56B4E9", kes = "#D55E00",
  enc = "#009E73", append = "#0072B2", residual = "#CC79A7"
)
# Short axis labels for the stage-means bar (the narrow column has no room for the
# full descriptions — those stay in the donut legend).
stage_short <- c(wake = "wake", sigma = "σ-lookup", vrf = "VRF", kes = "body+KES",
                 enc = "encode", append = "ChainDB append", residual = "residual")

# ── body+KES sub-stage model (WP3b) ──────────────────────────────────────────
# When a forge-stage-detail-<net>.csv sibling is present, the single honest "body+KES" bucket
# (the `kes` stage) is DECOMPOSED into the seven timing boundaries ForgeLoop measures between the
# leadership check and the block bytes (RCA lode/reports/2026-07-04-forge-aggregate-rca.md §RCA 2).
# Absent that file, the coarse `kes` bucket is kept — the split is strictly opt-in / data-driven.
# The `*_ms` column for each level lives in the detail CSV (see forge_prepare()).
kes_sub_levels <- c("kes_evolve", "forge_gate", "tip_read", "body_build",
                    "body_hash_or_cert", "header_body", "kes_sign")
kes_sub_short <- c(kes_evolve = "KES evolve", forge_gate = "forge gate", tip_read = "tip read",
                   body_build = "body build", body_hash_or_cert = "body hash/cert",
                   header_body = "header body", kes_sign = "KES sign")
kes_sub_labels <- c(
  kes_evolve        = "KES evolve — period check + evolveTo",
  forge_gate        = "forge gate — forgeableAtSlot",
  tip_read          = "tip read — chainDb.tip()",
  body_build        = "body build — BlockForge.body(txs)",
  body_hash_or_cert = "body hash/cert — hash + Dijkstra cert select",
  header_body       = "header body — BlockForge.headerBody",
  kes_sign          = "KES sign — Sum6Kes.sign")
# Shades in the `kes`-orange family so a reader still sees "this is the body+KES region", now split.
kes_sub_colors <- c(
  kes_evolve = "#7F2704", forge_gate = "#A63603", tip_read = "#D94801",
  body_build = "#F16913", body_hash_or_cert = "#FD8D3C", header_body = "#FDAE6B",
  kes_sign = "#FDD0A2")
# The COMBINED stage model used by the split mean-time bar: wake·σ·VRF, the seven kes sub-stages in
# place of the single `kes`, then encode·append·residual — a complete slot→bytes decomposition.
all_stage_levels <- c("wake", "sigma", "vrf", kes_sub_levels, "enc", "append", "residual")
all_stage_short  <- c(stage_short[c("wake", "sigma", "vrf")], kes_sub_short,
                      stage_short[c("enc", "append", "residual")])
all_stage_colors <- c(stage_colors[c("wake", "sigma", "vrf")], kes_sub_colors,
                      stage_colors[c("enc", "append", "residual")])
all_stage_labels <- c(stage_labels[c("wake", "sigma", "vrf")], kes_sub_labels,
                      stage_labels[c("enc", "append", "residual")])

# ── recency half-life (ONE knob) ─────────────────────────────────────────────
# A single exponential half-life (in forges) drives BOTH recency-weighted views: the
# stage-time means/donut (Row 2) AND the landed-rate EWMA in the headline. Weight of a forge
# `n` forges before the newest is 0.5^(n / RECENCY_HALF_LIFE). This is only about the two
# EXPONENTIAL weights — the hard display windows (the timeline's "last 40", the landed
# "recent-20" trailing figure) are separate display choices and are set where they are used.
RECENCY_HALF_LIFE <- 10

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
  # FIX 3(ii): ONE unified label for a forge with no DECIDED on-chain fate yet — whether that is
  # "too recent for Koios" (preview/preprod) or "not yet in the KleioScan decided CSV / no source"
  # (leios). Rolling the old "unknown (too recent)" and "no Leios outcome source" into a single
  # "outcome pending" keeps the on-chain legend IDENTICAL across all three networks.
  unknown = "outcome pending"
)

# ── relay-vs-direct diffusion attribution (Package D, #88) ────────────────────
path_levels <- c("relay", "both", "direct", "none", "unknown")
path_colors <- c(relay = "#009E73", both = "#CC79A7", direct = "#0072B2",
                 none = "grey60", unknown = "grey80")
path_labels <- c(relay = "relay-egress", both = "relay + direct", direct = "direct-peer",
                 none = "no recorded path", unknown = "unknown (pre-A1 CSV)")

# ── direct-vs-swarm propagation marker colours (relay overlay #99, colour split) ──
# The Panel-A propagation markers split by the ORIGIN of each diffusion event: the producer's OWN
# direct announce/pull to its peers (BLACK) vs anything the fly RELAY SWARM carried — the relay's
# announce and the external/swarm pulls off it (ORANGE). So the eye separates "we reached the network
# directly" from "the swarm carried it," left→right along the same slot-relative axis. These are two
# FIXED colours, not a colour SCALE: the sole scale_colour_manual is the on-chain fate legend (one
# colour scale per ggplot), so the markers are drawn as two fixed-colour layers and the shared shape
# legend keys are tinted to match via override.aes.
DIRECT_MARKER_COLOUR <- "#000000"  # producer-direct announce/pull
SWARM_MARKER_COLOUR  <- "#E8600C"  # relay/swarm-mediated announce + pulls (a deep orange, distinct
                                   # from the pale "orange" 100 ms guide vline)

# ── pool → ticker map ─────────────────────────────────────────────────────────
# The forge-metrics `pool` column is the first 16 hex of the pool's COLD verification key (what
# ProducerService writes). scripts/pool-tickers.csv is a small DERIVED, PUBLIC lookup — pool_id_hex
# (that same 16-hex prefix) → ticker (BEAN1-10 / JAVA0-9) — built from the pools' cold vkeys; pool
# ids are public, so the mapping is safe to commit (the KEYS never are). bean's 20 pools share cold
# keys across preview/preprod/leios, so ONE map covers every network.
#
# `.forge_plots_dir` = the directory of the ENTRY script (forge-metrics.R / forge-aggregate.R),
# which is scripts/ — the same dir this file and pool-tickers.csv live in. So the map is found next
# to the scripts regardless of the caller's cwd; FORGE_TICKERS_CSV overrides the path (tests).
.forge_plots_dir <- local({
  a <- commandArgs(FALSE)
  f <- sub("^--file=", "", grep("^--file=", a, value = TRUE))
  if (length(f)) dirname(normalizePath(f[[1]])) else getwd()
})

# Load the pool_id_hex→ticker map as a named character vector (names = lowercased 16-hex prefixes,
# values = tickers). Returns an empty vector when no map is found, so the report degrades to short
# hex exactly as before. Absent/malformed files never error the report (telemetry, not correctness).
forge_load_tickers <- function(path = NULL) {
  if (is.null(path) || !nzchar(path)) path <- Sys.getenv("FORGE_TICKERS_CSV", "")
  if (!nzchar(path)) path <- file.path(.forge_plots_dir, "pool-tickers.csv")
  if (!file.exists(path)) return(setNames(character(0), character(0)))
  m <- tryCatch(read.csv(path, stringsAsFactors = FALSE, strip.white = TRUE),
                error = function(e) NULL)
  if (is.null(m) || !all(c("pool_id_hex", "ticker") %in% names(m)) || nrow(m) == 0) {
    return(setNames(character(0), character(0)))
  }
  keys <- tolower(substr(as.character(m$pool_id_hex), 1, 16))
  vals <- as.character(m$ticker)
  ok <- nzchar(keys) & nzchar(vals) & !is.na(keys) & !is.na(vals)
  setNames(vals[ok], keys[ok])
}

# ── #152: authoritative on-chain verdicts + superseded follow-back ────────────
# forge-adoption-authoritative-<net>.csv (block_no,hash,status,checked_at; status ∈
# ADOPTED|ORPHANED|UNKNOWN) is written by the Java ForgeAdoptionAuthoritativeMain via the #150
# ForgeAdoptionOracle (Koios/KleioScan). It is the HEADLINE win-rate source of truth, replacing the
# proven-broken follow-back ledger (which reported ~0% on a stranded producer). We map its status to
# the forge-outcomes `outcome` vocabulary so the EXISTING hash-keyed fate join + landed-rate headline
# consume it unchanged:  ADOPTED → landed ; ORPHANED → orphaned ; UNKNOWN/blank → unknown (pending).
# loss_kind (vrf/propagation) is joined separately from forge-outcomes, so orphans keep their
# inherent/fixable split. Returns data.frame(block, hash, outcome) or NULL (absent/malformed).
forge_load_authoritative <- function(path) {
  if (is.null(path) || !file.exists(path)) return(NULL)
  # FORCE the hash column to character: read.csv type-infers an all-numeric-hex hash (no a–f) as a
  # NUMBER, silently dropping its leading zeros so it no longer matches a character-typed hash from
  # another CSV — which would break the per-hash merge/join below. colClasses pins it defensively.
  a <- tryCatch(
    read.csv(path, stringsAsFactors = FALSE, strip.white = TRUE,
             colClasses = c(hash = "character")),
    error = function(e) NULL)
  if (is.null(a) || nrow(a) == 0 || !all(c("block_no", "hash", "status") %in% names(a))) return(NULL)
  st <- toupper(trimws(as.character(a$status)))
  outcome <- ifelse(st == "ADOPTED", "landed", ifelse(st == "ORPHANED", "orphaned", "unknown"))
  data.frame(block = a$block_no, hash = as.character(a$hash), outcome = outcome,
             stringsAsFactors = FALSE)
}

# The HEADLINE adoption fate, N2N-wire PRIMARY with Koios/KleioScan FALLBACK. The wire-native
# N2NAdoptionOracle (forge-adoption-n2n-<net>.csv) asks live consensus nodes over ChainSync
# findIntersect "is this forged block on your chain?" — real-time, no indexer lag, works on leios.
# It is authoritative WHERE CONFIDENT (landed/orphaned); wherever it is UNKNOWN (e.g. an unreachable
# upstream, or a block deeper than the orphan-depth guard) the per-block Koios/KleioScan authoritative
# verdict fills in, so coverage can only MATCH or IMPROVE, never regress. A live 60-block preprod
# validation showed ZERO N2N-vs-Koios contradictions and 2 blocks N2N resolved that Koios still had
# pending (the wire beat the indexer). Absent the N2N CSV ⇒ exactly the old authoritative-only
# behaviour (older PDFs unchanged), and both share forge_load_authoritative's schema/parse.
forge_load_adoption <- function(n2ncsv, authcsv) {
  auth <- forge_load_authoritative(authcsv)
  n2n  <- forge_load_authoritative(n2ncsv)
  if (is.null(n2n))  return(auth)   # no wire verdicts yet → pure Koios/KleioScan (backward compatible)
  if (is.null(auth)) return(n2n)    # no indexer verdicts → wire only
  # N2N wins per-hash wherever it is CONFIDENT; the rest keep the authoritative (fallback) outcome.
  conf    <- n2n[n2n$outcome != "unknown", , drop = FALSE]
  by_hash <- setNames(conf$outcome, as.character(conf$hash))
  base    <- auth
  hit     <- as.character(base$hash) %in% names(by_hash)
  base$outcome[hit] <- unname(by_hash[as.character(base$hash)[hit]])
  # A block N2N confidently decided but the authoritative CSV never listed → append it.
  extra <- conf[!(as.character(conf$hash) %in% as.character(auth$hash)), , drop = FALSE]
  if (nrow(extra) > 0) base <- rbind(base, extra)
  base
}

# The SUPERSEDED follow-back adoption rate from the producer's forge-adoption-ledger-<net>.csv (the
# proven-broken tracker): adopted / eligible-led. Kept ONLY to DISPLAY it — clearly LABELLED
# unreliable/superseded — so a reader can see the old number without trusting it. Returns a
# "N% (M/K)" string, or NULL when the file/columns are absent.
forge_followback_rate <- function(path) {
  if (is.null(path) || !file.exists(path)) return(NULL)
  f <- tryCatch(read.csv(path, stringsAsFactors = FALSE, strip.white = TRUE), error = function(e) NULL)
  if (is.null(f) || nrow(f) == 0 || !all(c("eligible_led", "adopted") %in% names(f))) return(NULL)
  # FORGE-7: a forged slot now emits a pending row on the forge AND a resolved row on the verdict,
  # both keyed by the same hash. Dedupe by hash keeping the LAST occurrence (the verdict supersedes
  # the pending), else a resolved slot would double-count the eligible-led denominator. Rows with no
  # hash (non-forged skips) are never deduped.
  if ("hash" %in% names(f)) {
    h <- trimws(as.character(f$hash))
    f <- f[h == "" | !duplicated(h, fromLast = TRUE), , drop = FALSE]
  }
  elig <- tolower(trimws(as.character(f$eligible_led))) == "true"
  if (!any(elig)) return(NULL)
  adopted <- sum(tolower(trimws(as.character(f$adopted[elig]))) == "true")
  n <- sum(elig)
  sprintf("%.0f%% (%d/%d)", 100 * adopted / n, adopted, n)
}

# ── pool label helper ────────────────────────────────────────────────────────
# Render a COMPACT per-pool label for the timeline gutter: the TICKER wins when the pool's 16-hex
# PREFIX is a key in `tickers` (the CSV truncates the id to 16, so we match on that prefix); a value
# that already looks like a ticker (BEAN1 / JAVA0 — not long hex) is shown verbatim; an unknown raw
# hex id is shortened to its first 8 chars (enough to tell pools apart). So an unmapped pool always
# falls back to the short hex — never an error, never a blank.
forge_pool_label <- function(pool, tickers = NULL) {
  p <- as.character(pool)
  p[is.na(p)] <- ""
  is_hex <- grepl("^[0-9a-fA-F]{12,}$", p)          # a long hex id → shorten; else already friendly
  out <- ifelse(is_hex, substr(p, 1, 8), p)
  if (!is.null(tickers) && length(tickers)) {        # id→ticker map: match on the 16-hex prefix
    key <- tolower(substr(p, 1, 16))
    hit <- key %in% names(tickers)
    out[hit] <- unname(tickers[key[hit]])
  }
  out
}

# ── WP1: run-provenance helpers ───────────────────────────────────────────────
# Compact one-liner of the fields WP1 asks the report to surface — bundle_sha, protocol_major,
# resolved_era, leios_produce, forge_veto_mode — so a reader can tell (e.g.) whether Leios timings
# were measured under Conway or Dijkstra WITHOUT reading shell scripts. For leios the run CSV carries
# major=11 / era=Conway / leios_produce=false; this renders exactly those values from the data.
forge_provenance_line <- function(prov) {
  if (is.null(prov)) return(NULL)
  sv <- function(s) if (is.null(s) || length(s) == 0 || is.na(s) || !nzchar(s)) "?" else s
  short <- function(s) { s <- sv(s); if (s == "?") s else substr(s, 1, 9) }
  paste(c(
    sprintf("bundle %s", short(prov$bundle_sha)),
    sprintf("major %s", sv(prov$protocol_major)),
    sprintf("era %s", sv(prov$resolved_era)),
    sprintf("leios_produce=%s", sv(prov$leios_produce)),
    sprintf("veto=%s", sv(prov$forge_veto_mode)),
    sprintf("rank=%s", sv(prov$peer_rank)),
    sprintf("pipe=%s", sv(prov$follow_pipeline_depth))), collapse = "  ·  ")
}

# A small metadata block (NOT on the dense timeline) listing the provenance line for each network
# that has one. `provs` is a list of provenance lists (NULL entries skipped); `labels` names them.
# Returns NULL when no network has provenance — callers then compose exactly as before.
forge_provenance_plot <- function(provs, labels) {
  lines <- unlist(Map(function(pv, nm)
    if (is.null(pv)) NULL else sprintf("%-8s %s", nm, forge_provenance_line(pv)),
    provs, labels), use.names = FALSE)
  if (!length(lines)) return(NULL)
  df <- data.frame(y = rev(seq_along(lines)), text = lines, stringsAsFactors = FALSE)
  ggplot(df, aes(x = 0, y = y, label = text)) +
    geom_text(hjust = 0, vjust = 0.5, family = "mono", size = 3.0, colour = "grey20") +
    scale_x_continuous(limits = c(0, 1), expand = expansion(mult = c(0, 0))) +
    scale_y_continuous(expand = expansion(mult = c(0.35, 0.9))) +
    labs(title = "run provenance") +
    theme_void(base_size = 12) +
    theme(plot.title = element_text(face = "bold", size = 10, hjust = 0),
          plot.margin = margin(4, 8, 4, 8))
}

# ── prepare: read a network's CSVs, compute every data frame + console summary ──
# Returns a bundle `P` the forge_*_plot() builders consume. `verbose=TRUE` prints
# the same console summaries the single-network script (and its golden test) expect;
# the aggregator passes verbose=FALSE to keep multi-network runs quiet.
forge_prepare <- function(csv, dcsv = NULL, ocsv = NULL, rcsv = NULL, rdcsv = NULL,
                          wcsv = NULL, pcsv = NULL, sdcsv = NULL, timeline_n = NULL,
                          verbose = TRUE) {
  if (is.null(dcsv)) dcsv <- sub("forge-metrics", "forge-diffusion", csv)
  if (is.null(ocsv)) ocsv <- sub("forge-metrics", "forge-outcomes", csv)
  if (is.null(rcsv)) rcsv <- sub("forge-metrics", "forge-restarts", csv)
  # #99: the RELAY fan-out diffusion CSV (relay-diffusion-<net>.csv), written by the fly relay's
  # RelayDiffusionRecorder. Optional + data-driven — absent ⇒ the timeline is exactly as before.
  if (is.null(rdcsv)) rdcsv <- sub("forge-metrics", "relay-diffusion", csv)
  if (is.null(wcsv)) wcsv <- sub("forge-metrics", "relay-wavefront", csv)  # #4 intra-swarm wavefront
  # #170 (Lat-2): the per-PULL detail sibling (forge-pull-detail-<net>.csv) — who pulled each forged
  # block, the RTT to them (from the shared KeepAlive tracker), and the path (relay|ext|swarm).
  # Optional + data-driven: absent ⇒ the timeline is exactly as before (we simply don't annotate the
  # first-pull identity), so an old producer's CSV set still renders unchanged.
  pdcsv <- sub("forge-metrics", "forge-pull-detail", csv)
  # WP1 run provenance (forge-run-<net>.csv) + WP3b stage detail (forge-stage-detail-<net>.csv):
  # both OPTIONAL producer v2 artifacts. Absent ⇒ the figure is exactly as before; present ⇒ they
  # add the provenance block + the body+KES split. Derived as siblings of the metrics CSV.
  if (is.null(pcsv))  pcsv  <- sub("forge-metrics", "forge-run", csv)
  if (is.null(sdcsv)) sdcsv <- sub("forge-metrics", "forge-stage-detail", csv)
  # FIX 3(i): the KleioScan-decided adoption verdicts for a net with no Koios instance (leios). The
  # adoption watcher (watch-forge-adoption-leios.sh) writes forge-adoption-decided-<net>.csv with
  # columns block_no,verdict,slot,our_hash,canonical_hash — verdict ADOPTED (our_hash == canonical)
  # or ORPHANED (a competing block won that height). Optional + data-driven, a metrics sibling.
  adcsv <- sub("forge-metrics", "forge-adoption-decided", csv)
  # #152: the AUTHORITATIVE on-chain verdicts (headline win-rate truth) + the SUPERSEDED follow-back.
  authcsv <- sub("forge-metrics", "forge-adoption-authoritative", csv)
  # N2N wire-native verdicts — now the PRIMARY headline source, with authcsv as the per-block fallback.
  n2ncsv  <- sub("forge-metrics", "forge-adoption-n2n", csv)
  flcsv   <- sub("forge-metrics", "forge-adoption-ledger", csv)
  net_label <- sub("^forge-metrics-", "", sub("\\.csv$", "", basename(csv)))
  # Prefer the Koios outcomes CSV (richer — it carries loss_kind for the VRF-vs-propagation split).
  # Only when it is absent do we fall back to the KleioScan decided verdicts (leios), mapping them
  # into the SAME forge-outcomes schema so the existing hash-keyed fate join handles both identically:
  #   ADOPTED  → outcome "landed";  ORPHANED → outcome "orphaned"  (no loss_kind — a hash compare
  #   cannot tell a VRF tiebreak from a propagation race, so it stays a plain orphan).
  outcomes <- if (file.exists(ocsv)) read.csv(ocsv, stringsAsFactors = FALSE) else NULL
  if (is.null(outcomes) && file.exists(adcsv)) {
    ad <- tryCatch(read.csv(adcsv, stringsAsFactors = FALSE, strip.white = TRUE), error = function(e) NULL)
    if (!is.null(ad) && nrow(ad) > 0 && all(c("block_no", "verdict", "our_hash") %in% names(ad))) {
      v <- toupper(trimws(as.character(ad$verdict)))
      outcomes <- data.frame(
        block = ad$block_no, hash = as.character(ad$our_hash),
        outcome = ifelse(v == "ADOPTED", "landed", "orphaned"),
        loss_kind = NA_character_, stringsAsFactors = FALSE)
      if (verbose) cat(sprintf(
        "adoption verdicts: %d decided from %s → %d landed, %d orphaned (KleioScan)\n",
        nrow(outcomes), basename(adcsv), sum(v == "ADOPTED"), sum(v != "ADOPTED")))
    }
  }

  # #152: PREFER the authoritative on-chain verdicts as the landed/orphaned fate (the headline win
  # rate). forge-outcomes stays the loss_kind source: the `outcome` is OVERRIDDEN from the
  # authoritative status, but each orphan's loss_kind (vrf/propagation) is JOINED from the
  # forge-outcomes we just read, so the inherent/fixable split is preserved. Absent authoritative
  # CSV ⇒ exactly the old behaviour (forge-outcomes → KleioScan-decided), so old PDFs are unchanged.
  authoritative <- forge_load_adoption(n2ncsv, authcsv)
  if (!is.null(authoritative)) {
    lk <- NULL
    if (!is.null(outcomes) && all(c("loss_kind", "hash") %in% names(outcomes))) {
      lk <- setNames(as.character(outcomes$loss_kind), as.character(outcomes$hash))
    }
    # Default a missing loss_kind to "" (the forge-outcomes.sh convention), NOT NA: refine_fate()
    # treats an "unknown" outcome with an NA loss_kind as NA → the raw-fallback then mislabels it
    # "orphaned". "" keeps a pending (UNKNOWN) forge pending and an unclassified orphan an orphan.
    joined <- if (is.null(lk)) rep("", nrow(authoritative)) else unname(lk[as.character(authoritative$hash)])
    joined[is.na(joined)] <- ""
    authoritative$loss_kind <- joined
    outcomes <- authoritative
    if (verbose) cat(sprintf(paste0(
      "authoritative on-chain verdicts: %d from %s → %d landed, %d orphaned, %d pending ",
      "(N2N wire PRIMARY [%s] + Koios/KleioScan fallback — HEADLINE source of truth)\n"),
      nrow(authoritative), basename(authcsv), sum(authoritative$outcome == "landed"),
      sum(authoritative$outcome == "orphaned"), sum(authoritative$outcome == "unknown"),
      basename(n2ncsv)))
  }
  # #152: the superseded follow-back adoption rate — shown but labelled unreliable so it is never
  # trusted (it is the proven-broken tracker that reported ~0%). NULL when the ledger CSV is absent.
  followback_rate <- forge_followback_rate(flcsv)

  if (!file.exists(csv)) stop(sprintf("no such file: %s (run a forge first)", csv))
  f <- read.csv(csv, stringsAsFactors = FALSE)
  if (nrow(f) == 0) stop("forge-metrics.csv has no rows yet — wait for a forge.")

  # Full chronological set — drives the recency-weighted means (donut), the console summary,
  # and the headline land-rate (ALL forges). The timeline is windowed to the most recent
  # FORGE_TIMELINE_N forges for on-screen readability; the means still see the whole history.
  ord_all <- f %>% arrange(slot) %>% mutate(row = row_number())
  # block_no is the forge key/label, but it is NOT unique when a producer forges multiple competing
  # blocks at the same height on private forks it later orphans (routine on magic-164/leios; rare on
  # preview/preprod where blocks mostly land). make.unique() disambiguates duplicates in slot order
  # (a NO-OP when block_no is already unique, so preview/preprod fate + labels are unchanged) so the
  # factor levels / weight-map names below stay unique. Built from ord_all (sorted) so the same
  # make.unique() call on the row data (long, below) yields the identical disambiguation.
  forge_order_all <- make.unique(as.character(ord_all$block_no))

  # Timeline window: most recent N forges, re-numbered row 1..N (oldest-in-window at the bottom).
  # FORGE_TIMELINE_N=0 (or unset→40) shows them all. Means/donut are unaffected (full history).
  if (is.null(timeline_n)) {
    timeline_n <- suppressWarnings(as.integer(Sys.getenv("FORGE_TIMELINE_N", "40")))
  }
  if (is.na(timeline_n) || timeline_n <= 0) timeline_n <- nrow(ord_all)
  ord <- ord_all %>% tail(timeline_n) %>% mutate(row = row_number())
  forge_order <- as.character(ord$block_no)              # y-axis labels stay block_no
  rowmap   <- setNames(ord$row, forge_order)             # block_no fallback maps
  totalmap <- setNames(ord$total_ms, forge_order)
  # WP5.3: hash-keyed row/total maps for the diffusion overlay — stable when block_no duplicates on
  # leios private forks. Built only when the metrics rows carry a usable hash (else block_no is used).
  ord_has_hash <- "hash" %in% names(ord) && any(nzchar(as.character(ord$hash)))
  rowmap_h   <- if (ord_has_hash) setNames(ord$row, as.character(ord$hash)) else NULL
  totalmap_h <- if (ord_has_hash) setNames(ord$total_ms, as.character(ord$hash)) else NULL

  # ── node restarts → row-boundary markers (optional) ────────────────────────
  restarts <- NULL          # data.frame(y, version, short, ts) for the markers
  running_version <- NULL   # the latest deployed version, appended to the caption
  if (file.exists(rcsv) && "ts_iso" %in% names(ord)) {
    rr <- tryCatch(read.csv(rcsv, stringsAsFactors = FALSE, strip.white = TRUE), error = function(e) NULL)
    has_cols <- !is.null(rr) && all(c("ts_iso", "version") %in% names(rr)) && nrow(rr) > 0
    if (has_cols) {
      trim <- function(x) gsub("[[:space:]]+$", "", gsub("^[[:space:]]+", "", as.character(x)))
      rr$ts_iso  <- trim(rr$ts_iso)
      rr$version <- trim(rr$version)
      rt <- as.POSIXct(rr$ts_iso, format = "%Y-%m-%dT%H:%M:%OS", tz = "UTC")
      ft <- as.POSIXct(trim(ord$ts_iso), format = "%Y-%m-%dT%H:%M:%OS", tz = "UTC")
      ok <- !is.na(rt)
      if (any(ok) && all(!is.na(ft))) {
        running_version <- rr$version[ok][which.max(rt[ok])]
        ys <- sapply(rt[ok], function(t) sum(ft <= t) + 0.5)
        df <- data.frame(
          y = ys, version = rr$version[ok],
          ts = format(rt[ok], "%H:%M", tz = "UTC"), stringsAsFactors = FALSE)
        df$short <- substr(sub("-.*$", "", df$version), 1, 9)
        df <- df[df$y > 0.5 & df$y < nrow(ord) + 0.5, , drop = FALSE]
        if (nrow(df) > 0) restarts <- df
      }
    }
  }

  # ── on-chain fate, precomputed once, aligned to ord_all (slot order) ─────────
  # WP5.3 (duplicate Leios heights): key the fate join on the block HASH, not raw block_no. On
  # magic-164/leios a producer forges competing blocks at the SAME height on private forks it later
  # orphans, so block_no is NOT unique; a block_no-keyed join would collapse or mis-assign those.
  # The metrics + outcomes CSVs both carry a full hash, so we join on it (falling back to block_no
  # only for a legacy CSV without a usable hash column). For preview/preprod — where each block_no
  # maps 1:1 to one hash — this is byte-identical to the old block_no join.
  refine_fate <- function(o, k) {
    ifelse(o == "landed", "landed",
      ifelse(k == "vrf", "vrf_lost",
        ifelse(k == "propagation", "prop_lost",
          ifelse(o == "unknown", "unknown", "orphaned"))))
  }
  fate_all_vec <- if (is.null(outcomes)) {
    factor(rep("unknown", nrow(ord_all)), levels = outcome_levels)
  } else {
    kind <- if ("loss_kind" %in% names(outcomes)) as.character(outcomes$loss_kind) else rep(NA, nrow(outcomes))
    refined <- refine_fate(as.character(outcomes$outcome), kind)
    use_hash <- "hash" %in% names(ord_all) && "hash" %in% names(outcomes) &&
      any(nzchar(as.character(ord_all$hash)))
    if (use_hash) {
      om <- setNames(refined, as.character(outcomes$hash)); keys <- as.character(ord_all$hash)
    } else {
      om <- setNames(refined, as.character(outcomes$block)); keys <- as.character(ord_all$block_no)
    }
    raw <- ifelse(keys %in% names(om), unname(om[keys]), "unknown")
    raw[!(raw %in% outcome_levels)] <- "orphaned"
    factor(raw, levels = outcome_levels)
  }

  # FIX 3(ii): the "unknown" fate is now the SINGLE unified "outcome pending" label (set in the global
  # outcome_labels) for EVERY network — a forge either has a decided fate (landed / orphaned / lost-*)
  # or it is pending (too recent for Koios, or not yet in the KleioScan decided CSV, or no source at
  # all). We no longer relabel it per-network, so the on-chain legend is IDENTICAL across preview /
  # preprod / leios. The timeline legend uses P$outcome_labels (== outcome_labels).
  out_labels <- outcome_labels
  if (is.null(outcomes) && verbose) cat(sprintf(
    "on-chain fate: no outcome source for '%s' (Koios/KleioScan skipped or CSV absent)\n", net_label))
  if (verbose) cat(sprintf(
    "on-chain legend: undecided forges labelled '%s' (unified across networks)\n", out_labels["unknown"]))

  # ── recency-weighted landed rate + sparkline (Task 1: text kept, unicode → ggplot) ──
  land_rate <- ""       # PDF subtitle text (NO unicode sparkline — that goes to the console)
  roll_frac <- numeric(0)  # rolling landed-% samples, in [0,1], driving BOTH sparklines
  if (!is.null(outcomes)) {
    fate_all <- fate_all_vec
    nl <- sum(fate_all == "landed")
    nfo <- length(forge_order_all)
    RECENT_N <- min(20L, nfo)
    LANDED_HALF_LIFE <- RECENCY_HALF_LIFE            # shared exponential half-life (one knob)
    # PENDING-SKEW FIX: an "unknown"/pending forge is NOT yet decided, so it must never sit in a rate
    # DENOMINATOR — a run of recent still-pending forges would otherwise drag every landed-% toward 0.
    # EVERY landed-rate view (win rate, recent-N, EWMA, rolling sparkline) is computed over DECIDED
    # forges only (landed + orphaned); pending is reported separately as a count. (win_decided already
    # excluded pending for the primary headline; this extends the same rule to the other percentages.)
    n_orph <- sum(fate_all %in% c("orphaned", "vrf_lost", "prop_lost"))
    decided <- nl + n_orph
    win_decided <- if (decided > 0) 100 * nl / decided else 0
    landed_dec <- as.integer(                        # oldest→newest, DECIDED forges only
      fate_all[fate_all %in% c("landed", "orphaned", "vrf_lost", "prop_lost")] == "landed")
    ndec <- length(landed_dec)
    RECENT_DISP_N <- min(40L, ndec)                  # headline recent-window: last-40 DECIDED forges
    recent_rate <- if (ndec > 0) 100 * mean(tail(landed_dec, RECENT_DISP_N)) else 0
    if (ndec > 0) {
      wj <- 0.5 ^ ((ndec - seq_len(ndec)) / LANDED_HALF_LIFE)
      ewma_rate <- 100 * sum(wj * landed_dec) / sum(wj)
    } else ewma_rate <- 0
    # Rolling landed-% over a sliding window of DECIDED forges, sampled to ≤28 cells → the sparkline.
    roll_w <- max(5L, RECENT_N)
    if (ndec >= roll_w) {
      ends <- unique(round(seq(roll_w, ndec, length.out = min(28L, ndec - roll_w + 1L))))
      roll_frac <- vapply(ends, function(e) mean(landed_dec[(e - roll_w + 1L):e]), numeric(1))
    } else if (ndec > 0) {
      roll_frac <- cumsum(landed_dec) / seq_len(ndec)
    }
    # unicode sparkline — CONSOLE ONLY (a terminal has no ggplot); the PDF uses forge_sparkline_plot().
    spark_lvls <- c("▁", "▂", "▃", "▄", "▅", "▆", "▇", "█")
    spark <- if (length(roll_frac))
      paste(spark_lvls[pmin(8L, pmax(1L, ceiling(roll_frac * 8)))], collapse = "") else ""
    # #152: when the AUTHORITATIVE on-chain verdicts drive the fate, the HEADLINE is the win rate over
    # DECIDED blocks (landed / (landed + orphaned)) — pending is a separate bucket, NOT folded into the
    # denominator (the exact defect that let the follow-back report ~0%). We also surface the source
    # and, when present, the superseded follow-back number LABELLED unreliable. Absent authoritative
    # CSV ⇒ the decided-basis "N/M decided landed · win%…" subtitle (pending never in the denominator).
    # COMPACT PDF subtitle (fits the panel width): rate · counts · recent-N · ewma. The source
    # attribution and the superseded follow-back number stay in the width-free verbose CONSOLE line
    # below (they overflowed the subtitle and got truncated).
    subtitle_fmt <- "rate %.0f%% (landed %d, pending %d, decided %d)  ·  recent-%d %.0f%%  ·  ewma %.0f%%"
    if (!is.null(authoritative)) {
      land_rate <- sprintf(subtitle_fmt,
        win_decided, nl, nfo - decided, decided, RECENT_DISP_N, recent_rate, ewma_rate)
    } else {
      land_rate <- sprintf(subtitle_fmt,
        win_decided, nl, nfo - decided, decided, RECENT_DISP_N, recent_rate, ewma_rate)
    }
    if (verbose && !is.null(authoritative)) cat(sprintf(paste0(
      "\nforge win rate (authoritative): %.0f%% (landed %d / decided %d)  ·  pending %d",
      "%s\n"),
      win_decided, nl, decided, nfo - decided,
      if (!is.null(followback_rate)) sprintf("  ·  follow-back %s (unreliable — superseded)", followback_rate) else ""))
    if (verbose) cat(sprintf(
      paste0("\nforge landed-rate: decided %.0f%% (%d/%d)  ·  recent-%d %.0f%%  ·  ",
             "ewma(hl=%d) %.0f%%\n  trend %s\n"),
      win_decided, nl, decided, RECENT_DISP_N, recent_rate, LANDED_HALF_LIFE, ewma_rate, spark))
  }
  # The windowed timeline shows the last nrow(ord) forges = the tail of ord_all (fate_all_vec order).
  outc <- data.frame(row = ord$row, outcome = tail(fate_all_vec, nrow(ord)))

  # ── relay-vs-direct diffusion attribution (Package D) ────────────────────────
  attrib_landed <- NULL
  relay_share_headline <- ""
  have_relay_cols <- FALSE
  if (file.exists(dcsv)) {
    da <- tryCatch(read.csv(dcsv, stringsAsFactors = FALSE, fill = TRUE), error = function(e) NULL)
    if (!is.null(da) && nrow(da) > 0 && "block_no" %in% names(da)) {
      have_relay_cols <- all(c("relay_n_pulls", "relay_announce_ms") %in% names(da))
      numcol <- function(df, nm) {
        if (nm %in% names(df)) suppressWarnings(as.numeric(df[[nm]])) else rep(NA_real_, nrow(df))
      }
      dp <- numcol(da, "n_pulls");       dp[is.na(dp)] <- 0
      rp <- numcol(da, "relay_n_pulls"); rp[is.na(rp)] <- 0
      d_ann <- !is.na(numcol(da, "announce_ms"))
      r_ann <- !is.na(numcol(da, "relay_announce_ms"))
      path <- if (!have_relay_cols) rep("unknown", nrow(da)) else
        ifelse(rp > 0 & dp > 0, "both",
          ifelse(rp > 0, "relay",
            ifelse(dp > 0, "direct",
              ifelse(r_ann & !d_ann, "relay",
                ifelse(d_ann, "direct", "none")))))
      # WP5.3: key the diffusion→forge join on hash when both sides carry one (stable under the
      # duplicate leios block_no); block_no fallback for legacy CSVs. base_attr is in ord_all order,
      # so its fate comes straight from fate_all_vec (already hash-keyed above).
      attr_by_hash <- "hash" %in% names(da) && "hash" %in% names(ord_all) &&
        any(nzchar(as.character(ord_all$hash)))
      base_attr <- ord_all %>% transmute(block_no = as.character(block_no),
                                          hash = if ("hash" %in% names(ord_all)) as.character(hash) else NA_character_,
                                          row)
      if (attr_by_hash) {
        pathmap <- setNames(path, as.character(da$hash))
        base_attr$path <- ifelse(base_attr$hash %in% names(pathmap), unname(pathmap[base_attr$hash]),
                                 if (have_relay_cols) "none" else "unknown")
      } else {
        pathmap <- setNames(path, as.character(da$block_no))
        base_attr$path <- ifelse(base_attr$block_no %in% names(pathmap), unname(pathmap[base_attr$block_no]),
                                 if (have_relay_cols) "none" else "unknown")
      }
      base_attr$fate <- as.character(fate_all_vec)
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
          if (verbose) cat(sprintf(paste0("\nrelay attribution: of %d landed block(s): %d relay-carried (%.0f%%) ",
                             "[%d relay-only, %d both], %d direct-only, %d no-recorded-path\n"),
                      nL, ncarr, 100 * ncarr / nL, nrelay, nboth, ndirect, nnone))
          attrib_landed <- landed_attr
        } else if (verbose) {
          cat("\nrelay attribution: no landed forges yet to attribute\n")
        }
        lost_attr <- base_attr %>% filter(fate == "prop_lost")
        if (verbose && nrow(lost_attr) > 0) {
          cat(sprintf(paste0("  Δ>5 propagation losses: %d total — %d relay-only, %d direct-only, ",
                             "%d both, %d no-path\n"),
                      nrow(lost_attr), sum(lost_attr$path == "relay"), sum(lost_attr$path == "direct"),
                      sum(lost_attr$path == "both"), sum(lost_attr$path == "none")))
        }
      } else if (verbose) {
        cat(paste0("\nrelay attribution: forge-diffusion.csv has no relay_announce_ms/relay_n_pulls ",
                   "columns (pre-A1) — path unknown\n"))
      }
    }
  }

  # ── recency weights (exponential decay) for the stage means ──────────────────
  HALF_LIFE <- RECENCY_HALF_LIFE                     # shared exponential half-life (one knob)
  ages <- rev(seq_len(nrow(ord_all)) - 1)
  wmap <- setNames(0.5^(ages / HALF_LIFE), forge_order_all)
  long <- ord_all %>%
    transmute(
      forge = factor(make.unique(as.character(block_no)), levels = forge_order_all),
      slot, total_ms,
      wake = wake_ms, sigma = sigma_ms, vrf = vrf_ms, kes = kes_ms,
      enc = enc_ms, append = append_ms, residual = residual_ms) %>%
    mutate(w = wmap[as.character(forge)]) %>%
    pivot_longer(all_of(stage_levels), names_to = "stage", values_to = "ms") %>%
    mutate(stage = factor(stage, levels = stage_levels))

  # ── console summary (numbers, not just a picture) ────────────────────────────
  wsd <- function(x, w) { m <- weighted.mean(x, w); sqrt(sum(w * (x - m)^2) / sum(w)) }
  if (verbose) {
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
  }

  # ── stacked stage segments on the slot-start axis (Panel A) ──────────────────
  # The left gutter (below the "0" floor) carries, left→right: the fate chip, the pool TICKER, then
  # the block FILL% — all fixed positions on the log x-axis below the "0" tick where the bars start.
  # CHANGE 3 (tighten): the cluster is packed into a NARROW band that hugs the "0" floor, so a row
  # reads "BLOCKNUM [chip] TICKER FILL% |bars|" as ONE compact row instead of spreading the items
  # across the width. CHANGE 2 adds fill_x (the FILL% column, right-aligned so it sits immediately
  # left of the bars regardless of ticker length). Positions are multipliers of FLOOR.
  FLOOR  <- 0.3
  xlo    <- FLOOR * 0.34                              # panel left edge — block_no sits just left of it
  chip_x <- FLOOR * 0.40                              # fate chip, just inside the left edge
  pool_x <- FLOOR * 0.46                              # pool TICKER origin (left-aligned, after the chip)
  fill_x <- FLOOR * 0.92                              # block FILL% (right-aligned, hugging the bars)
  # Resolve the CSV's hex `pool` column → ticker (BEAN1-10 / JAVA0-9) for the gutter label. Absent
  # map or unknown pool ⇒ short hex, exactly as before. One console line names what resolved.
  tickers <- forge_load_tickers()
  pool_lab <- if ("pool" %in% names(ord))
    data.frame(row = ord$row, label = forge_pool_label(ord$pool, tickers), stringsAsFactors = FALSE) else NULL
  if (verbose && "pool" %in% names(ord) && length(tickers)) {
    all_keys <- unique(tolower(substr(as.character(ord_all$pool), 1, 16)))
    resolved <- all_keys[all_keys %in% names(tickers)]
    if (length(resolved)) {
      labs <- sort(unique(unname(tickers[resolved])))
      cat(sprintf("pool tickers: resolved %d/%d pool(s) via pool-tickers.csv (e.g. %s)\n",
                  length(resolved), length(all_keys), paste(head(labs, 6), collapse = ", ")))
    }
  }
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

  # Propagation events (optional): forge-relative announce/pull times shifted onto the slot axis.
  prop_pts <- NULL
  prop_line <- NULL
  relay_pts <- NULL     # #99: the relay fan-out announce + external/swarm pulls, on the SAME axis
  wave_pts <- NULL      # #4: per-region intra-swarm diffusion arrivals (the wavefront), same axis
  pull_first <- NULL    # #170: per-block FIRST-pull identity annotation (who + RTT + path)
  xmax_data <- max(stage_dur$end)
  if (file.exists(dcsv)) {
    d_raw <- read.csv(dcsv, stringsAsFactors = FALSE, fill = TRUE)
    # WP5.3: attach each diffusion row to its forge by hash when available (avoids over-/mis-matching
    # a windowed forge to a duplicate-height sibling on leios); block_no join is the legacy fallback.
    join_diff_by_hash <- !is.null(rowmap_h) && "hash" %in% names(d_raw) && any(nzchar(as.character(d_raw$hash)))
    d <- if (join_diff_by_hash) {
      d_raw %>% filter(as.character(hash) %in% names(rowmap_h))
    } else {
      d_raw %>% filter(as.character(block_no) %in% forge_order)
    }
    if (nrow(d) > 0) {
      if (join_diff_by_hash) {
        d$row <- unname(rowmap_h[as.character(d$hash)])
        d$total_ms <- pmax(FLOOR, unname(totalmap_h[as.character(d$hash)]))
      } else {
        d$row <- rowmap[as.character(d$block_no)]
        d$total_ms <- pmax(FLOOR, totalmap[as.character(d$block_no)])
      }
      pull_cols <- grep("^pull[0-9]+_ms$", names(d), value = TRUE)
      pulls <- d %>%
        select(row, total_ms, all_of(pull_cols)) %>%
        pivot_longer(all_of(pull_cols), names_to = "which", values_to = "rel", values_drop_na = TRUE) %>%
        transmute(row, x = total_ms + rel, event = "pull")
      # The announce dot is plotted at total_ms + announce_ms. announce_ms is ~0 (the block is
      # served in the append stage, announce-first #141); total_ms is the slot-start→bytes-ready
      # delay. Since #165 (FT2) total_ms is anchored at the announce instant (produce() completion)
      # rather than the later metrics-emit point — the ~0.8 ms led-slot disk write moved off the
      # forge thread — so this dot no longer sits ~0.8 ms late relative to when peers actually saw
      # the block. No change here: the fix is upstream in the total_ms the CSV now carries.
      ann <- d %>%
        filter(!is.na(announce_ms)) %>%
        transmute(row, x = total_ms + announce_ms, event = "announce")
      prop_pts <- bind_rows(ann, pulls) %>%
        mutate(event = factor(event, levels = c("announce", "pull")))
      prop_line <- pulls %>%
        group_by(row) %>%
        summarise(xmax = max(x), .groups = "drop") %>%
        left_join(distinct(d, row, total_ms), by = "row")
      if (nrow(prop_pts) > 0) xmax_data <- max(xmax_data, max(prop_pts$x))

      # ── #170: annotate the FIRST pull of each forged block with WHO pulled + the RTT + the path ──
      # forge-pull-detail-<net>.csv carries one row per pull (peer,pull_ms,rtt_ms,path). We attach
      # each pull to its forge row by HASH (same axis as the pull dots above), take the earliest pull
      # per block, and label it "<path> <peer> @ <rtt>ms" — so the eye reads who reached the network
      # first (the fly relay egress vs a direct SPO vs an outbound swarm peer) and the network RTT to
      # them, decomposing the announce→first-pull gap. Optional-safe: absent/short file ⇒ no change.
      if (file.exists(pdcsv)) {
        pdraw <- tryCatch(read.csv(pdcsv, stringsAsFactors = FALSE, fill = TRUE),
                          error = function(e) NULL)
        if (!is.null(pdraw) && nrow(pdraw) > 0 &&
            all(c("hash", "pull_ms", "peer", "path") %in% names(pdraw))) {
          hj <- d %>% select(hash, row, total_ms) %>% distinct(hash, .keep_all = TRUE)
          pj <- merge(pdraw, hj, by = "hash")
          pj$pull_ms <- suppressWarnings(as.numeric(pj$pull_ms))
          pj$rtt_ms  <- if ("rtt_ms" %in% names(pj)) suppressWarnings(as.numeric(pj$rtt_ms)) else NA_real_
          pj <- pj[is.finite(pj$pull_ms), , drop = FALSE]
          if (nrow(pj) > 0) {
            pj$x <- pmax(FLOOR, pj$total_ms + pj$pull_ms)
            pj <- pj[order(pj$row, pj$x), , drop = FALSE]
            first <- pj[!duplicated(pj$row), , drop = FALSE]     # earliest pull per block
            short <- sub("^[a-z-]+:/?", "", as.character(first$peer))  # drop the scheme prefix
            rtt_lab <- ifelse(is.finite(first$rtt_ms), sprintf("%.0fms", first$rtt_ms), "?")
            first$label <- sprintf("%s %s @ %s", first$path, short, rtt_lab)
            pull_first <- first[, c("row", "x", "label", "path")]
            if (verbose) {
              nrelay <- sum(first$path == "relay")
              cat(sprintf(paste0("\nfirst-pull identity: %d forged block(s) annotated — %d relay-egress ",
                                 "first, %d direct/swarm first (median first-pull %.0f ms)\n"),
                          nrow(first), nrelay, nrow(first) - nrelay,
                          median(first$pull_ms, na.rm = TRUE)))
            }
          }
        }
      }
      if (verbose && "ready_consumers" %in% names(d)) {
        rc <- suppressWarnings(as.integer(d$ready_consumers))
        ok_rdy <- !is.na(rc)
        if (any(ok_rdy)) cat(sprintf(
          "consumer readiness: ready_consumers present on %d/%d forged block(s); mean parked-at-tip %.1f\n",
          sum(ok_rdy), nrow(d), mean(rc[ok_rdy])))
      }
      if (verbose) cat(sprintf("\ndiffusion: %d forged block(s) from %s\n", nrow(d), dcsv))

      # ── relay fan-out overlay (#99): the FULL path on ONE timeline ──────────────────────────────
      # forge → relay-follow → relay-fanout → external pull. The relay-diffusion CSV is written on a
      # SEPARATE box (the fly relay), so its timestamps are absolute wall-clock; we anchor each relay
      # event by joining on the block HASH to this network's forge-diffusion row (which carries the
      # producer's forged_iso) and shifting by the cross-box wall-clock delta. That delta IS the
      # forge→relay-follow latency, so a relay announce lands to the RIGHT of the producer's own
      # announce and an external pull further right — the churning-external-peer signal made visible.
      # Caveat: this leans on NTP-synced clocks (skew is tens of ms, negligible at the diffusion
      # scale); a negative shift is clamped to the "0" floor so it never breaks the log axis.
      if (file.exists(rdcsv) && "hash" %in% names(d)) {
        rd <- tryCatch(read.csv(rdcsv, stringsAsFactors = FALSE, fill = TRUE), error = function(e) NULL)
        if (!is.null(rd) && nrow(rd) > 0 && "hash" %in% names(rd) && "first_seen_iso" %in% names(rd)) {
          dj <- d %>% select(hash, row, total_ms, forged_iso) %>% distinct(hash, .keep_all = TRUE)
          rj <- merge(rd, dj, by = "hash")
          if (nrow(rj) > 0) {
            ft <- as.POSIXct(rj$forged_iso,     format = "%Y-%m-%dT%H:%M:%OS", tz = "UTC")
            rt <- as.POSIXct(rj$first_seen_iso, format = "%Y-%m-%dT%H:%M:%OS", tz = "UTC")
            skew_ms <- as.numeric(rt - ft, units = "secs") * 1000  # forge→relay-follow latency
            base_x <- rj$total_ms + skew_ms                        # relay first-seen on the ms axis
            rnum <- function(nm) if (nm %in% names(rj)) suppressWarnings(as.numeric(rj[[nm]])) else rep(NA_real_, nrow(rj))
            mk <- function(off, ev) {
              x <- base_x + off; ok <- is.finite(x)
              if (!any(ok)) return(NULL)
              data.frame(row = rj$row[ok], x = pmax(FLOOR, x[ok]), event = ev, stringsAsFactors = FALSE)
            }
            # Announce split (#2): prefer the per-class int=swarm / ext=external announce when the
            # relay build wrote those columns; fall back to the single first-overall announce_ms on an
            # older relay CSV that predates them. Pulls keep their existing ext/int split.
            has_split_announce <- any(c("int_announce_ms", "ext_announce_ms") %in% names(rj))
            announce_ev <- if (has_split_announce)
              list(mk(rnum("int_announce_ms"), "relay_announce_int"),
                   mk(rnum("ext_announce_ms"), "relay_announce_ext"))
            else list(mk(rnum("announce_ms"), "relay_announce"))
            relay_pts <- bind_rows(c(announce_ev, list(
              mk(rnum("ext_first_pull_ms"), "relay_pull_ext"),
              mk(rnum("int_first_pull_ms"), "relay_pull_int"))))
            if (!is.null(relay_pts) && nrow(relay_pts) > 0) {
              xmax_data <- max(xmax_data, max(relay_pts$x))
              if (verbose) {
                ne <- sum(is.finite(rnum("ext_first_pull_ms")))
                ni <- sum(is.finite(rnum("int_first_pull_ms")))
                cat(sprintf(paste0("\nrelay fan-out: %d block(s) from %s — %d with an external pull, ",
                                   "%d with a swarm pull (median forge→relay-follow %.0f ms)\n"),
                            nrow(rj), basename(rdcsv), ne, ni, median(skew_ms, na.rm = TRUE)))
              }
            }
          }
        }
      }

      # ── intra-swarm diffusion wavefront overlay (#4) ────────────────────────────────────────────
      # relay-wavefront-<net>.csv (TipWavefront): one row per (block, relay region) with the ABSOLUTE
      # epoch-ms that region ADOPTED the block — the block spreading across the swarm. Joined to this
      # network's forge blocks by the 8-hex hash PREFIX the wavefront carries (hash8), each arrival
      # normalized to its block's forge instant. Draws the per-region diffusion band to the right of
      # the relay first-seen. Optional-safe: absent file / no prefix match ⇒ no change.
      if (file.exists(wcsv) && "hash" %in% names(d)) {
        wf <- tryCatch(read.csv(wcsv, stringsAsFactors = FALSE, fill = TRUE), error = function(e) NULL)
        if (!is.null(wf) && nrow(wf) > 0 && all(c("hash", "arrival_ms_abs") %in% names(wf))) {
          fb <- d %>% select(hash, row, total_ms, forged_iso) %>% distinct(hash, .keep_all = TRUE)
          fb$hash8 <- substr(as.character(fb$hash), 1, 8)
          wf$hash8 <- substr(as.character(wf$hash), 1, 8)
          wj <- merge(wf, fb, by = "hash8")
          if (nrow(wj) > 0) {
            fe <- as.POSIXct(wj$forged_iso, format = "%Y-%m-%dT%H:%M:%OS", tz = "UTC")
            forged_ms <- as.numeric(fe) * 1000                      # forge instant, epoch ms
            arr <- suppressWarnings(as.numeric(wj$arrival_ms_abs))  # region adoption, epoch ms
            relx <- wj$total_ms + (arr - forged_ms)                 # region arrival on the ms axis
            ok <- is.finite(relx)
            if (any(ok)) {
              wave_pts <- data.frame(row = wj$row[ok], x = pmax(FLOOR, relx[ok]),
                                     event = "swarm_arrival", stringsAsFactors = FALSE)
              xmax_data <- max(xmax_data, max(wave_pts$x))
              if (verbose) cat(sprintf(
                "\nswarm wavefront: %d region-arrival(s) across %d forged block(s) from %s\n",
                nrow(wave_pts), length(unique(wj$row)), basename(wcsv)))
            }
          }
        }
      }
    }
  }

  # Clean log ticks: "0" (the slot-start floor) then 1,2,5,10,20,50,100,200,500.
  log_breaks <- c(1, 2, 5, 10, 20, 50, 100, 200, 500)
  log_breaks <- log_breaks[log_breaks <= xmax_data * 1.4]
  x_breaks <- c(FLOOR, log_breaks)
  x_labels <- c("0", as.character(log_breaks))

  # ── recency-weighted mean time per stage (bar + donut) ───────────────────────
  means <- long %>%
    group_by(stage) %>%
    summarise(mean_ms = weighted.mean(ms, w), sd_ms = wsd(ms, w), .groups = "drop") %>%
    mutate(sd_ms = ifelse(is.na(sd_ms), 0, sd_ms))
  mean_total <- sum(means$mean_ms)
  means <- means %>%
    mutate(pct = 100 * mean_ms / mean_total,
           lo = pmax(0, mean_ms - sd_ms), hi = mean_ms + sd_ms)
  pie_df <- means %>%
    arrange(desc(pct)) %>%
    mutate(stage = factor(as.character(stage), levels = as.character(stage)),
           leg = sprintf("%s — %.0f%%", stage_labels[as.character(stage)], pct))

  # Per-stage (unweighted) median — used by the split bar's median+weighted-mean quote (WP3b) AND
  # (CHANGE 1) the cross-network mean-time GRID, which quotes "med · wmean" per cell.
  med_by_stage <- long %>% group_by(stage) %>% summarise(med_ms = median(ms), .groups = "drop")
  med_map <- setNames(med_by_stage$med_ms, as.character(med_by_stage$stage))
  means$med_ms <- unname(med_map[as.character(means$stage)])   # carry the median alongside the wmean

  # ── WP3b: split the coarse `kes` (body+KES) bucket from forge-stage-detail-<net>.csv ─────────────
  # Present ⇒ decompose `kes` into its seven sub-stages; absent ⇒ means_split stays NULL and the
  # coarse bucket is kept (honest aggregate). The detail is its OWN sample (self-contained, keyed by
  # slot/hash); we recency-weight it by its own slot order with the shared half-life — no fragile
  # join to the metrics rows. The six non-kes stages come from the coarse means (consistent vrf/enc/
  # append), the seven kes sub-stages replace the single `kes`, giving a complete slot→bytes split.
  means_split <- NULL
  if (file.exists(sdcsv)) {
    sd <- tryCatch(read.csv(sdcsv, stringsAsFactors = FALSE, strip.white = TRUE), error = function(e) NULL)
    need <- paste0(kes_sub_levels, "_ms")
    if (!is.null(sd) && nrow(sd) > 0 && all(need %in% names(sd)) && "slot" %in% names(sd)) {
      sd <- sd %>% arrange(slot)
      nd <- nrow(sd)
      wdet <- 0.5 ^ (rev(seq_len(nd) - 1) / RECENCY_HALF_LIFE)
      kss <- do.call(rbind, lapply(kes_sub_levels, function(st) {
        x <- suppressWarnings(as.numeric(sd[[paste0(st, "_ms")]]))
        ok <- is.finite(x); xo <- x[ok]; wo <- wdet[ok]
        if (!length(xo)) return(NULL)
        m <- weighted.mean(xo, wo)
        data.frame(stage = st, mean_ms = m,
                   sd_ms = sqrt(sum(wo * (xo - m)^2) / sum(wo)),
                   med_ms = median(xo), stringsAsFactors = FALSE)
      }))
      if (!is.null(kss) && nrow(kss) > 0) {
        base6 <- means %>%
          filter(as.character(stage) != "kes") %>%
          transmute(stage = as.character(stage), mean_ms, sd_ms,
                    med_ms = med_map[as.character(stage)])
        ms2 <- rbind(base6, kss)
        ms2$pct <- 100 * ms2$mean_ms / sum(ms2$mean_ms)
        ms2$lo <- pmax(0, ms2$mean_ms - ms2$sd_ms); ms2$hi <- ms2$mean_ms + ms2$sd_ms
        means_split <- ms2
        if (verbose) cat(sprintf(
          "body+KES split: %d detail row(s) from %s → kes bucket decomposed into %d sub-stages\n",
          nd, basename(sdcsv), nrow(kss)))
      }
    }
  }

  # ── block fullness (0–100%) from forge-stage-detail-<net>.csv (fullness columns) ─────────────────
  # The producer APPENDS block_bytes,tx_count,fullness_pct per forged block (fullness_pct is its own
  # 100·block-body-bytes / maxBlockBodySize against the real deployed parameter). Present ⇒ compute a
  # median/max summary (headline, appended to the timeline subtitle) AND a per-timeline-row fullness.
  # CHANGE 2: the per-row FILL% is now its OWN timeline column (a gutter label between the pool TICKER
  # and the bars — see fill_lab / fill_x), NOT a "· NN%" suffix on the y-axis block_no. The y-axis
  # label stays the plain block number. Absent (old CSV) ⇒ fullness_headline + fill_lab stay NULL and
  # the row is exactly today's "BLOCKNUM [chip] TICKER |bars|" layout — the graceful fallback.
  fullness_headline <- NULL
  row_ylab <- as.character(ord$block_no)              # y-axis label = block number (FILL% moved to gutter)
  fill_lab <- NULL                                    # per-row FILL% gutter labels (data.frame row,label)
  if (file.exists(sdcsv)) {
    fd <- tryCatch(read.csv(sdcsv, stringsAsFactors = FALSE, strip.white = TRUE), error = function(e) NULL)
    if (!is.null(fd) && nrow(fd) > 0 && "fullness_pct" %in% names(fd)) {
      fp <- suppressWarnings(as.numeric(fd$fullness_pct))
      okf <- is.finite(fp)
      if (any(okf)) {
        med_full <- median(fp[okf]); max_full <- max(fp[okf])
        fullness_headline <- sprintf("fullness: median %.1f%% · max %.1f%%", med_full, max_full)
        if (verbose) cat(sprintf(
          "block fullness: median %.1f%% · max %.1f%% over %d forged block(s) (vs maxBlockBodySize)\n",
          med_full, max_full, sum(okf)))
        # Per-row fullness for the gutter FILL% column: join detail→ord by hash (unique on leios
        # forks), falling back to slot for a legacy detail CSV without a usable hash.
        lookup <- function(keys_ord, keys_fd) {
          m <- fp[!duplicated(keys_fd)]; names(m) <- keys_fd[!duplicated(keys_fd)]
          suppressWarnings(as.numeric(m[keys_ord]))
        }
        v <- rep(NA_real_, nrow(ord))
        if ("hash" %in% names(fd) && "hash" %in% names(ord) && any(nzchar(as.character(ord$hash)))) {
          v <- lookup(as.character(ord$hash), as.character(fd$hash))
        }
        if (all(is.na(v)) && "slot" %in% names(fd) && "slot" %in% names(ord)) {
          v <- lookup(as.character(ord$slot), as.character(fd$slot))
        }
        has_v <- is.finite(v)
        # CHANGE 2: build the FILL% gutter frame for the rows that matched a fullness value; rows with
        # no match are simply omitted (never a blank/NA label). NULL when nothing matched (old CSV).
        if (any(has_v)) {
          fill_lab <- data.frame(row = ord$row[has_v],
                                 label = sprintf("%.0f%%", v[has_v]),
                                 stringsAsFactors = FALSE)
          if (verbose) cat(sprintf(
            "block fullness gutter: labelled %d/%d timeline row(s) with FILL%% (ticker → FILL%% → bars)\n",
            sum(has_v), nrow(ord)))
        }
      }
    }
  }

  # ── WP1: run provenance (forge-run-<net>.csv) — the LAST/most-recent run row ─────────────────────
  # A compact, self-describing metadata block so a PDF cannot be mis-read for protocol/era/flags.
  # Absent ⇒ provenance stays NULL and the figure is exactly as before.
  provenance <- NULL
  if (file.exists(pcsv)) {
    pr <- tryCatch(read.csv(pcsv, stringsAsFactors = FALSE, strip.white = TRUE), error = function(e) NULL)
    if (!is.null(pr) && nrow(pr) > 0) {
      last <- pr[nrow(pr), , drop = FALSE]
      getf <- function(nm) if (nm %in% names(last)) as.character(last[[nm]][1]) else NA_character_
      provenance <- list(
        network = getf("network"), bundle_sha = getf("bundle_sha"), git_sha = getf("git_sha"),
        protocol_major = getf("protocol_major"), resolved_era = getf("resolved_era"),
        leios_wire = getf("leios_wire"), leios_produce = getf("leios_produce"),
        forge_dijkstra = getf("forge_dijkstra"), forge_veto_mode = getf("forge_veto_mode"),
        pool_count = getf("pool_count"), listen_port = getf("listen_port"),
        peer_mode = getf("peer_mode"), jvm_xmx = getf("jvm_xmx"),
        cmdline_hash = getf("cmdline_hash"), ts_iso = getf("ts_iso"))
      if (verbose) cat(sprintf("run provenance: %s\n", forge_provenance_line(provenance)))
    }
  }

  # ── WP5.4: stage-denominator caveat ─────────────────────────────────────────────────────────────
  # The stage shares (means/donut/share-bar) sum the NAMED stages, not every possible delay inside
  # total_ms. When a row's total_ms far exceeds its staged sum, that gap is UNATTRIBUTED — surface it
  # so a large unmatched total is never silently invisible to the stage-share denominator. Diagnostic
  # only (verbose); it changes no plot, keeping old rendering identical.
  if (verbose) {
    staged_sum <- rowSums(
      cbind(f$wake_ms, f$sigma_ms, f$vrf_ms, f$kes_ms, f$enc_ms, f$append_ms, f$residual_ms),
      na.rm = TRUE)
    unattr <- f$total_ms - staged_sum
    flagged <- is.finite(unattr) & f$total_ms > 2 & unattr > 0.5 * f$total_ms
    if (any(flagged)) cat(sprintf(paste0(
      "stage denominator: %d/%d forge(s) have >50%% of total_ms unattributed to named stages ",
      "(max unattributed %.1f ms) — the stage shares below cover only the named components\n"),
      sum(flagged), nrow(f), max(unattr[flagged])))
  }

  list(
    f = f, csv = csv, dcsv = dcsv, ocsv = ocsv,
    ord = ord, ord_all = ord_all, n_forges = nrow(f),
    land_rate = land_rate, roll_frac = roll_frac,
    restarts = restarts, running_version = running_version,
    outc = outc, stage_dur = stage_dur, prop_pts = prop_pts, prop_line = prop_line,
    relay_pts = relay_pts, wave_pts = wave_pts, pull_first = pull_first,
    pool_lab = pool_lab, row_ylab = row_ylab, fullness_headline = fullness_headline,
    fill_lab = fill_lab,
    xmax_data = xmax_data, x_breaks = x_breaks, x_labels = x_labels,
    FLOOR = FLOOR, chip_x = chip_x, xlo = xlo, pool_x = pool_x, fill_x = fill_x,
    means = means, pie_df = pie_df, mean_total = mean_total, means_split = means_split,
    provenance = provenance, net_label = net_label, outcome_labels = out_labels,
    attrib_landed = attrib_landed, relay_share_headline = relay_share_headline,
    have_relay_cols = have_relay_cols)
}

# ── Task 1: a tiny INLINE ggplot sparkline of the rolling landed-% (Tufte style) ─
# A minimal mini-line of the rolling landed fraction over forge order — NO axes / grid / labels /
# area fill — the "proper sparkline" for a ggplot/cairo PDF (the R `sparkline` package is an HTML
# htmlwidget; the LaTeX `sparklines` package needs a LaTeX pipeline). Styled after Tufte's canonical
# sparkline (Wikipedia "Sparkline_dowjones_new.svg"): a THIN line, a TINY end marker, and a faint
# reference band, sitting inline with its label.
#   • a faint horizontal reference band at 0.25 / 0.5 / 0.75 (the y-axis is the landed fraction 0–1;
#     0 and 1 are effectively the frame) drawn FIRST so it sits BEHIND the line;
#   • the LINE is a light-grey→black gradient coloured by position (oldest sample grey, most recent
#     black) so it reads as recency at a glance — thin (linewidth 0.3);
#   • the CURRENT/most-recent sample is one small, unobtrusive red dot (the "spark", size 0.65).
# There is NO shading under the line. Transparent background so it sits inline next to its label like
# a chartlet, not a boxed inset. NULL when no series.
forge_sparkline_plot <- function(P) {
  v <- P$roll_frac
  if (!length(v)) return(NULL)
  df <- data.frame(x = seq_along(v), y = as.numeric(v), pos = seq_along(v))
  last <- df[nrow(df), , drop = FALSE]
  ggplot(df, aes(x, y)) +
    # faint reference band at 25/50/75% — drawn BEFORE the line so it stays behind it.
    geom_hline(yintercept = c(0.25, 0.5, 0.75), colour = "grey88", linewidth = 0.2) +
    # gradient line: colour by position so oldest→newest reads grey→black (recency cue); thin.
    geom_line(aes(colour = pos), linewidth = 0.3, lineend = "round") +
    scale_colour_gradient(low = "grey80", high = "black", guide = "none") +
    # the current/most-recent sample: a single small red spark. NO area fill anywhere.
    geom_point(data = last, aes(x, y), colour = "red", size = 0.65) +
    scale_y_continuous(limits = c(0, 1), expand = expansion(mult = c(0.16, 0.16))) +
    scale_x_continuous(expand = expansion(mult = c(0.03, 0.10))) +
    theme_void() +
    theme(legend.position = "none",
          plot.background = element_blank(),
          panel.background = element_blank(),
          plot.margin = margin(0, 0, 0, 0))
}

# Inline the sparkline as a SMALL chartlet — a few mm tall. `align` picks the patchwork reference frame
# the left/bottom/right/top fractions are measured against:
#   • "plot" (the DEFAULT) = the panel + axes region, but NOT the title/subtitle strip. The single-
#     network figure keeps this: its title is a long sentence, so the sparkline rides the top-right of
#     the panel just under the landed-rate subtitle, where it has always sat.
#   • "full" = the ENTIRE column including the title + subtitle strip. The AGGREGATE uses this to lift
#     the chartlet up onto the network-name TITLE line, immediately to the right of the name.
# Returns pA unchanged when there is no sparkline.
forge_attach_sparkline <- function(pA, spark,
                                   left = 0.855, bottom = 0.966,
                                   right = 0.999, top = 0.998,
                                   align = "plot") {
  if (is.null(spark)) return(pA)
  pA + patchwork::inset_element(
    spark, left = left, bottom = bottom, right = right, top = top,
    align_to = align, on_top = TRUE, clip = FALSE)
}

# ── Panel A: the merged log-time timeline (build + propagation + fate) ────────
# `legends` toggles the on-chain/propagation legends (the aggregator collects one per row, so it
# leaves them ON with guides="collect"; a caller wanting a legend-free panel can pass FALSE).
# FIX 2: `onchain_legend` gates ONLY the on-chain fate colour legend, independently of `legends`.
# patchwork's guides="collect" does NOT reliably dedup N identical "on-chain" legends (it collapsed
# 3 networks → 2 copies), so the aggregator emits the fate legend from a SINGLE column (the first)
# and passes onchain_legend=FALSE for the rest — guaranteeing exactly one shared on-chain legend.
# The colour MAPPING (the fate chips) is unaffected; only the legend key is suppressed. Because the
# emitting panel carries drop=FALSE + breaks=outcome_levels + phantom points for every level, that one
# legend covers all networks' outcomes. Default TRUE ⇒ the single-network figure is unchanged.
forge_timeline_plot <- function(P, title, subtitle = P$land_rate, legends = TRUE, onchain_legend = TRUE) {
  # Fold the block-fullness headline (median/max %) into the subtitle when the stage-detail CSV
  # carried fullness columns — a "small fullness summary" surfaced centrally so BOTH entry points
  # (forge-metrics.R + forge-aggregate.R) get it for free. Absent ⇒ subtitle unchanged.
  if (!is.null(P$fullness_headline) && nzchar(P$fullness_headline)) {
    subtitle <- paste0(subtitle, "   ·   ", P$fullness_headline)
  }
  # Propagation-target reference lines, but only those inside this network's x-range — a network with
  # only fast forges (e.g. a fresh leios) would otherwise clip the 200/500ms lines and warn.
  xhi <- P$xmax_data * 1.4
  in_range <- function(v) v[v <= xhi]
  vl_orange <- in_range(100)
  vl_red <- in_range(c(200, 500))
  pA <- ggplot()
  if (length(vl_orange))
    pA <- pA + geom_vline(xintercept = vl_orange, colour = "orange", linetype = "dashed", linewidth = 0.25)
  if (length(vl_red))
    pA <- pA + geom_vline(xintercept = vl_red, colour = "red", linetype = "dashed", linewidth = 0.25)
  pA <- pA +
    geom_rect(
      data = P$stage_dur,
      aes(xmin = start, xmax = end, ymin = row - 0.38, ymax = row + 0.38, fill = stage),
      colour = NA) +
    geom_point(data = P$outc, aes(x = P$chip_x, y = row, colour = outcome), shape = 15, size = 2.7) +
    geom_point(data = data.frame(outcome = factor(outcome_levels, levels = outcome_levels)),
               aes(x = P$chip_x, y = 1, colour = outcome), shape = 15, size = 0, na.rm = TRUE) +
    scale_fill_manual(values = stage_colors, guide = "none") +
    # FIX 3(ii): P$outcome_labels == the unified global outcome_labels — the "unknown" level reads
    # "outcome pending" for every network, so the on-chain legend is identical across preview/preprod/leios.
    scale_colour_manual(values = outcome_colors, breaks = outcome_levels,
                        labels = if (!is.null(P$outcome_labels)) P$outcome_labels else outcome_labels,
                        name = "on-chain", drop = FALSE) +
    # FIX 2: suppress the fate legend KEY (not the colour mapping) unless this panel is the one chosen
    # to carry the single shared on-chain legend — so the aggregate draws it exactly once.
    guides(colour = if (onchain_legend) guide_legend(override.aes = list(size = 3.2)) else "none") +
    scale_x_log10(
      limits = c(P$xlo, P$xmax_data * 1.4), breaks = P$x_breaks, labels = P$x_labels,
      expand = expansion(mult = c(0, 0.02)),
      sec.axis = dup_axis(name = NULL)) +
    # y labels: block_no today, "block_no · NN%" when the stage-detail CSV carried fullness (WP).
    scale_y_continuous(
      breaks = P$ord$row,
      labels = if (!is.null(P$row_ylab)) P$row_ylab else P$ord$block_no,
      expand = expansion(add = 0.7)) +
    labs(title = title, subtitle = subtitle,
         x = "milliseconds after slot start (log scale)", y = "forged block") +
    theme_minimal(base_size = 12) +
    theme(
      plot.title = element_text(face = "bold"),
      panel.grid.minor = element_blank(),
      panel.grid.major.y = element_blank(),
      panel.grid.major.x = element_line(colour = "grey90", linewidth = 0.3),
      legend.position = if (legends) "bottom" else "none",
      legend.box = "vertical",
      legend.key.size = unit(0.85, "lines"),
      axis.text.y = element_text(size = 7))
  # Pool label in the left gutter: a compact per-row tag between the fate chip and the "0" floor,
  # left-aligned so it reads "[chip] BEAN1 |==bars==|" — the ticker resolved via pool-tickers.csv
  # (short hex fallback for an unmapped pool).
  if (!is.null(P$pool_lab)) {
    pA <- pA + geom_text(
      data = P$pool_lab, aes(x = P$pool_x, y = row, label = label),
      inherit.aes = FALSE, hjust = 0, size = 1.9, colour = "grey30")
  }
  # CHANGE 2: the block FILL% as its OWN gutter column — right-aligned so it sits immediately to the
  # LEFT of the "0" bar floor, reading "[chip] TICKER FILL% |bars|". Present only when the stage-detail
  # CSV carried fullness (else P$fill_lab is NULL and the row is exactly the old layout).
  if (!is.null(P$fill_lab)) {
    pA <- pA + geom_text(
      data = P$fill_lab, aes(x = P$fill_x, y = row, label = label),
      inherit.aes = FALSE, hjust = 1, size = 1.9, colour = "grey45")
  }
  if (!is.null(P$prop_line)) {
    pA <- pA + geom_segment(
      data = P$prop_line, aes(x = total_ms, xend = xmax, y = row, yend = row),
      inherit.aes = FALSE, colour = "grey55", linewidth = 0.4, linetype = "dotted")
  }
  # Propagation points: the producer's own direct announce/pull PLUS (when a relay-diffusion CSV is
  # present, #99) the relay fan-out announce + external/swarm pulls, all on the ONE ms-after-slot
  # axis. They share a SINGLE shape scale (ggplot allows only one), so relay events read as the
  # thin/hollow shapes (open diamond / x / plus) against the producer's solid diamond + asterisk —
  # left→right the eye follows forge → direct-diffusion → relay-fanout → external pull.
  allpp <- P$prop_pts
  if (!is.null(P$relay_pts)) allpp <- bind_rows(allpp, P$relay_pts)
  if (!is.null(P$wave_pts)) allpp <- bind_rows(allpp, P$wave_pts)
  if (!is.null(allpp) && nrow(allpp) > 0) {
    all_vals <- c(announce = 18, pull = 8,
                  relay_announce = 5, relay_announce_int = 2, relay_announce_ext = 6,
                  relay_pull_int = 3, relay_pull_ext = 4, swarm_arrival = 20)
    all_labs <- c(announce = "announce (header out)", pull = "pull (peer fetched)",
                  relay_announce = "relay announce",
                  relay_announce_int = "relay → swarm announce",
                  relay_announce_ext = "relay → external announce",
                  relay_pull_int = "relay → swarm pull",
                  relay_pull_ext = "relay → external pull",
                  swarm_arrival = "swarm arrival (per region)")
    # Only carry the relay levels in the legend when there IS relay data — so a relay-free figure's
    # "propagation" legend stays exactly the two producer shapes it always was.
    # Colour by ORIGIN: producer-direct (announce, pull) black; relay/swarm-mediated (the relay_*
    # events) orange. See DIRECT_MARKER_COLOUR / SWARM_MARKER_COLOUR — two fixed-colour layers, so we
    # never add a second scale_colour (already claimed by the on-chain fate legend).
    event_cols <- c(announce = DIRECT_MARKER_COLOUR, pull = DIRECT_MARKER_COLOUR,
                    relay_announce = SWARM_MARKER_COLOUR,
                    relay_announce_int = SWARM_MARKER_COLOUR, relay_announce_ext = SWARM_MARKER_COLOUR,
                    relay_pull_int = SWARM_MARKER_COLOUR, relay_pull_ext = SWARM_MARKER_COLOUR,
                    swarm_arrival = SWARM_MARKER_COLOUR)
    # Only the event types that actually occur — so the legend never lists an empty key (a new relay
    # CSV carries the int/ext announce split but not the legacy relay_announce, and vice-versa).
    present <- unique(as.character(allpp$event))
    lvls <- names(all_vals)[names(all_vals) %in% present]
    allpp$event <- factor(as.character(allpp$event), levels = lvls)
    direct_pp <- allpp[as.character(allpp$event) %in% c("announce", "pull"), , drop = FALSE]
    wave_pp <- allpp[as.character(allpp$event) == "swarm_arrival", , drop = FALSE]
    swarm_pp <- allpp[!as.character(allpp$event) %in% c("announce", "pull", "swarm_arrival"),
                      , drop = FALSE]
    if (nrow(direct_pp) > 0)
      pA <- pA + geom_point(
        data = direct_pp, aes(x = x, y = row, shape = event),
        inherit.aes = FALSE, colour = DIRECT_MARKER_COLOUR, size = 1.9, stroke = 0.55)
    if (nrow(swarm_pp) > 0)
      pA <- pA + geom_point(
        data = swarm_pp, aes(x = x, y = row, shape = event),
        inherit.aes = FALSE, colour = SWARM_MARKER_COLOUR, size = 1.9, stroke = 0.55)
    # The wavefront is up to one dot PER RELAY REGION per block — draw it smaller + semi-transparent so
    # the per-block cluster reads as a diffusion "band" (how far the block spread across the swarm)
    # without swamping the first-event markers above.
    if (nrow(wave_pp) > 0)
      pA <- pA + geom_point(
        data = wave_pp, aes(x = x, y = row, shape = event),
        inherit.aes = FALSE, colour = SWARM_MARKER_COLOUR, size = 1.05, stroke = 0, alpha = 0.55)
    pA <- pA +
      scale_shape_manual(
        values = all_vals[lvls], breaks = lvls, drop = FALSE, name = "propagation",
        labels = all_labs[lvls],
        guide = guide_legend(override.aes = list(colour = unname(event_cols[lvls]))))
  }
  # #170: annotate the first pull of each forged block with WHO pulled it + the RTT + the path
  # ("<path> <peer> @ <rtt>ms"), sitting just above the first pull dot. Optional-safe: present only
  # when forge-pull-detail-<net>.csv was read, so a relay-free / old figure is unchanged.
  if (!is.null(P$pull_first) && nrow(P$pull_first) > 0) {
    pA <- pA + geom_text(
      data = P$pull_first, aes(x = x, y = row, label = label),
      inherit.aes = FALSE, hjust = 0, vjust = -0.8, size = 1.9, colour = "grey30")
  }
  if (!is.null(P$restarts)) {
    rlab <- P$restarts %>%
      arrange(desc(ts)) %>%
      group_by(y) %>%
      summarise(label = paste(sprintf("%s · %s", short, ts), collapse = "\n"), .groups = "drop")
    pA <- pA +
      geom_hline(
        data = rlab, aes(yintercept = y),
        inherit.aes = FALSE, colour = "#9400D3", linewidth = 0.25, linetype = "dashed") +
      geom_text(
        data = rlab, aes(x = Inf, y = y, label = label),
        inherit.aes = FALSE, hjust = 1, vjust = 1, nudge_y = -0.28, colour = "#9400D3",
        size = 2.2, fontface = "bold", lineheight = 0.9)
  }
  pA
}

# ── Panel B: recency-weighted mean time per stage, ranked ────────────────────
# The stage identity lives on the y-axis (each bar is named) + in the SINGLE shared stage legend the
# aggregator draws once under Row 3 for both rows — so Panel B carries NO legend of its own (legend
# defaults FALSE, guide="none"). `legend=TRUE` is kept as an escape hatch but is unused by both entry
# points, precisely to avoid a duplicate stage legend.
forge_stage_means_plot <- function(P, title = "mean time per stage", legend = FALSE) {
  # WP3b: when the forge-stage-detail sibling gave us a body+KES split, render the finer bar instead.
  if (!is.null(P$means_split)) return(forge_stage_means_split_plot(P, title = title, legend = legend))
  means <- P$means
  # Surface the recency window on the figure itself (not just the console): these bars are
  # exponentially recency-weighted with the shared half-life (one knob), so say so in the subtitle.
  subtitle <- sprintf("recency-weighted · exponential ½-life %d forges", RECENCY_HALF_LIFE)
  ggplot(means, aes(reorder(stage, mean_ms), mean_ms, fill = stage)) +
    geom_col(width = 0.7) +
    geom_errorbar(aes(ymin = lo, ymax = hi), width = 0.25, colour = "grey30", linewidth = 0.45) +
    geom_text(aes(y = hi, label = sprintf("%.2f ± %.2f ms", mean_ms, sd_ms)),
              hjust = -0.1, size = 3.2, colour = "grey25") +
    coord_flip() +
    scale_fill_manual(values = stage_colors, breaks = stage_levels, labels = stage_labels[stage_levels],
                      name = NULL, guide = if (legend) guide_legend(nrow = 2, byrow = TRUE) else "none") +
    scale_x_discrete(labels = stage_short) +
    scale_y_continuous(expand = expansion(mult = c(0, 0.40))) +
    labs(title = title, subtitle = subtitle, x = NULL, y = "recency-weighted mean milliseconds") +
    theme_minimal(base_size = 12) +
    theme(plot.title = element_text(face = "bold"),
          plot.subtitle = element_text(colour = "grey40", size = 9),
          panel.grid.major.y = element_blank(),
          legend.position = if (legend) "bottom" else "none",
          legend.text = element_text(size = 8), legend.key.size = unit(0.85, "lines"))
}

# ── Panel B (split): the body+KES bucket decomposed into its seven sub-stages (WP3b) ─────────────
# Used only when forge-stage-detail-<net>.csv is present. The kes bucket is the RCA's long-tailed
# suspect on leios, so the bar quotes BOTH the median AND the recency-weighted mean per stage — the
# weighted mean alone is misleading on a long tail (raw median 2.8 ms vs weighted mean 6.8 ms on the
# sampled leios kes bucket). The six non-kes stages carry their weighted mean; all stages show both.
forge_stage_means_split_plot <- function(P, title = "mean time per stage", legend = FALSE) {
  means <- P$means_split
  means$stage <- factor(as.character(means$stage), levels = all_stage_levels)
  subtitle <- sprintf("recency-weighted · ½-life %d forges · body+KES split from stage-detail (median · weighted mean)",
                      RECENCY_HALF_LIFE)
  ggplot(means, aes(reorder(stage, mean_ms), mean_ms, fill = stage)) +
    geom_col(width = 0.7) +
    geom_errorbar(aes(ymin = lo, ymax = hi), width = 0.25, colour = "grey30", linewidth = 0.45) +
    geom_text(aes(y = hi, label = sprintf("med %.2f · wmean %.2f ms", med_ms, mean_ms)),
              hjust = -0.1, size = 2.7, colour = "grey25") +
    coord_flip() +
    scale_fill_manual(values = all_stage_colors, breaks = all_stage_levels,
                      labels = all_stage_labels[all_stage_levels], name = NULL,
                      guide = if (legend) guide_legend(nrow = 3, byrow = TRUE) else "none") +
    scale_x_discrete(labels = all_stage_short) +
    scale_y_continuous(expand = expansion(mult = c(0, 0.55))) +
    labs(title = title, subtitle = subtitle, x = NULL, y = "recency-weighted mean milliseconds") +
    theme_minimal(base_size = 12) +
    theme(plot.title = element_text(face = "bold"),
          plot.subtitle = element_text(colour = "grey40", size = 8),
          panel.grid.major.y = element_blank(),
          legend.position = if (legend) "bottom" else "none",
          legend.text = element_text(size = 8), legend.key.size = unit(0.85, "lines"))
}

# ── CHANGE 1: mean-time-per-stage as a cross-network GRID (small multiples) ───────────────────────
# The aggregate used to render each network's "mean time per stage" as its OWN ranked bar panel,
# side by side — so the stage ORDER differed per column (each was reorder()'d by magnitude) and you
# could not read a single stage straight across networks. This replaces those per-network panels
# with ONE faceted grid:
#   • ROWS  = the seven forge stages in FIXED execution order (wake → σ-lookup → VRF → body+KES →
#             encode → ChainDB append → residual) — the SAME order for every network;
#   • COLS  = the networks (preview / preprod / leios …), in the caller's order;
#   • CELL  = one horizontal bar of that stage's recency-weighted mean time, on a SHARED x-scale so
#             preview-VRF vs preprod-VRF vs leios-VRF are directly length-comparable.
# It uses the COARSE seven-stage model (P$means, always present) with the existing stage colours +
# short labels, so it is comparable across networks even when only some carry the finer stage-detail
# (the body+KES split stays the single-network panel's job). Each cell quotes "med · wm" (the split
# plot's median-vs-weighted-mean convention) when a per-stage median is available, else the wmean.
# FIX 4: how many rows the grid will have — the FINE body+KES split (all_stage_levels, 13 rows) when
# EVERY network carries a forge-stage-detail split, else the COARSE 7-stage model. Exposed so the
# aggregator can size the page/row height for the taller fine grid before building it.
forge_stage_grid_rows <- function(prepared) {
  have_split <- vapply(prepared, function(P) !is.null(P$means_split), logical(1))
  if (length(have_split) > 0 && all(have_split)) length(all_stage_levels) else length(stage_levels)
}

forge_stage_grid_plot <- function(prepared, net_names, title = "mean time per stage") {
  # FIX 4: use the FINER sub-stage rows (wake · σ · VRF · the seven kes sub-stages · encode · append ·
  # residual) when EVERY column carries a stage-detail split — a single shared row axis needs ONE model
  # for all networks, so we go fine only when all present nets have it; else the coarse 7-stage model.
  # A network without detail would leave the seven kes sub-rows empty, so mixed sets stay coarse.
  use_fine <- forge_stage_grid_rows(prepared) == length(all_stage_levels)
  levs   <- if (use_fine) all_stage_levels else stage_levels
  shorts <- if (use_fine) all_stage_short  else stage_short
  cols   <- if (use_fine) all_stage_colors else stage_colors
  pick   <- function(P) if (use_fine) P$means_split else P$means
  df <- do.call(rbind, lapply(seq_along(prepared), function(i) {
    m <- pick(prepared[[i]])
    data.frame(network = net_names[[i]], stage = as.character(m$stage),
               mean_ms = m$mean_ms,
               med_ms = if ("med_ms" %in% names(m)) m$med_ms else NA_real_,
               stringsAsFactors = FALSE)
  }))
  # Fixed execution order: facet_grid lays factor levels top→bottom, so `levs` (wake first) puts wake
  # at the TOP row and residual at the bottom — the timeline's left→right order, read top→down.
  # Networks keep the caller's column order (first = leftmost column).
  df$stage   <- factor(df$stage, levels = levs)
  df$network <- factor(df$network, levels = net_names)
  df$lab <- ifelse(is.finite(df$med_ms),
                   sprintf("med %.2f · wm %.2f", df$med_ms, df$mean_ms),
                   sprintf("%.2f ms", df$mean_ms))
  # FIX 2: shared LOG10 x-scale — stage means span orders of magnitude (sub-ms wake/σ vs multi-ms
  # body+KES), so a linear axis hides the small stages. geom_col draws from x=0, which is -Inf on a log
  # axis, so we draw each bar as a geom_rect from a small visual FLOOR (below the smallest real stage
  # mean) to the value; non-positive / non-finite means clamp to the FLOOR (a short stub) so 0 never
  # breaks the transform (the "clamp before log" handling).
  X_FLOOR <- 0.005            # 5 µs — safely below any real stage mean (σ-lookup ≈ 0.02 ms)
  BAR_HH  <- 0.16             # FIX 1: half-height → thin 0.32-tall bars, not the old heavy width-0.72 blocks
  # FIX 1 (compaction): each facet cell's y-range hugs the 0.32-tall bar tightly — [0.72, 1.28] leaves
  # only ~0.12 padding above/below (was [0.45, 1.6] ⇒ ~0.72 of dead whitespace per row, ≈2–3× the bar).
  # Tightening the per-row data range packs the 13 rows into a dense grid rather than a sparse one.
  Y_LO <- 0.72; Y_HI <- 1.28   # was 0.45 / 1.6 — range 0.56 vs 1.15
  df$x_disp <- pmax(df$mean_ms, X_FLOOR)
  df$x_disp[!is.finite(df$x_disp)] <- X_FLOOR
  xmax <- max(df$x_disp, na.rm = TRUE)
  cand <- c(0.005, 0.01, 0.02, 0.05, 0.1, 0.2, 0.5, 1, 2, 5, 10, 20, 50, 100)
  brk  <- cand[cand <= xmax * 1.5]
  lab_size <- if (use_fine) 2.0 else 2.3
  cat(sprintf("mean-time grid: %d network(s) × %d stage rows (%s, shared LOG x-scale)\n",
              length(net_names), length(levs), if (use_fine) "fine body+KES split" else "coarse"))
  ggplot(df) +
    # one THIN horizontal bar per (stage, network) cell — geom_rect (not geom_col) so both x-ends are
    # positive and the log axis is well-defined; ymin/ymax set the (thin) bar height, x the length.
    geom_rect(aes(xmin = X_FLOOR, xmax = x_disp, ymin = 1 - BAR_HH, ymax = 1 + BAR_HH, fill = stage)) +
    geom_text(aes(x = x_disp, label = lab), y = 1, hjust = -0.06, size = lab_size, colour = "grey25") +
    # rows = stage (label on the LEFT via switch="y"), cols = network (label on top). Shared log x-scale.
    facet_grid(rows = vars(stage), cols = vars(network), switch = "y",
               labeller = labeller(stage = shorts)) +
    scale_fill_manual(values = cols, guide = "none") +
    scale_x_log10(breaks = brk, labels = brk, expand = expansion(mult = c(0.02, 0.40))) +
    scale_y_continuous(limits = c(Y_LO, Y_HI), expand = expansion(mult = c(0, 0))) +
    labs(title = title,
         subtitle = sprintf("recency-weighted · exponential ½-life %d forges · shared LOG x-scale across networks%s",
                            RECENCY_HALF_LIFE, if (use_fine) " · body+KES split (stage-detail)" else ""),
         x = "recency-weighted mean milliseconds (log scale)", y = NULL) +
    theme_minimal(base_size = 12) +
    theme(plot.title = element_text(face = "bold", hjust = 0.5),
          plot.subtitle = element_text(colour = "grey40", size = 9, hjust = 0.5),
          strip.placement = "outside",
          strip.text.y.left = element_text(angle = 0, hjust = 1, size = if (use_fine) 7 else 8),
          strip.text.x = element_text(face = "bold", size = 11),             # network name, on top
          panel.grid.major.y = element_blank(),
          panel.grid.minor = element_blank(),
          panel.spacing.y = unit(0.8, "pt"),   # FIX 1: tighter row-to-row gap (was 1.5pt) → dense grid
          axis.text.y = element_blank(), axis.ticks.y = element_blank())
}

# ── donut: share of forge time ───────────────────────────────────────────────
# `aggregate=TRUE` drops the per-network pct from the legend labels (plain stage names) so the
# two columns' legends are IDENTICAL and patchwork collects ONE shared row-3 legend; the pct
# stays as the on-slice text. The single-network figure keeps the rich "stage — NN%" labels.
forge_donut_plot <- function(P, title = "share of forge time", aggregate = FALSE) {
  pie_df <- P$pie_df
  labs_use <- if (aggregate) stage_labels[as.character(pie_df$stage)] else pie_df$leg
  brks <- if (aggregate) stage_levels else as.character(pie_df$stage)
  labs2 <- if (aggregate) stage_labels[stage_levels] else pie_df$leg
  ggplot(pie_df, aes(x = 2, y = pct, fill = stage)) +
    geom_col(width = 1, colour = "white", linewidth = 0.4) +
    coord_polar(theta = "y", direction = -1) +
    xlim(0.4, 2.5) +
    geom_text(aes(label = ifelse(pct >= 6, sprintf("%.0f%%", pct), "")),
              position = position_stack(vjust = 0.5), size = 3.3, colour = "white") +
    scale_fill_manual(values = stage_colors, breaks = brks, labels = labs2, name = NULL) +
    labs(title = title) +
    guides(fill = guide_legend(ncol = 2, byrow = TRUE)) +
    theme_void(base_size = 12) +
    theme(plot.title = element_text(face = "bold", hjust = 0.5),
          legend.position = "bottom", legend.text = element_text(size = 8),
          legend.key.size = unit(0.85, "lines"),
          plot.margin = margin(t = 6, r = 8, b = 6, l = 8))
}

# ── cross-network stage-share: ONE 100% stacked bar per network ──────────────
# Per-network donuts are hard to compare (you eyeball two rings); a single 100%-stacked bar with
# one horizontal bar PER NETWORK, each segmented by the SAME stages in the SAME order, lets you
# read straight across "where does preview spend its forge time vs preprod?". Uses each network's
# recency-weighted stage pct (P$means$pct, already summing to 100). `prepared` is the list of
# forge_prepare() bundles; `net_names` labels the bars in the given order (first = top bar).
forge_stage_share_bar <- function(prepared, net_names, title = "share of forge time by network") {
  df <- do.call(rbind, lapply(seq_along(prepared), function(i) {
    m <- prepared[[i]]$means
    data.frame(network = net_names[[i]], stage = as.character(m$stage), pct = m$pct,
               stringsAsFactors = FALSE)
  }))
  # Match the Row-1 timeline's stacking direction: the timeline lays stages out along increasing
  # x as wake→…→residual (wake at the "0" left edge). geom_col + position_stack puts the FIRST
  # factor level at the top of the stack (= the RIGHT after coord_flip), so we REVERSE the levels
  # here → the last level (wake) lands at y=0 = the LEFT after the flip, giving wake→…→residual
  # left→right, exactly as in the timeline. The legend keeps wake→residual order via `breaks`.
  df$stage <- factor(df$stage, levels = rev(stage_levels))
  # coord_flip reverses the visual order, so reverse the levels to keep the first network on top.
  df$network <- factor(df$network, levels = rev(net_names))
  ggplot(df, aes(x = network, y = pct, fill = stage)) +
    geom_col(width = 0.62, colour = "white", linewidth = 0.3) +
    geom_text(aes(label = ifelse(pct >= 5, sprintf("%.0f%%", pct), "")),
              position = position_stack(vjust = 0.5), size = 3.0, colour = "white") +
    coord_flip() +
    scale_fill_manual(values = stage_colors, breaks = stage_levels,
                      labels = stage_labels[stage_levels], name = NULL) +
    scale_y_continuous(expand = expansion(mult = c(0, 0.01)),
                       labels = function(x) paste0(x, "%")) +
    labs(title = title, x = NULL, y = "share of recency-weighted forge time") +
    guides(fill = guide_legend(nrow = 2, byrow = TRUE)) +
    theme_minimal(base_size = 12) +
    theme(plot.title = element_text(face = "bold", hjust = 0.5),
          panel.grid.major.y = element_blank(),
          axis.text.y = element_text(face = "bold"),
          legend.position = "bottom", legend.text = element_text(size = 8),
          legend.key.size = unit(0.85, "lines"))
}

# ── relay share of landed blocks over time (Package D) ───────────────────────
forge_relay_share_plot <- function(P) {
  share_note <- function(msg) {
    ggplot() +
      annotate("text", x = 0, y = 0, label = msg, size = 3.1, colour = "grey40", lineheight = 0.95) +
      labs(title = "relay share of landed blocks") +
      theme_void(base_size = 12) +
      theme(plot.title = element_text(face = "bold", hjust = 0.5))
  }
  if (P$have_relay_cols && !is.null(P$attrib_landed) && nrow(P$attrib_landed) > 0) {
    ggplot(P$attrib_landed, aes(k, cum_share)) +
      geom_step(colour = "grey45", linewidth = 0.5, direction = "hv") +
      geom_point(aes(colour = path), size = 2.4) +
      scale_colour_manual(values = path_colors, breaks = path_levels, labels = path_labels,
                          name = "diffusion path", drop = FALSE) +
      scale_y_continuous(limits = c(0, 100), expand = expansion(mult = c(0.02, 0.06))) +
      labs(title = "relay share of landed blocks", subtitle = P$relay_share_headline,
           x = "landed forge (chronological)", y = "cumulative relay-carried %") +
      theme_minimal(base_size = 12) +
      theme(plot.title = element_text(face = "bold"), panel.grid.minor = element_blank(),
            legend.position = "bottom", legend.text = element_text(size = 8),
            legend.key.size = unit(0.8, "lines")) +
      guides(colour = guide_legend(nrow = 2, byrow = TRUE, override.aes = list(size = 3)))
  } else if (P$have_relay_cols) {
    share_note("no landed forges to attribute yet")
  } else {
    share_note("forge-diffusion.csv has no relay_* columns\n(pre-A1 CSV) — path unknown")
  }
}

# ── device helpers (shared by both entry points) ─────────────────────────────
forge_has_cairo <- function() isTRUE(capabilities("cairo"))
forge_pdf_device <- function() if (forge_has_cairo()) grDevices::cairo_pdf else grDevices::pdf
forge_save_png <- function(file, plot, ...) {
  if (forge_has_cairo()) {
    ggsave(file, plot, ..., dpi = 150, bg = "white", device = "png", type = "cairo")
  } else {
    ggsave(file, plot, ..., dpi = 150, bg = "white")
  }
}
