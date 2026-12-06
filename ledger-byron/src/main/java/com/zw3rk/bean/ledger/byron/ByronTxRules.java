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
import java.util.List;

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
 * <p><b>Where the parameters come from.</b> The genesis's {@code blockVersionData} is the first
 * value of {@code maxTxSize} and {@code txFeePolicy}; an update proposal changes them once the
 * update system adopts it at an epoch boundary. {@link Context} follows that system ({@link
 * ByronUpdates}: registration, votes, confirmation, endorsements, the stability windows and the
 * bump at the epoch boundary) block by block, so each transaction is judged under the parameters
 * the node had adopted at its block: one value each, and every check that has its facts gives a
 * plain verdict.
 *
 * <p><b>When the rule abstains</b> (accepts and counts), exactly:
 *
 * <ul>
 *   <li>the size and fee checks, when the parameters are not known: the fold has no genesis
 *       parameters; it started from a checkpoint (which holds no update state); the genesis lacks
 *       the update system's facts ({@code protocolConsts.k}, {@code bootStakeholders}, {@code
 *       heavyDelegation}, {@code updateImplicit}, {@code softforkRule}) and a block carried a
 *       proposal or a vote; a block's header, delegation or update payload did not read; or a block
 *       broke an update or delegation rule the node refuses it for ({@link
 *       ByronUpdates#anomaly()}), after which the node's state is not defined. Each sets the
 *       parameters unknown for the rest of the chain ({@link Context#forget}), with its reason;
 *   <li>the fee check, when an input's address is not known (a coin-only seed, a checkpoint, or an
 *       output whose address does not decode) and the fee is below the minimum: the input may be a
 *       redeem one, which pays none;
 *   <li>the size check, for a transaction not read from a block (its size is not known);
 *   <li>the fee check, when the minimum fee's product leaves {@code [0, 2^64)} ({@link
 *       #minFeeVerdict});
 *   <li>the network-magic check, when the node configuration's {@code RequiresNetworkMagic} is not
 *       known (it then refuses only what both settings refuse);
 *   <li>an output address that does not decode (refusing it is {@link
 *       ByronTx#ADDRESS_ENFORCE_PROPERTY}'s decision), and transaction attributes that are not a
 *       map.
 * </ul>
 */
public final class ByronTxRules {

  private ByronTxRules() {}

  /** One check's, or one transaction's, outcome. */
  public enum Verdict {
    /** Every check had its facts and accepts it under the adopted parameters. */
    PASS,
    /** A check lacks a fact it needs (see the class comment): accepted, counted. */
    ABSTAIN,
    /** A check refuses it under the adopted parameters, as the node does. */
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

  /**
   * The genesis facts the rule judges with: the protocol magic, {@code blockVersionData}'s {@code
   * maxTxSize} and {@code txFeePolicy}, and the facts the update system starts from.
   *
   * @param updateSystem the update system's genesis ({@link ByronUpdates.Genesis}, whose parameters
   *     carry the same {@code maxTxSize} and {@code txFeePolicy}), or {@code null} when the genesis
   *     document does not state them readably
   */
  public record Genesis(
      long protocolMagic, long maxTxSize, FeePolicy feePolicy, ByronUpdates.Genesis updateSystem) {

    /**
     * The genesis facts without the update system's: the parameters are the genesis values until a
     * block carries a proposal or a vote, and unknown from then on.
     */
    public Genesis(long protocolMagic, long maxTxSize, FeePolicy feePolicy) {
      this(protocolMagic, maxTxSize, feePolicy, null);
    }

    /** The parameters at the chain's start. */
    ByronUpdates.Params params() {
      return updateSystem != null
          ? updateSystem.params()
          : new ByronUpdates.Params(maxTxSize, feePolicy, 0, 0);
    }
  }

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
   * protocol parameters adopted at the current block, followed through the update system ({@link
   * ByronUpdates}). Mutable; confined to the fold's thread.
   *
   * <p>Per block, in the node's order: {@link #enterBlock} (the chain tick at the block's slot: the
   * epoch transition and the delegation activations), then the block's transactions under {@link
   * #params()}, then {@link #leaveBlock} (the block's certificates, proposal, votes and
   * endorsement).
   */
  public static final class Context {
    private final long protocolMagic;
    private final NetworkMagicSetting networkMagic; // null: not known
    private final ByronUpdates.Params genesisParams;
    private ByronUpdates updates; // null: the genesis lacks the update system's facts
    private boolean parametersKnown = true;
    private String forgotten;

    /**
     * @param networkMagic the node configuration's setting, or {@code null} when it is not known
     */
    public Context(Genesis genesis, NetworkMagicSetting networkMagic) {
      this.protocolMagic = genesis.protocolMagic();
      this.networkMagic = networkMagic;
      this.genesisParams = genesis.params();
      this.updates =
          genesis.updateSystem() == null ? null : new ByronUpdates(genesis.updateSystem());
    }

    private Context(Context o) {
      this.protocolMagic = o.protocolMagic;
      this.networkMagic = o.networkMagic;
      this.genesisParams = o.genesisParams;
      this.updates = o.updates == null ? null : o.updates.copy();
      this.parametersKnown = o.parametersKnown;
      this.forgotten = o.forgotten;
    }

    /** An independent copy (a rollback point): applying blocks to one leaves the other as is. */
    public Context copy() {
      return new Context(this);
    }

    /** Whether the parameters in force are known (see {@link #forget}). */
    public boolean parametersKnown() {
      return parametersKnown;
    }

    /** The adopted parameters at the current block; meaningful while {@link #parametersKnown}. */
    public ByronUpdates.Params params() {
      return updates == null ? genesisParams : updates.adopted();
    }

    /** The update system's events, in order ({@link ByronUpdates#events}; empty without it). */
    public List<String> events() {
      return updates == null ? List.of() : updates.events();
    }

    /** Every adoption since genesis, in order (empty without the update system's facts). */
    public List<ByronUpdates.Adoption> adoptions() {
      return updates == null ? List.of() : updates.history();
    }

    /**
     * Stop judging by the parameters: the fold no longer knows the update state the node holds (it
     * started from a checkpoint, met a block it cannot read, or a block the node refuses). The size
     * and fee checks abstain from then on.
     */
    public void forget(String why) {
      if (parametersKnown) {
        parametersKnown = false;
        forgotten = why;
      }
    }

    /**
     * The chain tick at a block's slot, before its transactions are judged. Returns the block's
     * place for {@link #leaveBlock}, or {@code null} when the parameters are not known (then or any
     * more).
     */
    public ByronUpdates.Place enterBlock(byte[] rawBlock) {
      if (!parametersKnown) {
        return null;
      }
      if (updates == null) {
        return new ByronUpdates.Place(false, -1, -1); // nothing to tick without the update system
      }
      final ByronUpdates.Place place;
      try {
        place = ByronUpdates.readPlace(rawBlock, updates.epochSlots());
      } catch (IllegalArgumentException unreadable) {
        forget(unreadable.getMessage());
        return null;
      }
      updates.tick(place.slot());
      return checked(place);
    }

    /**
     * A block's certificates, update payload and endorsement, after its transactions.
     *
     * @param place what {@link #enterBlock} returned for this block
     * @param updatePayload the block's update payload as {@link ByronTx.Body} carries it ({@code
     *     null} for a boundary block)
     */
    public void leaveBlock(ByronUpdates.Place place, byte[] rawBlock, byte[] updatePayload) {
      if (!parametersKnown || place == null) {
        return;
      }
      if (updates == null) {
        if (updatePayload != null && !emptyUpdatePayload(updatePayload)) {
          forget(
              "a block carries an update proposal or vote, and the genesis lacks the update"
                  + " system's facts to follow it");
        }
        return;
      }
      if (place.boundary()) {
        updates.endBoundary(place.slot());
        return;
      }
      final ByronUpdates.Signal signal;
      try {
        signal = ByronUpdates.readSignal(rawBlock);
      } catch (IllegalArgumentException unreadable) {
        forget(unreadable.getMessage());
        return;
      }
      updates.applyBlock(place.slot(), signal);
      checked(place);
    }

    private ByronUpdates.Place checked(ByronUpdates.Place place) {
      if (updates.anomaly() != null) {
        forget("a block the node refuses: " + updates.anomaly());
        return null;
      }
      return place;
    }

    private static boolean emptyUpdatePayload(byte[] payload) {
      try {
        List<Object> read = ByronUpdates.readUpdatePayload(MemorySegment.ofArray(payload));
        return read.get(0) == null && ((List<?>) read.get(1)).isEmpty();
      } catch (RuntimeException unreadable) {
        return false;
      }
    }

    /** What the rule judges with, for a report line. */
    public String describe() {
      StringBuilder sb = new StringBuilder();
      sb.append("protocolMagic=")
          .append(protocolMagic)
          .append(" networkMagic=")
          .append(networkMagic == null ? "unknown" : networkMagic);
      if (updates != null) {
        sb.append(' ').append(updates.counts());
      } else {
        sb.append(" updateSystem=none");
      }
      if (!parametersKnown) {
        sb.append(" parameters=unknown (").append(forgotten).append(')');
      } else {
        sb.append(" adopted=")
            .append(
                updates == null ? ByronUpdates.ProtocolVersion.INITIAL : updates.adoptedVersion())
            .append(' ')
            .append(params());
      }
      for (ByronUpdates.Adoption a : adoptions()) {
        sb.append("\n  adopted at ").append(a);
      }
      return sb.toString();
    }
  }

  /**
   * A {@code TxFeePolicy}: {@code [0, #6.24(bstr [a, b])]} with {@code a} and {@code b} in nano
   * units ({@code Chain/Common/TxFeePolicy.hs:93-98}); {@code a} is {@code round}ed to lovelace and
   * must be one ({@code Chain/Common/TxSizeLinear.hs:70-79}; Haskell's {@code round} rounds half to
   * even).
   */
  static FeePolicy readFeePolicy(CborReader r) {
    require(r.readArrayHeader() == 2, "a TxFeePolicy is not a 2-element array");
    require(r.readUInt() == 0, "a TxFeePolicy tag is not 0");
    // CN1: upstream reads this wrapper with decodeNestedCborBytes >> decodeBytes at byronProtVer=1,
    // definite-only below decoder version 12, so an indefinite byte string is refused.
    CborReader in = new CborReader(r.readCborInCborDefinite());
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
    // HC12 x HC49: the facts come from the address's structure, not from its canonicity. An
    // address whose only fault is HC49's (a non-canonical magic, an unsorted or indefinite
    // attribute map, a non-canonical type) is still judged here, so a wrong or non-canonical magic
    // FAILs and long unknown attributes FAIL. Its decode failure is ByronTx's to refuse.
    final ByronAddress address;
    try {
      address = ByronAddress.decodeStructure(addressCbor);
    } catch (IllegalArgumentException malformed) {
      return null;
    }
    MemorySegment attributes = MemorySegment.ofArray(address.attributesCbor());
    int unknown = unknownAttributesLength(attributes, true);
    if (unknown < 0) {
      return null; // ByronAddress.decodeStructure reads the same shape; not reached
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
    ByronUpdates.Params params = parameters ? context.params() : null;
    // validateTxAux: the size.
    long size = tx.auxSize();
    if (!parameters) {
      abstained = true;
    } else if (size > params.maxTxSize()) {
      return fail(
          "TxValidationTxTooLarge: "
              + size
              + " bytes, above the adopted maxTxSize "
              + params.maxTxSize());
    }
    // validateTxAux: the minimum fee.
    if (fee == null) {
      abstained = true;
    } else if (fee.signum() >= 0 && !Boolean.TRUE.equals(allInputsRedeem)) {
      if (!parameters) {
        abstained = true;
      } else {
        Verdict feeVerdict = minFeeVerdict(params.txFeePolicy(), size, fee);
        if (feeVerdict == Verdict.FAIL && allInputsRedeem == null) {
          abstained = true; // it may be a redeem transaction, which pays no minimum fee
        } else if (feeVerdict == Verdict.FAIL) {
          return fail(
              "TxValidationFeeTooSmall: fee "
                  + fee
                  + " for "
                  + size
                  + " bytes is below the minimum of the adopted txFeePolicy");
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
