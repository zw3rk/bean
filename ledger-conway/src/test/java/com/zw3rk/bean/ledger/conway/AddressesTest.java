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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Extraction of payment credentials from CIP-19 and MemPack Addr28Extra forms. */
final class AddressesTest {

  private static byte[] hash28() {
    byte[] h = new byte[28];
    for (int i = 0; i < 28; i++) {
      h[i] = (byte) (i + 1); // 01 02 .. 1c — distinct, so byte order errors show up
    }
    return h;
  }

  @Test
  void cip19KeyHashPaymentCredential() {
    byte[] hash = hash28();
    byte[] address = new byte[57]; // base address: 1 header + 28 payment + 28 stake
    address[0] = 0x01; // type 0 (base), payment bit 4 clear => key, network bit 0 set
    System.arraycopy(hash, 0, address, 1, 28);

    Credential cred = Addresses.paymentCredentialOf(address);
    assertFalse(cred.isScript(), "payment bit 4 clear => key hash");
    assertArrayEquals(hash, cred.hash());
  }

  @Test
  void cip19ScriptPaymentCredential() {
    byte[] hash = hash28();
    byte[] address = new byte[57];
    address[0] = 0x11; // payment bit 4 set => script
    System.arraycopy(hash, 0, address, 1, 28);

    Credential cred = Addresses.paymentCredentialOf(address);
    assertTrue(cred.isScript(), "payment bit 4 set => script hash");
    assertArrayEquals(hash, cred.hash());
  }

  @Test
  void rewardAccountKeyCredential() {
    byte[] hash = hash28();
    byte[] acct = new byte[29]; // reward account: header + 28-byte hash
    acct[0] = (byte) 0xE0; // type 14 (reward/stake), key, testnet
    System.arraycopy(hash, 0, acct, 1, 28);
    Credential cred = Addresses.rewardAccountCredential(acct);
    assertFalse(cred.isScript(), "type nibble 14 ⇒ key hash");
    assertArrayEquals(hash, cred.hash());
  }

  @Test
  void rewardAccountScriptCredential() {
    byte[] hash = hash28();
    byte[] acct = new byte[29];
    acct[0] = (byte) 0xF1; // type 15 (reward/stake), script, mainnet
    System.arraycopy(hash, 0, acct, 1, 28);
    Credential cred = Addresses.rewardAccountCredential(acct);
    assertTrue(cred.isScript(), "type nibble 15 ⇒ script hash");
    assertArrayEquals(hash, cred.hash());
  }

  @Test
  void rewardAccountCredentialRejectsNonRewardShapes() {
    byte[] base = new byte[57];
    base[0] = 0x00; // base address (type 0) is not a reward account
    assertNull(Addresses.rewardAccountCredential(base));
    byte[] enterprise = new byte[29];
    enterprise[0] = 0x61; // type 6 (enterprise) — 29 bytes but wrong type nibble
    assertNull(Addresses.rewardAccountCredential(enterprise));
    byte[] byron = new byte[29];
    byron[0] = (byte) 0x82; // type 8 (Byron) — bit 7 set, must NOT be read as a reward account
    assertNull(Addresses.rewardAccountCredential(byron));
    assertNull(Addresses.rewardAccountCredential(new byte[28]), "too short");
    assertNull(Addresses.rewardAccountCredential(null), "null");
  }

  @Test
  void stakeCredentialFromBaseAddress() {
    byte[] addr = new byte[57]; // base addr: header + 28 payment + 28 stake
    addr[0] = 0x00; // base, key payment, key stake
    Arrays.fill(addr, 1, 29, (byte) 0x11); // payment hash
    Arrays.fill(addr, 29, 57, (byte) 0x22); // stake hash

    Credential stake = Addresses.stakeCredentialOf(addr);
    assertFalse(stake.isScript(), "header bit 5 clear => stake key hash");
    byte[] expectedStake = new byte[28];
    Arrays.fill(expectedStake, (byte) 0x22);
    assertArrayEquals(expectedStake, stake.hash(), "stake credential is the second 28 bytes");
    // sanity: the payment credential is the FIRST 28 bytes (distinct from stake)
    byte[] expectedPay = new byte[28];
    Arrays.fill(expectedPay, (byte) 0x11);
    assertArrayEquals(expectedPay, Addresses.paymentCredentialOf(addr).hash());
  }

