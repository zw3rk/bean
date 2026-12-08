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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.node.localclient.LedgerReadGate;
import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.LongPredicate;

/**
 * Builds the {@link MithrilEntityRuntime} of the new entities from the node's own parts, and ONLY
 * what the flags ask for: with every new entity {@link Mode#OFF} (the default) and MSD at {@link
 * Mode#SIGN} nothing is built and no store or file is opened. Every store opens inside its own
 * try/catch, so a corrupt ledger, policy, range store or digest cache costs that entity (logged at
 * ERROR) and never the node or MSD (plan section 2 decision 5); {@link MithrilSignerService} calls
 * this inside its own isolation as well.
 *
 * <p>Layout under {@code <db>/mithril}: {@code ledger/} ({@link FileBeaconLedger}), {@code policy/}
 * ({@link EntityPolicy}), {@code ctx-ranges.*} ({@link TxRangeRootStoreFile}), {@code
 * cdb-digests.bin*} ({@link FileImmutableDigestCache}) — or, on a node with a bootstrapped {@code
 * CardanoDatabase} frontier, {@code cdb-frontier.bin} + {@code cdb-frontier.ckpt} ({@link
 * CardanoDatabaseFrontier}) instead of {@code cdb-digests.bin*}.
 */
final class MithrilEntityWiring {

  private static final System.Logger LOG = System.getLogger(MithrilEntityWiring.class.getName());

  /** Windows the range appender may take per run (15 block decodes each). */
  static final int APPENDER_WINDOWS_PER_RUN = 8;

  /** Chunks the digest extender may append per run (the 1..2 the maintainer allows). */
  static final int EXTENDER_CHUNKS_PER_RUN = 2;

  private MithrilEntityWiring() {}

  /** The node's parts the entities read; the nullable ones are only needed by some entities. */
  record Inputs(
      MithrilEntityFlags flags,
      SignerAggregatorClient aggregator,
      MithrilChainObserver observer,
      MithrilSignerKeyCustody custody,
      MithrilSignerLoop.SignerContext context,
      LotteryParamsSource lottery,
      LongPredicate registeredAtRecordingEpoch,
      ChainDb chainDb,
      LedgerReadGate ledgerGate,
      ImmutableDb immutableDb,
      ImmutableChunkInfo chunkInfo,
      long networkMagic,
      Path mithrilDir,
      boolean requireEntityAdvertised,
      MithrilMode mode) {}

  /** Whether {@code flags} ask for anything beyond today's MSD-only behaviour. */
  static boolean wanted(MithrilEntityFlags flags) {
    return flags.csd() != Mode.OFF
        || flags.cdb() != Mode.OFF
        || flags.ctx() != Mode.OFF
        || flags.msd() == Mode.SHADOW;
  }

  static Optional<MithrilEntityRuntime> build(Inputs in) {
    return build(in, System::getProperty);
  }

