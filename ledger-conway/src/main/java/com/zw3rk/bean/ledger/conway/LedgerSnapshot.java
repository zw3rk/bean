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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.StrictCborReader;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A durable encoding of the ledger state (tip + UTxO) in our own CBOR format, so a node can persist
 * its state and reload it without replaying the chain. The encoding is <b>deterministic</b> —
 * entries and asset bundles are written in a canonical (unsigned-lexicographic) order — so
 * re-encoding a reloaded snapshot yields byte-identical output.
 *
 * <pre>
 *   snapshot = [ version, tipSlot, tipHash, [ entry* ] ]
 *   entry    = [ txId, index, coin, credTag, credHash, [ asset* ] ]
 *              credTag: 0 none, 1 key hash, 2 script hash; credHash empty if none
 *   asset    = [ policyId, assetName, quantity ]
 * </pre>
 *
 * <p>(This is our snapshot format, distinct from the upstream UTxO-HD MemPack tables we bootstrap
 * from; the off-heap streaming variant belongs to storage.)
 *
 * <p>Versions 1 and 2 did not persist bootstrap authorization fields. They remain readable, but a
 * null-credential entry reloads as {@link Addresses.PaymentAddress.Unknown}; ADR-04 enforcement
 * then fails closed. Operators must write a version-3 snapshot before enabling that owner gate.
 */
public final class LedgerSnapshot {

  private LedgerSnapshot() {}

  /** A decoded snapshot: the tip it was taken at and the UTxO. */
  public record Loaded(LedgerPoint tip, Map<Transaction.Input, UtxoEntry> utxo) {}

  /** Encode the ledger state to deterministic CBOR bytes. */
  public static byte[] encode(LedgerPoint tip, Map<Transaction.Input, UtxoEntry> utxo) {
    List<Map.Entry<Transaction.Input, UtxoEntry>> entries = new ArrayList<>(utxo.entrySet());
    entries.sort(LedgerSnapshot::compareInputs);

    CborWriter w = new CborWriter();
    w.writeArrayHeader(4);
    w.writeUInt(4); // v2 reference scripts + v3 discriminated payment address + v4 output datum
    w.writeUInt(tip.slot());
    w.writeBytes(tip.hash());
    w.writeArrayHeader(entries.size());
    for (Map.Entry<Transaction.Input, UtxoEntry> e : entries) {
      Transaction.Input in = e.getKey();
      UtxoEntry entry = e.getValue();
      w.writeArrayHeader(9); // v2 ref-script tuple + v3 payment-address tuple + v4 datum tuple
      w.writeBytes(in.txId());
      w.writeUInt(in.index());
      w.writeUInt(entry.coin());
      Credential cred = entry.paymentCredential();
      if (cred == null) {
        w.writeUInt(0).writeBytes(new byte[0]);
      } else {
        w.writeUInt(cred.isScript() ? 2 : 1).writeBytes(cred.hash());
      }
      List<Map.Entry<AssetId, BigInteger>> assets =
          new ArrayList<>(entry.assets().quantities().entrySet());
      assets.sort(LedgerSnapshot::compareAssets);
      w.writeArrayHeader(assets.size());
      for (Map.Entry<AssetId, BigInteger> a : assets) {
        BigInteger qty = a.getValue();
        if (qty.signum() < 0 || qty.bitLength() > 64) {
          throw new IllegalArgumentException("asset quantity out of uint64 range: " + qty);
        }
        w.writeArrayHeader(3);
        w.writeBytes(a.getKey().policyId());
        w.writeBytes(a.getKey().assetName());
        w.writeUInt(qty.longValue()); // unsigned bits; UTxO asset quantities are uint64
      }
      writeRefScript(w, entry); // v2: the reference script (HE-C1) — so it survives a save/resume
      writePaymentAddress(w, entry.paymentAddress(), entry.stakingCredential());
      writeDatum(w, entry.datum()); // v4: output datum (R50-STO1)
    }
    return w.toByteArray();
  }

