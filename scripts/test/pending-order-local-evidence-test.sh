#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fake_gradle="$TMP/gradle"
cat >"$fake_gradle" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

out=""
for arg in "$@"; do
  case "$arg" in
    -PpendingOrderEvidenceOut=*) out="${arg#-PpendingOrderEvidenceOut=}" ;;
  esac
done

[ "$1" = ":sentry-ingest:pendingOrderEvidence" ] || {
  echo "unexpected task: $1" >&2
  exit 2
}
[ -n "$out" ] || {
  echo "missing pendingOrderEvidenceOut property" >&2
  exit 2
}

mkdir -p "$out"
pending_tx_id=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
spending_tx_id=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
minswap_v2_tx_id=dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd
other_tx_id=cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc
pending_observed_at=2026-06-29T00:00:00Z
spending_observed_at=2026-06-29T00:00:01Z
minswap_v2_observed_at=2026-06-29T00:00:01Z
pending_fetched_at=2026-06-29T00:00:02Z
spending_fetched_at=2026-06-29T00:00:03Z
minswap_v2_fetched_at=2026-06-29T00:00:03Z

sha256_file() {
  node -e 'const crypto = require("node:crypto"); const fs = require("node:fs"); console.log(crypto.createHash("sha256").update(fs.readFileSync(process.argv[1])).digest("hex"));' "$1"
}

body_bytes() {
  wc -c <"$1" | tr -d ' '
}

write_spending_body_consuming() {
  local consumed_tx_id="$1"
  local consumed_output_index="$2"
  local out_file="$3"
  node - "$consumed_tx_id" "$consumed_output_index" "$out_file" <<'NODE'
const fs = require("node:fs");

const [txId, outputIndexText, outFile] = process.argv.slice(2);
const outputIndex = Number(outputIndexText);

function cborUint(value) {
  if (!Number.isSafeInteger(value) || value < 0) {
    throw new Error(`invalid output index: ${value}`);
  }
  if (value < 24) return Buffer.from([value]);
  if (value <= 0xff) return Buffer.from([0x18, value]);
  if (value <= 0xffff) {
    const out = Buffer.alloc(3);
    out[0] = 0x19;
    out.writeUInt16BE(value, 1);
    return out;
  }
  if (value <= 0xffffffff) {
    const out = Buffer.alloc(5);
    out[0] = 0x1a;
    out.writeUInt32BE(value, 1);
    return out;
  }
  const out = Buffer.alloc(9);
  out[0] = 0x1b;
  out.writeBigUInt64BE(BigInt(value), 1);
  return out;
}

fs.writeFileSync(
  outFile,
  Buffer.concat([
    Buffer.from("synthetic-spending-body:", "utf8"),
    Buffer.from([0x82, 0x58, 0x20]),
    Buffer.from(txId, "hex"),
    cborUint(outputIndex),
  ])
);
NODE
}

mkdir -p "$out/bodies/mainnet"
printf 'pending-body-cbor' >"$out/bodies/mainnet/$pending_tx_id.cbor"
write_spending_body_consuming "$pending_tx_id" 0 "$out/bodies/mainnet/$spending_tx_id.cbor"
printf 'minswap-v2-pending-body-cbor' >"$out/bodies/mainnet/$minswap_v2_tx_id.cbor"
pending_body_bytes="$(body_bytes "$out/bodies/mainnet/$pending_tx_id.cbor")"
spending_body_bytes="$(body_bytes "$out/bodies/mainnet/$spending_tx_id.cbor")"
minswap_v2_body_bytes="$(body_bytes "$out/bodies/mainnet/$minswap_v2_tx_id.cbor")"
pending_body_sha="$(sha256_file "$out/bodies/mainnet/$pending_tx_id.cbor")"
spending_body_sha="$(sha256_file "$out/bodies/mainnet/$spending_tx_id.cbor")"
minswap_v2_body_sha="$(sha256_file "$out/bodies/mainnet/$minswap_v2_tx_id.cbor")"

write_fetches() {
  local first_tx="${1:-$pending_tx_id}"
  local second_tx="${2:-$spending_tx_id}"
  local first_bytes="${3:-$pending_body_bytes}"
  local second_bytes="${4:-$spending_body_bytes}"
  local first_sha="${5:-$pending_body_sha}"
  local second_sha="${6:-$spending_body_sha}"
  local first_fetched_at="${7:-$pending_fetched_at}"
  local second_fetched_at="${8:-$spending_fetched_at}"
  printf 'method\tpath\tstatus\tbody_bytes\tbody_sha256\tfetched_at\nGET\t/v1/bodies/mainnet/tx/%s\t200\t%s\t%s\t%s\nGET\t/v1/bodies/mainnet/tx/%s\t200\t%s\t%s\t%s\n' \
    "$first_tx" "$first_bytes" "$first_sha" "$first_fetched_at" \
    "$second_tx" "$second_bytes" "$second_sha" "$second_fetched_at" \
    >"$out/coordinator-fetches.tsv"
}

