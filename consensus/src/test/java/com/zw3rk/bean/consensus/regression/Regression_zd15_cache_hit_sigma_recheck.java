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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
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
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD15: a cache HIT still skips {@code isLeader} (#129) while the cache vouches for the σ, but
 * re-runs it on the cached cert when {@link ForgeLoop.LeaderVrfCache#sigmaAgrees} says the σ moved.
 * Ground truth is a poison cert that does not lead at a tiny f.
 */
final class Regression_zd15_cache_hit_sigma_recheck {

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static ForgeLoop freshLoop(Path dir) throws IOException {
    Files.createDirectories(dir);
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert =
        OperationalCert.issue(coldSecret, Sum6Kes.verificationKey(kes), 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(
        chainDb, vrf, Ed25519.derivePublicKey(coldSecret), opcert, kes, 129_600, 10, 0);
  }

  private static BlockForge.VrfCert poison() {
    byte[] output = new byte[64];
    Arrays.fill(output, (byte) 0xFF);
    byte[] proof = new byte[80];
    Arrays.fill(proof, (byte) 0x22);
    return new BlockForge.VrfCert(output, proof);
  }

  private static ForgeLoop.LeaderVrfCache cache(BlockForge.VrfCert cert, boolean sigmaAgrees) {
    return new ForgeLoop.LeaderVrfCache() {
      @Override
      public Optional<BlockForge.VrfCert> lookup(long slot, byte[] n, byte[] k) {
        return Optional.of(cert);
      }

      @Override
      public boolean sigmaAgrees(long slot, Ratio sigma) {
        return sigmaAgrees;
      }
    };
  }

  @Test
  void aHitWhoseSigmaAgreesStillSkipsIsLeader(@TempDir Path dir) throws IOException {
    Ratio sigma = Ratio.of(1, 1);
    Ratio f = Ratio.of(1, 1_000_000_000L);
    BlockForge.VrfCert poison = poison();
    assertFalse(BlockForge.isLeader(poison, sigma, f), "ground truth: not a leader");
    ForgeLoop loop = freshLoop(dir);
    loop.setLeaderVrfCache(cache(poison, true));
    assertTrue(loop.forgeSlot(100, bytes(4, 32), sigma, f).isPresent(), "(+) HIT keeps the skip");
  }

  @Test
  void aHitWhoseSigmaMovedReRunsIsLeaderAndVetoes(@TempDir Path dir) throws IOException {
    Ratio sigma = Ratio.of(1, 1);
    Ratio f = Ratio.of(1, 1_000_000_000L);
    ForgeLoop loop = freshLoop(dir);
    loop.setLeaderVrfCache(cache(poison(), false));
    assertFalse(
        loop.forgeSlot(100, bytes(4, 32), sigma, f).isPresent(),
        "(-) a σ the schedule did not decide with re-checks leadership live and does not forge");
  }
}
