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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume.Validated;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Attack #4 (independent adversarial gate): try to sneak a checkpoint past {@link
 * LedgerCheckpointResume#validate}'s four predicates that SHOULD NOT resume. The shipped {@link
 * LedgerCheckpointResumeTest} covers the obvious misses (absent, overlay slot/hash mismatch, η slot
 * mismatch / absent, ahead-of-tip, empty store); this probes the subtler fail-closed cases the
 * implementer flagged, plus the σ-ahead-of-UTxO <em>inverse</em> desync:
 *
 * <ul>
 *   <li><b>inverse desync</b> — a σ checkpoint one block AHEAD of the durable UTxO overlay must
 *       reject (else σ resumes ahead of the UTxO — the mirror image of #157);
 *   <li><b>stale σ</b> — a σ checkpoint BEHIND the current overlay + η must reject (any single
 *       stale sidecar fails predicate 1 or 3 — the realistic torn-write failure mode);
 *   <li><b>η fork hash</b> — an η checkpoint at the SAME slot but a sibling (fork) hash must reject
 *       (predicate 3 compares the hash, not just the slot);
 *   <li><b>predicate mutual-reinforcement</b> — a checkpoint whose settled hash is genuine but is
 *       not co-consistent with the overlay/η is rejected; a fully co-consistent set is honoured
 *       only because, for immutable settled history, the overlay + η + σ sidecars can only carry
 *       the ONE canonical hash at that slot (documented boundary of the retention-floor slot
 *       fallback).
 * </ul>
 *
 * Every miss must resolve to {@link Optional#empty()} (fresh-fold) and never throw.
 */
final class Regression_157_predicates_fail_closed {

  // A 4-block k=1 chain: blocks 0..2 settle (settledTip = block 2, slot 102), block 3 is the tip.
  private static final long SETTLED_SLOT = 102L;
  private static final byte[] SETTLED_HASH = hashFor(3);

  // ── inverse desync: σ ahead of the durable overlay ⇒ reject (never σ ahead of UTxO) ───────────

  @Test
  void aSigmaCheckpointAheadOfTheDurableOverlayIsRejected(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      // The σ checkpoint claims the settled tip (slot 102), but the durable UTxO overlay only
      // flushed to the PRIOR settled block (slot 101). Honouring this would resume σ AHEAD of the
      // UTxO — the inverse of the #157 desync. Predicate 1 (overlay agreement) must reject.
      LedgerCheckpoint aheadOfOverlay = checkpointAt(SETTLED_SLOT, SETTLED_HASH);
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(aheadOfOverlay),
                  db,
                  overlay(101L, hashFor(2)), // overlay one block behind
                  nonceCk(SETTLED_SLOT, SETTLED_HASH))
              .isEmpty(),
          "a σ checkpoint ahead of the durable UTxO overlay must fresh-fold (never σ ahead of"
              + " UTxO)");
    }
  }

  // ── stale σ: σ checkpoint behind the current overlay + η ⇒ reject ──────────────────────────────

  @Test
  void aStaleSigmaCheckpointBehindTheOverlayAndEtaIsRejected(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      // A σ checkpoint left at an EARLIER settled point (slot 101) while the overlay + η already
      // advanced to the settled tip (slot 102) — a torn/lagging write. Predicate 1 (overlay agree)
      // rejects: σ must never resume behind the UTxO either.
      LedgerCheckpoint staleSigma = checkpointAt(101L, hashFor(2));
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(staleSigma),
                  db,
                  overlay(SETTLED_SLOT, SETTLED_HASH),
                  nonceCk(SETTLED_SLOT, SETTLED_HASH))
              .isEmpty(),
          "a σ checkpoint behind the current overlay/η must fresh-fold (no torn resume)");
    }
  }

  // ── η fork hash: same slot, sibling hash ⇒ reject (predicate 3 checks the hash) ───────────────

  @Test
  void anEtaCheckpointAtASiblingForkHashIsRejected(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      LedgerCheckpoint cp = checkpointAt(SETTLED_SLOT, SETTLED_HASH);
      // η at the SAME slot but a DIFFERENT hash — an η that keyed to a sibling block at that slot.
      // Predicate 3 must compare the hash, not just the slot, or σ/η would resume on divergent
      // branches.
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(cp),
                  db,
                  overlay(SETTLED_SLOT, SETTLED_HASH),
                  nonceCk(SETTLED_SLOT, hashFor(0xBEEF)))
              .isEmpty(),
          "an η checkpoint at the same slot but a sibling hash must fresh-fold");
    }
  }

  // ── mutual reinforcement: a genuine settled point requires overlay AND η co-consistency ────────

  @Test
  void aForeignHashNotCoConsistentWithOverlayIsRejected(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      // A checkpoint claiming a FOREIGN hash (not on the chain) at a settled slot, but the overlay
      // +
      // η carry the REAL settled hash — the realistic case (the sidecars are the node's real
      // state).
      // Predicate 1 (overlay hash) rejects it: a foreign σ point cannot masquerade as the resume.
      LedgerCheckpoint foreign = checkpointAt(SETTLED_SLOT, hashFor(0xF0F0));
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(foreign),
                  db,
                  overlay(SETTLED_SLOT, SETTLED_HASH), // overlay carries the REAL hash
                  nonceCk(SETTLED_SLOT, SETTLED_HASH))
              .isEmpty(),
          "a foreign settled hash not matching the overlay/η must fresh-fold");
    }
  }

  @Test
  void aFullyCoConsistentNonTipSettledCheckpointIsHonoured(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      // Documented boundary: a fully CO-CONSISTENT set (σ + overlay + η all at slot 101 hash-2, a
      // real settled block below the settled tip) IS honoured — the normal resume at a non-tip
      // settled point. This pins the four-way agreement as the accept condition; a foreign hash can
      // only be honoured if the overlay AND η ALSO carry it, which is impossible for immutable
      // settled history (their content is the node's one canonical settled state). So the slot
      // fallback in predicates 2/4 (for a point below the retention floor, not individually
      // retrievable) is safe by settled-history canonicity, not by re-deriving the hash from chain.
      LedgerCheckpoint genuine = checkpointAt(101L, hashFor(2));
      Optional<Validated> honoured =
          LedgerCheckpointResume.validate(
              Optional.of(genuine), db, overlay(101L, hashFor(2)), nonceCk(101L, hashFor(2)));
      assertTrue(
          honoured.isPresent(),
          "a fully co-consistent settled checkpoint (σ+overlay+η agree, block on-chain) is"
              + " honoured");
      assertTrue(
          Arrays.equals(hashFor(2), honoured.get().settledPoint().hash()),
          "the validated settled hash is the co-consistent one");
    }
  }

  @Test
  void validateNeverThrowsOnAdversarialInput(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      // A degenerate checkpoint (negative slot, zero-length hash, empty σ/gov blobs) whose sidecars
      // do NOT co-agree (the realistic corrupt-bundle shape) must resolve to empty, never throw. (A
      // fully co-consistent set — impossible for real sidecars, which never sit at a negative slot
      // —
      // is a separate documented accept boundary, covered above.)
      LedgerCheckpoint weird =
          new LedgerCheckpoint(Point.at(-1L, new byte[0]), new byte[0], new byte[0]);
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(weird),
                  db,
                  overlay(SETTLED_SLOT, SETTLED_HASH), // overlay is the node's REAL point, not -1
                  nonceCk(SETTLED_SLOT, SETTLED_HASH))
              .isEmpty(),
          "an adversarial/degenerate checkpoint resolves to fresh-fold, never a throw");
    }
  }

  // ── fixtures ─────────────────────────────────────────────────────────────────────────────────

  private static ChainDb settledChain(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    db.addBlock(new ChainDb.Block(0, 100, hashFor(1), hashFor(0), header(), body()));
    db.addBlock(new ChainDb.Block(1, 101, hashFor(2), hashFor(1), header(), body()));
    db.addBlock(new ChainDb.Block(2, 102, hashFor(3), hashFor(2), header(), body()));
    db.addBlock(new ChainDb.Block(3, 103, hashFor(4), hashFor(3), header(), body()));
    db.awaitSettled();
    return db;
  }

  private static LedgerPoint overlay(long slot, byte[] hash) {
    return new LedgerPoint(slot, hash);
  }

  private static Optional<PraosNonceCheckpoint> nonceCk(long slot, byte[] hash) {
    Nonce n = Nonce.NEUTRAL;
    return Optional.of(
        new PraosNonceCheckpoint(slot, hash, 0L, new PraosNonces(n, n, n, n, n), Map.of()));
  }

  private static LedgerCheckpoint checkpointAt(long slot, byte[] hash) {
    return new LedgerCheckpoint(Point.at(slot, hash), sigmaBytes(), govBytes());
  }

  private static byte[] sigmaBytes() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 7L);
    ls.seedRewards(Map.of(new Credential(false, fill(28, 0x55)), 1_000L));
    return LedgerStateCheckpointCodec.encode(ls.snapshot());
  }

  /**
   * An empty governance state that tracks the DRep expiries (none is registered): the gate resumes
   * only from a state that tracks them, so every refusal below is the predicate's own.
   */
  private static byte[] govBytes() {
    return GovStateCheckpointCodec.encode(
        GovState.EMPTY.withDRepActivity(DRepActivity.EMPTY), VoteDelegationState.EMPTY);
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] header() {
    return new byte[] {0x01};
  }

  private static byte[] body() {
    return new byte[] {0x02};
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