write_minswap_v2_evidence() {
  local post="${1:-}"
  if [ -z "$post" ]; then
    post='{"network":"mainnet","status":"pending","dex":"MINSWAP_V2","tx_id":"dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd","output_index":0,"coin":2700000,"last_seen":"2026-06-29T00:00:01Z","intent":{"kind":"swap_exact_in","pool_id":"544188bb0cef476d81426abade5275c24d93e2a6fc33903617edc571baf9bd1a","offer":{"asset":"b3ba7e8d2e3fa5246d8389ec69470236b8de44fa1aa0dc42a40cfde0.457468657265756d","amount":"1155755147264"},"minimum_receive":{"asset":"lovelace","amount":"94852714"}}}'
  fi
  printf '{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s","observed_at":"%s"}\n' \
    "$minswap_v2_tx_id" "$minswap_v2_tx_id" "$minswap_v2_observed_at" \
    >"$out/minswap-v2-tx-body-seen.jsonl"
  printf 'method\tpath\tstatus\tbody_bytes\tbody_sha256\tfetched_at\nGET\t/v1/bodies/mainnet/tx/%s\t200\t%s\t%s\t%s\n' \
    "$minswap_v2_tx_id" "$minswap_v2_body_bytes" "$minswap_v2_body_sha" "$minswap_v2_fetched_at" \
    >"$out/minswap-v2-coordinator-fetches.tsv"
  printf '%s\n' "$post" >"$out/minswap-v2-pending-order-post.jsonl"
  printf '{"tip":{"slot":123,"hash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},"pair_count":1,"pairs":[{"lp_asset":"f5808c2c990d86da54bfc97d89cee6efa20cd8461616359478d96b4c.544188bb0cef476d81426abade5275c24d93e2a6fc33903617edc571baf9bd1a","pool_id":"544188bb0cef476d81426abade5275c24d93e2a6fc33903617edc571baf9bd1a","asset_a":{"ada":true},"asset_b":{"policy_id":"b3ba7e8d2e3fa5246d8389ec69470236b8de44fa1aa0dc42a40cfde0","asset_name":"457468657265756d","asset_id":"b3ba7e8d2e3fa5246d8389ec69470236b8de44fa1aa0dc42a40cfde0.457468657265756d"}}]}\n' \
    >"$out/minswap-v2-pool-pairs.json"
}

printf '{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s","observed_at":"%s"}\n{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s","observed_at":"%s"}\n' \
  "$pending_tx_id" "$pending_tx_id" "$pending_observed_at" \
  "$spending_tx_id" "$spending_tx_id" "$spending_observed_at" \
  >"$out/tx-body-seen.jsonl"
write_fetches
write_minswap_v2_evidence

pending_post='{"network":"mainnet","status":"pending","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000,"last_seen":"2026-06-29T00:00:00Z","intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}'
filled_post='{"network":"mainnet","status":"filled","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000,"last_seen":"2026-06-29T00:00:01Z","intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}'
preview_pending_post="${pending_post/\"network\":\"mainnet\"/\"network\":\"preview\"}"
preview_filled_post="${filled_post/\"network\":\"mainnet\"/\"network\":\"preview\"}"
good_summary="network=mainnet\npending_tx_id=$pending_tx_id\nspending_tx_id=$spending_tx_id\ncoordinator_fetches=2\npending_order_posts=2\nstream_source=local_sse\nstream_frames=2\npending_seen=true\nfilled_seen=true\ndecoded_intents=2\nminswap_v2_pending_tx_id=$minswap_v2_tx_id\nminswap_v2_pending_seen=true\nminswap_v2_decoded_intents=1\n"

write_posts_and_frames() {
  local pending="$1"
  local filled="$2"
  printf '%s\n%s\n' "$pending" "$filled" >"$out/pending-order-posts.jsonl"
  printf 'event: pending_order\ndata: %s\n\nevent: pending_order\ndata: %s\n\n' "$pending" "$filled" \
    >"$out/stream-frames.txt"
}

