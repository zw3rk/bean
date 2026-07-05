# DNS records for kalxas.com and kalxas.rest.
#
# State captured: 2026-07-04 (18 records in kalxas.com, 5 records in kalxas.rest).
#
# RETIRING (#61): *.idx.kalxas.com records (legacy index routing) are being
# decommissioned concurrently with this capture. They are included here with
# "RETIRING" markers for completeness and deletion tracking — do NOT treat
# them as canonical or add new services under *.idx.kalxas.com.
#
# Workers routing: coordinator/sentry/sentry-api use AAAA 100:: placeholders
# with proxied=true so Cloudflare Workers can intercept traffic. The address
# is irrelevant — CF never forwards it.

# ---------------------------------------------------------------------------
# kalxas.com — Box B service subdomains (proxied, routes through CF edge)
# ---------------------------------------------------------------------------

# index.kalxas.com → Box B (159.69.57.53), proxied (caddy + cfGuard)
resource "cloudflare_record" "kalxas_com_a_index" {
  zone_id = local.zone_id_kalxas_com
  name    = "index"
  value   = "159.69.57.53"
  type    = "A"
  proxied = true
  ttl     = 1
  comment = "A4x Box B service subdomain (grey; flip to proxied after caddy)"
}

# kupo.kalxas.com → Box B (159.69.57.53), proxied
resource "cloudflare_record" "kalxas_com_a_kupo" {
  zone_id = local.zone_id_kalxas_com
  name    = "kupo"
  value   = "159.69.57.53"
  type    = "A"
  proxied = true
  ttl     = 1
  comment = "A4x Box B service subdomain (grey; flip to proxied after caddy)"
}

# ogmios.kalxas.com → Box B (159.69.57.53), proxied
resource "cloudflare_record" "kalxas_com_a_ogmios" {
  zone_id = local.zone_id_kalxas_com
  name    = "ogmios"
  value   = "159.69.57.53"
  type    = "A"
  proxied = true
  ttl     = 1
  comment = "A4x Box B service subdomain (grey; flip to proxied after caddy)"
}

# utxorpc.kalxas.com → Box B (159.69.57.53), proxied
resource "cloudflare_record" "kalxas_com_a_utxorpc" {
  zone_id = local.zone_id_kalxas_com
  name    = "utxorpc"
  value   = "159.69.57.53"
  type    = "A"
  proxied = true
  ttl     = 1
  comment = "A4x Box B service subdomain (grey; flip to proxied after caddy)"
}

# ---------------------------------------------------------------------------
# kalxas.com — Box A service subdomains (unproxied, direct)
# ---------------------------------------------------------------------------

# ingest.kalxas.com → Box A intelligence (88.99.31.83), not proxied
resource "cloudflare_record" "kalxas_com_a_ingest" {
  zone_id = local.zone_id_kalxas_com
  name    = "ingest"
  value   = "88.99.31.83"
  type    = "A"
  proxied = false
  ttl     = 1
}

# ingest.kalxas.com IPv6 → Box A
resource "cloudflare_record" "kalxas_com_aaaa_ingest" {
  zone_id = local.zone_id_kalxas_com
  name    = "ingest"
  value   = "2a01:4f8:10a:785::2"
  type    = "AAAA"
  proxied = false
  ttl     = 1
}

# intel.kalxas.com → CNAME to ingest.kalxas.com (alias for intelligence box)
resource "cloudflare_record" "kalxas_com_cname_intel" {
  zone_id = local.zone_id_kalxas_com
  name    = "intel"
  value   = "ingest.kalxas.com"
  type    = "CNAME"
  proxied = false
  ttl     = 1
}

# ---------------------------------------------------------------------------
# kalxas.com — Cloudflare Workers routing (100:: placeholder, proxied)
# ---------------------------------------------------------------------------

# coordinator.kalxas.com → CF Workers (coordinator-cf)
resource "cloudflare_record" "kalxas_com_aaaa_coordinator" {
  zone_id = local.zone_id_kalxas_com
  name    = "coordinator"
  value   = "100::"
  type    = "AAAA"
  proxied = true
  ttl     = 1
}

# sentry-api.kalxas.com → CF Workers (sentry-api-cf)
resource "cloudflare_record" "kalxas_com_aaaa_sentry_api" {
  zone_id = local.zone_id_kalxas_com
  name    = "sentry-api"
  value   = "100::"
  type    = "AAAA"
  proxied = true
  ttl     = 1
}

# sentry.kalxas.com → CF Workers (sentry observatory UI)
resource "cloudflare_record" "kalxas_com_aaaa_sentry" {
  zone_id = local.zone_id_kalxas_com
  name    = "sentry"
  value   = "100::"
  type    = "AAAA"
  proxied = true
  ttl     = 1
}

# ---------------------------------------------------------------------------
# kalxas.com — Email hardening (SPF/DKIM/DMARC — send-nothing policy)
# ---------------------------------------------------------------------------

# SPF: reject all senders (domain sends no email)
resource "cloudflare_record" "kalxas_com_txt_apex" {
  zone_id = local.zone_id_kalxas_com
  name    = "@"
  value   = "\"v=spf1 -all\""
  type    = "TXT"
  proxied = false
  ttl     = 1
}

