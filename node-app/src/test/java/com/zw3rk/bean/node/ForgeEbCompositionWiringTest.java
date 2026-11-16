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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.node.forge.ForgeEbComposition;
import com.zw3rk.bean.node.forge.ForgeEbComposition.Policy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The size policies of {@link ForgeEbComposition#select} over real decoded transactions, with the
 * edge extractors and the pass-state predicate ProducerWiring passes: reference-input and
 * collateral edges, and the non-UTxO pass-state chain (certificates, withdrawals).
 */
class ForgeEbCompositionWiringTest {

  private static byte[] filled(int n, int v) {
    byte[] b = new byte[n];
    Arrays.fill(b, (byte) v);
    return b;
  }

  /** Optional body parts of a test transaction. */
  private record Spec(
      byte[] spend,
      int extraOutputs,
      byte[] referenceInput,
      byte[] collateralInput,
      byte[] certificate,
      byte[] withdrawalAccount,
      long withdrawal) {}

  private static byte[] account(int v) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xe0;
    Arrays.fill(a, 1, 29, (byte) v);
    return a;
  }

  /**
   * An output address: a 29-byte enterprise address (header 0x60). The outputs used {@link
   * #account}, a reward-account header, which is not an output address; its unused header bit
   * fails the decode of an output (F4, as upstream's decodeAddrStateLenientT). Same length.
   */
  private static byte[] outputAddress(int v) {
    byte[] a = account(v);
    a[0] = 0x60;
    return a;
  }

  private static CborWriter input(CborWriter w, byte[] id) {
    return w.writeArrayHeader(2).writeBytes(id).writeUInt(0);
  }

  private static byte[] tx(Spec s) {
    int fields = 3;
    if (s.referenceInput != null) fields++;
    if (s.collateralInput != null) fields++;
    if (s.certificate != null) fields++;
    if (s.withdrawalAccount != null) fields++;
    CborWriter w = new CborWriter().writeMapHeader(fields);
    w.writeUInt(0).writeArrayHeader(1);
    input(w, s.spend);
    w.writeUInt(1).writeArrayHeader(1 + s.extraOutputs);
    for (int i = 0; i <= s.extraOutputs; i++) {
      w.writeMapHeader(2).writeUInt(0).writeBytes(outputAddress(7 + i)).writeUInt(1).writeUInt(5_000);
    }
    w.writeUInt(2).writeUInt(0);
    if (s.withdrawalAccount != null) {
      w.writeUInt(5).writeMapHeader(1).writeBytes(s.withdrawalAccount).writeUInt(s.withdrawal);
    }
    if (s.certificate != null) {
      w.writeUInt(4).writeArrayHeader(1).writeEncoded(s.certificate);
    }
    if (s.collateralInput != null) {
      w.writeUInt(13).writeArrayHeader(1);
      input(w, s.collateralInput);
    }
    if (s.referenceInput != null) {
      w.writeUInt(18).writeArrayHeader(1);
      input(w, s.referenceInput);
    }
    byte[] body = w.toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static Spec spec(int spend) {
    return new Spec(filled(32, spend), 0, null, null, null, null, 0);
  }

  private static Spec withExtra(Spec s, int extra) {
    return new Spec(
        s.spend, extra, s.referenceInput, s.collateralInput, s.certificate, s.withdrawalAccount,
        s.withdrawal);
  }

  private static byte[] stakeRegistration(int key) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, key))
        .toByteArray();
  }

  private static byte[] stakeDelegation(int key) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, key))
        .writeBytes(filled(28, 99))
        .toByteArray();
  }

  private static List<String> select(List<Mempool.Tx> txs, Policy p, long maxTxs, long maxBytes) {
    return ForgeEbComposition.select(
            txs,
            p,
            maxTxs,
            maxBytes,
            0,
            Mempool.Tx::size,
            ProducerWiring::producedKeys,
            ProducerWiring::dependencyInputKeys,
            ProducerWiring::spentInputRefs,
            ProducerWiring::readOnlyInputRefs,
            Mempool::touchesPassState)
        .items()
        .stream()
        .map(t -> hex(t.transaction().txId()).substring(0, 8))
        .toList();
  }

  private static String hex(byte[] b) {
    return java.util.HexFormat.of().formatHex(b);
  }

  private static String name(Mempool.Tx t) {
    return hex(t.transaction().txId()).substring(0, 8);
  }

  private static final Policy[] SIZE_POLICIES = {Policy.LARGEST_FIRST, Policy.SMALLEST_FIRST};

  @Test
  void aReferenceInputReaderFollowsItsProducerEvenWhenLarger() {
    Mempool.Tx parent = Mempool.Tx.decode(tx(spec(1)));
    byte[] parentId = parent.transaction().txId();
    Mempool.Tx reader =
        Mempool.Tx.decode(
            tx(
                withExtra(
                    new Spec(filled(32, 2), 0, parentId, null, null, null, 0), 6)));
    assertTrue(reader.size() > parent.size());
    for (Policy p : SIZE_POLICIES) {
      List<String> order = select(List.of(parent, reader), p, 0, 0);
      assertEquals(List.of(name(parent), name(reader)), order, p.toString());
    }
  }

  @Test
  void aCollateralConsumerFollowsItsProducerEvenWhenLarger() {
    Mempool.Tx parent = Mempool.Tx.decode(tx(spec(1)));
    byte[] parentId = parent.transaction().txId();
    Mempool.Tx consumer =
        Mempool.Tx.decode(
            tx(
                withExtra(
                    new Spec(filled(32, 2), 0, null, parentId, null, null, 0), 6)));
    assertTrue(consumer.size() > parent.size());
    for (Policy p : SIZE_POLICIES) {
      List<String> order = select(List.of(parent, consumer), p, 0, 0);
      assertEquals(List.of(name(parent), name(consumer)), order, p.toString());
    }
  }

  @Test
  void aReaderWhoseProducerIsNotTakenIsSkipped() {
    Mempool.Tx parent = Mempool.Tx.decode(tx(withExtra(spec(1), 6)));
    byte[] parentId = parent.transaction().txId();
    Mempool.Tx reader =
        Mempool.Tx.decode(tx(new Spec(filled(32, 2), 0, parentId, null, null, null, 0)));
    Mempool.Tx other = Mempool.Tx.decode(tx(spec(3)));
    long budget = reader.size() + other.size() + 1; // the parent does not fit
    assertTrue(parent.size() > budget);
    for (Policy p : SIZE_POLICIES) {
      List<String> order = select(List.of(parent, reader, other), p, 0, budget);
      assertEquals(List.of(name(other)), order, p.toString());
    }
  }

  @Test
  void registrationThenDelegationKeepsMempoolOrderUnderBothSizePolicies() {
    Mempool.Tx registration =
        Mempool.Tx.decode(
            tx(new Spec(filled(32, 1), 0, null, null, stakeRegistration(5), null, 0)));
    Mempool.Tx delegation =
        Mempool.Tx.decode(
            tx(
                withExtra(
                    new Spec(filled(32, 2), 0, null, null, stakeDelegation(5), null, 0), 6)));
    assertTrue(Mempool.touchesPassState(registration));
    assertTrue(Mempool.touchesPassState(delegation));
    assertTrue(delegation.size() > registration.size());
    for (Policy p : SIZE_POLICIES) {
      assertEquals(
          List.of(name(registration), name(delegation)),
          select(List.of(registration, delegation), p, 0, 0),
          p.toString());
    }
  }

  @Test
  void aDrainThenAZeroWithdrawalKeepsMempoolOrderUnderBothSizePolicies() {
    byte[] acct = account(9);
    Mempool.Tx drain =
        Mempool.Tx.decode(tx(new Spec(filled(32, 1), 0, null, null, null, acct, 100)));
    Mempool.Tx zero =
        Mempool.Tx.decode(
            tx(withExtra(new Spec(filled(32, 2), 0, null, null, null, acct, 0), 6)));
    assertTrue(Mempool.touchesPassState(drain));
    for (Policy p : SIZE_POLICIES) {
      assertEquals(
          List.of(name(drain), name(zero)),
          select(List.of(drain, zero), p, 0, 0),
          p.toString());
    }
  }

  @Test
  void aSkippedPassStateTxDropsTheLaterNonUtxoDependent() {
    byte[] acct = account(9);
    Mempool.Tx drain =
        Mempool.Tx.decode(
            tx(withExtra(new Spec(filled(32, 1), 0, null, null, null, acct, 100), 6)));
    Mempool.Tx zero =
        Mempool.Tx.decode(tx(new Spec(filled(32, 2), 0, null, null, null, acct, 0)));
    Mempool.Tx plain = Mempool.Tx.decode(tx(spec(3)));
    long budget = zero.size() + plain.size() + 1; // the drain does not fit
    assertTrue(drain.size() > budget);
    for (Policy p : SIZE_POLICIES) {
      List<String> order = select(List.of(drain, zero, plain), p, 0, budget);
      assertEquals(List.of(name(plain)), order, p.toString());
    }
  }

  @Test
  void aPlainTxIsNotPassState() {
    assertFalse(Mempool.touchesPassState(Mempool.Tx.decode(tx(spec(1)))));
    List<Mempool.Tx> none = new ArrayList<>();
    assertTrue(select(none, Policy.LARGEST_FIRST, 0, 0).isEmpty());
  }
}
