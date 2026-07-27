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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.api.LedgerSnapshotReader;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;

/**
 * Bootstrap the index from a <em>node ledger snapshot</em> (ADR-0011) instead of folding the whole
 * chain from genesis: load the snapshot's UTxO set straight into the index so it serves the full
 * current UTxO / address / asset surface immediately, then live-follow only the post-snapshot tail
 * (the follower resumes from {@link InMemoryIndex#tip()}). This is the indexer counterpart to the
 * node's own snapshot bootstrap — and reuses the exact same {@code ledger-conway} loaders ({@link
 * LedgerSnapshotReader}), so snapshot implementation classes, CBOR machinery, and ledger validation
 * types do not cross into the index owner.
 *
 * <p>The snapshot is read straight from the directory a co-located bean node produced and already
 * verified (ADR-0013/0014, Mithril); bean-index is a read-only side-car and does not re-verify it.
 *
 * <p><b>Semantic limits of a UTxO-only snapshot.</b> The snapshot is the unspent set at one point —
 * it carries no per-output creation slot, block position, pre-snapshot mint-event history, or
 * first-mint slot. So every restored match is anchored at the snapshot point ({@link
 * Match#createdAt}) with {@code transactionIndex} 0. Summing the snapshot's holdings gives the
 * exact per-asset supply at that point and seeds the live supply fold. UTxO, address,
 * payment/stake-credential, asset, policy, and supply queries are exact; {@code
 * created_after}-style history on pre-snapshot outputs, first-mint metadata, and mint-event history
 * are unavailable and begin accruing only as live blocks arrive.
 */
public final class SnapshotBootstrap {

  private static final HexFormat HEX = HexFormat.of();

  private SnapshotBootstrap() {}

  /** The outcome of a bootstrap: the number of UTxOs loaded and the snapshot's anchor point. */
  public record Result(long entries, IndexPoint tip) {}

  /**
   * Load the snapshot under {@code snapshotDir} (its {@code state} file + UTxO {@code tables}) into
   * {@code index}, anchored at the snapshot's chain point. {@code networkId} (0 testnet, 1 mainnet)
   * is needed to reconstruct the compact ada-only addresses. Returns the count loaded + the anchor.
   */
  public static Result run(InMemoryIndex index, Path snapshotDir, int networkId)
      throws IOException {
    LinkedHashMap<OutputRef, Match> matches = new LinkedHashMap<>();
    Map<String, ScriptEntry> scripts = new HashMap<>();
    Map<String, byte[]> datums = new HashMap<>();
    Map<AssetId, BigInteger> supplies = new HashMap<>();
    IndexPoint tip;
    long entries;
    try (LedgerSnapshotReader reader =
        LedgerSnapshotReader.open(snapshotDir, networkId, LedgerSnapshotReader.Limits.defaults())) {
      tip =
          switch (reader.header().frontier()) {
            case LedgerSnapshotReader.At at -> new IndexPoint(at.slot(), at.hash());
            case LedgerSnapshotReader.Origin ignored ->
                throw new IllegalStateException(
                    "snapshot "
                        + snapshotDir
                        + " is at origin (no chain point) — nothing to anchor the index at");
          };

      try (LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
        OptionalLong declaredCount = cursor.declaredCount();
        while (cursor.hasNext()) {
          LedgerSnapshotReader.Output output = cursor.next();
          Match match = toMatch(output, tip, scripts, datums);
          if (matches.putIfAbsent(match.ref(), match) != null) {
            throw new IllegalStateException(
                "snapshot " + snapshotDir + " contains duplicate output reference " + match.ref());
          }
          // Sum each asset's holdings across the UTxO → the exact on-chain supply (every token
          // lives in a UTxO, so the sum is Σmints − Σburns); see restoreFromSnapshot.
          match
              .assets()
              .quantities()
              .forEach((asset, quantity) -> supplies.merge(asset, quantity, BigInteger::add));
        }
        entries = cursor.consumed();
        if (declaredCount.isPresent() && declaredCount.getAsLong() != entries) {
          throw new IllegalStateException(
              "snapshot "
                  + snapshotDir
                  + " declared "
                  + declaredCount.getAsLong()
                  + " outputs but yielded "
                  + entries);
        }
        if (entries != matches.size()) {
          throw new IllegalStateException(
              "snapshot "
                  + snapshotDir
                  + " yielded "
                  + entries
                  + " outputs but only "
                  + matches.size()
                  + " unique references");
        }
      }
    }

    index.restoreFromSnapshot(matches.values(), tip, scripts, datums, supplies);
    return new Result(entries, tip);
  }

