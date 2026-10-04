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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.node.mithril.PoolIdBech32;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The H1 hook of the sigma-oracle soak: at the boundary into {@code E+1} bean's mark and its root
 * are asserted against a published CSD(E) vector; other boundaries assert nothing.
 */
final class CsdBoundaryCheckTest {

  private static final HexFormat HEX = HexFormat.of();
  // Two real mainnet pool ids (from the committed CSD(658) vector), so the bech32 form is genuine.
  private static final String BECH32_A = "pool100wj94uzf54vup2hdzk0afng4dhjaqggt7j434mtgm8v2gfvfgp";
  private static final String BECH32_B = "pool102s2nqtea2hf5q0s4amj0evysmfnhrn4apyyhd4azcmsclzm96m";
  private static final byte[] POOL_A =
      HEX.parseHex(PoolIdBech32.toPoolIdHex(BECH32_A).orElseThrow());
  private static final byte[] POOL_B =
      HEX.parseHex(PoolIdBech32.toPoolIdHex(BECH32_B).orElseThrow());

  @TempDir Path dir;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A tracker whose mark holds 700 lovelace for pool A and 300 for pool B. */
  private static LedgerStateTracker trackerWithMark(long markA, long markB) {
    Credential da = Credential.keyHash(filled(28, 0x11));
    Credential db = Credential.keyHash(filled(28, 0x12));
    StakeSnapshot mark =
        new StakeSnapshot(
            Map.of(da, markA, db, markB),
            Map.of(da, POOL_A, db, POOL_B),
            Map.of(HEX.formatHex(POOL_A), filled(32, 1), HEX.formatHex(POOL_B), filled(32, 2)));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    LedgerState ledger = new LedgerState();
    ledger.seedSnapshots(mark, empty, empty, 659);
    return new LedgerStateTracker(ledger);
  }

  private Path vector(long epoch, long stakeA, long stakeB) throws IOException {
    Path f = dir.resolve("csd-" + epoch + ".json");
    Files.writeString(
        f,
        "{\"epoch\":"
            + epoch
            + ",\"stake_distribution\":{\""
            + BECH32_A
            + "\":"
            + stakeA
            + ",\""
            + BECH32_B
            + "\":"
            + stakeB
            + "}}");
    return f;
  }

  @Test
  void aMarkEqualToThePublishedDistributionPassesAndTheRootIsAsserted() throws IOException {
    LedgerStateTracker tracker = trackerWithMark(700, 300);
    String root =
        CsdBoundaryCheck.rootOf(
            658, Map.of(HEX.formatHex(POOL_A), 700L, HEX.formatHex(POOL_B), 300L));
    CsdBoundaryCheck check = CsdBoundaryCheck.load(vector(658, 700, 300), root, tracker);

    check.onBoundary(659, 1L, null);

    assertTrue(check.asserted());
    assertFalse(check.failed());
    assertEquals(root, check.result().get("beanRoot"));
  }

  @Test
  void aDifferingPoolStakeFailsAndNamesThePool() throws IOException {
    LedgerStateTracker tracker = trackerWithMark(700, 301);
    CsdBoundaryCheck check = CsdBoundaryCheck.load(vector(658, 700, 300), null, tracker);

    check.onBoundary(659, 1L, null);

    assertTrue(check.failed());
    assertEquals(1, check.result().get("mismatches"));
    assertTrue(check.result().get("firstMismatches").toString().contains(HEX.formatHex(POOL_B)));
  }

  @Test
  void aWrongCertificateRootFailsEvenWhenThePoolsMatch() throws IOException {
    LedgerStateTracker tracker = trackerWithMark(700, 300);
    CsdBoundaryCheck check = CsdBoundaryCheck.load(vector(658, 700, 300), "00".repeat(32), tracker);

    check.onBoundary(659, 1L, null);

    assertTrue(check.failed(), "the root must also equal the supplied certificate root");
  }

  @Test
  void aBoundaryTheVectorIsNotForAssertsNothing() throws IOException {
    LedgerStateTracker tracker = trackerWithMark(1, 1);
    CsdBoundaryCheck check = CsdBoundaryCheck.load(vector(658, 700, 300), null, tracker);

    check.onBoundary(658, 1L, null);
    check.onBoundary(660, 1L, null);

    assertFalse(check.asserted());
    assertFalse(check.failed());
  }
}