  /** {@link #build(Inputs)} with an injectable property lookup (the one-shot re-enable flags). */
  static Optional<MithrilEntityRuntime> build(Inputs in, Function<String, String> properties) {
    MithrilEntityFlags flags = in.flags();
    if (!wanted(flags)) {
      return Optional.empty();
    }
    List<AutoCloseable> closers = new ArrayList<>();
    try {
      Path dir = in.mithrilDir();
      MithrilMetrics metrics = new MithrilMetrics();
      BeaconLedger ledger = new FileBeaconLedger(dir.resolve("ledger"));
      EntityPolicy policy = new EntityPolicy(ledger, dir.resolve("policy"));
      reenableRequested(policy, properties);
      Map<SignedEntityKind, EntityMessageBuilder> builders = new EnumMap<>(SignedEntityKind.class);
      LongPredicate csdGuard = epoch -> true;
      SettledRangeAppender appender = null;
      CdbCacheExtender extender = null;
      int magic = (int) in.networkMagic();

      if (flags.csd() != Mode.OFF) {
        if (in.ledgerGate() == null || in.chainDb() == null) {
          notWired(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, "no ledger gate / chain db given");
        } else {
          builders.put(
              SignedEntityKind.CARDANO_STAKE_DISTRIBUTION,
              new CsdMessageBuilder(CsdStakeSource.ofLedger(in.ledgerGate(), metrics)));
          csdGuard =
              new CsdBoundaryGuard(
                  in.chainDb(),
                  EpochSchedule.forMagic(in.networkMagic()),
                  CsdBoundaryGuard.minBlocksFromProperty(
                      System.getProperty(CsdBoundaryGuard.MIN_BLOCKS_PROPERTY)));
        }
      }
      if (flags.cdb() != Mode.OFF) {
        if (in.immutableDb() == null) {
          notWired(SignedEntityKind.CARDANO_DATABASE, "no immutable db given");
        } else {
          try {
            List<AutoCloseable> opened = new ArrayList<>();
            closers.add(() -> closeAll(opened));
            boolean frontier = CardanoDatabaseFrontier.exists(dir);
            if (!frontier && in.mode() == MithrilMode.ADDITIVE) {
              throw new java.io.IOException(
                  "no certified CardanoDatabase frontier at "
                      + dir
                      + " ("
                      + CardanoDatabaseFrontier.dataFile(dir)
                      + " missing) — an additive node signs off a frontier bootstrapped from"
                      + " certified per-chunk digests at K, never from an empty cache");
            }
            if (frontier) {
              LOG.log(
                  Level.INFO,
                  () ->
                      "mithril: CardanoDatabase uses the certified frontier at "
                          + dir
                          + " (additive chaining off its base peaks)");
            }
            extender =
                new CdbCacheExtender(
                    in.immutableDb(),
                    new IncrementalTrioDigester(in.chunkInfo()),
                    () -> {
                      ImmutableDigestCache c =
                          frontier
                              ? CardanoDatabaseFrontier.open(dir, magic)
                              : FileImmutableDigestCache.open(dir, magic);
                      opened.add((AutoCloseable) c);
                      return c;
                    },
                    EXTENDER_CHUNKS_PER_RUN);
            builders.put(SignedEntityKind.CARDANO_DATABASE, new CdbMessageBuilder(extender));
          } catch (java.io.IOException | RuntimeException e) {
            extender = null;
            notWired(SignedEntityKind.CARDANO_DATABASE, e.toString());
          }
        }
      }
      if (flags.ctx() != Mode.OFF) {
        if (in.chainDb() == null || in.immutableDb() == null) {
          notWired(
              SignedEntityKind.CARDANO_TRANSACTIONS,
              in.chainDb() == null ? "no chain db given" : "no immutable db given");
        } else {
          try {
            TxRangeRootStore store = openCtxStore(dir, magic, in.mode());
            if (store instanceof AutoCloseable c) {
              closers.add(c);
            }
            builders.put(
                SignedEntityKind.CARDANO_TRANSACTIONS,
                new CtxMessageBuilder(in.chainDb(), store, in.aggregator()));
            appender =
                new SettledRangeAppender(
                    store,
                    SettledRangeAppender.SettledBlocks.of(in.immutableDb()),
                    APPENDER_WINDOWS_PER_RUN);
          } catch (java.io.IOException | RuntimeException e) {
            appender = null;
            notWired(SignedEntityKind.CARDANO_TRANSACTIONS, e.toString());
          }
        }
      }
      ChainDb chainDb = in.chainDb();
      AutoCloseable resources = () -> closeAll(closers);
      return Optional.of(
          new MithrilEntityRuntime(
              new MithrilEntityRuntime.Wiring(
                  flags,
                  builders,
                  ledger,
                  policy,
                  metrics,
                  in.observer(),
                  in.aggregator(),
                  in.custody(),
                  in.context(),
                  in.lottery(),
                  in.registeredAtRecordingEpoch(),
                  () -> chainDb == null ? -1L : chainDb.tip().map(StoredBlock::blockNo).orElse(-1L),
                  csdGuard,
                  in.requireEntityAdvertised(),
                  appender,
                  extender,
                  builders.containsKey(SignedEntityKind.CARDANO_TRANSACTIONS) ? chainDb : null,
                  resources,
                  false,
                  System::nanoTime,
                  dir.resolve("held"),
                  System::currentTimeMillis)));
    } catch (RuntimeException e) {
      closeAll(closers);
      LOG.log(
          Level.ERROR,
          "mithril: the new entities could NOT be wired (MithrilStakeDistribution and the node are"
              + " unaffected)",
          e);
      return Optional.empty();
    }
  }

