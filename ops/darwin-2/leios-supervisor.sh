#!/usr/bin/env bash
# Supervisor for the cardano-bean LEIOS (magic-164 "Musashi Dojo") producer ON DARWIN-2.
# Co-located with the preview (:3001) + preprod (:3002) bean nodes on the 16 GB box.
#
# ISOLATION: --network leios --db-dir db/leios. FullNodeMain routes EVERYTHING it owns through
# --db-dir (FullNodeMain:339), INCLUDING the praos-nonce checkpoint (fixed to honor --db-dir), so
# this instance's state lives entirely under ~/bean/leios/db/leios and never collides with the real
# preview node's ~/bean/db/preview. --network leios is a first-class named net again (the "leios"
# case was restored in EpochSchedule.forNetwork + NetworkTarget.resolve; its 86400/no-Byron schedule
# is byte-identical to the genesis). Process is managed by the UNIQUE --target ...:164 marker (NOT
# --network, which the preview node no longer shares — but --target is unambiguous regardless).
#
# Bundle is cardano-bean-00e17ec4b — the SINGLE-PEER WATCHDOG build (pv-12 Dijkstra forge + #124 follow
# stall watchdog + #126 EB-serve fix). ROLLED BACK from the multi-peer build edd56bb09 (2026-07-04): on
# magic-164 the from-genesis MULTI-PEER seed made findIntersect pick a STALE common point (~32h back,
# slot 3030844), so the node ROLLED ITS TIP BACK ~32h, and the producer fast-evict churned the hub peer
# ("behind the field") — it regressed a current node (KleioScan-canonical tip 132793, ~11min old) to 32h
# behind. The multi-peer path is being FIXED offline (#110: seed the intersect from the node's REAL tip,
# not the from-genesis fold; don't fast-evict when the node's tip is AHEAD of the peer's intersect). Until
# then, --target single-peer follow (below) keeps the node current (watchdog bounds stalls; blocks still
# orphan — the #171 self-abandon fix rides the multi-peer rebuild). ROLL-FORWARD: BUNDLE→edd56bb09 + --peers.
set -u
BASE=/Users/angerman/bean
LEIOS=$BASE/leios
BUNDLE=$BASE/cardano-bean-00e17ec4b-darwin-arm64
JAVA=$BUNDLE/jdk/bin/java
LIBN=$BUNDLE/lib-native
KEYS=$BASE/keys-leios
GEN=$LEIOS/shelley-genesis.json
GEN_URL="https://raw.githubusercontent.com/input-output-hk/ouroboros-leios/main/testnet/config/shelley-genesis.json"
LOG=$LEIOS/node.log
MARK='leios-node.play.dev.cardano.org:3001:164'   # unique to THIS node (preview/preprod have no --target)
cd "$LEIOS" || { echo "supervisor: cannot cd $LEIOS"; exit 1; }
echo $$ > "$LEIOS/supervisor.pid"
ts() { date '+%F %T'; }

# 20 magic-164 pools (BEAN1-10 + JAVA0-9), same set the origin node forges.
PK="$KEYS/BEAN1,$KEYS/BEAN2,$KEYS/BEAN3,$KEYS/BEAN4,$KEYS/BEAN5,$KEYS/BEAN6,$KEYS/BEAN7,$KEYS/BEAN8,$KEYS/BEAN9,$KEYS/BEAN10,$KEYS/JAVA0,$KEYS/JAVA1,$KEYS/JAVA2,$KEYS/JAVA3,$KEYS/JAVA4,$KEYS/JAVA5,$KEYS/JAVA6,$KEYS/JAVA7,$KEYS/JAVA8,$KEYS/JAVA9"

