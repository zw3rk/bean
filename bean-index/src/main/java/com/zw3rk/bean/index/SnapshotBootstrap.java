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
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Bootstrap the index from a <em>node ledger snapshot</em> (ADR-0011) instead of folding the whole
 * chain from genesis: load the snapshot's UTxO set straight into the index so it serves the full
 * current UTxO / address / asset surface immediately, then live-follow only the post-snapshot tail
 * (the follower resumes from {@link InMemoryIndex#tip()}). This is the indexer counterpart to the
 * node's own snapshot bootstrap — and reuses the exact same {@code ledger-conway} loaders ({@link
 * SnapshotLoader#forEachUtxo}, {@link com.zw3rk.bean.ledger.conway.MemPackTxOut}), so a
 * snapshot-loaded match is byte-identical to a block-loaded one.
 *
 * <p>The snapshot is read straight from the directory a co-located bean node produced and already
 * verified (ADR-0013/0014, Mithril); bean-index is a read-only side-car and does not re-verify it.
 *
 * <p><b>Semantic limits of a UTxO-only snapshot.</b> The snapshot is the unspent set at one point —
 * it carries no per-output creation slot, no block position, and no mint history. So every restored
 * match is anchored at the snapshot point ({@link Match#createdAt}) with {@code transactionIndex}
 * 0, and per-asset supply / first-mint start empty and accrue only as live blocks arrive. UTxO,
 * address, payment/stake-credential, asset and policy queries are exact; {@code
 * created_after}-style history on pre-snapshot outputs and asset supply are not (they reflect the
 * snapshot anchor only).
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
    Path stateFile = snapshotDir.resolve("state");
    if (!Files.isRegularFile(stateFile)) {
      throw new NoSuchFileException("no snapshot state file at " + stateFile);
    }
    Path tablesFile = resolveTables(snapshotDir);

    LedgerPoint point = SnapshotLoader.loadChainPoint(Files.readAllBytes(stateFile));
    if (point == null) {
      throw new IllegalStateException(
          "snapshot "
              + snapshotDir
              + " is at origin (no chain point) — nothing to anchor the index at");
    }
    IndexPoint tip = new IndexPoint(point.slot(), point.hash());

    List<Match> matches = new ArrayList<>();
    Map<String, ScriptEntry> scripts = new HashMap<>();
    Map<String, byte[]> datums = new HashMap<>();
    Map<AssetId, BigInteger> supplies = new HashMap<>();
    long entries =
        SnapshotLoader.forEachUtxo(
            tablesFile,
            networkId,
            (input, address, entry) -> {
              matches.add(toMatch(input, address, entry, tip, scripts, datums));
              // Sum each asset's holdings across the UTxO → the exact on-chain supply (every token
              // lives in a UTxO, so the sum is Σmints − Σburns); see restoreFromSnapshot.
              entry
                  .assets()
                  .quantities()
                  .forEach((asset, qty) -> supplies.merge(asset, qty, BigInteger::add));
            });

    index.restoreFromSnapshot(matches, tip, scripts, datums, supplies);
    return new Result(entries, tip);
  }

  /**
   * Convert one snapshot UTxO {@code (input, raw address, entry)} to an unspent {@link Match}
   * anchored at {@code createdAt}, recording its Plutus reference script in {@code scripts} and its
   * inline datum in {@code datums} (both keyed by lowercase-hex hash) so they stay servable.
   * Mirrors the live block path's {@code createOutput}/{@code datumOf}. Package-private for unit
   * testing.
   */
  static Match toMatch(
      Transaction.Input input,
      byte[] address,
      UtxoEntry entry,
      IndexPoint createdAt,
      Map<String, ScriptEntry> scripts,
      Map<String, byte[]> datums) {
    Match.DatumRef datum = datumRef(entry.datum(), datums);
    WitnessSet.PlutusScript refScript = entry.referenceScript();
    if (refScript != null) {
      // A native reference script has no Plutus bytes here (UtxoEntry carries only the Plutus
      // variant) — its hash still rides on the match, matching the live path's createOutput.
      scripts.put(
          HEX.formatHex(refScript.scriptHash()),
          new ScriptEntry(plutusLang(refScript), refScript.cbor()));
    }
    return Match.created(
        new OutputRef(input.txId(), input.index()),
        0, // a snapshot has no block position for the creating tx
        address,
        entry.coin(),
        entry.assets(),
        datum,
        entry.referenceScriptHash(),
        createdAt);
  }

  /**
   * Map a snapshot output's datum option to a {@link Match.DatumRef}, registering inline datums.
   */
  private static Match.DatumRef datumRef(
      Transaction.Output.OutputDatum od, Map<String, byte[]> datums) {
    if (od == null) {
      return Match.DatumRef.NONE;
    }
    if (od.hash() != null) {
      return Match.DatumRef.ofHash(od.hash());
    }
    byte[] inline = od.inline();
    byte[] hash = Blake2b.hash256(inline);
    datums.put(HEX.formatHex(hash), inline); // resolvable by hash, like the live path
    return Match.DatumRef.ofInline(hash, inline);
  }

  private static String plutusLang(WitnessSet.PlutusScript s) {
    return switch (s.language()) {
      case V1 -> ScriptEntry.PLUTUS_V1;
      case V2 -> ScriptEntry.PLUTUS_V2;
      case V3 -> ScriptEntry.PLUTUS_V3;
    };
  }

  /** Locate the UTxO tables file: {@code <dir>/tables/tvar}, else a flat {@code <dir>/tables}. */
  private static Path resolveTables(Path dir) throws IOException {
    Path tvar = dir.resolve("tables").resolve("tvar");
    if (Files.isRegularFile(tvar)) {
      return tvar;
    }
    Path flat = dir.resolve("tables");
    if (Files.isRegularFile(flat)) {
      return flat;
    }
    throw new NoSuchFileException(
        "no UTxO tables file under " + dir + " (expected tables/tvar or tables)");
  }
}
