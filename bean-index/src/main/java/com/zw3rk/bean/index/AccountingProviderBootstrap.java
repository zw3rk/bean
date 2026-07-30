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

import com.zw3rk.bean.index.AccountingRestorePlanner.Decision;
import com.zw3rk.bean.index.AccountingRestorePlanner.Position;
import com.zw3rk.bean.index.AccountingRestorePlanner.Request;
import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.index.backend.AccountingCheckpointStore.LegacyImport;
import com.zw3rk.bean.index.backend.AccountingCheckpointStore.Loaded;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Frontier;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Point;
import com.zw3rk.bean.ledger.conway.api.LedgerSnapshotReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * One-shot accounting-provider bootstrap selection.
 *
 * <p>This is deliberately not a resumable state machine. It reads the current immutable inputs,
 * chooses one provider construction, and returns it. A failed local bootstrap is retried by
 * starting again from the unchanged checkpoint/snapshot/genesis inputs.
 */
final class AccountingProviderBootstrap {

  record Result(
      LedgerAccountingProvider provider,
      boolean catchupNeeded,
      IndexPoint resumeAfter,
      String source) {

    Result {
      Objects.requireNonNull(provider, "provider");
      Objects.requireNonNull(source, "source");
      if (!catchupNeeded && resumeAfter != null) {
        throw new IllegalArgumentException("a no-catchup result cannot carry a resume point");
      }
    }
  }

  private record SnapshotSeed(byte[] state, IndexPoint tip, Frontier frontier) {

    SnapshotSeed {
      state = Objects.requireNonNull(state, "state").clone();
      Objects.requireNonNull(tip, "tip");
      Objects.requireNonNull(frontier, "frontier");
    }

    @Override
    public byte[] state() {
      return state.clone();
    }
  }

  private AccountingProviderBootstrap() {}

  static Result choose(
      Map<String, String> options,
      String network,
      QueryIndex index,
      AccountingGenesisContext context,
      Optional<Path> checkpointDirectory)
      throws IOException {
    Objects.requireNonNull(options, "options");
    Objects.requireNonNull(network, "network");
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(context, "context");
    checkpointDirectory = checkpointDirectory == null ? Optional.empty() : checkpointDirectory;

    Optional<IndexPoint> indexTip = index.tip();
    Optional<SnapshotSeed> supplemental = loadExactSnapshot(options, network, indexTip);
    Optional<Loaded> checkpoint =
        checkpointDirectory.flatMap(directory -> AccountingCheckpointStore.loadOrEmpty(directory));
    if (checkpoint.isEmpty()) {
      return replay(index, indexTip, context, supplemental, "no usable checkpoint");
    }

    Loaded loaded = checkpoint.orElseThrow();
    Position position = position(loaded.tip(), indexTip);
    AccountingRestorePlanner.Format format = plannerFormat(loaded.format());
    boolean exactSupplemental =
        supplemental.map(seed -> seed.tip().equals(loaded.tip())).orElse(false);
    Decision decision =
        AccountingRestorePlanner.plan(
                new Request(format, position, exactSupplemental, exactSupplemental, true))
            .decision();

    return switch (decision) {
      case RESTORE -> restored(context, loaded, false, null, "provider-v3 checkpoint at index tip");
      case RESTORE_AND_REPLAY ->
          restored(context, loaded, true, loaded.tip(), "provider-v3 checkpoint behind index tip");
      case CONVERT -> converted(index, context, loaded, supplemental.orElseThrow());
      case REPLAY ->
          replay(
              index,
              indexTip,
              context,
              supplemental,
              "checkpoint " + loaded.format() + " is not directly usable at " + position);
      case FAIL ->
          throw new IllegalStateException(
              "accounting bootstrap has neither an accepted checkpoint nor replay inputs");
    };
  }

  private static Result restored(
      AccountingGenesisContext context,
      Loaded loaded,
      boolean catchupNeeded,
      IndexPoint resumeAfter,
      String source) {
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.restore(context.identity(), loaded.payload());
    requireProviderTip(provider, loaded.tip(), "restored checkpoint");
    return new Result(provider, catchupNeeded, resumeAfter, source);
  }

