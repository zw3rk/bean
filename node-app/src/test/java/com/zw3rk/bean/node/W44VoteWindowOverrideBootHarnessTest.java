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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.node.leios.LeiosVoteWindowWatch;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * rc-2026w44: a bad vote-window override refuses the boot. Before, the properties were first read
 * inside the Leios producer build, whose catch turns any failure into "Leios production disabled",
 * so a typo in {@code -Dcardano.bean.leios.vote.windowMs} booted a node that never voted.
 *
 * <p>Runs in the boot-harness JVM: {@link BootConfigStage#resolve} arms process-wide latches.
 */
final class W44VoteWindowOverrideBootHarnessTest {

  @TempDir Path dir;

  @BeforeEach
  @AfterEach
  void reset() {
    System.clearProperty(LeiosVoteWindowWatch.OPENS_PROPERTY);
    System.clearProperty(LeiosVoteWindowWatch.WINDOW_PROPERTY);
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
  }

  /** (−) A malformed value: the real boot entry exits 1 before anything is armed. */
  @Test
  void aMalformedOverrideRefusesToStart() throws Exception {
    System.setProperty(LeiosVoteWindowWatch.WINDOW_PROPERTY, "4s");
    String[] args = args();
    AtomicInteger exit = new AtomicInteger(-1);
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                FullNodeMain.runMain(
                    () -> FullNodeMain.run(args, BootHooks.PRODUCTION), exit::set));
    assertEquals(1, exit.get(), "the boot aborts with exit code 1");
    assertTrue(e.getMessage().contains(LeiosVoteWindowWatch.WINDOW_PROPERTY), e.getMessage());
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active(), "refused before W42 is armed");
  }

  /** (−) Negative and oversized values refuse the boot too (L1: no overflow on every tick). */
  @Test
  void aNegativeOrOversizedOverrideRefusesToStart() throws Exception {
    for (String bad : List.of("-1", "9223372036854775000", "4294967296")) {
      System.setProperty(LeiosVoteWindowWatch.OPENS_PROPERTY, bad);
      assertThrows(
          IllegalArgumentException.class, () -> BootConfigStage.resolve(args()), "opensMs=" + bad);
    }
  }

  /** (+) A valid override, or none, boots. */
  @Test
  void aValidOverrideOrNoneBoots() throws Exception {
    assertNotNull(BootConfigStage.resolve(args()));
    reset();
    System.setProperty(LeiosVoteWindowWatch.OPENS_PROPERTY, "3000");
    System.setProperty(
        LeiosVoteWindowWatch.WINDOW_PROPERTY, Long.toString(LeiosVoteWindowWatch.MAX_OVERRIDE_MS));
    assertNotNull(BootConfigStage.resolve(args()));
  }

  private String[] args() throws IOException {
    Path genesis = copy("/genesis/leios-164-shelley-genesis.json", "shelley-genesis.json");
    copy("/genesis/synthetic-dijkstra-genesis-w41.json", "dijkstra-genesis.json");
    return new String[] {
      "--network",
      "leios",
      "--db-dir",
      dir.resolve("db").toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--shelley-genesis",
      genesis.toString(),
      "--peers",
      "127.0.0.1:3001",
      "--leios"
    };
  }

  private Path copy(String resource, String name) throws IOException {
    Path target = dir.resolve(name);
    try (InputStream in =
        W44VoteWindowOverrideBootHarnessTest.class.getResourceAsStream(resource)) {
      Files.write(target, in.readAllBytes());
    }
    return target;
  }
}