case "${FAKE_GRADLE_MODE:-good}" in
  bad_summary)
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "${good_summary/filled_seen=true/filled_seen=false}" \
      | sed 's/decoded_intents=2/decoded_intents=1/' >"$out/summary.properties"
    ;;
  missing_stream_source)
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" | sed '/^stream_source=/d' >"$out/summary.properties"
    ;;
  wrong_stream_source)
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "${good_summary/stream_source=local_sse/stream_source=synthetic_posts}" \
      >"$out/summary.properties"
    ;;
  bad_stream_frames_summary)
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "${good_summary/stream_frames=2/stream_frames=1}" >"$out/summary.properties"
    ;;
  bad_fetch_count)
    printf 'method\tpath\tstatus\tbody_bytes\tbody_sha256\nGET\t/v1/bodies/mainnet/tx/%s\t200\t%s\t%s\n' \
      "$pending_tx_id" "$pending_body_bytes" "$pending_body_sha" \
      >"$out/coordinator-fetches.tsv"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  mismatched_fetch_path)
    write_fetches "$pending_tx_id" "$other_tx_id"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  missing_body_file)
    rm -f "$out/bodies/mainnet/$spending_tx_id.cbor"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  zero_body_bytes)
    write_fetches "$pending_tx_id" "$spending_tx_id" "$pending_body_bytes" "0"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  missing_body_digest)
    printf 'method\tpath\tstatus\tbody_bytes\tbody_sha256\tfetched_at\nGET\t/v1/bodies/mainnet/tx/%s\t200\t%s\t%s\t%s\nGET\t/v1/bodies/mainnet/tx/%s\t200\t%s\t\t%s\n' \
      "$pending_tx_id" "$pending_body_bytes" "$pending_body_sha" "$pending_fetched_at" \
      "$spending_tx_id" "$spending_body_bytes" "$spending_fetched_at" \
      >"$out/coordinator-fetches.tsv"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  body_digest_mismatch)
    write_fetches "$pending_tx_id" "$spending_tx_id" "$pending_body_bytes" "$spending_body_bytes" "$pending_body_sha" "0000000000000000000000000000000000000000000000000000000000000000"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  spending_body_does_not_consume_pending_output)
    write_spending_body_consuming "$other_tx_id" 0 "$out/bodies/mainnet/$spending_tx_id.cbor"
    spending_body_bytes="$(body_bytes "$out/bodies/mainnet/$spending_tx_id.cbor")"
    spending_body_sha="$(sha256_file "$out/bodies/mainnet/$spending_tx_id.cbor")"
    write_fetches \
      "$pending_tx_id" "$spending_tx_id" \
      "$pending_body_bytes" "$spending_body_bytes" \
      "$pending_body_sha" "$spending_body_sha"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  missing_raw_object_key)
    printf '{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s"}\n{"network":"mainnet","tx_id":"%s"}\n' \
      "$pending_tx_id" "$pending_tx_id" "$spending_tx_id" \
      >"$out/tx-body-seen.jsonl"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  mismatched_raw_object_key)
    printf '{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s"}\n{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s"}\n' \
      "$pending_tx_id" "$pending_tx_id" "$spending_tx_id" "$other_tx_id" \
      >"$out/tx-body-seen.jsonl"
    write_fetches "$pending_tx_id" "$other_tx_id"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  tx_body_multi_network)
    printf '{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s","observed_at":"%s"}\n{"network":"preview","tx_id":"%s","raw_object_key":"raw/preview/tx/%s","observed_at":"%s"}\n' \
      "$pending_tx_id" "$pending_tx_id" "$pending_observed_at" \
      "$spending_tx_id" "$spending_tx_id" "$spending_observed_at" \
      >"$out/tx-body-seen.jsonl"
    printf 'method\tpath\tstatus\tbody_bytes\tbody_sha256\tfetched_at\nGET\t/v1/bodies/mainnet/tx/%s\t200\t%s\t%s\t%s\nGET\t/v1/bodies/preview/tx/%s\t200\t%s\t%s\t%s\n' \
      "$pending_tx_id" "$pending_body_bytes" "$pending_body_sha" "$pending_fetched_at" \
      "$spending_tx_id" "$spending_body_bytes" "$spending_body_sha" "$spending_fetched_at" \
      >"$out/coordinator-fetches.tsv"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  missing_observed_at)
    printf '{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s","observed_at":"%s"}\n{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s"}\n' \
      "$pending_tx_id" "$pending_tx_id" "$pending_observed_at" \
      "$spending_tx_id" "$spending_tx_id" \
      >"$out/tx-body-seen.jsonl"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  malformed_observed_at)
    printf '{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s","observed_at":"%s"}\n{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s","observed_at":"not-a-time"}\n' \
      "$pending_tx_id" "$pending_tx_id" "$pending_observed_at" \
      "$spending_tx_id" "$spending_tx_id" \
      >"$out/tx-body-seen.jsonl"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  missing_fetched_at)
    printf 'method\tpath\tstatus\tbody_bytes\tbody_sha256\nGET\t/v1/bodies/mainnet/tx/%s\t200\t%s\t%s\nGET\t/v1/bodies/mainnet/tx/%s\t200\t%s\t%s\n' \
      "$pending_tx_id" "$pending_body_bytes" "$pending_body_sha" \
      "$spending_tx_id" "$spending_body_bytes" "$spending_body_sha" \
      >"$out/coordinator-fetches.tsv"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  malformed_fetched_at)
    write_fetches \
      "$pending_tx_id" "$spending_tx_id" \
      "$pending_body_bytes" "$spending_body_bytes" \
      "$pending_body_sha" "$spending_body_sha" \
      "$pending_fetched_at" "not-a-time"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  fetched_before_observed_at)
    write_fetches \
      "$pending_tx_id" "$spending_tx_id" \
      "$pending_body_bytes" "$spending_body_bytes" \
      "$pending_body_sha" "$spending_body_sha" \
      "2026-06-28T23:59:59Z" "$spending_fetched_at"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  summary_network_drift)
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "${good_summary/network=mainnet/network=preview}" >"$out/summary.properties"
    ;;
  summary_pending_tx_drift)
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "${good_summary/pending_tx_id=$pending_tx_id/pending_tx_id=$other_tx_id}" >"$out/summary.properties"
    ;;
  missing_last_seen)
    write_posts_and_frames \
      '{"network":"mainnet","status":"pending","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000,"intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}' \
      "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  last_seen_observed_at_drift)
    write_posts_and_frames \
      '{"network":"mainnet","status":"pending","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000,"last_seen":"2026-06-29T00:00:09Z","intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}' \
      "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  filled_no_intent)
    write_posts_and_frames \
      "$pending_post" \
      '{"network":"mainnet","status":"filled","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000}'
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  minswap_v2_missing_intent)
    write_minswap_v2_evidence \
      '{"network":"mainnet","status":"pending","dex":"MINSWAP_V2","tx_id":"dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd","output_index":0,"coin":2700000,"last_seen":"2026-06-29T00:00:01Z"}'
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  malformed_tx_body_json)
    printf '{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s"}\n{"network":"mainnet","tx_id":"%s","raw_object_key":"raw/mainnet/tx/%s"\n' \
      "$pending_tx_id" "$pending_tx_id" "$spending_tx_id" "$spending_tx_id" \
      >"$out/tx-body-seen.jsonl"
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  malformed_pending_post_json)
    printf '%s\n%s\n' \
      "$pending_post" \
      '{"network":"mainnet","status":"filled","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000,"intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}' \
      >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: %s\n\nevent: pending_order\ndata: %s\n\n' "$pending_post" "$filled_post" \
      >"$out/stream-frames.txt"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  malformed_frame_json)
    printf '%s\n%s\n' "$pending_post" "$filled_post" >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: %s\n\nevent: pending_order\ndata: %s\n\n' \
      "$pending_post" \
      '{"network":"mainnet","status":"filled","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000,"intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}' \
      >"$out/stream-frames.txt"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  short_tx_id)
    write_posts_and_frames \
      '{"network":"mainnet","status":"pending","dex":"MINSWAP_V1","tx_id":"aa","output_index":0,"coin":9000000,"intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}' \
      '{"network":"mainnet","status":"filled","dex":"MINSWAP_V1","tx_id":"aa","output_index":0,"coin":9000000,"intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}'
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  unknown_dex)
    write_posts_and_frames \
      '{"network":"mainnet","status":"pending","dex":"NOT_A_DEX","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000,"last_seen":"2026-06-29T00:00:00Z","intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}' \
      '{"network":"mainnet","status":"filled","dex":"NOT_A_DEX","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000,"last_seen":"2026-06-29T00:00:01Z","intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}'
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  missing_coin)
    write_posts_and_frames \
      "$pending_post" \
      '{"network":"mainnet","status":"filled","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}'
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  zero_coin)
    write_posts_and_frames \
      '{"network":"mainnet","status":"pending","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":"0","last_seen":"2026-06-29T00:00:00Z","intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}' \
      "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  negative_output_index)
    write_posts_and_frames \
      '{"network":"mainnet","status":"pending","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":-1,"coin":9000000,"intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}' \
      '{"network":"mainnet","status":"filled","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":-1,"coin":9000000,"intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}'
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  bad_intent_shape)
    write_posts_and_frames \
      "$pending_post" \
      '{"network":"mainnet","status":"filled","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000,"intent":{}}'
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  zero_intent_amount)
    write_posts_and_frames \
      '{"network":"mainnet","status":"pending","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000,"last_seen":"2026-06-29T00:00:00Z","intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"0"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}' \
      "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  zero_minimum_receive_amount)
    write_posts_and_frames \
      '{"network":"mainnet","status":"pending","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000,"last_seen":"2026-06-29T00:00:00Z","intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"0"}}}' \
      "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  reordered_fields_still_passes)
    write_posts_and_frames \
      '{"intent":{"minimum_receive":{"amount":"1234","asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e"},"offer":{"amount":"5000000","asset":"lovelace"},"kind":"swap_exact_in"},"last_seen":"2026-06-29T00:00:00Z","coin":"9000000","output_index":0,"tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","dex":"MINSWAP_V1","status":"pending","network":"mainnet"}' \
      '{"intent":{"minimum_receive":{"amount":"1234","asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e"},"offer":{"amount":"5000000","asset":"lovelace"},"kind":"swap_exact_in"},"last_seen":"2026-06-29T00:00:01Z","coin":"9000000","output_index":0,"tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","dex":"MINSWAP_V1","status":"filled","network":"mainnet"}'
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  frame_pending_payload_drift)
    printf '%s\n%s\n' "$pending_post" "$filled_post" >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: %s\n\nevent: pending_order\ndata: %s\n\n' \
      '{"network":"mainnet","status":"pending","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000001,"intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}' \
      "$filled_post" \
      >"$out/stream-frames.txt"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  frame_filled_intent_drift)
    printf '%s\n%s\n' "$pending_post" "$filled_post" >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: %s\n\nevent: pending_order\ndata: %s\n\n' \
      "$pending_post" \
      '{"network":"mainnet","status":"filled","dex":"MINSWAP_V1","tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","output_index":0,"coin":9000000,"intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1235"}}}' \
      >"$out/stream-frames.txt"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  missing_filled_frame)
    printf '%s\n%s\n' "$pending_post" "$filled_post" >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: %s\n\n' "$pending_post" \
      >"$out/stream-frames.txt"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  extra_post)
    printf '%s\n%s\n%s\n' "$pending_post" "$filled_post" "$pending_post" \
      >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: %s\n\nevent: pending_order\ndata: %s\n\n' "$pending_post" "$filled_post" \
      >"$out/stream-frames.txt"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  extra_frame)
    printf '%s\n%s\n' "$pending_post" "$filled_post" >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: %s\n\nevent: pending_order\ndata: %s\n\nevent: pending_order\ndata: %s\n\n' \
      "$pending_post" "$filled_post" "$filled_post" \
      >"$out/stream-frames.txt"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  mismatched_post_order)
    write_posts_and_frames \
      "$pending_post" \
      '{"network":"mainnet","status":"filled","dex":"MINSWAP_V1","tx_id":"cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc","output_index":0,"coin":9000000,"intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}'
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  mismatched_post_network)
    write_posts_and_frames "$pending_post" "$preview_filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  post_network_not_in_tx_bodies)
    write_posts_and_frames "$preview_pending_post" "$preview_filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  mismatched_frame_order)
    printf '%s\n%s\n' "$pending_post" "$filled_post" >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: %s\n\nevent: pending_order\ndata: %s\n\n' \
      "$pending_post" '{"network":"mainnet","status":"filled","dex":"MINSWAP_V1","tx_id":"cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc","output_index":0,"coin":9000000,"intent":{"kind":"swap_exact_in","offer":{"asset":"lovelace","amount":"5000000"},"minimum_receive":{"asset":"25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2.544f4b454e","amount":"1234"}}}' \
      >"$out/stream-frames.txt"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  mismatched_frame_network)
    printf '%s\n%s\n' "$pending_post" "$filled_post" >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: %s\n\nevent: pending_order\ndata: %s\n\n' \
      "$pending_post" "$preview_filled_post" \
      >"$out/stream-frames.txt"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
  *)
    write_posts_and_frames "$pending_post" "$filled_post"
    printf '%b' "$good_summary" >"$out/summary.properties"
    ;;