  private static Result converted(
      QueryIndex index,
      AccountingGenesisContext context,
      Loaded loaded,
      SnapshotSeed supplemental) {
    if (!loaded.tip().equals(supplemental.tip())) {
      throw new IllegalArgumentException(
          "legacy checkpoint tip does not match supplemental snapshot tip");
    }
    LedgerAccountingProvider provider =
        IncrementalStakeRebuild.withUtxoSeeds(
            index,
            loaded.tip(),
            seeds ->
                switch (loaded.format()) {
                  case PROVIDER_V2 ->
                      LedgerAccountingProvider.convertProviderV2(
                          context.identity(),
                          loaded.payload(),
                          supplemental.frontier(),
                          context.genesis(),
                          supplemental.state(),
                          seeds);
                  case BEAN_V1, BEAN_V2 -> {
                    LegacyImport legacy = loaded.legacyImport().orElseThrow();
                    yield LedgerAccountingProvider.fromLegacyLedgerCheckpoint(
                        context.identity(),
                        context.configuration(),
                        context.genesis(),
                        legacy.ledgerCheckpoint(),
                        supplemental.state(),
                        supplemental.frontier(),
                        seeds,
                        legacy.accumulators());
                  }
                  case PROVIDER_V3 ->
                      throw new IllegalArgumentException(
                          "provider-v3 does not use legacy conversion");
                });
    requireProviderTip(provider, loaded.tip(), "converted checkpoint");
    return new Result(provider, false, null, "same-tip " + loaded.format() + " conversion");
  }

  private static Result replay(
      QueryIndex index,
      Optional<IndexPoint> indexTip,
      AccountingGenesisContext context,
      Optional<SnapshotSeed> supplemental,
      String reason) {
    if (supplemental.isPresent()) {
      SnapshotSeed snapshot = supplemental.orElseThrow();
      LedgerAccountingProvider provider =
          IncrementalStakeRebuild.withUtxoSeeds(
              index,
              snapshot.tip(),
              seeds ->
                  LedgerAccountingProvider.fromSnapshotState(
                      context.identity(),
                      context.configuration(),
                      context.genesis(),
                      snapshot.state(),
                      snapshot.frontier(),
                      seeds));
      requireProviderTip(provider, snapshot.tip(), "snapshot replay");
      return new Result(provider, false, null, "exact node snapshot (" + reason + ")");
    }
    LedgerAccountingProvider provider = context.fromGenesis();
    return new Result(
        provider,
        indexTip.isPresent(),
        null,
        indexTip.isPresent()
            ? "genesis replay required to persisted index tip (" + reason + ")"
            : "genesis seed (" + reason + ")");
  }

  private static Optional<SnapshotSeed> loadExactSnapshot(
      Map<String, String> options, String network, Optional<IndexPoint> indexTip)
      throws IOException {
    String snapshot = options.get("--snapshot");
    if (snapshot == null || snapshot.isBlank() || indexTip.isEmpty()) {
      return Optional.empty();
    }
    Path directory = Path.of(snapshot);
    try (LedgerSnapshotReader reader =
        LedgerSnapshotReader.open(
            directory,
            "mainnet".equalsIgnoreCase(network) ? 1 : 0,
            LedgerSnapshotReader.Limits.defaults())) {
      if (!(reader.header().frontier() instanceof LedgerSnapshotReader.At at)) {
        throw new IllegalStateException("accounting snapshot is at origin");
      }
      IndexPoint snapshotTip = new IndexPoint(at.slot(), at.hash());
      if (!snapshotTip.equals(indexTip.orElseThrow())) {
        throw new IllegalStateException(
            "accounting snapshot tip "
                + snapshotTip
                + " does not match index tip "
                + indexTip.orElseThrow());
      }
      Frontier frontier = Frontier.at(new Point(at.slot(), at.hash()), at.blockNo());
      return Optional.of(
          new SnapshotSeed(Files.readAllBytes(directory.resolve("state")), snapshotTip, frontier));
    }
  }

  private static Position position(IndexPoint checkpoint, Optional<IndexPoint> indexTip) {
    if (indexTip.isEmpty()) {
      return Position.NONE;
    }
    int comparison = checkpoint.compareTo(indexTip.orElseThrow());
    if (comparison == 0) {
      return Position.AT_TIP;
    }
    return comparison < 0 ? Position.BEHIND : Position.AHEAD;
  }

  private static AccountingRestorePlanner.Format plannerFormat(
      AccountingCheckpointStore.Format format) {
    return switch (format) {
      case PROVIDER_V3 -> AccountingRestorePlanner.Format.PROVIDER_V3;
      case PROVIDER_V2 -> AccountingRestorePlanner.Format.PROVIDER_V2;
      case BEAN_V1 -> AccountingRestorePlanner.Format.BEAN_V1;
      case BEAN_V2 -> AccountingRestorePlanner.Format.BEAN_V2;
    };
  }

  private static void requireProviderTip(
      LedgerAccountingProvider provider, IndexPoint expected, String source) {
    Optional<Point> actual = provider.state().frontier().point();
    Point wanted = new Point(expected.slot(), expected.hash());
    if (actual.isEmpty() || !wanted.equals(actual.orElseThrow())) {
      throw new IllegalStateException(
          source + " provider frontier " + actual + " does not match " + expected);
    }
  }
}
