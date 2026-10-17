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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #119: the from-genesis Praos epoch-nonce η engine. A snapshot-less from-genesis producer used to
 * forge with the genesis <em>neutral</em> nonce (its VRF proof over the wrong η ⇒ the network
 * rejects the block). {@link FromGenesisEpochNonce} reconstructs the real network η — η₀ evolved
 * each epoch from the followed blocks' VRF outputs — by folding the local chain.
 *
 * <p>These are <b>synthetic ground truth</b> tests: the VRF outputs are chosen by hand, so the
 * expected epoch nonce is the {@code ⭒}-fold of {@code Nonce.fromVrfOutput(output)} computed
 * directly from the documented Praos rule, and asserted against the value the production fold path
 * (the engine wrapping {@code GenesisVrfReplay}) produces — exercising the epoch tick, the
 * candidate freeze timing, and the genesis seed.
 */
final class FromGenesisEpochNonceTest {

  /** A 64-byte VRF output (OutputVRF is exactly 64 bytes from decoder version 12). */
  private static byte[] vrf64(int b) {
    byte[] a = new byte[64];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }


  // Small synthetic consensus params so the 4k/f freeze window is hand-checkable.
  private static final long EPOCH_LENGTH = 100; // epoch 0 = [0,100), epoch 1 = [100,200)
  private static final long K = 2; // security param
  private static final double F = 0.5; // active-slot coeff ⇒ window = ceil(4k/f) = 16; epoch-0
  // candidate freezes at slot >= 100-16 = 84

  private static final byte[] ETA0 = filled(0xE0); // synthetic η₀ (non-neutral)

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static EpochSchedule epochs() {
    return EpochSchedule.fromGenesis(EPOCH_LENGTH);
  }

  private static FromGenesisEpochNonce engine() {
    return new FromGenesisEpochNonce(ETA0, epochs(), K, F, () -> -1L);
  }

  /** A Dijkstra (arm-8) ranking block with a 10-field Praos header carrying the given fields. */
  private static byte[] dijkstraBlock(long slot, byte[] prevHashOrNull, byte[] vrfOutput) {
    return dijkstraBlock(slot, prevHashOrNull, vrfOutput, false);
  }

