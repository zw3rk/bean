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
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the <b>A-ERA-FORGE</b> follow-up (owner decision, 2026-09-26): a known pre-Conway
 * protocol major (0–8: Byron through Babbage) must refuse to forge, like a major with no era. bean
 * forges only Conway (arm 7) and Dijkstra (arm 8) blocks; at a pre-Conway major it signed a
 * Conway-shaped block stamped with a major whose era has another block format, which every peer
 * rejects.
 *
 * <p>Majors 9–12 (the live magic-164 producer forges 12) are pinned byte-identical by {@code
 * Regression_a_era_forge_refuses_an_unforgeable_major}.
 */
final class Regression_a_era_forge_refuses_pre_conway_majors {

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
   * (−) Every pre-Conway major refuses, signs nothing and stores nothing. Red before the fix: major
   * 0 forged a Conway block ({@code reason=FORGED}).
   */
  @Test
  void everyPreConwayMajorRefusesToForge(@TempDir Path dir) throws IOException {
    for (int major = 0; major <= 8; major++) {
      ForgeLoop loop = freshLoop(Files.createDirectory(dir.resolve("m" + major)), major);
      Optional<ForgeLoop.Forged> forged = loop.forgeSlot(SLOT, bytes(4, 32), ONE, ONE);
      assertTrue(forged.isEmpty(), "pre-Conway major " + major + " must not forge");
      assertTrue(loop.chainDb().tip().isEmpty(), "major " + major + ": nothing is appended");
      assertEquals(
          ForgeLoop.OutcomeReason.ERA_NOT_FORGEABLE,
          loop.lastDecision().reason(),
          "major " + major + ": the led slot is attributed to ERA_NOT_FORGEABLE");
    }
  }

  /** (−) The live protocol-major supplier path refuses a pre-Conway major as well. */
  @Test
  void aPreConwayMajorFromTheLiveSupplierRefuses(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, 12);
    loop.setProtocolMajorSupplier(() -> 8);
    assertTrue(loop.forgeSlot(SLOT, bytes(4, 32), ONE, ONE).isEmpty());
    assertEquals(ForgeLoop.OutcomeReason.ERA_NOT_FORGEABLE, loop.lastDecision().reason());
  }
}
