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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * V12 of reports/ENV-SECURITY.md (WS71), Gate B half. Gate B ({@code LeiosEbValidatingGate}) folds
 * a certified closure through {@link LedgerHandleTxApplier#apply}, which decodes each entry with
 * {@code DijkstraTx.decodeTransaction}. Upstream voters decode the same entry with {@code
 * decodeDijkstraTopTx} (cardano-ledger {@code d93c6546}, {@code Dijkstra/Tx.hs:146-163}), which
 * accepts an indefinite record ending on the break and refuses only {@code is_valid = false}
 * ({@code :156}). Before the fix Gate B called an indefinite entry undecodable, so a ledger-bearing
 * closure was invalid (MONITOR: body only; ENFORCE: park) while upstream certified it.
 */
final class Regression_d_env_v12_gate_b_accepts_an_indefinite_envelope {

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long SLOT = 100;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] body(byte[] inputTxId, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }

  /** {@code 9f body wits [flag] null ff}; {@code flag == null} omits it. */
  private static byte[] indefinite(byte[] body, byte[] wits, Boolean flag) {
    CborWriter w = new CborWriter().beginIndefiniteArray().writeEncoded(body).writeEncoded(wits);
    if (flag != null) {
      w.writeBool(flag);
    }
    return w.writeNull().writeBreak().toByteArray();
  }

  private record Fixture(byte[] inputTxId, byte[] inAddr, byte[] rawBody, byte[] wits) {}

  private static Fixture fixture() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inAddr = enterprise(Blake2b.hash224(vkey));
    byte[] inputTxId = filled(32, 0xAB);
    byte[] rawBody = body(inputTxId, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11), 1_000_000, 170_000);
    return new Fixture(inputTxId, inAddr, rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
  }

  private static LsmUtxoStore settled(Path dir, Fixture f) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(f.inputTxId(), 0, txOut(f.inAddr(), 1_170_000), 5);
    s.flush(5);
    return s;
  }

  private static void assertGateBApplies(Path dir, byte[] entry) throws IOException {
    Fixture f = fixture();
    try (LsmUtxoStore s = settled(dir, f)) {
      LedgerHandle base = LedgerHandle.base(s);
      LedgerHandle next = new LedgerHandleTxApplier(SLOT).apply(base, entry);
      assertTrue(next.get(f.inputTxId(), 0).isEmpty(), "the input is spent");
      assertArrayEquals(
          ConwayTx.rawOutputs(f.rawBody()).get(0),
          next.get(Blake2b.hash256(f.rawBody()), 0).orElseThrow(),
          "the output is created under Blake2b-256 of the verbatim body");
    }
  }

  @Test
  void v12_gateBAppliesAnIndefiniteEnvelopeWithTheFlag(@TempDir Path dir) throws Exception {
    Fixture f = fixture();
    assertGateBApplies(dir, indefinite(f.rawBody(), f.wits(), true));
  }

  @Test
  void v12_gateBAppliesAnIndefiniteEnvelopeWithoutTheFlag(@TempDir Path dir) throws Exception {
    Fixture f = fixture();
    assertGateBApplies(dir, indefinite(f.rawBody(), f.wits(), null));
  }

  @Test
  void c6_gateBRefusesAnIndefiniteEnvelopeWithIsValidFalse(@TempDir Path dir) throws Exception {
    // S5 in a Dijkstra closure: "Value `false` not allowed for `isPhase2Valid`" upstream. Gate B's
    // defined decode failures are CborException / IllegalStateException (LeiosEbValidatingGate).
    Fixture f = fixture();
    byte[] s5 = indefinite(f.rawBody(), f.wits(), false);
    try (LsmUtxoStore s = settled(dir, f)) {
      LedgerHandle base = LedgerHandle.base(s);
      assertThrows(
          IllegalStateException.class, () -> new LedgerHandleTxApplier(SLOT).apply(base, s5));
      assertTrue(base.get(f.inputTxId(), 0).isPresent(), "the handle is not advanced");
    }
  }
}
