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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The restart-durable per-epoch BLS keystore ({@link MithrilSignerKeyStore}). It underwrites the
 * two-epoch warm-up: a key stored in epoch {@code e} must survive a process restart so the signer
 * that signs in {@code e+2} presents the identical key it registered. These tests pin the atomic
 * store/load round-trip, that a <b>fresh</b> keystore instance (a restart) reads a prior instance's
 * key, corruption rejection (a torn write is never used as a key), and the retention prune.
 */
final class MithrilSignerKeyStoreTest {

  @TempDir Path dir;

  private static byte[] sk(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void storesAndLoadsAKeyAtomicallyByEpoch() {
    MithrilSignerKeyStore store = new MithrilSignerKeyStore(dir);
    assertTrue(store.load(500).isEmpty(), "an unseen epoch has no key");

    store.store(500, sk(0xA1));
    store.store(501, sk(0xB2));

    assertArrayEquals(sk(0xA1), store.load(500).orElseThrow(), "epoch 500 round-trips");
    assertArrayEquals(sk(0xB2), store.load(501).orElseThrow(), "epoch 501 round-trips");
    assertTrue(store.load(499).isEmpty(), "unrelated epochs stay absent");
  }

  @Test
  void aFreshKeystoreInstanceReadsAPriorInstancesKey() {
    // Simulate a restart: one instance writes, a brand-new instance over the same dir reads it.
    new MithrilSignerKeyStore(dir).store(700, sk(0x5C));
    MithrilSignerKeyStore afterRestart = new MithrilSignerKeyStore(dir);
    assertArrayEquals(
        sk(0x5C),
        afterRestart.load(700).orElseThrow(),
        "the warm-up key survives a restart (a new keystore instance)");
  }

  @Test
  void rejectsAWrongLengthKeyOnStoreAndIgnoresACorruptFileOnLoad() throws Exception {
    MithrilSignerKeyStore store = new MithrilSignerKeyStore(dir);
    assertThrows(
        IllegalArgumentException.class,
        () -> store.store(1, new byte[31]),
        "a non-32-byte key is refused at the door");

    // A torn/truncated on-disk file must read as empty, never as a partial key.
    Files.write(store.fileFor(2), new byte[16]);
    assertTrue(store.load(2).isEmpty(), "a wrong-length file is treated as corrupt (empty)");
  }

  @Test
  void pruneBelowDropsOldEpochsButKeepsTheWarmupWindow() {
    MithrilSignerKeyStore store = new MithrilSignerKeyStore(dir);
    for (long e = 300; e <= 305; e++) {
      store.store(e, sk((int) e));
    }
    store.pruneBelow(303);
    assertTrue(store.load(300).isEmpty(), "pruned below the window");
    assertTrue(store.load(302).isEmpty(), "pruned below the window");
    assertFalse(store.load(303).isEmpty(), "the window boundary is retained");
    assertFalse(store.load(305).isEmpty(), "the current epoch is retained");
  }
}
