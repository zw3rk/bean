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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>The settled seed checkpoint's STATE must correspond to its own POINT</b> — the P4a production
 * regression (bundle {@code cardano-bean-a1df15c5a} on the live magic-164 producer, rolled back
 * to {@code efdb9be7b}).
 *
 * <p>P4a made the snapshot-less from-genesis follow seed its per-peer {@link PeerHeaderValidator}s
 * from a {@link PraosNonceCheckpoint} built by {@link SettledNonceCheckpointer}. In production that
 * checkpoint came out <em>internally inconsistent</em> — the live log line reads
 *
 * <pre>
 * 🌐 from-genesis multi-peer: seeding per-peer Praos validators from the SETTLED
 *    checkpoint at slot 2666222 (epoch 3, 4 op-cert counters)
 * </pre>
 *
 * <p>but with magic-164's 86 400-slot epochs, slot 2 666 222 is in <b>epoch 30</b>. The state was
 * 27 epochs behind the point it was written at, so every validator seeded from it evolved η off a
 * stale base, and every peer's next header was rejected:
 *
 * <pre>
 * [violation] issuer:e96bc034… type=HEADER_CRYPTO
 *     detail=header slot 2717381 failed KES/VRF/op-cert crypto chain
 * </pre>
 *
 * <p>The tip froze for 12 minutes with zero adoption until the rollback.
 *
 * <p><b>Root cause.</b> {@link SettledNonceCheckpointer#advance} advances its cursor
 * (hash/slot/block number) over <em>every</em> settled block but only folds a block into the
 * running Praos state when {@code BlockHeader.isConway()} — a gate written for #78's Conway-only
 * snapshot path (23f5d5f8e) and never widened when {@link PeerHeaderValidator} moved to {@code
 * isParsed()} (Conway <em>and</em> Dijkstra, #110). magic-164 is a Dijkstra/pv-12 chain with a
 * short Conway prefix, so the fold silently stopped at the hard fork while the cursor ran on to the
 * settled tip. That breaks the class's own documented contract — "the evolved η is byte-identical
 * to what the per-peer follow validators compute" — and {@code PeerHeaderValidator} assumes its
 * state corresponds <em>exactly</em> to its seed point ({@code lode/plan/leios-fork-recovery.md}
 * §P4).
 *
 * <p>{@link Regression_from_genesis_seed_settled_checkpoint} stayed green through all of this
 * because its fixture chain is Conway-only — it never exercises the era the production node
 * actually runs.
 *
 * <p>Synthetic ground truth, no oracle: a real {@link ChainDb} over real CBOR headers
 * on a 10-slot epoch schedule that hard-forks Conway→Dijkstra mid-chain and then crosses two more
 * epoch boundaries, compared against a contiguous fold through the same {@link PeerHeaderValidator}
 * the follow path uses.
 */
final class Regression_seed_checkpoint_state_matches_its_point {

  private static final byte[] ISSUER_A = filled(32, 0xA0);
  private static final byte[] ISSUER_B = filled(32, 0xA1);

  /** Block 0's prev-hash. From genesis there is NO seed point below it. */
  private static final byte[] GENESIS_PREV = filled(32, 0x00);

  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final long STABILITY_WINDOW = 2L;

  /** Epochs 0…4, two blocks each. Boundaries at 10, 20, 30, 40. */
  private static final long[] SLOTS = {5, 7, 15, 17, 25, 27, 35, 37, 45, 47};

  /**
   * The Conway→Dijkstra hard fork: blocks 0–3 are Conway (epochs 0–1), blocks 4–9 are Dijkstra
   * (epochs 2–4) — the shape of the live magic-164 chain, whose Conway prefix ends in epoch 3.
   */
  private static final int FIRST_DIJKSTRA_BLOCK = 4;

  /**
   * The volatile window: the last {@code k} blocks never settle, so the resume tip is above them.
   */
  private static final int K = 2;

  /** The header the network serves next — the one production rejected 100% of the time. */
  private static final long NEXT_SLOT = 55; // epoch 5

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bare(
      long blockNo, long slot, byte[] prevHash, int vrf, byte[] issuer, long ocertCounter) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(issuer)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrf))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(filled(32, 0xEE))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(ocertCounter)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  /** An {@code ns8}-wrapped header in {@code era} — {@code [eraIndex, header]}. */
  private static byte[] hdr(
      int era, long blockNo, long slot, byte[] prevHash, int vrf, byte[] issuer, long ocert) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(era)
        .writeEncoded(bare(blockNo, slot, prevHash, vrf, issuer, ocert))
        .toByteArray();
  }

  private static int eraOf(int blockNo) {
    return blockNo < FIRST_DIJKSTRA_BLOCK ? BlockHeader.CONWAY_ERA : BlockHeader.DIJKSTRA_ERA;
  }

  private static byte[] issuerOf(int blockNo) {
    return (blockNo % 2 == 0) ? ISSUER_A : ISSUER_B;
  }

  /** A genesis-rooted chain that hard-forks Conway→Dijkstra, with rising op-cert counters. */
  private static List<byte[]> fillFromGenesis(ChainDb db) {
    List<byte[]> ns8s = new ArrayList<>();
    byte[] prev = GENESIS_PREV;
    for (int i = 0; i < SLOTS.length; i++) {
      byte[] ns8 = hdr(eraOf(i), i, SLOTS[i], prev, 0x30 + i, issuerOf(i), i / 2);
      BlockHeader h = BlockHeader.decode(ns8);
      assertTrue(
          db.addBlock(new ChainDb.Block(i, SLOTS[i], h.headerHash(), prev, ns8, new byte[] {0x01})),
          "block " + i + " appended");
      ns8s.add(ns8);
      prev = h.headerHash();
    }
    db.awaitSettled();
    return ns8s;
  }

  /** The genesis Praos nonce state (η₀ in every slot — the from-genesis producer's seed). */
  private static PraosNonces genesisNonces() {
    Nonce eta0 = new Nonce(filled(32, 0x01));
    return new PraosNonces(eta0, eta0, eta0, eta0, eta0);
  }

  /** A validator seeded at genesis with the given crypto chain — the follow path's fold engine. */
  private static PeerHeaderValidator folder(
      PraosNonces nonces, long epoch, Map<String, Long> ocert, PeerHeaderValidator.HeaderCrypto c) {
    return new PeerHeaderValidator(
        nonces,
        epoch,
        ocert,
        -1L,
        Map.<String, PoolDistribution.PoolStake>of(),
        TEN_SLOT_EPOCHS,
        STABILITY_WINDOW,
        c,
        2160);
  }

  private static List<BlockHeader> decodeAll(List<byte[]> ns8s, int from, int toExclusive) {
    List<BlockHeader> hs = new ArrayList<>();
    for (int i = from; i < toExclusive; i++) {
      hs.add(BlockHeader.decode(ns8s.get(i)));
    }
    return hs;
  }

  /**
   * The invariant P4a's seed depends on: the checkpoint's η/epoch/op-cert state is the state <em>at
   * the block it names</em>. Red before the fix — the fold stops at the last Conway block (epoch 1)
   * while the cursor runs on to the settled tip (epoch 3), exactly as production wrote "slot
   * 2666222 (epoch 3)" for a slot that is in epoch 30.
   */
  @Test
  void theSettledCheckpointsStateIsTheStateAtItsOwnPoint(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K)) {
      List<byte[]> ns8s = fillFromGenesis(db);
      Path file = dir.resolve("praos-nonce");

      SettledNonceCheckpointer.fromGenesis(genesisNonces(), TEN_SLOT_EPOCHS, STABILITY_WINDOW, file)
          .advance(db);

      PraosNonceCheckpoint written =
          PraosNonceCheckpoint.readFrom(file)
              .orElseThrow(() -> new AssertionError("no settled checkpoint was written"));

      long settledTipSlot = db.settledTip().orElseThrow().slotNo();
      assertEquals(settledTipSlot, written.slot(), "the checkpoint is AT the settled tip");
      assertTrue(
          TEN_SLOT_EPOCHS.epochOf(settledTipSlot) >= 2,
          "the fixture settles past the Conway→Dijkstra fork, as magic-164 does");

      // Ground truth: a contiguous fold of exactly the settled headers, through the SAME engine the
      // per-peer follow validators use — which folds Conway AND Dijkstra (isParsed, #110).
      int settledCount = 0;
      for (long s : SLOTS) {
        if (s <= settledTipSlot) {
          settledCount++;
        }
      }
      PeerHeaderValidator reference =
          folder(genesisNonces(), 0L, new HashMap<>(), (raw, eta, sigma, lead, vrfHash) -> true);
      reference.fastForwardThrough(decodeAll(ns8s, 0, settledCount));

      assertEquals(
          TEN_SLOT_EPOCHS.epochOf(written.slot()),
          written.epoch(),
          "the checkpoint's epoch must be the epoch of the block it names — production wrote"
              + " 'slot 2666222 (epoch 3)' for a slot in epoch 30, and every validator seeded"
              + " from it then evolved η off a 27-epoch-stale base");
      assertEquals(reference.currentEpoch(), written.epoch(), "…which is the contiguous fold's");
      assertArrayEquals(
          reference.epochNonce(),
          written.nonces().epoch().value(),
          "η at the checkpoint equals a contiguous genesis→settled-tip fold across the"
              + " Conway→Dijkstra hard fork (the fold must not stop at the fork)");
      assertEquals(
          reference.opcertCountersSnapshot(),
          written.opcertCounters(),
          "…and so does the op-cert baseline — Dijkstra issuers must be in it");
    }
  }

  /**
   * End-to-end reproduction of the outage: seed from the settled checkpoint, fast-forward the
   * volatile window to the resume tip exactly as {@code MultiPeerFollower.fastForwardToAnchor}
   * does, then validate the header the network serves next. Red before the fix — the resumed
   * validator hands the crypto chain a wrong η and records {@code HEADER_CRYPTO}.
   */
  @Test
  void aResumedValidatorAcceptsTheNextHeaderTheNetworkServes(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K)) {
      List<byte[]> ns8s = fillFromGenesis(db);
      Path file = dir.resolve("praos-nonce");
      SettledNonceCheckpointer.fromGenesis(genesisNonces(), TEN_SLOT_EPOCHS, STABILITY_WINDOW, file)
          .advance(db);
      PraosNonceCheckpoint ck =
          PraosNonceCheckpoint.readFrom(file)
              .orElseThrow(() -> new AssertionError("no settled checkpoint was written"));

      byte[] tipHash = BlockHeader.decode(ns8s.get(SLOTS.length - 1)).headerHash();
      byte[] nextNs8 =
          hdr(BlockHeader.DIJKSTRA_ERA, SLOTS.length, NEXT_SLOT, tipHash, 0x5A, ISSUER_A, 4);
      BlockHeader next = BlockHeader.decode(nextNs8);

      // The oracle: one uninterrupted genesis→tip fold, then the same verify() call. Its crypto
      // chain records the epoch nonce it is handed — that is the η the network's header must be
      // checked against.
      byte[][] expectedEta = new byte[1][];
      PeerHeaderValidator oracle =
          folder(
              genesisNonces(),
              0L,
              new HashMap<>(),
              (raw, eta, sigma, lead, vrfHash) -> {
                expectedEta[0] = eta.clone();
                return true;
              });
      oracle.fastForwardThrough(decodeAll(ns8s, 0, SLOTS.length));
      assertTrue(oracle.verify(next), "the oracle admits the next header");
      assertFalse(expectedEta[0] == null, "the oracle's crypto chain saw an epoch nonce");

      // The resume, as FullNodeMain + MultiPeerFollower perform it: seed from the checkpoint, then
      // fold only the blocks ABOVE the seed point (the volatile window) up to the resume tip.
      List<BlockHeader> volatileWindow = new ArrayList<>();
      for (byte[] ns8 : ns8s) {
        BlockHeader h = BlockHeader.decode(ns8);
        if (h.slot() > ck.slot()) {
          volatileWindow.add(h);
        }
      }
      assertEquals(K, volatileWindow.size(), "the resume tip is k blocks above the settled seed");

      ProtocolViolationLog violations = ProtocolViolationLog.counting(v -> {});
      PeerHeaderValidator resumed =
          folder(
              ck.nonces(),
              ck.epoch(),
              new HashMap<>(ck.opcertCounters()),
              (raw, eta, sigma, lead, vrfHash) -> Arrays.equals(eta, expectedEta[0]));
      resumed.setViolationLog(violations);
      resumed.fastForwardThrough(volatileWindow);

      assertTrue(
          resumed.verify(next),
          "a validator seeded from the settled checkpoint and fast-forwarded to the resume tip must"
              + " admit the header the network serves next — production rejected 100% of them with"
              + " '[violation] type=HEADER_CRYPTO … failed KES/VRF/op-cert crypto chain' and froze"
              + " the tip for 12 minutes");
      assertEquals(
          0,
          violations.count(ProtocolViolationType.HEADER_CRYPTO),
          "…and records no HEADER_CRYPTO violation");
      assertArrayEquals(
          oracle.praosNonces().epoch().value(),
          resumed.praosNonces().epoch().value(),
          "after the volatile-window fold the resumed validator's η is the state at the RESUME"
              + " point, not at the settled seed point");
      assertEquals(oracle.currentEpoch(), resumed.currentEpoch(), "…and the tip's epoch");
    }
  }

  /**
   * The read side of the same invariant. Fixing the writer does not un-write the poisoned file the
   * broken bundle already left on disk, so a checkpoint whose recorded epoch is not its slot's
   * epoch must be refused as a seed however it got there — fall back loudly instead of wedging.
   */
  @Test
  void aCheckpointWhoseStateDoesNotMatchItsPointIsRefusedAsASeed() {
    PraosNonces nonces = genesisNonces();
    byte[] point = filled(32, 0x7F);
    assertTrue(
        FullNodeMain.checkpointStateMatchesPoint(
            TEN_SLOT_EPOCHS, new PraosNonceCheckpoint(37, point, 3, nonces, Map.of())),
        "slot 37 is in epoch 3 — a self-consistent checkpoint may seed");
    assertFalse(
        FullNodeMain.checkpointStateMatchesPoint(
            TEN_SLOT_EPOCHS, new PraosNonceCheckpoint(37, point, 1, nonces, Map.of())),
        "the production shape — a point in epoch 3 carrying epoch-1 state — must not seed (live:"
            + " slot 2666222 recorded epoch 3 on a chain whose epochs are 86400 slots)");
  }
}