while true; do
  # Genesis refresh (reset-aware). Musashi resets every couple of weeks (new systemStart) — on a
  # change, wipe THIS node's chain data only (never touches preview/preprod) and re-sync.
  if [ ! -f "$GEN" ] || [ -z "$(find "$GEN" -mmin -30 2>/dev/null)" ]; then
    if curl -fsSL -m 30 -o "$GEN.new" "$GEN_URL" 2>/dev/null \
       && python3 -c "import json; json.load(open('$GEN.new'))" 2>/dev/null; then
      newstart=$(python3 -c "import json;print(json.load(open('$GEN.new'))['systemStart'])" 2>/dev/null)
      oldstart=$(cat "$LEIOS/.genesis-systemstart" 2>/dev/null || true)
      mv -f "$GEN.new" "$GEN"
      if [ -n "$oldstart" ] && [ "$newstart" != "$oldstart" ]; then
        echo "[supervisor $(ts)] NETWORK RESET ($oldstart -> $newstart) — wiping leios chain data + re-sync" >> "$LOG"
        pkill -f "$MARK" 2>/dev/null; sleep 3
        rm -rf "$LEIOS/db/leios" 2>/dev/null
      fi
      [ -n "$newstart" ] && echo "$newstart" > "$LEIOS/.genesis-systemstart"
    else
      rm -f "$GEN.new" 2>/dev/null
      echo "[supervisor $(ts)] genesis refresh failed (network?); using existing local genesis" >> "$LOG"
    fi
  fi
  [ -f "$GEN" ] || { echo "[supervisor $(ts)] no genesis; retry 60s" >> "$LOG"; sleep 60; continue; }

  rm -f "$LEIOS/db/leios/node.socket" 2>/dev/null
  echo "[supervisor $(ts)] starting leios producer :3003 (load: $(uptime | sed 's/.*load/load/'))" >> "$LOG"
  # -Xmx5g + free-ratio/periodic-GC mirror the preprod node so 3 JVMs coexist on 16 GB.
  # --db-dir db/leios ⇒ chain db + utxo + overlay + praos-nonce + socket all under ~/bean/leios/db/leios.
  # MULTI-PEER FOLLOW (the fix for the single-peer follow-stall lag that orphans forged blocks): the
  # `--target` single-peer NodeFollower.follow lacks stall recovery — one fragile upstream oscillates
  # the tip 0-258s, so the producer forges on a stale fork → orphan. `--peers` routes the follow
  # through MultiPeerFollower.followMultiPeer, which has the FollowStallWatchdog + fast per-peer
  # eviction + pipelined ChainSync natively, AND the #171 equal-height self-abandon a NAT'd producer
  # needs (this node has no --relay, so at equal height it abandons its un-diffusable private fork for
  # the network's branch instead of stranding on a 100%-orphan strand). --target is KEPT: it still
  # supplies the magic-164 + the unique process marker `--target ...:164`, harmless on the multi-peer
  # path (peers drive the follow). REQUIRES a bundle carrying the from-genesis multi-peer seed
  # (followMultiPeer used to demand --snapshot; magic-164 is snapshot-less, so the per-peer header
  # validators now seed from the producer's own from-genesis η-fold + live σ). The authoritative
  # ouroboros-leios peer-snapshot.json advertises ONE relay for 100% of stake
  # (leios-node.play.dev.cardano.org:3001, hub-and-spoke), so --ledger-peers can only augment/churn
  # that single seed + any DNS A-records — the resilience win is the machinery, not upstream diversity.
  "$JAVA" -Xmx3g -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=25 \
    -XX:G1PeriodicGCInterval=60000 -XX:+G1PeriodicGCInvokesConcurrent \
    -XX:MaxMetaspaceSize=256m -XX:+ExitOnOutOfMemoryError \
    --enable-native-access=ALL-UNNAMED --add-exports=java.base/sun.net.dns=ALL-UNNAMED \
    -Dcardano.bean.libsodium.path="$LIBN/libsodium.23.dylib" \
    -Dcardano.bean.libblst.path="$LIBN/libblst.dylib" \
    -Dcardano.bean.libsecp256k1.path="$LIBN/libsecp256k1.dylib" \
    -cp "$BUNDLE/lib/*" \
    com.zw3rk.bean.node.FullNodeMain \
    --network leios --target leios-node.play.dev.cardano.org:3001:164 \
    --db-dir db/leios \
    --relay 149.248.207.219:4003 \
    --relay-auth-skey "$BASE/relay-creds/leios/relay-auth.skey" \
    --relay-auth-cert "$BASE/relay-creds/leios/relay-auth.cert" \
    --shelley-genesis "$GEN" \
    --producer --pool-keys "$PK" \
    --leios-wire demo --protocol-major 12 --listen 3003 \
    --forge-spin-to-boundary --forge-spin-pre-boundary-ms 25 \
    --leadership-ical db/leios/leadership \
    --socket db/leios/node.socket >> "$LOG" 2>&1
  echo "[supervisor $(ts)] node exited ($?); restarting in 20s" >> "$LOG"
  sleep 20
done
