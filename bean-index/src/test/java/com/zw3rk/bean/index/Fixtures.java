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
package com.zw3rk.bean.index;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small deterministic builders shared across bean-index tests. */
public final class Fixtures {

  private Fixtures() {}

  public static byte[] bytes(int len, int fill) {
    byte[] b = new byte[len];
    Arrays.fill(b, (byte) fill);
    return b;
  }

  /** A 32-byte transaction id / block hash filled with {@code fill}. */
  public static byte[] txId(int fill) {
    return bytes(32, fill);
  }

  /** A 32-byte hash. */
  public static byte[] hash32(int fill) {
    return bytes(32, fill);
  }

  /** A 28-byte credential / policy / script hash. */
  public static byte[] hash28(int fill) {
    return bytes(28, fill);
  }

  public static IndexPoint point(long slot, int hashFill) {
    return new IndexPoint(slot, hash32(hashFill));
  }

  /** An asset under a one-byte-repeated policy id with a UTF-8 asset name. */
  public static AssetId asset(int policyFill, String name) {
    return new AssetId(hash28(policyFill), name.getBytes(StandardCharsets.UTF_8));
  }

  /** A single-asset bundle of {@code qty}. */
  public static MultiAsset oneAsset(AssetId id, long qty) {
    Map<AssetId, BigInteger> m = new LinkedHashMap<>();
    m.put(id, BigInteger.valueOf(qty));
    return new MultiAsset(m);
  }

  /** A fake but well-formed Shelley base-address byte string (header + payment + stake). */
  public static byte[] baseAddress(int paymentFill, int stakeFill) {
    byte[] a = new byte[1 + 28 + 28];
    a[0] = 0x00; // type 0: payment key-hash + stake key-hash, testnet
    System.arraycopy(hash28(paymentFill), 0, a, 1, 28);
    System.arraycopy(hash28(stakeFill), 0, a, 29, 28);
    return a;
  }

  // ---- transaction / block builders ------------------------------------------------------------

  public static Transaction.Input input(int txidFill, long index) {
    return new Transaction.Input(txId(txidFill), index);
  }

  public static Transaction.Output adaOut(byte[] address, long coin) {
    return new Transaction.Output(address, Transaction.Value.ada(coin));
  }

  public static Transaction.Output assetOut(byte[] address, long coin, MultiAsset assets) {
    return new Transaction.Output(address, new Transaction.Value(coin, assets));
  }

  public static Transaction.Output datumOut(
      byte[] address, long coin, Transaction.Output.OutputDatum datum) {
    return new Transaction.Output(address, Transaction.Value.ada(coin), 0, 0, null, datum);
  }

  /** A plain transaction with no mint / certificates / collateral. */
  public static Transaction tx(
      int txidFill, List<Transaction.Input> inputs, List<Transaction.Output> outputs) {
    return new Transaction(txId(txidFill), inputs, outputs, 0L);
  }

  /** A transaction that mints/burns {@code mint}. */
  public static Transaction txMint(
      int txidFill,
      List<Transaction.Input> inputs,
      List<Transaction.Output> outputs,
      MultiAsset mint) {
    return new Transaction(
        txId(txidFill),
        inputs,
        outputs,
        0L,
        0L,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        mint);
  }

  /**
   * A 29-byte reward account (header {@code 0xE0} stake key-hash, testnet) over the stake
   * credential {@code hash28(stakeFill)} — the shape a {@code withdrawal} entry carries.
   */
  public static byte[] rewardAccount(int stakeFill) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0; // reward account, stake key-hash, testnet
    System.arraycopy(hash28(stakeFill), 0, a, 1, 28);
    return a;
  }

  /** A transaction that withdraws {@code entries} from reward accounts (tx_body key 5). */
  public static Transaction txWithdraw(int txidFill, List<Transaction.Withdrawal> entries) {
    long total = entries.stream().mapToLong(Transaction.Withdrawal::coin).sum();
    return new Transaction(
        txId(txidFill),
        List.of(), // inputs
        List.of(), // outputs
        0L, // fee
        total, // withdrawals sum (tx_body key 5)
        0L, // donation
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(), // requiredSigners
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(), // referenceInputs
        -1, // networkId (absent)
        -1L, // currentTreasuryValue (absent)
        List.of(), // requiredKeyWitnesses
        entries); // withdrawalEntries
  }

  /** A transaction carrying certificates (the count fields are irrelevant to the projection). */
  public static Transaction txCerts(int txidFill, List<Cert> certs) {
    return new Transaction(
        txId(txidFill),
        List.of(),
        List.of(),
        0L,
        0L,
        0L,
        new Certificates(0, 0, false, 0, 0, certs));
  }

  /** A transaction carrying governance (proposals + votes) for the projection's anchor feed. */
  public static Transaction txGov(int txidFill, Governance.TxGovernance governance) {
    return new Transaction(
        txId(txidFill),
        List.of(),
        List.of(),
        0L,
        0L,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        0,
        0L,
        List.of(),
        List.of(),
        List.of(),
        true,
        governance);
  }

  /** A transaction with collateral (for the phase-2-failed / invalid path). */
  public static Transaction txWithCollateral(
      int txidFill, List<Transaction.Output> outputs, Transaction.Collateral collateral) {
    return new Transaction(
        txId(txidFill), List.of(), outputs, 0L, 0L, 0L, Certificates.NONE, collateral);
  }

  public static WitnessSet emptyWits() {
    return new WitnessSet(List.of());
  }

  public static WitnessSet.PlutusScript plutusScript(
      WitnessSet.PlutusScript.Language lang, int fill) {
    return new WitnessSet.PlutusScript(lang, bytes(20, fill));
  }

  /** A validity-tagged block transaction with the given witness set + optional aux data. */
  public static BlockTransaction btx(Transaction tx, WitnessSet wits, byte[] aux, boolean valid) {
    return new BlockTransaction(tx, tx.txId(), wits, new byte[0], aux, valid);
  }

  /** A valid block transaction with an empty witness set and no metadata. */
  public static BlockTransaction btx(Transaction tx) {
    return btx(tx, emptyWits(), null, true);
  }
}