# DKIM: null key for all selectors (disables signing)
resource "cloudflare_record" "kalxas_com_txt_star_domainkey" {
  zone_id = local.zone_id_kalxas_com
  name    = "*._domainkey"
  value   = "\"v=DKIM1; p=\""
  type    = "TXT"
  proxied = false
  ttl     = 1
}

# DMARC: reject + strict alignment
resource "cloudflare_record" "kalxas_com_txt_dmarc" {
  zone_id = local.zone_id_kalxas_com
  name    = "_dmarc"
  value   = "\"v=DMARC1; p=reject; sp=reject; adkim=s; aspf=s;\""
  type    = "TXT"
  proxied = false
  ttl     = 1
}

# ---------------------------------------------------------------------------
# kalxas.com — RETIRING records (#61): legacy *.idx.kalxas.com routing
#
# These are the old direct-to-box index routing records. They are being
# decommissioned. Do NOT add new services under idx.kalxas.com. Once #61
# is complete, remove these four resources and run `terraform apply`.
# ---------------------------------------------------------------------------

# RETIRING: idx.kalxas.com IPv4 → Box B direct (unproxied legacy)
resource "cloudflare_record" "kalxas_com_a_idx" {
  zone_id = local.zone_id_kalxas_com
  name    = "idx"
  value   = "159.69.57.53"
  type    = "A"
  proxied = false
  ttl     = 1
}

# RETIRING: idx.kalxas.com IPv6 → Box B direct (unproxied legacy)
resource "cloudflare_record" "kalxas_com_aaaa_idx" {
  zone_id = local.zone_id_kalxas_com
  name    = "idx"
  value   = "2a01:4f8:231:890::2"
  type    = "AAAA"
  proxied = false
  ttl     = 1
}

# RETIRING: mainnet.idx.kalxas.com → idx.kalxas.com
resource "cloudflare_record" "kalxas_com_cname_mainnet_idx" {
  zone_id = local.zone_id_kalxas_com
  name    = "mainnet.idx"
  value   = "idx.kalxas.com"
  type    = "CNAME"
  proxied = false
  ttl     = 1
}

# RETIRING: preprod.idx.kalxas.com → idx.kalxas.com
resource "cloudflare_record" "kalxas_com_cname_preprod_idx" {
  zone_id = local.zone_id_kalxas_com
  name    = "preprod.idx"
  value   = "idx.kalxas.com"
  type    = "CNAME"
  proxied = false
  ttl     = 1
}

# RETIRING: preview.idx.kalxas.com → idx.kalxas.com
resource "cloudflare_record" "kalxas_com_cname_preview_idx" {
  zone_id = local.zone_id_kalxas_com
  name    = "preview.idx"
  value   = "idx.kalxas.com"
  type    = "CNAME"
  proxied = false
  ttl     = 1
}

# ===========================================================================
# kalxas.rest — cardanoscan REST per-network subdomains
# ===========================================================================

# mainnet.kalxas.rest → Box B (159.69.57.53), proxied
resource "cloudflare_record" "kalxas_rest_a_mainnet" {
  zone_id = local.zone_id_kalxas_rest
  name    = "mainnet"
  value   = "159.69.57.53"
  type    = "A"
  proxied = true
  ttl     = 1
  comment = "A4x Box B service subdomain (grey; flip to proxied after caddy)"
}

# preprod.kalxas.rest → Box B (159.69.57.53), proxied
resource "cloudflare_record" "kalxas_rest_a_preprod" {
  zone_id = local.zone_id_kalxas_rest
  name    = "preprod"
  value   = "159.69.57.53"
  type    = "A"
  proxied = true
  ttl     = 1
  comment = "A4x Box B service subdomain (grey; flip to proxied after caddy)"
}

# preview.kalxas.rest → Box B (159.69.57.53), proxied
resource "cloudflare_record" "kalxas_rest_a_preview" {
  zone_id = local.zone_id_kalxas_rest
  name    = "preview"
  value   = "159.69.57.53"
  type    = "A"
  proxied = true
  ttl     = 1
  comment = "A4x Box B service subdomain (grey; flip to proxied after caddy)"
}

# kalxas.rest apex → CNAME to kalxas.com (CF flattens to A at DNS serve time)
resource "cloudflare_record" "kalxas_rest_cname_apex" {
  zone_id = local.zone_id_kalxas_rest
  name    = "@"
  value   = "kalxas.com"
  type    = "CNAME"
  proxied = false
  ttl     = 1
}

# ---------------------------------------------------------------------------
# kalxas.rest — RETIRING record (#61): wildcard idx fallback
#
# *.kalxas.rest was a catch-all to idx.kalxas.com for subdomains not
# explicitly listed. Being retired together with *.idx.kalxas.com.
# Remove once #61 is complete.
# ---------------------------------------------------------------------------

# RETIRING: *.kalxas.rest → idx.kalxas.com catch-all
resource "cloudflare_record" "kalxas_rest_cname_star" {
  zone_id = local.zone_id_kalxas_rest
  name    = "*"
  value   = "idx.kalxas.com"
  type    = "CNAME"
  proxied = false
  ttl     = 1
}