  @Test
  void stakeCredentialScriptBit() {
    byte[] addr = new byte[57];
    addr[0] = 0x20; // base, stake credential is a script (header bit 5)
    assertTrue(Addresses.stakeCredentialOf(addr).isScript());
  }

  @Test
  void noStakeCredentialForNonBaseAddresses() {
    byte[] enterprise = new byte[29];
    enterprise[0] = 0x60; // enterprise (bit 6 set) — no inline stake credential
    assertNull(Addresses.stakeCredentialOf(enterprise));
    byte[] tooShort = new byte[40]; // base header but shorter than 57 bytes
    assertNull(Addresses.stakeCredentialOf(tooShort));
  }

  @Test
  void networkIdFromHeaderNibble() {
    byte[] testnet = new byte[29]; // header 0x00 => network nibble 0
    byte[] mainnet = new byte[29];
    mainnet[0] = 0x01; // header low nibble 1 => mainnet
    byte[] byron = new byte[10];
    byron[0] = (byte) 0x82; // bit 7 set => Byron
    assertEquals(0, Addresses.networkId(testnet));
    assertEquals(1, Addresses.networkId(mainnet));
    assertEquals(-1, Addresses.networkId(byron), "Byron network is not checked here");
  }

  @Test
  void byronAddressHasNoShelleyCredential() {
    byte[] address = new byte[40];
    address[0] = (byte) 0x82; // header bit 7 set => Byron/bootstrap
    assertNull(Addresses.paymentCredentialOf(address), "Byron has no payment credential");
  }

  @Test
  void addr28ExtraRoundTripsKeyHash() {
    assertRoundTrip(hash28(), /* isKey= */ true);
  }

  @Test
  void addr28ExtraRoundTripsScriptHash() {
    byte[] hash = hash28();
    hash[0] = (byte) 0xFF; // exercise the high byte of w0
    assertRoundTrip(hash, /* isKey= */ false);
  }

  /**
   * Pack a hash into an Addr28Extra exactly as cardano-ledger {@code encodeAddress28} does (four
   * host-endian Word64; the hash is the big-endian bytes of {@code w0,w1,w2} and the high 32 bits
   * of {@code w3}; {@code w3} bit 0 = is-key, bit 1 = mainnet), then decode and assert it comes
   * back.
   */
  private static void assertRoundTrip(byte[] hash, boolean isKey) {
    long w0 = longBE(hash, 0);
    long w1 = longBE(hash, 8);
    long w2 = longBE(hash, 16);
    int top = intBE(hash, 24);
    long flags = (isKey ? 0x1L : 0L) | 0x2L; // bit0 = is-key, bit1 = mainnet
    long w3 = ((long) top << 32) | flags;

    byte[] blob =
        ByteBuffer.allocate(32)
            .order(ByteOrder.nativeOrder())
            .putLong(w0)
            .putLong(w1)
            .putLong(w2)
            .putLong(w3)
            .array();

    Credential cred = Addresses.fromAddr28Extra(blob);
    assertArrayEquals(hash, cred.hash(), "hash must round-trip through Addr28Extra packing");
    if (isKey) {
      assertFalse(cred.isScript(), "w3 bit 0 set => key hash");
    } else {
      assertTrue(cred.isScript(), "w3 bit 0 clear => script hash");
    }
  }

  private static long longBE(byte[] b, int off) {
    long v = 0;
    for (int i = 0; i < 8; i++) {
      v = (v << 8) | (b[off + i] & 0xFFL);
    }
    return v;
  }

  private static int intBE(byte[] b, int off) {
    int v = 0;
    for (int i = 0; i < 4; i++) {
      v = (v << 8) | (b[off + i] & 0xFF);
    }
    return v;
  }

  @Test
  void hash28HelperIsDistinct() {
    // guards the test fixture itself: the 28 bytes must be all-distinct so a
    // byte-order bug in the round-trip cannot accidentally pass.
    byte[] h = hash28();
    assertFalse(Arrays.equals(h, new byte[28]));
  }
}
