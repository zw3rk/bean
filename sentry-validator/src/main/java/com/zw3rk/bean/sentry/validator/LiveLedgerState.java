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
package com.zw3rk.bean.sentry.validator;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerSnapshotReader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.RollbackUtxoStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Quarantined live UTxO used by the sentry dry-run validator.
 *
 * <p>Snapshot decoding belongs to {@link LedgerSnapshotReader}; exact durable frontiers and the
 * bounded rollback suffix belong to {@link RollbackUtxoStore}; transaction effects come only from
 * {@link LedgerIndexingProjection}. This class owns orchestration and the sentry-facing point and
 * protocol-parameter values, but no provider implementation model.
 */
public final class LiveLedgerState implements AutoCloseable {

  /** The Praos security parameter k — the retained rollback depth. */
  static final int SECURITY_PARAM_K = 2160;

  private static final int MAXIMUM_CHANGES_PER_BLOCK = 1_000_000;
  private static final RollbackUtxoStore.BootstrapLimits BOOTSTRAP_LIMITS =
      new RollbackUtxoStore.BootstrapLimits(20_000_000L, 100_000, 32, 64L << 30);

  private final RollbackUtxoStore utxo;
  private volatile ProtocolParamsSnapshot pparams;
  private Path checkpointFile;

  /** Immutable exact-CBOR/hash pair used by one validation request. */
  record ProtocolParamsSnapshot(byte[] cbor, String hash) {
    ProtocolParamsSnapshot {
      cbor = Objects.requireNonNull(cbor, "cbor").clone();
      hash = Objects.requireNonNull(hash, "hash");
    }

    @Override
    public byte[] cbor() {
      return cbor.clone();
    }
  }

  /** Wrap a supported rollback store and take ownership of it. */
  public LiveLedgerState(RollbackUtxoStore utxo, byte[] protocolParamsCbor) {
    this.utxo = Objects.requireNonNull(utxo, "utxo");
    this.pparams = protocolParams(protocolParamsCbor);
  }

  /**
   * Bootstrap an absent rollback store from one fully validated ledger snapshot cursor.
   *
   * <p>Definite snapshot tables stream directly. An indefinite table is first counted with one
   * bounded cursor pass, then streamed from a second cursor because the store requires an exact
   * declared count before publishing its transactionally built root.
   */
  public static LiveLedgerState bootstrap(
      Path snapshotDir,
      int networkId,
      Path storeRoot,
      RollbackUtxoStore.ChainIdentity chainIdentity)
      throws IOException {
    Objects.requireNonNull(storeRoot, "storeRoot");
    Objects.requireNonNull(chainIdentity, "chainIdentity");
    try (LedgerSnapshotReader reader =
        LedgerSnapshotReader.open(snapshotDir, networkId, LedgerSnapshotReader.Limits.defaults())) {
      LedgerSnapshotReader.Header header = reader.header();
      byte[] protocolParams = header.rawProtocolParametersCbor();
      if (header.frontier() instanceof LedgerSnapshotReader.Origin) {
        requireEmptyOrigin(reader);
        RollbackUtxoStore store =
            RollbackUtxoStore.createOrOpen(
                storeRoot,
                settings(
                    RollbackUtxoStore.OpenMode.CREATE_NEW,
                    chainIdentity,
                    RollbackUtxoStore.Origin.INSTANCE));
        return new LiveLedgerState(store, protocolParams);
      }

      LedgerSnapshotReader.At at = (LedgerSnapshotReader.At) header.frontier();
      RollbackUtxoStore.Point base = new RollbackUtxoStore.Point(at.slot(), at.hash());
      long outputCount = outputCount(reader);
      try (LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
        RollbackUtxoStore store =
            RollbackUtxoStore.bootstrap(
                storeRoot,
                settings(RollbackUtxoStore.OpenMode.CREATE_NEW, chainIdentity, base),
                base,
                outputCount,
                snapshotOutputs(cursor));
        return new LiveLedgerState(store, protocolParams);
      }
    }
  }

