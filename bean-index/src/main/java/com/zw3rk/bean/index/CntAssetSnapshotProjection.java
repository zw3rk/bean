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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.cnt.CntAssetRows;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionSink;
import com.zw3rk.bean.index.projection.ProjectionTableSpecs;
import com.zw3rk.bean.index.projection.SnapshotProjection;
import com.zw3rk.bean.index.storage.LsmSortedStore;
import com.zw3rk.bean.index.storage.MergePolicy;
import com.zw3rk.bean.index.storage.SortedRun;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;

/** Snapshot projection for current CNT asset facts in {@code sentry.cnt_asset}. */
public final class CntAssetSnapshotProjection implements SnapshotProjection {

  private final Cip26Registry cip26;

  public CntAssetSnapshotProjection(Cip26Registry cip26) {
    this.cip26 = cip26 == null ? new Cip26Registry() : cip26;
  }

  @Override
  public void emit(ProjectionContext context, ProjectionSink sink) {
    emitFromQueryIndex(context, cip26, sink);
  }

  public static int emitFromQueryIndex(
      ProjectionContext context, Cip26Registry cip26, ProjectionSink sink) {
    Objects.requireNonNull(context, "context");
    Objects.requireNonNull(sink, "sink");
    QueryIndex index =
        context
            .index()
            .orElseThrow(
                () -> new IllegalArgumentException("CNT snapshot projection requires QueryIndex"));
    Cip26Registry registry = cip26 == null ? new Cip26Registry() : cip26;
    return index.read(() -> emitRows(context.network(), index, registry, sink));
  }

  private static int emitRows(
      String network, QueryIndex index, Cip26Registry cip26, ProjectionSink sink) {
    int rows = 0;
    for (AssetId asset : index.mintedAssets()) {
      if (index.assetSupply(asset).compareTo(BigInteger.ZERO) > 0) {
        sink.accept(ProjectionTableSpecs.CNT_ASSET, CntAssetRows.row(network, index, asset, cip26));
        rows++;
      }
    }
    return rows;
  }

  public static int emitFromOffHeap(
      String network, OffHeapIndex index, Cip26Registry cip26, ProjectionSink sink, Path workDir)
      throws IOException {
    Objects.requireNonNull(network, "network");
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(sink, "sink");
    Objects.requireNonNull(workDir, "workDir");
    Cip26Registry registry = cip26 == null ? new Cip26Registry() : cip26;
    Map<AssetId, AssetSeed> assets = positiveAssets(index);
    System.out.println("[cnt-dex-export] cnt positive_assets=" + assets.size());
    Map<AssetId, Integer> holderCounts = holderCounts(index, assets.keySet(), workDir);
    int rows = 0;
    for (Map.Entry<AssetId, AssetSeed> e : assets.entrySet()) {
      AssetSeed seed = e.getValue();
      sink.accept(
          ProjectionTableSpecs.CNT_ASSET,
          CntAssetRows.row(
              network,
              e.getKey(),
              seed.supply(),
              holderCounts.getOrDefault(e.getKey(), 0),
              seed.firstMintSlot(),
              registry));
      rows++;
      if (rows % 100_000 == 0) {
        System.out.println("[cnt-dex-export] cnt rows=" + rows + "/" + assets.size());
      }
    }
    return rows;
  }

  private record AssetSeed(BigInteger supply, OptionalLong firstMintSlot) {}

  private static Map<AssetId, AssetSeed> positiveAssets(OffHeapIndex index) {
    Map<AssetId, AssetSeed> out = new LinkedHashMap<>();
    index.forEachAssetSupply(
        (key, value) -> {
          AssetId asset = IndexCodecs.assetIdFromKey(key);
          BigInteger supply = new BigInteger(value);
          if (supply.signum() > 0) {
            out.put(asset, new AssetSeed(supply, index.assetFirstMintSlot(asset)));
          }
        });
    return out;
  }

