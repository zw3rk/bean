package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Transaction.Output.OutputDatum;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.CRC32;

/**
 * Packs a typed {@link UtxoEntry} into the exact MemPack {@code BabbageTxOut} bytes the stock node
 * holds in its UTxO map (cardano-ledger {@code a8202cd7f3} {@code Babbage/TxOut.hs:168-211}).
 *
 * <p>This is the byte mirror of {@link MemPackTxOut}: every layout below inverts a documented
 * decoder step there (tags 0–6, {@code CompactAddr}, {@code CompactValue} regions A–E, {@code
 * Addr28Extra}, {@code DataHash32}, the datum sum and the reference script). The tag choice
 * mirrors {@code mkTxOut} ({@code Babbage/TxOut.hs:411-455}, extending the Alonzo pattern at
 * {@code Alonzo/TxOut.hs:307-331}): a base address with ada-only value and no datum/script
 * compacts to tags 2/3, everything else rides the {@code CompactAddr} form (tags 0/1/4/5).
 * Tags 6/7 are the branch extension for bootstrap (Byron) addresses, which upstream {@code
 * mkTxOut} cannot represent: the full Byron address envelope (root, verbatim attributes, type,
 * CRC) VarLen-framed exactly as the CompactAddr address field is, then the value. Tag 6
 * carries the value only; tag 7 additionally carries the datum sum, a script-presence byte,
 * and the script (for the rare Byron-address output with a datum or reference script).
 *
 * <p>Fail-closed: malformed/unknown addresses, negative or oversized quantities, out-of-range
 * indices, and a native reference script without retained raw bytes all throw {@link
 * UnsupportedOperationException} instead of emitting approximated bytes. Serving a tag-8 reply
 * requires every live entry to pack; a single refusal fails the serve, it never substitutes.
 */
public final class MemPackTxOutPacker {

  private MemPackTxOutPacker() {}

  /**
   * Packs one entry. {@code networkId} is the node's network (0 testnet, 1 mainnet): entries do
   * not retain it (only the address bytes did), so the dispatcher supplies it.
   */
  public static byte[] pack(UtxoEntry entry, int networkId) {
    if ((networkId & ~0x0F) != 0) {
      throw new IllegalArgumentException("network id must fit a nibble: " + networkId);
    }
    if (entry.paymentAddress() instanceof Addresses.PaymentAddress.Bootstrap bootstrap) {
      boolean byronAdaOnly = entry.assets() == null || entry.assets().quantities().isEmpty();
      boolean byronNoDatum =
          entry.datum() == null
              || (entry.datum().hash() == null && entry.datum().inline() == null);
      boolean byronNoScript =
          entry.referenceScript() == null && entry.referenceNativeScript() == null;
      if (byronNoDatum && byronNoScript) {
        return packByron(entry, bootstrap, byronAdaOnly);
      }
      return packByronDatumScript(entry, bootstrap, byronAdaOnly);
    }
    boolean adaOnly = entry.assets() == null || entry.assets().quantities().isEmpty();
    boolean noDatum =
        entry.datum() == null || (entry.datum().hash() == null && entry.datum().inline() == null);
    boolean noScript =
        entry.referenceScript() == null && entry.referenceNativeScript() == null;
    Addresses.StakePointer pointer = stakePointerOf(entry);
    boolean base = entry.stakingCredential() != null && pointer == null;
    if (base && adaOnly && noDatum && noScript) {
      return packAddr28(entry, networkId, entry.datum() != null && entry.datum().hash() != null);
    }
    return packCompactAddr(entry, networkId, adaOnly);
  }

  // ---- tags 6/7: bootstrap (Byron) addresses --------------------------------------------------
  //
  // Upstream mkTxOut cannot represent Byron addresses, so the branch extends the tag space.
  // Tag 6 carries the value only (any CompactValue); tag 7 additionally carries the datum sum,
  // a script-presence byte, and the script.
  // Layout mirrors the CompactAddr framing (tag, VarLen address length, address bytes, then the
  // value): the address is the full Byron envelope — a definite 2-array of tag-24
  // CBOR-in-CBOR payload plus CRC32 — whose payload is the definite 3-array [28-byte root,
  // verbatim attribute map, canonical type]. Every byte rule inverts the strict
  // decodeBootstrapAddress checks (definite lengths, shortest-form type, verbatim attributes),
  // so the packed bytes re-parse to the same root/attributes/type; the CRC is recomputed over
  // the rebuilt payload, matching the ledger's own envelope exactly when the ledger's encoding
  // was canonical (and parsing identically either way).

