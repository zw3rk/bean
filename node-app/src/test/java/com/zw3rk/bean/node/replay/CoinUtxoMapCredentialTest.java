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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The 80-byte layout of {@link CoinUtxoMap}: an entry keeps its output's payment credential beside
 * its coin (C7, the required-witness rule of the import fold), through growth and through the
 * backward-shift deletion, and the 48-byte layout is what it was.
 */
final class CoinUtxoMapCredentialTest {

  private static byte[] txId(int n) {
    return Blake2b.hash256(new byte[] {(byte) n, (byte) (n >> 8), (byte) (n >> 16)});
  }

  private static byte[] credential(int n) {
    byte[] c = new byte[CoinUtxoMap.CREDENTIAL_BYTES];
    c[0] = (byte) (1 + n % 3); // KEY, SCRIPT or BOOTSTRAP
    System.arraycopy(Blake2b.hash224(new byte[] {(byte) n, (byte) (n >> 8), 7}), 0, c, 1, 28);
    return c;
  }

  @Test
  void anEntryGivesBackTheCredentialItWasPutWith() {
    CoinUtxoMap map = new CoinUtxoMap(8, true);
    assertTrue(map.keepsCredentials());
    map.put(txId(1), 0, 5_000_000L, credential(1));

    byte[] out = new byte[2 * CoinUtxoMap.CREDENTIAL_BYTES];
    assertEquals(5_000_000L, map.remove(txId(1), 0, out, CoinUtxoMap.CREDENTIAL_BYTES));
    assertArrayEquals(
        credential(1),
        Arrays.copyOfRange(out, CoinUtxoMap.CREDENTIAL_BYTES, out.length),
        "written at the offset asked for");
    assertArrayEquals(
        new byte[CoinUtxoMap.CREDENTIAL_BYTES],
        Arrays.copyOf(out, CoinUtxoMap.CREDENTIAL_BYTES),
        "and nowhere else");
    assertEquals(0, map.size());
  }

  @Test
  void aMissingKeyWritesNoCredential() {
    CoinUtxoMap map = new CoinUtxoMap(8, true);
    byte[] out = new byte[CoinUtxoMap.CREDENTIAL_BYTES];
    Arrays.fill(out, (byte) 0x55);

    assertEquals(CoinUtxoMap.NOT_FOUND, map.remove(txId(9), 0, out, 0));
    for (byte b : out) {
      assertEquals(0x55, b);
    }
  }

  @Test
  void anEntryPutWithoutACredentialAsksForNoSignature() {
    CoinUtxoMap map = new CoinUtxoMap(8, true);
    map.put(txId(1), 0, 7L, credential(1));
    assertEquals(7L, map.remove(txId(1), 0)); // frees a slot that held a credential
    map.put(txId(1), 0, 9L); // the same slot again, now without one

    byte[] out = credential(2);
    assertEquals(9L, map.remove(txId(1), 0, out, 0));
    assertEquals(OutputCredential.NONE, out[0], "no stale credential of the slot's last entry");
  }

  /** Random churn against a reference map: growth and backward shifts keep every credential. */
  @Test
  void credentialsSurviveGrowthAndDeletion() {
    CoinUtxoMap map = new CoinUtxoMap(8, true); // tiny: several resizes
    Map<Integer, Long> reference = new HashMap<>();
    Random random = new Random(91);
    byte[] out = new byte[CoinUtxoMap.CREDENTIAL_BYTES];
    for (int step = 0; step < 60_000; step++) {
      int n = random.nextInt(4_000);
      if (reference.containsKey(n) && random.nextBoolean()) {
        assertEquals(reference.remove(n), map.remove(txId(n), n % 5, out, 0), "coin of " + n);
        assertArrayEquals(credential(n), out, "credential of " + n);
      } else {
        long coin = random.nextInt(1_000_000);
        map.put(txId(n), n % 5, coin, credential(n));
        reference.put(n, coin);
      }
      assertEquals(reference.size(), map.size());
    }
    int[] seen = {0};
    map.forEachWithCredential(
        (txId, index, coin, credential) -> {
          seen[0]++;
          int n = -1;
          for (int candidate : reference.keySet()) {
            if (candidate % 5 == index && Arrays.equals(txId(candidate), txId)) {
              n = candidate;
              break;
            }
          }
          assertTrue(n >= 0, "an entry the reference does not hold");
          assertEquals(reference.get(n), coin);
          assertArrayEquals(credential(n), credential);
        });
    assertEquals(reference.size(), seen[0]);
  }

  @Test
  void theCoinLayoutKeepsItsFortyEightBytesAndIgnoresCredentials() {
    CoinUtxoMap coins = new CoinUtxoMap(8);
    CoinUtxoMap wide = new CoinUtxoMap(8, true);
    assertFalse(coins.keepsCredentials());
    assertEquals(16 * 48, coins.offHeapBytes());
    assertEquals(16 * 80, wide.offHeapBytes());

    coins.put(txId(1), 0, 5L, credential(1));
    byte[] out = new byte[CoinUtxoMap.CREDENTIAL_BYTES];
    Arrays.fill(out, (byte) 0x55);
    assertEquals(5L, coins.remove(txId(1), 0, out, 0));
    assertEquals(0x55, out[0], "a map of coins writes no credential");
  }

  @Test
  void anOutputsCredentialIsThePaymentPartOfItsAddress() {
    byte[] hash = Blake2b.hash224(new byte[] {1});
    for (int header : new int[] {0x00, 0x21, 0x41, 0x61}) { // base, base, pointer, enterprise
      byte[] address = new byte[header == 0x61 ? 29 : 57];
      address[0] = (byte) header;
      System.arraycopy(hash, 0, address, 1, 28);
      byte[] credential = OutputCredential.ofAddress(address);
      assertEquals(OutputCredential.KEY, credential[0], "header " + Integer.toHexString(header));
      assertArrayEquals(hash, Arrays.copyOfRange(credential, 1, 29));
    }
    for (int header : new int[] {0x10, 0x31, 0x51, 0x71}) {
      byte[] address = new byte[57];
      address[0] = (byte) header;
      System.arraycopy(hash, 0, address, 1, 28);
      assertEquals(
          OutputCredential.SCRIPT,
          OutputCredential.ofAddress(address)[0],
          "header " + Integer.toHexString(header));
    }
    assertEquals(
        OutputCredential.NONE,
        OutputCredential.ofAddress(new byte[] {(byte) 0xe1, 1, 2})[0],
        "a reward account is no output address");
    assertEquals(OutputCredential.NONE, OutputCredential.ofAddress(new byte[] {0x61, 1})[0]);
  }
}
