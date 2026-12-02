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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosEbApplicator;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.network.protocols.leios.LeiosSpecPin;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosSeenTxSet;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/**
 * The M9.2 <b>Leios EB divergence gate</b> — the milestone acceptance gate ({@code
 * lode/plan/m9.2-authoritative-leios-eb-validation.md} §3.4, §9). It drives the <b>production</b>
 * validating apply path — {@link LeiosEbApplicator#applyEb} over real forkable {@link LedgerHandle}s
 * with the authoritative {@link LedgerHandleTxApplier} (decode → {@code DijkstraLedgerValidator} →
 * apply/reject) — over ≥1 epoch-equivalent of certified RB+EB history, and asserts <b>zero
 * false-reject</b> (a reject of settled/certified history is a false-reject <em>by definition</em> —
 * settled history is canonical) and that the resulting UTxO is <b>byte-identical</b> to the current
 * (unvalidated) fold on the valid subset. This is the CI-able, disk-speed replacement for a
 * wall-clock live soak, and it doubles as the integration-level spec-drift detector (a re-pin that
 * breaks decode/validation turns it red).
 *
 * <h2>Two fixtures — synthetic ground truth (primary) + a real captured segment (owner-gated)</h2>
 *
 * Under the <b>synthetic-ground-truth</b> rule — assert against a result known by construction,
 * never against another implementation's output — the primary gate ({@link
 * #settledCertifiedEbHistoryNeverFalseRejects}) is a comprehensive synthetic RB+EB fixture whose
 * expected UTxO is <b>known by construction</b> — {@link #LANES} independent lovelace lanes, each a
 * dependent chain of {@link #DEPTH} certified EBs (so {@code LANES × DEPTH} = {@value
 * #TOTAL_BOUNDARIES} certified-EB boundaries / transactions, more than an epoch's worth), driven
 * through the identical production path the live P2 wiring installs. It needs no live-producer or
 * network dependency, so it always runs in CI.
 *
 * <p>{@link #capturedSettledSegmentReplayNeverFalseRejects} replays a <b>real</b> captured settled
 * magic-164 segment (the {@code ImmutableDB} RB chain + the {@code EbTxStore} closure store the live
 * node persists, #193) through the same {@link SettledSegmentReplay} loader. It is <b>gated</b> on
 * {@code -Dcardano.bean.leios.settledSegment=<dir>}: capturing a real segment needs a live Leios
 * node, so it is the owner-gated live residue and never blocks the synthetic gate. The
 * loader itself is exercised in CI end-to-end over a synthetic on-disk segment by {@code
 * SettledSegmentReplayIT}.
 *
 * <p>The adversarial half of §9 (invalid / double-spend / split / under-quorum) lives in {@code
 * com.zw3rk.bean.node.leios.LeiosEbAdversarialSuiteTest} (a unit suite, since {@code
 * SyntheticLeiosBlocks} is a test-source helper); the D5 pipelined==sequential backstop is {@code
 * com.zw3rk.bean.node.localclient.LeiosEquivalenceGateTest}.
 */
final class SyntheticLeiosEbDivergenceIT {

  /** Optional path to a real captured settled magic-164 segment (ImmutableDB + EB closure store). */
  static final String SETTLED_SEGMENT_PROP = "cardano.bean.leios.settledSegment";

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  // ---- the synthetic soak's shape (known-answer by construction) --------------------------------

  /** Independent lovelace lanes — each an isolated chain, so cross-lane state cannot mask a bug. */
  private static final int LANES = 8;

  /** Per-lane chain depth: {@code DEPTH} certified EBs, each spending the previous EB's output. */
  private static final int DEPTH = 64;

  /** Certified-EB boundaries the soak replays = one transaction per boundary. */
  private static final int TOTAL_BOUNDARIES = LANES * DEPTH; // 512

  /**
   * The minimum boundary count that counts as "≥1 epoch-equivalent of RB+EB history" (§9). A Praos
   * epoch is thousands of slots but only a fraction carry a certified EB; replaying {@value} certified
   * boundaries at disk speed exceeds any single epoch's certified-EB count while staying CI-fast.
   */
  private static final int EPOCH_EQUIVALENT_BOUNDARIES = 500;

