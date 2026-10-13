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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.node.FromGenesisCertStateReplay;
import com.zw3rk.bean.node.FromGenesisEpochNonce;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #137 — the two from-genesis η/σ correctness defects that starve a snapshot-less
 * (magic-164 Leios) producer of correct consensus state, so it forges on a stale/forked parent and
 * orphans (the deep win-rate driver behind the 90%-adoption goal). Both are pinned by <b>synthetic
 * ground truth</b> (no oracle): the inputs are constructed so the expected η / σ is known by
 * construction — no external oracle.
 *
 * <p><b>Part 1 — the {@code no_eta} boundary-window veto.</b> {@link
 * FromGenesisEpochNonce#forEpoch} is the producer's η source. It served η only for the exact epoch
 * the fold's last block sits in ({@code replay.currentEpoch() == epoch}). But the producer
 * evaluates the <em>wall-clock</em> epoch, which is routinely one ahead of the last folded block's
 * epoch — the "boundary window": bean has crossed into epoch {@code E+1} (in real time, or during a
 * restart's re-catch-up) but has not yet folded a block that lands in it, because magic-164 blocks
 * are sparse ({@code f=0.05}). The epoch-{@code E+1} η is <b>already final</b> there — its
 * candidate froze ⌈4k/f⌉ slots before the boundary — yet {@code forEpoch(E+1)} returned {@code
 * null}, so <em>every</em> early-epoch leader slot was force-vetoed with {@code no_eta} (the
 * dominant 75.9% led-slot outcome on the live producer). The leadership-schedule emitter already
 * looks one epoch ahead via {@code nextEpochNonce()}; the producer's η source did not — that
 * asymmetry is the bug. Fix: {@code forEpoch(cur+1)} serves the frozen {@code nextEpochNonce()}
 * once {@link com.zw3rk.bean.consensus.GenesisVrfReplay#nextEpochNonceFrozen()} is true
 * (before the freeze, and for further-future epochs, it still returns {@code null} — a
 * provisional/unknowable η is never forged with).
 *
 * <p><b>Part 2 — the from-genesis stake under-credit (only 2 of 20 bean pools carry σ).</b> On the
 * live magic-164 producer 18 of 20 registered bean pools read {@code liveStake=0 / delegators=0}:
 * their delegations landed on-chain in the Leios <b>Endorser-Block standalone-transaction</b> wire
 * form ({@code serialize' tx = [body, witness_set, valid, aux]}, a CBOR <em>array</em>), and the
 * from-genesis fold's map-expecting tx-body decoder dropped them ({@code "expected major type 5 but
 * found major type 4"}, silently swallowed by the best-effort catch). The live fold path folds them
 * (#173, {@code LedgerStateTracker.applyTxBody} sniffs array/map); this part pins the from-genesis
 * σ pipeline crediting <b>all N</b> pools by construction in that wire form (not just one), and
 * pins the twin gap on the boot path: {@link FromGenesisCertStateReplay#rebuild} folded RB txs
 * only, so an EB-carried delegation was dropped on a warm restart — now folded through the same
 * EB-aware seam as the live follow.
 */
final class Regression_137_from_genesis_eta_and_stake_credit {

  /** A 64-byte VRF output (OutputVRF is exactly 64 bytes from decoder version 12). */
  private static byte[] vrf64(int b) {
    byte[] a = new byte[64];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }


  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  // ==========================================================================================
  // Part 1 — the no_eta boundary-window veto (FromGenesisEpochNonce.forEpoch)
  // ==========================================================================================

  // Small synthetic consensus params so the ⌈4k/f⌉ freeze window is hand-checkable (as in
  // FromGenesisEpochNonceTest): epoch length 100, k=2, f=0.5 ⇒ window = ceil(4*2/0.5) = 16, so the
  // epoch-0 candidate freezes at slot >= 100-16 = 84.
  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5;
  private static final byte[] ETA0 = filled(32, 0xE0); // synthetic η₀ (non-neutral)

  private final byte[] outA = vrf64(0x01);
  private final byte[] outB = vrf64(0x02);

  private static FromGenesisEpochNonce nonceEngine() {
    return new FromGenesisEpochNonce(
        ETA0, EpochSchedule.fromGenesis(EPOCH_LENGTH), K, F, () -> -1L);
  }

  /**
   * A Dijkstra (arm-8) ranking block with a 10-field Praos header carrying the given VRF output.
   */
  private static byte[] rbWithVrf(long slot, byte[] prevHashOrNull, byte[] vrfOutput) {
    CborWriter hb =
        new CborWriter()
            .writeArrayHeader(2) // header = [header_body, body_signature]
            .writeArrayHeader(10) // header_body
            .writeUInt(0) // 0 block_number
            .writeUInt(slot); // 1 slot
    if (prevHashOrNull == null) {
      hb.writeNull(); // 2 prev_hash (genesis successor)
    } else {
      hb.writeBytes(prevHashOrNull);
    }
    hb.writeBytes(filled(32, 0xC0)) // 3 issuer_vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(vrfOutput) // 5 vrf_cert = [output(32), proof(80)]
        .writeBytes(filled(80, 0x44))
        .writeUInt(0) // 6 block_body_size
        .writeBytes(filled(32, 0x00)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55)) // 8 operational_cert
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0); // 9 protocol_version
    byte[] header = hb.writeBytes(filled(448, 0x77)).toByteArray();
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7)
        .writeEncoded(header)
        .writeEncoded(emptyArr) // 0 transaction_bodies
        .writeEncoded(emptyArr) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArr) // 3 invalid_transactions
        .writeNull() // 4 leios_cert
        .writeNull() // 5 peras_cert
        .toByteArray();
  }

  private static void fold(FromGenesisEpochNonce e, long slot, byte[] vrfOutput) {
    byte[] block = rbWithVrf(slot, null, vrfOutput);
    e.applyBlock(new LedgerPoint(slot, Blake2b.hash256(block)), block);
  }

  private static Nonce combine(Nonce a, byte[] vrfOutput) {
    return a.combine(Nonce.fromVrfOutput(vrfOutput));
  }

  @Test
  void frozenNextEpochEtaIsServedInTheBoundaryWindowInsteadOfNoEta() {
    // THE no_eta FIX (synthetic ground truth). Fold two pre-freeze epoch-0 blocks (10, 50) and one
    // POST-freeze epoch-0 block (90 ⇒ 90+16 >= 100), so the candidate that seeds epoch 1 is FROZEN
    // at (η₀ ⭒ cA) ⭒ cB. NO epoch-1 block has been folded yet, so the fold's currentEpoch is still
    // 0 — exactly the boundary window the wall-clock producer hits when it crosses into epoch 1.
    FromGenesisEpochNonce e = nonceEngine();
    fold(e, 10, outA); // pre-freeze  (10+16 < 100)
    fold(e, 50, outB); // pre-freeze  (50+16 < 100) ⇒ candidate = (η₀⭒cA)⭒cB
    fold(e, 90, outA); // post-freeze (90+16 >= 100) ⇒ freezes the candidate; NOT in it

    assertEquals(0, e.currentEpoch(), "no epoch-1 block folded yet: the fold is still in epoch 0");

    byte[] expectedEpoch1 = combine(combine(new Nonce(ETA0), outA), outB).value();

    // BEFORE the fix: forEpoch(1) == null while currentEpoch == 0 ⇒ the producer force-vetoes every
    // epoch-1 leader slot with no_eta. AFTER: the already-frozen next-epoch η is served, so the
    // producer can forge its early-epoch slots — and it equals the hand-computed frozen candidate.
    byte[] eta1 = e.forEpoch(1);
    assertNotNull(
        eta1,
        "the frozen next-epoch η must be served in the boundary window (not no_eta) — #137 fix");
    assertArrayEquals(
        expectedEpoch1,
        eta1,
        "the boundary-window η equals the frozen candidate (η₀⭒cA)⭒cB, by construction");
    assertFalse(eta1.length == 0, "the served η is non-neutral");

    // The current epoch's η is unaffected, and the served next-epoch η matches nextEpochNonce().
    assertArrayEquals(ETA0, e.forEpoch(0), "epoch-0 η stays η₀ mid-epoch");
    assertArrayEquals(
        e.nextEpochNonce(), eta1, "forEpoch(cur+1) is exactly the emitter's nextEpochNonce()");
  }

  @Test
  void beforeTheFreezeTheNextEpochEtaIsWithheld() {
    // NEGATIVE (safety): before the randomness-stabilisation freeze the next-epoch candidate is
    // still EVOLVING (provisional). Serving it would let the producer forge with an η the network
    // will not agree on. With only a single early epoch-0 block folded (slot 10, well before the
    // freeze at 84) forEpoch(1) MUST stay null — the fix must not leak a not-yet-frozen η.
    FromGenesisEpochNonce e = nonceEngine();
    fold(e, 10, outA); // pre-freeze only ⇒ candidate not frozen
    assertEquals(0, e.currentEpoch());
    assertNull(e.forEpoch(1), "an unfrozen next-epoch η must be withheld (still provisional)");
    assertNull(e.forEpoch(2), "a two-epochs-ahead η is unknowable ⇒ null");
  }

  @Test
  void servedBoundaryEtaMatchesTheEtaAfterTheEpochActuallyTicks() {
    // The served boundary-window η must be byte-identical to the η the fold yields once an epoch-1
    // block finally arrives and ticks currentEpoch to 1 — i.e. serving it early changes only WHEN
    // the producer can forge, never WHICH η it forges with.
    FromGenesisEpochNonce early = nonceEngine();
    fold(early, 10, outA);
    fold(early, 50, outB);
    fold(early, 90, outA); // candidate frozen; still in epoch 0
    byte[] servedEarly = early.forEpoch(1);

    fold(early, 110, outB); // first epoch-1 block ⇒ tickEpoch, currentEpoch -> 1
    assertEquals(1, early.currentEpoch());
    assertArrayEquals(
        servedEarly,
        early.forEpoch(1),
        "the boundary-window η equals the post-tick epoch-1 η (early service is η-invariant)");
  }

  // ==========================================================================================
  // Part 2 — the from-genesis stake under-credit (EB standalone-tx delegations, N pools)
  // ==========================================================================================

  /**
   * transaction_body { 0: inputs, 1: [], 2: 0, 4: certs [ (2, [0, staker], poolId) ] } — a stake
   * delegation.
   */
  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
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
   * transaction_body { 0: inputs, 1: [], 2: 0, 4: certs [ (3, op, vrf, …) ] } — a pool
   * registration.
   */
  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3) // pool_registration
        .writeBytes(poolId)
        .writeBytes(vrf)
        .writeUInt(0) // pledge
        .writeUInt(0) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1) // margin 0/1
        .writeBytes(filled(29, 0xE0)) // reward_account
        .writeArrayHeader(0) // owners
        .writeArrayHeader(0) // relays
        .writeNull() // metadata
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
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(0) // fee
        .toByteArray();
  }

  /** The Leios EB standalone-transaction wire form {@code [body, witness_set, valid, aux]}. */
  private static byte[] standaloneTx(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0) // witness_set
        .writeBool(true) // is_valid
        .writeNull() // auxiliary_data
        .toByteArray();
  }

  /** A Dijkstra (arm-8) ranking block wrapping the given RB tx bodies (bare-body maps). */
  private static byte[] dijkstraBlock(long slot, byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1)
            .writeUInt(slot)
            .writeNull()
            .writeBytes(filled(32, 0xC0))
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33))
            .writeBytes(filled(80, 0x44))
            .writeUInt(0)
            .writeBytes(filled(32, 0x00))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(filled(448, 0x77))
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
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(7)
        .writeEncoded(header)
        .writeEncoded(txSeg.toByteArray())
        .writeEncoded(witSeg.toByteArray())
        .writeEncoded(emptyMap)
        .writeEncoded(emptyArr)
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  // N distinct pools, each delegated a distinct known stake by a distinct credential — so σ is
  // known
  // by construction (like SyntheticLeiosSigmaExactnessTest, but folded from EB standalone-txs).
  private static final int N_POOLS = 5;

  private static byte[] poolId(int i) {
    return filled(28, 0xA0 + i);
  }

  private static byte[] vrfKey(int i) {
    return filled(32, 0xB0 + i);
  }

  private static byte[] cred(int i) {
    return filled(28, 0x50 + i);
  }

  private static long stakeOf(int i) {
    return 1_000_000L * (i + 1); // distinct per pool: 1M, 2M, 3M, 4M, 5M
  }

  private static void assertAllNPoolsCredited(LedgerStateTracker tracker) {
    long summedActive = 0;
    for (int i = 0; i < N_POOLS; i++) {
      String poolHex = HEX.formatHex(poolId(i));
      assertTrue(tracker.isPoolRegistered(poolHex), "pool " + i + " registered");
      assertEquals(1, tracker.liveDelegatorCount(poolHex), "pool " + i + " has its 1 delegator");
      // σ numerator by construction: each pool carries EXACTLY its own delegated stake — no pool's
      // stake leaked into another, and none was dropped (the 18-of-20 bug was liveStake=0 here).
      assertEquals(
          stakeOf(i),
          tracker.liveDelegatedStake(poolHex),
          "pool " + i + " live σ stake = its delegated funds, by construction");
      assertEquals(
          Optional.of(poolHex),
          tracker.ledgerState().delegatedPool(Credential.keyHash(cred(i))),
          "credential " + i + " delegates to pool " + i);
      summedActive += tracker.liveDelegatedStake(poolHex);
    }
    long expectedTotal = 0;
    for (int i = 0; i < N_POOLS; i++) {
      expectedTotal += stakeOf(i);
    }
    // Exactly N delegations and N registered pools — no spurious delegation, and the total active
    // stake (σ denominator) is the sum of all N distinct delegated stakes, by construction.
    assertEquals(N_POOLS, tracker.ledgerState().delegationCount(), "exactly N delegations folded");
    assertEquals(
        N_POOLS, tracker.ledgerState().registeredPoolCount(), "exactly N pools registered");
    assertEquals(
        expectedTotal, summedActive, "total active stake = Σ all N distinct delegated stakes");
  }

  @Test
  void liveFoldCreditsAllNPoolsFromEbStandaloneTxDelegations() {
    // THE stake-credit FIX, N-pool synthetic ground truth. The RB registers all N pools; the
    // anchored EB carries, as STANDALONE Conway transactions (CBOR arrays — the magic-164 wire
    // form), each pool's funding output + delegation. Before #173 the array-shaped EB txs threw
    // "expected major type 5 but found major type 4" and were silently swallowed ⇒ every pool but
    // an RB-carried few read σ=0 (the live 18-of-20 drop). All N must now be credited exactly.
    LedgerStateTracker tracker = new LedgerStateTracker();
    byte[][] regBodies = new byte[N_POOLS][];
    java.util.List<byte[]> ebTxs = new java.util.ArrayList<>();
    for (int i = 0; i < N_POOLS; i++) {
      regBodies[i] = poolRegBody(poolId(i), vrfKey(i));
      ebTxs.add(standaloneTx(bodyWithOutput(baseAddress(0x50 + i), stakeOf(i))));
      ebTxs.add(standaloneTx(delegationBody(cred(i), poolId(i))));
    }
    tracker.applyBlock(
        new LedgerPoint(100L, filled(32, 0xB0)), dijkstraBlock(100L, regBodies), ebTxs);
    assertAllNPoolsCredited(tracker);
  }

  @Test
  void bootRebuildCreditsAllNPoolsFromEbCarriedDelegations(@TempDir Path dir) {
    // THE from-genesis BOOT-REBUILD twin (the residue #167/#173 left on the boot path). A warm
    // from-genesis restart resumes the durable UTxO overlay FROM THE TIP, so it re-folds the
    // historical chain via FromGenesisCertStateReplay.rebuild to rebuild CertState/σ. That rebuild
    // folded RB txs ONLY (the 2-arg applyBlock) — so an EB-carried delegation was dropped and the
    // pool read σ=0 after every restart. RED before the fix (delegators=0 for the EB-delegated
    // pools); GREEN once the rebuild is EB-aware (folds the anchored EB txs via the same seam the
    // live follow uses). The EBs are provided by the by-slot resolver, exactly like the live path.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      byte[][] regBodies = new byte[N_POOLS][];
      java.util.List<byte[]> ebTxs = new java.util.ArrayList<>();
      for (int i = 0; i < N_POOLS; i++) {
        regBodies[i] = poolRegBody(poolId(i), vrfKey(i));
        ebTxs.add(standaloneTx(bodyWithOutput(baseAddress(0x50 + i), stakeOf(i))));
        ebTxs.add(standaloneTx(delegationBody(cred(i), poolId(i))));
      }
      long slot = 100L;
      byte[] rb = dijkstraBlock(slot, regBodies);
      byte[] hash = Blake2b.hash256(rb);
      db.addBlock(new ChainDb.Block(0, slot, hash, new byte[0], new byte[] {0}, rb));
      // WP7 (cert-gated): the EB delegations enter the state only via an ANNOUNCING RB whose
      // direct child CERTIFIES — append that pair, keyed by the announcer's slot.
      long announceSlot = 200L;
      var announcer =
          com.zw3rk.bean.node.SyntheticLeiosBlocks.v2Block(
              1,
              announceSlot,
              hash,
              com.zw3rk.bean.node.SyntheticLeiosBlocks.announcement(new byte[32], 1082),
              false,
              null,
              java.util.List.of());
      db.addBlock(
          new ChainDb.Block(
              1, announceSlot, announcer.headerHash(), hash, new byte[] {1}, announcer.block()));
      var certRb =
          com.zw3rk.bean.node.SyntheticLeiosBlocks.v2Block(
              2,
              300L,
              announcer.headerHash(),
              null,
              true,
              com.zw3rk.bean.node.SyntheticLeiosBlocks.wellFormedCertificate(),
              java.util.List.of());
      db.addBlock(
          new ChainDb.Block(
              2,
              300L,
              certRb.headerHash(),
              announcer.headerHash(),
              new byte[] {2},
              certRb.block()));

      LedgerStateTracker tracker = new LedgerStateTracker();
      // EB-aware boot rebuild: the announced EB tx bodies (keyed by the ANNOUNCER's slot) fold at
      // the CERT block, mirroring the cert-gated EbFoldingBlockSink on the live follow.
      long folded =
          FromGenesisCertStateReplay.rebuild(
              db,
              tracker,
              (s, ebHash) -> s == announceSlot ? Optional.of(ebTxs) : Optional.empty());
      assertEquals(3L, folded, "reg RB + announcer + cert block are folded");
      assertAllNPoolsCredited(tracker);
    }
  }

  @Test
  void bootRebuildWithoutEbSourceStaysRbOnly(@TempDir Path dir) {
    // NEGATIVE / behaviour-preserving: with no EB source (a non-Leios net, or EB bodies not
    // available at boot) the rebuild folds RB txs only — exactly the pre-#137 2-arg behaviour. The
    // pools register (RB-carried) but carry no EB-delegated stake. This is the inert path the fix
    // must not disturb — and the honest production caveat: crediting HISTORICAL EB delegations on a
    // warm restart still needs EB-body persistence (the #167 larger item); a cold sync folds them
    // live (#173).
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      byte[][] regBodies = new byte[N_POOLS][];
      for (int i = 0; i < N_POOLS; i++) {
        regBodies[i] = poolRegBody(poolId(i), vrfKey(i));
      }
      byte[] rb = dijkstraBlock(100L, regBodies);
      db.addBlock(new ChainDb.Block(0, 100L, Blake2b.hash256(rb), new byte[0], new byte[] {0}, rb));

      LedgerStateTracker tracker = new LedgerStateTracker();
      long folded = FromGenesisCertStateReplay.rebuild(db, tracker); // 2-arg: RB-only
      assertEquals(1L, folded);
      for (int i = 0; i < N_POOLS; i++) {
        String poolHex = HEX.formatHex(poolId(i));
        assertTrue(tracker.isPoolRegistered(poolHex), "pool " + i + " still registers from the RB");
        assertEquals(
            0,
            tracker.liveDelegatorCount(poolHex),
            "no EB source ⇒ no delegation folded (RB-only)");
      }
    }
  }
}
