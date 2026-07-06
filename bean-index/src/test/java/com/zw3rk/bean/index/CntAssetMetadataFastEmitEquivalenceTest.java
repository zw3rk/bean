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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.cnt.Cip26Entry;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.cnt.Cip67;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionRow;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The fast off-heap metadata emit ({@link CntAssetMetadataSnapshotProjection#emitFromOffHeap},
 * which gates the CIP-68 reference lookup on the minted reference NFTs and resolves the residual
 * assets in parallel) must produce rows byte-for-byte identical to the ungated, single-threaded
 * reference path ({@link CntAssetMetadataSnapshotProjection#emitFromQueryIndex}). This is the
 * correctness gate for the {@code CntDexExport --token-metadata} speed-up: the gate/parallelism may
 * not change the output.
 *
 * <p>The corpus deliberately covers every source class so the gate can never silently drop one:
 * CIP-25-only, CIP-26-only, a CIP-68 user token whose reference NFT <em>is</em> minted (must
 * resolve from the datum), a CIP-67-labelled orphan whose reference NFT is <em>absent</em> (the
 * gate skips the disk lookup — the result must fall through to CIP-26 exactly as the ungated path
 * does), a reference NFT that self-resolves, and a burned asset (skipped by both).
 */
final class CntAssetMetadataFastEmitEquivalenceTest {

  private static final AssetId ALPHA = Fixtures.asset(0x0A, "ALPHA"); // CIP-25 only
  private static final AssetId DELTA = Fixtures.asset(0x0D, "DELTA"); // CIP-26 only

  private static final byte[] BEAN_POLICY = Fixtures.hash28(0xBB);
  private static final byte[] BEAN_INNER = "Bean".getBytes(StandardCharsets.UTF_8);
  private static final AssetId BEAN_REF =
      new AssetId(BEAN_POLICY, Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, BEAN_INNER));
  private static final AssetId BEAN_USER =
      new AssetId(BEAN_POLICY, Cip67.withLabel(Cip67.LABEL_NFT, BEAN_INNER));

  // A CIP-67-labelled user token whose reference NFT (label 100 "Ghost") is never minted — the gate
  // must skip its off-heap lookup and fall through to CIP-26, identically to the ungated lookup.
  private static final AssetId GHOST_USER =
      new AssetId(
          Fixtures.hash28(0xCC),
          Cip67.withLabel(Cip67.LABEL_NFT, "Ghost".getBytes(StandardCharsets.UTF_8)));

  private static final AssetId GAMMA = Fixtures.asset(0x0E, "GAMMA"); // minted then burned

  @Test
  void fastEmitMatchesSequentialAcrossCip25Cip26AndCip68(@TempDir Path dir) throws Exception {
    Cip26Registry cip26 =
        new Cip26Registry()
            .register(
                new Cip26Entry(
                    Cip26Registry.subjectOf(DELTA),
                    "Registry Delta",
                    "DLT",
                    4,
                    "https://delta.example",
                    "delta description",
                    null))
            .register(
                new Cip26Entry(
                    Cip26Registry.subjectOf(GHOST_USER),
                    "Registry Ghost",
                    "GHT",
                    2,
                    "https://ghost.example",
                    "ghost description",
                    null));

    try (OffHeapIndex index = new OffHeapIndex(dir.resolve("index"), 4096, 10);
        OnDiskCip25Records spill = OnDiskCip25Records.create(dir.resolve("cip25-spill"))) {
      for (IngestBlock block : corpus()) {
        index.apply(block);
        spill.apply(block);
      }
      index.compact();
      spill.seal();

      // Reference: ungated, single-threaded (emitFromQueryIndex → emitRows).
      List<ProjectionRow> reference = new ArrayList<>();
      CntAssetMetadataSnapshotProjection.emitFromQueryIndex(
          ProjectionContext.of("mainnet", index), spill, cip26, reference::add);

      // Fast: gated + parallel (emitFromOffHeap → emitRowsFast) — exercise the sequential-fast
      // branch (threads=1), the parallel branch (threads=4), and the default worker count.
      for (String threads : new String[] {"1", "4", null}) {
        List<ProjectionRow> fast = emitFast(index, spill, cip26, threads);
        assertEquals(lines(reference), lines(fast), "threads=" + threads);
      }

      // The corpus must actually exercise each source class (else the equivalence proves nothing).
      List<String> ref = lines(reference);
      assertTrue(ref.stream().anyMatch(l -> l.contains(nameField("Alpha")) && cip25(l)), ref + "");
      assertTrue(
          ref.stream().anyMatch(l -> policy(l, DELTA) && l.contains("\"source\":\"cip26\"")),
          "" + ref);
      // CIP-68 user token resolved from the present reference NFT's datum.
      assertTrue(
          ref.stream()
              .anyMatch(l -> policy(l, BEAN_USER) && l.contains("\"name_source\":\"cip68\"")),
          "" + ref);
      // Orphan labelled token: reference NFT absent ⇒ gate skips the lookup ⇒ CIP-26 fallback row.
      assertTrue(
          ref.stream().anyMatch(l -> policy(l, GHOST_USER) && l.contains("\"source\":\"cip26\"")),
          "" + ref);
      // Burned asset (supply 0) is skipped by both paths.
      assertFalse(ref.stream().anyMatch(l -> policy(l, GAMMA)), "burned asset skipped: " + ref);
    }
  }

  private static List<ProjectionRow> emitFast(
      OffHeapIndex index, OnDiskCip25Records spill, Cip26Registry cip26, String threads) {
    String key = "bean.index.cnt.metadata.emit.threads";
    String prev = System.getProperty(key);
    if (threads == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, threads);
    }
    try {
      List<ProjectionRow> rows = new ArrayList<>();
      CntAssetMetadataSnapshotProjection.emitFromOffHeap("mainnet", index, spill, cip26, rows::add);
      return rows;
    } finally {
      if (prev == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, prev);
      }
    }
  }

  // ---- corpus ----------------------------------------------------------------------------------

  private static List<IngestBlock> corpus() {
    return List.of(
        cip25MintBlock(100, 0xA1, 1, ALPHA, 7, "Alpha", "AAA", 6),
        plainMintBlock(
            200, 0xA2, 2, DELTA, 9), // CIP-26-only (registry entry, no on-chain metadata)
        cip68ReferenceBlock(300, 0xA3, 3, BEAN_REF, "Reference Bean", "ipfs://QmRef"),
        plainMintBlock(400, 0xA4, 4, BEAN_USER, 1), // CIP-68 user token — reference present
        plainMintBlock(500, 0xA5, 5, GHOST_USER, 1), // labelled orphan — reference absent
        plainMintBlock(600, 0xA6, 6, GAMMA, 5),
        burnBlock(700, 0xA7, 7, GAMMA, -5));
  }

  private static IngestBlock plainMintBlock(
      long slot, int hash, long blockNo, AssetId asset, long quantity) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    hash,
                    List.of(),
                    List.of(
                        Fixtures.assetOut(
                            Fixtures.baseAddress(hash, hash + 1),
                            2_000_000L,
                            Fixtures.oneAsset(asset, quantity))),
                    Fixtures.oneAsset(asset, quantity)),
                Fixtures.emptyWits(),
                null,
                true)));
  }

  private static IngestBlock cip25MintBlock(
      long slot,
      int hash,
      long blockNo,
      AssetId asset,
      long quantity,
      String name,
      String ticker,
      int decimals) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    hash,
                    List.of(),
                    List.of(
                        Fixtures.assetOut(
                            Fixtures.baseAddress(hash, hash + 1),
                            2_000_000L,
                            Fixtures.oneAsset(asset, quantity))),
                    Fixtures.oneAsset(asset, quantity)),
                Fixtures.emptyWits(),
                aux721(asset, name, ticker, decimals),
                true)));
  }

  private static IngestBlock burnBlock(
      long slot, int hash, long blockNo, AssetId asset, long quantity) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(hash, List.of(), List.of(), Fixtures.oneAsset(asset, quantity)))));
  }

  /**
   * A realistic CIP-68 reference NFT: it is <em>minted</em> (so a from-genesis fold records
   * positive supply, as every live on-chain asset has) and simultaneously placed in an output whose
   * inline datum carries the metadata. This mint is what makes the reference NFT visible to the
   * fast path's positive-supply reference gate — exactly as on-chain, where a reference NFT is
   * always minted.
   */
  private static IngestBlock cip68ReferenceBlock(
      long slot, int hash, long blockNo, AssetId refNft, String name, String image) {
    Transaction.Output out =
        new Transaction.Output(
            Fixtures.baseAddress(0x10, 0x11),
            new Transaction.Value(2_000_000L, new MultiAsset(Map.of(refNft, BigInteger.ONE))),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, cip68Datum(name, image)));
    Transaction tx =
        new Transaction(
            Fixtures.txId(0x21),
            List.of(),
            List.of(out),
            0L,
            0L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            Fixtures.oneAsset(refNft, 1));
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(Fixtures.btx(tx, Fixtures.emptyWits(), null, true)));
  }

  private static byte[] aux721(AssetId asset, String name, String ticker, int decimals) {
    return new CborWriter()
        .writeTag(259)
        .writeMapHeader(1)
        .writeUInt(0)
        .writeMapHeader(1)
        .writeUInt(721)
        .writeMapHeader(1)
        .writeBytes(asset.policyId())
        .writeMapHeader(1)
        .writeBytes(asset.assetName())
        .writeMapHeader(3)
        .writeText("name")
        .writeText(name)
        .writeText("ticker")
        .writeText(ticker)
        .writeText("decimals")
        .writeUInt(decimals)
        .toByteArray();
  }

  private static byte[] cip68Datum(String name, String image) {
    return new CborWriter()
        .writeTag(121)
        .writeArrayHeader(3)
        .writeMapHeader(2)
        .writeBytes("name".getBytes(StandardCharsets.UTF_8))
        .writeBytes(name.getBytes(StandardCharsets.UTF_8))
        .writeBytes("image".getBytes(StandardCharsets.UTF_8))
        .writeBytes(image.getBytes(StandardCharsets.UTF_8))
        .writeUInt(1)
        .writeArrayHeader(0)
        .toByteArray();
  }

  // ---- assertions helpers ----------------------------------------------------------------------

  private static List<String> lines(List<ProjectionRow> rows) {
    return rows.stream().map(ProjectionRow::jsonLine).toList();
  }

  private static boolean cip25(String line) {
    return line.contains("\"source\":\"cip25\"");
  }

  private static String nameField(String name) {
    return "\"name\":\"" + name + "\"";
  }

  private static boolean policy(String line, AssetId asset) {
    return line.contains(
            "\"policy_id\":\"" + java.util.HexFormat.of().formatHex(asset.policyId()) + "\"")
        && line.contains(
            "\"asset_name\":\"" + java.util.HexFormat.of().formatHex(asset.assetName()) + "\"");
  }
}