  private static final long FEE = 2_000;
  private static final long FINAL_COIN = 1_000_000;

  /** Each lane's seed holds exactly {@code FINAL_COIN + DEPTH·FEE}, so the chain conserves value. */
  private static final long SEED_COIN = FINAL_COIN + DEPTH * FEE;

  // ---- the gate (primary, synthetic, always runs in CI) -----------------------------------------

  @Test
  void settledCertifiedEbHistoryNeverFalseRejects(@TempDir Path dir) throws Exception {
    System.out.printf(
        "[LeiosEbDivergenceIT] spec pin: ledger=%s wire=%s net=%s(magic %d); fixture=SYNTHETIC"
            + " %d lanes × %d depth = %d certified-EB boundaries%n",
        LeiosSpecPin.LEDGER_COMMIT,
        LeiosSpecPin.CONSENSUS_WIRE_COMMIT,
        LeiosSpecPin.NETWORK_NAME,
        LeiosSpecPin.NETWORK_MAGIC,
        LANES,
        DEPTH,
        TOTAL_BOUNDARIES);

    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey)); // every output is key-locked to us: re-spendable

    // Build the whole certified history up front: LANES independent chains of DEPTH EBs each. Lane L
    // step d spends lane L's step-(d-1) output (its seed at d=0), producing coin = SEED_COIN-(d+1)·FEE
    // — so after DEPTH steps every seed + intermediate output is spent and only the last output (worth
    // FINAL_COIN) is live. The answer is hand-computable; the validator must reproduce it exactly.
    byte[][] seeds = new byte[LANES][];
    List<List<Tx>> lanes = new ArrayList<>(LANES);
    for (int l = 0; l < LANES; l++) {
      seeds[l] = laneSeed(l);
      List<Tx> chain = new ArrayList<>(DEPTH);
      byte[] input = seeds[l];
      long inputVal = SEED_COIN;
      for (int d = 0; d < DEPTH; d++) {
        long coin = inputVal - FEE;
        Tx tx = chainSpend(vkey, addr, input, coin, FEE);
        chain.add(tx);
        input = tx.bodyId();
        inputVal = coin;
      }
      lanes.add(chain);
    }

    try (LsmUtxoStore validatedStore = seededStore(dir.resolve("validated"), addr, seeds);
        LsmUtxoStore unvalidatedStore = seededStore(dir.resolve("unvalidated"), addr, seeds)) {

      // ===== drive the PRODUCTION validating path (the live P2 wiring) over the whole history =====
      // Round-robin by depth so lanes interleave across "RBs" (each EB anchored at its own slot), the
      // realistic arrival order; per-lane order is preserved so each chained input already exists.
      LedgerHandle validated = LedgerHandle.base(validatedStore);
      LeiosSeenTxSet reuse = new LeiosSeenTxSet();
      long slot = 81_117;
      int applied = 0;
      int falseRejects = 0;
      for (int d = 0; d < DEPTH; d++) {
        for (int l = 0; l < LANES; l++) {
          Tx tx = lanes.get(l).get(d);
          EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(tx.id(), tx.bytes().length)));
          Map<String, byte[]> closure = Map.of(HexFormat.of().formatHex(tx.id()), tx.bytes());
          try {
            validated =
                LeiosEbApplicator.applyEb(
                    validated, eb, closure, reuse, new LedgerHandleTxApplier(slot++));
            applied++;
          } catch (ValidationException falseReject) {
            // Settled/certified history rejecting is a false-reject BY DEFINITION — the gate fails.
            falseRejects++;
            fail(
                "false-reject of settled certified EB history at lane "
                    + l
                    + " depth "
                    + d
                    + ": "
                    + falseReject.getMessage());
          }
        }
      }

      // (1) ZERO FALSE-REJECT over ≥1 epoch-equivalent of certified boundaries.
      assertEquals(0, falseRejects, "no settled/certified EB tx may be false-rejected");
      assertEquals(TOTAL_BOUNDARIES, applied, "every certified EB tx applied through the validator");
      assertTrue(
          applied >= EPOCH_EQUIVALENT_BOUNDARIES,
          "replayed " + applied + " certified-EB boundaries (≥1 epoch-equivalent required)");

      // ===== the independent UNVALIDATED fold (create/spend, NO validation) over the same history ==
      LedgerHandle unvalidated = LedgerHandle.base(unvalidatedStore);
      long uslot = 81_117;
      for (int d = 0; d < DEPTH; d++) {
        for (int l = 0; l < LANES; l++) {
          Tx tx = lanes.get(l).get(d);
          unvalidated = unvalidated.apply(spendCreateDiff(tx, addr), uslot++);
        }
      }

      // (2) The validated state is byte-identical to a HAND-COMPUTED expected UTxO (known answer) …
      for (int l = 0; l < LANES; l++) {
        List<Tx> chain = lanes.get(l);
        assertTrue(
            validated.get(seeds[l], 0).isEmpty(), "lane " + l + " seed spent by its first EB tx");
        for (int d = 0; d < DEPTH - 1; d++) {
          assertTrue(
              validated.get(chain.get(d).bodyId(), 0).isEmpty(),
              "lane " + l + " intermediate output " + d + " consumed by the next EB tx");
        }
        Tx last = chain.get(DEPTH - 1);
        assertArrayEquals(
            txOut(addr, FINAL_COIN),
            validated.get(last.bodyId(), 0).orElseThrow(),
            "lane " + l + " final output live and worth exactly FINAL_COIN, verbatim");
      }

      // (3) … AND byte-identical to the unvalidated fold on the (all-)valid subset — the §9 clause
      // "UTxO byte-identical to the current (unvalidated) fold": validation only GATES, it never
      // alters the accepted state transition. σ folds the same closure verbatim (one Gate-B verdict
      // drives both the UTxO and σ sinks — pinned by LeiosEbAdversarialSuiteTest at the block level);
      // for these payment-only closures σ (delegation/reward) is unchanged by construction.
      assertStatesEqual(validated, unvalidated, keyUniverse(seeds, lanes));
    }
  }

  // ---- the real captured segment (owner-gated live residue) --------------------------------------

  @Test
  @EnabledIfSystemProperty(
      named = SETTLED_SEGMENT_PROP,
      matches = ".+",
      disabledReason =
          "capturing a real settled magic-164 segment needs a live Leios node; this is the"
              + " owner-gated live residue. Supply -Dcardano.bean.leios.settledSegment=<dir> to run.")
  void capturedSettledSegmentReplayNeverFalseRejects() {
    Path segment = Path.of(System.getProperty(SETTLED_SEGMENT_PROP));
    System.out.printf(
        "[LeiosEbDivergenceIT] REAL captured segment replay: %s (pin ledger=%s wire=%s)%n",
        segment, LeiosSpecPin.LEDGER_COMMIT, LeiosSpecPin.CONSENSUS_WIRE_COMMIT);

    SettledSegmentReplay.Report report = SettledSegmentReplay.replay(segment);
    System.out.printf("[LeiosEbDivergenceIT] %s%n", report);

    // Zero false-reject of settled/certified EB history — the gate. When the captured segment starts
    // from genesis the base UTxO is complete, so the assertion is strict; a mid-chain segment lacks a
    // real ledger UTxO snapshot for a Leios net (none exists — §11), which SettledSegmentReplay reports
    // as an unresolved-base residue rather than a bean false-reject.
    assertEquals(
        0,
        report.falseRejects(),
        "no settled/certified EB in the captured segment may be false-rejected: " + report);
    assertTrue(report.certifiedEbs() > 0, "the captured segment must carry at least one certified EB");
    if (!report.fromGenesis()) {
      System.out.printf(
          "[LeiosEbDivergenceIT] NOTE: mid-chain segment — %d EB txs skipped for want of a pre-segment"
              + " UTxO base (owner-gated residue: a real Leios ledger snapshot). Not a false-reject.%n",
          report.unresolvedBaseInputTxs());
    }
  }

  // ---- state-equality (byte-identical over the full key universe) --------------------------------

  private static void assertStatesEqual(LedgerHandle expected, LedgerHandle actual, List<UtxoKey> universe) {
    List<String> diffs = new ArrayList<>();
    for (UtxoKey k : universe) {
      Optional<byte[]> e = expected.get(k.txId(), k.ix());
      Optional<byte[]> a = actual.get(k.txId(), k.ix());
      String hk = HexFormat.of().formatHex(k.txId()).substring(0, 8) + "#" + k.ix();
      if (e.isPresent() != a.isPresent()) {
        diffs.add(hk + ": presence validated=" + e.isPresent() + " unvalidated=" + a.isPresent());
      } else if (e.isPresent() && !Arrays.equals(e.get(), a.get())) {
        diffs.add(hk + ": value bytes differ");
      }
    }
    assertTrue(diffs.isEmpty(), "validated state diverges from the unvalidated fold at: " + String.join("; ", diffs));
  }

  private static List<UtxoKey> keyUniverse(byte[][] seeds, List<List<Tx>> lanes) {
    List<UtxoKey> u = new ArrayList<>();
    for (byte[] seed : seeds) {
      u.add(new UtxoKey(seed, 0));
    }
    for (List<Tx> chain : lanes) {
      for (Tx tx : chain) {
        u.add(new UtxoKey(tx.bodyId(), 0));
      }
    }
    return u;
  }

  /** The unvalidated create/spend diff of one lane tx: spend its input, create its single output. */
  private static Map<UtxoKey, UtxoLookup> spendCreateDiff(Tx tx, byte[] addr) {
    Map<UtxoKey, UtxoLookup> diff = new LinkedHashMap<>();
    diff.put(new UtxoKey(tx.inputTxId(), 0), UtxoLookup.TOMBSTONE);
    diff.put(new UtxoKey(tx.bodyId(), 0), new UtxoLookup.Present(ConwayTx.rawOutputs(tx.rawBody()).get(0)));
    return diff;
  }

  // ---- fixture builders (inlined — the integrationTest source set sees only the production
  //      classpath, not src/test helpers; mirrors LeiosEquivalenceGateTest's builders) -------------

  /** A built standalone Dijkstra tx: its wire id (reuse/EB-ref key) and body id (output key). */
  private record Tx(byte[] bytes, byte[] rawBody, byte[] inputTxId) {
    byte[] id() {
      return Blake2b.hash256(bytes);
    }

    byte[] bodyId() {
      return Blake2b.hash256(rawBody);
    }
  }

  /** A valid standalone tx spending {@code (inputTxId,0)} for {@code coin+FEE}, one output of coin. */
  private static Tx chainSpend(byte[] vkey, byte[] addr, byte[] inputTxId, long coin, long fee) {
    byte[] rawBody = conwayShapedBody(inputTxId, 0, addr, coin, fee);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));
    return new Tx(tx, rawBody, inputTxId);
  }

  private static byte[] laneSeed(int lane) {
    byte[] s = filled(32, 0xC0);
    s[0] = (byte) 0x5E;
    s[1] = (byte) lane;
    return s;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway-shaped tx_body {0: set[input], 1: [output], 2: fee} (keys 0-22 are unchanged). */
  private static byte[] conwayShapedBody(byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  /** The raw CBOR of one post-alonzo output {0: addr, 1: coin} — what a settled UTxO entry holds. */
  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  /** A settled store seeded with one {@code SEED_COIN}-lovelace key-locked UTxO per lane seed. */
  private static LsmUtxoStore seededStore(Path dir, byte[] addr, byte[][] seeds) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    for (byte[] seed : seeds) {
      s.put(seed, 0, txOut(addr, SEED_COIN), 5);
    }
    s.flush(5);
    return s;
  }

  /** A 29-byte enterprise testnet address: header 0x60 (key-hash payment, no stake) ‖ hash. */
  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
