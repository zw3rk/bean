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
package com.zw3rk.bean.ledger.byron;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * HC12 (c): the parameter checks of the Byron transaction rules that a UTxO fold can judge, beside
 * the inputs and the value it already judges. cardano-ledger a8202cd7f3 (the same text at
 * c3a0e07e89), {@code eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs}:
 *
 * <ul>
 *   <li>{@code validateTxAux} ({@code :183-234}): the size of the {@code [tx, witnesses]} item
 *       ({@code :224-225}) is at most {@code ppMaxTxSize} ({@code :191-193}), and its fee {@code
 *       inputs - outputs} is at least {@code a + ceiling(b * size)} of the {@code TxSizeLinear} fee
 *       policy ({@code :196-199, :217, :229-234}; {@code Chain/Common/TxSizeLinear.hs:81-86};
 *       {@code Chain/Common/Lovelace.hs:216-222, :246-248}), except that a transaction all of whose
 *       inputs are redeem (AVVM) addresses has a minimum fee of zero ({@code isRedeemUTxO}, {@code
 *       Chain/UTxO/UTxO.hs:190-194});
 *   <li>{@code validateTx} ({@code :241-259}): the unknown attributes of the transaction are under
 *       128 bytes ({@code :249-251}), and every output passes {@code validateTxOutNM} ({@code
 *       :281-295}): the unknown attributes of its address are under 128 bytes and its network magic
 *       is the network's ({@code makeNetworkMagic}, {@code Chain/Common/NetworkMagic.hs:80-83}:
 *       none under {@code RequiresNoMagic}, the protocol magic under {@code RequiresMagic}).
 * </ul>
 *
 * <p>The node applies both to every transaction of a block it validates ({@code
 * updateUTxOTxWitness}, {@code :373-406}, under {@code whenTxValidation}), with the protocol
 * parameters <em>adopted</em> at the block ({@code Chain/Block/Validation.hs:427-432}).
 *
 * <p><b>Where the parameters come from, and when the rule abstains.</b> The genesis's {@code
 * blockVersionData} is the first value of {@code maxTxSize} and {@code txFeePolicy}. An update
 * proposal can change either; it takes effect only once it is adopted at an epoch boundary, and the
 * adoption depends on votes, endorsements and the delegation state ({@code
 * Chain/Update/Validation/Interface.hs}), which this fold does not follow. So the rule keeps, per
 * parameter, every value it may be in force: the genesis value and the value of every proposal any
 * block carried (each adopted value is one of those). A check is <b>judged</b> when every candidate
 * gives the same verdict, and <b>abstains</b> otherwise, so the rule refuses only what every
 * possible parameter set refuses. It also abstains when it lacks a fact it needs: no genesis
 * parameters, an update payload it cannot read (from then on), an input whose address is not known
 * (the redeem exemption), the node configuration's {@code RequiresNetworkMagic} (the magic check
 * then refuses only what both settings refuse), an output address that does not decode (that is
 * {@link ByronTx#ADDRESS_ENFORCE_PROPERTY}'s rule) or transaction attributes that are not a map.
 */
public final class ByronTxRules {

  private ByronTxRules() {}

  /** One check's, or one transaction's, outcome. */
  public enum Verdict {
    /** Every parameter set the rule considers possible accepts it. */
    PASS,
    /** The rule lacks a fact, or the possible parameter sets disagree: accepted, counted. */
    ABSTAIN,
    /** Every possible parameter set refuses it. */
    FAIL
  }

  /** The node configuration's {@code RequiresNetworkMagic} (not part of any genesis document). */
  public enum NetworkMagicSetting {
    REQUIRES_NO_MAGIC,
    REQUIRES_MAGIC;

    /**
     * The setting of the network with this Byron protocol magic, as its published node
     * configuration states it, or {@code null} for a network bean does not know: mainnet
     * (764824073) {@code RequiresNoMagic} (cardano-node 885ae5820 {@code
     * configuration/cardano/mainnet-config.json:105}), preprod (1) and preview (2) {@code
     * RequiresMagic} (the testnet configuration, {@code testnet-template-config.json:24}).
     */
    public static NetworkMagicSetting ofKnownNetwork(long protocolMagic) {
      if (protocolMagic == 764_824_073L) {
        return REQUIRES_NO_MAGIC;
      }
      return protocolMagic == 1 || protocolMagic == 2 ? REQUIRES_MAGIC : null;
    }

    /** The setting in the node configuration's words ({@code RequiresNoMagic}, ...). */
    public static NetworkMagicSetting parse(String value) {
      return switch (value) {
        case "RequiresNoMagic", "NMMustBeNothing" -> REQUIRES_NO_MAGIC;
        case "RequiresMagic", "NMMustBeJust" -> REQUIRES_MAGIC;
        default ->
            throw new IllegalArgumentException(
                "RequiresNetworkMagic must be RequiresNoMagic or RequiresMagic: " + value);
      };
    }
  }

  /**
   * A {@code TxSizeLinear} fee policy {@code a + b * size}, with {@code b = multiplierNano / 10^9}
   * (the policy is carried in nano units, {@code Chain/Common/TxSizeLinear.hs:62-79}, {@code
   * Chain/Common/TxFeePolicy.hs:107-126}).
   *
   * @param summand {@code a}, in lovelace
   * @param multiplierNano {@code b * 10^9}
   */
  public record FeePolicy(long summand, BigInteger multiplierNano) {}

  /** The genesis facts the rule judges with: the protocol magic and {@code blockVersionData}. */
  public record Genesis(long protocolMagic, long maxTxSize, FeePolicy feePolicy) {}

  /** A transaction's verdict and, for {@link Verdict#FAIL}, the first failed check. */
  public record Judgement(Verdict verdict, String failure) {}

  /**
   * The facts of one output address the rule reads: its type (2 is a redeem address), the summed
   * length of its unknown attributes, and its network magic attribute.
   *
   * @param magic the attribute 2 value, {@link #NO_MAGIC} when absent, {@link #BAD_MAGIC} when it
   *     is not a canonical CBOR {@code Word32} (the node fails to decode such an address)
   */
  public record AddressFacts(int addrType, int unknownAttributesLength, long magic) {

    /** {@code magic} when the address has no network magic attribute. */
    public static final long NO_MAGIC = -1;

    /** {@code magic} when the attribute is not a canonical {@code Word32}. */
    public static final long BAD_MAGIC = -2;

    /** Whether this is a redeem (AVVM) address, {@code ATRedeem} ({@code isRedeemAddress}). */
    public boolean redeem() {
      return addrType == 2;
    }
  }

  private static final BigInteger NANO = BigInteger.valueOf(1_000_000_000L);
  private static final BigInteger MAX_LOVELACE = BigInteger.valueOf(ByronTx.MAX_LOVELACE);
  private static final int MAX_UNKNOWN_ATTRIBUTES = 128;

  /**
   * The parameters the rule judges with along one chain: the network's magic and setting, and the
   * values of {@code maxTxSize} and {@code txFeePolicy} that may be in force. Mutable; confined to
   * the fold's thread.
   */
  public static final class Context {
    private final long protocolMagic;
    private final NetworkMagicSetting networkMagic; // null: not known
    private final TreeSet<Long> maxTxSizes = new TreeSet<>();
    private final Set<FeePolicy> feePolicies = new LinkedHashSet<>();
    private boolean parametersKnown = true;
    private long proposals;
    private String forgotten;

    /**
     * @param networkMagic the node configuration's setting, or {@code null} when it is not known
     */
    public Context(Genesis genesis, NetworkMagicSetting networkMagic) {
      this.protocolMagic = genesis.protocolMagic();
      this.networkMagic = networkMagic;
      maxTxSizes.add(genesis.maxTxSize());
      feePolicies.add(genesis.feePolicy());
    }

    /** Whether the possible values of the parameters are still known (see {@link #forget}). */
    public boolean parametersKnown() {
      return parametersKnown;
    }

    /**
     * Stop judging by the parameters: the fold no longer knows every proposal its chain carried (it
     * started from a checkpoint, or met an update payload it cannot read). The size and fee checks
     * abstain from then on.
     */
    public void forget(String why) {
      if (parametersKnown) {
        parametersKnown = false;
        forgotten = why;
      }
    }

    /**
     * Take a block's update payload ({@code [proposal?, votes]}, {@code
     * Chain/Update/Payload.hs:93-98}) into account: a proposal's {@code maxTxSize} and {@code
     * txFeePolicy}, when it names them, become possible values ({@code
     * Chain/Update/Proposal.hs:157-173}, {@code Chain/Update/ProtocolParametersUpdate.hs:135-152}).
     * A payload this reader cannot read makes the parameters unknown ({@link #forget}); the node
     * would not have decoded the block.
     */
    public void observeUpdatePayload(byte[] payload) {
      if (!parametersKnown || payload == null) {
        return;
      }
      try {
        readUpdatePayload(payload);
      } catch (RuntimeException unreadable) {
        forget("an update payload this fold cannot read (" + unreadable.getMessage() + ")");
      }
    }

    private void readUpdatePayload(byte[] payload) {
      CborReader r = new CborReader(MemorySegment.ofArray(payload));
      require(r.readArrayHeader() == 2, "Update.Payload is not a 2-element array");
      long maybe = r.readArrayHeader();
      require(maybe == 0 || maybe == 1, "the payload's proposal is not a Maybe");
      if (maybe == 1) {
        require(r.readArrayHeader() == 7, "a Proposal is not a 7-element array");
        r.skipValue(); // protocol version
        require(r.readArrayHeader() == 14, "a ProtocolParametersUpdate is not 14 fields");
        Long maxTxSize = null;
        FeePolicy fee = null;
        for (int field = 0; field < 14; field++) {
          long present = r.readArrayHeader();
          require(present == 0 || present == 1, "a parameter update field is not a Maybe");
          if (present == 0) {
            continue;
          }
          if (field == 4) { // ppuMaxTxSize :: Maybe Natural
            BigInteger v = r.readBigInteger();
            require(v.signum() >= 0, "ppuMaxTxSize is negative");
            maxTxSize = v.bitLength() < 63 ? v.longValueExact() : Long.MAX_VALUE;
          } else if (field == 12) { // ppuTxFeePolicy :: Maybe TxFeePolicy
            fee = readFeePolicy(r);
          } else {
            r.skipValue();
          }
        }
        for (int i = 0; i < 5; i++) {
          r.skipValue(); // software version, metadata, attributes, issuer, signature
        }
        if (maxTxSize != null || fee != null) {
          proposals++;
          if (maxTxSize != null) {
            maxTxSizes.add(maxTxSize);
          }
          if (fee != null) {
            feePolicies.add(fee);
          }
        }
      }
      r.skipValue(); // votes: they change no parameter
      require(!r.hasRemaining(), "trailing bytes after an update payload");
    }

    /** What the rule judges with, for a report line. */
    public String describe() {
      StringBuilder sb = new StringBuilder();
      sb.append("protocolMagic=")
          .append(protocolMagic)
          .append(" networkMagic=")
          .append(networkMagic == null ? "unknown" : networkMagic)
          .append(" proposals=")
          .append(proposals);
      if (!parametersKnown) {
        return sb.append(" parameters=unknown (").append(forgotten).append(')').toString();
      }
      sb.append(" maxTxSize=").append(maxTxSizes).append(" txFeePolicy=[");
      boolean first = true;
      for (FeePolicy p : feePolicies) {
        sb.append(first ? "" : ", ")
            .append(p.summand())
            .append("+")
            .append(new java.math.BigDecimal(p.multiplierNano(), 9).stripTrailingZeros())
            .append("*s");
        first = false;
      }
      return sb.append(']').toString();
    }
  }

  /**
   * A {@code TxFeePolicy}: {@code [0, #6.24(bstr [a, b])]} with {@code a} and {@code b} in nano
   * units ({@code Chain/Common/TxFeePolicy.hs:93-98}); {@code a} is {@code round}ed to lovelace and
   * must be one ({@code Chain/Common/TxSizeLinear.hs:70-79}; Haskell's {@code round} rounds half to
   * even).
   */
  private static FeePolicy readFeePolicy(CborReader r) {
    require(r.readArrayHeader() == 2, "a TxFeePolicy is not a 2-element array");
    require(r.readUInt() == 0, "a TxFeePolicy tag is not 0");
    CborReader in = new CborReader(r.readCborInCbor());
    require(in.readArrayHeader() == 2, "a TxSizeLinear is not a 2-element array");
    BigInteger aNano = in.readBigInteger();
    BigInteger bNano = in.readBigInteger();
    require(!in.hasRemaining(), "trailing bytes after a TxSizeLinear");
    BigInteger a =
        new java.math.BigDecimal(aNano, 9).setScale(0, RoundingMode.HALF_EVEN).toBigIntegerExact();
    require(
        a.signum() >= 0 && a.compareTo(MAX_LOVELACE) <= 0,
        "a TxSizeLinear summand is not lovelace");
    return new FeePolicy(a.longValueExact(), bNano);
  }

  private static void require(boolean ok, String what) {
    if (!ok) {
      throw new IllegalArgumentException(what);
    }
  }

  /**
   * The facts of an output address, or {@code null} when it is not a CRC-valid Byron address (the
   * rule then abstains on it: refusing such an output is {@link ByronTx#ADDRESS_ENFORCE_PROPERTY}'s
   * decision). Attribute 1 is the derivation path and 2 the network magic; every other key is
   * unknown ({@code Chain/Common/AddrAttributes.hs:121-146}).
   */
  public static AddressFacts addressFacts(byte[] addressCbor) {
    final ByronAddress address;
    try {
      address = ByronAddress.decode(addressCbor);
    } catch (IllegalArgumentException malformed) {
      return null;
    }
    MemorySegment attributes = MemorySegment.ofArray(address.attributesCbor());
    int unknown = unknownAttributesLength(attributes, true);
    if (unknown < 0) {
      return null; // ByronAddress.decode reads the same shape; not reached
    }
    long magic = AddressFacts.NO_MAGIC;
    CborReader a = new CborReader(attributes);
    long pairs = a.readMapHeader();
    for (long i = 0; pairs < 0 ? !a.tryReadBreak() : i < pairs; i++) {
      long key = a.readUInt();
      MemorySegment value = a.readByteString();
      if (key == 2) {
        magic = canonicalWord32(value);
      }
    }
    return new AddressFacts(address.addrType(), unknown, magic);
  }

  /**
   * The summed byte length of the unknown values of an attribute map ({@code
   * unknownAttributesLength}, {@code Chain/Common/Attributes.hs:140-142}), or {@code -1} when the
   * item is not a map of unsigned keys to byte strings. With {@code addressKeys}, keys 1 and 2 are
   * known; otherwise ({@code Attributes ()}) every key is unknown.
   */
  public static int unknownAttributesLength(MemorySegment attributes, boolean addressKeys) {
    try {
      CborReader a = new CborReader(attributes);
      long pairs = a.readMapHeader();
      long total = 0;
      for (long i = 0; pairs < 0 ? !a.tryReadBreak() : i < pairs; i++) {
        long key = a.readUInt();
        long length = a.readByteString().byteSize();
        if (!(addressKeys && (key == 1 || key == 2))) {
          total += length;
        }
      }
      if (a.hasRemaining()) {
        return -1;
      }
      return (int) Math.min(total, Integer.MAX_VALUE);
    } catch (RuntimeException notAMap) {
      return -1;
    }
  }

  /**
   * The value of a canonical CBOR {@code Word32} that fills {@code value} exactly ({@code
   * decodeFullDecoder ... decodeWord32Canonical}, {@code Chain/Common/AddrAttributes.hs:142-145}),
   * or {@link AddressFacts#BAD_MAGIC}.
   */
  static long canonicalWord32(MemorySegment value) {
    long n = value.byteSize();
    if (n < 1) {
      return AddressFacts.BAD_MAGIC;
    }
    int head = value.get(ValueLayout.JAVA_BYTE, 0) & 0xFF;
    if (head >>> 5 != 0) {
      return AddressFacts.BAD_MAGIC;
    }
    int info = head & 0x1F;
    int extra =
        switch (info) {
          case 24 -> 1;
          case 25 -> 2;
          case 26 -> 4;
          default -> info < 24 ? 0 : -1;
        };
    if (extra < 0 || n != 1 + extra) {
      return AddressFacts.BAD_MAGIC;
    }
    long v = info < 24 ? info : 0;
    for (int i = 1; i <= extra; i++) {
      v = (v << 8) | (value.get(ValueLayout.JAVA_BYTE, i) & 0xFF);
    }
    long min = extra == 0 ? 0 : extra == 1 ? 24 : extra == 2 ? 0x100 : 0x10000;
    return v < min ? AddressFacts.BAD_MAGIC : v;
  }

  /**
   * Judge one transaction.
   *
   * @param context the parameters, or {@code null} when the fold has none (the size, fee and magic
   *     checks then abstain)
   * @param outputs the facts of each output address, in order ({@code null} for one that does not
   *     decode)
   * @param fee the transaction's fee {@code inputs - outputs}, or {@code null} when an input did
   *     not resolve (the inputs rule refuses it). A negative fee is the value rule's refusal
   *     ({@code FoldValueRule}); this rule does not count it again.
   * @param allInputsRedeem whether every input spends a redeem address, or {@code null} when the
   *     fold does not know the address of an input that is not one
   */
  public static Judgement judge(
      Context context,
      ByronTx tx,
      List<AddressFacts> outputs,
      BigInteger fee,
      Boolean allInputsRedeem) {
    boolean abstained = false;
    // validateTx: the transaction's attributes (all unknown).
    if (tx.unknownAttributesLength() < 0) {
      abstained = true;
    } else if (tx.unknownAttributesLength() >= MAX_UNKNOWN_ATTRIBUTES) {
      return fail(
          "TxValidationUnknownAttributes: "
              + tx.unknownAttributesLength()
              + " bytes of unknown transaction attributes");
    }
    // validateTxOutNM, per output.
    for (int j = 0; j < outputs.size(); j++) {
      AddressFacts out = outputs.get(j);
      if (out == null) {
        abstained = true;
        continue;
      }
      if (out.unknownAttributesLength() >= MAX_UNKNOWN_ATTRIBUTES) {
        return fail(
            "TxValidationUnknownAddressAttributes: output "
                + j
                + " has "
                + out.unknownAttributesLength()
                + " bytes of unknown address attributes");
      }
      Verdict magic = magicVerdict(context, out.magic());
      if (magic == Verdict.FAIL) {
        return fail(
            "TxValidationNetworkMagicMismatch: output "
                + j
                + " carries "
                + (out.magic() == AddressFacts.NO_MAGIC
                    ? "no network magic"
                    : out.magic() == AddressFacts.BAD_MAGIC
                        ? "an undecodable network magic"
                        : "network magic " + out.magic())
                + ", the network's is "
                + (context.networkMagic == NetworkMagicSetting.REQUIRES_NO_MAGIC
                    ? "none"
                    : context.protocolMagic));
      }
      abstained |= magic == Verdict.ABSTAIN;
    }
    // The size and fee checks need the parameters and the size of the [tx, witnesses] item.
    boolean parameters = context != null && context.parametersKnown && tx.auxSize() >= 0;
    // validateTxAux: the size.
    long size = tx.auxSize();
    if (!parameters) {
      abstained = true;
    } else if (size > context.maxTxSizes.last()) {
      return fail(
          "TxValidationTxTooLarge: "
              + size
              + " bytes, above every possible maxTxSize "
              + context.maxTxSizes);
    } else if (size > context.maxTxSizes.first()) {
      abstained = true;
    }
    // validateTxAux: the minimum fee.
    if (fee == null) {
      abstained = true;
    } else if (fee.signum() >= 0 && !Boolean.TRUE.equals(allInputsRedeem)) {
      if (!parameters) {
        abstained = true;
      } else {
        Verdict feeVerdict = feeVerdict(context, size, fee);
        if (feeVerdict == Verdict.FAIL && allInputsRedeem == null) {
          abstained = true; // it may be a redeem transaction, which pays no minimum fee
        } else if (feeVerdict == Verdict.FAIL) {
          return fail(
              "TxValidationFeeTooSmall: fee "
                  + fee
                  + " for "
                  + size
                  + " bytes is below the minimum of every possible txFeePolicy");
        } else {
          abstained |= feeVerdict == Verdict.ABSTAIN;
        }
      }
    }
    return new Judgement(abstained ? Verdict.ABSTAIN : Verdict.PASS, null);
  }

  private static Judgement fail(String why) {
    return new Judgement(Verdict.FAIL, why);
  }

  /** The network magic check of one output ({@code validateTxOutNM}, {@code :291-295}). */
  private static Verdict magicVerdict(Context context, long magic) {
    if (context == null) {
      return Verdict.ABSTAIN;
    }
    if (magic == AddressFacts.BAD_MAGIC) {
      return Verdict.FAIL; // the node does not decode the address at all
    }
    boolean validWithoutMagic = magic == AddressFacts.NO_MAGIC;
    boolean validWithMagic = magic == context.protocolMagic;
    if (context.networkMagic == NetworkMagicSetting.REQUIRES_NO_MAGIC) {
      return validWithoutMagic ? Verdict.PASS : Verdict.FAIL;
    }
    if (context.networkMagic == NetworkMagicSetting.REQUIRES_MAGIC) {
      return validWithMagic ? Verdict.PASS : Verdict.FAIL;
    }
    return validWithoutMagic || validWithMagic ? Verdict.ABSTAIN : Verdict.FAIL;
  }

  /** The minimum-fee check over every possible fee policy. */
  private static Verdict feeVerdict(Context context, long size, BigInteger fee) {
    boolean anyPass = false;
    boolean anyFail = false;
    boolean anyUnknown = false;
    for (FeePolicy policy : context.feePolicies) {
      Verdict v = minFeeVerdict(policy, size, fee);
      anyPass |= v == Verdict.PASS;
      anyFail |= v == Verdict.FAIL;
      anyUnknown |= v == Verdict.ABSTAIN;
    }
    if (anyFail && !anyPass && !anyUnknown) {
      return Verdict.FAIL;
    }
    return anyPass && !anyFail && !anyUnknown ? Verdict.PASS : Verdict.ABSTAIN;
  }

  /**
   * {@code fee >= a + ceiling(size * b)} under one policy ({@code calculateTxSizeLinear}). The
   * product is a {@code Word64} lovelace ({@code scaleLovelaceRationalUp}); outside {@code [0,
   * 2^64)} its wrap-around is not modelled and the policy abstains. A sum above the maximum
   * lovelace is the node's {@code LovelaceOverflow}, a refusal.
   */
  static Verdict minFeeVerdict(FeePolicy policy, long size, BigInteger fee) {
    BigInteger product = BigInteger.valueOf(size).multiply(policy.multiplierNano());
    BigInteger[] qr = product.divideAndRemainder(NANO);
    BigInteger scaled = qr[1].signum() > 0 ? qr[0].add(BigInteger.ONE) : qr[0]; // ceiling
    if (scaled.signum() < 0 || scaled.bitLength() > 64) {
      return Verdict.ABSTAIN;
    }
    BigInteger minFee = BigInteger.valueOf(policy.summand()).add(scaled);
    if (minFee.compareTo(MAX_LOVELACE) > 0) {
      return Verdict.FAIL;
    }
    return fee.compareTo(minFee) >= 0 ? Verdict.PASS : Verdict.FAIL;
  }
}
