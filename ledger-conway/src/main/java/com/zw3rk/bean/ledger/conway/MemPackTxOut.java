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
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Comparator;

/**
 * Re-encode a UTxO-HD MemPack {@code TxOut} (a value in the snapshot's {@code tables} map) as a
 * Conway CBOR {@code TxOut} {@code {0: address, 1: value}}, so the UTxO loaded from a snapshot can
 * be served over N2C {@code GetUTxOByAddress}/{@code GetUTxOByTxIn} to a {@code cardano-cli} that
 * expects the era's on-the-wire TxOut. The MemPack constructor tag (the first byte) selects the
 * layout (verified against a real Preview snapshot — see {@code MithrilSnapshotLoadTest}):
 *
 * <ul>
 *   <li>0,1,4,5 — a {@code CompactAddr} (VarLen-prefixed raw CIP-19 bytes) then a {@code
 *       CompactValue}; tag 1 also carries a datum hash, 4 an inline datum, 5 a datum + reference
 *       script.
 *   <li>2,3 — the compact ada-only base-address form: a staking {@code Credential} (1-byte tag +
 *       28-byte hash), an {@code Addr28Extra} (the packed payment hash) and a {@code CompactForm
 *       Coin}; tag 3 also a datum hash, packed as {@code DataHash32} (four host-endian words).
 *   <li>6 — the branch extension for bootstrap (Byron) addresses (see {@link
 *       MemPackTxOutPacker}): VarLen-prefixed full Byron address envelope, then the {@code
 *       CompactValue}. No datum or script follows.
 *   <li>7 — bootstrap address with datum and/or reference script: the envelope, the {@code
 *       CompactValue}, the datum sum, a script-presence byte, then the script.
 * </ul>
 *
 * <p>The address and value are reproduced exactly. The datum option (Conway TxOut key 2) is
 * preserved for every form — a datum hash (tags 1/3) and an inline datum (tags 4/5) — as is the
 * tag-5 <b>reference script</b> (key 3): Plutus (V1/V2/V3) and native (timelock) alike. The {@code
 * networkId} argument is retained for API compatibility only: the reconstructed base-address
 * header of tags 2/3 takes its network from the Addr28Extra itself (ZD140), as upstream does.
 */
public final class MemPackTxOut {

  private MemPackTxOut() {}

  /**
   * Decode a MemPack {@code TxOut} (a snapshot {@code tables} value) to a fully-resolved {@link
   * UtxoEntry} — coin, payment/stake credential, multi-asset value, datum option <b>and the
   * reference script</b> (tag-5 {@code script_ref}). The single canonical snapshot-TxOut decode:
   * re-encode to Conway CBOR via {@link #toConwayTxOut} then decode through {@link
   * ConwayTx#decodeTxOutEntry}, the same path the live block sink uses — so a snapshot-loaded
   * output carries the same reference script / inline datum a block-loaded one does (TX-10: a
   * pre-snapshot reference script is resolvable for phase-2, no longer silently null). Composing
   * the two production-proven decoders adds no new MemPack byte-offset parsing.
   */
  public static UtxoEntry toUtxoEntry(MemorySegment v, int networkId) {
    return toUtxoEntry(v, networkId, PlutusLanguageTag.SnapshotEra.DIJKSTRA);
  }

  /**
   * As {@link #toUtxoEntry(MemorySegment, int)}, for a snapshot written in {@code era}. The
   * two-argument form names no era and accepts the widest Language range (Dijkstra's); a caller
   * that knows its snapshot is Conway passes {@link PlutusLanguageTag.SnapshotEra#CONWAY}.
   */
  public static UtxoEntry toUtxoEntry(
      MemorySegment v, int networkId, PlutusLanguageTag.SnapshotEra era) {
    return toUtxoEntry(v, networkId, era, false);
  }

  /**
   * As {@link #toUtxoEntry(MemorySegment, int, PlutusLanguageTag.SnapshotEra)}, selecting the
   * {@code CompactValue} rep layout by snapshot encoding version ({@code compactValueV3} for
   * encoding v3 / cardano-node 12.0.0; see {@link MaryCompactValue}).
   */
  public static UtxoEntry toUtxoEntry(
      MemorySegment v, int networkId, PlutusLanguageTag.SnapshotEra era, boolean compactValueV3) {
    return ConwayTx.decodeTxOutEntry(toConwayTxOut(v, networkId, era, compactValueV3));
  }