  /** Reopen the exact durable point recorded by the consumer checkpoint. */
  public static LiveLedgerState reopen(
      Path storeRoot,
      byte[] protocolParamsCbor,
      LedgerStatePoint restorePoint,
      RollbackUtxoStore.ChainIdentity chainIdentity) {
    RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(
            storeRoot,
            settings(
                RollbackUtxoStore.OpenMode.OPEN_EXISTING,
                chainIdentity,
                storagePoint(Objects.requireNonNull(restorePoint, "restorePoint"))));
    return new LiveLedgerState(store, protocolParamsCbor);
  }

  /** Reopen an origin store, used before its first durable non-origin frontier exists. */
  static LiveLedgerState reopenOrigin(
      Path storeRoot, byte[] protocolParamsCbor, RollbackUtxoStore.ChainIdentity chainIdentity) {
    RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(
            storeRoot,
            settings(
                RollbackUtxoStore.OpenMode.OPEN_EXISTING,
                chainIdentity,
                RollbackUtxoStore.Origin.INSTANCE));
    return new LiveLedgerState(store, protocolParamsCbor);
  }

  /** Stable local chain identity for one configured network name. */
  static RollbackUtxoStore.ChainIdentity chainIdentity(String network) {
    String normalized = Objects.requireNonNull(network, "network").trim();
    if (normalized.isEmpty()) {
      throw new IllegalArgumentException("network must not be blank");
    }
    return new RollbackUtxoStore.ChainIdentity(
        Blake2b.hash256(
            ("cardano-bean/sentry-validator/" + normalized).getBytes(StandardCharsets.UTF_8)));
  }

  /** Read a copied non-origin consumer checkpoint. */
  public static Optional<LedgerStatePoint> readCheckpoint(Path checkpointFile) {
    if (checkpointFile == null || !Files.isRegularFile(checkpointFile)) {
      return Optional.empty();
    }
    try {
      String[] parts = Files.readString(checkpointFile, StandardCharsets.UTF_8).trim().split(" ");
      if (parts.length != 2) {
        return Optional.empty();
      }
      return Optional.of(
          new LedgerStatePoint(Long.parseLong(parts[0]), HexFormat.of().parseHex(parts[1])));
    } catch (IOException | RuntimeException corrupt) {
      return Optional.empty();
    }
  }

  /** Persist future exact durable points to {@code file}. */
  public LiveLedgerState checkpointTo(Path file) {
    checkpointFile = Objects.requireNonNull(file, "file");
    writeCheckpoint();
    return this;
  }

  /** Resolve exact TxOut CBOR for the supported dry-run facade. */
  Optional<byte[]> resolveRaw(LedgerDryRun.InputRef input) {
    Objects.requireNonNull(input, "input");
    return utxo.lookup(new RollbackUtxoStore.OutputRef(input.transactionId(), input.index()));
  }

  /** Resolve exact TxOut CBOR for diagnostics and tests. */
  public Optional<byte[]> resolve(byte[] transactionId, long index) {
    return utxo.lookup(new RollbackUtxoStore.OutputRef(transactionId, index));
  }

  /** Atomically re-pin exact protocol-parameter source bytes. */
  public void repin(byte[] protocolParamsCbor) {
    pparams = protocolParams(protocolParamsCbor);
  }

  /** Exact active protocol-parameter bytes and attribution hash from one volatile snapshot. */
  ProtocolParamsSnapshot protocolParamsSnapshot() {
    return pparams;
  }

  /** Blake2b-256 of the exact active protocol-parameter CBOR. */
  public String protocolParamsHash() {
    return pparams.hash();
  }

  /** Current followed chain point, empty at origin. */
  public Optional<LedgerStatePoint> tip() {
    return sentryPoint(utxo.tip());
  }

  /** Initial snapshot point, empty at origin. */
  public Optional<LedgerStatePoint> basePoint() {
    return sentryPoint(utxo.basePoint());
  }

  /** Exact durable rollback floor, empty while it remains origin. */
  public Optional<LedgerStatePoint> settledTip() {
    return sentryPoint(utxo.settledPoint());
  }

