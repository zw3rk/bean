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
package com.zw3rk.bean.testkit;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Wire builders for Dijkstra {@code sub_transactions} (transaction body key 23) fixtures — the one
 * place in the tree that spells those CBOR shapes.
 *
 * <p><b>Why it lives in testkit and not next to the decoder.</b> The fold this fixture family
 * exercises is spread across three modules: {@code ledger-dijkstra} decides a hierarchy, {@code
 * consensus} folds it into the UTxO and into σ, and {@code node-app} replays it from genesis.
 * {@code consensus} may not depend on {@code ledger-dijkstra} in any scope (both are ADR-0009 layer
 * 4), so a consensus test cannot reach that module's test sources; without a shared home each
 * module hand-rolls its own arm-8 block and the fixtures drift apart — the failure mode {@code
 * AdmissionRules} was created to end. {@code testkit} is layer 1 and every one of those modules
 * already has {@code testImplementation(project(":testkit"))}.
 *
 * <p><b>Pure CBOR, no ledger types.</b> testkit sits below {@code ledger-conway}, so all of this
 * is bytes in and bytes out; a caller that wants a signed witness set builds it in its own
 * module (the fold paths never check witnesses, so {@link #emptyWitnessSet()} is what the fold
 * tests use).
 * Every body is emitted as a canonical, ascending-key map, as the Dijkstra CDDL requires.
 */
public final class DijkstraSubTxWire {

  private DijkstraSubTxWire() {}

  // ---- primitives -----------------------------------------------------------------------------

  /** An {@code n}-byte array filled with {@code b} — deterministic, recognisable test material. */
  public static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A 29-byte CIP-19 enterprise payment address on the testnet (header {@code 0x60}). */
  public static byte[] enterpriseAddress() {
    byte[] a = filled(29, 0x11);
    a[0] = (byte) 0x60;
    return a;
  }

  /**
   * A 57-byte CIP-19 <b>base</b> address on the testnet — header {@code 0x00} (key payment, key
   * stake, testnet) followed by a 28-byte payment hash and a 28-byte <b>stake</b> hash. Use it when
   * a fixture's output must actually carry stake; {@link #enterpriseAddress()} carries none.
   */
  public static byte[] baseAddress(int paymentFill, int stakeFill) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) paymentFill);
    Arrays.fill(a, 29, 57, (byte) stakeFill);
    return a;
  }

  /** The 28-byte stake key hash inside {@link #baseAddress(int, int)}. */
  public static byte[] stakeKeyHash(int stakeFill) {
    return filled(28, stakeFill);
  }

  /** A 29-byte CIP-19 stake (reward) address on the testnet (header {@code 0xe0}). */
  public static byte[] rewardAddress(int fill) {
    byte[] a = filled(29, fill);
    a[0] = (byte) 0xe0;
    return a;
  }

  /** A Babbage/Conway map-form {@code TxOut} {@code {0: address, 1: coin}}. */
  public static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A one-element, 258-tagged {@code set<transaction_input>} holding {@code (txId, index)}. */
  public static byte[] inputSet(byte[] txId, long index) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId)
        .writeUInt(index)
        .toByteArray();
  }

  /** A one-element {@code [* transaction_output]} array holding {@code out}. */
  public static byte[] outputs(byte[]... outs) {
    CborWriter w = new CborWriter().writeArrayHeader(outs.length);
    for (byte[] out : outs) {
      w.writeEncoded(out);
    }
    return w.toByteArray();
  }

  /** A {@code withdrawals} map {@code {reward_account => coin}} with one entry. */
  public static byte[] withdrawals(byte[] rewardAccount, long coin) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeBytes(rewardAccount)
        .writeUInt(coin)
        .toByteArray();
  }

  /**
   * A one-element, 258-tagged {@code certificates} set holding the Conway {@code reg_cert}
   * {@code (7, stake_credential, coin)} — a stake registration with an explicit deposit.
   */
  public static byte[] stakeRegistrationCerts(byte[] stakeKeyHash, long deposit) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(7)
        .writeArrayHeader(2)
        .writeUInt(0) // credential: key hash
        .writeBytes(stakeKeyHash)
        .writeUInt(deposit)
        .toByteArray();
  }

  /** A {@code transaction_witness_set} carrying nothing — the fold paths never read witnesses. */
  public static byte[] emptyWitnessSet() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  // ---- bodies ---------------------------------------------------------------------------------

  /**
   * A {@code transaction_body} / {@code sub_transaction_body} from raw key→value CBOR, emitted with
   * ascending keys. The general builder every shape below is expressed in, so a new fixture never
   * needs a new hand-written map header.
   */
  public static byte[] body(Map<Integer, byte[]> fields) {
    Map<Integer, byte[]> ascending = new TreeMap<>(fields);
    CborWriter w = new CborWriter().writeMapHeader(ascending.size());
    for (Map.Entry<Integer, byte[]> field : ascending.entrySet()) {
      w.writeUInt(field.getKey()).writeEncoded(field.getValue());
    }
    return w.toByteArray();
  }

  /** A Conway-shaped body {@code {0: inputs, 1: outputs, 2: fee}} — no Dijkstra-only key. */
  public static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return body(
        Map.of(
            0, inputSet(inputTxId, index),
            1, outputs(txOut(address, coin)),
            2, new CborWriter().writeUInt(fee).toByteArray()));
  }

  /**
   * A {@code sub_transaction_body} {@code {0: inputs, 1: outputs}} — a sub level carries no fee
   * (key 2 is refused by presence at that level) and no collateral (keys 13/16/17).
   */
  public static byte[] subTransactionBody(byte[] inputTxId, long index, byte[] address, long coin) {
    return body(
        Map.of(
            0, inputSet(inputTxId, index),
            1, outputs(txOut(address, coin))));
  }

  /** Wrap a body + witness set + nil aux into a 3-element {@code (sub_)transaction}. */
  public static byte[] tx3(byte[] rawBody, byte[] rawWitnessSet) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWitnessSet)
        .writeNull()
        .toByteArray();
  }

  /** {@link #tx3} with {@link #emptyWitnessSet()} — the fold fixtures' sub-transaction form. */
  public static byte[] subTransaction(byte[] rawSubBody) {
    return tx3(rawSubBody, emptyWitnessSet());
  }

  /** The {@code sub_transactions} value: a non-empty, 258-tagged ordered set, in wire order. */
  public static byte[] subTransactionSet(List<byte[]> subTransactions) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(subTransactions.size());
    for (byte[] subTransaction : subTransactions) {
      w.writeEncoded(subTransaction);
    }
    return w.toByteArray();
  }

  /**
   * A parent body {@code {0: inputs, 1: outputs, 2: fee, 23: sub_transactions}} carrying the
   * already-encoded {@code sub_transaction}s in the order given — which is the order the ledger
   * folds them in ({@code OMap} is insert-ordered).
   */
  public static byte[] bodyWithSubTransactions(
      byte[] inputTxId,
      long index,
      byte[] address,
      long coin,
      long fee,
      List<byte[]> subTransactions) {
    return body(
        Map.of(
            0, inputSet(inputTxId, index),
            1, outputs(txOut(address, coin)),
            2, new CborWriter().writeUInt(fee).toByteArray(),
            23, subTransactionSet(subTransactions)));
  }

  // ---- blocks ---------------------------------------------------------------------------------

  /** The default issuer vkey for {@link #dijkstraRankingBlock} fixtures. */
  public static final byte[] ISSUER_VKEY = filled(32, 0xC0);

  /**
   * A 10-field Praos {@code header = [header_body, body_signature]} — the layout Conway and
   * Dijkstra share. Every field is a placeholder except the slot and the issuer vkey, which are the
   * only two any fold under test reads ({@code BlockHeader.issuerPoolId}).
   */
  public static byte[] praosHeader(long slot, byte[] issuerVkey) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash
        .writeBytes(issuerVkey) // 3 issuer_vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2) // 5 vrf_cert = [output, proof]
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(0) // 6 block_body_size
        .writeBytes(filled(32, 0x00)) // 7 block_body_hash
        .writeArrayHeader(4) // 8 operational_cert
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2) // 9 protocol_version
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77)) // body_signature (kes_signature)
        .toByteArray();
  }

  /**
   * An era-tagged Dijkstra <b>segregated</b> ranking block {@code [8, [header, tx_bodies,
   * tx_witness_sets, auxiliary_data, invalid_transactions, <leios>, <leios>]]} — the seven-element
   * shape a real magic-164 ranking block decodes to (verified against {@code
   * /leios/rb-81117-dijkstra.cbor}).
   *
   * @param txBodies the block's transaction bodies, in order
   * @param invalidTransactionIndices the block-relative indices of the phase-2-invalid transactions
   */
  public static byte[] dijkstraRankingBlock(
      long slot,
      byte[] issuerVkey,
      List<byte[]> txBodies,
      List<Integer> invalidTransactionIndices) {
    List<byte[]> witnesses = new java.util.ArrayList<>(txBodies.size());
    for (int i = 0; i < txBodies.size(); i++) {
      witnesses.add(emptyWitnessSet());
    }
    return dijkstraRankingBlock(slot, issuerVkey, txBodies, witnesses, invalidTransactionIndices);
  }

  /**
   * As {@link #dijkstraRankingBlock(long, byte[], List, List)}, with one witness set per body.
   * The fold reads a witness only to decide whether the level projection claims the transaction.
   */
  public static byte[] dijkstraRankingBlock(
      long slot,
      byte[] issuerVkey,
      List<byte[]> txBodies,
      List<byte[]> witnessSets,
      List<Integer> invalidTransactionIndices) {
    if (witnessSets.size() != txBodies.size()) {
      throw new IllegalArgumentException(
          "one witness set per body, got " + witnessSets.size() + " for " + txBodies.size());
    }
    CborWriter bodies = new CborWriter().writeArrayHeader(txBodies.size());
    CborWriter witnesses = new CborWriter().writeArrayHeader(txBodies.size());
    for (int i = 0; i < txBodies.size(); i++) {
      bodies.writeEncoded(txBodies.get(i));
      witnesses.writeEncoded(witnessSets.get(i));
    }
    CborWriter invalid = new CborWriter().writeArrayHeader(invalidTransactionIndices.size());
    for (int index : invalidTransactionIndices) {
      invalid.writeUInt(index);
    }
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // the Dijkstra cardanoBlock arm
        .writeArrayHeader(7)
        .writeEncoded(praosHeader(slot, issuerVkey))
        .writeEncoded(bodies.toByteArray()) // 0 transaction_bodies
        .writeEncoded(witnesses.toByteArray()) // 1 transaction_witness_sets
        .writeMapHeader(0) // 2 auxiliary_data_set
        .writeEncoded(invalid.toByteArray()) // 3 invalid_transactions
        .writeNull() // 4 leios_cert (StrictMaybe)
        .writeNull() // 5 peras_cert (StrictMaybe)
        .toByteArray();
  }

  /** {@link #dijkstraRankingBlock(long, byte[], List, List)} with every transaction valid. */
  public static byte[] dijkstraRankingBlock(long slot, List<byte[]> txBodies) {
    return dijkstraRankingBlock(slot, ISSUER_VKEY, txBodies, List.of());
  }
}
