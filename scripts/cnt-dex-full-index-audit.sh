#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat <<'EOF'
usage: scripts/cnt-dex-full-index-audit.sh --off-heap-index=<dir> --out-dir=<dir> [options]

Options:
  --audit=<name|all>          Audit to run. Default: all.
                             Names: muesli-orderbook, muesli-amm-one-side-deposit,
                             geniusyield-orderbook, splash-spectrum-consumed-order.
  --progress-every=<n>        Forwarded to audit CLIs. Default: 10000.
  --timeout-seconds=<n>       Wrap each audit in timeout(1). Default: 0 (no timeout).
  -h, --help                  Show this help.

Environment:
  GRADLE_CMD                  Gradle executable. Default: gradle.

The script archives command, stdout, stderr, start/end UTC, status, final JSON, and
audit-matrix.tsv for each run. Run it from the nix dev shell.
EOF
}

audit="all"
index_dir=""
out_dir=""
progress_every="10000"
timeout_seconds="0"

for arg in "$@"; do
  case "$arg" in
    --audit=*) audit="${arg#*=}" ;;
    --off-heap-index=*) index_dir="${arg#*=}" ;;
    --out-dir=*) out_dir="${arg#*=}" ;;
    --progress-every=*) progress_every="${arg#*=}" ;;
    --timeout-seconds=*) timeout_seconds="${arg#*=}" ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $arg" >&2; usage >&2; exit 2 ;;
  esac
done

if [ -z "$index_dir" ] || [ -z "$out_dir" ]; then
  usage >&2
  exit 2
fi
case "$progress_every" in (*[!0-9]*|'') echo "--progress-every must be a non-negative integer" >&2; exit 2 ;; esac
case "$timeout_seconds" in (*[!0-9]*|'') echo "--timeout-seconds must be a non-negative integer" >&2; exit 2 ;; esac

if [ ! -d "$index_dir" ]; then
  echo "off-heap index does not exist: $index_dir" >&2
  exit 2
fi

gradle_cmd="${GRADLE_CMD:-gradle}"
mkdir -p "$out_dir"

all_audits=(
  muesli-orderbook
  muesli-amm-one-side-deposit
  geniusyield-orderbook
  splash-spectrum-consumed-order
)

selected=()
if [ "$audit" = "all" ]; then
  selected=("${all_audits[@]}")
else
  found=0
  for candidate in "${all_audits[@]}"; do
    if [ "$audit" = "$candidate" ]; then
      found=1
      selected=("$candidate")
      break
    fi
  done
  if [ "$found" -ne 1 ]; then
    echo "unknown audit: $audit" >&2
    exit 2
  fi
fi

task_of() {
  case "$1" in
    muesli-orderbook) echo ":bean-index:muesliOrderBookAudit" ;;
    muesli-amm-one-side-deposit) echo ":bean-index:muesliAmmOneSideDepositAudit" ;;
    geniusyield-orderbook) echo ":bean-index:geniusYieldOrderBookAudit" ;;
    splash-spectrum-consumed-order) echo ":bean-index:splashSpectrumConsumedOrderAudit" ;;
    *) return 1 ;;
  esac
}

prop_of() {
  case "$1" in
    muesli-orderbook) echo "muesliOrderBookAuditArgs" ;;
    muesli-amm-one-side-deposit) echo "muesliAmmOneSideDepositAuditArgs" ;;
    geniusyield-orderbook) echo "geniusYieldOrderBookAuditArgs" ;;
    splash-spectrum-consumed-order) echo "splashSpectrumConsumedOrderAuditArgs" ;;
    *) return 1 ;;
  esac
}

json_of() {
  case "$1" in
    muesli-orderbook) echo "muesli-orderbook.json" ;;
    muesli-amm-one-side-deposit) echo "muesli-amm-one-side-deposit.json" ;;
    geniusyield-orderbook) echo "geniusyield-orderbook.json" ;;
    splash-spectrum-consumed-order) echo "splash-spectrum-consumed-order.json" ;;
    *) return 1 ;;
  esac
}

status_of() {
  case "$1" in
    muesli-orderbook) echo "muesli-orderbook-discovery.status" ;;
    muesli-amm-one-side-deposit) echo "muesli-amm-one-side-discovery.status" ;;
    geniusyield-orderbook) echo "geniusyield-orderbook-discovery.status" ;;
    splash-spectrum-consumed-order) echo "splash-spectrum-consumed-order-discovery.status" ;;
    *) return 1 ;;
  esac
}

