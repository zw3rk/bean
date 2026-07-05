# Cloudflare Terraform — kalxas.com + kalxas.rest

Terraform capture of the Cloudflare configuration for the Kalxas edge.
State as of **2026-07-04**.

## What is captured

| Resource | Zone | Count |
|---|---|---|
| DNS records | kalxas.com | 18 (15 canonical + 3 RETIRING; see §Retiring) |
| DNS records | kalxas.rest | 5 (4 canonical + 1 RETIRING) |
| Rate-limit ruleset | kalxas.com | 1 ruleset, 1 rule |
| Rate-limit ruleset | kalxas.rest | 1 ruleset, 1 rule |
| WAF custom ruleset | kalxas.com | 1 ruleset, 1 rule |
| WAF custom ruleset | kalxas.rest | 1 ruleset, 1 rule |
| Cache settings ruleset | kalxas.com | 1 ruleset, 1 rule |
| Cache settings ruleset | kalxas.rest | 1 ruleset, 1 rule |

**Not captured** (manage via CF dashboard or separate tooling):
- Cloudflare Workers scripts and bindings (`coordinator-cf`, `sentry-api-cf`)
- WAF managed rulesets (Pro+ tier)
- Page Rules (none active)
- R2 buckets and bindings
- CF Access / Zero Trust policies

## Prerequisites

```sh
# Install Terraform (>= 1.5)
nix run nixpkgs#terraform -- version

# Install the Cloudflare provider (runs `terraform init`)
cd cloud/cf-terraform
nix run nixpkgs#terraform -- init
```

## Required token scopes

The API token in `~/.config/cloudflare/kalxas-token` needs:
- **Zone:DNS:Edit** — read and write DNS records
- **Zone:Rule Sets:Edit** — read and write rulesets (rate-limit, WAF, cache)

Supply it via the environment (never in a file):
```sh
export TF_VAR_cloudflare_api_token=$(cat ~/.config/cloudflare/kalxas-token)
```

## Importing existing state

All resources already exist in Cloudflare. You **must** import them before
running `terraform plan` or `terraform apply`. Run these import commands once:

```sh
cd cloud/cf-terraform
TF=$(nix run nixpkgs#terraform --)

# DNS records — kalxas.com (zone 82ff87857a6ea4450075f6b5c4416a9e)
$TF import cloudflare_record.kalxas_com_a_index       82ff87857a6ea4450075f6b5c4416a9e/9b5b093a364627fdfff2deb8211472b2
$TF import cloudflare_record.kalxas_com_a_kupo        82ff87857a6ea4450075f6b5c4416a9e/85008266d7180ddf3f1595d82a1a55b1
$TF import cloudflare_record.kalxas_com_a_ogmios      82ff87857a6ea4450075f6b5c4416a9e/0dfe748ff0da0ec48deaed2e9ef9aa39
$TF import cloudflare_record.kalxas_com_a_utxorpc     82ff87857a6ea4450075f6b5c4416a9e/cb1244978ad55c84d026b4e153254f25
$TF import cloudflare_record.kalxas_com_a_ingest      82ff87857a6ea4450075f6b5c4416a9e/413da691878b20e5b93245b1e9e4df03
$TF import cloudflare_record.kalxas_com_aaaa_ingest   82ff87857a6ea4450075f6b5c4416a9e/e9c45a896fa894e24dd118fc4943e333
$TF import cloudflare_record.kalxas_com_cname_intel   82ff87857a6ea4450075f6b5c4416a9e/5a9ad15b5bf72ab51dd0d736eee0f0e8
$TF import cloudflare_record.kalxas_com_aaaa_coordinator  82ff87857a6ea4450075f6b5c4416a9e/83ff49e2748d60df4469db010b9d0ca4
$TF import cloudflare_record.kalxas_com_aaaa_sentry_api   82ff87857a6ea4450075f6b5c4416a9e/98cf328de3d8af267c5c611bdc146ed2
$TF import cloudflare_record.kalxas_com_aaaa_sentry       82ff87857a6ea4450075f6b5c4416a9e/b79d76ac93c3217ea41d2b89c36ba051
$TF import cloudflare_record.kalxas_com_txt_apex          82ff87857a6ea4450075f6b5c4416a9e/a599f4cc19f4139932b3f1636894ebdf
$TF import cloudflare_record.kalxas_com_txt_star_domainkey 82ff87857a6ea4450075f6b5c4416a9e/e4d36fd14c10dfcc8b005de297f76b99
$TF import cloudflare_record.kalxas_com_txt_dmarc     82ff87857a6ea4450075f6b5c4416a9e/647e478732abf57ee76b3146fdc4b6c3
# RETIRING — import to track; remove resource + run apply when #61 is done
$TF import cloudflare_record.kalxas_com_a_idx              82ff87857a6ea4450075f6b5c4416a9e/bc2b52b883824d4201918f7fd93bcf1c
$TF import cloudflare_record.kalxas_com_aaaa_idx           82ff87857a6ea4450075f6b5c4416a9e/785a830f955ad3a273f05662dcb70d61
$TF import cloudflare_record.kalxas_com_cname_mainnet_idx  82ff87857a6ea4450075f6b5c4416a9e/ff7f70a1f8d46cbb87058b5c41fe0309
$TF import cloudflare_record.kalxas_com_cname_preprod_idx  82ff87857a6ea4450075f6b5c4416a9e/798ab2084ab848174e4679dca962a03a
$TF import cloudflare_record.kalxas_com_cname_preview_idx  82ff87857a6ea4450075f6b5c4416a9e/fb00f81cd9c646989f6d51b189c813fa

# DNS records — kalxas.rest (zone 77c8322c1e80c07fba86ef24a80d95d6)
$TF import cloudflare_record.kalxas_rest_a_mainnet   77c8322c1e80c07fba86ef24a80d95d6/c790c13db1656ba9893fe87009ffa388
$TF import cloudflare_record.kalxas_rest_a_preprod   77c8322c1e80c07fba86ef24a80d95d6/de23efbf095b3518f427e1bc0e5df026
$TF import cloudflare_record.kalxas_rest_a_preview   77c8322c1e80c07fba86ef24a80d95d6/8423fe72c29f30b7083fd5d782c4aac5
$TF import cloudflare_record.kalxas_rest_cname_apex  77c8322c1e80c07fba86ef24a80d95d6/4ca64c8df35c3b2fedcdc33e6c29952d
# RETIRING
$TF import cloudflare_record.kalxas_rest_cname_star  77c8322c1e80c07fba86ef24a80d95d6/c70350fb288cd908b3713a74b11996f6

# Rulesets — format: zone/<zone_id>/<ruleset_id>
$TF import cloudflare_ruleset.kalxas_com_ratelimit  zone/82ff87857a6ea4450075f6b5c4416a9e/e608367588414090be592fb4a2bef6a2
$TF import cloudflare_ruleset.kalxas_com_waf        zone/82ff87857a6ea4450075f6b5c4416a9e/b9febeb60f3d44dfbcc2dbbe25215407
$TF import cloudflare_ruleset.kalxas_com_cache      zone/82ff87857a6ea4450075f6b5c4416a9e/34b19844c9ff4a3faa6cd8bf1b5a4ceb
$TF import cloudflare_ruleset.kalxas_rest_ratelimit zone/77c8322c1e80c07fba86ef24a80d95d6/eaa0cbd4998a481db9aeb958d45138b8
$TF import cloudflare_ruleset.kalxas_rest_waf       zone/77c8322c1e80c07fba86ef24a80d95d6/796a7cab559e4328bca6d69477dd1cf4
$TF import cloudflare_ruleset.kalxas_rest_cache     zone/77c8322c1e80c07fba86ef24a80d95d6/1e9605f0c47d4326969717ffc1da293c
```

## Usage

```sh
cd cloud/cf-terraform
export TF_VAR_cloudflare_api_token=$(cat ~/.config/cloudflare/kalxas-token)

# After importing, check for drift vs live CF config:
nix run nixpkgs#terraform -- plan

# Apply a planned change (e.g. removing a RETIRING record after #61):
nix run nixpkgs#terraform -- apply
```

A clean `terraform plan` (no changes) confirms live CF state matches this
capture. Any output means the live config has drifted from what is here.

## Retiring records (#61)

The following records point to the legacy `*.idx.kalxas.com` direct-to-box
routing. They are being decommissioned concurrently with this capture (#61):

- `cloudflare_record.kalxas_com_a_idx`
- `cloudflare_record.kalxas_com_aaaa_idx`
- `cloudflare_record.kalxas_com_cname_mainnet_idx`
- `cloudflare_record.kalxas_com_cname_preprod_idx`
- `cloudflare_record.kalxas_com_cname_preview_idx`
- `cloudflare_record.kalxas_rest_cname_star`

When #61 is complete, delete those resource blocks from `dns.tf` and run
`terraform apply`. Do not add new services under `idx.kalxas.com`.

## API token scopes — security recommendation

The main token currently has **API-Tokens:Edit** scope, which was needed to
mint the least-privilege DNS-only and R2-S3 tokens. Now that those tokens
are minted, **the `API-Tokens:Edit` scope on the main token should be
removed** (or the main token retired in favour of the least-privilege
tokens). This narrows the blast radius if the main token is ever leaked.
Narrow or rotate via the Cloudflare dashboard → My Profile → API Tokens.