  // The v2 per-entry reference-script tuple [tag, scriptCbor, scriptHash, refScriptSize]: tag 0
  // none,
  // 1 PlutusV1, 2 PlutusV2, 3 PlutusV3, 4 native, 5 PlutusV4. New tag-4 entries retain the native
  // body; older v2 snapshots used an empty body and remain readable as hash-only. Carrying the body
  // is what lets
  // a reference script created on the live chain survive bean's own snapshot save → resume
  // (HE-C1); without it a post-resume validator cannot evaluate that reference provider. PlutusV4
  // (the fourth Plutus language, ordinal 3) cannot take ordinal + 1 = 4, the native tag, so it is
  // tag 5: V1 to V3 keep tags 1 to 3.
  private static void writeRefScript(CborWriter w, UtxoEntry entry) {
    WitnessSet.PlutusScript rs = entry.referenceScript();
    WitnessSet.NativeScriptWitness nativeScript = entry.referenceNativeScript();
    byte[] hash = entry.referenceScriptHash();
    w.writeArrayHeader(4);
    if (rs != null) {
      w.writeUInt(refScriptTag(rs.language())); // V1→1, V2→2, V3→3, V4→5
      w.writeBytes(rs.cbor());
      w.writeBytes(hash != null ? hash : rs.scriptHash());
      w.writeUInt(entry.refScriptSize());
    } else if (nativeScript != null) {
      byte[] raw = nativeScript.rawScript();
      w.writeUInt(4)
          .writeBytes(raw == null ? new byte[0] : raw)
          .writeBytes(hash != null ? hash : nativeScript.scriptHash())
          .writeUInt(entry.refScriptSize());
    } else if (hash != null) {
      w.writeUInt(4).writeBytes(new byte[0]).writeBytes(hash).writeUInt(entry.refScriptSize());
    } else {
      w.writeUInt(0).writeBytes(new byte[0]).writeBytes(new byte[0]).writeUInt(0);
    }
  }

  /** Persist the exact discriminated authorization fields needed by ADR-04 after a save/resume. */
  private static void writePaymentAddress(
      CborWriter w, Addresses.PaymentAddress address, Credential stakingCredential) {
    w.writeArrayHeader(5); // [tag, root-or-raw, attributes, addressType, networkId]
    switch (address) {
      case Addresses.PaymentAddress.Unknown ignored ->
          w.writeUInt(0).writeBytes(new byte[0]).writeBytes(new byte[0]).writeUInt(0).writeUInt(0);
      case Addresses.PaymentAddress.Shelley shelley -> {
        byte[] stakeCredBytes = stakingCredential == null ? new byte[0] : stakingCredential.hash();
        int stakeCredTag = stakingCredential == null ? 0 : (stakingCredential.isScript() ? 2 : 1);
        Addresses.StakePointer ptr = shelley.stakePointer();
        byte[] ptrBytes =
            ptr == null
                ? new byte[0]
                : new CborWriter()
                    .writeArrayHeader(3)
                    .writeUInt(ptr.slot())
                    .writeUInt(ptr.txIx())
                    .writeUInt(ptr.certIx())
                    .toByteArray();
        w.writeUInt(1)
            .writeBytes(stakeCredBytes)
            .writeBytes(ptrBytes)
            .writeUInt(stakeCredTag)
            .writeUInt(0);
      }
      case Addresses.PaymentAddress.Bootstrap bootstrap ->
          w.writeUInt(2)
              .writeBytes(bootstrap.root())
              .writeBytes(bootstrap.attributesCbor())
              .writeUInt(bootstrap.addressType())
              .writeUInt(bootstrap.networkId());
      case Addresses.PaymentAddress.Malformed malformed ->
          w.writeUInt(3)
              .writeBytes(malformed.raw())
              .writeBytes(new byte[0])
              .writeUInt(0)
              .writeUInt(0);
    }
  }

