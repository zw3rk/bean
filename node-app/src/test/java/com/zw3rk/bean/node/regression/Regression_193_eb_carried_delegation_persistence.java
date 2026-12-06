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
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.node.FromGenesisCertStateReplay;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression #193 (RCA #189) — an Endorser-Block-carried stake delegation must survive a
 * from-genesis <b>restart</b>, credited by the boot CertState re-fold.
 *
 * <p><b>The bug.</b> On a Linear-Leios net (magic-164) most stake / pool / delegation certs are
 * confirmed inside an <em>Endorser Block</em>, not a ranking block. bean's from-genesis boot
 * re-fold ({@link FromGenesisCertStateReplay}) rebuilds the CertState / delegation map from the
 * local {@link ChainDb} — which stores <em>only ranking blocks</em>. The EB tx bodies lived only in
 * memory, so every restart dropped all EB-carried delegations → pools read {@code delegators=0 /
 * liveStake=0} → σ=0 → the node would not VRF-elect them → ~45% of forging capacity
 * non-deterministically disabled between restarts.
 *
 * <p><b>The fix.</b> An {@link EbTxStore} sidecar persists each adopted RB's EB tx bodies keyed by
 * the RB slot; the boot re-fold reads them back via the 3-arg {@code rebuild(chainDb, tracker,
 * ebTxsForSlot)} overload and folds the EB-carried certs too.
 *
 * <p>This test replays exactly that shape: a ranking block that <em>registers</em> the pool and
 * <em>funds</em> the delegator (so the pool exists and the stake credential holds 100 in both
 * paths), while the {@code stake_delegation} cert lives only in an Endorser Block. The EB tx body
 * is persisted to a real {@link EbTxStore}, the store is <b>reopened</b> (a simulated restart),
 * and:
 *
 * <ul>
 *   <li>the historical 2-arg <b>RB-only</b> re-fold DROPS the delegation ({@code delegators=0},
 *       σ-numerator {@code 0}) — the #189 bug; and
 *   <li>the 3-arg re-fold backed by the reopened sidecar CREDITS it ({@code delegators=1},
 *       σ-numerator {@code 100}) — the durable acceptance predicate ("a persisted-EB delegation
 *       survives a restart").
 * </ul>
 */
final class Regression_193_eb_carried_delegation_persistence {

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

  /** A body with no certificates (a "tip" block the resuming follow would re-apply). */
  private static byte[] plainBody() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  /**
   * A Dijkstra (Leios) ranking block — HFC block arm 8 — wrapping the given raw tx bodies (mirrors
   * {@code FromGenesisCertStateReplayTest#dijkstraBlock}). Its four Conway body segments carry the
   * RB txs; the two Leios {@code StrictMaybe} cert segments are null.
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

  private static ChainDb open(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
  }

  /** Store the bare Dijkstra raw block as the block body (exactly what the follow stores). */
  private static void addStored(ChainDb db, long blockNo, byte[] body) {
    byte[] hash = Blake2b.hash256(body);
    byte[] prev = blockNo == 0 ? new byte[0] : db.tip().orElseThrow().hash();
    long slot = 100L * (blockNo + 1); // strictly increasing — matches the boot re-fold's b.slotNo()
    db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {(byte) blockNo}, body));
  }

  @Test
  void ebCarriedDelegationSurvivesRestartViaSidecar(@TempDir Path dir) {
    byte[] poolId = filled(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);
    byte[] cred = filled(28, 0x55); // the stake credential embedded in baseAddress(0x55)
    long rbSlot = 100L; // block 0's stored slot (== the announce slot the EB is keyed by)

    // The local chain the boot re-fold replays: a ranking block that REGISTERS the pool and FUNDS
    // the delegator (both RB-carried), then a later plain "tip" block. The delegation is NOT in any
    // ranking block — it lives only in the Endorser Block anchored at block 0's slot.
    try (ChainDb db = open(dir.resolve("chain"))) {
      addStored(
          db,
          0,
          dijkstraBlock(
              rbSlot,
              filled(32, 0xC0),
              poolRegBody(poolId, filled(32, 0x01)), // register P (VRF-electable)
              bodyWithOutput(baseAddress(0x55), 100L))); // fund credential C with 100
      // WP7 (cert-gated): the delegation folds only via an ANNOUNCING RB (slot 200) whose direct
      // child CERTIFIES (slot 300); the sidecar is keyed by the ANNOUNCER's slot.
      long announceSlot = 200L;
      var announcer =
          com.zw3rk.bean.node.SyntheticLeiosBlocks.v2Block(
              1,
              announceSlot,
              db.tip().orElseThrow().hash(),
              com.zw3rk.bean.node.SyntheticLeiosBlocks.announcement(new byte[32], 1082),
              false,
              null,
              List.of());
      db.addBlock(
          new ChainDb.Block(
              1,
              announceSlot,
              announcer.headerHash(),
              db.tip().orElseThrow().hash(),
              new byte[] {1},
              announcer.block()));
      var certRb =
          com.zw3rk.bean.node.SyntheticLeiosBlocks.v2Block(
              2,
              300L,
              announcer.headerHash(),
              null,
              true,
              com.zw3rk.bean.node.SyntheticLeiosBlocks.wellFormedCertificate(),
              List.of());
      db.addBlock(
          new ChainDb.Block(
              2,
              300L,
              certRb.headerHash(),
              announcer.headerHash(),
              new byte[] {2},
              certRb.block()));

      Path sidecarDir = dir.resolve("eb-txs");
      // Run 1: the live fold persists the announced EB's tx bodies (the delegation) to the
      // sidecar, keyed by the EB's (announce slot, hash) — what the FullNodeMain write-through
      // does. The announcing header above announces the all-zero EB hash.
      try (EbTxStore live = new EbTxStore(sidecarDir)) {
        live.put(announceSlot, new byte[32], List.of(delegationBody(cred, poolId)));
      }

      // --- The bug: the 2-arg RB-only boot re-fold DROPS the EB-carried delegation ---------------
      LedgerStateTracker rbOnly = new LedgerStateTracker();
      // CN26 (OWNER 2026-12-06): the RB-only replay resolves no closure, so the cert block is HELD
      // (the replay stops there) rather than applied body-only; the state is what the RB left.
      org.junit.jupiter.api.Assertions.assertThrows(
          com.zw3rk.bean.node.leios.LeiosClosureNotHeldException.class,
          () -> FromGenesisCertStateReplay.rebuild(db, rbOnly));
      assertTrue(rbOnly.isPoolRegistered(poolHex), "the RB-carried pool registration is folded");
      assertEquals(
          0,
          rbOnly.ledgerState().liveDelegatorCount(poolHex),
          "RB-only re-fold sees NO delegator — the EB-carried delegation is dropped (#189 bug)");
      assertEquals(
          0L,
          rbOnly.liveDelegatedStake(poolHex),
          "RB-only re-fold credits σ=0 for the pool — the from-genesis forging-capacity gap");

      // --- The fix: reopen the sidecar (a restart) and re-fold EB-aware → the delegation is
      // credited
      try (EbTxStore reopened = new EbTxStore(sidecarDir)) {
        assertEquals(1L, reopened.size(), "the persisted EB tx bodies survived the restart");
        LedgerStateTracker ebAware = new LedgerStateTracker();
        FromGenesisCertStateReplay.rebuild(db, ebAware, reopened::get);

        assertTrue(ebAware.isPoolRegistered(poolHex), "the pool is still registered");
        assertEquals(
            Optional.of(poolHex),
            ebAware.ledgerState().delegatedPool(Credential.keyHash(cred)),
            "the EB-carried delegation is rebuilt from the persisted sidecar");
        assertEquals(
            1,
            ebAware.ledgerState().liveDelegatorCount(poolHex),
            "the pool now has its delegator back after the restart");
        assertEquals(
            100L,
            ebAware.liveDelegatedStake(poolHex),
            "the funded+delegated stake (σ numerator) is credited — capacity restored"
                + " deterministically");
      }
    }
  }
}
