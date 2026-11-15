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
package com.zw3rk.bean.ledger.dijkstra.regression;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The wire form of a Dijkstra transaction and of a two-level hierarchy, built field by field, with
 * the UTxO it spends and a validator over it.
 *
 * <p>A body is a definite map of the {@link Field}s a test names, in the order it names them, so a
 * test states exactly the keys its transaction carries. The parent spends {@link #PARENT_IN} and
 * the sub-transaction {@link #SUB_IN}; both are locked by the one key that signs every level
 * ({@link #SEED}), so the witness rule passes and the rule under test decides the verdict. The
 * validator has no protocol parameters and no network: the fee, size and minimum-UTxO rules are
 * off, and value conservation holds when a level pays out what it spends less the parent's {@link
 * #FEE}.
 */
final class HierarchyWire {

  private HierarchyWire() {}

  static final byte[] SEED = filled(32, 0x42);
  static final byte[] PARENT_IN = filled(32, 0xA1);
  static final byte[] SUB_IN = filled(32, 0xB2);
  static final long PARENT_COIN = 5_000_000L;
  static final long SUB_COIN = 3_000_000L;
  static final long FEE = 200_000L;

  /** A payment-only testnet address. */
  static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  /** One entry of a body map: its key and its value, already encoded. */
  record Field(int key, byte[] value) {}

  static byte[] vkey() {
    return Ed25519.derivePublicKey(SEED);
  }

  /** The hash of the key that signs every level. */
  static byte[] keyHash() {
    return Blake2b.hash224(vkey());
  }

  // ---- body fields ------------------------------------------------------------------------------

  /** A definite map of {@code fields}, in the order given. */
  static byte[] body(Field... fields) {
    CborWriter w = new CborWriter().writeMapHeader(fields.length);
    for (Field field : fields) {
      w.writeUInt(field.key()).writeEncoded(field.value());
    }
    return w.toByteArray();
  }

  /** Key 0: the one input {@code [txId, 0]}. */
  static Field inputs(byte[] txId) {
    return new Field(0, set(input(txId)));
  }

  /** {@code [txId, 0]}. */
  static byte[] input(byte[] txId) {
    return new CborWriter().writeArrayHeader(2).writeBytes(txId).writeUInt(0).toByteArray();
  }

  /** Key 1: one output of {@code coin} to {@link #ADDRESS}. */
  static Field outputs(long coin) {
    return new Field(
        1,
        new CborWriter()
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(ADDRESS)
            .writeUInt(1)
            .writeUInt(coin)
            .toByteArray());
  }

  /** Key 2: the fee. */
  static Field fee(long fee) {
    return new Field(2, new CborWriter().writeUInt(fee).toByteArray());
  }

  /** Key 7: {@code auxiliary_data_hash}. */
  static Field auxiliaryDataHash(byte[] hash) {
    return new Field(7, new CborWriter().writeBytes(hash).toByteArray());
  }

  /** Key 14: {@code guards}, a set of credentials. */
  static Field guards(byte[]... credentials) {
    return new Field(14, set(credentials));
  }

  /** Key 23: {@code sub_transactions}, a set of whole sub-transactions. */
  static Field subTransactions(byte[]... subTransactions) {
    return new Field(23, set(subTransactions));
  }

  /**
   * Key 24: {@code required_top_level_guards}, a map of credential to datum. {@code
   * credentialsAndDatums} alternates an encoded credential and its encoded datum.
   */
  static Field requiredTopLevelGuards(byte[]... credentialsAndDatums) {
    return new Field(24, guardMap(credentialsAndDatums));
  }

  /** The value of key 24 alone: {@code {credential => datum}}. */
  static byte[] guardMap(byte[]... credentialsAndDatums) {
    CborWriter w = new CborWriter().writeMapHeader(credentialsAndDatums.length / 2);
    for (byte[] item : credentialsAndDatums) {
      w.writeEncoded(item);
    }
    return w.toByteArray();
  }

  /** {@code #6.258([items])}. */
  static byte[] set(byte[]... items) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(items.length);
    for (byte[] item : items) {
      w.writeEncoded(item);
    }
    return w.toByteArray();
  }

  /** {@code [0, addr_keyhash]} over {@link #keyHash()}. */
  static byte[] keyHashCredential() {
    return credential(0, keyHash());
  }

  /** {@code [1, script_hash]}. */
  static byte[] scriptCredential(byte[] scriptHash) {
    return credential(1, scriptHash);
  }

  private static byte[] credential(int type, byte[] hash) {
    return new CborWriter().writeArrayHeader(2).writeUInt(type).writeBytes(hash).toByteArray();
  }

  static byte[] nil() {
    return new CborWriter().writeNull().toByteArray();
  }

  static byte[] uint(long value) {
    return new CborWriter().writeUInt(value).toByteArray();
  }

  static byte[] text(String value) {
    return new CborWriter().writeText(value).toByteArray();
  }

  static byte[] bytes(byte[] value) {
    return new CborWriter().writeBytes(value).toByteArray();
  }

  // ---- transactions -----------------------------------------------------------------------------

  /** {@code {0: [[vkey, signature]]}}, the signature of {@link #SEED} over the body's hash. */
  static byte[] vkeyWitnesses(byte[] rawBody) {
    return witnessSet(rawBody);
  }

  /** The vkey witness of {@link #SEED} over the body's hash (key 0), then {@code extra}. */
  static byte[] witnessSet(byte[] rawBody, Field... extra) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(1 + extra.length)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey())
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(rawBody)));
    for (Field field : extra) {
      w.writeUInt(field.key()).writeEncoded(field.value());
    }
    return w.toByteArray();
  }

  /** {@code [body, witness_set, nil]} signed by {@link #SEED}. */
  static byte[] signed(byte[] rawBody) {
    return transaction(rawBody, vkeyWitnesses(rawBody), null);
  }

  /** {@code [body, witness_set, auxiliary_data]} signed by {@link #SEED}. */
  static byte[] signed(byte[] rawBody, byte[] rawAuxiliaryData) {
    return transaction(rawBody, vkeyWitnesses(rawBody), rawAuxiliaryData);
  }

  /** {@code [body, witness_set, auxiliary_data / nil]}; a {@code null} third element is nil. */
  static byte[] transaction(byte[] rawBody, byte[] rawWitnessSet, byte[] rawAuxiliaryData) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeEncoded(rawBody);
    w.writeEncoded(rawWitnessSet);
    if (rawAuxiliaryData == null) {
      w.writeNull();
    } else {
      w.writeEncoded(rawAuxiliaryData);
    }
    return w.toByteArray();
  }

  /** The body of a sub-transaction that moves {@link #SUB_COIN} and carries {@code extra}. */
  static byte[] subBody(Field... extra) {
    return body(concat(new Field[] {inputs(SUB_IN), outputs(SUB_COIN)}, extra));
  }

  /**
   * The body of a parent that spends {@link #PARENT_COIN}, pays the {@link #FEE} and carries {@code
   * extra}: with {@link #subTransactions} it is a hierarchy, without it a single-level transaction.
   */
  static byte[] parentBody(Field... extra) {
    return body(
        concat(new Field[] {inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE)}, extra));
  }

  private static Field[] concat(Field[] head, Field[] tail) {
    Field[] all = Arrays.copyOf(head, head.length + tail.length);
    System.arraycopy(tail, 0, all, head.length, tail.length);
    return all;
  }

  // ---- state ------------------------------------------------------------------------------------

  /** {@link #PARENT_COIN} at the parent's input and {@link #SUB_COIN} at the sub-transaction's. */
  static Map<Transaction.Input, UtxoEntry> utxo() {
    Credential payment = Credential.keyHash(keyHash());
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(PARENT_IN, 0), new UtxoEntry(PARENT_COIN, payment, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(SUB_IN, 0), new UtxoEntry(SUB_COIN, payment, MultiAsset.EMPTY));
    return utxo;
  }

  /** A validator over {@code utxo} with no protocol parameters and no network. */
  static DijkstraLedgerValidator validator(Map<Transaction.Input, UtxoEntry> utxo) {
    return new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)));
  }

  static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