  /** Persist the output's optional datum (absent, 32-byte datum hash, or inline Plutus data). */
  private static void writeDatum(CborWriter w, Transaction.Output.OutputDatum datum) {
    w.writeArrayHeader(2); // [tag, bytes]: 0 none, 1 datum hash, 2 inline datum
    if (datum == null) {
      w.writeUInt(0).writeBytes(new byte[0]);
    } else if (datum.hash() != null) {
      w.writeUInt(1).writeBytes(datum.hash());
    } else if (datum.inline() != null) {
      w.writeUInt(2).writeBytes(datum.inline());
    } else {
      w.writeUInt(0).writeBytes(new byte[0]);
    }
  }

  /** Decode a snapshot produced by {@link #encode}. */
  public static Loaded decode(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    r.readArrayHeader(); // [version, slot, hash, entries]
    long version = r.readUInt();
    if (version < 1 || version > 4) {
      throw new IllegalStateException("unknown ledger-snapshot version " + version);
    }
    LedgerPoint tip = new LedgerPoint(r.readUInt(), CborSegments.bytes(r.readByteString()));
    long count = r.readArrayHeader();
    if (count < 0) {
      throw new IllegalStateException("snapshot UTxO entries must be definite-length");
    }
    // An unvalidated wire count must fail at EOF, not preallocate gigabytes: clamp the hint and
    // let the entries loop run out of bytes (S5-R5-C1 idiom).
    Map<Transaction.Input, UtxoEntry> utxo =
        new HashMap<>((int) Math.min(Math.max(16L, count * 2L), 65_536L));
    for (long i = 0; i < count; i++) {
      r.readArrayHeader(); // [txId, index, coin, credTag, credHash, assets]
      byte[] txId = CborSegments.bytes(r.readByteString());
      long index = r.readUInt();
      long coin = r.readUInt();
      // D-REFTYPE: every tag and length of this format is checked before narrowing, bounded by
      // what encode() writes, so a corrupt snapshot fails the load instead of aliasing.
      int credTag = new StrictCborReader(r).readSmallTag(2);
      byte[] credHash = CborSegments.bytes(r.readByteString());
      Credential cred =
          switch (credTag) {
            case 0 -> null;
            case 1 -> Credential.keyHash(credHash);
            case 2 -> Credential.scriptHash(credHash);
            default -> throw new IllegalStateException("unknown credential tag " + credTag);
          };
      long assetCount = r.readArrayHeader();
      if (assetCount < 0) {
        throw new IllegalStateException("snapshot UTxO assets must be definite-length");
      }
      Map<AssetId, BigInteger> assets = new HashMap<>();
      for (long j = 0; j < assetCount; j++) {
        r.readArrayHeader(); // [policy, name, quantity]
        AssetId asset =
            new AssetId(
                CborSegments.bytes(r.readByteString()), CborSegments.bytes(r.readByteString()));
        // unsigned: snapshot quantities span the uint64 range
        BigInteger qty = r.readBigInteger();
        if (qty.signum() < 0 || qty.bitLength() > 64) { // AD84: mirrors the encode guard
          throw new IllegalStateException("asset quantity out of uint64 range: " + qty);
        }
        if (assets.put(asset, qty) != null) {
          throw new IllegalStateException("duplicate asset id in a snapshot UTxO entry");
        }
      }
      MultiAsset ma = assets.isEmpty() ? MultiAsset.EMPTY : new MultiAsset(assets);
      UtxoEntry entry =
          version >= 2 ? readEntryV2(r, coin, cred, ma) : new UtxoEntry(coin, cred, ma);
      if (version >= 3) {
        entry = withPaymentAddress(entry, readPaymentAddress(r, cred));
      }
      if (version >= 4) {
        entry = withDatum(entry, readDatum(r));
      }
      // encode() writes each outpoint once, so a repeat is corruption: failing the load beats
      // resuming into a UTxO in which the later entry silently replaced the earlier one.
      if (utxo.putIfAbsent(new Transaction.Input(txId, index), entry) != null) {
        throw new IllegalStateException("duplicate outpoint in the ledger snapshot");
      }
    }
    if (r.remaining() != 0) {
      throw new IllegalStateException("trailing bytes in LedgerSnapshot: " + r.remaining());
    }
    return new Loaded(tip, utxo);
  }