  private static final int BASE_ADDRESS_LEN = 57; // header + 28-byte payment + 28-byte stake

  /**
   * MemPack {@code Word64} order for {@code DataHash32}. The writer is cardano-node, which is
   * little-endian. On a little-endian JVM this is the same order {@code nativeOrder()} returns.
   */
  private static final ValueLayout.OfLong LONG_NATIVE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  /** Conway canonical map-key order: shorter byte strings first, then unsigned-lexicographic. */
  private static final Comparator<byte[]> CANONICAL =
      Comparator.<byte[]>comparingInt(b -> b.length).thenComparing(Arrays::compareUnsigned);

  /**
   * The full CIP-19 address of a MemPack TxOut — for filtering {@code GetUTxOByAddress} without
   * re-encoding the whole output.
   */
  public static byte[] addressOf(MemorySegment v, int networkId) {
    long[] pos = {0};
    int tag = u8(v, pos);
    return switch (tag) {
      case 0, 1, 4, 5, 6, 7 -> {
        int addrLen = MemPackVarLen.length(v, pos, "CompactAddr");
        yield slice(v, pos[0], addrLen);
      }
      case 2, 3 -> reconstructBaseAddress(v, pos, networkId);
      default -> throw new IllegalStateException("unknown MemPack TxOut tag " + tag);
    };
  }

  /**
   * Re-encode a MemPack TxOut as a Conway CBOR {@code {0: address, 1: value, ? 2: datum_option}}.
   */
  public static byte[] toConwayTxOut(MemorySegment v, int networkId) {
    return toConwayTxOut(v, networkId, PlutusLanguageTag.SnapshotEra.DIJKSTRA);
  }

  /**
   * As {@link #toConwayTxOut(MemorySegment, int)}, for a snapshot written in {@code era}: the era
   * bounds the Plutus Language tag of a reference script ({@link PlutusLanguageTag}).
   */
  public static byte[] toConwayTxOut(
      MemorySegment v, int networkId, PlutusLanguageTag.SnapshotEra era) {
    return toConwayTxOut(v, networkId, era, false);
  }

