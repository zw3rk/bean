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
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for <b>A-ERA-FORGE</b> (2026-09-24 remediation checklist): {@code ForgeLoop} chose the
 * forged era with {@code Era.forProtocolMajor(m).map(e -> e == DIJKSTRA).orElse(false)}, so a major
 * no era covers (13, the era after Dijkstra) read as "not Dijkstra" and forged a Conway block. The
 * producer-spine gate ({@code
 * ProducerWiring.refuseForgeForEnactedMajor}) guards the enacted major only when served pparams
 * exist, so on a from-genesis producer nothing stopped it. Every peer rejects such a block.
 *
 * <p>The fix refuses before anything irreversible, with the new outcome {@link
 * ForgeLoop.OutcomeReason#ERA_NOT_FORGEABLE}. The live magic-164 producer forges at major 12, so
 * the (+) arm pins majors 9–12 to the exact bytes the unfixed code forged: the refusal must never
 * fire on a forgeable major, and the forged block must not change by one byte.
 */
final class Regression_a_era_forge_refuses_an_unforgeable_major {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final long SLOT = 12_345L; // KES period 0, inside the op-cert window
  private static final Ratio ONE = Ratio.of(1, 1); // σ = f = 1 ⇒ the pool leads every slot

  private static byte[] bytes(int seed, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (seed + i);
    }
    return a;
  }

  /** A deterministic single-pool forge loop over an empty ChainDB at {@code protocolMajor}. */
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

  /**
   * (−) A major no era covers (13, the era after Dijkstra, and beyond) must refuse, sign nothing
   * and store nothing. Red before the fix: a Conway block was forged and appended.
   */
  @Test
  void anUnforgeableMajorRefusesToForge(@TempDir Path dir) throws IOException {
    for (int major : new int[] {13, 14, 100}) {
      ForgeLoop loop = freshLoop(Files.createDirectory(dir.resolve("m" + major)), major);
      Optional<ForgeLoop.Forged> forged = loop.forgeSlot(SLOT, bytes(4, 32), ONE, ONE);
      assertTrue(forged.isEmpty(), "major " + major + " names no known era: nothing forged");
      assertTrue(loop.chainDb().tip().isEmpty(), "major " + major + ": nothing is appended");
      assertEquals(
          ForgeLoop.OutcomeReason.ERA_NOT_FORGEABLE,
          loop.lastDecision().reason(),
          "major " + major + ": the led slot is attributed to the new outcome");
    }
  }

  /**
   * (−) The live path installs a supplier for the enacted major; an unknown major from it must
   * refuse as well — this is the from-genesis producer case the producer-spine gate misses.
   */
  @Test
  void anUnforgeableMajorFromTheLiveSupplierRefuses(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, 12);
    loop.setProtocolMajorSupplier(() -> 13);
    assertTrue(loop.forgeSlot(SLOT, bytes(4, 32), ONE, ONE).isEmpty());
    assertEquals(ForgeLoop.OutcomeReason.ERA_NOT_FORGEABLE, loop.lastDecision().reason());
  }

  /** Blake2b-256 of each major's forged {@code cardanoBlock}, captured at {@code 210f13ed6}. */
  private static final Map<Integer, String> GOLDEN_BLOCK_HASH =
      Map.of(
          9, "255a04c82f5014308eead44f02e7e9f58d6dc24fbd522ab547f4a0351895b3fa",
          10, "692afff8da0192d84e910ef5545a3671d9022ab05ea14861cb5fd8920c2a499d",
          11, "eadbc8e15a476a0e5ac46aac99ef48498652ce6014bee6d6880fc4addc788203",
          12, "85feb074f76350645ee9c4a99278bc8eaed4e31a698d6bc666fce488c0f04402");

  /**
   * (+) Majors 9–12 forge exactly the bytes the unfixed code forged. 12 is the live magic-164
   * major: the refusal must never fire on it, and its block must not change by one byte.
   */
  @Test
  void forgeableMajorsForgeByteIdenticallyToBefore(@TempDir Path dir) throws IOException {
    for (int major = 9; major <= 12; major++) {
      ForgeLoop loop = freshLoop(Files.createDirectory(dir.resolve("m" + major)), major);
      assertTrue(loop.forgeSlot(SLOT, bytes(4, 32), ONE, ONE).isPresent(), "major " + major);
      assertEquals(ForgeLoop.OutcomeReason.FORGED, loop.lastDecision().reason());
      byte[] block = loop.chainDb().tip().orElseThrow().body();
      assertEquals(
          GOLDEN_BLOCK_HASH.get(major),
          HexFormat.of().formatHex(Blake2b.hash256(block)),
          "major " + major + " must forge the same bytes as before the fix");
    }
  }
}
