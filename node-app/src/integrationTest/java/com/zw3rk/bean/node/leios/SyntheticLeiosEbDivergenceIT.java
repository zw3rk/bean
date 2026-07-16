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
import com.zw3rk.bean.ledger.dijkstra.LeiosSpecPin;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosSeenTxSet;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The M9.2 <b>Leios EB divergence gate</b> — <i>P0 skeleton</i> ({@code
 * lode/plan/m9.2-authoritative-leios-eb-validation.md} §3.4, §9). It drives the <b>production</b>
 * validating apply path — {@link LeiosEbApplicator#applyEb} over real forkable {@link LedgerHandle}s
 * with the authoritative {@link LedgerHandleTxApplier} (decode → {@code DijkstraLedgerValidator} →
 * apply/reject) — over a settled magic-164 segment, and asserts <b>zero false-reject</b>: a reject
 * of settled/certified history is a false-reject <em>by definition</em> (settled history is
 * canonical), so it fails the gate. This is the CI-able, disk-speed replacement for a wall-clock
 * live soak, and it doubles as the integration-level spec-drift detector (a re-pin that breaks
 * decode/validation turns this red).
 *
 * <h2>Fixture — P0 uses a synthetic stand-in; P4 must supply the real captured segment</h2>
 *
 * The intended fixture is a <b>captured settled magic-164 segment</b>: the {@code ImmutableDB} RB
 * chain plus the referenced EB closures the live node persists (the {@code
 * LeiosProducerService#ebTxsForSlot} closure store, #193). Point the harness at one with {@code
 * -Dcardano.bean.leios.settledSegment=<dir>}. When that property is absent — as in offline CI today
 * — this skeleton builds a <b>minimal synthetic RB+EB fixture</b> whose answer is known by
 * construction (a certified EB carrying one valid tx over a seeded settled base), drives it through
 * the identical production path, and asserts the zero-false-reject scaffold. It is deliberately
 * <em>not</em> the real gate yet:
 *
 * <p><b>// TODO(P4): replace the synthetic fixture with the real captured settled magic-164 segment
 * (ImmutableDB + ebTxsForSlot closure store) spanning ≥1 epoch of EB-heavy traffic, and assert
 * UTxO + σ byte-identical to the current (unvalidated) fold on the valid subset.</b>
 *
 * <p><b>// TODO(P4): add the adversarial suite (NOT in P0) — a doctored double-spend EB tx, an
 * equivocated/split EB, and an under-quorum cert — asserting the validating path rejects/parks each
 * where the unvalidated {@code EbFoldingBlockSink} fold silently applies it.</b>
 *
 * <p>Runnable offline via {@code :node-app:integrationTest} (no network); the synthetic path never
 * aborts/skips, so the scaffold is always exercised in CI.
 */
final class SyntheticLeiosEbDivergenceIT {

  /** Optional path to a real captured settled magic-164 segment (ImmutableDB + EB closure store). */
  private static final String SETTLED_SEGMENT_PROP = "cardano.bean.leios.settledSegment";

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  /** All of a synthetic EB's txs settle at one anchoring slot (the EB is one settle/rollback unit). */
  private static final long EB_SLOT = 81_117;

  // ---- the gate --------------------------------------------------------------

  @Test
  void settledCertifiedEbHistoryNeverFalseRejects(@TempDir Path dir) throws Exception {
    Optional<Path> realSegment = capturedSettledSegment();
    System.out.printf(
        "[LeiosEbDivergenceIT] spec pin: ledger=%s wire=%s net=%s(magic %d); fixture=%s%n",
        LeiosSpecPin.LEDGER_COMMIT,
        LeiosSpecPin.CONSENSUS_WIRE_COMMIT,
        LeiosSpecPin.NETWORK_NAME,
        LeiosSpecPin.NETWORK_MAGIC,
        realSegment.map(Path::toString).orElse("SYNTHETIC (P0 stand-in — see TODO(P4))"));

    if (realSegment.isPresent()) {
      // TODO(P4): drive the production validating path over the real captured ImmutableDB RB chain +
      // the ebTxsForSlot closure store, replaying every certified EB. Until that loader exists we
      // fail loudly rather than silently pass a segment we cannot yet read — a real segment is a P4
      // deliverable, not a P0 one.
      fail(
          "real captured settled magic-164 segment loader is a P4 deliverable; "
              + SETTLED_SEGMENT_PROP
              + "="
              + realSegment.get()
              + " was supplied but the ImmutableDB/ebTxsForSlot replay is not wired yet");
      return;
    }

    // ---- SYNTHETIC stand-in: a certified EB carrying one valid tx over a settled base ----------
    // The EB tx spends a seeded settled input and conserves value (1_170_000 in = 1_000_000 out +
    // 170_000 fee); its witness key hash is the spent input's payment credential. This is "settled
    // certified history" by construction, so the production validator MUST accept it — a reject here
    // is a false-reject and fails the gate.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] keyHash = Blake2b.hash224(vkey);
    byte[] inAddr = enterprise(keyHash);
    byte[] outAddr = filled(29, 0x11);
    byte[] seedInput = filled(32, 0xAB);

    byte[] rawBody = conwayShapedBody(seedInput, 0, outAddr, 1_000_000, 170_000);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));
    byte[] txHash = Blake2b.hash256(tx);

    try (LsmUtxoStore store = settledWith(dir, seedInput, inAddr, 1_170_000)) {
      LedgerHandle settledBase = LedgerHandle.base(store);
      assertTrue(settledBase.get(seedInput, 0).isPresent(), "settled input live in the base handle");

      // The certified EB closure (in the live node this is the ebTxsForSlot store's payload).
      EndorserBlock certifiedEb =
          new EndorserBlock(List.of(new EndorserBlock.TxRef(txHash, tx.length)));
      Map<String, byte[]> closure = Map.of(HexFormat.of().formatHex(txHash), tx);

      // Drive the PRODUCTION validating apply path (identical to the live wiring P2 will install).
      LedgerHandle applied;
      try {
        applied =
            LeiosEbApplicator.applyEb(
                settledBase,
                certifiedEb,
                closure,
                new LeiosSeenTxSet(),
                new LedgerHandleTxApplier(EB_SLOT));
      } catch (ValidationException falseReject) {
        // Zero-false-reject scaffold: settled/certified history rejecting is a gate failure.
        fail("false-reject of settled certified EB history: " + falseReject.getMessage());
        return;
      }

      // The valid EB tx folded: its input is spent (tombstoned) and its output is live.
      assertTrue(applied.get(seedInput, 0).isEmpty(), "settled EB tx spent its input");
      assertArrayEquals(
          ConwayTx.rawOutputs(rawBody).get(0),
          applied.get(bodyId, 0).orElseThrow(),
          "settled EB tx created its output, verbatim");
      assertEquals(1, applied.depth(), "one validated layer for the one-tx EB");
      // The settled base is immutable (O(1) fork) — untouched by the speculative apply.
      assertTrue(settledBase.get(seedInput, 0).isPresent(), "settled base unchanged (immutable fork)");
    }
  }

  // ---- fixture resolution ----------------------------------------------------

  /** The real captured settled magic-164 segment, if one was supplied via the system property. */
  private static Optional<Path> capturedSettledSegment() {
    String p = System.getProperty(SETTLED_SEGMENT_PROP);
    if (p == null || p.isBlank()) {
      return Optional.empty();
    }
    Path dir = Path.of(p);
    return Files.isDirectory(dir) ? Optional.of(dir) : Optional.empty();
  }

  // ---- wire builders (inlined — the integrationTest source set sees only the production
  //      classpath, not src/test helpers; mirrors DijkstraLedgerValidatorTest / the D1 binding) --

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway-shaped tx_body {0: set[input], 1: [output], 2: fee} (keys 0-22 are unchanged). */
  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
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

  /** Wrap a body + raw witness set + nil aux into the 3-element Dijkstra transaction. */
  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  /** A witness set carrying one vkey witness {0: [[vkey, signature]]} that signs {@code bodyId}. */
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

  /** A settled store seeded with one key-locked UTxO at {@code (inputTxId, 0)} holding {@code coin}. */
  private static LsmUtxoStore settledWith(Path dir, byte[] inputTxId, byte[] address, long coin)
      throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(inputTxId, 0, txOut(address, coin), 5);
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
