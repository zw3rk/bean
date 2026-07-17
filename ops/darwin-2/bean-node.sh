#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# bean-node.sh <preview|preprod|leios> — UNIFORM launcher for the darwin-2 producers.
# Replaces the ~40 ad-hoc restart-*.sh. EXECs the JVM in the FOREGROUND; the crash
# supervisor (bean-supervise.sh via launchd) owns the process lifecycle.
#
# UNIFORM across all nets: -Xmx5g + G1 free-ratio/periodic tuning + forge-decision log
#   (this is what gives PREVIEW its missing -Xmx — the memory-freeze fix).
# LEGITIMATELY per-net (kept in the case below): bundle (leios needs leios-m8), keys dir,
#   snapshot/target, cwd/db, ports, relay, devnet protocol-major, the hidden env vars, and
#   leios's --leios-wire/--db-dir/--socket. It RESUMES from the existing db (never clears —
#   that Hazard-1 cold-refold is a MANUAL-restart-only choice, wrong for crash-restarts).
# ─────────────────────────────────────────────────────────────────────────────
set -u
NET="${1:?usage: bean-node.sh <preview|preprod|leios>}"
BASE="${BEAN_DARWIN_BASE:-/Users/angerman/bean}"
PREPROD_CWD="${BEAN_PREPROD_CWD:-/Users/angerman}"

# Uniform JVM flags for every net (array, so no word-split surprises).
# -Xmx3g (not 5g): old-gen live is ~700MB/JVM; 3g is ~4.3× live (no GC thrash) and hard-caps the
# 3-JVM aggregate at 9g on the 16g box (5g×3=15g could swap-storm on a simultaneous spike) — #112.
# G1 free-ratio + periodic GC return idle heap. MaxMetaspaceSize + ExitOnOutOfMemoryError = runaway
# insurance (a heap OOM becomes a clean supervised restart, not a GC death-spiral). NOT the sentry's
# jemalloc/SerialGC/-Xss (Linux/cgroup-specific — would regress this macOS/G1 box).
UNIFORM_JVM=(-Xmx3g -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=25
  -XX:G1PeriodicGCInterval=60000 -XX:+G1PeriodicGCInvokesConcurrent
  -XX:MaxMetaspaceSize=256m -XX:+ExitOnOutOfMemoryError
  -Dbean.forge.log.decisions=true
  -Dbean.relay.blockPush=true
  --enable-native-access=ALL-UNNAMED --add-exports=java.base/sun.net.dns=ALL-UNNAMED)

# Build the 20-pool key list (BEAN1-10 + JAVA0-9) under a keys dir.
poolkeys() { local d=$1 n; local out=""
  for n in BEAN1 BEAN2 BEAN3 BEAN4 BEAN5 BEAN6 BEAN7 BEAN8 BEAN9 BEAN10 \
           JAVA0 JAVA1 JAVA2 JAVA3 JAVA4 JAVA5 JAVA6 JAVA7 JAVA8 JAVA9; do
    out="${out:+$out,}$d/$n"; done; printf '%s' "$out"; }

# Per-net extra JVM -D flags (empty for preview/preprod; leios adds Gate-B enforce below).
NET_JVM=()