  /**
   * The operator's one-shot {@code cardano.bean.mithril.<entity>.reenable=true}: clears that
   * entity's persisted disable, whatever its origin, and says so at WARNING with the previous
   * origin and reason. Without the property a disable stays across restarts. MSD is never touched.
   */
  private static void reenableRequested(EntityPolicy policy, Function<String, String> properties) {
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      if (!MithrilEntityFlags.reenableRequested(properties, kind)) {
        continue;
      }
      String property = MithrilEntityFlags.reenablePropertyName(kind);
      Optional<String> previous = policy.reenableAtBoot(kind);
      LOG.log(
          Level.WARNING,
          () ->
              "mithril: "
                  + property
                  + "=true: "
                  + kind.wireTag()
                  + previous.map(p -> " " + p + " -- cleared").orElse(" was not disabled")
                  + "; remove the property after this boot so a later fault is not cleared again");
    }
  }

  /**
   * The {@code CardanoTransactions} store for this boot ({@code
   * lode/plan/2026-12-05-mithril-additive-signing.md} §3.2): a bootstrapped {@link
   * CardanoTransactionsFrontier} whenever one is available (both {@link MithrilMode#FULL} and
   * {@link MithrilMode#ADDITIVE} reuse it — the MMR append is identical either way); otherwise, in
   * {@code full} (or with no mode, the pre-mode behaviour), the from-genesis {@link
   * TxRangeRootStoreFile}. In {@code additive} with no frontier there is nothing to append to — a
   * pruned node holds no genesis history and must not silently sign a partial tree — so the
   * caller reports the entity UNAVAILABLE instead of opening an empty store.
   */
  private static TxRangeRootStore openCtxStore(Path dir, int magic, MithrilMode mode)
      throws java.io.IOException {
    if (CardanoTransactionsFrontier.exists(dir)) {
      return CardanoTransactionsFrontier.open(dir, magic);
    }
    // An explicit ctx=sign under any mode still gets the from-genesis store (the operator asked
    // for it); only additive refuses, because its whole point is frontier-chaining and an empty
    // from-zero store on a pruned node would silently sign a partial tree.
    if (mode == MithrilMode.ADDITIVE) {
      throw new java.io.IOException(
        "no certified CardanoTransactions frontier at "
            + dir
            + " ("
            + CardanoTransactionsFrontier.dataFile(dir)
            + " missing) — an additive node signs off a frontier bootstrapped from certified"
            + " block-range roots at B0, never from an empty store");
    }
    return TxRangeRootStoreFile.open(dir, magic);
  }

  private static void notWired(SignedEntityKind kind, String why) {
    LOG.log(
        Level.ERROR,
        () ->
            "mithril: "
                + kind.wireTag()
                + " is switched on but could NOT be wired ("
                + why
                + ") — it will report UNAVAILABLE; MithrilStakeDistribution and the node are"
                + " unaffected");
  }

  private static void closeAll(List<? extends AutoCloseable> closers) {
    for (AutoCloseable c : closers) {
      try {
        c.close();
      } catch (Exception e) {
        LOG.log(Level.WARNING, "mithril: closing an entity store failed: " + e);
      }
    }
  }
}
