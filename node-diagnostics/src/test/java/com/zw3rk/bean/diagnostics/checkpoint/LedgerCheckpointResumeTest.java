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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume.Mode;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume.Validated;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fail-safe coverage for the #157 WP-C boot gate ({@link LedgerCheckpointResume}). The safety
 * contract is consensus-critical: a mismatched / corrupt / ahead-of-tip checkpoint must NEVER be
 * honoured (that resumes a wrong σ into leadership — the #149 wedge), it must resolve to {@link
 * Optional#empty()} so boot falls back to the fresh fold, and {@link
 * LedgerCheckpointResume#validate} must never throw. Then the happy path validates + round-trips σ
 * + governance byte-exactly.
 */
final class LedgerCheckpointResumeTest {

  // A settled point on a real (k=1) ChainDb: block 2 of a 4-block chain — settled, on-chain, ≤ tip.
  private static final long SETTLED_SLOT = 102L;
  private static final byte[] SETTLED_HASH = hashFor(3);
  private static final long TIP_SLOT = 103L;

  // ── the four predicates: the happy path first
  // ───────────────────────────────────────────────────

  @Test
  void aConsistentCheckpointIsHonoured(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      LedgerCheckpoint cp = sampleCheckpoint();
      Optional<Validated> v =
          LedgerCheckpointResume.validate(
              Optional.of(cp),
              db,
              overlayPoint(SETTLED_SLOT, SETTLED_HASH),
              nonceCk(SETTLED_SLOT, SETTLED_HASH));
      assertTrue(
          v.isPresent(), "a checkpoint agreeing with the overlay + η + settled chain is honoured");
      assertEquals(
          SETTLED_SLOT, v.get().settledPoint().slot(), "the settled point is carried through");
      assertArrayEquals(
          SETTLED_HASH, v.get().settledPoint().hash(), "the settled hash is carried through");
    }
  }

  // ── PARAM-RESTORE (phase 2): the fifth predicate, the parameter-history sidecar
  // ───────────────────

  /** A Leios node needs ledger-checkpoint.params for the settled point; none of these resumes. */
  @Test
  void aCheckpointWithoutAMatchingParamHistoryIsRefusedWhenOneIsNeeded(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = settledChain(dir.resolve("chain"))) {
      Path dbDir = Files.createDirectories(dir.resolve("dbdir"));
      Point settled = Point.at(SETTLED_SLOT, SETTLED_HASH);
      LedgerCheckpoint cp = sampleCheckpoint();

      // absent
      assertRefused(db, cp, dbDir);
      // another point
      ParamHistorySidecarStore.write(dbDir, Point.at(SETTLED_SLOT - 1, hashFor(2)), new byte[] {1});
      assertRefused(db, cp, dbDir);
      // bad hash
      ParamHistorySidecarStore.write(dbDir, settled, new byte[] {1});
      Path file = ParamHistorySidecarStore.defaultPath(dbDir);
      byte[] good = Files.readAllBytes(file);
      byte[] damaged = good.clone();
      damaged[damaged.length / 2] ^= 0x01;
      Files.write(file, damaged);
      assertRefused(db, cp, dbDir);
      // other version (a valid hash over a version-2 body)
      ParamHistorySidecarStore.writeWithVersion(dbDir, 2, settled, new byte[] {1});
      assertRefused(db, cp, dbDir);

      // the same inputs with the right sidecar: honoured
      Files.write(file, good);
      Optional<Validated> v =
          LedgerCheckpointResume.validate(
              Optional.of(cp),
              db,
              overlayPoint(SETTLED_SLOT, SETTLED_HASH),
              nonceCk(SETTLED_SLOT, SETTLED_HASH),
              dbDir);
      assertTrue(v.isPresent(), "with the matching sidecar the checkpoint is honoured");
    }
  }

  /** A sha-valid payload the node cannot use is refused before the overlay is kept. */
  @Test
  void anUnusablePayloadIsRefusedByThePayloadCheckBeforeTheOverlayIsKept(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = settledChain(dir.resolve("chain"))) {
      Path dbDir = Files.createDirectories(dir.resolve("dbdir"));
      Point settled = Point.at(SETTLED_SLOT, SETTLED_HASH);
      ParamHistorySidecarStore.write(dbDir, settled, new byte[] {9, 9});
      LedgerCheckpoint cp = sampleCheckpoint();
      java.util.List<byte[]> seen = new java.util.ArrayList<>();

      assertCheckRefused(
          db, cp, dbDir, p -> "the payload cannot be applied: bad", "cannot be applied");
      assertCheckRefused(
          db,
          cp,
          dbDir,
          p -> {
            throw new IllegalStateException("checker blew up");
          },
          "the payload check failed");

      Optional<Validated> v =
          LedgerCheckpointResume.validate(
              Optional.of(cp),
              db,
              overlayPoint(SETTLED_SLOT, SETTLED_HASH),
              nonceCk(SETTLED_SLOT, SETTLED_HASH),
              dbDir,
              p -> {
                seen.add(p);
                return null;
              });
      assertTrue(v.isPresent(), "a payload the node accepts is honoured");
      assertEquals(1, seen.size());
      org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[] {9, 9}, seen.get(0));
    }
  }

  private static void assertCheckRefused(
      ChainDb db,
      LedgerCheckpoint cp,
      Path dbDir,
      ParamHistorySidecarStore.PayloadCheck check,
      String expectedInLog) {
    java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
    java.io.PrintStream saved = System.err;
    Optional<Validated> v;
    try {
      System.setErr(new java.io.PrintStream(err, true));
      v =
          LedgerCheckpointResume.validate(
              Optional.of(cp),
              db,
              overlayPoint(SETTLED_SLOT, SETTLED_HASH),
              nonceCk(SETTLED_SLOT, SETTLED_HASH),
              dbDir,
              check);
    } finally {
      System.setErr(saved);
    }
    assertTrue(v.isEmpty(), "an unusable payload: the resume is refused");
    assertTrue(err.toString().contains("parameter history:"), err.toString());
    assertTrue(err.toString().contains(expectedInLog), err.toString());
  }

  /** Where no history is needed (no Leios schedule) the four predicates decide, as before. */
  @Test
  void aCheckpointIsHonouredWithoutAParamHistoryWhenNoneIsNeeded(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = settledChain(dir)) {
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(sampleCheckpoint()),
                  db,
                  overlayPoint(SETTLED_SLOT, SETTLED_HASH),
                  nonceCk(SETTLED_SLOT, SETTLED_HASH),
                  null)
              .isPresent());
    }
  }

  private static void assertRefused(ChainDb db, LedgerCheckpoint cp, Path dbDir) {
    java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
    java.io.PrintStream saved = System.err;
    Optional<Validated> v;
    try {
      System.setErr(new java.io.PrintStream(err, true));
      v =
          LedgerCheckpointResume.validate(
              Optional.of(cp),
              db,
              overlayPoint(SETTLED_SLOT, SETTLED_HASH),
              nonceCk(SETTLED_SLOT, SETTLED_HASH),
              dbDir);
    } finally {
      System.setErr(saved);
    }
    assertTrue(v.isEmpty(), "no matching parameter history: the resume is refused");
    assertTrue(err.toString().contains("parameter history:"), err.toString());
  }

  // ── the fail-safe matrix: every miss ⇒ empty, never a throw, never a wrong resume
  // ───────────────

  @Test
  void anAbsentCheckpointFallsBack(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.empty(),
                  db,
                  overlayPoint(SETTLED_SLOT, SETTLED_HASH),
                  nonceCk(SETTLED_SLOT, SETTLED_HASH))
              .isEmpty(),
          "no checkpoint ⇒ fresh fold");
    }
  }

  @Test
  void anOverlayPointMismatchFallsBack(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      LedgerCheckpoint cp = sampleCheckpoint();
      // The overlay flushed a DIFFERENT slot than the checkpoint claims — the resume floor would be
      // torn (σ at one point, UTxO at another): must fall back.
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(cp),
                  db,
                  overlayPoint(SETTLED_SLOT - 1, SETTLED_HASH),
                  nonceCk(SETTLED_SLOT, SETTLED_HASH))
              .isEmpty(),
          "overlay-slot mismatch ⇒ fresh fold");
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(cp),
                  db,
                  overlayPoint(SETTLED_SLOT, hashFor(99)),
                  nonceCk(SETTLED_SLOT, SETTLED_HASH))
              .isEmpty(),
          "overlay-hash mismatch ⇒ fresh fold");
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(cp), db, null, nonceCk(SETTLED_SLOT, SETTLED_HASH))
              .isEmpty(),
          "no overlay frontier ⇒ fresh fold");
    }
  }

  @Test
  void anEtaCheckpointMismatchFallsBack(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      LedgerCheckpoint cp = sampleCheckpoint();
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(cp),
                  db,
                  overlayPoint(SETTLED_SLOT, SETTLED_HASH),
                  nonceCk(SETTLED_SLOT + 1, SETTLED_HASH))
              .isEmpty(),
          "η-slot mismatch ⇒ fresh fold (σ/UTxO and η must resume at the same point)");
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(cp), db, overlayPoint(SETTLED_SLOT, SETTLED_HASH), Optional.empty())
              .isEmpty(),
          "no η checkpoint ⇒ fresh fold");
    }
  }

  @Test
  void aCheckpointAheadOfTheTipFallsBack(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      // A stale checkpoint for a wiped/rolled-back store: its point is beyond our tip. Never seed a
      // phantom point (mirrors resumableCheckpoint).
      byte[] aheadHash = hashFor(500);
      LedgerCheckpoint ahead =
          new LedgerCheckpoint(Point.at(TIP_SLOT + 10_000, aheadHash), sigmaBytes(), govBytes());
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(ahead),
                  db,
                  overlayPoint(TIP_SLOT + 10_000, aheadHash),
                  nonceCk(TIP_SLOT + 10_000, aheadHash))
              .isEmpty(),
          "a checkpoint ahead of the tip ⇒ fresh fold");
    }
  }

  @Test
  void aCheckpointAtTheUnsettledVolatileTipFailsImmutableDbContiguityAlone(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = settledChain(dir)) {
      // The chain's TIP (block 3, slot 103) is still only in the volatile (k=1) fragment; the
      // durable ImmutableDb store has not reached it (settledTip stays pinned at block 2, slot
      // 102 — see settledChain()'s own doc comment). A checkpoint claiming this point passes
      // predicates 1-3 (it is individually retrievable and on-chain, and the overlay/η args below
      // are constructed to agree with it exactly) but predicate 4 must independently refuse it:
      // honouring σ/η here would resume before the replay floor (settledPoint, tip] even has a
      // durable settled anchor to fold forward from. This isolates predicate 4 — none of the
      // other fail-safe-matrix tests above exercise it while 1-3 hold.
      byte[] tipHash = hashFor(4);
      Point atTipPoint = Point.at(TIP_SLOT, tipHash);
      LedgerCheckpoint atTip = new LedgerCheckpoint(atTipPoint, sigmaBytes(), govBytes());

      // Direct predicate isolation: predicate 2 holds, predicate 4 alone fails, for the exact
      // same point.
      assertTrue(
          LedgerCheckpointResume.onSettledChain(db, atTipPoint),
          "the volatile tip is individually retrievable and on-chain (predicate 2 holds)");
      assertFalse(
          LedgerCheckpointResume.immutableDbContiguous(db, atTipPoint),
          "the durable settled store has not reached the volatile tip yet (predicate 4 fails)");

      // End-to-end: validate() must fall back to the fresh fold, vetoed by predicate 4 alone.
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(atTip), db, overlayPoint(TIP_SLOT, tipHash), nonceCk(TIP_SLOT, tipHash))
              .isEmpty(),
          "predicate 4 alone must veto an otherwise-consistent checkpoint at the unsettled tip");
    }
  }

  @Test
  void aSettledCheckpointPassesImmutableDbContiguity(@TempDir Path dir) throws Exception {
    // Positive companion to the negative case above: the settled point (block 2, slot 102) IS
    // reachable in the durable store and chains to its settled successor, so predicate 4 holds.
    try (ChainDb db = settledChain(dir)) {
      assertTrue(
          LedgerCheckpointResume.immutableDbContiguous(
              db, Point.at(SETTLED_SLOT, SETTLED_HASH)),
          "a durably-settled, successor-linked point satisfies predicate 4");
    }
  }

  @Test
  void anEmptyStoreFallsBack(@TempDir Path dir) throws Exception {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("empty")), 1)) {
      LedgerCheckpoint cp = sampleCheckpoint();
      assertTrue(
          LedgerCheckpointResume.validate(
                  Optional.of(cp),
                  db,
                  overlayPoint(SETTLED_SLOT, SETTLED_HASH),
                  nonceCk(SETTLED_SLOT, SETTLED_HASH))
              .isEmpty(),
          "an empty store (nothing settled) ⇒ fresh fold");
    }
  }

  // ── restore round-trips σ + governance byte-exactly
  // ─────────────────────────────────────────────

  @Test
  void restoreRoundTripsSigmaAndGovernanceByteExact(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      LedgerCheckpoint cp = sampleCheckpoint();
      Validated v =
          LedgerCheckpointResume.validate(
                  Optional.of(cp),
                  db,
                  overlayPoint(SETTLED_SLOT, SETTLED_HASH),
                  nonceCk(SETTLED_SLOT, SETTLED_HASH))
              .orElseThrow();

      // σ: restore installs the checkpointed accounting; a no-op incremental-stake re-derivation
      // here (the codec omits it) — the restored snapshot must re-encode to the SAME bytes.
      boolean[] reDerived = {false};
      LedgerState ls = LedgerCheckpointResume.restoreLedgerState(v, x -> reDerived[0] = true);
      assertTrue(reDerived[0], "the incremental-stake re-derivation seam is invoked");
      assertArrayEquals(
          cp.sigma(),
          LedgerStateCheckpointCodec.encode(ls.snapshot()),
          "restored σ re-encodes byte-identical to the checkpoint");

      // governance: decode restores GovState + VoteDelegationState re-encoding to the same bytes.
      GovStateCheckpointCodec.GovStateCheckpoint gc = LedgerCheckpointResume.restoreGovernance(v);
      assertArrayEquals(
          cp.governance(),
          GovStateCheckpointCodec.encode(gc.gov(), gc.voteDelegation()),
          "restored governance re-encodes byte-identical to the checkpoint");
    }
  }

  // ── the default-OFF mode gate
  // ───────────────────────────────────────────────────────────────────

  @Test
  void modeIsOffByDefaultAndFailClosed() {
    String on = System.getProperty("cardano.bean.ledger.checkpoint");
    String trust = System.getProperty("cardano.bean.ledger.checkpoint.trust");
    try {
      System.clearProperty("cardano.bean.ledger.checkpoint");
      System.clearProperty("cardano.bean.ledger.checkpoint.trust");
      assertEquals(Mode.OFF, LedgerCheckpointResume.mode(), "default is OFF (fail-closed)");
      assertFalse(Mode.OFF.enabled(), "OFF does no work");

      System.setProperty("cardano.bean.ledger.checkpoint", "true");
      assertEquals(
          Mode.VERIFY,
          LedgerCheckpointResume.mode(),
          "ON alone is VERIFY (never forges on resume)");
      assertTrue(Mode.VERIFY.enabled());

      System.setProperty("cardano.bean.ledger.checkpoint.trust", "true");
      assertEquals(Mode.TRUST, LedgerCheckpointResume.mode(), "ON + trust promotes to TRUST");

      // trust alone, without the master switch, stays OFF (fail-closed).
      System.clearProperty("cardano.bean.ledger.checkpoint");
      assertEquals(
          Mode.OFF, LedgerCheckpointResume.mode(), "trust without the master switch stays OFF");
    } finally {
      restore("cardano.bean.ledger.checkpoint", on);
      restore("cardano.bean.ledger.checkpoint.trust", trust);
    }
  }

  // ── fixtures
  // ────────────────────────────────────────────────────────────────────────────────────

  private static void restore(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  /**
   * A 4-block k=1 chain: blocks 0..2 settle (settledTip = block 2, slot 102), block 3 is the tip.
   */
  private static ChainDb settledChain(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    db.addBlock(new ChainDb.Block(0, 100, hashFor(1), hashFor(0), header(), body()));
    db.addBlock(new ChainDb.Block(1, 101, hashFor(2), hashFor(1), header(), body()));
    db.addBlock(new ChainDb.Block(2, 102, hashFor(3), hashFor(2), header(), body()));
    db.addBlock(new ChainDb.Block(3, 103, hashFor(4), hashFor(3), header(), body()));
    db.awaitSettled(); // k=1 ⇒ all but the tip settle
    return db;
  }

  private static LedgerPoint overlayPoint(long slot, byte[] hash) {
    return new LedgerPoint(slot, hash);
  }

  private static Optional<PraosNonceCheckpoint> nonceCk(long slot, byte[] hash) {
    com.zw3rk.bean.ledger.conway.Nonce n = com.zw3rk.bean.ledger.conway.Nonce.NEUTRAL;
    return Optional.of(
        new PraosNonceCheckpoint(
            slot,
            hash,
            0L,
            new com.zw3rk.bean.ledger.conway.PraosNonces(n, n, n, n, n),
            Map.of()));
  }

  private static LedgerCheckpoint sampleCheckpoint() {
    return new LedgerCheckpoint(Point.at(SETTLED_SLOT, SETTLED_HASH), sigmaBytes(), govBytes());
  }

  /** A non-trivial σ blob: a seeded LedgerState snapshot (mark/set/go + a reward balance). */
  private static byte[] sigmaBytes() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 7L);
    ls.seedRewards(
        Map.of(new com.zw3rk.bean.ledger.conway.Credential(false, cred28(0x55)), 1_000L));
    return LedgerStateCheckpointCodec.encode(ls.snapshot());
  }

  /**
   * An empty governance state that tracks the DRep expiries (none is registered): the gate resumes
   * only from a state that tracks them.
   */
  private static byte[] govBytes() {
    return GovStateCheckpointCodec.encode(
        GovState.EMPTY.withDRepActivity(DRepActivity.EMPTY), VoteDelegationState.EMPTY);
  }

  private static byte[] cred28(int b) {
    byte[] a = new byte[28];
    java.util.Arrays.fill(a, (byte) b);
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