  /** Decode and apply one Conway block at the caller's exact chain point. */
  public synchronized void applyBlock(LedgerStatePoint point, byte[] rawBlock) {
    Objects.requireNonNull(point, "point");
    BlockView view = BlockView.decode(Objects.requireNonNull(rawBlock, "rawBlock"));
    if (!view.isConway()) {
      return;
    }
    applyProjectedBlock(point, LedgerIndexingProjection.fromBlockSegments(view.bodySegments()));
  }

  /** Decode a Conway block and derive its sentry-owned point from the supported block view. */
  public synchronized void applyBlock(byte[] rawBlock) {
    BlockView view = BlockView.decode(Objects.requireNonNull(rawBlock, "rawBlock"));
    if (!view.isConway()) {
      return;
    }
    applyProjectedBlock(
        new LedgerStatePoint(view.header().slot(), view.headerHash()),
        LedgerIndexingProjection.fromBlockSegments(view.bodySegments()));
  }

  /** Apply one already-projected complete block; used by settled oracle replay. */
  synchronized void applyProjectedBlock(
      LedgerStatePoint point, List<LedgerIndexingProjection.IndexingView> transactions) {
    Objects.requireNonNull(point, "point");
    RollbackUtxoStore.ChainPoint predecessor = utxo.tip();
    RollbackUtxoStore.Point next = storagePoint(point);
    if (predecessor.equals(next)) {
      return;
    }
    if (point.slot() <= slot(predecessor)) {
      return;
    }
    utxo.apply(blockChanges(next, predecessor, transactions));
    writeCheckpoint();
  }

  /** Roll back to one exact retained non-origin point. */
  public synchronized void rollbackTo(LedgerStatePoint point) {
    utxo.rollbackTo(storagePoint(Objects.requireNonNull(point, "point")));
  }

  /** Roll back to the snapshot base, including explicit origin. */
  public synchronized void rollbackToBase() {
    utxo.rollbackTo(utxo.basePoint());
  }

  /** Record the exact currently durable provider frontier without forcing volatile state. */
  public synchronized void flushSettled() {
    utxo.flushSettled();
    writeCheckpoint();
  }

  @Override
  public void close() {
    utxo.close();
  }

  private static RollbackUtxoStore.BlockChanges blockChanges(
      RollbackUtxoStore.Point point,
      RollbackUtxoStore.ChainPoint predecessor,
      List<LedgerIndexingProjection.IndexingView> transactions) {
    Objects.requireNonNull(transactions, "transactions");
    LinkedHashSet<RollbackUtxoStore.OutputRef> spent = new LinkedHashSet<>();
    LinkedHashMap<RollbackUtxoStore.OutputRef, RollbackUtxoStore.CreatedOutput> created =
        new LinkedHashMap<>();
    for (LedgerIndexingProjection.IndexingView transaction : transactions) {
      Objects.requireNonNull(transaction, "transaction");
      for (LedgerIndexingProjection.Spend effect : transaction.effects().spends()) {
        RollbackUtxoStore.OutputRef reference =
            new RollbackUtxoStore.OutputRef(effect.input().txId(), effect.input().index());
        if (created.remove(reference) == null && !spent.add(reference)) {
          throw new IllegalArgumentException("block spends one output more than once");
        }
      }
      byte[] transactionId = transaction.transaction().txId();
      for (LedgerIndexingProjection.CreatedOutput effect : transaction.effects().createdOutputs()) {
        byte[] exactCbor = effect.output().exactCbor();
        if (exactCbor == null) {
          throw new IllegalArgumentException("Conway created output has no exact TxOut CBOR");
        }
        RollbackUtxoStore.OutputRef reference =
            new RollbackUtxoStore.OutputRef(transactionId, effect.index());
        if (spent.contains(reference)
            || created.put(reference, new RollbackUtxoStore.CreatedOutput(reference, exactCbor))
                != null) {
          throw new IllegalArgumentException("block creates one output more than once");
        }
      }
    }
    return new RollbackUtxoStore.BlockChanges(
        point, predecessor, List.copyOf(spent), List.copyOf(created.values()));
  }