esac
EOF
chmod +x "$fake_gradle"

GRADLE_BIN="$fake_gradle" "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=test_run \
  --out-dir="$TMP/evidence" >"$TMP/good.out"

grep -F '✓ pending-order local evidence:' "$TMP/good.out" >/dev/null
grep -F 'pending_seen=true' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'filled_seen=true' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'decoded_intents=2' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'minswap_v2_pending_seen=true' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'minswap_v2_decoded_intents=1' "$TMP/evidence/summary.properties" >/dev/null
grep -F '"dex":"MINSWAP_V2"' "$TMP/evidence/minswap-v2-pending-order-post.jsonl" >/dev/null
grep -F '"pool_id":"544188bb0cef476d81426abade5275c24d93e2a6fc33903617edc571baf9bd1a"' \
  "$TMP/evidence/minswap-v2-pending-order-post.jsonl" >/dev/null
grep -F '"minimum_receive":{"asset":"lovelace","amount":"94852714"}' \
  "$TMP/evidence/minswap-v2-pending-order-post.jsonl" >/dev/null
grep -F 'coordinator_fetches=2' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'pending_order_posts=2' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'stream_source=local_sse' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'stream_frames=2' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'network=mainnet' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'pending_tx_id=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' \
  "$TMP/evidence/summary.properties" >/dev/null