  /**
   * As {@link #toConwayTxOut(MemorySegment, int, PlutusLanguageTag.SnapshotEra)}, selecting the
   * {@code CompactValue} rep layout by snapshot encoding version ({@code compactValueV3} for
   * encoding v3 / cardano-node 12.0.0; see {@link MaryCompactValue}). Every other TxOut field —
   * tags 0–5 constructors, datum/script appendix, Addr28Extra, DataHash32 — is byte-identical
   * between the encodings (upstream {@code BabbageTxOut} MemPack is unchanged; only the Mary
   * compaction changed), so only the value decode differs.
   */
  public static byte[] toConwayTxOut(
      MemorySegment v, int networkId, PlutusLanguageTag.SnapshotEra era, boolean compactValueV3) {
    long[] pos = {0};
    int tag = u8(v, pos);
    byte[] address;
    Transaction.Value value;
    byte[] datumOption = null;
    byte[] scriptRef = null;
    switch (tag) {
      case 0, 1, 4, 5 -> {
        int addrLen = MemPackVarLen.length(v, pos, "CompactAddr");
        address = slice(v, pos[0], addrLen);
        pos[0] += addrLen;
        // decodeValue advances pos to the datum/script appendix
        value = MaryCompactValue.decodeValue(v, pos, compactValueV3);
      }
      case 2, 3 -> {
        address =
            reconstructBaseAddress(v, pos, networkId); // advances pos past stake + Addr28Extra
        int coinTag = u8(v, pos); // CompactForm Coin carries tag 0 (Coin.hs unknownTagM otherwise)
        if (coinTag != 0) {
          throw new IllegalStateException("unknown CompactForm Coin tag " + coinTag);
        }
        value = Transaction.Value.ada(MemPackVarLen.word63(v, pos, "CompactForm Coin"));
      }
      case 6 -> {
        // Branch Byron extension: the VarLen-framed full Byron address envelope, then the
        // CompactValue. No datum or script follows.
        int addrLen = MemPackVarLen.length(v, pos, "ByronAddr");
        address = slice(v, pos[0], addrLen);
        pos[0] += addrLen;
        value = MaryCompactValue.decodeValue(v, pos, compactValueV3);
      }
      case 7 -> {
        // Branch Byron extension with datum and/or reference script: the envelope, the
        // CompactValue, the datum sum, a script-presence byte, then the script.
        int addrLen = MemPackVarLen.length(v, pos, "ByronAddr");
        address = slice(v, pos[0], addrLen);
        pos[0] += addrLen;
        value = MaryCompactValue.decodeValue(v, pos, compactValueV3);
        datumOption = readDatum(v, pos);
        int hasScript = u8(v, pos);
        if (hasScript == 1) {
          scriptRef = readReferenceScript(v, pos, era);
        } else if (hasScript != 0) {
          throw new IllegalStateException("unknown Byron script-presence byte " + hasScript);
        }
      }
      default -> throw new IllegalStateException("unknown MemPack TxOut tag " + tag);
    }
    // The datum option (key 2) and reference script (key 3) follow the value in the MemPack
    // appendix. Layouts reverse-engineered against a live cardano-node (the soak cross-check):
    //   tag 1 — a raw DataHash (SafeHash, same packing as a TxId) → key 2 = [0, $hash];
    //   tag 3 — a DataHash32 (four host-endian Word64)            → key 2 = [0, $hash];
    //   tag 4 — a bare inline BinaryData                          → key 2 = [1,
    // #6.24(plutus_data)];
    //   tag 5 — a full Datum sum then a Script                    → key 2 (per the Datum tag) + key
    // 3
    // (script_ref).
    // Tag 4's field is a bare BinaryData (no sum tag, the constructor already says "inline"); tag
    // 5's is the Datum sum NoDatum(0)/DatumHash(1)/Datum-inline(2). Tag 5's DatumHash is a raw
    // DataHash, not a DataHash32. The tag-5 Script is an AlonzoScript (see readReferenceScript).
    // Tags 6/7 already read their own appendix in the first switch (tag 6 has none; tag 7 the
    // datum sum, presence byte and script): nothing left to consume here.
    switch (tag) {
      case 1 -> datumOption = datumHashOption(slice(v, pos[0], 32));
      case 3 -> datumOption = datumHashOption(decodeDataHash32(v, pos[0]));
      case 4 -> datumOption = inlineDatumOption(readBinaryData(v, pos));
      case 5 -> {
        datumOption = readDatum(v, pos);
        scriptRef = readReferenceScript(v, pos, era);
      }
      case 6, 7 -> {}
      default -> {
        datumOption = null;
        scriptRef = null;
      }
    }
    int mapSize = 2 + (datumOption != null ? 1 : 0) + (scriptRef != null ? 1 : 0);
    CborWriter w = new CborWriter();
    w.writeMapHeader(mapSize);
    w.writeUInt(0).writeBytes(address);
    w.writeUInt(1);
    writeValue(w, value);
    if (datumOption != null) {
      w.writeUInt(2).writeEncoded(datumOption);
    }
    if (scriptRef != null) {
      w.writeUInt(3).writeEncoded(scriptRef);
    }
    return w.toByteArray();
  }

  /**
   * A MemPack {@code Datum} sum — the tag-5 datum field (unlike tag 4, whose field is a bare {@code
   * BinaryData}). {@code 0 = NoDatum} (no key 2), {@code 1 = DatumHash} (a 32-byte hash → {@code
   * [0, $hash]}), {@code 2 = Datum} (an inline {@code BinaryData} → {@code [1,
   * #6.24(plutus_data)]}).
   */
  private static byte[] readDatum(MemorySegment v, long[] pos) {
    int datumTag = u8(v, pos);
    return switch (datumTag) {
      case 0 -> null;
      case 1 -> {
        byte[] hash = slice(v, pos[0], 32);
        pos[0] += 32;
        yield datumHashOption(hash);
      }
      case 2 -> inlineDatumOption(readBinaryData(v, pos));
      default -> throw new IllegalStateException("unknown MemPack Datum tag " + datumTag);
    };
  }