  /**
   * Tag 6: bootstrap address, any value, no datum or script. Byron outputs are overwhelmingly
   * plain ada-only entries; multi-asset-carrying ones ride the same form with a tag-1 {@code
   * CompactValue}.
   */
  private static byte[] packByron(
      UtxoEntry entry, Addresses.PaymentAddress.Bootstrap bootstrap, boolean adaOnly) {
    byte[] address = byronAddressBytes(bootstrap);
    Buf out = new Buf();
    out.u8(6);
    writeVarLen(out, address.length);
    out.raw(address);
    packValue(out, entry, adaOnly);
    return out.bytes();
  }

  /**
   * Tag 7: bootstrap address carrying a datum and/or a reference script (possible in a Conway
   * {@code TxOut} to a Byron address even though Byron-era outputs never had them). Layout
   * mirrors tag 5's appendix — the datum sum, a script-presence byte, then the script — so the
   * decoder reads the same two steps.
   */
  private static byte[] packByronDatumScript(
      UtxoEntry entry, Addresses.PaymentAddress.Bootstrap bootstrap, boolean adaOnly) {
    byte[] address = byronAddressBytes(bootstrap);
    Buf out = new Buf();
    out.u8(7);
    writeVarLen(out, address.length);
    out.raw(address);
    packValue(out, entry, adaOnly);
    packDatumSum(out, entry.datum());
    boolean hasScript =
        entry.referenceScript() != null || entry.referenceNativeScript() != null;
    out.u8(hasScript ? 1 : 0);
    if (hasScript) {
      packScript(out, entry);
    }
    return out.bytes();
  }

  /**
   * Rebuild the full Byron address envelope from the decoded parts: the definite payload
   * 3-array, wrapped tag-24 CBOR-in-CBOR in a definite 2-array with the CRC32 of the payload.
   */
  static byte[] byronAddressBytes(Addresses.PaymentAddress.Bootstrap bootstrap) {
    if (bootstrap.root().length != 28) {
      throw new IllegalArgumentException("bootstrap root must be 28 bytes");
    }
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(bootstrap.root())
            .writeEncoded(bootstrap.attributesCbor())
            .writeUInt(bootstrap.addressType())
            .toByteArray();
    CRC32 crc = new CRC32();
    crc.update(payload);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeCborInCbor(payload)
        .writeUInt(crc.getValue())
        .toByteArray();
  }

  // ---- tags 2/3: base address, ada-only -------------------------------------------------------

  private static byte[] packAddr28(UtxoEntry entry, int networkId, boolean withDataHash) {
    Buf out = new Buf();
    out.u8(withDataHash ? 3 : 2);
    Credential stake = entry.stakingCredential();
    out.u8(stake.isScript() ? 0 : 1); // 0 = script, 1 = key (decoder: bit 0 => key hash)
    out.raw(stake.hash());
    out.raw(addr28Extra(entry.paymentCredential().hash(), networkId, entry.paymentCredential()));
    out.u8(0); // coin tag (CompactForm Coin)
    writeVarLen(out, coinOf(entry));
    if (withDataHash) {
      out.raw(dataHash32(entry.datum().hash()));
    }
    return out.bytes();
  }

  /**
   * {@code Addr28Extra}: four little-endian words; the hash renders big-endian from w0/w1/w2 and
   * the high 32 bits of w3, bit 0 selects key (set) vs script (clear), bit 1 the network. Inverts
   * {@link Addresses#fromAddr28Extra} / {@code networkIdOfAddr28Extra} (which pin {@code
   * Alonzo/TxOut.hs:221-286} {@code decodeAddress28}/{@code encodeAddress28}).
   */
  static byte[] addr28Extra(byte[] payHash, int networkId, Credential payCred) {
    if (payHash.length != 28) {
      throw new IllegalArgumentException("payment hash must be 28 bytes");
    }
    Buf out = new Buf();
    out.le64(beLong(payHash, 0));
    out.le64(beLong(payHash, 8));
    out.le64(beLong(payHash, 16));
    long w3 = ((long) beInt(payHash, 24) << 32) | ((long) (networkId & 1) << 1);
    w3 |= payCred.isScript() ? 0L : 1L;
    out.le64(w3);
    return out.bytes();
  }