grep -F 'spending_tx_id=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb' \
  "$TMP/evidence/summary.properties" >/dev/null
grep -F '"observed_at":"2026-06-29T00:00:00Z"' "$TMP/evidence/tx-body-seen.jsonl" >/dev/null
grep -F '"last_seen":"2026-06-29T00:00:00Z"' "$TMP/evidence/pending-order-posts.jsonl" >/dev/null
grep -F '"last_seen":"2026-06-29T00:00:01Z"' "$TMP/evidence/pending-order-posts.jsonl" >/dev/null
grep -F $'body_sha256\tfetched_at' "$TMP/evidence/coordinator-fetches.tsv" >/dev/null
grep -F '2026-06-29T00:00:03Z' "$TMP/evidence/coordinator-fetches.tsv" >/dev/null
grep -F 'evidence_captured_at=2026-06-29T00:00:03Z' \
  "$TMP/evidence/timestamp-age.properties" >/dev/null
grep -F 'pending_last_seen_age_ms=3000' "$TMP/evidence/timestamp-age.properties" >/dev/null
grep -F 'filled_last_seen_age_ms=2000' "$TMP/evidence/timestamp-age.properties" >/dev/null
grep -F 'stream_pending_last_seen_age_ms=3000' "$TMP/evidence/timestamp-age.properties" >/dev/null
grep -F 'stream_filled_last_seen_age_ms=2000' "$TMP/evidence/timestamp-age.properties" >/dev/null
grep -F 'pending_body_fetch_age_ms=2000' "$TMP/evidence/timestamp-age.properties" >/dev/null
grep -F 'spending_body_fetch_age_ms=2000' "$TMP/evidence/timestamp-age.properties" >/dev/null
grep -F 'replays generated pending-order local evidence bundle' \
  "$TMP/evidence/browser-ui-replay.log" >/dev/null
grep -F -- '- [x] Captured body bytes, SHA-256 digests, and UTC timestamps validated against body artifacts and coordinator fetches.' \
  "$TMP/evidence/production-evidence-checklist.md" >/dev/null
grep -F -- '- [x] Minswap V2 cached pool-pair resolver path validated with a decoded local pending intent.' \
  "$TMP/evidence/production-evidence-checklist.md" >/dev/null
grep -F -- '- [x] Consumed-output filled reconciliation validated: spending tx consumes the pending order output.' \
  "$TMP/evidence/production-evidence-checklist.md" >/dev/null
grep -F -- '- [x] Browser/UI replay validated through cloud/sentry-api-cf/test/pending-order-evidence-replay.test.ts; see browser-ui-replay.log.' \
  "$TMP/evidence/production-evidence-checklist.md" >/dev/null
grep -F -- '- [ ] Deterministic mainnet body-capture proof from the distributed sentry fleet plus Cloudflare collector/R2 artifacts, or from a controlled mainnet cardano-node peered to the sentry inbound port as a fallback harness.' \
  "$TMP/evidence/production-evidence-checklist.md" >/dev/null
grep -F -- '- [ ] Live pending/filled proof for a real mainnet DEX order captured end-to-end.' \
  "$TMP/evidence/production-evidence-checklist.md" >/dev/null

GRADLE_BIN="$fake_gradle" "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=dry_run \
  --out-dir="$TMP/dry" \
  --dry-run >"$TMP/dry.out"
grep -F 'task=:sentry-ingest:pendingOrderEvidence' "$TMP/dry.out" >/dev/null
[ ! -e "$TMP/dry/summary.properties" ]

FAKE_GRADLE_MODE=reordered_fields_still_passes GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=reordered_fields_still_passes \
  --out-dir="$TMP/reordered-fields" >"$TMP/reordered-fields.out"
grep -F '✓ pending-order local evidence:' "$TMP/reordered-fields.out" >/dev/null

if GRADLE_BIN="$fake_gradle" "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id='bad/run' \
  --out-dir="$TMP/bad-run" >/dev/null 2>&1; then
  echo "expected invalid run id to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=bad_summary GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=bad_summary \
  --out-dir="$TMP/bad-summary" >/dev/null 2>&1; then
  echo "expected missing filled proof to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=missing_stream_source GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=missing_stream_source \
  --out-dir="$TMP/missing-stream-source" >/dev/null 2>"$TMP/missing-stream-source.err"; then
  echo "expected missing stream source to fail" >&2
  exit 1
fi
grep -F 'summary.properties does not record stream_source=local_sse' \
  "$TMP/missing-stream-source.err" >/dev/null

if FAKE_GRADLE_MODE=minswap_v2_missing_intent GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=minswap_v2_missing_intent \
  --out-dir="$TMP/minswap-v2-missing-intent" >/dev/null 2>"$TMP/minswap-v2-missing-intent.err"; then
  echo "expected missing Minswap V2 intent to fail" >&2
  exit 1
fi
grep -F 'Minswap V2 pending-order post lacks decoded intent' \
  "$TMP/minswap-v2-missing-intent.err" >/dev/null