  /**
   * As {@link #dijkstraBlock(long, byte[], byte[])}; when {@code announcing}, the {@code
   * header_body} is the 12-field Leios form — the 10 Praos fields plus {@code leios_certified} and
   * a present {@code leios_announcement = [announced_eb, announced_eb_size]} — with the VRF cert
   * still at field 5. 12 is the only extended arity the upstream decoders accept (cardano-ledger
   * {@code Praos/BlockHeader.hs}, ouroboros-consensus-leios {@code Protocol/Praos/Header.hs}).
   */
  private static byte[] dijkstraBlock(
      long slot, byte[] prevHashOrNull, byte[] vrfOutput, boolean announcing) {
    CborWriter hb =
        new CborWriter()
            .writeArrayHeader(2) // header = [header_body, body_signature]
            .writeArrayHeader(announcing ? 12 : 10) // header_body (+ the Leios extension)
            .writeUInt(0) // 0 block_number
            .writeUInt(slot); // 1 slot
    if (prevHashOrNull == null) {
      hb.writeNull(); // 2 prev_hash (genesis successor)
    } else {
      hb.writeBytes(prevHashOrNull); // 2 prev_hash
    }
    hb.writeBytes(fill(32, 0xC0)) // 3 issuer_vkey
        .writeBytes(fill(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(vrfOutput) // 5 vrf_cert = [output(32), proof(80)]
        .writeBytes(fill(80, 0x44))
        .writeUInt(0) // 6 block_body_size
        .writeBytes(fill(32, 0x00)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(fill(32, 0x55)) // 8 operational_cert = [hot, seq, period, sigma]
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(fill(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0); // 9 protocol_version = [major, minor]
    if (announcing) {
      hb.writeBool(false) // 10 leios_certified
          .writeArrayHeader(2) // 11 leios_announcement = [announced_eb, announced_eb_size]
          .writeBytes(fill(32, 0xEB))
          .writeUInt(4096);
    }
    byte[] header = hb.writeBytes(fill(448, 0x77)).toByteArray(); // body_signature (kes)
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7) // header + six body segments
        .writeEncoded(header)
        .writeEncoded(emptyArr) // 0 transaction_bodies
        .writeEncoded(emptyArr) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArr) // 3 invalid_transactions
        .writeNull() // 4 leios_cert
        .writeNull() // 5 peras_cert
        .toByteArray();
  }

  private static void fold(FromGenesisEpochNonce e, long slot, byte[] prevHash, byte[] vrfOutput) {
    byte[] block = dijkstraBlock(slot, prevHash, vrfOutput);
    e.applyBlock(new LedgerPoint(slot, Blake2b.hash256(block)), block);
  }

  /** Fold an EB-announcing RB — a Dijkstra block with the 12-field Leios header_body. */
  private static void foldAnnouncing(
      FromGenesisEpochNonce e, long slot, byte[] prevHash, byte[] vrfOutput) {
    byte[] block = dijkstraBlock(slot, prevHash, vrfOutput, true); // 12-field header_body
    e.applyBlock(new LedgerPoint(slot, Blake2b.hash256(block)), block);
  }

  /** A fetched block carries the BlockFetch tag-24 wrapper {@code #6.24(bstr .cbor block)}. */
  private static byte[] wrapTag24(byte[] block) {
    return new CborWriter().writeCborInCbor(block).toByteArray();
  }

  private static void foldWrapped(
      FromGenesisEpochNonce e, long slot, byte[] prevHash, byte[] vrfOutput) {
    byte[] wrapped = wrapTag24(dijkstraBlock(slot, prevHash, vrfOutput));
    e.applyBlock(new LedgerPoint(slot, Blake2b.hash256(wrapped)), wrapped);
  }

  // The documented Praos rule, by hand: combine ( ⭒ ) and the per-block contribution.
  private static Nonce combine(Nonce a, byte[] vrfOutput) {
    return a.combine(Nonce.fromVrfOutput(vrfOutput));
  }

  private final byte[] outA = vrf64(0x01);
  private final byte[] outB = vrf64(0x02);
  private final byte[] outC = vrf64(0x03);
  private final byte[] outD = vrf64(0x04);

  @Test
  void genesisEpochNonceIsEta0() {
    // POSITIVE: before any block, and within epoch 0, the epoch nonce is η₀ — NOT the neutral nonce
    // the old SeedEpochNonceView served. The genesis epoch + its η are known from the start.
    FromGenesisEpochNonce e = engine();
    assertEquals(0, e.currentEpoch(), "the genesis epoch is known immediately");
    assertArrayEquals(ETA0, e.forEpoch(0), "epoch-0 η is η₀");
    assertFalse(e.forEpoch(0).length == 0, "η₀ is not the neutral nonce");

    fold(e, 10, null, outA); // an epoch-0 block does not change the epoch nonce mid-epoch
    assertEquals(0, e.currentEpoch());
    assertArrayEquals(ETA0, e.forEpoch(0), "η stays η₀ within epoch 0");
  }

  @Test
  void epochOneNonceIsTheFoldedNetworkNonceNotNeutral() {
    // THE FIX (synthetic ground truth): cross into epoch 1 and assert its η equals the
    // hand-computed
    // candidate frozen during epoch 0 — (η₀ ⭒ cA) ⭒ cB — and is neither neutral nor η₀.
    FromGenesisEpochNonce e = engine();
    fold(e, 10, null, outA); // pre-freeze (10+16 < 100)
    fold(e, 50, null, outB); // pre-freeze (50+16 < 100) ⇒ candidate = (η₀⭒cA)⭒cB
    fold(e, 90, null, outC); // POST-freeze (90+16 >= 100) ⇒ folds evolving, NOT the candidate

    // Projected next-epoch η (computed during epoch 0, after the freeze) = candidate ⭒
    // lastEpochBlock
    // = candidate ⭒ NEUTRAL = candidate.
    Nonce expectedEpoch1 = combine(combine(new Nonce(ETA0), outA), outB);
    assertArrayEquals(
        expectedEpoch1.value(),
        e.nextEpochNonce(),
        "the projected epoch-1 η is the frozen candidate, excluding the post-freeze block");

    fold(e, 110, null, outD); // first block of epoch 1 ⇒ tickEpoch
    assertEquals(1, e.currentEpoch(), "the fold has reached epoch 1");
    assertArrayEquals(
        expectedEpoch1.value(),
        e.forEpoch(1),
        "epoch-1 η is the accumulated Praos chain nonce (η₀⭒cA⭒cB) — NOT neutral");
    assertFalse(e.forEpoch(1).length == 0, "epoch-1 η is non-neutral (the bug was a neutral η)");
    assertFalse(
        Arrays.equals(ETA0, e.forEpoch(1)),
        "epoch-1 η has evolved away from η₀ across the boundary");
  }

  @Test
  void tag24WrappedFetchedDijkstraBlocksFold() {
    // LIVE REGRESSION (#119): magic-164's FETCHED blocks are stored with the BlockFetch tag-24
    // wrapper #6.24(...). The first fold path used SegwitBlock.decode, which does NOT strip that
    // wrapper, so ~every fetched Dijkstra block threw "malformed era block" and was skipped — the
    // η stayed at the unevolved η₀. Folding the SAME chain as wrapped (fetched) blocks must now
    // evolve the epoch nonce identically to the bare (forged) form.
    FromGenesisEpochNonce bare = engine();
    fold(bare, 10, null, outA);
    fold(bare, 50, null, outB);
    fold(bare, 90, null, outC);
    fold(bare, 110, null, outD);

    FromGenesisEpochNonce wrapped = engine();
    foldWrapped(wrapped, 10, null, outA);
    foldWrapped(wrapped, 50, null, outB);
    foldWrapped(wrapped, 90, null, outC);
    foldWrapped(wrapped, 110, null, outD);

    assertEquals(
        1, wrapped.currentEpoch(), "tag-24-wrapped blocks fold (not skipped as malformed)");
    assertArrayEquals(
        combine(combine(new Nonce(ETA0), outA), outB).value(),
        wrapped.forEpoch(1),
        "epoch-1 η from wrapped (fetched) blocks is the evolved network nonce");
    assertArrayEquals(
        bare.forEpoch(1),
        wrapped.forEpoch(1),
        "wrapped (fetched) and bare (forged) block forms fold to the identical η");
    assertFalse(
        Arrays.equals(ETA0, wrapped.forEpoch(1)),
        "the wrapped fold evolved η away from η₀ (the bug left it stuck at η₀)");
  }

  @Test
  void ebAnnouncingRbHeaderFoldsLikeNonAnnouncing() {
    // LIVE REGRESSION (#119): a Leios EB-announcing RB appends announcement fields to header_body
    // (>10 fields), which the strict consensus PraosHeader.decode rejected as TPraos-15 — so ~9% of
    // magic-164 blocks (the announcing ones) did not fold and the η missed their VRF contributions.
    // The VRF cert stays at field 5, so an announcing RB must fold IDENTICALLY to a 10-field RB
    // with
    // the same VRF output.
    FromGenesisEpochNonce plain = engine();
    fold(plain, 10, null, outA);
    fold(plain, 50, null, outB);
    fold(plain, 110, null, outD);

    FromGenesisEpochNonce announcing = engine();
    foldAnnouncing(announcing, 10, null, outA); // 12-field header_body, same VRF output
    foldAnnouncing(announcing, 50, null, outB);
    foldAnnouncing(announcing, 110, null, outD);

    assertEquals(
        1, announcing.currentEpoch(), "announcing RBs fold (not rejected as 15-field TPraos)");
    assertArrayEquals(
        combine(combine(new Nonce(ETA0), outA), outB).value(),
        announcing.forEpoch(1),
        "the announcing RB's field-5 VRF output folds into the network nonce");
    assertArrayEquals(
        plain.forEpoch(1),
        announcing.forEpoch(1),
        "EB-announcement header fields do not change the VRF nonce fold");
  }

  @Test
  void candidateFreezeTimingMatters() {
    // The randomness-stabilisation freeze: a block BEFORE the freeze contributes to the next
    // epoch's
    // η; the SAME block placed AFTER the freeze does not. Two chains identical but for block C's
    // slot
    // must yield DIFFERENT epoch-1 nonces.
    FromGenesisEpochNonce preFreeze = engine();
    fold(preFreeze, 10, null, outA);
    fold(preFreeze, 70, null, outC); // 70+16 = 86 < 100 ⇒ pre-freeze, cC IS in the candidate
    fold(preFreeze, 110, null, outD);

    FromGenesisEpochNonce postFreeze = engine();
    fold(postFreeze, 10, null, outA);
    fold(
        postFreeze, 90, null, outC); // 90+16 = 106 >= 100 ⇒ post-freeze, cC is NOT in the candidate
    fold(postFreeze, 110, null, outD);

    assertFalse(
        Arrays.equals(preFreeze.forEpoch(1), postFreeze.forEpoch(1)),
        "moving a block across the freeze boundary changes epoch-1 η");
    assertArrayEquals(
        combine(combine(new Nonce(ETA0), outA), outC).value(),
        preFreeze.forEpoch(1),
        "pre-freeze: epoch-1 η includes cC");
    assertArrayEquals(
        combine(new Nonce(ETA0), outA).value(),
        postFreeze.forEpoch(1),
        "post-freeze: epoch-1 η excludes cC");
  }

  @Test
  void forEpochReturnsNullForAnUnreachedEpoch() {
    // CONTRACT: η is yielded only for the epoch the fold has reached (the producer skips a slot
    // whose
    // epoch the follow has not caught up to, rather than forging a stale-η block).
    FromGenesisEpochNonce e = engine();
    fold(e, 10, null, outA);
    assertEquals(0, e.currentEpoch());
    assertNull(e.forEpoch(1), "epoch 1 not yet reached ⇒ null");
    assertNull(e.forEpoch(5), "a far-future epoch ⇒ null");
  }

  @Test
  void redeliveryIsIdempotent() {
    // NEGATIVE/robustness: the follow re-delivering an already-folded block (catch-up→live overlap)
    // must NOT double-fold its VRF contribution into the evolving nonce.
    FromGenesisEpochNonce e = engine();
    fold(e, 10, null, outA);
    fold(e, 50, null, outB);
    fold(e, 90, null, outC);
    fold(e, 110, null, outD);
    byte[] eta1 = e.forEpoch(1).clone();

    // Re-deliver every block (same slots) — all <= lastFoldedSlot ⇒ skipped.
    fold(e, 10, null, outA);
    fold(e, 50, null, outB);
    fold(e, 90, null, outC);
    assertArrayEquals(eta1, e.forEpoch(1), "re-delivered blocks do not perturb the nonce");
  }

  @Test
  void rebuildFromLocalChainMatchesIncrementalFold(@TempDir Path dir) {
    // The boot rebuild (the nonce twin of #117): a from-genesis node resumes from the durable tip,
    // so it must re-fold the historical VRF contributions off the local chain. Rebuilding from a
    // ChainDb must yield the SAME η as folding the blocks incrementally.
    FromGenesisEpochNonce incremental = engine();
    fold(incremental, 10, null, outA);
    fold(incremental, 50, null, outB);
    fold(incremental, 90, null, outC);
    fold(incremental, 110, null, outD);

    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      addStored(db, 0, 10, dijkstraBlock(10, null, outA));
      addStored(db, 1, 50, dijkstraBlock(50, null, outB));
      addStored(db, 2, 90, dijkstraBlock(90, null, outC));
      addStored(db, 3, 110, dijkstraBlock(110, null, outD));

      FromGenesisEpochNonce rebuilt =
          new FromGenesisEpochNonce(ETA0, epochs(), K, F, () -> db.tip().get().slotNo());
      long folded = rebuilt.rebuild(db);

      assertEquals(4L, folded, "all four local blocks fold into the nonce chain");
      assertEquals(1, rebuilt.currentEpoch());
      assertArrayEquals(
          incremental.forEpoch(1),
          rebuilt.forEpoch(1),
          "the boot rebuild reproduces the incremental fold's epoch-1 η");
      assertEquals(110, rebuilt.networkTipSlot(), "networkTipSlot tracks the live tip supplier");
    }
  }

  @Test
  void emptyChainRebuildsToGenesisEta0(@TempDir Path dir) {
    // A cold from-genesis boot (empty store) folds nothing; the engine still serves the genesis η₀
    // and the live follow builds forward from origin.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      FromGenesisEpochNonce e = engine();
      assertEquals(0L, e.rebuild(db), "an empty store folds nothing");
      assertArrayEquals(ETA0, e.forEpoch(0), "still η₀ at the genesis epoch");
    }
  }