  /**
   * {@code DataHash32}: four host-order words over the hash's big-endian 8-byte groups. Inverts
   * {@link MemPackDataHash32#decodeDataHash32}.
   */
  static byte[] dataHash32(byte[] hash) {
    if (hash.length != 32) {
      throw new IllegalArgumentException("data hash must be 32 bytes");
    }
    Buf out = new Buf();
    for (int k = 0; k < 4; k++) {
      out.le64(beLong(hash, 8 * k));
    }
    return out.bytes();
  }

  // ---- tags 0/1/4/5: CompactAddr form --------------------------------------------------------

  private static byte[] packCompactAddr(UtxoEntry entry, int networkId, boolean adaOnly) {
    byte[] address = packAddress(entry, networkId);
    Buf out = new Buf();
    OutputDatum datum = entry.datum();
    boolean hasDatumHash = datum != null && datum.hash() != null;
    boolean hasInline = datum != null && datum.inline() != null;
    boolean hasScript =
        entry.referenceScript() != null || entry.referenceNativeScript() != null;
    if (hasScript) {
      out.u8(5);
    } else if (hasInline) {
      out.u8(4);
    } else if (hasDatumHash) {
      out.u8(1);
    } else {
      out.u8(0);
    }
    writeVarLen(out, address.length);
    out.raw(address);
    packValue(out, entry, adaOnly);
    if (hasScript) {
      packDatumSum(out, datum);
      packScript(out, entry);
    } else if (hasInline) {
      writeVarLen(out, datum.inline().length);
      out.raw(datum.inline());
    } else if (hasDatumHash) {
      if (datum.hash().length != 32) {
        throw new UnsupportedOperationException("datum hash must be 32 bytes");
      }
      out.raw(datum.hash());
    }
    return out.bytes();
  }

  /** The pointer of a Shelley pointer address, else null. Non-Shelley refuses here. */
  private static Addresses.StakePointer stakePointerOf(UtxoEntry entry) {
    if (entry.paymentAddress() instanceof Addresses.PaymentAddress.Shelley shelley) {
      return shelley.stakePointer();
    }
    return null;
  }

  // ---- CompactValue: tag + coin + count + rep ------------------------------------------------
  //
  // Mirrors the MemPack CompactValue instance and {@code to} (cardano-ledger {@code a8202cd7f3}
  // {@code Mary/Value.hs:440-450, :591-711}): tag 0 + VarLen coin for ada-only; tag 1 + VarLen
  // coin + VarLen triple count + VarLen rep length + the five regions (A: n little-endian Word64
  // quantities, B: n LE Word16 pid offsets, C: n LE Word16 name offsets, D: the 28-byte pids,
  // E: the names descending). Triple rows sort ascending by asset name (the writer's
  // {@code sortOn}); pids ascend, E-block names descend.

  private static void packValue(Buf out, UtxoEntry entry, boolean adaOnly) {
    if (adaOnly) {
      out.u8(0);
      writeVarLen(out, coinOf(entry));
      return;
    }
    List<Triple> rows = triplesOf(entry.assets().quantities());
    if (rows.size() > 0xFFFFFFFFL) {
      throw new UnsupportedOperationException("too many assets to pack");
    }
    int pidCount = pidSetOf(rows).size();
    if (44L * rows.size() + 28L * pidCount > 65535L) {
      // isMultiAssetSmallEnough (Mary/Value.hs:721-725): offsets are Word16.
      throw new UnsupportedOperationException("multi-asset value too large to compact");
    }
    out.u8(1);
    writeVarLen(out, coinOf(entry));
    writeVarLen(out, rows.size());
    byte[] rep = repOf(rows);
    writeVarLen(out, rep.length);
    out.raw(rep);
  }

  /** One (policy, name, quantity) asset triple. */
  private record Triple(byte[] policy, byte[] name, long quantity) {}

