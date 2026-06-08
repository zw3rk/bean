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
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A durable encoding of the ledger state (tip + UTxO) in our own CBOR format, so
 * a node can persist its state and reload it without replaying the chain. The
 * encoding is <b>deterministic</b> — entries and asset bundles are written in a
 * canonical (unsigned-lexicographic) order — so re-encoding a reloaded snapshot
 * yields byte-identical output.
 *
 * <pre>
 *   snapshot = [ 1(version), tipSlot, tipHash, [ entry* ] ]
 *   entry    = [ txId, index, coin, credTag, credHash, [ asset* ] ]
 *              credTag: 0 none, 1 key hash, 2 script hash; credHash empty if none
 *   asset    = [ policyId, assetName, quantity ]
 * </pre>
 *
 * <p>(This is our snapshot format, distinct from the upstream UTxO-HD MemPack
 * tables we bootstrap from; the off-heap streaming variant belongs to storage.)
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
    w.writeUInt(1); // version
    w.writeUInt(tip.slot());
    w.writeBytes(tip.hash());
    w.writeArrayHeader(entries.size());
    for (Map.Entry<Transaction.Input, UtxoEntry> e : entries) {
      Transaction.Input in = e.getKey();
      UtxoEntry entry = e.getValue();
      w.writeArrayHeader(6);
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
        w.writeArrayHeader(3);
        w.writeBytes(a.getKey().policyId());
        w.writeBytes(a.getKey().assetName());
        w.writeUInt(a.getValue().longValue()); // unsigned bits; UTxO asset quantities are uint64
      }
    }
    return w.toByteArray();
  }

  /** Decode a snapshot produced by {@link #encode}. */
  public static Loaded decode(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    r.readArrayHeader(); // [version, slot, hash, entries]
    long version = r.readUInt();
    if (version != 1) {
      throw new IllegalStateException("unknown ledger-snapshot version " + version);
    }
    LedgerPoint tip = new LedgerPoint(r.readUInt(), bytes(r.readByteString()));
    long count = r.readArrayHeader();
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>((int) (count / 0.75f) + 1);
    for (long i = 0; i < count; i++) {
      r.readArrayHeader(); // [txId, index, coin, credTag, credHash, assets]
      byte[] txId = bytes(r.readByteString());
      long index = r.readUInt();
      long coin = r.readUInt();
      int credTag = (int) r.readUInt();
      byte[] credHash = bytes(r.readByteString());
      Credential cred =
          switch (credTag) {
            case 0 -> null;
            case 1 -> Credential.keyHash(credHash);
            case 2 -> Credential.scriptHash(credHash);
            default -> throw new IllegalStateException("unknown credential tag " + credTag);
          };
      long assetCount = r.readArrayHeader();
      Map<AssetId, BigInteger> assets = new HashMap<>();
      for (long j = 0; j < assetCount; j++) {
        r.readArrayHeader(); // [policy, name, quantity]
        AssetId asset = new AssetId(bytes(r.readByteString()), bytes(r.readByteString()));
        assets.put(asset, r.readBigInteger()); // unsigned: snapshot quantities span the uint64 range
      }
      MultiAsset ma = assets.isEmpty() ? MultiAsset.EMPTY : new MultiAsset(assets);
      utxo.put(new Transaction.Input(txId, index), new UtxoEntry(coin, cred, ma));
    }
    return new Loaded(tip, utxo);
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

  private static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }
}