  /**
   * Re-encode a tag-5 {@code AlonzoScript} reference script as a Conway {@code script_ref =
   * #6.24(bstr .cbor script)} where {@code script = [0, native_script] / [1, plutus_v1] / [2,
   * plutus_v2] / [3, plutus_v3]}. MemPack layout (verified against the live cardano-node
   * cross-check), constructor tag first:
   *
   * <ul>
   *   <li>{@code 0 = TimelockScript} (native) — then a VarLen-prefixed blob that is the timelock's
   *       <b>CBOR</b> ({@code native_script}) verbatim. The CDDL has {@code native_script = [...]}
   *       (an array), so it goes into {@code script} as element 1 <b>directly</b> ({@code
   *       writeEncoded}), not wrapped in a byte string.
   *   <li>{@code 1 = PlutusScript} — then a {@code Language} byte ({@code 0/1/2 = V1/V2/V3}) and a
   *       VarLen-prefixed {@code BinaryPlutus} body. The CDDL has {@code plutus_vN = bytes}, so the
   *       body is wrapped in a CBOR byte string ({@code writeBytes}); the {@code script} type is
   *       {@code language + 1} (1/2/3).
   * </ul>
   */
  private static byte[] readReferenceScript(
      MemorySegment v, long[] pos, PlutusLanguageTag.SnapshotEra era) {
    int scriptTag = u8(v, pos);
    return switch (scriptTag) {
      case 0 -> {
        // native_script is already CBOR (an array) — emit it as script element 1 verbatim.
        byte[] nativeScript = readBinaryData(v, pos);
        byte[] script =
            new CborWriter()
                .writeArrayHeader(2)
                .writeUInt(0)
                .writeEncoded(nativeScript)
                .toByteArray();
        yield new CborWriter().writeTag(24).writeBytes(script).toByteArray();
      }
      case 1 -> {
        // 0 = PlutusV1, 1 = PlutusV2, 2 = PlutusV3, 3 = PlutusV4 (Dijkstra only). Language derives
        // Enum/Bounded (cardano-ledger 9df9f98c, Cardano/Ledger/Plutus/Language.hs:270-277) and the
        // reference unpacker is per era (ZD127, PlutusLanguageTag): any other byte fails the load.
        int language = PlutusLanguageTag.require(era, u8(v, pos));
        byte[] body = readBinaryData(v, pos); // plutus_vN bytes (verbatim into a byte string)
        byte[] script =
            new CborWriter()
                .writeArrayHeader(2)
                .writeUInt(language + 1L)
                .writeBytes(body)
                .toByteArray();
        yield new CborWriter().writeTag(24).writeBytes(script).toByteArray();
      }
      default -> throw new IllegalStateException("unknown MemPack AlonzoScript tag " + scriptTag);
    };
  }

  /**
   * A MemPack {@code BinaryData}: a VarLen length then that many raw bytes (the plutus_data CBOR).
   */
  private static byte[] readBinaryData(MemorySegment v, long[] pos) {
    int len = MemPackVarLen.length(v, pos, "BinaryData");
    byte[] data = slice(v, pos[0], len);
    pos[0] += len;
    return data;
  }

  /**
   * Tag-3 {@code DataHash32}: four host-endian {@code Word64}s. Each word is the big-endian value
   * of eight hash bytes ({@code hashToPackedBytes} / {@code writeWord64BE}), then MemPack stores
   * the word in host order. cardano-ledger {@code a8202cd7f3}, {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs:112-125} and {@code encodeDataHash32}.
   * Copying the 32 bytes raw reverses each group and invents a hash the witness set does not have.
   */
  private static byte[] decodeDataHash32(MemorySegment v, long offset) {
    byte[] hash = new byte[32];
    for (int word = 0; word < 4; word++) {
      long packed = v.get(LONG_NATIVE, offset + 8L * word);
      for (int b = 0; b < 8; b++) {
        hash[word * 8 + b] = (byte) (packed >>> (56 - 8 * b));
      }
    }
    return hash;
  }

  /** {@code datum_option = [0, $hash32]} — a datum hash. */
  private static byte[] datumHashOption(byte[] hash32) {
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(hash32).toByteArray();
  }

  /** {@code datum_option = [1, #6.24(bstr .cbor plutus_data)]} — an inline datum. */
  private static byte[] inlineDatumOption(byte[] plutusDataCbor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeTag(24)
        .writeBytes(plutusDataCbor)
        .toByteArray();
  }