  private static List<Triple> triplesOf(Map<AssetId, BigInteger> quantities) {
    List<Triple> rows = new ArrayList<>();
    for (Map.Entry<AssetId, BigInteger> e : quantities.entrySet()) {
      BigInteger qty = e.getValue();
      if (qty.signum() < 0 || qty.bitLength() > 64) {
        throw new UnsupportedOperationException("asset quantity outside Word64: " + qty);
      }
      if (e.getKey().policyId().length != 28) {
        throw new UnsupportedOperationException("policy id must be 28 bytes");
      }
      if (e.getKey().assetName().length > 32) {
        throw new UnsupportedOperationException("asset name over 32 bytes");
      }
      rows.add(new Triple(e.getKey().policyId(), e.getKey().assetName(), qty.longValue()));
    }
    rows.sort(Comparator.comparing(Triple::name, MemPackTxOutPacker::compareUnsigned));
    return rows;
  }

  private static TreeSet<byte[]> pidSetOf(List<Triple> rows) {
    TreeSet<byte[]> pids = new TreeSet<>(MemPackTxOutPacker::compareUnsigned);
    for (Triple t : rows) {
      pids.add(t.policy());
    }
    return pids;
  }

  private static byte[] repOf(List<Triple> rows) {
    int n = rows.size();
    TreeSet<byte[]> pidSet = pidSetOf(rows);
    List<byte[]> pids = new ArrayList<>(pidSet);
    TreeSet<byte[]> nameSet =
        new TreeSet<>((a, b) -> compareUnsigned(b, a)); // descending, writer's toDescList
    for (Triple t : rows) {
      nameSet.add(t.name());
    }
    List<byte[]> names = new ArrayList<>(nameSet);
    Map<Bytes, Integer> pidOff = new TreeMap<>();
    int off = 12 * n;
    for (byte[] pid : pids) {
      pidOff.put(new Bytes(pid), off);
      off += 28;
    }
    Map<Bytes, Integer> nameOff = new TreeMap<>();
    for (byte[] name : names) {
      nameOff.put(new Bytes(name), off);
      off += name.length;
    }
    Buf rep = new Buf();
    for (Triple t : rows) {
      rep.le64(t.quantity());
    }
    for (Triple t : rows) {
      rep.le16(pidOff.get(new Bytes(t.policy())));
    }
    for (Triple t : rows) {
      rep.le16(nameOff.get(new Bytes(t.name())));
    }
    for (byte[] pid : pids) {
      rep.raw(pid);
    }
    for (byte[] name : names) {
      rep.raw(name);
    }
    return rep.bytes();
  }

  // ---- datum sum + reference script (tag 5) ---------------------------------------------------

  private static void packDatumSum(Buf out, OutputDatum datum) {
    if (datum == null || (datum.hash() == null && datum.inline() == null)) {
      out.u8(0); // NoDatum
    } else if (datum.hash() != null && datum.inline() == null) {
      if (datum.hash().length != 32) {
        throw new UnsupportedOperationException("datum hash must be 32 bytes");
      }
      out.u8(1); // DatumHash
      out.raw(datum.hash());
    } else if (datum.hash() == null) {
      out.u8(2); // Datum (inline): BinaryData = VarLen + raw bytes
      writeVarLen(out, datum.inline().length);
      out.raw(datum.inline());
    } else {
      throw new UnsupportedOperationException("entry carries both datum hash and inline datum");
    }
  }

  private static void packScript(Buf out, UtxoEntry entry) {
    if (entry.referenceNativeScript() != null) {
      byte[] raw = entry.referenceNativeScript().rawScript();
      if (raw == null) {
        throw new UnsupportedOperationException(
            "native reference script without retained raw bytes");
      }
      out.u8(0);
      writeVarLen(out, raw.length);
      out.raw(raw);
    } else if (entry.referenceScript() != null) {
      WitnessSet.PlutusScript script = entry.referenceScript();
      out.u8(1);
      out.u8(plutusTag(script.language()));
      writeVarLen(out, script.cbor().length);
      out.raw(script.cbor());
    } else {
      throw new UnsupportedOperationException("tag-5 output without a reference script");
    }
  }

  private static int plutusTag(WitnessSet.PlutusScript.Language language) {
    return switch (language) {
      case V1 -> 0;
      case V2 -> 1;
      case V3 -> 2;
      case V4 -> 3;
    };
  }

  // ---- buffer + primitives ------------------------------------------------------------