  /**
   * Convert one provider-owned snapshot output to an unspent {@link Match} anchored at {@code
   * createdAt}, recording any native or Plutus reference script in {@code scripts} and its inline
   * datum in {@code datums} (both keyed by lowercase-hex hash) so they stay servable. Mirrors the
   * live block path's {@code createOutput}/{@code datumOf}. Package-private for unit testing.
   */
  static Match toMatch(
      LedgerSnapshotReader.Output output,
      IndexPoint createdAt,
      Map<String, ScriptEntry> scripts,
      Map<String, byte[]> datums) {
    Match.DatumRef datum = datumRef(output.datum(), datums);
    byte[] referenceScriptHash = null;
    if (output.referenceScript().isPresent()) {
      LedgerSnapshotReader.ReferenceScript referenceScript = output.referenceScript().orElseThrow();
      referenceScriptHash = referenceScript.scriptHash();
      scripts.put(HEX.formatHex(referenceScriptHash), scriptEntry(referenceScript));
    }
    return Match.created(
        new OutputRef(output.reference().transactionId(), output.reference().index()),
        0, // a snapshot has no block position for the creating tx
        output.address(),
        output.lovelace(),
        multiAsset(output),
        datum,
        referenceScriptHash,
        createdAt);
  }

  /**
   * Map a snapshot output's datum option to a {@link Match.DatumRef}, registering inline datums.
   */
  private static Match.DatumRef datumRef(
      LedgerSnapshotReader.Datum datum, Map<String, byte[]> datums) {
    return switch (datum) {
      case LedgerSnapshotReader.NoDatum ignored -> Match.DatumRef.NONE;
      case LedgerSnapshotReader.DatumHash hash -> Match.DatumRef.ofHash(hash.hash());
      case LedgerSnapshotReader.InlineDatum inline -> {
        byte[] cbor = inline.cbor();
        byte[] hash = Blake2b.hash256(cbor);
        datums.put(HEX.formatHex(hash), cbor); // resolvable by hash, like the live path
        yield Match.DatumRef.ofInline(hash, cbor);
      }
    };
  }

  private static MultiAsset multiAsset(LedgerSnapshotReader.Output output) {
    Map<AssetId, BigInteger> quantities = new HashMap<>();
    for (LedgerSnapshotReader.Asset asset : output.assets()) {
      AssetId id = new AssetId(asset.policyId(), asset.assetName());
      if (quantities.putIfAbsent(id, asset.quantity()) != null) {
        throw new IllegalStateException("snapshot provider yielded duplicate asset " + id);
      }
    }
    return quantities.isEmpty() ? MultiAsset.EMPTY : new MultiAsset(quantities);
  }

  private static ScriptEntry scriptEntry(LedgerSnapshotReader.ReferenceScript referenceScript) {
    return switch (referenceScript) {
      case LedgerSnapshotReader.NativeScript nativeScript ->
          new ScriptEntry(ScriptEntry.NATIVE, nativeScript.cbor());
      case LedgerSnapshotReader.PlutusScript plutusScript ->
          new ScriptEntry(plutusLang(plutusScript.language()), plutusScript.bytes());
    };
  }

  private static String plutusLang(LedgerSnapshotReader.PlutusLanguage language) {
    return switch (language) {
      case V1 -> ScriptEntry.PLUTUS_V1;
      case V2 -> ScriptEntry.PLUTUS_V2;
      case V3 -> ScriptEntry.PLUTUS_V3;
    };
  }
}
