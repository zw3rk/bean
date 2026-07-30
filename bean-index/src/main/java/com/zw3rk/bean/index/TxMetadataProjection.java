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

import com.zw3rk.bean.index.cnt.Cip25;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The <b>per-transaction auxiliary-data (metadata) index</b> backing the cardanoscan {@code
 * /transaction} {@code metadata} field. bean-index otherwise only knows a transaction's metadata
 * <em>labels</em> by slot (via {@code Cip25.labels} at query time on the block); this folds the
 * whole {@code {label => transaction_metadatum}} map per <b>txId</b>, so a single tx lookup serves
 * its metadata without re-scanning a block.
 *
 * <p><b>What it tracks:</b> for every transaction carrying auxiliary data (Shelley bare map,
 * Allegra {@code [metadata, scripts]}, or Alonzo+ {@code #6.259}), the decoded {@code {label =>
 * metadatum}} map rendered to the cardanoscan/"no-schema" JSON shape ({@code {"<label>": <value>}}
 * where integers are numbers, text is a string, byte strings are {@code "0x"}-prefixed hex, and
 * lists/maps recurse — map keys stringified). Transactions with no aux data, or aux data carrying
 * only scripts (an empty label map), contribute nothing (their {@code metadata} stays {@code
 * null}). Metadata is indexed for <em>every</em> transaction regardless of the phase-2 validity
 * flag: a phase-2-failed transaction still commits its auxiliary data on-chain, and cardanoscan
 * surfaces it.
 *
 * <p><b>Scope / honesty:</b> like {@link WithdrawalTracker}, this is <em>not</em> persisted — it
 * re-derives by re-folding the post-bootstrap tail on start, so on a snapshot-bootstrapped index it
 * holds metadata only for transactions seen <em>after</em> the snapshot; a from-genesis fold holds
 * it all. It is rollback-aware via an inverse-op journal mirroring the other trackers.
 *
 * <p>Thread-confined: folds on the single index-writer thread, exactly like {@link
 * LedgerProjection}.
 */
public final class TxMetadataProjection {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * Hex txId → the tx's rendered cardanoscan metadata JSON (only txs with a non-empty label map).
   */
  private final Map<String, String> metadataByTxId = new HashMap<>();

  private final Deque<Undo> undoLog = new ArrayDeque<>();
  private final int maxRollbackDepth;
  private IndexPoint tip;

  public TxMetadataProjection() {
    this(InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public TxMetadataProjection(int maxRollbackDepth) {
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.maxRollbackDepth = maxRollbackDepth;
  }

  // ================================ ingest ======================================================

  /** Fold one block's transactions' auxiliary data (metadata) into the per-txId index. */
  public void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: " + block.point() + " <= tip " + tip);
    }
    Undo undo = new Undo(tip);
    for (LedgerIndexingProjection.IndexingView projected : block.transactions()) {
      byte[] aux = projected.transaction().components().auxiliaryDataCbor();
      if (aux == null) {
        continue; // the tx declared no auxiliary data
      }
      Map<Object, Object> labels = Cip25.labelMap(aux);
      if (labels.isEmpty()) {
        continue; // aux data present but no integer-labelled metadata (e.g. scripts only)
      }
      put(undo, HEX.formatHex(projected.transaction().txId()), renderLabelMap(labels));
    }
    undoLog.addLast(undo);
    while (undoLog.size() > maxRollbackDepth) {
      undoLog.removeFirst();
    }
    tip = block.point();
  }

  /**
   * Store {@code json} under {@code txIdHex}, recording the prior mapping to invert on rollback.
   */
  private void put(Undo undo, String txIdHex, String json) {
    String prev = metadataByTxId.put(txIdHex, json);
    undo.add(
        () -> {
          if (prev == null) {
            metadataByTxId.remove(txIdHex);
          } else {
            metadataByTxId.put(txIdHex, prev);
          }
        });
  }

  // ================================ rollback ====================================================

  public void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    while (tip != null && tip.compareTo(target) > 0 && !undoLog.isEmpty()) {
      Undo undo = undoLog.removeLast();
      undo.undoAll();
      tip = undo.previousTip;
    }
    if (!target.equals(tip)) {
      throw new IllegalArgumentException(
          "cannot roll back to " + target + " (tip now " + tip + ")");
    }
  }

  public void rollbackToOrigin() {
    while (!undoLog.isEmpty()) {
      Undo undo = undoLog.removeLast();
      undo.undoAll();
    }
    tip = null;
  }

  // ================================ queries =====================================================

  public Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  /**
   * The tx's metadata as the cardanoscan/"no-schema" JSON object ({@code {"<label>": <value>}}), or
   * empty when the tx carried no (integer-labelled) metadata or is not indexed.
   */
  public Optional<String> metadataJson(byte[] txId) {
    return Optional.ofNullable(metadataByTxId.get(HEX.formatHex(txId)));
  }

  /** The number of transactions with indexed metadata. */
  public int size() {
    return metadataByTxId.size();
  }

  // ================================ rendering ===================================================

  /**
   * Render a decoded {@code {label => metadatum}} map to the cardanoscan/"no-schema" JSON object:
   * top-level labels become string keys (their decimal form), values recurse per {@link
   * #renderMetadatum}.
   */
  static String renderLabelMap(Map<Object, Object> labelMap) {
    Json.Obj o = Json.obj();
    for (Map.Entry<Object, Object> e : labelMap.entrySet()) {
      o.raw(stringKey(e.getKey()), renderMetadatum(e.getValue()));
    }
    return o.build();
  }

  /**
   * Render one {@code transaction_metadatum} value tree to a JSON fragment: integer → JSON number,
   * text → JSON string, byte string → {@code "0x"}-prefixed hex string, array → JSON array, map →
   * JSON object (keys stringified). Matches cardano-api's {@code TxMetaJsonNoSchema} mapping.
   */
  private static String renderMetadatum(Object v) {
    return switch (v) {
      case BigInteger b -> b.toString(); // a bare number token is valid JSON
      case byte[] bytes -> Json.string("0x" + HEX.formatHex(bytes));
      case String s -> Json.string(s);
      case List<?> list -> {
        Json.Arr arr = Json.arr();
        for (Object el : list) {
          arr.raw(renderMetadatum(el));
        }
        yield arr.build();
      }
      case Map<?, ?> map -> {
        Json.Obj o = Json.obj();
        for (Map.Entry<?, ?> e : map.entrySet()) {
          o.raw(stringKey(e.getKey()), renderMetadatum(e.getValue()));
        }
        yield o.build();
      }
      case null -> "null";
      default -> "null";
    };
  }

  /** A metadatum used as a JSON object key, stringified per the "no-schema" convention. */
  private static String stringKey(Object k) {
    return switch (k) {
      case String s -> s;
      case BigInteger b -> b.toString();
      case byte[] bytes -> "0x" + HEX.formatHex(bytes);
      case null -> "null";
      default -> String.valueOf(k);
    };
  }

  /** A block's inverse-op journal + the tip to restore. */
  private static final class Undo {
    private final IndexPoint previousTip;
    private final Deque<Runnable> inverse = new ArrayDeque<>();

    Undo(IndexPoint previousTip) {
      this.previousTip = previousTip;
    }

    void add(Runnable r) {
      inverse.push(r);
    }

    void undoAll() {
      while (!inverse.isEmpty()) {
        inverse.pop().run();
      }
    }
  }
}