  /** Minimal big-endian base-128: the MemPack {@code VarLen} and {@code putVariableLengthWord64}
   * ({@code Address.hs:347-353}) wire form. Zero encodes as one {@code 0x00} byte. */
  static void writeVarLen(Buf out, long value) {
    if (value < 0) {
      throw new IllegalArgumentException("VarLen is unsigned: " + value);
    }
    int groups = 1;
    for (long v = value >>> 7; v != 0; v >>>= 7) {
      groups++;
    }
    for (int g = groups - 1; g >= 0; g--) {
      int septet = (int) ((value >>> (7 * g)) & 0x7F);
      out.u8(g == 0 ? septet : septet | 0x80);
    }
  }

  private static long coinOf(UtxoEntry entry) {
    if (entry.coin() < 0) {
      throw new UnsupportedOperationException("negative coin in entry");
    }
    return entry.coin();
  }

  private static long beLong(byte[] bytes, int off) {
    long v = 0;
    for (int i = 0; i < 8; i++) {
      v = (v << 8) | (bytes[off + i] & 0xFFL);
    }
    return v;
  }

  private static int beInt(byte[] bytes, int off) {
    int v = 0;
    for (int i = 0; i < 4; i++) {
      v = (v << 8) | (bytes[off + i] & 0xFF);
    }
    return v;
  }

  private static int compareUnsigned(byte[] a, byte[] b) {
    return Arrays.compareUnsigned(a, b);
  }

  /** Byte-array map key (byte[] has identity equality), ordered unsigned. */
  private record Bytes(byte[] raw) implements Comparable<Bytes> {
    @Override
    public boolean equals(Object o) {
      return o instanceof Bytes other && Arrays.equals(raw, other.raw);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(raw);
    }

    @Override
    public int compareTo(Bytes other) {
      return compareUnsigned(raw, other.raw);
    }
  }

  /** Growable little-endian-capable byte buffer for packed output. */
  static final class Buf {
    private final ByteArrayOutputStream sink = new ByteArrayOutputStream();

    void u8(int v) {
      sink.write(v & 0xFF);
    }

    void raw(byte[] bytes) {
      sink.write(bytes, 0, bytes.length);
    }

    void le16(int v) {
      sink.write(v & 0xFF);
      sink.write((v >>> 8) & 0xFF);
    }

    void le64(long v) {
      for (int i = 0; i < 8; i++) {
        sink.write((int) (v >>> (8 * i)) & 0xFF);
      }
    }

    byte[] bytes() {
      return sink.toByteArray();
    }
  }

  /**
   * The full CIP-19 address bytes ({@code serialiseAddr}, {@code Address.hs:279-302}): base,
   * pointer (with {@code putVariableLengthWord64} slot/txIx/certIx), enterprise. Byron,
   * malformed and unknown addresses refuse.
   */
  static byte[] packAddress(UtxoEntry entry, int networkId) {
    if (!(entry.paymentAddress() instanceof Addresses.PaymentAddress.Shelley shelley)) {
      throw new UnsupportedOperationException(
          "MemPack of non-Shelley address not supported: " + entry.paymentAddress());
    }
    Credential pay = entry.paymentCredential();
    if (pay == null || !Arrays.equals(pay.hash(), shelley.credential().hash())) {
      throw new UnsupportedOperationException("payment credential mismatch in entry");
    }
    Buf out = new Buf();
    int net = networkId & 0x0F;
    int header = net | (pay.isScript() ? 0x10 : 0);
    Addresses.StakePointer pointer = shelley.stakePointer();
    if (entry.stakingCredential() != null && pointer != null) {
      throw new UnsupportedOperationException("entry carries both stake credential and pointer");
    }
    if (entry.stakingCredential() != null) {
      Credential stake = entry.stakingCredential();
      header |= stake.isScript() ? 0x20 : 0;
      out.u8(header);
      out.raw(pay.hash());
      out.raw(stake.hash());
    } else if (pointer != null) {
      if (pointer.slot() < 0 || pointer.slot() > 0xFFFFFFFFL
          || pointer.txIx() < 0
          || pointer.txIx() > 0xFFFF
          || pointer.certIx() < 0
          || pointer.certIx() > 0xFFFF) {
        throw new UnsupportedOperationException("pointer field outside its width: " + pointer);
      }
      out.u8(header | 0x40);
      out.raw(pay.hash());
      writeVarLen(out, pointer.slot());
      writeVarLen(out, pointer.txIx());
      writeVarLen(out, pointer.certIx());
    } else {
      out.u8(header | 0x60);
      out.raw(pay.hash());
    }
    return out.bytes();
  }
}
