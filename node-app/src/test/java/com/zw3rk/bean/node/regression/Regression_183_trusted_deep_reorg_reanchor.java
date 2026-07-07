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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #183 / LF-2 (RCA: the leios multi-peer follow banned its operator-trusted seed for
 * a "fork deeper than k" and wedged, unable to re-anchor to the canonical chain the seed held). The
 * {@code >k} fork refusal in {@link ChainDb#switchToFork} / {@link ChainDb#rollbackTo} is a
 * long-range-attack defense meant for <em>untrusted</em> peers. When bean is re-anchoring onto an
 * <em>operator-trusted</em> seed's authoritative chain, the {@code allowDeepRollback} overloads
 * must bypass the depth bound so the deep rollback / reorg can proceed — otherwise the seed is
 * banned and bean stays stranded on its wrong (minority) fork.
 *
 * <p>The bypass is strictly scoped: it relaxes ONLY the {@code k} depth bound, and ONLY for the
 * trusted re-anchor path. Every other safety check is preserved (the common ancestor must be a real
 * stored block; the branch must link) and the untrusted 2-arg path still refuses a {@code >k} fork.
 * k is injected small so the guard is exercised without building a k-deep chain.
 */
final class Regression_183_trusted_deep_reorg_reanchor {

  private static final int K = 2;

  private static byte[] hash32(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    b[31] = (byte) 0xAB;
    return b;
  }

  private static ChainDb.Block block(int n) {
    return new ChainDb.Block(
        n,
        100L * n,
        hash32(n),
        n == 0 ? new byte[0] : hash32(n - 1),
        new byte[] {(byte) n},
        new byte[] {(byte) 0x02});
  }

  /** A fresh chain h0..h5 (tip = block 5) with the injected small k. */
  private static ChainDb chainOfSix(java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K);
    for (int n = 0; n <= 5; n++) {
      assertTrue(db.addBlock(block(n)), "block " + n + " links and is stored");
    }
    assertEquals(5, db.tip().orElseThrow().blockNo(), "tip is block 5 before any re-anchor");
    return db;
  }

  // The untrusted default is UNCHANGED: a >k reorg is still refused (the LRA defense the seed ban
  // was intended for — we keep it for discovered/ledger peers).
  @Test
  void untrustedDeepReorgStillRefused(@TempDir java.nio.file.Path dir) {
    ChainDb db = chainOfSix(dir);
    ChainDb.Block altAtBlock2 =
        new ChainDb.Block(2, 250, hash32(0x33), hash32(1), new byte[] {0x33}, new byte[] {0x44});
    assertFalse(
        db.switchToFork(hash32(1), List.of(altAtBlock2)),
        "an untrusted >k reorg is still refused (attack defense intact)");
    assertEquals(5, db.tip().orElseThrow().blockNo(), "the settled chain is untouched");
  }

  // The trusted re-anchor RE-ANCHORS: the same >k reorg SUCCEEDS via the allowDeepRollback
  // overload,
  // adopting the trusted seed's branch (block 1 -> alt block 2). This is what lets bean converge
  // onto
  // the canonical chain instead of wedging.
  @Test
  void trustedDeepReorgReanchorsOntoTheSeedBranch(@TempDir java.nio.file.Path dir) {
    ChainDb db = chainOfSix(dir);
    ChainDb.Block altAtBlock2 =
        new ChainDb.Block(2, 250, hash32(0x33), hash32(1), new byte[] {0x33}, new byte[] {0x44});
    assertTrue(
        db.switchToFork(hash32(1), List.of(altAtBlock2), /* allowDeepRollback= */ true),
        "a trusted deep re-anchor bypasses the k depth-bound and adopts the seed's chain (#183)");
    assertEquals(
        2,
        db.tip().orElseThrow().blockNo(),
        "bean re-anchored: tip is now the trusted alt block 2");
    assertArrayEqualsHash(hash32(0x33), db.tip().orElseThrow().hash());
  }

  // rollbackTo mirrors the bypass: a >k rollback is refused by default but allowed for a trusted
  // re-anchor. (The single-peer follow rolls the chain via rollbackTo; both paths must exempt a
  // seed.)
  @Test
  void trustedDeepRollbackBypassesDepthBound(@TempDir java.nio.file.Path dir) {
    ChainDb db = chainOfSix(dir);
    assertFalse(db.rollbackTo(hash32(1)), "a >k rollback is refused by default (#110)");
    assertEquals(5, db.tip().orElseThrow().blockNo(), "chain intact after the refused rollback");

    assertTrue(
        db.rollbackTo(hash32(1), /* allowDeepRollback= */ true),
        "a trusted re-anchor may roll back deeper than k to converge (#183)");
    assertEquals(1, db.tip().orElseThrow().blockNo(), "rolled back to the deep trusted anchor");
  }

  // The bypass is NOT a blank cheque: even a trusted re-anchor still requires a REAL stored
  // ancestor
  // (it never fabricates history or truncates the settled store below what we hold).
  @Test
  void trustedDeepReorgStillRequiresARealStoredAncestor(@TempDir java.nio.file.Path dir) {
    ChainDb db = chainOfSix(dir);
    ChainDb.Block orphan =
        new ChainDb.Block(
            9, 900, hash32(0x99), hash32(0x98), new byte[] {(byte) 0x99}, new byte[] {0x44});
    assertFalse(
        db.switchToFork(hash32(0x98), List.of(orphan), true),
        "a trusted re-anchor to a non-existent ancestor is still refused");
    assertEquals(5, db.tip().orElseThrow().blockNo(), "the chain is untouched");
  }

  private static void assertArrayEqualsHash(byte[] expected, byte[] actual) {
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        expected, actual, "tip hash is the trusted branch's block");
  }
}
