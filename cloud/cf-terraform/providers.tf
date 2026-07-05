# Cloudflare Terraform provider configuration.
#
# State captured: 2026-07-04
# Account: c1fe99e5a421ac98af478e51dda5db4f
# Zones:
#   kalxas.com  → 82ff87857a6ea4450075f6b5c4416a9e
#   kalxas.rest → 77c8322c1e80c07fba86ef24a80d95d6
#
# IMPORTANT: All resources already exist in Cloudflare. You MUST run
# `terraform import` for each resource before `terraform plan/apply`.
# See README.md for the full import commands.

terraform {
  required_providers {
    cloudflare = {
      source  = "cloudflare/cloudflare"
      version = "~> 4.0"
    }
  }
  required_version = ">= 1.5"
}

# Supply via TF_VAR_cloudflare_api_token or -var='cloudflare_api_token=...'
# NEVER commit a token value. Required scopes:
#   Zone:DNS:Edit, Zone:Rule Sets:Edit, Zone:Cache Rules:Edit
variable "cloudflare_api_token" {
  description = "Cloudflare API token with Zone:DNS:Edit + Zone:Rule Sets:Edit + Zone:Cache Rules:Edit."
  type        = string
  sensitive   = true
}

provider "cloudflare" {
  api_token = var.cloudflare_api_token
}

locals {
  account_id          = "c1fe99e5a421ac98af478e51dda5db4f"
  zone_id_kalxas_com  = "82ff87857a6ea4450075f6b5c4416a9e"
  zone_id_kalxas_rest = "77c8322c1e80c07fba86ef24a80d95d6"
}
