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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * AD143 — the first block of an empty store must extend the verified anchor by hash (upstream's
 * always-on {@code validateEnvelope} first-header check). Count-first: default-off counts and
 * admits, {@code -Dcardano.bean.chaindb.firstBlockLinkage.enforce=true} refuses.
 */
final class Regression_ad143_empty_store_first_block_linkage {

  @AfterEach
  void clearGate() {
    System.clearProperty(ChainDb.FIRST_BLOCK_LINKAGE_ENFORCE_PROPERTY);
  }

  private static byte[] hash(long n) {
    byte[] hash = new byte[32];
    hash[31] = (byte) n;
    return hash;
  }

  private static ChainDb.Block block(long blockNo, byte[] prevHash) {
    return new ChainDb.Block(
        blockNo, blockNo * 10, hash(blockNo), prevHash, new byte[] {0x01}, new byte[] {0x02});
  }

  /** Anchored, non-strict (the production default posture: admission parent null). */
  private static ChainDb open(Path dir) {
    return new ChainDb(
        new ImmutableDb(dir.resolve("immutable")),
        100,
        dir.resolve("sidecar"),
        (b, p) -> true,
        new ChainExtension.Parent(40, 400, hash(40)),
        /* enforceExactChainExtensions= */ false);
  }

  @Test
  void enforcedMatchingAnchorIsAccepted(@TempDir Path dir) { // + test
    System.setProperty(ChainDb.FIRST_BLOCK_LINKAGE_ENFORCE_PROPERTY, "true");
    long before = ChainDb.firstBlockLinkageDisagreements();
    try (ChainDb db = open(dir)) {
      assertTrue(db.addBlock(block(41, hash(40))));
    }
    assertEquals(before, ChainDb.firstBlockLinkageDisagreements());
  }

  @Test
  void enforcedMismatchingPrevHashIsRefusedAndCounted(@TempDir Path dir) { // - test
    System.setProperty(ChainDb.FIRST_BLOCK_LINKAGE_ENFORCE_PROPERTY, "true");
    long before = ChainDb.firstBlockLinkageDisagreements();
    try (ChainDb db = open(dir)) {
      assertFalse(db.addBlock(block(41, hash(39))));
      assertTrue(db.tip().isEmpty(), "a refusal is a pure no-op");
      assertEquals(before + 1, ChainDb.firstBlockLinkageDisagreements());
      assertTrue(db.addBlock(block(41, hash(40))), "the linking block still lands afterwards");
    }
  }

  @Test
  void defaultOffCountsButAdmits(@TempDir Path dir) { // regression AD143 (gate default-off)
    long before = ChainDb.firstBlockLinkageDisagreements();
    try (ChainDb db = open(dir)) {
      assertTrue(db.addBlock(block(41, hash(39))), "default-off admits the legacy way");
      assertEquals(before + 1, ChainDb.firstBlockLinkageDisagreements());
    }
  }

  @Test
  void originPlaceholderAnchorIsNeverCountedOrRefused(@TempDir Path dir) { // regression AD143
    System.setProperty(ChainDb.FIRST_BLOCK_LINKAGE_ENFORCE_PROPERTY, "true");
    long before = ChainDb.firstBlockLinkageDisagreements();
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            100,
            dir.resolve("sidecar"),
            (b, p) -> true,
            new ChainExtension.Parent(-1, -1, new byte[0]),
            false)) {
      assertTrue(db.addBlock(block(0, hash(99))));
    }
    assertEquals(before, ChainDb.firstBlockLinkageDisagreements());
  }
}
