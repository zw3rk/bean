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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for #167 — the CertState twin of the from-genesis-utxo-eb-gap (#129/#131).
 *
 * <p>On a Linear Leios net most transactions are confirmed inside an Endorser Block (EB), not the
 * ranking block (RB) that anchors it. The follow loop resolves the EB's tx bodies and folds them
 * into every stateful sink via {@link BlockSink#applyBlock(LedgerPoint, byte[], List)}. The UTxO
 * sinks override that 3-arg apply (so an EB-carried spend is applied — #129/#131), but the {@link
 * LedgerStateTracker} did NOT: it inherited the {@link BlockSink} default 3-arg, which drops the EB
 * txs and folds only the RB body. So an EB-carried <b>stake / pool / delegation</b> cert was never
 * applied to the CertState — a delegation that lands in an EB stayed invisible to σ / leader
 * election (blocking #114).
 *
 * <p>These tests put a stake-delegation cert (plus the funding output it delegates) in the EB, not
 * the RB, and assert the tracker folds it — so the delegated pool's live σ reflects the funded
 * stake and its delegator count is 1. RED before the fix (the default 3-arg ignores the EB txs ⇒
 * σ=0, delegators=0); GREEN after {@code LedgerStateTracker} overrides the 3-arg apply to fold each
 * EB tx body through {@code applyTxBody}, in the same undo frame as the RB. Synthetic ground truth
 * (no oracle): the funded amount and delegator count are known by construction.
 */
final class Regression_167_certstate_eb_cert_fold {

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
   * A Dijkstra (Leios) ranking block — HFC block arm 8 — wrapping the given raw RB tx bodies: a
   * 10-field Praos {@code header_body} plus the four Conway body segments and two Leios {@code
   * StrictMaybe} (null) cert segments (mirrors {@code
   * FromGenesisCertStateReplayTest#dijkstraBlock}).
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

  // Synthetic ground truth shared by the tests: pool P registered in the RB; the funding output +
  // delegation of credential C → P carried in the EB (NOT the RB). The funded amount (100) and the
  // single delegator are known by construction — the σ / delegator-count the CertState must fold.
  private static final byte[] POOL_ID = filled(28, 0xAA);
  private static final String POOL_HEX = HEX.formatHex(POOL_ID);
  private static final byte[] CRED = filled(28, 0x55); // stake credential in baseAddress(0x55)
  private static final long FUNDED = 100L;
  private static final long SLOT = 100L;

  /** The RB carries only the pool registration; the EB carries the funding + delegation. */
  private static byte[] rankingBlock() {
    return dijkstraBlock(SLOT, filled(32, 0xC0), poolRegBody(POOL_ID, filled(32, 0x01)));
  }

  /** The EB tx bodies: fund credential C, then delegate C → P (the certs #167 must fold). */
  private static List<byte[]> endorserBlockTxBodies() {
    return List.of(bodyWithOutput(baseAddress(0x55), FUNDED), delegationBody(CRED, POOL_ID));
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
  void threeArgApplyBlockFoldsEbCarriedStakeCerts() {
    // POSITIVE: drive the production 3-arg applyBlock directly with the RB + its anchored EB tx
    // bodies. RED on the pre-fix default 3-arg (drops the EB txs ⇒ delegators=0, σ=0); GREEN once
    // LedgerStateTracker overrides the 3-arg to fold each EB tx body's certs through applyTxBody.
    LedgerStateTracker tracker = new LedgerStateTracker();
    tracker.applyBlock(point(), rankingBlock(), endorserBlockTxBodies());
    assertEbCertsFolded(tracker);
  }

  @Test
  void ebFoldingSinkWiresEbCertsIntoTheTracker() {
    // POSITIVE (wiring, WP7 cert-gated): the follow path wraps the tracker in an
    // EbFoldingBlockSink whose by-slot source resolves the anchored EB tx bodies. The RB's own
    // pool-reg folds at the RB; the EB certs fold ONLY when the direct-child CertRB is adopted
    // (the upstream rule) — the sink resolves the parent's announce slot and dispatches the
    // tracker's 3-arg apply at the CERT block.
    LedgerStateTracker tracker = new LedgerStateTracker();
    EbFoldingBlockSink.ClosureResolver ebForSlot =
        (slot, ebHash) -> slot == SLOT ? Optional.of(endorserBlockTxBodies()) : Optional.empty();
    BlockSink folding = new EbFoldingBlockSink(tracker, ebForSlot);
    // The RB registering the pool folds first (body-only, a plain block).
    folding.applyBlock(point(), rankingBlock());
    // An announcing v2 RB at SLOT+10 announces the EB; its direct child certifies at SLOT+21 —
    // that is where the EB certs enter the tracker. (Keyed by the ANNOUNCER's slot; the fixture's
    // source keys SLOT, so announce at SLOT... use a fresh announcer at SLOT? SLOT already used
    // by the plain RB — announce keyed the same source slot via a same-slot announcer is not
    // possible on one chain, so re-key the source through the announcer's own slot.)
    EbFoldingBlockSink.ClosureResolver ebForAnnounceSlot =
        (slot, ebHash) ->
            slot == SLOT + 10 ? Optional.of(endorserBlockTxBodies()) : Optional.empty();
    BlockSink certGated = new EbFoldingBlockSink(tracker, ebForAnnounceSlot);
    com.zw3rk.bean.node.SyntheticLeiosBlocks.Built announcer =
        com.zw3rk.bean.node.SyntheticLeiosBlocks.v2Block(
            2,
            SLOT + 10,
            new byte[32],
            com.zw3rk.bean.node.SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    certGated.applyBlock(new LedgerPoint(SLOT + 10, announcer.headerHash()), announcer.block());
    assertEquals(
        0,
        tracker.liveDelegatorCount(POOL_HEX),
        "the ANNOUNCING RB itself must not fold the EB (cert-gated, WP7)");
    com.zw3rk.bean.node.SyntheticLeiosBlocks.Built certRb =
        com.zw3rk.bean.node.SyntheticLeiosBlocks.v2Block(
            3,
            SLOT + 21,
            announcer.headerHash(),
            null,
            true,
            com.zw3rk.bean.node.SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    certGated.applyBlock(new LedgerPoint(SLOT + 21, certRb.headerHash()), certRb.block());
    assertEbCertsFolded(tracker);
  }

  @Test
  void noEbTxsLeavesTheFoldRbOnly() {
    // NEGATIVE / behaviour-preserving off the Leios path: with an empty by-slot EB source (leios
    // wire NONE, or an RB anchoring no EB) the decorator delegates the plain 2-arg apply — the RB's
    // pool-reg folds, but no delegation exists, so σ stays 0 and the pool has no delegators. This
    // is
    // the inert case the fix must not disturb (identical before and after).
    LedgerStateTracker tracker = new LedgerStateTracker();
    BlockSink folding = new EbFoldingBlockSink(tracker, (slot, ebHash) -> Optional.empty());
    folding.applyBlock(point(), rankingBlock());
    assertTrue(tracker.isPoolRegistered(POOL_HEX), "the RB's pool registration still folds");
    assertEquals(
        0, tracker.liveDelegatorCount(POOL_HEX), "no EB ⇒ no delegation ⇒ no delegators folded");
    assertEquals(0L, tracker.liveDelegatedStake(POOL_HEX), "no EB ⇒ σ stays 0");
  }
}