  private static Map<AssetId, Integer> holderCounts(
      OffHeapIndex index, Set<AssetId> positiveAssets, Path workDir) throws IOException {
    deleteRecursively(workDir);
    long flushBudget = 128L << 20;
    int bloomBits = 10;
    try (LsmSortedStore holders =
        LsmSortedStore.create(
            workDir, "cntHolders", new MergePolicy.KeepFirst(), flushBudget, bloomBits)) {
      long liveMatches = 0;
      long assetAddressPairs = 0;
      Iterator<SortedRun.Entry> matches = index.matchEntries();
      Iterator<SortedRun.Entry> spent = index.spentEntries();
      SortedRun.Entry spentHead = next(spent);
      while (matches.hasNext()) {
        SortedRun.Entry matchEntry = matches.next();
        byte[] refKey = matchEntry.key();
        while (spentHead != null && Arrays.compareUnsigned(spentHead.key(), refKey) < 0) {
          spentHead = next(spent);
        }
        if (spentHead != null && Arrays.equals(spentHead.key(), refKey)) {
          continue;
        }
        Match match = MatchCodec.decode(matchEntry.value());
        if (!match.assets().quantities().isEmpty()) {
          byte[] address = match.address();
          for (Map.Entry<AssetId, BigInteger> e : match.assets().quantities().entrySet()) {
            if (e.getValue().signum() > 0 && positiveAssets.contains(e.getKey())) {
              holders.put(holderKey(e.getKey(), address), EMPTY);
              assetAddressPairs++;
            }
          }
        }
        liveMatches++;
        if (liveMatches % 1_000_000 == 0) {
          System.out.println(
              "[cnt-dex-export] cnt live_matches="
                  + liveMatches
                  + " asset_address_pairs="
                  + assetAddressPairs);
        }
      }
      System.out.println(
          "[cnt-dex-export] cnt compact holder pairs="
              + assetAddressPairs
              + " work_dir="
              + workDir);
      holders.compact();
      Map<AssetId, Integer> counts = countHolders(holders);
      System.out.println("[cnt-dex-export] cnt holder_count_assets=" + counts.size());
      return counts;
    } finally {
      deleteRecursively(workDir);
    }
  }

  private static SortedRun.Entry next(Iterator<SortedRun.Entry> it) {
    return it.hasNext() ? it.next() : null;
  }

  private static final byte[] EMPTY = new byte[0];

  private static byte[] holderKey(AssetId asset, byte[] address) {
    byte[] assetKey = IndexCodecs.assetKey(asset);
    if (assetKey.length > 255) {
      throw new IllegalArgumentException("asset key too long: " + assetKey.length);
    }
    byte[] key = new byte[1 + assetKey.length + address.length];
    key[0] = (byte) assetKey.length;
    System.arraycopy(assetKey, 0, key, 1, assetKey.length);
    System.arraycopy(address, 0, key, 1 + assetKey.length, address.length);
    return key;
  }

  private static byte[] holderAssetKey(byte[] holderKey) {
    int assetKeyLength = holderKey[0] & 0xff;
    return Arrays.copyOfRange(holderKey, 1, 1 + assetKeyLength);
  }

  private static Map<AssetId, Integer> countHolders(LsmSortedStore holders) {
    Map<AssetId, Integer> counts = new HashMap<>();
    class Counter {
      byte[] key;
      int count;

      void accept(byte[] nextKey) {
        if (key == null) {
          key = nextKey;
          count = 0;
          return;
        }
        if (!Arrays.equals(key, nextKey)) {
          flush();
          key = nextKey;
          count = 0;
        }
      }

      void flush() {
        if (key != null) {
          counts.put(IndexCodecs.assetIdFromKey(key), count);
        }
      }
    }
    Counter counter = new Counter();
    holders.forEach(
        (key, ignored) -> {
          counter.accept(holderAssetKey(key));
          counter.count++;
        });
    counter.flush();
    return counts;
  }

  static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var paths = Files.walk(root)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
