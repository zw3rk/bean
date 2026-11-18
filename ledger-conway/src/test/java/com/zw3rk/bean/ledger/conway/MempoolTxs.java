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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * HC29: builds a {@link Mempool.Tx} that carries real CBOR for a test's hand-built {@link
 * Transaction}. The mempool's validation-only constructor (no raw bytes) is gone, because admission
 * skipped feesOK, the auxiliary-data hash and the script-integrity rule for such a tx.
 *
 * <p>The body is serialised field by field from the typed transaction (canonical Conway map,
 * ascending keys; the parts through {@link ConwayEncoders}) and the witness set likewise; the
 * standalone transaction is then <b>decoded</b> with {@link Mempool.Tx#decode(byte[], int)}, so the
 * returned value is exactly what the mempool would hold for those bytes: its id is Blake2b-256 of
 * the body, its outputs carry their real serialized sizes, and a full rebuild (which re-decodes
 * held transactions) changes nothing. The decoded transaction is then compared with the typed one
 * on every field the body carries; a field the encoder cannot express (a deposit summary without
 * its certificates, a withdrawal total without entries, a built pool registration with relays)
 * fails loudly instead of yielding a body that disagrees with the test's transaction.
 *
 * <p>The typed {@code txId} is ignored: chain a dependent transaction on {@code
 * parent.transaction().txId()} or {@link #txId(Transaction)}. Kept in sync with the copies in the
 * node-app and consensus test trees (no shared test classpath exists between the modules).
 */
public final class MempoolTxs {

  private MempoolTxs() {}

  /** The Conway protocol major the decode defaults to. */
  public static final int CONWAY_MAJOR = 10;

  private static final HexFormat HEX = HexFormat.of();

  /**
   * The smallest transaction a relaxed mempool admits: no inputs, one {@code coin} output to a
   * no-credential (bootstrap-header) address. Distinct {@code coin} give distinct transactions.
   */
  public static Transaction minimal(long coin) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.noCredential();
    return new Transaction(
        new byte[32],
        List.of(),
        List.of(new Transaction.Output(address, Transaction.Value.ada(coin))),
        0);
  }

  /** A held tx for {@code tx} with an empty witness set. */
  public static Mempool.Tx of(Transaction tx) {
    return builder(tx).build();
  }

  /** A held tx for {@code tx} witnessed by {@code witnessSet}. */
  public static Mempool.Tx of(Transaction tx, WitnessSet witnessSet) {
    return builder(tx).witnesses(witnessSet).build();
  }

  /** As {@link #of(Transaction, WitnessSet)}, decoded at {@code protocolMajor}. */
  public static Mempool.Tx of(Transaction tx, WitnessSet witnessSet, int protocolMajor) {
    return builder(tx).witnesses(witnessSet).protocolMajor(protocolMajor).build();
  }

  /**
   * A held tx with an empty witness set but a vkey witness, over its real id, for every key hash
   * its body requires (certificate, withdrawal and voter credentials; required signers). Each must
   * be a {@link #keyHash(int)} of the test key ring — a credential no test key owns cannot be
   * witnessed, and refusing it says so.
   */
  public static Mempool.Tx signedOf(Transaction tx) {
    return builder(tx).signRequired().build();
  }

  /** As {@link #signedOf(Transaction)}, keeping {@code witnessSet}'s own witnesses. */
  public static Mempool.Tx signedOf(Transaction tx, WitnessSet witnessSet) {
    return builder(tx).witnesses(witnessSet).signRequired().build();
  }

  /** The held tx the mempool decodes from {@code rawBody} witnessed by {@code witnessSet}. */
  public static Mempool.Tx decode(byte[] rawBody, WitnessSet witnessSet) {
    return Mempool.Tx.decode(
        TxEnvelope.conway(rawBody, witnessSet(witnessSet), true, null), CONWAY_MAJOR);
  }

  /**
   * A held tx from its real body bytes and a typed witness set, without decoding the standalone
   * transaction — for a witness set the PV 9 decoder refuses (a present but empty key 2, a
   * malformed bootstrap item) that a test feeds to the typed admission rules. {@code tx} must be
   * the decode of {@code rawBody}; the witness bytes are {@link #witnessSet}'s encoding of {@code
   * witnessSet}.
   */
  public static Mempool.Tx ofParts(Transaction tx, byte[] rawBody, WitnessSet witnessSet) {
    if (!Arrays.equals(tx.txId(), Blake2b.hash256(rawBody))) {
      throw new IllegalArgumentException(
          "MempoolTxs: the transaction is not the decode of rawBody");
    }
    byte[] rawWitnessSet = witnessSet(witnessSet);
    byte[] standalone = TxEnvelope.conway(rawBody, rawWitnessSet, true, null);
    return new Mempool.Tx(
        tx, witnessSet, rawBody, rawWitnessSet, null, standalone, true, standalone.length);
  }

  /**
   * A held tx for a typed transaction the PV 9 decoder refuses to produce (two equal certificates
   * in the {@code OSet}, which a test feeds to the typed certificate rules): its raw parts are the
   * encoding of {@code tx}, and its typed form is {@code tx} itself with the real id (Blake2b-256
   * of that body). Not decoded, so the derived witness needs are {@code tx}'s own.
   */
  public static Mempool.Tx undecoded(Transaction tx, WitnessSet witnessSet) {
    byte[] rawBody = body(tx);
    byte[] rawWitnessSet = witnessSet(witnessSet);
    byte[] standalone = TxEnvelope.conway(rawBody, rawWitnessSet, true, null);
    return new Mempool.Tx(
        withId(tx, Blake2b.hash256(rawBody)),
        witnessSet,
        rawBody,
        rawWitnessSet,
        null,
        standalone,
        true,
        standalone.length);
  }

  /** {@code tx} with {@code txId} as its id, every other component unchanged. */
  public static Transaction withId(Transaction tx, byte[] txId) {
    return new Transaction(
        txId,
        tx.inputs(),
        tx.outputs(),
        tx.fee(),
        tx.withdrawals(),
        tx.donation(),
        tx.certificates(),
        tx.collateral(),
        tx.requiredSigners(),
        tx.validityInterval(),
        tx.mint(),
        tx.referenceInputs(),
        tx.networkId(),
        tx.currentTreasuryValue(),
        tx.requiredKeyWitnesses(),
        tx.withdrawalEntries(),
        tx.requiredScriptWitnesses(),
        tx.hasGovernanceActions(),
        tx.governance(),
        tx.currentTreasuryValuePresent(),
        tx.directDeposits(),
        tx.accountReads());
  }

  // ---- the test key ring ------------------------------------------------------------------

  /** A deterministic Ed25519 test key: secret {@code seed} repeated 32 times. */
  public record TestKey(byte[] secret, byte[] vkey, byte[] hash) {
    /** The vkey witness of this key over {@code txId}. */
    public WitnessSet.VkeyWitness sign(byte[] txId) {
      return new WitnessSet.VkeyWitness(vkey, Ed25519.sign(secret, txId));
    }
  }

  private static final TestKey[] RING = new TestKey[256];
  private static final Map<String, TestKey> BY_HASH = new HashMap<>();

  static {
    for (int seed = 0; seed < RING.length; seed++) {
      byte[] secret = new byte[32];
      Arrays.fill(secret, (byte) seed);
      byte[] vkey = Ed25519.derivePublicKey(secret);
      RING[seed] = new TestKey(secret, vkey, Blake2b.hash224(vkey));
      BY_HASH.put(HEX.formatHex(RING[seed].hash()), RING[seed]);
    }
  }

  /** The test key of {@code seed} (0..255). */
  public static TestKey key(int seed) {
    return RING[seed & 0xFF];
  }

  /** The 28-byte key hash of test key {@code seed}: a credential {@link #signedOf} can witness. */
  public static byte[] keyHash(int seed) {
    return key(seed).hash().clone();
  }

  /**
   * The fixtures' spender (F4): test key {@code 0x80}. A fixture output that a later transaction
   * spends pays {@link #spenderAddress()} and the spending transaction carries this key's vkey
   * witness ({@link #ofSpender}, {@link #spenderWitnessSet}). The fixtures used a "no credential"
   * header {@code 0x80} address for this, spendable with no witness; an unused header bit fails
   * the decode of an output now (as upstream), and every real address needs a witness to spend.
   */
  public static TestKey spender() {
    return key(0x80);
  }

  /** The testnet enterprise address of {@link #spender()}'s key hash (header {@code 0x60}). */
  public static byte[] spenderAddress() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(spender().hash(), 0, address, 1, 28);
    return address;
  }

  /** The witness set CBOR {@code {0: [[vkey, signature]]}} of {@link #spender()} over a body. */
  public static byte[] spenderWitnessSet(byte[] rawBody) {
    WitnessSet.VkeyWitness w = spender().sign(Blake2b.hash256(rawBody));
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(w.vkey())
        .writeBytes(w.signature())
        .toByteArray();
  }

  /** A held tx for {@code tx} witnessed by {@link #spender()} over its real id. */
  public static Mempool.Tx ofSpender(Transaction tx) {
    return builder(tx)
        .witnesses(new WitnessSet(List.of(spender().sign(txId(tx)))))
        .build();
  }

  /** A held tx whose witnesses are made over its real id (e.g. vkey signatures of the body). */
  public static Mempool.Tx signed(Transaction tx, Function<byte[], WitnessSet> witnesses) {
    return builder(tx).witnesses(witnesses.apply(txId(tx))).build();
  }

  /** The real transaction id of {@code tx}: Blake2b-256 of {@link #body(Transaction)}. */
  public static byte[] txId(Transaction tx) {
    return Blake2b.hash256(body(tx));
  }

  /** {@code tx} as the mempool decodes it from its bytes: the same fields, its real id. */
  public static Transaction identified(Transaction tx) {
    return of(tx).transaction();
  }

  /** Builder for the optional parts: witnesses, auxiliary data, script data hash, major. */
  public static Builder builder(Transaction tx) {
    return new Builder(tx);
  }

  /** The optional parts of a held tx. */
  public static final class Builder {
    private final Transaction tx;
    private WitnessSet witnessSet = new WitnessSet(List.of());
    private byte[] rawAuxiliaryData;
    private byte[] scriptDataHash;
    private boolean scriptDataHashSet;
    private Set<WitnessSet.PlutusScript.Language> languages = Set.of();
    private CostModels costModels = CostModels.EMPTY;
    private int protocolMajor = CONWAY_MAJOR;
    private boolean valid = true;
    private boolean signRequired;

    private Builder(Transaction tx) {
      this.tx = tx;
    }

    public Builder witnesses(WitnessSet witnessSet) {
      this.witnessSet = witnessSet;
      return this;
    }

    /** Auxiliary data CBOR; the body declares its Blake2b-256 as {@code auxiliary_data_hash}. */
    public Builder auxiliaryData(byte[] rawAuxiliaryData) {
      this.rawAuxiliaryData = rawAuxiliaryData == null ? null : rawAuxiliaryData.clone();
      return this;
    }

    /** Declare exactly this {@code script_data_hash} (key 11), {@code null} for none. */
    public Builder scriptDataHash(byte[] hash) {
      this.scriptDataHash = hash == null ? null : hash.clone();
      this.scriptDataHashSet = true;
      return this;
    }

    /**
     * The languages and cost models the default {@code script_data_hash} binds (upstream's {@code
     * hashScriptIntegrity}). By default no languages and no cost models: the hash then binds the
     * redeemers and datums alone, which is what the mempool computes for a transaction whose
     * scripts it cannot resolve.
     */
    public Builder scriptLanguages(
        Set<WitnessSet.PlutusScript.Language> languages, CostModels costModels) {
      this.languages = Set.copyOf(languages);
      this.costModels = costModels == null ? CostModels.EMPTY : costModels;
      return this;
    }

    /** Add a vkey witness, from the test key ring, for every key hash the body requires. */
    public Builder signRequired() {
      this.signRequired = true;
      return this;
    }

    public Builder protocolMajor(int protocolMajor) {
      this.protocolMajor = protocolMajor;
      return this;
    }

    /** The Conway {@code is_valid} flag of the standalone envelope (default {@code true}). */
    public Builder valid(boolean valid) {
      this.valid = valid;
      return this;
    }

    public Mempool.Tx build() {
      WitnessSet ws = signRequired ? withRequiredSignatures(tx, witnessSet) : witnessSet;
      byte[] rawWitnessSet = witnessSet(ws);
      byte[] sdh =
          scriptDataHashSet
              ? scriptDataHash
              : ScriptIntegrity.scriptDataHash(rawWitnessSet, languages, costModels, protocolMajor)
                  .orElse(null);
      byte[] auxHash = rawAuxiliaryData == null ? null : Blake2b.hash256(rawAuxiliaryData);
      byte[] rawBody = body(tx, auxHash, sdh);
      byte[] standalone = TxEnvelope.conway(rawBody, rawWitnessSet, valid, rawAuxiliaryData);
      Mempool.Tx decoded = Mempool.Tx.decode(standalone, protocolMajor);
      requireFaithful(tx, decoded.transaction());
      return decoded;
    }
  }

  /**
   * {@code ws} plus a ring signature over the real id for each required key hash (the decoder's
   * derived set and the explicit required signers) not already witnessed.
   */
  private static WitnessSet withRequiredSignatures(Transaction tx, WitnessSet ws) {
    byte[] rawBody = body(tx);
    byte[] id = Blake2b.hash256(rawBody);
    Transaction decoded =
        Mempool.Tx.decode(
                TxEnvelope.conway(rawBody, witnessSet(new WitnessSet(List.of())), true, null),
                CONWAY_MAJOR)
            .transaction();
    java.util.LinkedHashSet<String> needed = new java.util.LinkedHashSet<>();
    decoded.requiredKeyWitnesses().forEach(h -> needed.add(HEX.formatHex(h)));
    decoded.requiredSigners().forEach(h -> needed.add(HEX.formatHex(h)));
    keyVoterHashes(decoded).forEach(h -> needed.add(HEX.formatHex(h)));
    for (WitnessSet.VkeyWitness v : ws.vkeyWitnesses()) {
      needed.remove(HEX.formatHex(Blake2b.hash224(v.vkey())));
    }
    List<WitnessSet.VkeyWitness> vkeys = new ArrayList<>(ws.vkeyWitnesses());
    for (String hash : needed) {
      TestKey key = BY_HASH.get(hash);
      if (key == null) {
        throw new IllegalArgumentException(
            "MempoolTxs: the body requires a witness of " + hash + ", which no test key owns");
      }
      vkeys.add(key.sign(id));
    }
    return new WitnessSet(
        vkeys,
        ws.bootstrapWitnesses(),
        ws.bootstrapWitnessesPresent(),
        ws.nativeScripts(),
        ws.plutusV1Scripts(),
        ws.plutusV2Scripts(),
        ws.plutusV3Scripts(),
        ws.plutusDatums(),
        ws.redeemers());
  }

  /**
   * RV1: the key hashes the votes of {@code tx} require — every key-credential committee or DRep
   * voter and every stake-pool voter (cardano-ledger {@code a8202cd7f3} {@code
   * Conway/UTxO.hs:182-195}, {@code voterWitnesses}).
   */
  public static List<byte[]> keyVoterHashes(Transaction tx) {
    List<byte[]> out = new ArrayList<>();
    if (tx.governance() == null) {
      return out;
    }
    for (Governance.Voter voter : tx.governance().votes().keySet()) {
      switch (voter.role()) {
        case CC_HOT_KEY, DREP_KEY, POOL_KEY -> out.add(voter.hash());
        default -> {}
      }
    }
    return out;
  }

  /**
   * RV1: a witness set signing {@code tx.txId()} (the typed id, which a validator fed the typed
   * transaction verifies against) with the ring key of every key voter of {@code tx}, plus the vkey
   * witnesses of {@code ws}. For a test that applies a hand-built vote to a validator directly. A
   * voter hash no ring key owns stays unsigned (the validator then reports it missing), so a
   * fixture may call this on any transaction.
   */
  public static WitnessSet withVoterSignatures(Transaction tx, WitnessSet ws) {
    List<WitnessSet.VkeyWitness> vkeys = new ArrayList<>(ws.vkeyWitnesses());
    java.util.Set<String> present = new java.util.HashSet<>();
    for (WitnessSet.VkeyWitness v : vkeys) {
      present.add(HEX.formatHex(Blake2b.hash224(v.vkey())));
    }
    for (byte[] hash : keyVoterHashes(tx)) {
      String hex = HEX.formatHex(hash);
      TestKey key = BY_HASH.get(hex);
      if (key != null && present.add(hex)) {
        vkeys.add(key.sign(tx.txId()));
      }
    }
    return new WitnessSet(
        vkeys,
        ws.bootstrapWitnesses(),
        ws.bootstrapWitnessesPresent(),
        ws.nativeScripts(),
        ws.plutusV1Scripts(),
        ws.plutusV2Scripts(),
        ws.plutusV3Scripts(),
        ws.plutusDatums(),
        ws.redeemers());
  }

  /** As {@link #withVoterSignatures(Transaction, WitnessSet)} over an empty witness set. */
  public static WitnessSet voterSignatures(Transaction tx) {
    return withVoterSignatures(tx, new WitnessSet(List.of()));
  }

  // ---- transaction body -------------------------------------------------------------------

  /** The body of {@code tx} with no auxiliary-data hash and no script data hash. */
  public static byte[] body(Transaction tx) {
    return body(tx, null, null);
  }

  /**
   * {@code transaction_body} of {@code tx}: the canonical Conway map in ascending key order. The
   * {@code txId} of {@code tx} is not part of it.
   */
  public static byte[] body(Transaction tx, byte[] auxDataHash, byte[] scriptDataHash) {
    refuseUnencodable(tx);
    List<byte[][]> entries = new ArrayList<>();
    entries.add(entry(0, inputSet(tx.inputs())));
    entries.add(entry(1, outputs(tx.outputs())));
    entries.add(entry(2, uint(tx.fee())));
    Transaction.ValidityInterval validity = tx.validityInterval();
    if (validity.end().isPresent()) {
      entries.add(entry(3, uint(validity.end().getAsLong())));
    }
    if (!tx.certificates().certs().isEmpty()) {
      entries.add(entry(4, ConwayEncoders.certificates(encodableCerts(tx.certificates().certs()))));
    }
    if (!tx.withdrawalEntries().isEmpty()) {
      entries.add(entry(5, withdrawals(tx.withdrawalEntries())));
    }
    if (auxDataHash != null) {
      entries.add(entry(7, new CborWriter().writeBytes(auxDataHash).toByteArray()));
    }
    if (validity.start().isPresent()) {
      entries.add(entry(8, uint(validity.start().getAsLong())));
    }
    if (!tx.mint().isEmpty()) {
      entries.add(entry(9, multiAsset(tx.mint())));
    }
    if (scriptDataHash != null) {
      entries.add(entry(11, new CborWriter().writeBytes(scriptDataHash).toByteArray()));
    }
    Transaction.Collateral collateral = tx.collateral();
    if (!collateral.inputs().isEmpty()) {
      entries.add(entry(13, inputSet(collateral.inputs())));
    }
    if (!tx.requiredSigners().isEmpty()) {
      entries.add(entry(14, keyHashSet(tx.requiredSigners())));
    }
    if (tx.networkId() >= 0) {
      entries.add(entry(15, uint(tx.networkId())));
    }
    if (collateral.returnOutput() != null) {
      entries.add(entry(16, output(collateral.returnOutput())));
    }
    if (collateral.totalPresent()) {
      entries.add(entry(17, uint(collateral.total())));
    }
    if (!tx.referenceInputs().isEmpty()) {
      entries.add(entry(18, inputSet(tx.referenceInputs())));
    }
    Governance.TxGovernance gov = tx.governance();
    if (gov != null && !gov.votes().isEmpty()) {
      entries.add(entry(19, votes(gov)));
    }
    if (gov != null && !gov.proposals().isEmpty()) {
      entries.add(entry(20, proposals(gov.proposals())));
    }
    if (tx.currentTreasuryValuePresent()) {
      entries.add(entry(21, uint(tx.currentTreasuryValue())));
    }
    if (tx.donation() != 0) {
      entries.add(entry(22, uint(tx.donation())));
    }
    CborWriter w = new CborWriter().writeMapHeader(entries.size());
    for (byte[][] e : entries) {
      w.writeEncoded(e[0]).writeEncoded(e[1]);
    }
    return w.toByteArray();
  }

  private static void refuseUnencodable(Transaction tx) {
    Certificates c = tx.certificates();
    if (c.certs().isEmpty() && !c.isEmpty()) {
      throw new IllegalArgumentException(
          "a deposit summary without its certificates cannot be encoded: give the certs");
    }
    long sum = 0;
    for (Transaction.Withdrawal wd : tx.withdrawalEntries()) {
      sum += wd.coin();
    }
    if (sum != tx.withdrawals()) {
      throw new IllegalArgumentException(
          "the withdrawal total " + tx.withdrawals() + " is not the sum of its entries " + sum);
    }
    if (!tx.directDeposits().isEmpty() || !tx.accountReads().isEmpty()) {
      throw new IllegalArgumentException("Dijkstra direct deposits / account reads not encoded");
    }
  }

  private static byte[][] entry(long key, byte[] value) {
    return new byte[][] {uint(key), value};
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  /**
   * A set as the plain array {@code [* T]} (the CDDL's untagged {@code set<T>} arm, accepted at
   * every protocol version): the shape the tests' hand-written bodies use, so a typed transaction
   * that mirrors one of them encodes to the same bytes and the same id.
   */
  private static byte[] inputSet(List<Transaction.Input> inputs) {
    CborWriter w = new CborWriter().writeArrayHeader(inputs.size());
    for (Transaction.Input in : inputs) {
      w.writeEncoded(ConwayEncoders.transactionInput(in));
    }
    return w.toByteArray();
  }

  private static byte[] keyHashSet(List<byte[]> hashes) {
    CborWriter w = new CborWriter().writeArrayHeader(hashes.size());
    for (byte[] h : hashes) {
      w.writeBytes(h);
    }
    return w.toByteArray();
  }

  private static byte[] outputs(List<Transaction.Output> outputs) {
    CborWriter w = new CborWriter().writeArrayHeader(outputs.size());
    for (Transaction.Output o : outputs) {
      w.writeEncoded(output(o));
    }
    return w.toByteArray();
  }

  /** {@code post_alonzo_transaction_output = {0: address, 1: value, ? 2: datum, ? 3: script}}. */
  public static byte[] output(Transaction.Output o) {
    boolean hasScript = o.referenceScript() != null || o.referenceNativeScript() != null;
    if (!hasScript && o.referenceScriptHash() != null) {
      throw new IllegalArgumentException("a reference-script hash without its script");
    }
    int n = 2 + (o.datum() != null ? 1 : 0) + (hasScript ? 1 : 0);
    CborWriter w = new CborWriter().writeMapHeader(n);
    w.writeUInt(0).writeBytes(o.address());
    w.writeUInt(1).writeEncoded(MaryValueEncoder.encode(o.value()));
    if (o.datum() != null) {
      w.writeUInt(2).writeEncoded(ConwayEncoders.datumOption(o.datum()));
    }
    if (hasScript) {
      w.writeUInt(3).writeCborInCbor(ConwayEncoders.referenceScript(o));
    }
    return w.toByteArray();
  }

  private static byte[] withdrawals(List<Transaction.Withdrawal> entries) {
    CborWriter w = new CborWriter().writeMapHeader(entries.size());
    for (Transaction.Withdrawal wd : entries) {
      w.writeBytes(wd.rewardAccount()).writeUInt(wd.coin());
    }
    return w.toByteArray();
  }

  private static byte[] multiAsset(MultiAsset ma) {
    var byPolicy = ma.grouped(Arrays::compareUnsigned);
    CborWriter w = new CborWriter().writeMapHeader(byPolicy.size());
    byPolicy.forEach(
        (policy, assets) -> {
          w.writeBytes(policy).writeMapHeader(assets.size());
          assets.forEach((name, qty) -> w.writeBytes(name).writeInteger(qty));
        });
    return w.toByteArray();
  }

  /**
   * A pool registration the test built (margin as a double, relays as strings) is completed to the
   * wire form it stands for: the exact margin of the double, no relays. One with relays is refused
   * — the strings do not say which relay arm they were.
   */
  private static List<Cert> encodableCerts(List<Cert> certs) {
    List<Cert> out = new ArrayList<>(certs.size());
    for (Cert cert : certs) {
      if (cert instanceof Cert.PoolRegister p
          && (p.marginExact() == null || p.wireRelays() == null)) {
        if (p.wireRelays() == null && !p.relays().isEmpty()) {
          throw new IllegalArgumentException("a built pool registration with relays");
        }
        Ratio margin = p.marginExact() != null ? p.marginExact() : exact(p.margin());
        out.add(
            new Cert.PoolRegister(
                p.poolId(),
                p.vrfKeyHash(),
                p.metadata(),
                p.pledge(),
                p.cost(),
                p.margin(),
                p.rewardAccount(),
                p.owners(),
                p.relays(),
                margin,
                p.wireRelays() == null ? List.of() : p.wireRelays(),
                p.leiosKeySlot()));
      } else {
        out.add(cert);
      }
    }
    return out;
  }

  private static Ratio exact(double margin) {
    BigDecimal d = new BigDecimal(margin);
    BigInteger num = d.unscaledValue();
    BigInteger den = BigInteger.TEN.pow(Math.max(0, d.scale()));
    if (d.scale() < 0) {
      num = num.multiply(BigInteger.TEN.pow(-d.scale()));
    }
    return new Ratio(num, den);
  }

  // ---- governance -------------------------------------------------------------------------

  private static byte[] votes(Governance.TxGovernance gov) {
    CborWriter w = new CborWriter().writeMapHeader(gov.votes().size());
    for (Map.Entry<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> v :
        gov.votes().entrySet()) {
      w.writeArrayHeader(2).writeUInt(v.getKey().role().ordinal()).writeBytes(v.getKey().hash());
      Map<Governance.GovActionId, Cert.Anchor> anchors =
          gov.voteAnchors().getOrDefault(v.getKey(), Map.of());
      w.writeMapHeader(v.getValue().size());
      for (Map.Entry<Governance.GovActionId, Governance.Vote> e : v.getValue().entrySet()) {
        writeGovActionId(w, e.getKey());
        w.writeEncoded(ConwayEncoders.votingProcedure(e.getValue(), anchors.get(e.getKey())));
      }
    }
    return w.toByteArray();
  }

  private static byte[] proposals(List<Governance.ProposalProcedure> proposals) {
    CborWriter w = new CborWriter().writeArrayHeader(proposals.size());
    for (Governance.ProposalProcedure p : proposals) {
      w.writeArrayHeader(4).writeUInt(p.deposit()).writeBytes(p.rewardAccount());
      writeGovAction(w, p.action());
      writeAnchor(w, p.anchor().orElse(NO_ANCHOR));
    }
    return w.toByteArray();
  }

  /** The anchor a proposal built without one stands for (the typed proposal discards it). */
  private static final Cert.Anchor NO_ANCHOR = new Cert.Anchor("", new byte[32]);

  private static void writeGovAction(CborWriter w, Governance.GovAction action) {
    switch (action) {
      case Governance.GovAction.ParameterChange a -> {
        w.writeArrayHeader(4).writeUInt(0);
        writeOptGovActionId(w, a.prevActionId());
        w.writeEncoded(a.protocolParamUpdate());
        writeOptHash(w, a.guardrailScriptHash());
      }
      case Governance.GovAction.HardForkInitiation a -> {
        w.writeArrayHeader(3).writeUInt(1);
        writeOptGovActionId(w, a.prevActionId());
        w.writeArrayHeader(2)
            .writeUInt(a.protocolVersion().major())
            .writeInteger(a.protocolVersion().exactMinor());
      }
      case Governance.GovAction.TreasuryWithdrawals a -> {
        if (a.coins().size() != a.rewardAccounts().size()) {
          throw new IllegalArgumentException("treasury withdrawals without per-account coins");
        }
        w.writeArrayHeader(3).writeUInt(2).writeMapHeader(a.rewardAccounts().size());
        for (int i = 0; i < a.rewardAccounts().size(); i++) {
          w.writeBytes(a.rewardAccounts().get(i)).writeUInt(a.coins().get(i));
        }
        writeOptHash(w, a.guardrailScriptHash());
      }
      case Governance.GovAction.NoConfidence a -> {
        w.writeArrayHeader(2).writeUInt(3);
        writeOptGovActionId(w, a.prevActionId());
      }
      case Governance.GovAction.UpdateCommittee a -> {
        w.writeArrayHeader(5).writeUInt(4);
        writeOptGovActionId(w, a.prevActionId());
        w.writeArrayHeader(a.removed().size());
        for (Credential c : a.removed()) {
          w.writeEncoded(ConwayEncoders.credential(c));
        }
        w.writeMapHeader(a.added().size());
        for (Governance.CommitteeMember m : a.added()) {
          w.writeEncoded(ConwayEncoders.credential(m.coldCredential())).writeUInt(m.epoch());
        }
        w.writeTag(30)
            .writeArrayHeader(2)
            .writeInteger(a.quorum().numerator())
            .writeInteger(a.quorum().denominator());
      }
      case Governance.GovAction.NewConstitution a -> {
        w.writeArrayHeader(3).writeUInt(5);
        writeOptGovActionId(w, a.prevActionId());
        w.writeArrayHeader(2);
        writeAnchor(w, a.anchor().orElse(NO_ANCHOR));
        writeOptHash(w, a.scriptHash());
      }
      case Governance.GovAction.InfoAction a -> w.writeArrayHeader(1).writeUInt(6);
    }
  }

  private static void writeGovActionId(CborWriter w, Governance.GovActionId id) {
    w.writeArrayHeader(2).writeBytes(id.txId()).writeUInt(id.index());
  }

  private static void writeOptGovActionId(CborWriter w, Optional<Governance.GovActionId> id) {
    if (id.isPresent()) {
      writeGovActionId(w, id.get());
    } else {
      w.writeNull();
    }
  }

  private static void writeOptHash(CborWriter w, Optional<byte[]> hash) {
    if (hash.isPresent()) {
      w.writeBytes(hash.get());
    } else {
      w.writeNull();
    }
  }

  private static void writeAnchor(CborWriter w, Cert.Anchor anchor) {
    w.writeArrayHeader(2).writeText(anchor.url()).writeBytes(anchor.hash());
  }

  // ---- witness set ------------------------------------------------------------------------

  /** {@code transaction_witness_set}: only its non-empty fields, ascending keys. */
  public static byte[] witnessSet(WitnessSet ws) {
    List<byte[][]> entries = new ArrayList<>();
    if (!ws.vkeyWitnesses().isEmpty()) {
      CborWriter w = new CborWriter().writeArrayHeader(ws.vkeyWitnesses().size());
      for (WitnessSet.VkeyWitness v : ws.vkeyWitnesses()) {
        w.writeArrayHeader(2).writeBytes(v.vkey()).writeBytes(v.signature());
      }
      entries.add(entry(0, w.toByteArray()));
    }
    if (!ws.nativeScripts().isEmpty()) {
      CborWriter w = new CborWriter().writeArrayHeader(ws.nativeScripts().size());
      for (WitnessSet.NativeScriptWitness s : ws.nativeScripts()) {
        w.writeEncoded(
            s.rawScript() != null ? s.rawScript() : ConwayEncoders.nativeScript(s.script()));
      }
      entries.add(entry(1, w.toByteArray()));
    }
    if (ws.bootstrapWitnessesPresent()) {
      CborWriter w = new CborWriter().writeArrayHeader(ws.bootstrapWitnesses().size());
      for (WitnessSet.BootstrapWitness b : ws.bootstrapWitnesses()) {
        switch (b) {
          case WitnessSet.BootstrapWitness.Valid v ->
              w.writeArrayHeader(4)
                  .writeBytes(v.vkey())
                  .writeBytes(v.signature())
                  .writeBytes(v.chainCode())
                  .writeBytes(v.attributesCbor());
          case WitnessSet.BootstrapWitness.Malformed m -> w.writeEncoded(m.raw());
        }
      }
      entries.add(entry(2, w.toByteArray()));
    }
    addScripts(entries, 3, ws.plutusV1Scripts());
    if (!ws.plutusDatums().isEmpty()) {
      CborWriter w = new CborWriter().writeArrayHeader(ws.plutusDatums().size());
      for (byte[] d : ws.plutusDatums()) {
        w.writeEncoded(d);
      }
      entries.add(entry(4, w.toByteArray()));
    }
    if (!ws.redeemers().isEmpty()) {
      CborWriter w = new CborWriter().writeMapHeader(ws.redeemers().size());
      for (WitnessSet.Redeemer r : ws.redeemers()) {
        byte[] data = r.redeemerCbor() != null ? r.redeemerCbor() : r.datum();
        w.writeArrayHeader(2).writeUInt(r.tag().ordinal()).writeUInt(r.index() & 0xffffffffL);
        w.writeArrayHeader(2).writeEncoded(data);
        w.writeArrayHeader(2).writeUInt(r.exUnitsMem()).writeUInt(r.exUnitsSteps());
      }
      entries.add(entry(5, w.toByteArray()));
    }
    addScripts(entries, 6, ws.plutusV2Scripts());
    addScripts(entries, 7, ws.plutusV3Scripts());
    CborWriter w = new CborWriter().writeMapHeader(entries.size());
    for (byte[][] e : entries) {
      w.writeEncoded(e[0]).writeEncoded(e[1]);
    }
    return w.toByteArray();
  }

  private static void addScripts(
      List<byte[][]> entries, int key, List<WitnessSet.PlutusScript> scripts) {
    if (scripts.isEmpty()) {
      return;
    }
    CborWriter w = new CborWriter().writeArrayHeader(scripts.size());
    for (WitnessSet.PlutusScript s : scripts) {
      w.writeBytes(s.cbor());
    }
    entries.add(entry(key, w.toByteArray()));
  }

  // ---- faithfulness -----------------------------------------------------------------------

  /**
   * The decoded transaction must agree with the typed one on every field the body carries — the
   * guard against an encoder gap producing a body that says something else.
   */
  private static void requireFaithful(Transaction typed, Transaction decoded) {
    check("inputs", inputSet(typed.inputs()), inputSet(decoded.inputs()));
    check("outputs", outputs(typed.outputs()), outputs(decoded.outputs()));
    check("fee", typed.fee(), decoded.fee());
    check("withdrawals", typed.withdrawals(), decoded.withdrawals());
    check(
        "withdrawalEntries",
        withdrawals(typed.withdrawalEntries()),
        withdrawals(decoded.withdrawalEntries()));
    check("donation", typed.donation(), decoded.donation());
    Certificates tc = typed.certificates();
    Certificates dc = decoded.certificates();
    check(
        "certificates",
        ConwayEncoders.certificates(encodableCerts(tc.certs())),
        ConwayEncoders.certificates(dc.certs()));
    check("keyRegistrations", tc.keyRegistrations(), dc.keyRegistrations());
    check("keyDeregistrations", tc.keyDeregistrations(), dc.keyDeregistrations());
    check("poolRegistration", tc.poolRegistration(), dc.poolRegistration());
    check("explicitDeposits", tc.explicitDeposits(), dc.explicitDeposits());
    check("explicitRefunds", tc.explicitRefunds(), dc.explicitRefunds());
    check(
        "collateral inputs",
        inputSet(typed.collateral().inputs()),
        inputSet(decoded.collateral().inputs()));
    check(
        "collateral return",
        typed.collateral().returnOutput() == null
            ? null
            : output(typed.collateral().returnOutput()),
        decoded.collateral().returnOutput() == null
            ? null
            : output(decoded.collateral().returnOutput()));
    check("total collateral", typed.collateral().total(), decoded.collateral().total());
    check(
        "total collateral present",
        typed.collateral().totalPresent(),
        decoded.collateral().totalPresent());
    check("requiredSigners", hexes(typed.requiredSigners()), hexes(decoded.requiredSigners()));
    check("validity", typed.validityInterval(), decoded.validityInterval());
    check("mint", multiAsset(typed.mint()), multiAsset(decoded.mint()));
    check(
        "referenceInputs", inputSet(typed.referenceInputs()), inputSet(decoded.referenceInputs()));
    check("networkId", typed.networkId(), decoded.networkId());
    check(
        "treasury present",
        typed.currentTreasuryValuePresent(),
        decoded.currentTreasuryValuePresent());
    if (typed.currentTreasuryValuePresent()) {
      check("treasury", typed.currentTreasuryValue(), decoded.currentTreasuryValue());
    }
    // Derived by the decoder from the certificates, withdrawals and votes: a hand-built
    // transaction may leave them out, never name one the body does not imply.
    if (!new TreeSet<>(hexes(decoded.requiredKeyWitnesses()))
        .containsAll(hexes(typed.requiredKeyWitnesses()))) {
      check(
          "requiredKeyWitnesses",
          new TreeSet<>(hexes(typed.requiredKeyWitnesses())),
          new TreeSet<>(hexes(decoded.requiredKeyWitnesses())));
    }
    if (!new TreeSet<>(hexes(decoded.requiredScriptWitnesses()))
        .containsAll(hexes(typed.requiredScriptWitnesses()))) {
      check(
          "requiredScriptWitnesses",
          new TreeSet<>(hexes(typed.requiredScriptWitnesses())),
          new TreeSet<>(hexes(decoded.requiredScriptWitnesses())));
    }
    Governance.TxGovernance tg =
        typed.governance() == null ? Governance.TxGovernance.EMPTY : typed.governance();
    // The flag is what keys 19/20 say; a hand-built transaction sets it with no procedures.
    if (!tg.isEmpty()) {
      check("hasGovernanceActions", typed.hasGovernanceActions(), decoded.hasGovernanceActions());
    }
    check("votes", votes(tg), votes(decoded.governance()));
    check("proposals", proposals(tg.proposals()), proposals(decoded.governance().proposals()));
  }

  private static List<String> hexes(List<byte[]> list) {
    return list.stream().map(HEX::formatHex).toList();
  }

  private static void check(String field, Object typed, Object decoded) {
    boolean same =
        typed instanceof byte[] a && decoded instanceof byte[] b
            ? Arrays.equals(a, b)
            : java.util.Objects.equals(typed, decoded);
    if (!same) {
      throw new IllegalStateException(
          "MempoolTxs: the encoded body disagrees with the typed transaction on "
              + field
              + ": typed "
              + show(typed)
              + ", decoded "
              + show(decoded));
    }
  }

  private static String show(Object o) {
    return o instanceof byte[] b ? HEX.formatHex(b) : String.valueOf(o);
  }
}