  private static void addStored(ChainDb db, long blockNo, long slot, byte[] body) {
    byte[] hash = Blake2b.hash256(body);
    byte[] prev = blockNo == 0 ? new byte[0] : db.tip().orElseThrow().hash();
    db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {(byte) blockNo}, body));
  }

  @Test
  void rebuildAndHealFromStoreRecordHoleAndVetoEpochWhenSettledBlockIsCorrupt(@TempDir Path dir) {
    ImmutableDb immutable =
        new ImmutableDb(dir.resolve("immutable"), block -> block.blockNo() != 1);
    try (ChainDb db = new ChainDb(immutable, 1)) {
      addStored(db, 0, 10, dijkstraBlock(10, null, outA));
      addStored(db, 1, 50, dijkstraBlock(50, null, outB));
      addStored(db, 2, 90, dijkstraBlock(90, null, outC));
      db.awaitSettled();

      FromGenesisEpochNonce rebuilt =
          new FromGenesisEpochNonce(ETA0, epochs(), K, F, () -> db.tip().orElseThrow().slotNo());
      long folded = rebuilt.rebuild(db);
      assertEquals(1L, folded, "rebuild folds block 0 then stops when block 1 is refused");
      org.junit.jupiter.api.Assertions.assertTrue(
          rebuilt.unfoldedBlocks() > 0,
          "refused settled block during rebuild must record a hole (IF-GENESIS-2)");
      assertNull(
          rebuilt.forEpoch(1),
          "epoch 1 η must be vetoed when block 1 in epoch 0 was refused during rebuild");

      // Trigger healFromStore via a live hole followed by a valid live block in epoch 1:
      // refoldFromStore hits the refused settled block 1, records the hole instead of logging
      // healed, and keeps epoch 1 η vetoed.
      rebuilt.applyBlock(
          new LedgerPoint(95, new byte[32]), new byte[] {(byte) 0x82, 0x07, (byte) 0xf6});
      rebuilt.applyBlock(new LedgerPoint(110, new byte[32]), dijkstraBlock(110, null, outD));
      org.junit.jupiter.api.Assertions.assertTrue(
          rebuilt.unfoldedBlocks() > 0,
          "healFromStore over a refused settled block must leave a recorded hole");
      assertNull(
          rebuilt.forEpoch(1),
          "epoch 1 η must stay vetoed after healFromStore hits a refused settled block");
    }
  }
}