case "$NET" in
  preview)
    BUNDLE=$BASE/cardano-bean-0343bb7e2-darwin-arm64        # lockstep (master+handshake-arity5): 7dd711669 + N2N versionData arity-5 tolerance — modern/leios-era peers can connect and fetch again
    export JAVA_TOOL_OPTIONS="-Dcardano.bean.peer.leadership.off=true"  # #158 σ-undercount mitigation (hidden from ps)
    PEER_RANK="${BEAN_PREVIEW_PEER_RANK:-adoption}"                     # A5 #153: tip-delivery regressed preview to 41% (vs preprod adoption 67%); rolled back to adoption (uniform w/ preprod)
    FORGE_VETO="${BEAN_PREVIEW_FORGE_VETO:-monitor}"                    # FAD-08: owner-gated enforce flip; default monitor
    FORGE_MAX_SLOTS_BEHIND="${BEAN_PREVIEW_FORGE_MAX_SLOTS_BEHIND:-45}"
    FORGE_LATE_SPIN_MS="${BEAN_PREVIEW_FORGE_LATE_SPIN_MS:-2000}"
    cd "$BASE" || exit 1                                                # db → ~/bean/db/preview
    KEYS=$BASE/keys; NODELOG=$BASE/node.log
    ARGS=(--network preview --snapshot "$BASE/preview-reseed-20260715/db/ledger/117430129"
      --producer --peers preview-node.play.dev.cardano.org:3001
      --ledger-peers 20 --follow-pipeline-depth 16 --peer-rank "$PEER_RANK" --listen 3001
      --relay 149.248.207.219:4001
      --relay-auth-skey "$BASE/relay-creds/preview/relay-auth.skey"
      --relay-auth-cert "$BASE/relay-creds/preview/relay-auth.cert"
      --forge-spin-to-boundary --forge-spin-pre-boundary-ms 25
      --forge-veto "$FORGE_VETO"
      --forge-max-slots-behind "$FORGE_MAX_SLOTS_BEHIND"
      --forge-late-spin-ms "$FORGE_LATE_SPIN_MS"
      --leadership-ical "$BASE/leadership-next.ics") ;;
  preprod)
    BUNDLE=$BASE/cardano-bean-0343bb7e2-darwin-arm64        # lockstep (master+handshake-arity5): 7dd711669 + N2N versionData arity-5 tolerance — modern/leios-era peers can connect and fetch again
    cd "$PREPROD_CWD" || exit 1                                         # db → /Users/angerman/db/preprod
    ulimit -n 8192 2>/dev/null || true
    PEER_RANK="${BEAN_PREPROD_PEER_RANK:-adoption}"                     # proven; preview now uniform on adoption (A5 #153 rolled back tip-delivery)
    FORGE_VETO="${BEAN_PREPROD_FORGE_VETO:-monitor}"                    # FAD-08: owner-gated enforce flip; default monitor
    FORGE_MAX_SLOTS_BEHIND="${BEAN_PREPROD_FORGE_MAX_SLOTS_BEHIND:-45}"
    FORGE_LATE_SPIN_MS="${BEAN_PREPROD_FORGE_LATE_SPIN_MS:-2000}"
    KEYS=$BASE/keys-preprod; NODELOG=$BASE/preprod/node.log
    ARGS=(--network preprod --snapshot "$BASE/preprod-reseed-20260715/db/ledger/128368853"
      --producer --relay 149.248.207.219:4002
      --relay-auth-skey "$BASE/relay-creds/preprod/relay-auth.skey"
      --relay-auth-cert "$BASE/relay-creds/preprod/relay-auth.cert"
      --peers preprod-node.play.dev.cardano.org:3001
      --ledger-peers 20 --follow-pipeline-depth 16 --peer-rank "$PEER_RANK" --listen 3002
      --forge-spin-to-boundary --forge-spin-pre-boundary-ms 25
      --forge-veto "$FORGE_VETO"
      --forge-max-slots-behind "$FORGE_MAX_SLOTS_BEHIND"
      --forge-late-spin-ms "$FORGE_LATE_SPIN_MS"
      --leadership-ical "$BASE/preprod/leadership-next.ics") ;;
  leios)
    # leios-supervisor.sh is the LIVE launcher (it owns the Musashi genesis-refresh); keep this case in
    # SYNC with it (bundle + --protocol-major) so a bean-node.sh-launched leios never reverts the config.
    BUNDLE=$BASE/cardano-bean-0343bb7e2-darwin-arm64                    # lockstep (master+handshake-arity5): 7dd711669 + arity-5 tolerance (was 0f407fc5d): all LF-1..9 + σ-4 EbTxStore + EB-aware boot re-fold + Dijkstra codecs (0f407fc5d ⊆ this) PLUS the 2026-07-13 deep-review RV0 (FORGE-2/7/10, DIFF-2, RELAY-9) + RV1 (FOLLOW-1..5, DIFF-1, RELAY-1..4). All 3 producers now lockstep on ONE bundle.
    cd "$BASE/leios" || exit 1                                          # db → ~/bean/leios/db/leios
    NET_JVM=(-Dcardano.bean.leios.eb.enforce=true)                      # M9.2 Gate-B enforce (leios only; park→monitor fallback guards the wedge) — SYNC w/ leios-supervisor.sh
    rm -f "$BASE/leios/db/leios/node.socket" 2>/dev/null || true
    # SINGLE-WRITER GUARD (multi-writer db corruption RCA a09faa6f): reap any orphaned leios JVM
    # still holding db/leios before we exec, so two writers never race to wipe each other's LSM
    # run-* files. The :164 --target is UNIQUE to leios (preview/preprod have none) → never hits them.
    pkill -f 'leios-node.play.dev.cardano.org:3001:164' 2>/dev/null || true
    sleep 3
    KEYS=$BASE/keys-leios; NODELOG=$BASE/leios/node.log
    # MULTI-PEER FOLLOW: --peers routes the follow through MultiPeerFollower (stall watchdog + fast
    # eviction + pipelined ChainSync + #171 equal-height self-abandon) so a single-upstream stall no
    # longer strands the producer on a stale fork. --target is KEPT (magic-164 + process marker;
    # harmless on the multi-peer path). Needs the from-genesis multi-peer seed bundle. The
    # peer-snapshot.json bootstrap advertises ONE relay for 100% of stake, but the on-chain Dijkstra
    # POOL REGISTRATIONS carry distinct SPO relays (the live follow already discovers ~10-14 of them);
    # --ledger-peer-min-distinct 5 (#110) FLOORS the all-ledger fill at 5 distinct upstreams so the
    # from-genesis σ under-credit (P3.1) cannot collapse the sqrt-weighted sample back to one hub —
    # a corroborating peer set makes bestCandidateBlockNo track the network's canonical tip.
    # preview/preprod OMIT the flag (0 ⇒ stake-weighted path unchanged). Keep in SYNC with
    # leios-supervisor.sh (the live launcher).
    # --abandon-equal-height-fork (#171 Lever 2, RCA a9cd5e67): bean OWNS a --relay here, so the
    # default gate (producerMode && relays.isEmpty()) would DISABLE the equal-height self-abandon —
    # the ~99% leios orphan cause. Musashi orphans bean's forge regardless of the relay, so at equal
    # height bean must abandon its private fork for the network branch. preview/preprod OMIT this flag
    # (they win with the relay assumption and keep the strict VRF tiebreak).
    ARGS=(--network leios --target leios-node.play.dev.cardano.org:3001:164 --db-dir db/leios
      --peers leios-node.play.dev.cardano.org:3001 --ledger-peers 8 --follow-pipeline-depth 16
      --ledger-peer-min-distinct 5
      --abandon-equal-height-fork
      --relay 149.248.207.219:4003
      --relay-auth-skey "$BASE/relay-creds/leios/relay-auth.skey"
      --relay-auth-cert "$BASE/relay-creds/leios/relay-auth.cert"
      --shelley-genesis "$BASE/leios/shelley-genesis.json" --producer
      --leios-wire demo --leios-produce --protocol-major 12 --listen 3003 --inbound-forwarded
      --forge-spin-to-boundary --forge-spin-pre-boundary-ms 25
      --leadership-ical db/leios/leadership --socket db/leios/node.socket) ;;
  *) echo "unknown net: $NET (want preview|preprod|leios)" >&2; exit 2 ;;