if FAKE_GRADLE_MODE=wrong_stream_source GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=wrong_stream_source \
  --out-dir="$TMP/wrong-stream-source" >/dev/null 2>"$TMP/wrong-stream-source.err"; then
  echo "expected wrong stream source to fail" >&2
  exit 1
fi
grep -F 'summary.properties does not record stream_source=local_sse' \
  "$TMP/wrong-stream-source.err" >/dev/null

if FAKE_GRADLE_MODE=bad_stream_frames_summary GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=bad_stream_frames_summary \
  --out-dir="$TMP/bad-stream-frames-summary" >/dev/null 2>"$TMP/bad-stream-frames-summary.err"; then
  echo "expected bad stream frame summary to fail" >&2
  exit 1
fi
grep -F 'summary.properties does not record stream_frames=2' \
  "$TMP/bad-stream-frames-summary.err" >/dev/null

if FAKE_GRADLE_MODE=filled_no_intent GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=filled_no_intent \
  --out-dir="$TMP/filled-no-intent" >/dev/null 2>&1; then
  echo "expected filled post without intent to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=bad_fetch_count GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=bad_fetch_count \
  --out-dir="$TMP/bad-fetch-count" >/dev/null 2>&1; then
  echo "expected bad successful fetch count to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=mismatched_fetch_path GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=mismatched_fetch_path \
  --out-dir="$TMP/mismatched-fetch-path" >/dev/null 2>"$TMP/mismatched-fetch-path.err"; then
  echo "expected mismatched body fetch path to fail" >&2
  exit 1
fi
grep -F 'lacks successful fetch for announced tx body: /v1/bodies/mainnet/tx/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb' \
  "$TMP/mismatched-fetch-path.err" >/dev/null

if FAKE_GRADLE_MODE=missing_body_file GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=missing_body_file \
  --out-dir="$TMP/missing-body-file" >/dev/null 2>"$TMP/missing-body-file.err"; then
  echo "expected missing body artifact to fail" >&2
  exit 1
fi
grep -F 'missing body artifact:' "$TMP/missing-body-file.err" >/dev/null

if FAKE_GRADLE_MODE=zero_body_bytes GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=zero_body_bytes \
  --out-dir="$TMP/zero-body-bytes" >/dev/null 2>"$TMP/zero-body-bytes.err"; then
  echo "expected zero body byte count to fail" >&2
  exit 1
fi
grep -F 'has non-positive body_bytes for /v1/bodies/mainnet/tx/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb' \
  "$TMP/zero-body-bytes.err" >/dev/null

if FAKE_GRADLE_MODE=missing_body_digest GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=missing_body_digest \
  --out-dir="$TMP/missing-body-digest" >/dev/null 2>"$TMP/missing-body-digest.err"; then
  echo "expected missing body digest to fail" >&2
  exit 1
fi
grep -F 'has invalid body_sha256 for /v1/bodies/mainnet/tx/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb' \
  "$TMP/missing-body-digest.err" >/dev/null

if FAKE_GRADLE_MODE=body_digest_mismatch GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=body_digest_mismatch \
  --out-dir="$TMP/body-digest-mismatch" >/dev/null 2>"$TMP/body-digest-mismatch.err"; then
  echo "expected body digest mismatch to fail" >&2
  exit 1
fi
grep -F 'does not match coordinator fetch 0000000000000000000000000000000000000000000000000000000000000000' \
  "$TMP/body-digest-mismatch.err" >/dev/null

if FAKE_GRADLE_MODE=spending_body_does_not_consume_pending_output GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=spending_body_does_not_consume_pending_output \
  --out-dir="$TMP/spending-body-does-not-consume-pending-output" >/dev/null 2>"$TMP/spending-body-does-not-consume-pending-output.err"; then
  echo "expected missing consumed-output proof to fail" >&2
  exit 1
fi
grep -F 'does not consume pending order output aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa#0' \
  "$TMP/spending-body-does-not-consume-pending-output.err" >/dev/null

if FAKE_GRADLE_MODE=missing_raw_object_key GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=missing_raw_object_key \
  --out-dir="$TMP/missing-raw-object-key" >/dev/null 2>"$TMP/missing-raw-object-key.err"; then
  echo "expected missing raw object key to fail" >&2
  exit 1
fi
grep -F 'raw_object_key fields do not match network/tx_id' \
  "$TMP/missing-raw-object-key.err" >/dev/null

if FAKE_GRADLE_MODE=mismatched_raw_object_key GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=mismatched_raw_object_key \
  --out-dir="$TMP/mismatched-raw-object-key" >/dev/null 2>"$TMP/mismatched-raw-object-key.err"; then
  echo "expected mismatched raw object key to fail" >&2
  exit 1
fi
grep -F 'raw_object_key fields do not match network/tx_id' \
  "$TMP/mismatched-raw-object-key.err" >/dev/null

if FAKE_GRADLE_MODE=tx_body_multi_network GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=tx_body_multi_network \
  --out-dir="$TMP/tx-body-multi-network" >/dev/null 2>"$TMP/tx-body-multi-network.err"; then
  echo "expected mixed tx-body networks to fail" >&2
  exit 1
fi
grep -F 'tx-body-seen.jsonl must contain exactly one network' \
  "$TMP/tx-body-multi-network.err" >/dev/null

if FAKE_GRADLE_MODE=missing_observed_at GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=missing_observed_at \
  --out-dir="$TMP/missing-observed-at" >/dev/null 2>"$TMP/missing-observed-at.err"; then
  echo "expected missing observed_at to fail" >&2
  exit 1
fi
grep -F 'tx-body-seen.jsonl row 2 observed_at has invalid UTC timestamp' \
  "$TMP/missing-observed-at.err" >/dev/null

if FAKE_GRADLE_MODE=malformed_observed_at GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=malformed_observed_at \
  --out-dir="$TMP/malformed-observed-at" >/dev/null 2>"$TMP/malformed-observed-at.err"; then
  echo "expected malformed observed_at to fail" >&2
  exit 1
