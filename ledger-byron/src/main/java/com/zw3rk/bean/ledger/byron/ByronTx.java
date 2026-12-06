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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A decoded Byron transaction (genesis-sync M8.5, ledger) — the era's UTxO-bearing payload, for the
 * Byron part of a from-genesis mainnet replay. Byron's tx format predates Shelley's:
 *
 * <pre>
 *   block body  = [txPayload, sscPayload, dlgPayload, updPayload]
 *   txPayload   = [* [tx, [* witness]]]            ; per tx: the tx + its witnesses
 *   tx          = [[+ txin], [+ txout], attributes]
 *   txin        = [0, #6.24(bstr .cbor [txid, Word16])] ; the common "regular" input (0..65535)
 *   txout       = [address, u64]                         ; address = the Byron [#6.24(...), crc] form
 * </pre>
 *
 * <p><b>TxId</b> = {@code Blake2b256(verbatim tx bytes)} (cardano-ledger {@code
 * serializeCborHash}). Confirmed against real mainnet Byron: replaying chunks 0–60, 990,861 of
 * 1,004,275 inputs resolve to a previous tx's id under this rule (the rest spend genesis/AVVM
 * outputs). Real mainnet Byron uses <b>indefinite-length</b> CBOR arrays, so the decoder is
 * length-form agnostic.
 *
 * <p>The UTxO replay consumes {@link Input}s and produces {@link Output}s keyed by {@code (txId,
 * index)}; each input is authorised by the parallel {@link #witnesses} ({@link ByronWitness} —
 * Ed25519 signature + address binding). {@code byte[]} accessors return internal references; treat
 * as read-only.
 *
 * <p>HC12: {@link #auxSize} and {@link #unknownAttributesLength} are what {@link ByronTxRules}
 * judges a transaction's size, minimum fee and attributes by.
 *
 * @param auxSize the byte length of the transaction's {@code [tx, witnesses]} item as the block
 *     carries it ({@code -1} when not known): the {@code txSize} of {@code validateTxAux}
 *     (cardano-ledger a8202cd7f3, {@code
 *     eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:183-193, :224-225}, {@code
 *     BS.length txBytes} of the {@code ATxAux} annotation)
 * @param unknownAttributesLength the summed byte length of the values of the transaction's
 *     attribute map, all of which are unknown ({@code Attributes ()}; {@code
 *     Chain/Common/Attributes.hs:129-130, :140-142}; {@code Chain/UTxO/Validation.hs:249-251}), or
 *     {@code -1} when the attributes are not a map of unsigned keys to byte strings
 */
public record ByronTx(
    byte[] txId,
    List<Input> inputs,
    List<Output> outputs,
    List<ByronWitness> witnesses,
    int auxSize,
    int unknownAttributesLength) {

  /**
   * A transaction not read from a block: its size and attributes are not known, so the size, fee
   * and attribute checks of {@link ByronTxRules} abstain on it.
   */
  public ByronTx(
      byte[] txId, List<Input> inputs, List<Output> outputs, List<ByronWitness> witnesses) {
    this(txId, inputs, outputs, witnesses, -1, -1);
  }

  /**
   * A decoded Byron block body: its transactions and the verbatim bytes of its update payload
   * ({@code null} for a boundary block, which carries none).
   */
  public record Body(List<ByronTx> txs, byte[] updatePayload) {}

  /**
   * Maximum lovelace value in Byron ({@code Cardano.Chain.Common.Lovelace.maxLovelaceVal =
   * 45_000_000_000_000_000}, {@code
   * eras/byron/ledger/impl/src/Cardano/Chain/Common/Lovelace.hs:107-112, 179-187}).
   */
  public static final long MAX_LOVELACE = 45_000_000_000_000_000L;

  /**
   * Switch for refusing a transaction whose output address is not a CRC-valid Byron address. The
   * node's {@code TxOut} decoder reads the address with {@code decodeCrcProtected} and fails the
   * block on a CRC or payload mismatch (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Tx.hs:216-219}, {@code
   * Cardano/Chain/Common/Address.hs:167-176}, {@code Cardano/Chain/Common/CBOR.hs:125-140}). The
   * checks here are ones that decode makes, so they refuse nothing the node accepts: a definite
   * two-element array, a tag-24 definite payload byte string, a matching CRC, a definite
   * three-element payload, a definite 28-byte root, attributes as {@code decodeMapSkel} reads them
   * (HC49: definite map, strictly increasing Word8 keys, definite byte-string values, a canonical
   * Word32 magic and derivation path), and a canonical Word8 address type of 0 or 2 (L1). They are
   * not claimed to be every rule of that decode; one it makes and bean does not would make bean
   * accept more, never refuse more.
   *
   * <p>Default ON since 2026-11-15 (ZD M1 "count first, then flip"): with the switch on, the
   * Mithril-certified mainnet Byron chunks 0-207 (2,400,911 transactions) and the preprod Byron
   * chunks 0-4 decode without one refusal. {@code false} (trimmed, case-insensitive) is the escape
   * hatch back to count and log; any other value keeps the refusal.
   */
  public static final String ADDRESS_ENFORCE_PROPERTY = "cardano.bean.byron.address.enforce";

  private static final System.Logger LOG = System.getLogger(ByronTx.class.getName());

  private static final AtomicLong MALFORMED_ADDRESSES = new AtomicLong();

  /** How many output addresses failed the Byron address decode since start (counted, not fatal). */
  public static long malformedAddressCount() {
    return MALFORMED_ADDRESSES.get();
  }

  /**
   * Whether a malformed output address is refused: unless {@link #ADDRESS_ENFORCE_PROPERTY} is
   * {@code false}.
   */
  static boolean addressEnforced() {
    String value = System.getProperty(ADDRESS_ENFORCE_PROPERTY);
    return value == null || !value.trim().equalsIgnoreCase("false");
  }

  /**
   * The output address must read as a CRC-valid Byron address ({@link
   * ByronAddress#decodeRootInto}). Counts a failure and refuses it, unless {@link
   * #ADDRESS_ENFORCE_PROPERTY} is {@code false} (then it is logged and accepted).
   */
  private static void checkOutputAddress(byte[] address, byte[] scratchRoot) {
    try {
      ByronAddress.decodeRootInto(address, scratchRoot, 0);
    } catch (RuntimeException malformed) {
      long n = MALFORMED_ADDRESSES.incrementAndGet();
      if (addressEnforced()) {
        throw new CborException("Byron TxOut address is not a CRC-valid Byron address", malformed);
      }
      if (n == 1 || n % 1000 == 0) {
        LOG.log(
            System.Logger.Level.WARNING,
            "Byron TxOut address is not a CRC-valid Byron address ("
                + malformed.getMessage()
                + "); counted #"
                + n
                + ", accepted because -D"
                + ADDRESS_ENFORCE_PROPERTY
                + "=false");
      }
    }
  }

  /** A spent input: a previous tx's id (32 bytes when decoded from a block) and output index. */
  public record Input(byte[] txId, long index) {}

  /** A produced output: the verbatim Byron address bytes and the lovelace amount. */
  public record Output(byte[] address, long coin) {}

  /**
   * Decode all transactions in a Byron block (the body's {@code txPayload}). An EBB (tag 0) or a
   * main block with no txs yields an empty list. Each tx's id is {@code Blake2b256} of its verbatim
   * bytes. An input is the regular form {@code [0, #6.24(...)]}; Byron has no other, and an input
   * of any other tag is refused, as the node refuses it.
   *
   * @throws com.zw3rk.bean.cbor.CborException if the bytes are not a Byron block. Only the
   *     boundary (tag 0) and main (tag 1) arms exist, so any other tag is corruption — returning an
   *     empty list for it would make a corrupted block a silent no-op in the UTxO fold, i.e. a
   *     block whose transactions are dropped rather than rejected. Also thrown for a transaction
   *     input whose tag is not 0, whose tx id is not 32 bytes, whose index is not a Word16
   *     (0..65535), or whose envelope carries anything past {@code [txid, index]}; for a
   *     transaction, input, output, witness, or witness-payload item that is not a 2-element array,
   *     or a transaction with anything past its attributes; for a transaction that is not a
   *     3-element array or has empty inputs or outputs; and for a witness whose tag is not 0 or 2,
   *     or whose key/sig lengths are wrong (64-byte XPub / 32-byte redeem key, 64-byte signature).
   */
  public static List<ByronTx> decodeBlockTxs(byte[] rawBlock) {
    return decodeBlock(rawBlock).txs();
  }

  /**
   * As {@link #decodeBlockTxs}, also returning the block's update payload (the fourth body item) as
   * its verbatim bytes, for the parameter tracking of {@link ByronTxRules}.
   *
   * @throws com.zw3rk.bean.cbor.CborException exactly when {@link #decodeBlockTxs} throws
   */
  public static Body decodeBlock(byte[] rawBlock) {
    // AD181: the shared [tag, block] envelope reader (arity, boundary block element, trailing).
    ByronEnvelope.Opened envelope = ByronEnvelope.open(rawBlock);
    long tag = envelope.tag();
    if (tag == 0) {
      return new Body(List.of(), null); // EBB: a boundary block carries no transactions
    }
    if (tag != 1) {
      throw new CborException("not a Byron block: era tag " + Long.toUnsignedString(tag));
    }
    CborReader ir = new CborReader(envelope.block());
    // ZD31: the arities and the end of each item are the node's. Block is `enforceSize "Block" 3`
    // and Body `enforceSize "Body" 4`, and a block is read whole (cardano-ledger 9df9f98c,
    // Byron/Chain/Block/Block.hs decCBORABlock; Chain/Block/Body.hs:81-88).
    long innerLen = ir.readArrayHeader(); // [header, body, extra]
    if (innerLen != 3) {
      throw new CborException("Byron block must be a 3-element array, was " + innerLen);
    }
    ir.readRawItem(); // header
    CborReader br = new CborReader(ir.readRawItem());
    requireEmptyExtraBodyData(ir);
    if (ir.hasRemaining()) {
      throw new CborException("trailing bytes after a Byron block's extra field");
    }
    long bodyLen = br.readArrayHeader(); // body = [txPayload, ssc, dlg, upd]
    if (bodyLen != 4) {
      throw new CborException("Byron block body must be a 4-element array, was " + bodyLen);
    }

    List<ByronTx> txs = new ArrayList<>();
    StrictCborReader.forEachItem(
        br,
        () -> {
          long auxStart = br.position();
          if (br.readArrayHeader() != 2) {
            throw new CborException("Byron TxAux must be a 2-element array");
          }
          byte[] txBytes = CborSegments.bytes(br.readRawItem());
          List<ByronWitness> witnesses = decodeWitnesses(br.readRawItem());
          txs.add(decodeTx(txBytes, witnesses, Math.toIntExact(br.position() - auxStart)));
        });
    // The ssc, delegation and update payloads are not folded into the UTxO, but they must be
    // well-formed CBOR items and nothing may follow them (their inner grammar is not checked here).
    br.skipValue(); // ssc
    br.skipValue(); // dlg
    byte[] updatePayload = CborSegments.bytes(br.readRawItem());
    if (br.hasRemaining()) {
      throw new CborException("trailing bytes after a Byron block body");
    }
    return new Body(txs, updatePayload);
  }

  /**
   * Decode a tx's witness list: each {@code [tag, #6.24(bstr .cbor [key, sig])]} (tag 0 VK / 2
   * redeem).
   */
  private static List<ByronWitness> decodeWitnesses(MemorySegment witnessCbor) {
    CborReader wr = new CborReader(witnessCbor);
    List<ByronWitness> witnesses = new ArrayList<>();
    StrictCborReader.forEachItem(
        wr,
        () -> {
          if (wr.readArrayHeader() != 2) {
            throw new CborException("Byron TxInWitness must be a 2-element array");
          }
          long tag = wr.readUInt();
          if (tag != 0 && tag != 2) {
            throw new CborException(
                "Unsupported Byron TxInWitness tag: " + Long.toUnsignedString(tag));
          }
          // readCborInCbor enforces the #6.24 tag; reading the tag and discarding its value would
          // accept any tag at all on the witness envelope.
          CborReader ir = new CborReader(wr.readCborInCbor());
          long pairLen = ir.readArrayHeader(); // [key, sig]
          if (pairLen != 2) {
            throw new CborException(
                "Byron witness payload must be a 2-element array, got "
                    + Long.toUnsignedString(pairLen));
          }
          byte[] key = CborSegments.bytes(ir.readByteString());
          byte[] sig = CborSegments.bytes(ir.readByteString());
          if (ir.hasRemaining()) {
            throw new CborException("Trailing bytes in Byron witness payload");
          }
          int expectedKeyLen = (tag == 2) ? 32 : 64;
          if (key.length != expectedKeyLen || sig.length != 64) {
            throw new CborException(
                "Invalid Byron witness key/sig length: key " + key.length + ", sig " + sig.length);
          }
          witnesses.add(new ByronWitness(tag == 2, key, sig));
        });
    return witnesses;
  }

  /** Decode one Byron {@code tx = [[+ txin], [+ txout], attributes]} from its verbatim bytes. */
  private static ByronTx decodeTx(byte[] txBytes, List<ByronWitness> witnesses, int auxSize) {
    byte[] txId = Blake2b.hash256(txBytes);
    CborReader tr = new CborReader(MemorySegment.ofArray(txBytes));
    long txLen = tr.readArrayHeader(); // [inputs, outputs, attrs]
    if (txLen != 3) {
      throw new CborException(
          "Byron Tx must be a 3-element array, got " + Long.toUnsignedString(txLen));
    }

    List<Input> inputs = new ArrayList<>();
    StrictCborReader.forEachItem(
        tr,
        () -> {
          if (tr.readArrayHeader() != 2) {
            throw new CborException("Byron TxIn must be a 2-element array");
          }
          long tag = tr.readUInt();
          if (tag == 0) {
            // readCborInCbor enforces the #6.24 tag on the input envelope (it was previously read
            // and discarded, so any tag passed).
            CborReader er = new CborReader(tr.readCborInCbor());
            if (er.readArrayHeader() != 2) {
              throw new CborException("Byron TxIn payload must be a 2-element array");
            }
            byte[] inputTxId = CborSegments.bytes(er.readByteString());
            if (inputTxId.length != 32) {
              // T16: the id is a Hash Tx, a Blake2b-256 digest, and the node fails any other
              // length ("AbstractHash" "Bytes not expected length"; cardano-ledger a8202cd7f3,
              // eras/byron/crypto/src/Cardano/Crypto/Hashing.hs:153-167, :260-261). The UTxO folds
              // key an outpoint by exactly these 32 bytes.
              throw new CborException(
                  "Byron TxIn: the tx id must be 32 bytes, got " + inputTxId.length);
            }
            // Byron's txin index is a Word16 (see the CDDL above, 0..65535); an unbounded read
            // would accept an index no Byron transaction can carry and silently widen the UTxO
            // key domain.
            long index = new StrictCborReader(er).readUInt16Exact();
            if (er.hasRemaining()) {
              throw new CborException("Trailing bytes in Byron TxIn payload");
            }
            inputs.add(new Input(inputTxId, index));
          } else {
            // C9: TxIn has the one constructor, tag 0. The node fails every other tag as
            // DecoderErrorUnknownTag "TxIn" (cardano-ledger a8202cd7f3,
            // eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Tx.hs:171-177). Skipping the input
            // returned the transaction without it, and the UTxO fold then applied a transaction
            // the node never decodes, on the inputs that were left.
            throw new CborException("Byron TxIn: unknown tag " + Long.toUnsignedString(tag));
          }
        });
    if (inputs.isEmpty()) {
      throw new CborException("Byron Tx inputs must not be empty");
    }

    List<Output> outputs = new ArrayList<>();
    byte[] scratchRoot = new byte[28];
    StrictCborReader.forEachItem(
        tr,
        () -> {
          if (tr.readArrayHeader() != 2) {
            throw new CborException("Byron TxOut must be a 2-element array");
          }
          byte[] address = CborSegments.bytes(tr.readRawItem()); // verbatim Byron address item
          checkOutputAddress(address, scratchRoot);
          long coin = tr.readUInt();
          if (coin < 0 || coin > MAX_LOVELACE) {
            throw new CborException(
                "Byron TxOut coin out of [0, "
                    + MAX_LOVELACE
                    + "] range: "
                    + Long.toUnsignedString(coin));
          }
          outputs.add(new Output(address, coin));
        });
    if (outputs.isEmpty()) {
      throw new CborException("Byron Tx outputs must not be empty");
    }
    // HC49: the attributes must have upstream's shape (the decode fails otherwise); HC12: the
    // lengths of their values are what the Byron rules judge.
    MemorySegment attributes = tr.readRawItem();
    requireTxAttributes(new CborReader(attributes));
    int unknownAttributesLength = ByronTxRules.unknownAttributesLength(attributes, false);
    if (tr.hasRemaining()) {
      throw new CborException("Trailing bytes in Byron Tx");
    }

    return new ByronTx(txId, inputs, outputs, witnesses, auxSize, unknownAttributesLength);
  }

  /**
   * HC49 residual: the block's {@code extra} is the deprecated ExtraBodyData, dropped by {@code
   * enforceSize "ExtraBodyData" 1 >> dropEmptyAttributes} (cardano-ledger {@code a8202cd7f3},
   * {@code eras/byron/ledger/impl/src/Cardano/Chain/Block/Block.hs:326-335}, {@code
   * Chain/Common/Attributes.hs:241-244}; identical at {@code cardano-ledger-conway-1.22.1.0}): a
   * definite one-element array holding a definite empty map, {@code [{}]}. Anything else fails the
   * block upstream.
   */
  private static void requireEmptyExtraBodyData(CborReader r) {
    long arity = r.readArrayHeader();
    if (arity != 1) {
      throw new CborException("Byron block ExtraBodyData must be a 1-element array, was " + arity);
    }
    long pairs = r.readMapHeader();
    if (pairs != 0) {
      throw new CborException(
          "Byron block ExtraBodyData attributes must be an empty definite map, was " + pairs);
    }
  }

  /**
   * HC49: a transaction's {@code attributes} are {@code Attributes ()}, read by {@code
   * decCBORAttributes} as {@code Map Word8 LBS.ByteString} (cardano-ledger {@code a8202cd7f3},
   * {@code eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Tx.hs:110-113}, {@code
   * Chain/Common/Attributes.hs:129-130, :213-219}; identical at {@code
   * cardano-ledger-conway-1.22.1.0}). A Byron block decodes at {@code byronProtVer = 1}, below 2,
   * so the map is {@code decodeMapSkel} ({@code libs/cardano-ledger-binary/.../Decoder.hs:726-756,
   * :800-813}): a definite length, keys strictly increasing, each key a {@code decodeWord8} (any
   * width up to 255), each value a definite byte string ({@code decodeBytes}). Unknown keys are
   * kept unparsed upstream, so they are accepted here. Any other shape fails the block upstream.
   */
  private static void requireTxAttributes(CborReader r) {
    long pairs = r.readMapHeader();
    if (pairs < 0) {
      throw new CborException("Byron Tx attributes must be a definite-length map");
    }
    long previous = -1;
    for (long i = 0; i < pairs; i++) {
      long key = r.readUInt();
      if (key < 0 || key > 255) {
        throw new CborException(
            "Byron Tx attribute key must be a Word8, was " + Long.toUnsignedString(key));
      }
      if (key <= previous) {
        throw new CborException(
            "Byron Tx attribute keys must be strictly increasing: " + key + " after " + previous);
      }
      previous = key;
      r.readByteStringDefinite();
    }
  }
}