  // Read the v2 reference-script tuple [tag, scriptCbor, scriptHash, refScriptSize] and rebuild the
  // entry with its reference script (HE-C1). Mirrors {@link #writeRefScript}.
  private static UtxoEntry readEntryV2(CborReader r, long coin, Credential cred, MultiAsset ma) {
    r.readArrayHeader(); // [tag, cbor, hash, size]
    int tag = new StrictCborReader(r).readSmallTag(TAG_PLUTUS_V4);
    byte[] scriptCbor = CborSegments.bytes(r.readByteString());
    byte[] scriptHash = CborSegments.bytes(r.readByteString());
    // A LENGTH: every writer emits an int refScriptSize >= 0, so a non-negative int is lossless.
    // The narrowing cast reloaded 0x1_0000_0003 as 3, undercharging the TX-3 surcharge.
    int size = new StrictCborReader(r).readSmallTag(Integer.MAX_VALUE);
    return switch (tag) {
      case 0 -> new UtxoEntry(coin, cred, ma);
      case 1, 2, 3 ->
          new UtxoEntry(
              coin,
              cred,
              null,
              ma,
              new WitnessSet.PlutusScript(
                  WitnessSet.PlutusScript.Language.values()[tag - 1], scriptCbor),
              scriptHash,
              null,
              size);
      case 4 -> {
        WitnessSet.NativeScriptWitness nativeScript =
            scriptCbor.length == 0
                ? null
                : new WitnessSet.NativeScriptWitness(
                    scriptHash, NativeScript.decode(scriptCbor), scriptCbor);
        yield new UtxoEntry(coin, cred, null, ma, null, nativeScript, scriptHash, null, size);
      }
      case TAG_PLUTUS_V4 ->
          new UtxoEntry(
              coin,
              cred,
              null,
              ma,
              new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V4, scriptCbor),
              scriptHash,
              null,
              size);
      default -> throw new IllegalStateException("unknown reference-script tag " + tag);
    };
  }

  /** The v2 reference-script tuple tag of a PlutusV4 script ({@link #writeRefScript}). */
  private static final int TAG_PLUTUS_V4 = 5;

  /** A Plutus reference script's v2 tuple tag: V1 to V3 are 1 to 3, V4 is 5 (4 is native). */
  private static long refScriptTag(WitnessSet.PlutusScript.Language language) {
    return switch (language) {
      case V1, V2, V3 -> language.ordinal() + 1L;
      case V4 -> TAG_PLUTUS_V4;
    };
  }

  private record DecodedAddress(
      Addresses.PaymentAddress paymentAddress, Credential stakingCredential) {}

  private static DecodedAddress readPaymentAddress(CborReader r, Credential credential) {
    if (r.readArrayHeader() != 5) {
      throw new IllegalStateException("invalid payment-address snapshot tuple");
    }
    StrictCborReader sr = new StrictCborReader(r);
    int tag = sr.readSmallTag(3);
    byte[] rootOrRaw = CborSegments.bytes(r.readByteString());
    byte[] attributes = CborSegments.bytes(r.readByteString());
    int addressType = sr.readSmallTag(2); // Byron address type: 0 or 2 (Addresses)
    int networkId = sr.readSmallTag(1); // Shelley network id derived from the attributes
    return switch (tag) {
      case 0 -> new DecodedAddress(Addresses.UNKNOWN_PAYMENT_ADDRESS, null);
      case 1 -> {
        Addresses.StakePointer ptr = null;
        if (attributes.length > 0) {
          CborReader ptrReader = new CborReader(MemorySegment.ofArray(attributes));
          if (ptrReader.readArrayHeader() != 3) {
            throw new IllegalStateException("invalid stake-pointer snapshot tuple");
          }
          StrictCborReader ptrSr = new StrictCborReader(ptrReader);
          ptr =
              new Addresses.StakePointer(
                  ptrReader.readUInt(),
                  ptrSr.readSmallTag(Integer.MAX_VALUE),
                  ptrSr.readSmallTag(Integer.MAX_VALUE));
        }
        Credential stakingCred =
            switch (addressType) {
              case 0 -> null;
              case 1 -> Credential.keyHash(rootOrRaw);
              case 2 -> Credential.scriptHash(rootOrRaw);
              default ->
                  throw new IllegalStateException("unknown staking-credential tag " + addressType);
            };
        Addresses.PaymentAddress addr =
            credential == null
                ? Addresses.UNKNOWN_PAYMENT_ADDRESS
                : new Addresses.PaymentAddress.Shelley(credential, ptr);
        yield new DecodedAddress(addr, stakingCred);
      }
      case 2 ->
          new DecodedAddress(
              new Addresses.PaymentAddress.Bootstrap(rootOrRaw, attributes, addressType, networkId),
              null);
      case 3 ->
          new DecodedAddress(
              new Addresses.PaymentAddress.Malformed(rootOrRaw, "persisted malformed address"),
              null);
      default -> throw new IllegalStateException("unknown payment-address snapshot tag " + tag);
    };
  }

  private static UtxoEntry withPaymentAddress(UtxoEntry entry, DecodedAddress decoded) {
    return new UtxoEntry(
        entry.coin(),
        entry.paymentCredential(),
        decoded.stakingCredential() != null
            ? decoded.stakingCredential()
            : entry.stakingCredential(),
        entry.assets(),
        entry.referenceScript(),
        entry.referenceNativeScript(),
        entry.referenceScriptHash(),
        entry.datum(),
        entry.refScriptSize(),
        decoded.paymentAddress());
  }

  private static Transaction.Output.OutputDatum readDatum(CborReader r) {
    if (r.readArrayHeader() != 2) {
      throw new IllegalStateException("invalid datum snapshot tuple");
    }
    int tag = new StrictCborReader(r).readSmallTag(2);
    byte[] bytes = CborSegments.bytes(r.readByteString());
    return switch (tag) {
      case 0 -> {
        if (bytes.length != 0) {
          throw new IllegalStateException("absent datum must carry empty bytes");
        }
        yield null;
      }
      case 1 -> {
        if (bytes.length != 32) {
          throw new IllegalStateException("datum hash must be 32 bytes, got " + bytes.length);
        }
        yield new Transaction.Output.OutputDatum(bytes, null);
      }
      case 2 -> new Transaction.Output.OutputDatum(null, bytes);
      default -> throw new IllegalStateException("unknown datum snapshot tag " + tag);
    };
  }

  private static UtxoEntry withDatum(UtxoEntry entry, Transaction.Output.OutputDatum datum) {
    if (datum == null && entry.datum() == null) {
      return entry;
    }
    return new UtxoEntry(
        entry.coin(),
        entry.paymentCredential(),
        entry.stakingCredential(),
        entry.assets(),
        entry.referenceScript(),
        entry.referenceNativeScript(),
        entry.referenceScriptHash(),
        datum,
        entry.refScriptSize(),
        entry.paymentAddress());
  }

  private static int compareInputs(
      Map.Entry<Transaction.Input, UtxoEntry> a, Map.Entry<Transaction.Input, UtxoEntry> b) {
    int c = Arrays.compareUnsigned(a.getKey().txId(), b.getKey().txId());
    return c != 0 ? c : Long.compareUnsigned(a.getKey().index(), b.getKey().index());
  }

  private static int compareAssets(
      Map.Entry<AssetId, BigInteger> a, Map.Entry<AssetId, BigInteger> b) {
    int c = Arrays.compareUnsigned(a.getKey().policyId(), b.getKey().policyId());
    return c != 0 ? c : Arrays.compareUnsigned(a.getKey().assetName(), b.getKey().assetName());
  }
}
