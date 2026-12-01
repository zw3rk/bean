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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.ScriptIntegrity;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.genesis.GenesisParamInputs;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * B4 test rig: the live magic-164 genesis files vendored by B1 ({@code genesis/live-d68984be}), the
 * B1 state built from them, the from-genesis mempool armed as the boot arms it, and builders for
 * signed standalone transactions of the shapes the B4 cases need. Test code only.
 */
final class B4Rig {

  static final byte[] SECRET = filled(32, 0x07);
  static final byte[] VKEY = Ed25519.derivePublicKey(SECRET);
  static final byte[] KEY_HASH = Blake2b.hash224(VKEY);

  /** A testnet enterprise address (header 0x60) paying to {@link #KEY_HASH}. */
  static final byte[] ADDR = keyAddress();

  /** A testnet base address (57 bytes) for outputs that need a script-style payee. */
  static final byte[] SCRIPT_PAYEE = scriptPayee();

  private B4Rig() {}

  static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] keyAddress() {
    byte[] a = new byte[29];
    a[0] = 0x60;
    System.arraycopy(KEY_HASH, 0, a, 1, 28);
    return a;
  }

  private static byte[] scriptPayee() {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 57, (byte) 0xCC);
    return a;
  }

  static String text(String file) throws Exception {
    try (InputStream in = B4Rig.class.getResourceAsStream("/genesis/live-d68984be/" + file)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  static ShelleyGenesis shelley() throws Exception {
    return ShelleyGenesis.parse(text("shelley-genesis.json"));
  }

  /** G: the parameters the from-genesis mempool runs on (before any cap schedule). */
  static ProtocolParams g() throws Exception {
    return shelley().protocolParams();
  }

  /** B1 built from the four live files. */
  static GenesisParamState b1State() throws Exception {
    return new GenesisParamState(
        GenesisPParams.build(
            GenesisParamInputs.parse(
                shelley(),
                text("alonzo-genesis.json"),
                text("conway-genesis.json"),
                text("dijkstra-genesis.json"))));
  }

  /** The from-genesis mempool as the boot arms it, over {@code utxo}, on a Dijkstra tip. */
  static Mempool armed(Map<Transaction.Input, UtxoEntry> utxo, long maxBytes) throws Exception {
    Mempool mempool = Mempool.witnessesValid(maxBytes);
    mempool.setDijkstraTip(() -> true);
    if (!FullNodeMain.armFromGenesisMempool(mempool, utxo, shelley(), 0)) {
      throw new IllegalStateException("from-genesis arming refused");
    }
    return mempool;
  }

  /** A funding input locked by {@link #KEY_HASH}. */
  static Transaction.Input fund(Map<Transaction.Input, UtxoEntry> utxo, int n, long coin) {
    Transaction.Input in = new Transaction.Input(filled(32, 0x10 + n), 0);
    utxo.put(in, new UtxoEntry(coin, Credential.keyHash(KEY_HASH), MultiAsset.EMPTY));
    return in;
  }

  // ------------------------------------------------------------------ encoders

  static byte[] inputs(Transaction.Input... ins) {
    CborWriter w = new CborWriter().writeArrayHeader(ins.length);
    for (Transaction.Input in : ins) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  /** Outputs to {@link #ADDR}, one per coin amount. */
  static byte[] outputs(long... coins) {
    CborWriter w = new CborWriter().writeArrayHeader(coins.length);
    for (long c : coins) {
      w.writeArrayHeader(2).writeBytes(ADDR).writeUInt(c);
    }
    return w.toByteArray();
  }

  static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  /** Reference inputs (body key 18): named UTxOs, read and not spent. */
  static byte[] refInputs(Transaction.Input... ins) {
    CborWriter w = new CborWriter().writeArrayHeader(ins.length);
    for (Transaction.Input in : ins) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  /** A signed standalone Conway-wire transaction {@code [body, wits, true, null]}. */
  static byte[] signed(Map<Integer, byte[]> bodyFields, Map<Integer, byte[]> extraWitnesses) {
    CborWriter body = new CborWriter().writeMapHeader(bodyFields.size());
    for (Map.Entry<Integer, byte[]> e : new TreeMap<>(bodyFields).entrySet()) {
      body.writeUInt(e.getKey()).writeEncoded(e.getValue());
    }
    byte[] rawBody = body.toByteArray();
    byte[] txId = Blake2b.hash256(rawBody);
    TreeMap<Integer, byte[]> wits = new TreeMap<>(extraWitnesses);
    wits.put(
        0,
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(VKEY)
            .writeBytes(Ed25519.sign(SECRET, txId))
            .toByteArray());
    CborWriter w = new CborWriter().writeMapHeader(wits.size());
    for (Map.Entry<Integer, byte[]> e : wits.entrySet()) {
      w.writeUInt(e.getKey()).writeEncoded(e.getValue());
    }
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(w.toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** A plain payment: spend {@code in}, pay {@code coins} to {@link #ADDR}, pay {@code fee}. */
  static byte[] pay(Transaction.Input in, long fee, long... coins) {
    Map<Integer, byte[]> body = new HashMap<>();
    body.put(0, inputs(in));
    body.put(1, outputs(coins));
    body.put(2, uint(fee));
    return signed(body, Map.of());
  }

  // ------------------------------------------------------------------ a Plutus transaction

  static final byte[] REDEEMER = {0x07};

  /**
   * The datum V1 spends carry: uint 0 as its own CBOR (valid Plutus Data the always-succeeds script
   * ignores). The full item encoding is hashed, so this must be the complete datum item, not a
   * payload to be string-wrapped.
   */
  static final byte[] V1_DATUM = new CborWriter().writeUInt(0).toByteArray();

  static WitnessSet.PlutusScript alwaysSucceedsV3() {
    byte[] flat =
        UplcFlatEncoder.encode(
            UplcParser.toDeBruijn(UplcParser.parse("(program 1.1.0 (lam ctx (con unit ())))")));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, new CborWriter().writeBytes(flat).toByteArray());
  }

  /**
   * An always-succeeding PlutusV1 spend validator: V1 is the only script language the allocated
   * major-8 genesis carries cost models for (its alonzo sibling serves PlutusV1 alone), so it is
   * the faithful script language for the workbench major-8 chains.
   */
  static WitnessSet.PlutusScript alwaysSucceedsV1() {
    // V1 spends apply (datum, redeemer, context): three lambdas, mirroring the ledger's calling
    // convention (a one-lambda body dies on the second application with "Cannot apply Con").
    byte[] flat =
        UplcFlatEncoder.encode(
            UplcParser.toDeBruijn(
                UplcParser.parse(
                    "(program 1.0.0 (lam datum (lam redeemer (lam ctx (con unit ())))))")));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V1, new CborWriter().writeBytes(flat).toByteArray());
  }

  /**
   * Spend a script-locked input with an always-succeeding V3 script, one redeemer of {@code
   * mem}/{@code steps} units, collateral {@code collateral}, paying {@code fee}. {@code sdhModels}
   * are the cost models the declared {@code script_data_hash} is computed over ({@code null}: a
   * 32-byte zero hash).
   */
  static byte[] plutusSpend(
      Transaction.Input spent,
      long spentCoin,
      Transaction.Input collateral,
      long fee,
      long mem,
      long steps,
      com.zw3rk.bean.ledger.conway.CostModels sdhModels,
      int major) {
    return plutusSpend(
        spent, spentCoin, new Transaction.Input[] {collateral}, fee, mem, steps, sdhModels, major);
  }

  static byte[] plutusSpend(
      Transaction.Input spent,
      long spentCoin,
      Transaction.Input[] collateral,
      long fee,
      long mem,
      long steps,
      com.zw3rk.bean.ledger.conway.CostModels sdhModels,
      int major) {
    WitnessSet.PlutusScript script = alwaysSucceedsV3();
    byte[] redeemers =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeEncoded(REDEEMER)
            .writeArrayHeader(2)
            .writeUInt(mem)
            .writeUInt(steps)
            .toByteArray();
    byte[] scripts =
        new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(script.cbor()).toByteArray();
    byte[] witnessForHash =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(5)
            .writeEncoded(redeemers)
            .writeUInt(7)
            .writeEncoded(scripts)
            .toByteArray();
    byte[] sdh =
        sdhModels == null
            ? filled(32, 0)
            : ScriptIntegrity.scriptDataHash(
                    witnessForHash, Set.of(WitnessSet.PlutusScript.Language.V3), sdhModels, major)
                .orElseThrow();
    Map<Integer, byte[]> body = new HashMap<>();
    body.put(0, inputs(spent));
    body.put(
        1,
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(SCRIPT_PAYEE)
            .writeUInt(spentCoin - fee)
            .toByteArray());
    body.put(2, uint(fee));
    body.put(11, new CborWriter().writeBytes(sdh).toByteArray());
    body.put(13, inputs(collateral));
    return signed(body, Map.of(5, redeemers, 7, scripts));
  }

  /** A script-locked funding input for {@link #plutusSpend}. */
  static Transaction.Input fundScript(Map<Transaction.Input, UtxoEntry> utxo, int n, long coin) {
    Transaction.Input in = new Transaction.Input(filled(32, 0x40 + n), 0);
    utxo.put(
        in,
        new UtxoEntry(
            coin, Credential.scriptHash(alwaysSucceedsV3().scriptHash()), MultiAsset.EMPTY));
    return in;
  }

  /**
   * A script-locked funding input for {@link #plutusSpendV1}, carrying the datum hash V1 spends
   * must resolve (upstream flags a datum-less input for {@code lang < PlutusV3}).
   */
  static Transaction.Input fundScriptV1(Map<Transaction.Input, UtxoEntry> utxo, int n, long coin) {
    Transaction.Input in = new Transaction.Input(filled(32, 0x50 + n), 0);
    utxo.put(
        in,
        new UtxoEntry(
            coin,
            Credential.scriptHash(alwaysSucceedsV1().scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            new Transaction.Output.OutputDatum(Blake2b.hash256(V1_DATUM), null)));
    return in;
  }

  /**
   * As {@link #plutusSpend}, but spending an {@link #alwaysSucceedsV1} input: tag-258 script sets
   * and map-form redeemers — the Conway shapes the birth-era decode floor admits at enacted major
   * 8. The output pays {@link #ADDR}.
   */
  static byte[] plutusSpendV1(
      Transaction.Input spent,
      long spentCoin,
      Transaction.Input collateral,
      long fee,
      long mem,
      long steps,
      com.zw3rk.bean.ledger.conway.CostModels sdhModels,
      int major) {
    WitnessSet.PlutusScript script = alwaysSucceedsV1();
    byte[] redeemers =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeEncoded(REDEEMER)
            .writeArrayHeader(2)
            .writeUInt(mem)
            .writeUInt(steps)
            .toByteArray();
    byte[] scripts =
        new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(script.cbor()).toByteArray();
    byte[] datums = new CborWriter().writeArrayHeader(1).writeEncoded(V1_DATUM).toByteArray();
    byte[] witnessForHash =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(4)
            .writeEncoded(datums)
            .writeUInt(5)
            .writeEncoded(redeemers)
            .writeUInt(7)
            .writeEncoded(scripts)
            .toByteArray();
    byte[] sdh =
        ScriptIntegrity.scriptDataHash(
                witnessForHash, Set.of(WitnessSet.PlutusScript.Language.V1), sdhModels, major)
            .orElseThrow();
    Map<Integer, byte[]> body = new HashMap<>();
    body.put(0, inputs(spent));
    body.put(1, outputs(spentCoin - fee));
    body.put(2, uint(fee));
    body.put(11, new CborWriter().writeBytes(sdh).toByteArray());
    body.put(13, inputs(collateral));
    // Witness key 3 is plutus_v1_script (key 7 is V3): a V1 script under key 7 decodes as V3,
    // whose language-tagged hash never matches the V1-locked input
    // (ExtraneousScriptWitnessesUTXOW).
    // Key 4 carries the datum the hash-locked V1 input resolves.
    return signed(body, Map.of(3, scripts, 4, datums, 5, redeemers));
  }

  /** A testnet stake reward account (header 0xE0) for {@link #KEY_HASH}. */
  static byte[] rewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    System.arraycopy(KEY_HASH, 0, a, 1, 28);
    return a;
  }

  /**
   * A payment that also carries one Info governance proposal with the declared {@code deposit}. The
   * input pays outputs + fee + deposit.
   */
  static byte[] payWithProposal(Transaction.Input in, long fee, long deposit, long... coins) {
    Map<Integer, byte[]> body = new HashMap<>();
    body.put(0, inputs(in));
    body.put(1, outputs(coins));
    body.put(2, uint(fee));
    body.put(
        20,
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(deposit)
            .writeBytes(rewardAccount())
            .writeArrayHeader(1)
            .writeUInt(6)
            .writeArrayHeader(2)
            .writeText("https://example.invalid/b4")
            .writeBytes(filled(32, 0x5A))
            .toByteArray());
    return signed(body, Map.of());
  }

  /**
   * A payment that also registers a DRep with the declared {@code deposit} (certificate tag 16).
   */
  static byte[] payWithDRepRegistration(
      Transaction.Input in, long fee, long deposit, long... coins) {
    Map<Integer, byte[]> body = new HashMap<>();
    body.put(0, inputs(in));
    body.put(1, outputs(coins));
    body.put(2, uint(fee));
    body.put(
        4,
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(16)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(KEY_HASH)
            .writeUInt(deposit)
            .writeNull()
            .toByteArray());
    return signed(body, Map.of());
  }

  /** The size the minimum fee is computed over: the 3-element (body, witnesses, aux) form. */
  static long minFeeSize(byte[] standaloneTx) {
    Mempool.Tx tx = Mempool.Tx.decode(standaloneTx, 12);
    byte[] aux = tx.rawAuxiliaryData();
    return 1L + tx.rawBody().length + tx.rawWitnessSet().length + (aux != null ? aux.length : 1L);
  }

  static String describe(Mempool.Result r) {
    if (r instanceof Mempool.Accepted a) {
      return "ACCEPTED " + java.util.HexFormat.of().formatHex(a.txId());
    }
    Mempool.Rejected j = (Mempool.Rejected) r;
    return "REJECTED " + j.reason();
  }
}
