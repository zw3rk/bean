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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression for issue #37 (https://github.com/angerman/cardano-bean — nonce-resumption).
 *
 * <p><b>What #37 turned out to be:</b> a <em>misattribution</em>. The hypothesis was that resuming
 * from a Mithril snapshot taken <em>after</em> the candidate-freeze point (so {@link
 * SnapshotLoader#loadNonces} loads a <em>frozen</em> candidate) yields a wrong next-epoch nonce
 * &eta;, wedging the node at the next epoch boundary. That "wrong &eta;" was only ever <em>inferred
 * from a wedge</em> (reject + bans), never measured — and a source review plus a live test
 * disproved it: a production node on a past-freeze snapshot (dl1333, past the 1333 freeze) crossed
 * the 1333 boundary <em>cleanly</em> and adopted canonical 1333 headers, whose VRF/leader checks
 * consume &eta;<sub>1333</sub>. So a past-freeze loaded candidate yields the <b>correct</b> &eta;.
 *
 * <p><b>What this test locks (so the verification can't silently regress):</b> the {@code
 * loadNonces} walk reads the {@code PraosState} 8-field array at the right positions — {@code
 * evolving}(3), {@code candidate}(4), {@code epoch}(5), {@code lab}(7), {@code lastEpochBlock}(8) —
 * and crucially <b>skips field 6 {@code previousEpochNonce}</b> (present in the deployed
 * ouroboros-consensus encoding: {@code enforceSize "PraosState" 8}; <em>not</em> "Peras-only /
 * absent"). It then asserts the past-freeze invariant {@code nextEpochNonce() == candidate ⭒
 * lastEpochBlock} flows from the loaded fields. Each field carries a <em>distinct</em> byte
 * pattern, so an off-by-one in either direction — or dropping the field-6 skip — makes {@code
 * lab}/{@code lastEpochBlock} read the wrong field and fails the assertions.
 *
 * <p>The end-to-end positive proof is the live CLEAN CROSS (see {@code
 * lode/research/consensus/restart-refold-fork.md}); this is the fast, deterministic guard.
 */
final class Regression_37_past_freeze_nonce_resumption {

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Append a value-nonce {@code [1, bstr32]} (cardano-ledger {@code ToCBOR Nonce}). */
  private static void writeNonce(CborWriter w, byte[] value) {
    w.writeArrayHeader(2).writeUInt(1).writeBytes(value);
  }

  /**
   * Build a minimal but structurally-faithful snapshot {@code state} CBOR carrying a {@code
   * PraosState} with the given nonces, mirroring the headerState telescope walk in {@link
   * SnapshotLoader#loadNonces}:
   *
   * <pre>
   *   [1, [ledgerState, [tip, [Past, Current=[bound, [0, [8 fields]]]]]]]
   * </pre>
   *
   * Non-nonce positions (ledgerState, tip, a Past telescope arm, bound, lastSlot, ocertCounters)
   * are placeholders the walk only {@code skipValue}s — their exact shape is irrelevant.
   */
  private static byte[] snapshotState(
      byte[] evolving,
      byte[] candidate,
      byte[] epoch,
      byte[] previousEpoch,
      byte[] lab,
      byte[] lastEpochBlock) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2)
        .writeUInt(1) // snapshot encoding version
        .writeArrayHeader(2) // [ledgerState, headerState]
        .writeUInt(0xDEAD) // ledgerState (skipped)
        .writeArrayHeader(2) // headerState = [tip, chainDep]
        .writeUInt(0xBEEF) // tip (skipped)
        .writeArrayHeader(2) // chainDep telescope: [Past, Current] — 2 arms exercise the skip loop
        .writeUInt(0xCAFE) // a Past (elapsed-era) arm (skipped)
        .writeArrayHeader(2) // Current = [bound, praosState]
        .writeUInt(0xF00D) // bound (skipped)
        .writeArrayHeader(2) // praosState = [version, fields]
        .writeUInt(0) // PraosState encoding version
        .writeArrayHeader(8); // the 8-field array (enforceSize "PraosState" 8)
    w.writeUInt(115_136_640L); // 1 lastSlot (skipped)
    w.writeMapHeader(0); // 2 ocertCounters (skipped)
    writeNonce(w, evolving); // 3
    writeNonce(w, candidate); // 4
    writeNonce(w, epoch); // 5
    writeNonce(w, previousEpoch); // 6  <- MUST be skipped, never read into lab/lastEpochBlock
    writeNonce(w, lab); // 7
    writeNonce(w, lastEpochBlock); // 8
    return w.toByteArray();
  }

  @Test
  void loadNoncesMapsPastFreezeFieldsAndComputesCorrectNextEpochNonce() {
    Nonce evolving = new Nonce(filled(0x33));
    Nonce candidate =
        new Nonce(filled(0x44)); // frozen (past the freeze) in a real past-freeze snap
    Nonce epoch = new Nonce(filled(0x55));
    Nonce previousEpoch = new Nonce(filled(0x66)); // field 6 — a decoy; must not leak into lab
    Nonce lab = new Nonce(filled(0x77));
    Nonce lastEpochBlock = new Nonce(filled(0x88));

    byte[] state =
        snapshotState(
            evolving.value(),
            candidate.value(),
            epoch.value(),
            previousEpoch.value(),
            lab.value(),
            lastEpochBlock.value());

    PraosNonces loaded = SnapshotLoader.loadNonces(state);

    // Field mapping: each accessor must read its own field, with field 6 skipped.
    assertEquals(evolving, loaded.evolving(), "field 3 -> evolving");
    assertEquals(candidate, loaded.candidate(), "field 4 -> candidate");
    assertEquals(epoch, loaded.epoch(), "field 5 -> epoch");
    assertEquals(lab, loaded.lab(), "field 7 -> lab (field 6 previousEpochNonce must be skipped)");
    assertEquals(lastEpochBlock, loaded.lastEpochBlock(), "field 8 -> lastEpochBlock");

    // The invariant #37 doubted: a past-freeze loaded candidate yields the correct next-epoch
    // nonce.
    assertEquals(
        candidate.combine(lastEpochBlock),
        loaded.nextEpochNonce(),
        "next-epoch nonce = loaded candidate ⭒ loaded lastEpochBlock");
    // tickEpoch() must agree (it is what the boundary actually applies).
    assertEquals(
        candidate.combine(lastEpochBlock),
        loaded.tickEpoch().epoch(),
        "tickEpoch().epoch == candidate ⭒ lastEpochBlock");
  }
}
