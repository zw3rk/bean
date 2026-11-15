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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * +/- coverage for {@link CompactUtxoMap}, the phase-2 soak's compact carried UTxO (NDC-R8): the
 * decoded entry equals what {@code LedgerValidator.entryOf} builds from the same output, for every
 * output shape the chain carries; the open-addressing table survives growth, probe-chain
 * collisions, backward-shift deletion and replacement; what the compact form cannot represent is
 * kept exactly as the full entry; and a Plutus spend of an output carried across blocks resolves
 * through it end to end.
 */
class CompactUtxoMapTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input in(int seed, long index) {
    return new Transaction.Input(
        Blake2b.hash256(new byte[] {(byte) seed, (byte) (seed >> 8)}), index);
  }

  private static byte[] baseAddress(int b, boolean payScript, boolean stakeScript) {
    byte[] a = new byte[57];
    a[0] = (byte) (0x01 | (payScript ? 0x10 : 0) | (stakeScript ? 0x20 : 0));
    Arrays.fill(a, 1, 29, (byte) b);
    Arrays.fill(a, 29, 57, (byte) (b + 1));
    return a;
  }

  private static byte[] enterpriseAddress(int b, boolean script) {
    byte[] a = new byte[29];
    a[0] = (byte) (script ? 0x71 : 0x61);
    Arrays.fill(a, 1, 29, (byte) b);
    return a;
  }

  private static byte[] pointerAddress() {
    // header 0x41 (pointer, key payment), 28-byte hash, then three variable-length naturals.
    byte[] a = new byte[32];
    a[0] = 0x41;
    Arrays.fill(a, 1, 29, (byte) 7);
    a[29] = 0x05; // slot
    a[30] = 0x01; // tx index
    a[31] = 0x02; // cert index
    return a;
  }

  private static MultiAsset assets(int policies, int namesPerPolicy) {
    Map<AssetId, BigInteger> q = new HashMap<>();
    for (int p = 0; p < policies; p++) {
      for (int n = 0; n < namesPerPolicy; n++) {
        q.put(
            new AssetId(filled(28, 0x30 + p), new byte[] {(byte) n, 0x41}),
            BigInteger.valueOf(1_000L * (p + 1) + n));
      }
    }
    return new MultiAsset(q);
  }

  private static Transaction.Output out(byte[] address, Transaction.Value value) {
    return new Transaction.Output(address, value);
  }

  private static Transaction.Output outDatum(
      byte[] address, Transaction.Value value, Transaction.Output.OutputDatum datum) {
    return new Transaction.Output(address, value, 0, 0, null, null, datum, 0);
  }

  /** The output shapes mainnet carries, plus the boundary cases of the encoding. */
  private static List<Transaction.Output> shapes() {
    List<Transaction.Output> l = new ArrayList<>();
    l.add(out(baseAddress(0x11, false, false), Transaction.Value.ada(1_000_000)));
    l.add(out(baseAddress(0x12, true, true), Transaction.Value.ada(0)));
    l.add(out(enterpriseAddress(0x13, false), Transaction.Value.ada(Long.MAX_VALUE)));
    l.add(out(enterpriseAddress(0x14, true), Transaction.Value.ada(-1L))); // raw 64-bit coin
    l.add(out(pointerAddress(), Transaction.Value.ada(5_000_000)));
    l.add(out(filled(5, 0x66), Transaction.Value.ada(3))); // malformed Shelley shape
    l.add(out(filled(3, 0x82), Transaction.Value.ada(3))); // 0x82 prefix, not a valid Byron address
    l.add(out(new byte[0], Transaction.Value.ada(3))); // empty address
    l.add(out(baseAddress(0x15, false, false), new Transaction.Value(2_000_000, assets(1, 1))));
    l.add(
        out(
            baseAddress(0x16, true, false),
            new Transaction.Value(2_000_000, assets(40, 6)))); // many policies and names
    Map<AssetId, BigInteger> big = new HashMap<>();
    big.put(
        new AssetId(filled(28, 1), new byte[0]),
        new BigInteger("340282366920938463463374607431768211455"));
    big.put(new AssetId(filled(28, 2), filled(32, 9)), BigInteger.ONE);
    l.add(out(baseAddress(0x17, false, false), new Transaction.Value(1, new MultiAsset(big))));
    l.add(
        outDatum(
            baseAddress(0x18, false, false),
            Transaction.Value.ada(1),
            new Transaction.Output.OutputDatum(filled(32, 0x21), null)));
    l.add(
        outDatum(
            baseAddress(0x19, false, false),
            Transaction.Value.ada(1),
            new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0xd8, 0x79, (byte) 0x80})));
    l.add(
        outDatum(
            enterpriseAddress(0x1a, true),
            new Transaction.Value(7, assets(3, 3)),
            new Transaction.Output.OutputDatum(null, filled(300, 0x55))));
    l.add(
        outDatum(
            enterpriseAddress(0x1b, true),
            Transaction.Value.ada(7),
            new Transaction.Output.OutputDatum(null, new byte[0])));
    return l;
  }

  @Test
  void everyOutputShapeDecodesToTheEntryOfTheOutput() {
    CompactUtxoMap map = new CompactUtxoMap(true); // verify mode also round-trips on every put
    List<Transaction.Output> shapes = shapes();
    for (int i = 0; i < shapes.size(); i++) {
      map.putOutput(in(i, i % 3), shapes.get(i));
    }
    assertEquals(shapes.size(), map.size());
    assertEquals(shapes.size(), map.compactSize(), "every shape here is exactly representable");
    assertEquals(0, map.overflowSize());
    for (int i = 0; i < shapes.size(); i++) {
      UtxoEntry want = LedgerValidator.entryOf(shapes.get(i));
      UtxoEntry got = map.get(in(i, i % 3));
      assertNotNull(got, "shape " + i);
      assertTrue(CompactUtxoMap.sameEntry(want, got), "shape " + i + ": " + want + " vs " + got);
      // The two fields the scripts see most, asserted directly as well.
      assertEquals(want.coin(), got.coin(), "coin " + i);
      assertEquals(want.assets(), got.assets(), "assets " + i);
      assertEquals(want.paymentCredential(), got.paymentCredential(), "payment " + i);
      assertEquals(want.stakingCredential(), got.stakingCredential(), "stake " + i);
    }
  }

  @Test
  void aStoredPointerAddressKeepsItsStakePointer() {
    CompactUtxoMap map = new CompactUtxoMap(true);
    Transaction.Output o = out(pointerAddress(), Transaction.Value.ada(5_000_000));
    map.putOutput(in(1, 0), o);
    UtxoEntry got = map.get(in(1, 0));
    assertNotNull(got.stakingPointer(), "pointer survives");
    assertEquals(LedgerValidator.entryOf(o).stakingPointer(), got.stakingPointer());
  }

  @Test
  void aMissedKeyIsNullAndRemovalIsExact() {
    CompactUtxoMap map = new CompactUtxoMap();
    Transaction.Output o = out(baseAddress(1, false, false), Transaction.Value.ada(9));
    map.putOutput(in(1, 0), o);
    assertNull(map.get(in(1, 1)), "same tx, other index");
    assertNull(map.get(in(2, 0)), "other tx");
    assertFalse(map.containsKey(in(1, 1)));
    assertTrue(map.containsKey(in(1, 0)));
    assertFalse(map.discard(in(1, 1)));
    assertEquals(1, map.size());
    assertTrue(map.discard(in(1, 0)));
    assertNull(map.get(in(1, 0)));
    assertEquals(0, map.size());
    assertFalse(map.discard(in(1, 0)), "second discard finds nothing");
  }

  @Test
  void replacingAnOutputKeepsOneEntryWithTheNewValue() {
    CompactUtxoMap map = new CompactUtxoMap();
    map.putOutput(in(1, 0), out(baseAddress(1, false, false), Transaction.Value.ada(1)));
    map.putOutput(in(1, 0), out(baseAddress(2, false, false), Transaction.Value.ada(2)));
    assertEquals(1, map.size());
    assertEquals(2, map.get(in(1, 0)).coin());
  }

  @Test
  void growthAndBackwardShiftDeletionMatchAReferenceMapUnderHeavyCollisions() {
    CompactUtxoMap map = new CompactUtxoMap();
    Map<Transaction.Input, Long> ref = new HashMap<>();
    Random rnd = new Random(42);
    // Tx ids that share their first 8 bytes hash to the same slot (the hash reads those 8 bytes
    // and the index), so each group is one long probe chain.
    List<Transaction.Input> keys = new ArrayList<>();
    for (int g = 0; g < 300; g++) {
      byte[] prefix = new byte[8];
      rnd.nextBytes(prefix);
      for (int k = 0; k < 40; k++) {
        byte[] id = new byte[32];
        rnd.nextBytes(id);
        System.arraycopy(prefix, 0, id, 0, 8);
        id[8] = (byte) k;
        id[9] = (byte) g;
        id[10] = (byte) (g >> 8);
        keys.add(new Transaction.Input(id, k % 3));
      }
    }
    for (int round = 0; round < 6; round++) {
      for (Transaction.Input k : keys) {
        if (rnd.nextInt(3) == 0) {
          long coin = rnd.nextInt(1_000_000);
          map.putOutput(k, out(enterpriseAddress(1, false), Transaction.Value.ada(coin)));
          ref.put(k, coin);
        } else if (rnd.nextInt(3) == 0) {
          boolean was = ref.remove(k) != null;
          assertEquals(was, map.discard(k));
        }
      }
      assertEquals(ref.size(), map.size(), "round " + round);
      for (Transaction.Input k : keys) {
        UtxoEntry e = map.get(k);
        Long want = ref.get(k);
        if (want == null) {
          assertNull(e, "round " + round);
        } else {
          assertNotNull(e, "round " + round + " lost " + k);
          assertEquals(want.longValue(), e.coin());
        }
      }
    }
    assertEquals(0, map.overflowSize());
  }

  @Test
  void aReferenceScriptOutputIsKeptAsTheFullEntry() {
    CompactUtxoMap map = new CompactUtxoMap(true);
    WitnessSet.PlutusScript script =
        new WitnessSet.PlutusScript(
            WitnessSet.PlutusScript.Language.V3, HEX.parseHex("450101002499"));
    Transaction.Output o =
        new Transaction.Output(
            baseAddress(3, false, false),
            Transaction.Value.ada(5),
            0,
            0,
            script,
            null,
            script.scriptHash(),
            null,
            script.cbor().length);
    map.putOutput(in(1, 0), o);
    assertEquals(0, map.compactSize());
    assertEquals(1, map.overflowSize());
    UtxoEntry got = map.get(in(1, 0));
    UtxoEntry want = LedgerValidator.entryOf(o);
    assertEquals(want.refScriptSize(), got.refScriptSize());
    assertEquals(want.referenceScript(), got.referenceScript());
    assertTrue(Arrays.equals(want.referenceScriptHash(), got.referenceScriptHash()));
    // A key lives in one place: replacing it with a plain output moves it to the compact form.
    map.putOutput(in(1, 0), out(baseAddress(4, false, false), Transaction.Value.ada(6)));
    assertEquals(1, map.compactSize());
    assertEquals(0, map.overflowSize());
    assertEquals(6, map.get(in(1, 0)).coin());
    assertEquals(1, map.size());
  }

  @Test
  void aFullEntryPutIsReturnedAsGivenAndReplacesACompactOne() {
    CompactUtxoMap map = new CompactUtxoMap();
    map.putOutput(in(1, 0), out(baseAddress(1, false, false), Transaction.Value.ada(1)));
    UtxoEntry seeded = UtxoEntry.ofCoin(77);
    UtxoEntry prior = map.put(in(1, 0), seeded);
    assertEquals(1, prior.coin(), "the prior compact entry is returned decoded");
    assertSame(seeded, map.get(in(1, 0)));
    assertEquals(1, map.size());
    assertEquals(0, map.compactSize());
    UtxoEntry removed = map.remove(in(1, 0));
    assertSame(seeded, removed);
    assertEquals(0, map.size());
  }

  @Test
  void keysTheCompactFormCannotHoldStillWork() {
    CompactUtxoMap map = new CompactUtxoMap();
    Transaction.Input shortId = new Transaction.Input(new byte[] {1, 2, 3}, 0);
    Transaction.Input hugeIndex = new Transaction.Input(Blake2b.hash256(new byte[] {9}), 1L << 40);
    Transaction.Input negIndex = new Transaction.Input(Blake2b.hash256(new byte[] {9}), -1);
    Transaction.Output o = out(baseAddress(1, false, false), Transaction.Value.ada(5));
    for (Transaction.Input k : List.of(shortId, hugeIndex, negIndex)) {
      assertNull(map.get(k));
      assertFalse(map.discard(k));
      map.putOutput(k, o);
      assertEquals(5, map.get(k).coin(), k.toString());
    }
    assertEquals(3, map.size());
    assertEquals(0, map.compactSize());
    for (Transaction.Input k : List.of(shortId, hugeIndex, negIndex)) {
      assertTrue(map.discard(k));
      assertNull(map.get(k));
    }
    assertEquals(0, map.size());
  }

  @Test
  void aCompactEntryIsFarSmallerThanADecodedOne() {
    CompactUtxoMap map = new CompactUtxoMap();
    int n = 20_000;
    for (int i = 0; i < n; i++) {
      map.putOutput(
          in(i, i & 3),
          out(baseAddress(i & 0x7f, false, false), Transaction.Value.ada(1_000_000L + i)));
    }
    // A decoded entry measured 795-935 B on mainnet (HeapProbe, chunks 1000-2400).
    assertEquals(n, map.size());
    long perEntry = map.compactBytesEstimate() / n;
    assertTrue(perEntry < 160, "compact bytes per base-address ada entry: " + perEntry);
  }

  // ── end to end through the soak ───────────────────────────────────────────

  /** A trivial V3 validator that ignores its argument and ends in unit. */
  private static WitnessSet.PlutusScript trivialV3Validator() {
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, HEX.parseHex("450101002499"));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(
      Transaction tx, WitnessSet ws, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, valid);
  }

  @Test
  void aScriptOutputCarriedFromAnEarlierBlockResolvesForALaterPlutusSpend() {
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    WitnessSet.PlutusScript validator = trivialV3Validator();
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x70; // enterprise, script payment credential
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);

    // Block 1: a plain tx creates the script-locked output (carried compactly).
    byte[] lockId = Blake2b.hash256(new byte[] {1});
    Transaction lock =
        new Transaction(
            lockId,
            List.of(new Transaction.Input(Blake2b.hash256(new byte[] {0}), 0)),
            List.of(new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))),
            0);
    WitnessSet none =
        new WitnessSet(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
    soak.checkConwayBlock(new ConwayBlockBody(List.of(blockTx(lock, none, true))));
    Transaction.Input locked = new Transaction.Input(lockId, 0);
    assertNotNull(soak.carried(locked), "the output is carried");
    assertEquals(1, soak.carriedUtxoSize());

    // Block 2: a Plutus tx spends it; the validator resolves from the compact carry.
    Transaction spend =
        new Transaction(
            Blake2b.hash256(new byte[] {2}),
            List.of(locked),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(1_000_000))),
            0);
    WitnessSet plutus =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(validator),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    new byte[] {0x00},
                    100_000_000,
                    100_000_000)));
    soak.checkConwayBlock(new ConwayBlockBody(List.of(blockTx(spend, plutus, true))));

    assertEquals(1, soak.conwayScriptTxs());
    assertEquals(
        1, soak.matched(), "the script ran against the entry decoded from the compact carry");
    assertEquals(0, soak.dangerous());
    assertEquals(0, soak.safeDirection());
    assertEquals(0, soak.threw());
    assertNull(soak.carried(locked), "the spent input left the carry");
    assertNotNull(soak.carried(new Transaction.Input(spend.txId(), 0)), "its output joined it");
    assertEquals(1, soak.carriedUtxoSize());
  }
}
