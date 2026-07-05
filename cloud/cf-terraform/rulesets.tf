# Cloudflare ruleset resources for kalxas.com and kalxas.rest.
#
# State captured: 2026-07-04.
#
# Three phase-rulesets per zone (6 total):
#   - http_ratelimit              — per-IP rate limiting
#   - http_request_firewall_custom — WAF custom block rules
#   - http_request_cache_settings  — edge cache settings
#
# These are zone-level "default" phase entrypoints. Each already exists in
# Cloudflare. Import before applying — see README.md for import commands.

# ===========================================================================
# kalxas.com rulesets
# ===========================================================================

# ---------------------------------------------------------------------------
# kalxas.com — Rate-limit (http_ratelimit)
# Ruleset ID: e608367588414090be592fb4a2bef6a2
#
# Rule: B1+B2 per-IP rate-limit — sentry-api /v1+/mcp + Box B node APIs
#   150 req / 10s window, per (ip.src, cf.colo.id). Mitigation 10s block.
# ---------------------------------------------------------------------------
resource "cloudflare_ruleset" "kalxas_com_ratelimit" {
  zone_id     = local.zone_id_kalxas_com
  name        = "default"
  description = ""
  kind        = "zone"
  phase       = "http_ratelimit"

  rules {
    action      = "block"
    description = "B1+B2: per-IP rate-limit — sentry-api /v1+/mcp + Box B node APIs (kupo/ogmios/utxorpc/index)"
    enabled     = true
    expression  = "(http.host eq \"sentry-api.kalxas.com\" and (starts_with(http.request.uri.path, \"/v1/\") or starts_with(http.request.uri.path, \"/mcp\"))) or (http.host in {\"kupo.kalxas.com\" \"ogmios.kalxas.com\" \"utxorpc.kalxas.com\" \"index.kalxas.com\"})"

    ratelimit {
      # Characteristics: per (source IP, PoP) to avoid shared-NAT false-positives.
      # cf.colo.id requires the Free plan's single rate-limit rule allowance.
      characteristics     = ["ip.src", "cf.colo.id"]
      period              = 10
      requests_per_period = 150
      mitigation_timeout  = 10
    }
  }
}

# ---------------------------------------------------------------------------
# kalxas.com — WAF custom rules (http_request_firewall_custom)
# Ruleset ID: b9febeb60f3d44dfbcc2dbbe25215407
#
# Rule: Block non-read HTTP methods to Box B node APIs.
#   kupo/ogmios/utxorpc/index only accept GET/POST/HEAD/OPTIONS.
#   Any other method (PUT, DELETE, PATCH, …) is rejected at the edge.
# ---------------------------------------------------------------------------
resource "cloudflare_ruleset" "kalxas_com_waf" {
  zone_id     = local.zone_id_kalxas_com
  name        = "default"
  description = ""
  kind        = "zone"
  phase       = "http_request_firewall_custom"

  rules {
    action      = "block"
    description = "B2 WAF: block non-read methods to Box B node APIs (only GET/POST/HEAD/OPTIONS used)"
    enabled     = true
    expression  = "(http.host in {\"kupo.kalxas.com\" \"ogmios.kalxas.com\" \"utxorpc.kalxas.com\" \"index.kalxas.com\"}) and not (http.request.method in {\"GET\" \"POST\" \"HEAD\" \"OPTIONS\"})"
  }
}