  private static void requireEmptyOrigin(LedgerSnapshotReader reader) throws IOException {
    try (LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
      if (cursor.hasNext()) {
        throw new IOException("origin snapshot unexpectedly contains UTxO outputs");
      }
    }
  }

  private static long outputCount(LedgerSnapshotReader reader) throws IOException {
    try (LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
      OptionalLong declared = cursor.declaredCount();
      if (declared.isPresent()) {
        return declared.getAsLong();
      }
      long count = 0;
      while (cursor.hasNext()) {
        cursor.next();
        count = Math.addExact(count, 1);
      }
      return count;
    }
  }

  private static Iterator<RollbackUtxoStore.CreatedOutput> snapshotOutputs(
      LedgerSnapshotReader.OutputCursor cursor) {
    return new Iterator<>() {
      private Boolean available;

      @Override
      public boolean hasNext() {
        if (available == null) {
          try {
            available = cursor.hasNext();
          } catch (IOException failure) {
            throw new UncheckedIOException(failure);
          }
        }
        return available;
      }

      @Override
      public RollbackUtxoStore.CreatedOutput next() {
        if (!hasNext()) {
          throw new NoSuchElementException();
        }
        try {
          LedgerSnapshotReader.Output output = cursor.next();
          available = null;
          RollbackUtxoStore.OutputRef reference =
              new RollbackUtxoStore.OutputRef(
                  output.reference().transactionId(), output.reference().index());
          return new RollbackUtxoStore.CreatedOutput(reference, output.canonicalTxOutCbor());
        } catch (IOException failure) {
          throw new UncheckedIOException(failure);
        }
      }
    };
  }

  private static RollbackUtxoStore.Settings settings(
      RollbackUtxoStore.OpenMode mode,
      RollbackUtxoStore.ChainIdentity chainIdentity,
      RollbackUtxoStore.ChainPoint restorePoint) {
    return new RollbackUtxoStore.Settings(
        mode,
        chainIdentity,
        restorePoint,
        SECURITY_PARAM_K,
        MAXIMUM_CHANGES_PER_BLOCK,
        BOOTSTRAP_LIMITS);
  }

  private static RollbackUtxoStore.Point storagePoint(LedgerStatePoint point) {
    return new RollbackUtxoStore.Point(point.slot(), point.hash());
  }

  private static Optional<LedgerStatePoint> sentryPoint(RollbackUtxoStore.ChainPoint point) {
    return point instanceof RollbackUtxoStore.Point at
        ? Optional.of(new LedgerStatePoint(at.slot(), at.hash()))
        : Optional.empty();
  }

  private static long slot(RollbackUtxoStore.ChainPoint point) {
    return point instanceof RollbackUtxoStore.Point at ? at.slot() : -1;
  }

  private static ProtocolParamsSnapshot protocolParams(byte[] cbor) {
    byte[] copy = Objects.requireNonNull(cbor, "protocolParamsCbor").clone();
    return new ProtocolParamsSnapshot(copy, HexFormat.of().formatHex(Blake2b.hash256(copy)));
  }

  private void writeCheckpoint() {
    if (checkpointFile == null) {
      return;
    }
    RollbackUtxoStore.ChainPoint durable = utxo.checkpoint().durablePoint();
    if (!(durable instanceof RollbackUtxoStore.Point point)) {
      return;
    }
    try {
      Path temporary =
          checkpointFile.resolveSibling(checkpointFile.getFileName().toString() + ".tmp");
      Files.writeString(
          temporary,
          point.slot() + " " + HexFormat.of().formatHex(point.hash()),
          StandardCharsets.UTF_8);
      Files.move(
          temporary,
          checkpointFile,
          StandardCopyOption.REPLACE_EXISTING,
          StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException bestEffort) {
      // A missed consumer checkpoint means a colder restart, never a fabricated restore point.
    }
  }
}
