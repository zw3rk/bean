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
package com.zw3rk.bean.node.genesis;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.byron.ByronTxRules;
import com.zw3rk.bean.ledger.byron.ByronUpdates;
import java.math.BigInteger;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The Byron genesis funding — the source of a network's <b>initial UTxO</b> for a from-genesis
 * replay (genesis-sync plan M8.8/M8.0c). Two funding maps exist: {@code avvmDistr} (AVVM redeem
 * vouchers, keyed by base64 Ed25519 pubkey) and {@code nonAvvmBalances} (keyed by base58 Byron
 * address). Mainnet's funding is overwhelmingly AVVM; testnets created with {@code
 * create-testnet-data} (Preview, Preprod) put their funds in {@code nonAvvmBalances} (Preview: 8
 * entries, one holding all 30e15 lovelace, the rest zero placeholders; {@code avvmDistr} empty).
 *
 * <p>Each {@code nonAvvmBalances} key is a real Byron address — decoded + CRC-validated via {@link
 * ByronAddress} ({@link #fundedAddresses()}), so this also exercises the Byron address codec
 * against real genesis data. The genesis UTxO is these (address, lovelace) pairs; the rest of the
 * max supply is the reserves.
 *
 * <p>The {@code avvmDistr} map is keyed by the base64url-encoded 32-byte Ed25519 redeem public key;
 * the redeem-address + genesis-TxId derivation ({@code Blake2b224(SHA3-256(...))}) lives in {@code
 * ByronGenesisUtxo} and is wired into the genesis UTxO by {@code GenesisUtxo.fromByronGenesis}.
 *
 * @param txRules the protocol magic, the {@code blockVersionData} {@code maxTxSize} and {@code
 *     txFeePolicy} the Byron transaction rules start from, and the update system's genesis facts
 *     they follow adoptions with (HC12, {@link ByronTxRules}, {@link ByronUpdates}), or {@code
 *     null} when the document states no {@code blockVersionData} (the rules then abstain); an
 *     unreadable one refuses the document (CN125)
 */
public record ByronGenesis(
    long protocolMagic,
    long startTime,
    Map<String, Long> nonAvvmBalances,
    Map<String, Long> avvmDistr,
    ByronTxRules.Genesis txRules) {

  public ByronGenesis {
    nonAvvmBalances = Map.copyOf(nonAvvmBalances);
    avvmDistr = Map.copyOf(avvmDistr);
  }

  /** A genesis without the transaction-rule parameters. */
  public ByronGenesis(
      long protocolMagic,
      long startTime,
      Map<String, Long> nonAvvmBalances,
      Map<String, Long> avvmDistr) {
    this(protocolMagic, startTime, nonAvvmBalances, avvmDistr, null);
  }

  /** The mainnet protocol magic: the one network whose genesis {@code RequiresNoMagic}. */
  public static final long MAINNET_PROTOCOL_MAGIC = 764_824_073L;

  /**
   * The network magic Byron redeem addresses carry (CN130): empty for mainnet ({@code
   * NetworkMainOrStage}, empty address attributes), the genesis protocol magic otherwise ({@code
   * NetworkTestnet}), as {@code makeRedeemAddress} takes it upstream.
   */
  public java.util.OptionalLong testnetMagic() {
    return protocolMagic == MAINNET_PROTOCOL_MAGIC
        ? java.util.OptionalLong.empty()
        : java.util.OptionalLong.of(protocolMagic);
  }

  /** Parse a {@code byron-genesis.json} document. */
  public static ByronGenesis parse(String json) {
    Object root = DiagnosticsJson.parse(json);
    if (!(root instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("byron-genesis must be a JSON object");
    }
    long magic = longField(map(m, "protocolConsts"), "protocolMagic");
    long startTime = longField(m, "startTime");
    return new ByronGenesis(
        magic,
        startTime,
        balances(m, "nonAvvmBalances"),
        balances(m, "avvmDistr"),
        txRules(m, magic));
  }

  /**
   * The transaction-rule parameters of {@code blockVersionData}: {@code maxTxSize} and {@code
   * txFeePolicy = {summand, multiplier}}, both in nano units; the summand is divided by 10^9 with
   * {@code div} and must be a lovelace, the multiplier is {@code multiplier % 10^9} (cardano-ledger
   * a8202cd7f3, {@code eras/byron/ledger/impl/src/Cardano/Chain/Common/TxFeePolicy.hs:109-126}).
   * {@code null} when {@code blockVersionData} is absent; a present one that does not read
   * (CN125) throws {@link IllegalArgumentException}.
   */
  private static ByronTxRules.Genesis txRules(Map<?, ?> root, long protocolMagic) {
    Object bvdValue = root.get("blockVersionData");
    if (bvdValue == null) {
      return null; // a document without the parameters: the rules abstain (documented posture)
    }
    // CN125: a PRESENT but unreadable blockVersionData / txFeePolicy refuses the document, as
    // the reference FromJSON TxFeePolicy does (TxFeePolicy.hs:111-130) — never a silent abstain.
    if (!(bvdValue instanceof Map<?, ?> bvd)) {
      throw new IllegalArgumentException("byron-genesis: blockVersionData is not an object");
    }
    if (!(bvd.get("txFeePolicy") instanceof Map<?, ?> fee)) {
      throw new IllegalArgumentException("byron-genesis: blockVersionData.txFeePolicy is missing");
    }
    BigInteger maxTxSize = wholeOrNull(bvd.get("maxTxSize"));
    BigInteger summand = wholeOrNull(fee.get("summand"));
    BigInteger multiplier = wholeOrNull(fee.get("multiplier"));
    if (maxTxSize == null || summand == null || multiplier == null || maxTxSize.signum() < 0) {
      throw new IllegalArgumentException(
          "byron-genesis: maxTxSize/txFeePolicy summand/multiplier must be whole numbers"
              + " (maxTxSize non-negative)");
    }
    BigInteger a = summand.divide(BigInteger.valueOf(1_000_000_000L)); // div; summand is a Word64
    if (summand.signum() < 0
        || summand.bitLength() > 64
        || a.compareTo(BigInteger.valueOf(ByronTx.MAX_LOVELACE)) > 0) {
      throw new IllegalArgumentException(
          "byron-genesis: txFeePolicy summand is not a lovelace amount: " + summand);
    }
    long maxTx = maxTxSize.bitLength() < 63 ? maxTxSize.longValueExact() : Long.MAX_VALUE;
    ByronTxRules.FeePolicy policy = new ByronTxRules.FeePolicy(a.longValueExact(), multiplier);
    return new ByronTxRules.Genesis(
        protocolMagic, maxTx, policy, updateSystem(root, bvd, maxTx, policy));
  }

  /**
   * The facts the Byron update system starts from (HC12 (c), {@link ByronUpdates}): {@code
   * protocolConsts.k}, the genesis keys ({@code bootStakeholders}, cardano-ledger a8202cd7f3 {@code
   * Byron/Chain/Genesis/Data.hs:93}), the genesis delegation ({@code heavyDelegation}: each entry's
   * {@code issuerPk} delegates to its {@code delegatePk}, keyed by the issuer's key hash, {@code
   * Genesis/Delegation.hs}), and {@code blockVersionData}'s {@code updateImplicit} (the proposal
   * TTL) and {@code softforkRule.minThd} ({@code Update/ProtocolParameters.hs:146-160}). {@code
   * null} when one is absent or does not read as the node reads it.
   */
  private static ByronUpdates.Genesis updateSystem(
      Map<?, ?> root, Map<?, ?> bvd, long maxTxSize, ByronTxRules.FeePolicy policy) {
    try {
      if (!(root.get("protocolConsts") instanceof Map<?, ?> consts)
          || !(root.get("bootStakeholders") instanceof Map<?, ?> stakeholders)
          || !(root.get("heavyDelegation") instanceof Map<?, ?> delegation)
          || !(bvd.get("softforkRule") instanceof Map<?, ?> softfork)) {
        return null;
      }
      BigInteger k = wholeOrNull(consts.get("k"));
      BigInteger ttl = wholeOrNull(bvd.get("updateImplicit"));
      BigInteger minThd = wholeOrNull(softfork.get("minThd"));
      if (k == null
          || ttl == null
          || minThd == null
          || k.signum() <= 0
          || k.bitLength() > 31
          || ttl.signum() < 0
          || ttl.bitLength() > 63
          || minThd.signum() < 0
          || minThd.compareTo(BigInteger.valueOf(1_000_000_000_000_000L)) > 0) {
        return null;
      }
      Set<String> keys = new TreeSet<>();
      for (Object key : stakeholders.keySet()) {
        keys.add(hash28(String.valueOf(key)));
      }
      Map<String, String> delegates = new LinkedHashMap<>();
      for (Map.Entry<?, ?> e : delegation.entrySet()) {
        if (!(e.getValue() instanceof Map<?, ?> cert)) {
          return null;
        }
        String delegator = ByronUpdates.keyHash(base64(cert.get("issuerPk")));
        if (!delegator.equals(hash28(String.valueOf(e.getKey())))) {
          return null; // the node's GenesisDelegation keys each certificate by its issuer's hash
        }
        delegates.put(delegator, ByronUpdates.keyHash(base64(cert.get("delegatePk"))));
      }
      return new ByronUpdates.Genesis(
          k.longValueExact(),
          keys,
          delegates,
          new ByronUpdates.Params(
              maxTxSize, policy, ttl.longValueExact(), minThd.longValueExact()));
    } catch (RuntimeException unreadable) {
      return null;
    }
  }

  /** A key hash as the genesis writes it: 28 bytes of lower-case hex. */
  private static String hash28(String hex) {
    byte[] bytes = HexFormat.of().parseHex(hex);
    if (bytes.length != 28) {
      throw new IllegalArgumentException("a key hash is 28 bytes");
    }
    return HexFormat.of().formatHex(bytes);
  }

  /** A verification key as the genesis writes it: base64 (either alphabet) of 64 bytes. */
  private static byte[] base64(Object v) {
    String text = String.valueOf(v);
    try {
      return Base64.getDecoder().decode(text);
    } catch (IllegalArgumentException notStandard) {
      return Base64.getUrlDecoder().decode(text);
    }
  }

  /** A JSON number or numeric string that is a whole number, else {@code null}. */
  private static BigInteger wholeOrNull(Object v) {
    try {
      if (v instanceof String str) {
        return new BigInteger(str.trim());
      }
      if (v instanceof Number n) {
        return new java.math.BigDecimal(n.toString()).toBigIntegerExact();
      }
    } catch (ArithmeticException | NumberFormatException notWhole) {
      return null;
    }
    return null;
  }

  /** Parse a funding map ({@code nonAvvmBalances} or {@code avvmDistr}); absent ⇒ empty. */
  private static Map<String, Long> balances(Map<?, ?> root, String key) {
    Object v = root.get(key);
    if (!(v instanceof Map<?, ?> mm)) {
      return Map.of(); // a network may lack one of the two funding maps entirely
    }
    Map<String, Long> out = new LinkedHashMap<>();
    for (Map.Entry<?, ?> e : mm.entrySet()) {
      // Byron genesis encodes lovelace as JSON strings (values can exceed a safe integer).
      out.put(String.valueOf(e.getKey()), lovelaceOf(e.getValue()));
    }
    return out;
  }

  /**
   * Total lovelace funded at genesis: {@code nonAvvmBalances} plus {@code avvmDistr} (the rest of
   * max supply = reserves; Haskell {@code maxLovelaceSupply - sumCoinUTxO initialUtxo}).
   *
   * @throws ArithmeticException on overflow
   */
  public long totalGenesisLovelace() {
    long total = 0;
    for (long v : nonAvvmBalances.values()) {
      total = Math.addExact(total, v);
    }
    for (long v : avvmDistr.values()) {
      total = Math.addExact(total, v);
    }
    return total;
  }

  /**
   * The funded addresses, each decoded + CRC-validated as a Byron address.
   *
   * @throws IllegalArgumentException if any key is not a CRC-valid Byron address
   */
  public List<ByronAddress> fundedAddresses() {
    return nonAvvmBalances.keySet().stream().map(ByronAddress::fromBase58).toList();
  }

  /**
   * A funding amount as the reference {@code Lovelace} JSON parse reads it (AD133): a whole number
   * (a JSON number or a numeric string) in {@code [0, MAX_LOVELACE]}; a negative, fractional or
   * oversized value refuses the document instead of truncating or seeding a negative coin.
   */
  private static long lovelaceOf(Object v) {
    BigInteger whole = wholeOrNull(v);
    if (whole == null
        || whole.signum() < 0
        || whole.compareTo(BigInteger.valueOf(ByronTx.MAX_LOVELACE)) > 0) {
      throw new IllegalArgumentException(
          "byron-genesis: a funding balance must be a whole lovelace amount in [0, "
              + ByronTx.MAX_LOVELACE
              + "], got "
              + v);
    }
    return whole.longValueExact();
  }

  private static long longField(Map<?, ?> m, String key) {
    return longOf(m.get(key));
  }

  /**
   * An integer field — Byron genesis encodes some as JSON numbers and some (lovelace) as strings.
   */
  private static long longOf(Object v) {
    if (v instanceof Number n) {
      return n.longValue();
    }
    if (v instanceof String s) {
      try {
        return Long.parseLong(s.trim());
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("byron-genesis: not a numeric value: " + s);
      }
    }
    throw new IllegalArgumentException("byron-genesis: expected a number or numeric string");
  }

  private static Map<?, ?> map(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof Map<?, ?> mm)) {
      throw new IllegalArgumentException("byron-genesis: expected an object for '" + key + "'");
    }
    return mm;
  }
}
