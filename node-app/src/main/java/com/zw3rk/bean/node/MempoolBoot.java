/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node;

import static com.zw3rk.bean.node.FullNodeMain.DEFAULT_MEMPOOL_BYTES;
import static com.zw3rk.bean.node.FullNodeMain.MEMPOOL_TXCOUNT_PROP;
import static com.zw3rk.bean.node.FullNodeMain.leiosMempoolBytes;
import static com.zw3rk.bean.node.FullNodeMain.rejectedTxLogObserver;
import static com.zw3rk.bean.node.FullNodeMain.startupReadinessSeed;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.AdmissionMode;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.relay.MempoolTxConsumer;
import com.zw3rk.bean.storage.ChainDb;

/**
 * Mempool boot for {@link FullNodeMain}: assembling and configuring the node's mempool, and
 * seeding its readiness point at startup.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain} (a pure move; no behaviour change). The
 * logger keeps {@code FullNodeMain}'s name so the log lines are unchanged. The sizing constants and
 * overrides that tests read as {@code FullNodeMain.xxx} stay there.
 */
final class MempoolBoot {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private MempoolBoot() {}

  /**
   * Assemble + configure the node's mempool: size it (Leios ≈24 MiB vs the 4 MiB default, with the
   * {@code -Dcardano.bean.mempool.{bytes,txcount}} overrides), enforce bootstrap witnesses, cap tx
   * count, track the Dijkstra tip for 4→3-element admission normalization (#120), and apply the
   * admission mode (LENIENT surfaces rejects to the log observer). Extracted verbatim from the boot
   * sequence (GOD-2 decomposition); behaviour-identical. Verified by FullNodeBootHarnessTest.
   */
  static Mempool assembleMempool(
      NodeConfig cfg,
      boolean enforceBootstrapWitnesses,
      AdmissionMode admissionMode,
      ChainDb chainDb,
      LeiosParams leiosParams) {
    // M9.2 P3 (§7): on a Leios net size the mempool so a producer can hold a Ranking Block's AND
    // its Endorser Block's txs in flight (CIP-0164 §9). w38: that size comes from the PROTOCOL
    // PARAMETERS, because the endorser block limits are governed -- see leiosMempoolBytes.
    // Off-Leios keeps the 4 MiB cardano-node default, unchanged. maxBytes is fixed at construction,
    // so this one selection governs the budget through the later setFullValidation upgrade too.
    long mempoolBytes =
        cfg.leiosWire() != NodeConfig.LeiosWire.NONE
            ? leiosMempoolBytes(leiosParams)
            : DEFAULT_MEMPOOL_BYTES;
    // Ops/stress-test override — default is the pinned value above. Set
    // -Dcardano.bean.mempool.bytes=<bytes> to raise the mempool byte budget for load testing;
    // unset keeps the parameter-derived leios size / the 4 MiB off-Leios default.
    mempoolBytes = FullNodeMain.overriddenMempoolBytes(mempoolBytes);
    Mempool mempool = Mempool.witnessesValid(mempoolBytes);
    mempool.setBootstrapWitnessEnforce(enforceBootstrapWitnesses);
    // Fix 2 (tx-count shed-cap, ops/stress-test knob) — disabled (0, unbounded by count) unless an
    // operator sets -Dcardano.bean.mempool.txcount=<N>; a zero-behaviour-change default.
    mempool.setMaxTxCount(FullNodeMain.overriddenMempoolTxCount());
    // Age backstop (ops knob) — disabled (0, never age out) unless an operator sets
    // -Dcardano.bean.mempool.maxAgeSlots=<N>. The tx-count cap above sheds only NON-local txs, so
    // an all-local pool at the cap has no victim and rejects EVERYTHING, relayed txs included,
    // with no way back (measured wedged at kept=10000 dropped=0 on magic-164, 2026-08-29). This
    // gives such a pool a way to drain without a restart; a zero-behaviour-change default.
    mempool.setMaxAgeSlots(FullNodeMain.overriddenMempoolMaxAgeSlots());
    // D2 coherence: the INBOUND ingest cap and the mempool's own tx-count cap are separate knobs,
    // and if the ingest cap is the lower of the two then every transaction admitted above it must
    // be local by construction — relayed ingest has already stopped. That is how the 2026-08-29
    // wedge was built: ingest.cap 4096 (default) under txcount 10000 (set), so the pool filled the
    // top 6000 entries with local-origin txs, which the shed policy will never evict. Neither knob
    // is wrong alone; the combination is. Say so at startup rather than leaving it to be found in
    // a flood.
    long txCountCap = FullNodeMain.overriddenMempoolTxCount();
    int ingestCap = com.zw3rk.bean.node.relay.MempoolTxConsumer.configuredCap();
    if (txCountCap > 0 && ingestCap > 0 && ingestCap < txCountCap) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️  mempool cap mismatch: relayed ingest stops at %d (-Dcardano.bean.mempool.ingest"
                  + ".cap) but the pool holds up to %d (-D%s). Every tx above %d can only be"
                  + " LOCAL-origin, and local txs are never shed to make room — an all-local pool"
                  + " at the cap rejects everything, relayed traffic included. Raise the ingest cap"
                  + " to at least the tx-count cap, or lower the tx-count cap.",
              ingestCap, txCountCap, MEMPOOL_TXCOUNT_PROP, ingestCap));
    }
    // I7 coherence (the 2026-08-29 live trap): the I6 at-cap shed armed, but the INBOUND ingest
    // gate still in front of it — at the cap every fresh relayed tx is binned BEFORE decode, so
    // the policy armed precisely to keep a full pool churning never sees one, and sustained
    // relayed ingest collapses to the pool's drain rate (measured ~30/s against ~300/s offered,
    // 65,536+ silent pre-decode drops). Neither knob is wrong alone; the combination starves the
    // shed. Say so at startup rather than leaving it to be found in a flood.
    if (mempool.atCapShedOldestArmed()
        && ingestCap > 0
        && (txCountCap <= 0 || ingestCap <= txCountCap)
        && !com.zw3rk.bean.node.relay.MempoolTxConsumer.configuredShedThrough()) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️  -Dcardano.bean.mempool.atCapShedOldest is armed, but the relayed-ingest gate"
                  + " (-Dcardano.bean.mempool.ingest.cap=%d) will bin fresh relayed txs before the"
                  + " shed can run once the pool reaches it. Arm"
                  + " -Dcardano.bean.mempool.ingest.shedThrough so the mempool's at-cap shed"
                  + " governs the cap (fresh relayed txs displace the oldest), or raise the ingest"
                  + " cap above the tx-count cap.",
              ingestCap));
    }
    // #120 (indexer): on a chain past the Conway→Dijkstra fork, normalize a submitted Conway
    // 4-element tx to the native Dijkstra 3-element shape at admission, so N2N diffusion, the N2C
    // tx-monitor and the forge all serve/embed the shape the network accepts. Track the live tip
    // era exactly like the N2N diffusion era arm and the N2C served-era supplier below.
    // A-ERA-FORGE: an unknown tip era reads as "not Dijkstra", which is harmless: it only decides
    // whether a submitted tx is reshaped, and the mempool still validates the result.
    mempool.setDijkstraTip(
        () ->
            chainDb
                .tip()
                .flatMap(b -> BlockHeader.decode(b.header()).era())
                .map(era -> era == Era.DIJKSTRA)
                .orElse(false));
    // Admission policy (orthogonal to relaxed/full validation): STRICT drops invalid txs; LENIENT
    // also surfaces them to a passive observer instead of dropping silently. Set before the follow
    // loop wires the N2C/N2N ingress; preserved across setFullValidation.
    mempool.setAdmissionMode(admissionMode);
    if (admissionMode == AdmissionMode.LENIENT) {
      mempool.observe(rejectedTxLogObserver());
      LOG.log(
          System.Logger.Level.WARNING,
          "ℹ️  mempool admission mode = LENIENT (observing): invalid txs are logged, not dropped; "
              + "still never admitted to the forge/diffuse set");
    }
    return mempool;
  }

  /**
   * #204: seed the forge's mempool-readiness point, after every boot replay path has completed.
   *
   * <p>The gate refuses to forge on a tip the mempool has not been reconciled with, so without a
   * seed a freshly-started producer would forge nothing — not even an empty block — until its first
   * followed block. But seeding from the chain tip alone would be worse than not seeding: during
   * boot the chain store legitimately leads the derived state, which is precisely the stale-state
   * situation the gate exists to catch, and naming that tip would assert a reconciliation that
   * never happened.
   *
   * <p>So publish only a point the chain store and <b>every</b> piece of derived state demonstrably
   * share. Checking the reward-account tracker alone is not enough: a partial or failed {@code
   * ResumeUtxoReplay} can leave the tracker at the tip while the live UTxO trails it, and arming on
   * that seeds the forge with a UTxO view that predates the tip it will build on. Each present
   * point must equal the tip exactly, slot and hash. An absent tracker is not a disagreement —
   * withdrawal admission fails closed without one, so UTxO agreement alone still safely arms
   * withdrawal-free forging. An empty store with nothing folded anywhere is the empty chain: a
   * real, verified point ({@link Mempool#ORIGIN}), not an unknown one. Anything else stays unset —
   * fail-closed until the first followed block reconciles everything and publishes for itself.
   */
  static void seedMempoolReadiness(
      Mempool mempool,
      ChainDb chainDb,
      LedgerStateTracker tracker,
      boolean utxoPresent,
      com.zw3rk.bean.ledger.conway.LedgerPoint utxoPoint) {
    if (mempool == null || chainDb == null) {
      return;
    }
    com.zw3rk.bean.ledger.conway.LedgerPoint trackerPoint =
        tracker == null ? null : tracker.appliedPoint().orElse(null);
    com.zw3rk.bean.ledger.conway.LedgerPoint tipPoint =
        chainDb
            .tip()
            .map(b -> new com.zw3rk.bean.ledger.conway.LedgerPoint(b.slotNo(), b.hash()))
            .orElse(null);

    com.zw3rk.bean.ledger.conway.LedgerPoint seed =
        startupReadinessSeed(tipPoint, tracker != null, trackerPoint, utxoPresent, utxoPoint);
    if (seed != null) {
      mempool.publishRevalidatedAt(seed);
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 mempool readiness seeded at "
              + (Mempool.ORIGIN.equals(seed) ? "ORIGIN (empty chain)" : seed)
              + " — verified startup reconciliation (ledger="
              + (tracker == null ? "absent" : String.valueOf(trackerPoint))
              + " utxo="
              + (utxoPresent ? String.valueOf(utxoPoint) : "absent")
              + ")");
    } else {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠ mempool readiness NOT seeded: chain tip "
              + (tipPoint == null ? "EMPTY" : tipPoint)
              + " but derived state at ledger="
              + trackerPoint
              + " utxo="
              + utxoPoint
              + " — forging stays gated until the first followed block reconciles them (#204)");
    }
  }
}