fi
grep -F 'tx-body-seen.jsonl row 2 observed_at has invalid UTC timestamp' \
  "$TMP/malformed-observed-at.err" >/dev/null

if FAKE_GRADLE_MODE=missing_fetched_at GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=missing_fetched_at \
  --out-dir="$TMP/missing-fetched-at" >/dev/null 2>"$TMP/missing-fetched-at.err"; then
  echo "expected missing fetched_at to fail" >&2
  exit 1
fi
grep -F 'coordinator-fetches.tsv missing fetched_at column' \
  "$TMP/missing-fetched-at.err" >/dev/null

if FAKE_GRADLE_MODE=malformed_fetched_at GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=malformed_fetched_at \
  --out-dir="$TMP/malformed-fetched-at" >/dev/null 2>"$TMP/malformed-fetched-at.err"; then
  echo "expected malformed fetched_at to fail" >&2
  exit 1
fi
grep -F 'coordinator-fetches.tsv row 3 fetched_at has invalid UTC timestamp' \
  "$TMP/malformed-fetched-at.err" >/dev/null

if FAKE_GRADLE_MODE=fetched_before_observed_at GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=fetched_before_observed_at \
  --out-dir="$TMP/fetched-before-observed-at" >/dev/null 2>"$TMP/fetched-before-observed-at.err"; then
  echo "expected body route fetched_at before observed_at to fail" >&2
  exit 1
fi
grep -F 'coordinator-fetches.tsv /v1/bodies/mainnet/tx/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa fetched_at "2026-06-28T23:59:59Z" is before tx-body-seen observed_at "2026-06-29T00:00:00Z"' \
  "$TMP/fetched-before-observed-at.err" >/dev/null

if FAKE_GRADLE_MODE=summary_network_drift GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=summary_network_drift \
  --out-dir="$TMP/summary-network-drift" >/dev/null 2>"$TMP/summary-network-drift.err"; then
  echo "expected summary network drift to fail" >&2
  exit 1
fi
grep -F 'tx-body-seen.jsonl row 1 network "mainnet" does not match summary network "preview"' \
  "$TMP/summary-network-drift.err" >/dev/null \
  || grep -F 'Minswap V2 tx-body network does not match summary network' \
    "$TMP/summary-network-drift.err" >/dev/null

if FAKE_GRADLE_MODE=summary_pending_tx_drift GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=summary_pending_tx_drift \
  --out-dir="$TMP/summary-pending-tx-drift" >/dev/null 2>"$TMP/summary-pending-tx-drift.err"; then
  echo "expected summary pending tx drift to fail" >&2
  exit 1
fi
grep -F 'summary.properties pending/spending tx ids do not match tx-body-seen.jsonl' \
  "$TMP/summary-pending-tx-drift.err" >/dev/null

if FAKE_GRADLE_MODE=missing_last_seen GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=missing_last_seen \
  --out-dir="$TMP/missing-last-seen" >/dev/null 2>"$TMP/missing-last-seen.err"; then
  echo "expected missing pending-order last_seen to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl row 1 last_seen undefined does not match pending tx-body observed_at "2026-06-29T00:00:00Z"' \
  "$TMP/missing-last-seen.err" >/dev/null

if FAKE_GRADLE_MODE=last_seen_observed_at_drift GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=last_seen_observed_at_drift \
  --out-dir="$TMP/last-seen-observed-at-drift" >/dev/null 2>"$TMP/last-seen-observed-at-drift.err"; then
  echo "expected pending-order last_seen drift to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl row 1 last_seen "2026-06-29T00:00:09Z" does not match pending tx-body observed_at "2026-06-29T00:00:00Z"' \
  "$TMP/last-seen-observed-at-drift.err" >/dev/null

if FAKE_GRADLE_MODE=malformed_tx_body_json GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=malformed_tx_body_json \
  --out-dir="$TMP/malformed-tx-body-json" >/dev/null 2>"$TMP/malformed-tx-body-json.err"; then
  echo "expected malformed tx-body JSON to fail" >&2
  exit 1
fi
grep -F 'tx-body-seen.jsonl line 2 is not valid JSON' \
  "$TMP/malformed-tx-body-json.err" >/dev/null

if FAKE_GRADLE_MODE=malformed_pending_post_json GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=malformed_pending_post_json \
  --out-dir="$TMP/malformed-pending-post-json" >/dev/null 2>"$TMP/malformed-pending-post-json.err"; then
  echo "expected malformed pending-order post JSON to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl line 2 is not valid JSON' \
  "$TMP/malformed-pending-post-json.err" >/dev/null

if FAKE_GRADLE_MODE=malformed_frame_json GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=malformed_frame_json \
  --out-dir="$TMP/malformed-frame-json" >/dev/null 2>"$TMP/malformed-frame-json.err"; then
  echo "expected malformed stream frame JSON to fail" >&2
  exit 1
fi
grep -F 'stream-frames.txt pending_order frame 2 data is not valid JSON' \
  "$TMP/malformed-frame-json.err" >/dev/null

if FAKE_GRADLE_MODE=short_tx_id GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=short_tx_id \
  --out-dir="$TMP/short-tx-id" >/dev/null 2>"$TMP/short-tx-id.err"; then
  echo "expected short tx_id to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl row 1 has invalid tx_id' \
  "$TMP/short-tx-id.err" >/dev/null

if FAKE_GRADLE_MODE=unknown_dex GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=unknown_dex \
  --out-dir="$TMP/unknown-dex" >/dev/null 2>"$TMP/unknown-dex.err"; then
  echo "expected unknown DEX label to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl row 1 has invalid dex' \
  "$TMP/unknown-dex.err" >/dev/null