extra_args_of() {
  case "$1" in
    splash-spectrum-consumed-order)
      printf '%s' ' --stop-after-requirements --require-spent-order --require-consumed-tx --require-before-pool-context --require-after-pool-context'
      ;;
  esac
}

json_value() {
  local file="$1" expr="$2" fallback="${3:-}"
  if command -v jq >/dev/null 2>&1 && [ -s "$file" ]; then
    jq -r "$expr // \"$fallback\"" "$file" 2>/dev/null || printf '%s\n' "$fallback"
  else
    printf '%s\n' "$fallback"
  fi
}

json_number() {
  local file="$1" expr="$2"
  json_value "$file" "$expr" "0"
}

verdict_of() {
  local audit_name="$1" json="$2" status="$3"
  if [ "$status" != "0" ]; then
    printf 'blocked_command_status_%s' "$status"
    return
  fi
  case "$audit_name" in
    muesli-orderbook)
      local full cancel
      full="$(json_number "$json" '.redeemers.full_match')"
      cancel="$(json_number "$json" '.redeemers.cancel')"
      if [ "${full:-0}" -gt 0 ] || [ "${cancel:-0}" -gt 0 ]; then
        printf 'usable_redeemer_found'
      else
        printf 'blocked_no_full_match_or_cancel_redeemer'
      fi
      ;;
    muesli-amm-one-side-deposit)
      local one_side
      one_side="$(json_number "$json" '.steps.one_side_deposit')"
      if [ "${one_side:-0}" -gt 0 ]; then
        printf 'usable_one_side_deposit_found'
      else
        printf 'blocked_no_one_side_deposit'
      fi
      ;;
    geniusyield-orderbook)
      local orders fills cancels
      orders="$(json_number "$json" '.orders.candidates')"
      fills="$(json_number "$json" '.order_redeemers.fill')"
      cancels="$(json_number "$json" '.order_redeemers.cancel')"
      if [ "${orders:-0}" -gt 0 ] && { [ "${fills:-0}" -gt 0 ] || [ "${cancels:-0}" -gt 0 ]; }; then
        printf 'usable_orderbook_redeemer_found'
      else
        printf 'blocked_no_order_candidate_or_redeemer'
      fi
      ;;
    splash-spectrum-consumed-order)
      local satisfied same_tx
      satisfied="$(json_value "$json" '.requirements_satisfied' "false")"
      same_tx="$(json_number "$json" '.pool_context.consumed_txs_with_before_and_after_pool_context')"
      if [ "$satisfied" = "true" ] && [ "${same_tx:-0}" -gt 0 ]; then
        printf 'requirements_satisfied'
      else
        printf 'blocked_no_same_tx_before_after_pool_context'
      fi
      ;;
  esac
}

summary_of() {
  local audit_name="$1" json="$2"
  case "$audit_name" in
    muesli-orderbook)
      printf 'orders=%s spent=%s full_match=%s cancel=%s malformed=%s' \
        "$(json_number "$json" '.order_candidates')" \
        "$(json_number "$json" '.spend_status.spent')" \
        "$(json_number "$json" '.redeemers.full_match')" \
        "$(json_number "$json" '.redeemers.cancel')" \
        "$(json_number "$json" '.redeemers.malformed')"
      ;;
    muesli-amm-one-side-deposit)
      printf 'batch_orders=%s spent=%s one_side_deposit=%s malformed=%s' \
        "$(json_number "$json" '.batch_order_candidates')" \
        "$(json_number "$json" '.spent_batch_orders')" \
        "$(json_number "$json" '.steps.one_side_deposit')" \
        "$(json_number "$json" '.malformed_batch_orders')"
      ;;
    geniusyield-orderbook)
      printf 'configs=%s references=%s orders=%s fill=%s cancel=%s malformed=%s' \
        "$(json_number "$json" '.config.decoded')" \
        "$(json_number "$json" '.references.candidates')" \
        "$(json_number "$json" '.orders.candidates')" \
        "$(json_number "$json" '.order_redeemers.fill')" \
        "$(json_number "$json" '.order_redeemers.cancel')" \
        "$(json_number "$json" '.order_redeemers.malformed')"
      ;;
    splash-spectrum-consumed-order)
      printf 'requirements_satisfied=%s same_tx_context=%s tx_id=%s scan_complete=%s stop_reason=%s' \
        "$(json_value "$json" '.requirements_satisfied' "false")" \
        "$(json_number "$json" '.pool_context.consumed_txs_with_before_and_after_pool_context')" \
        "$(json_value "$json" '.pool_context.requirements_satisfied_tx_id' "")" \
        "$(json_value "$json" '.scan.complete' "false")" \
        "$(json_value "$json" '.scan.stop_reason' "")"
      ;;
  esac
}

