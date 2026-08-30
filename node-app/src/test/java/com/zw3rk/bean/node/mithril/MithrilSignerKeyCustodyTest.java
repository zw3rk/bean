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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link MithrilSignerKeyCustody}'s <b>load-only</b> lookup (hardening, {@code
 * lode/plan/bean-native-mithril.md} §6.6). {@link MithrilSignerKeyCustody#verificationKey(long)}
 * (via {@link MithrilSignerKeyCustody#blsSecretKey(long)}) generates <b>and persists</b> a fresh
 * key for any epoch it has not seen before — exactly right for registration (that IS how a new
 * epoch's key comes to exist), but wrong for the signer loop's <em>eligibility</em> check: asking
 * "is my key at the retrieval epoch in the signer set" about a past epoch bean never actually
 * registered under must never mint (and durably persist) a throwaway key just to answer "no".
 */
final class MithrilSignerKeyCustodyTest {

  @TempDir Path dir;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static MithrilSignerKeyCustody custodyOver(MithrilSignerKeyStore keyStore) {
    byte[] kesSeed = filled(32, 0x0a);
    byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(kesSeed));
    byte[] coldSk = filled(32, 0x0b);
    OperationalCert opcert = OperationalCert.issue(coldSk, hotKesVkey, 1L, 0L);
    return MithrilSignerKeyCustody.forForgeKeys(
        Sum6Kes.genKey(kesSeed),
        opcert,
        Ed25519.derivePublicKey(coldSk),
        "pool1loadonlylookupregression00000000000000000000000000",
        keyStore);
  }

  @Test
  void retrievalLookup_neverCreatesAKey() {
    MithrilSignerKeyStore keyStore = new MithrilSignerKeyStore(dir);
    MithrilSignerKeyCustody custody = custodyOver(keyStore);
    long epoch = 700L;

    assertTrue(
        custody.loadedVerificationKey(epoch).isEmpty(),
        "no key was ever registered for this epoch — the load-only lookup must report absent");
    assertFalse(
        Files.exists(keyStore.fileFor(epoch)),
        "the eligibility lookup must never mint (and persist) a key for a past epoch bean never"
            + " actually registered under");
  }

  @Test
  void loadedVerificationKey_findsAPersistedKeyFromAPriorProcess() {
    Path keysDir = dir.resolve("keys");
    long epoch = 701L;

    // Process 1: registration actually happens (blsSecretKey/verificationKey — the auto-creating
    // path), so a key is persisted for this epoch.
    MithrilSignerKeyStore store1 = new MithrilSignerKeyStore(keysDir);
    MithrilSignerKeyCustody custody1 = custodyOver(store1);
    byte[] registeredVk = custody1.verificationKey(epoch);
    assertTrue(Files.exists(store1.fileFor(epoch)), "registration persists the key");

    // Process 2 (a restart): a FRESH custody over the same dir must find the persisted key via the
    // load-only path — without regenerating (a fresh random IKM would give a different key).
    MithrilSignerKeyStore store2 = new MithrilSignerKeyStore(keysDir);
    MithrilSignerKeyCustody custody2 = custodyOver(store2);
    Optional<byte[]> loaded = custody2.loadedVerificationKey(epoch);
    assertTrue(loaded.isPresent(), "a restart's load-only lookup finds the persisted key");
    assertArrayEquals(
        registeredVk, loaded.get(), "the load-only lookup returns the SAME key, never a new one");
  }

  @Test
  void loadedVerificationKey_findsAnInProcessCachedKeyWithoutTouchingTheStore() {
    MithrilSignerKeyStore keyStore = new MithrilSignerKeyStore(dir);
    MithrilSignerKeyCustody custody = custodyOver(keyStore);
    long epoch = 702L;

    byte[] vk = custody.verificationKey(epoch); // registers/caches in-process (and persists)
    assertArrayEquals(
        vk,
        custody.loadedVerificationKey(epoch).orElseThrow(),
        "an already-cached epoch's key is found without needing the store at all");
  }
}