if FAKE_GRADLE_MODE=missing_coin GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=missing_coin \
  --out-dir="$TMP/missing-coin" >/dev/null 2>"$TMP/missing-coin.err"; then
  echo "expected missing coin to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl row 2 has invalid coin' \
  "$TMP/missing-coin.err" >/dev/null

if FAKE_GRADLE_MODE=zero_coin GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=zero_coin \
  --out-dir="$TMP/zero-coin" >/dev/null 2>"$TMP/zero-coin.err"; then
  echo "expected zero coin to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl row 1 has invalid coin' \
  "$TMP/zero-coin.err" >/dev/null

if FAKE_GRADLE_MODE=negative_output_index GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=negative_output_index \
  --out-dir="$TMP/negative-output-index" >/dev/null 2>"$TMP/negative-output-index.err"; then
  echo "expected negative output_index to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl row 1 has invalid output_index' \
  "$TMP/negative-output-index.err" >/dev/null

if FAKE_GRADLE_MODE=bad_intent_shape GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=bad_intent_shape \
  --out-dir="$TMP/bad-intent-shape" >/dev/null 2>"$TMP/bad-intent-shape.err"; then
  echo "expected bad decoded intent shape to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl row 2 has invalid intent kind' \
  "$TMP/bad-intent-shape.err" >/dev/null

if FAKE_GRADLE_MODE=zero_intent_amount GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=zero_intent_amount \
  --out-dir="$TMP/zero-intent-amount" >/dev/null 2>"$TMP/zero-intent-amount.err"; then
  echo "expected zero decoded intent amount to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl row 1 offer has invalid amount' \
  "$TMP/zero-intent-amount.err" >/dev/null

if FAKE_GRADLE_MODE=zero_minimum_receive_amount GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=zero_minimum_receive_amount \
  --out-dir="$TMP/zero-minimum-receive-amount" >/dev/null 2>"$TMP/zero-minimum-receive-amount.err"; then
  echo "expected zero decoded minimum receive amount to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl row 1 minimum_receive has invalid amount' \
  "$TMP/zero-minimum-receive-amount.err" >/dev/null

if FAKE_GRADLE_MODE=frame_pending_payload_drift GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=frame_pending_payload_drift \
  --out-dir="$TMP/frame-pending-payload-drift" >/dev/null 2>"$TMP/frame-pending-payload-drift.err"; then
  echo "expected pending stream-frame payload drift to fail" >&2
  exit 1
fi
grep -F 'stream-frames.txt pending payload does not match pending-order-posts.jsonl' \
  "$TMP/frame-pending-payload-drift.err" >/dev/null

if FAKE_GRADLE_MODE=frame_filled_intent_drift GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=frame_filled_intent_drift \
  --out-dir="$TMP/frame-filled-intent-drift" >/dev/null 2>"$TMP/frame-filled-intent-drift.err"; then
  echo "expected filled stream-frame intent drift to fail" >&2
  exit 1
fi
grep -F 'stream-frames.txt filled payload does not match pending-order-posts.jsonl' \
  "$TMP/frame-filled-intent-drift.err" >/dev/null

if FAKE_GRADLE_MODE=missing_filled_frame GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=missing_filled_frame \
  --out-dir="$TMP/missing-filled-frame" >/dev/null 2>&1; then
  echo "expected missing filled stream frame to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=extra_post GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=extra_post \
  --out-dir="$TMP/extra-post" >/dev/null 2>&1; then
  echo "expected extra pending-order post to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=extra_frame GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=extra_frame \
  --out-dir="$TMP/extra-frame" >/dev/null 2>&1; then
  echo "expected extra stream frame to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=mismatched_post_order GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=mismatched_post_order \
  --out-dir="$TMP/mismatched-post-order" >/dev/null 2>"$TMP/mismatched-post-order.err"; then
  echo "expected mismatched post order to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl pending and filled events do not reference the same order' \
  "$TMP/mismatched-post-order.err" >/dev/null

if FAKE_GRADLE_MODE=mismatched_post_network GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=mismatched_post_network \
  --out-dir="$TMP/mismatched-post-network" >/dev/null 2>"$TMP/mismatched-post-network.err"; then
  echo "expected mismatched post network to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl pending and filled events do not reference the same order' \
  "$TMP/mismatched-post-network.err" >/dev/null

if FAKE_GRADLE_MODE=post_network_not_in_tx_bodies GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=post_network_not_in_tx_bodies \
  --out-dir="$TMP/post-network-not-in-tx-bodies" >/dev/null 2>"$TMP/post-network-not-in-tx-bodies.err"; then
  echo "expected post network outside tx-body evidence to fail" >&2
  exit 1
fi
grep -F 'pending-order-posts.jsonl row 1 network "preview" does not match tx-body network "mainnet"' \
  "$TMP/post-network-not-in-tx-bodies.err" >/dev/null

if FAKE_GRADLE_MODE=mismatched_frame_order GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=mismatched_frame_order \
  --out-dir="$TMP/mismatched-frame-order" >/dev/null 2>"$TMP/mismatched-frame-order.err"; then
  echo "expected mismatched stream frame order to fail" >&2
  exit 1
fi
grep -F 'stream-frames.txt pending and filled frames do not reference the same order' \
  "$TMP/mismatched-frame-order.err" >/dev/null

if FAKE_GRADLE_MODE=mismatched_frame_network GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=mismatched_frame_network \
  --out-dir="$TMP/mismatched-frame-network" >/dev/null 2>"$TMP/mismatched-frame-network.err"; then
  echo "expected mismatched frame network to fail" >&2
  exit 1
fi
grep -F 'stream-frames.txt pending and filled frames do not reference the same order' \
  "$TMP/mismatched-frame-network.err" >/dev/null

echo "✓ pending-order-local-evidence wrapper tests passed"
