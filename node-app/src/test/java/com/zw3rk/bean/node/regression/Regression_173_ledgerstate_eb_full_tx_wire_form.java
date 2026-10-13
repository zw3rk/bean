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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for #173 — the σ-twin of the EB-full-tx-wire-form bug the UTxO sink fixed in #172-B.
 *
 * <p>{@link LedgerStateTracker#applyBlock(LedgerPoint, byte[], List)} (#167) folds each anchored
 * Endorser-Block (EB) transaction's stake certificates into the CertState/σ via {@link
 * LedgerStateTracker#applyTxBody}. But that fold decoded the EB tx body with {@code
 * ConwayTx.decodeBody}, which expects a bare {@code transaction_body} <b>map</b>. The Leios EB
 * layer, however, diffuses <b>standalone Conway transactions</b> ({@code serialize' tx = [body,
 * witness_set, valid, auxiliary_data]}, a CBOR <b>array</b>) — the same wire form the UTxO diff's
 * #172-B fix sniffs. Because {@code applyTxBody} is wrapped in a best-effort try/catch (a decode
 * failure "must never propagate out and stall the follow loop"), a standalone-tx EB cert did not
 * crash — it was <b>silently skipped</b>: {@code decodeBody} threw {@code "expected major type 5
 * but found major type 4"}, the catch swallowed it, and every EB-carried stake delegation / pool
 * registration was invisible to leadership σ / CertState. The exact CertState twin of #167/#114.
 *
 * <p>The fix (mirroring {@code UtxoBlockDiff.applyEndorserTx}, #172-B): {@code applyTxBody} sniffs
 * the top-level CBOR major type — an <b>array</b> is the standalone-tx wire form ({@code
 * ConwayTx.decodeTransaction}, extract the body bytes, honour {@code is_valid}); a <b>map</b> is a
 * bare body (an RB tx / our own EB forge / the #167 vectors). Synthetic ground truth, no oracle:
 * the funded amount and delegator count are known by construction.
 *
 * <p>RED before the fix: the standalone-tx (array) EB delegation is skipped ⇒ delegators=0, σ=0.
 * GREEN after: it is decoded, its body folded, ⇒ delegators=1, σ=FUNDED.
 */
final class Regression_173_ledgerstate_eb_full_tx_wire_form {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * transaction_body { 0: inputs, 1: [], 2: 0, 4: certificates [ (2, [0, staker], poolId) ] } —
   * delegation.
   */
  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2) // stake_delegation
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker) // stake_credential = [0, key-hash]
        .writeBytes(poolId)
        .toByteArray();
  }

  /**
   * transaction_body { 0: inputs, 1: [], 2: 0, 4: certs [ (3, op, vrf, …) ] } — pool registration.
   */
  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3) // pool_registration
        .writeBytes(poolId) // operator (pool key hash)
        .writeBytes(vrf) // vrf key hash
        .writeUInt(0) // pledge
        .writeUInt(170_000_000L) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1) // margin = 0/1
        .writeBytes(filled(29, 0xE0)) // reward_account
        .writeArrayHeader(0) // pool_owners
        .writeArrayHeader(0) // relays
        .writeNull() // pool_metadata
        .toByteArray();
  }

  /** A CIP-19 base address (testnet): header 0x00 ‖ 28 payment ‖ 28 stake = {@code stakeByte}. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  /** transaction_body { 0: inputs, 1: [ {0: addr, 1: coin} ], 2: fee } — one ada-only output. */
  private static byte[] bodyWithOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs (empty)
        .writeUInt(1)
        .writeArrayHeader(1) // outputs
        .writeMapHeader(2) // post-alonzo output {0: addr, 1: value}
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(170_000L) // fee
        .toByteArray();
  }

  /**
   * Wrap a bare transaction body in the standalone Conway transaction wire form {@code [body,
   * witness_set, valid, auxiliary_data]} — the CBOR array the Leios EB layer diffuses (the form
   * #173 must sniff and decode, versus the bare-body map our own forge hands).
   */
  private static byte[] standaloneTx(byte[] body, boolean valid) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body) // transaction_body
        .writeMapHeader(0) // transaction_witness_set (empty)
        .writeBool(valid) // is_valid
        .writeNull() // auxiliary_data
        .toByteArray();
  }

  /**
   * A Dijkstra (Leios) ranking block — HFC block arm 8 — wrapping the given raw RB tx bodies: a
   * 10-field Praos {@code header_body} plus the four Conway body segments and two Leios {@code
   * StrictMaybe} (null) cert segments (mirrors {@code Regression_167 / FromGenesisCertStateReplay}).
   */
  private static byte[] dijkstraBlock(long slot, byte[] issuerVkey, byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2) // header = [header_body, body_signature]
            .writeArrayHeader(10) // header_body (10-field Praos layout, shared with Conway)
            .writeUInt(1) // 0 block_number
            .writeUInt(slot) // 1 slot
            .writeNull() // 2 prev_hash
            .writeBytes(issuerVkey) // 3 issuer_vkey
            .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33)) // 5 vrf_cert = [output, proof]
            .writeBytes(filled(80, 0x44))
            .writeUInt(0) // 6 block_body_size
            .writeBytes(filled(32, 0x00)) // 7 block_body_hash
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0) // 8 operational_cert
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0) // 9 protocol_version = [major, minor]
            .writeBytes(filled(448, 0x77)) // body_signature (kes_signature)
            .toByteArray();
    CborWriter txSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      txSeg.writeEncoded(b);
    }
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
    CborWriter witSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      witSeg.writeMapHeader(0);
    }
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7) // header + six segregated-witness body segments
        .writeEncoded(header)
        .writeEncoded(txSeg.toByteArray()) // 0 transaction_bodies
        .writeEncoded(witSeg.toByteArray()) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArray) // 3 invalid_transactions
        .writeNull() // 4 leios_cert (StrictMaybe = null)
        .writeNull() // 5 peras_cert (StrictMaybe = null)
        .toByteArray();
  }

  // Synthetic ground truth: pool P registered in the RB; the funding output + delegation of
  // credential C → P carried in the EB (NOT the RB). The funded amount (100) and the single
  // delegator are known by construction — the σ / delegator-count the CertState must fold.
  private static final byte[] POOL_ID = filled(28, 0xAA);
  private static final String POOL_HEX = HEX.formatHex(POOL_ID);
  private static final byte[] CRED = filled(28, 0x55); // stake credential in baseAddress(0x55)
  private static final long FUNDED = 100L;
  private static final long SLOT = 100L;

  /** The RB carries only the pool registration (RB bodies are always bare-body maps). */
  private static byte[] rankingBlock() {
    return dijkstraBlock(SLOT, filled(32, 0xC0), poolRegBody(POOL_ID, filled(32, 0x01)));
  }

  private static LedgerPoint point() {
    return new LedgerPoint(SLOT, filled(32, 0xB0));
  }

  private static void assertEbCertsFolded(LedgerStateTracker tracker) {
    assertTrue(
        tracker.isPoolRegistered(POOL_HEX),
        "the RB's pool registration must be folded (registered=true)");
    assertEquals(
        1,
        tracker.liveDelegatorCount(POOL_HEX),
        "the EB-carried delegation must be folded — the pool has exactly one delegator");
    assertEquals(
        FUNDED,
        tracker.liveDelegatedStake(POOL_HEX),
        "the EB-carried funding + delegation must be folded — live σ = the funded stake");
  }

  @Test
  void ebDelegationInStandaloneTxWireFormIsFolded() {
    // RED before the fix: the EB carries its funding output + delegation as STANDALONE Conway
    // transactions (CBOR arrays [body, witness_set, valid, aux]) — the form the Leios EB layer
    // diffuses. applyTxBody decoded these with decodeBody (expects a map), threw, and the
    // best-effort catch silently skipped them ⇒ delegators=0, σ=0. GREEN after: applyTxBody sniffs
    // the array, decodes via decodeTransaction, and folds the recovered body ⇒ delegators=1, σ=100.
    LedgerStateTracker tracker = new LedgerStateTracker();
    List<byte[]> ebTxs =
        List.of(
            standaloneTx(bodyWithOutput(baseAddress(0x55), FUNDED), true),
            standaloneTx(delegationBody(CRED, POOL_ID), true));
    tracker.applyBlock(point(), rankingBlock(), ebTxs);
    assertEbCertsFolded(tracker);
  }

  @Test
  void ebDelegationInBareBodyMapStillFolds() {
    // POSITIVE (behaviour-preserving): our own EB forge (and the #167 vectors) hand a BARE
    // transaction_body map, not a standalone-tx array. The major-type sniff must still take the map
    // branch and fold it exactly as before — the fix must not disturb the map path.
    LedgerStateTracker tracker = new LedgerStateTracker();
    List<byte[]> ebTxs =
        List.of(bodyWithOutput(baseAddress(0x55), FUNDED), delegationBody(CRED, POOL_ID));
    tracker.applyBlock(point(), rankingBlock(), ebTxs);
    assertEbCertsFolded(tracker);
  }

  @Test
  void invalidStandaloneTxDoesNotFoldItsCerts() {
    // NEGATIVE (honour is_valid): a standalone EB tx with is_valid=false has only its collateral
    // consumed — its certificates are NOT applied (mirrors the RB is_valid=false path / #159). So an
    // invalid EB delegation must NOT count toward the pool's delegators, even though the RB still
    // registered the pool. Ground truth: the pool is registered (from the RB) but has 0 delegators.
    LedgerStateTracker tracker = new LedgerStateTracker();
    List<byte[]> ebTxs =
        List.of(
            standaloneTx(bodyWithOutput(baseAddress(0x55), FUNDED), false),
            standaloneTx(delegationBody(CRED, POOL_ID), false));
    tracker.applyBlock(point(), rankingBlock(), ebTxs);
    assertTrue(tracker.isPoolRegistered(POOL_HEX), "the RB's pool registration still folds");
    assertEquals(
        0,
        tracker.liveDelegatorCount(POOL_HEX),
        "an is_valid=false EB tx must NOT apply its delegation cert");
    assertEquals(
        0L, tracker.liveDelegatedStake(POOL_HEX), "an is_valid=false EB tx contributes no σ");
  }

  @Test
  void undecodableEbPayloadIsSkippedAndTheFoldContinues() {
    // NEGATIVE (poison payload — the magic-164 prototype diffuses synthetic load that hash-verifies
    // but is not a Conway tx): an EB payload that fails to decode must be skipped best-effort, never
    // propagated (else one poison tx wedges the follow loop), AND the fold must continue so the
    // subsequent VALID standalone-tx certs still fold. Ground truth: pool registered + 1 delegator.
    LedgerStateTracker tracker = new LedgerStateTracker();
    byte[] poisonArray =
        new CborWriter().writeArrayHeader(3).writeUInt(1).writeUInt(2).writeUInt(3).toByteArray();
    byte[] poisonBytes = new CborWriter().writeBytes(filled(8, 0xEE)).toByteArray();
    List<byte[]> ebTxs =
        List.of(
            poisonArray, // array-shaped but not a decodable standalone tx
            poisonBytes, // not even array/map shaped
            standaloneTx(bodyWithOutput(baseAddress(0x55), FUNDED), true),
            standaloneTx(delegationBody(CRED, POOL_ID), true));
    assertDoesNotThrow(() -> tracker.applyBlock(point(), rankingBlock(), ebTxs));
    assertEbCertsFolded(tracker);
  }
}
