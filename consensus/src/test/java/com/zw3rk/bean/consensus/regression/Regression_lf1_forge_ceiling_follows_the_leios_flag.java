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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LF1 step 6 (gate G6): the forge ceiling is 11 without {@code --leios}. A forge at major 12 on a
 * node without the flag gets the existing {@link ForgeLoop.OutcomeReason#ERA_NOT_FORGEABLE}
 * refusal, before anything is signed or stored; with the flag, 12 forges the same bytes as before.
 *
 * <p><b>The upstream rule.</b> cardano-node 11.0.1 {@code
 * cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}: the node's {@code
 * cardanoProtocolVersion} is 12 only under {@code ExperimentalHardForksEnabled}, else 11. The
 * Dijkstra window ({@code ProtVerLow = ProtVerHigh = 12}) is the same at the pin and in the relays'
 * release ({@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:140-141} at {@code
 * a8202cd7f3}, {@code :139-140} at {@code cardano-ledger-conway-1.22.1.0}). The fixture and the
 * golden hashes are {@link Regression_a_era_forge_refuses_an_unforgeable_major}'s.
 */
final class Regression_lf1_forge_ceiling_follows_the_leios_flag {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final long SLOT = 12_345L;
  private static final Ratio ONE = Ratio.of(1, 1);

  private static byte[] bytes(int seed, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (seed + i);
    }
    return a;
  }

  private static ForgeLoop freshLoop(Path dir, int protocolMajor) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(
        chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, protocolMajor, 0);
  }

  @AfterEach
  void restoreTheDefault() {
    Era.enableDijkstra(true);
  }

  /** (−) Without the flag, major 12 refuses: nothing signed, nothing stored. */
  @Test
  void withoutTheFlagMajor12IsNotForgeable(@TempDir Path dir) throws IOException {
    Era.enableDijkstra(false);
    ForgeLoop loop = freshLoop(dir, 12);
    assertTrue(loop.forgeSlot(SLOT, bytes(4, 32), ONE, ONE).isEmpty(), "nothing forged");
    assertTrue(loop.chainDb().tip().isEmpty(), "nothing appended");
    assertEquals(ForgeLoop.OutcomeReason.ERA_NOT_FORGEABLE, loop.lastDecision().reason());
  }

  /** (+) Without the flag, Conway's 11 forges the same bytes as before. */
  @Test
  void withoutTheFlagMajor11ForgesAsBefore(@TempDir Path dir) throws IOException {
    Era.enableDijkstra(false);
    ForgeLoop loop = freshLoop(dir, 11);
    assertTrue(loop.forgeSlot(SLOT, bytes(4, 32), ONE, ONE).isPresent());
    assertEquals(
        "eadbc8e15a476a0e5ac46aac99ef48498652ce6014bee6d6880fc4addc788203",
        HexFormat.of().formatHex(Blake2b.hash256(loop.chainDb().tip().orElseThrow().body())));
  }

  /** (+) With the flag, 12 forges the same Dijkstra block as before. */
  @Test
  void withTheFlagMajor12ForgesAsBefore(@TempDir Path dir) throws IOException {
    Era.enableDijkstra(true);
    ForgeLoop loop = freshLoop(Files.createDirectory(dir.resolve("on")), 12);
    assertTrue(loop.forgeSlot(SLOT, bytes(4, 32), ONE, ONE).isPresent());
    assertEquals(ForgeLoop.OutcomeReason.FORGED, loop.lastDecision().reason());
    assertEquals(
        "85feb074f76350645ee9c4a99278bc8eaed4e31a698d6bc666fce488c0f04402",
        HexFormat.of().formatHex(Blake2b.hash256(loop.chainDb().tip().orElseThrow().body())));
  }
}