esac

JAVA=$BUNDLE/jdk/bin/java
LIBN=$BUNDLE/lib-native
NATIVE=(-Dcardano.bean.libsodium.path="$LIBN/libsodium.23.dylib"
  -Dcardano.bean.libblst.path="$LIBN/libblst.dylib"
  -Dcardano.bean.libsecp256k1.path="$LIBN/libsecp256k1.dylib")

echo "$(date -u +%FT%TZ) bean-node.sh: launching $NET ($(basename "$BUNDLE")) cwd=$(pwd)" >> "$NODELOG"
if [ "${BEAN_NODE_DRY_RUN:-0}" = 1 ]; then
  printf 'JAVA=%s\n' "$JAVA"
  printf 'ARGV'
  printf ' %q' "${UNIFORM_JVM[@]}" ${NET_JVM[@]+"${NET_JVM[@]}"} "${NATIVE[@]}" -cp "$BUNDLE/lib/*" \
    com.zw3rk.bean.node.FullNodeMain "${ARGS[@]}" --pool-keys "$(poolkeys "$KEYS")"
  printf '\n'
  exit 0
fi
exec "$JAVA" "${UNIFORM_JVM[@]}" ${NET_JVM[@]+"${NET_JVM[@]}"} "${NATIVE[@]}" -cp "$BUNDLE/lib/*" \
  com.zw3rk.bean.node.FullNodeMain "${ARGS[@]}" --pool-keys "$(poolkeys "$KEYS")" \
  >> "$NODELOG" 2>&1