run_audit() {
  local audit_name="$1"
  local task prop json_name status_name json status_file stdout stderr command_file start_file end_file args extra status
  task="$(task_of "$audit_name")"
  prop="$(prop_of "$audit_name")"
  json_name="$(json_of "$audit_name")"
  status_name="$(status_of "$audit_name")"
  json="$out_dir/$json_name"
  status_file="$out_dir/$status_name"
  stdout="$out_dir/$audit_name.stdout"
  stderr="$out_dir/$audit_name.stderr"
  command_file="$out_dir/$audit_name.command.txt"
  start_file="$out_dir/$audit_name.start_utc"
  end_file="$out_dir/$audit_name.end_utc"
  extra="$(extra_args_of "$audit_name")"
  args="--off-heap-index=$index_dir --out=$json --progress-every=$progress_every$extra"

  printf '%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" >"$start_file"
  if [ "$timeout_seconds" -gt 0 ]; then
    if ! command -v timeout >/dev/null 2>&1; then
      echo "timeout command not found but --timeout-seconds was set" >&2
      return 2
    fi
    printf 'timeout %s %q %q %q\n' "$timeout_seconds" "$gradle_cmd" "$task" "-P$prop=$args" >"$command_file"
    set +e
    (cd "$ROOT" && timeout "$timeout_seconds" "$gradle_cmd" "$task" "-P$prop=$args" --console=plain >"$stdout" 2>"$stderr")
    status=$?
    set -e
  else
    printf '%q %q %q\n' "$gradle_cmd" "$task" "-P$prop=$args" >"$command_file"
    set +e
    (cd "$ROOT" && "$gradle_cmd" "$task" "-P$prop=$args" --console=plain >"$stdout" 2>"$stderr")
    status=$?
    set -e
  fi
  printf '%s\n' "$status" >"$status_file"
  printf '%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" >"$end_file"
}

for audit_name in "${selected[@]}"; do
  run_audit "$audit_name"
done

matrix="$out_dir/audit-matrix.tsv"
printf 'audit\tcommand_status\tartifact_status\tverdict\tjson\tstatus_file\tstart_utc\tend_utc\tsummary\n' >"$matrix"
for audit_name in "${selected[@]}"; do
  json="$out_dir/$(json_of "$audit_name")"
  status_file="$out_dir/$(status_of "$audit_name")"
  status="$(tr -d '\r\n' <"$status_file" 2>/dev/null || printf 'missing')"
  artifact_status="$(json_value "$json" '.status' "missing")"
  verdict="$(verdict_of "$audit_name" "$json" "$status")"
  summary="$(summary_of "$audit_name" "$json" | tr '\t' ' ')"
  start_utc="$(tr -d '\r\n' <"$out_dir/$audit_name.start_utc" 2>/dev/null || true)"
  end_utc="$(tr -d '\r\n' <"$out_dir/$audit_name.end_utc" 2>/dev/null || true)"
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$audit_name" "$status" "$artifact_status" "$verdict" \
    "$(basename "$json")" "$(basename "$status_file")" "$start_utc" "$end_utc" "$summary" \
    >>"$matrix"
done

cat >"$out_dir/README.md" <<EOF
---
type: Report
title: "CNT/DEX full-index audit rerun"
---

# CNT/DEX Full-Index Audit Rerun

Index: \`$index_dir\`

Generated by: \`scripts/cnt-dex-full-index-audit.sh --audit=$audit --out-dir=$out_dir\`

See \`audit-matrix.tsv\` for protocol verdicts. A command status other than \`0\` is an archived
blocker, not production/public decoder evidence.
EOF

echo "wrote $matrix"
