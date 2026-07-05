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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #133 forge speed lever L2: {@link ForgeLoop#forgeSlot} reads the chain tip <b>once</b> per forge
 * and shares it with the forgeable (veto) gate, then builds on the tip the gate returns — rather
 * than the gate reading the tip and forgeSlot re-reading it again. Sharing the one read removes the
 * redundant per-forge {@code chainDb.tip()} reads on the announce-critical path.
 *
 * <p>The observable contract (synthetic ground truth, no oracle):
 *
 * <ul>
 *   <li><b>share</b> — the gate is handed exactly the tip forgeSlot read;
 *   <li><b>build on the returned tip</b> — a gate that returns a <em>fresher</em> tip (the enforce
 *       late-spin's job) makes the forge build on THAT tip, not on a re-read (RED before the fix,
 *       which re-read the chain tip and ignored the gate's);
 *   <li><b>veto</b> — a SKIP verdict leaves the chain untouched.
 * </ul>
 *
 * <p>The companion {@code LateForgeSpinnerTest.readsTheTipSnapshotOncePerDecisionIteration} pins
 * the other half — the veto spinner reads the tip once per iteration — with the fresh/stale/veto
 * decision parity the existing spinner tests already cover.
 */
final class Regression_133_veto_gate_single_tip_read {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** A fresh forge loop over an empty ChainDB with deterministic pool keys (Conway major 10). */
  private static ForgeLoop freshLoop(Path dir) throws IOException {
    Files.createDirectories(dir);
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 10, 0);
  }

  @Test
  void forgeSlotHandsItsSingleChainTipReadToTheGate(@TempDir Path dir) throws IOException {
    // The "share": forgeSlot reads the chain tip and passes THAT to the gate. Pre-forge one block
    // (default gate), then a recording gate must be handed exactly that tip (block 0's
    // number+hash).
    ForgeLoop loop = freshLoop(dir);
    byte[] nonce = bytes(4, 32);
    Ratio one = Ratio.of(1, 1);
    ForgeLoop.Forged first = loop.forgeSlot(100, nonce, one, one).orElseThrow(); // default gate

    AtomicReference<Optional<StoredBlock>> seen = new AtomicReference<>();
    loop.setForgeableGate(
        (slot, tip) -> {
          seen.set(tip);
          return ForgeLoop.Verdict.forgeOn(tip);
        });
    loop.forgeSlot(200, nonce, one, one).orElseThrow();

    assertTrue(seen.get().isPresent(), "the gate is handed the current chain tip");
    assertEquals(first.blockNo(), seen.get().get().blockNo(), "…exactly the tip forgeSlot read");
    assertArrayEquals(first.hash(), seen.get().get().hash(), "…by hash");
  }

  @Test
  void forgeSlotBuildsOnTheTipTheGateReturns(@TempDir Path dir) throws IOException {
    // "Build on the returned tip" (the enforce late-spin returns a fresher tip than forgeSlot first
    // read). Over an EMPTY chain, a gate that substitutes a tip at block 5 must make the forged
    // block number 6 (built on the substitute), not 0 (built on the real empty tip). RED before the
    // fix: forgeSlot re-read the chain tip and ignored verdict.tip() ⇒ block 0.
    ForgeLoop loop = freshLoop(dir);
    byte[] nonce = bytes(4, 32);
    Ratio one = Ratio.of(1, 1);

    byte[] fakeHash = new byte[32];
    Arrays.fill(fakeHash, (byte) 0xAB);
    StoredBlock substitute = new StoredBlock(5L, 42L, fakeHash, new byte[0], new byte[0]);
    loop.setForgeableGate((slot, tip) -> ForgeLoop.Verdict.forgeOn(Optional.of(substitute)));

    ForgeLoop.Forged forged = loop.forgeSlot(100, nonce, one, one).orElseThrow();
    assertEquals(
        6L, forged.blockNo(), "forgeSlot built on the gate's substituted tip (block 5 → 6)");
    assertArrayEquals(fakeHash, forged.prevHash(), "…and used its hash as the parent");
  }

  @Test
  void aSkipVerdictVetoesTheSlotAndLeavesTheChainUntouched(@TempDir Path dir) throws IOException {
    // The veto case: a SKIP verdict forges nothing and the chain stays empty (byte-identical to the
    // old false-predicate skip).
    ForgeLoop loop = freshLoop(dir);
    loop.setForgeableGate((slot, tip) -> ForgeLoop.Verdict.skip());
    assertFalse(
        loop.forgeSlot(100, bytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).isPresent(),
        "a SKIP verdict forges nothing");
    assertTrue(loop.chainDb().tip().isEmpty(), "the chain stays untouched");
  }
}