# ---------------------------------------------------------------------------
# kalxas.com — Cache settings (http_request_cache_settings)
# Ruleset ID: 34b19844c9ff4a3faa6cd8bf1b5a4ceb
#
# Rule: B4 edge-cache GET reads on kupo + index — 5s TTL override.
#   Absorbs burst-duplicate queries (e.g. dashboard polls) at the CF edge
#   before they reach the origin. Browser respects the origin Cache-Control.
# ---------------------------------------------------------------------------
resource "cloudflare_ruleset" "kalxas_com_cache" {
  zone_id     = local.zone_id_kalxas_com
  name        = "default"
  description = ""
  kind        = "zone"
  phase       = "http_request_cache_settings"

  rules {
    action      = "set_cache_settings"
    description = "B4: edge-cache GET reads on Box B (kupo/index) — 5s TTL, absorbs burst-duplicate queries"
    enabled     = true
    expression  = "(http.request.method eq \"GET\" and http.host in {\"kupo.kalxas.com\" \"index.kalxas.com\"})"

    action_parameters {
      cache = true

      edge_ttl {
        mode    = "override_origin"
        default = 5
      }

      browser_ttl {
        # Let the origin's Cache-Control header govern client-side caching;
        # only the edge TTL is overridden.
        mode = "respect_origin"
      }
    }
  }
}

# ===========================================================================
# kalxas.rest rulesets
# ===========================================================================

# ---------------------------------------------------------------------------
# kalxas.rest — Rate-limit (http_ratelimit)
# Ruleset ID: eaa0cbd4998a481db9aeb958d45138b8
#
# Rule: B2 per-IP rate-limit — cardanoscan REST ({net}.kalxas.rest).
#   Same thresholds as kalxas.com: 150 req / 10s, mitigation 10s block.
# ---------------------------------------------------------------------------
resource "cloudflare_ruleset" "kalxas_rest_ratelimit" {
  zone_id     = local.zone_id_kalxas_rest
  name        = "default"
  description = ""
  kind        = "zone"
  phase       = "http_ratelimit"

  rules {
    action      = "block"
    description = "B2: per-IP rate-limit — cardanoscan REST ({net}.kalxas.rest)"
    enabled     = true
    expression  = "(http.host in {\"mainnet.kalxas.rest\" \"preprod.kalxas.rest\" \"preview.kalxas.rest\"})"

    ratelimit {
      characteristics     = ["ip.src", "cf.colo.id"]
      period              = 10
      requests_per_period = 150
      mitigation_timeout  = 10
    }
  }
}

# ---------------------------------------------------------------------------
# kalxas.rest — WAF custom rules (http_request_firewall_custom)
# Ruleset ID: 796a7cab559e4328bca6d69477dd1cf4
#
# Rule: Block non-read methods to cardanoscan REST (read-only API).
#   mainnet/preprod/preview.kalxas.rest only accept GET/HEAD/OPTIONS/POST.
# ---------------------------------------------------------------------------
resource "cloudflare_ruleset" "kalxas_rest_waf" {
  zone_id     = local.zone_id_kalxas_rest
  name        = "default"
  description = ""
  kind        = "zone"
  phase       = "http_request_firewall_custom"

  rules {
    action      = "block"
    description = "B2 WAF: block non-read methods to cardanoscan REST (read-only)"
    enabled     = true
    expression  = "(http.host in {\"mainnet.kalxas.rest\" \"preprod.kalxas.rest\" \"preview.kalxas.rest\"}) and not (http.request.method in {\"GET\" \"HEAD\" \"OPTIONS\" \"POST\"})"
  }
}

# ---------------------------------------------------------------------------
# kalxas.rest — Cache settings (http_request_cache_settings)
# Ruleset ID: 1e9605f0c47d4326969717ffc1da293c
#
# Rule: B4 edge-cache GET reads on {net}.kalxas.rest — 5s TTL override.
# ---------------------------------------------------------------------------
resource "cloudflare_ruleset" "kalxas_rest_cache" {
  zone_id     = local.zone_id_kalxas_rest
  name        = "default"
  description = ""
  kind        = "zone"
  phase       = "http_request_cache_settings"

  rules {
    action      = "set_cache_settings"
    description = "B4: edge-cache GET reads on cardanoscan REST — 5s TTL"
    enabled     = true
    expression  = "(http.request.method eq \"GET\" and http.host in {\"mainnet.kalxas.rest\" \"preprod.kalxas.rest\" \"preview.kalxas.rest\"})"

    action_parameters {
      cache = true

      edge_ttl {
        mode    = "override_origin"
        default = 5
      }

      browser_ttl {
        mode = "respect_origin"
      }
    }
  }
}