  /**
   * Reconstruct the 57-byte CIP-19 base address from a tag-2/3 compact form, advancing {@code pos}
   * past the staking credential (tag + 28-byte hash) and the 32-byte {@code Addr28Extra}. The
   * payment credential (hash + key/script bit) comes from the Addr28Extra; the staking credential's
   * key/script bit from its leading tag; the network id is the one packed in the Addr28Extra
   * (ZD140).
   *
   * <p>A staking credential tag other than 0 or 1 throws {@link IllegalStateException}, as the
   * reference unpacker fails it: cardano-ledger {@code a8202cd7f3}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:113-117}.
   */
  private static byte[] reconstructBaseAddress(MemorySegment v, long[] pos, int networkId) {
    // MemPack Credential tag = the constructor index of `data Credential = ScriptHashObj |
    // KeyHashObj` (cardano-ledger Credential.hs): 0 = ScriptHashObj (script), 1 = KeyHashObj (key)
    // —
    // NOT 0=key. Getting this backwards set the address's stake-script header bit (0x20) on
    // key-stake
    // outputs, so query utxo returned a wrong address (type 2 vs the node's type 0). Caught by the
    // live cardano-node soak cross-check (the offline test missed it — loadUtxo skips the stake
    // cred).
    int stakeTag = u8(v, pos);
    // Only 0 and 1 name a constructor. The reference unpacker fails every other tag (Credential.hs
    // unpackM, unknownTagM), so it is refused here and never read as a key hash.
    if (stakeTag != 0 && stakeTag != 1) {
      throw new IllegalStateException("unknown staking Credential tag " + stakeTag);
    }
    boolean stakeIsScript = stakeTag == 0;
    byte[] stakeHash = slice(v, pos[0], 28);
    pos[0] += 28;
    Credential payment = Addresses.fromAddr28Extra(v, pos[0]);
    // ZD140: the network is carried by the Addr28Extra itself (bit 1 of its last word); the
    // caller's networkId is no longer stamped over it, as the reference unpacker never reads one.
    int network = Addresses.networkIdOfAddr28Extra(v, pos[0]);
    pos[0] += 32;
    int header = (stakeIsScript ? 0x20 : 0) | (payment.isScript() ? 0x10 : 0) | network;
    byte[] addr = new byte[BASE_ADDRESS_LEN];
    addr[0] = (byte) header;
    System.arraycopy(payment.hash(), 0, addr, 1, 28);
    System.arraycopy(stakeHash, 0, addr, 29, 28);
    return addr;
  }

  /**
   * Package-private test seam: the Conway CBOR encoding of an output value ({@code coin} or {@code
   * [coin, multiasset]}), exercising {@link #writeMultiAsset} without a full MemPack fixture.
   */
  static byte[] valueCbor(Transaction.Value value) {
    CborWriter w = new CborWriter();
    writeValue(w, value);
    return w.toByteArray();
  }

  /** Conway output value: a bare coin, or {@code [coin, {policy => {name => amount}}]}. */
  private static void writeValue(CborWriter w, Transaction.Value value) {
    if (value.multiAsset().isEmpty()) {
      w.writeUInt(value.coin());
      return;
    }
    w.writeArrayHeader(2);
    w.writeUInt(value.coin());
    writeMultiAsset(w, value.multiAsset());
  }

  /**
   * Group {@code {AssetId => amount}} into {@code {policy => {name => amount}}} in canonical order.
   */
  private static void writeMultiAsset(CborWriter w, MultiAsset multiAsset) {
    var byPolicy = multiAsset.groupedReadOnly(CANONICAL);
    w.writeMapHeader(byPolicy.size());
    byPolicy.forEach(
        (policy, assets) -> {
          w.writeBytes(policy);
          w.writeMapHeader(assets.size());
          assets.forEach(
              (name, amount) -> {
                w.writeBytes(name);
                // Canonical integer encoding (cborg / cardano-binary encodeInteger): a plain uint
                // for the full unsigned-64-bit range [0, 2^64-1], a tag-2/3 bignum only beyond it,
                // with minimal big-endian magnitude. The previous hand-rolled branch wrongly
                // emitted
                // a tag-2 bignum for amounts in (2^63-1, 2^64-1] — legal native-asset quantities —
                // diverging byte-for-byte from the node. writeInteger is the reference encoder also
                // used by MaryValueEncoder.
                w.writeInteger(amount);
              });
        });
  }

  private static byte[] slice(MemorySegment seg, long offset, int length) {
    byte[] out = new byte[length];
    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, out, 0, length);
    return out;
  }

  private static int u8(MemorySegment seg, long[] pos) {
    return seg.get(ValueLayout.JAVA_BYTE, pos[0]++) & 0xFF;
  }
}
