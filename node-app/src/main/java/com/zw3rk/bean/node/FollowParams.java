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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.LeiosHeaderFormatDetector;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.leios.LeiosFollowSink;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Immutable parameter bundle for {@link NodeFollower#follow(FollowParams)} — the single-peer
 * ({@code --target} / fallback) durable follow.
 *
 * <p><b>REUSE-1 step (3)</b> (2026-07-13 deep review §G): this record replaces {@link
 * NodeFollower}'s telescoping {@code follow(...)} overloads, whose sole purpose was to fill
 * trailing optional arguments with {@code null} defaults. Each optional seam here defaults to
 * {@link Optional#empty()}, which the follow loop unwraps with {@code orElse(null)} —
 * <b>byte-identical</b> to the old overloads' {@code null} defaults. This is a behaviour-preserving
 * parameter-object refactor only; it does <b>not</b> touch the follow loop, nor perform the
 * owner-gated {@code ChainDbFollowSink} migration (review step (2), behind the synthetic-soak
 * gate).
 *
 * <p>The six connection parameters ({@code host} … {@code reconnectBackoffMillis}) are required;
 * the eleven feature seams ({@code mempool} … {@code leiosHeaderDetector}) are optional and absent
 * by default. Construct with {@link #builder}; each {@code withX} accepts the raw (possibly-{@code
 * null}) value and wraps it with {@link Optional#ofNullable}, so a migrated call site is a
 * mechanical positional&rarr;named substitution of the old overload arguments.
 *
 * @param host upstream host to dial
 * @param port upstream port
 * @param networkMagic network magic for the handshake
 * @param chainDb the durable chain store to resume from and persist into
 * @param running liveness gate; the follow returns once this goes {@code false}
 * @param reconnectBackoffMillis backoff between reconnect attempts on a transient failure
 * @param mempool mempool diffused over the outbound duplex ({@code empty} ⇒ none)
 * @param fallbackStart start point when the store has no tip to resume from ({@code empty} ⇒ none)
 * @param ledger phase-1 {@link BlockSink} applied per adopted block ({@code empty} ⇒ none)
 * @param blockValidator CONS-2 phase-1 monitor ({@code empty} ⇒ none)
 * @param headerMonitor CONS-1 Praos header monitor ({@code empty} ⇒ none)
 * @param leiosSink M8.1 Leios consumer sink ({@code empty} ⇒ no Leios consume)
 * @param leiosStore M9 Leios producer store ({@code empty} ⇒ no Leios serve)
 * @param demoLeiosStore #116 demo-wire store ({@code empty} ⇒ none; never opened on this bearer,
 *     #165)
 * @param forgeAdoption #114 per-forge network-adoption observer ({@code empty} ⇒ none)
 * @param sharedForkReorg #171 reorg engine shared with the producer ({@code empty} ⇒ own private
 *     strict-Praos instance)
 * @param forkValidationWindow H-01 exact candidate validation state ({@code empty} ⇒ legacy callers
 *     without validation wiring)
 * @param leiosHeaderDetector #168 (LX2) canonical-adopt header-format observer ({@code empty} ⇒
 *     none)
 * @param closurePrefetcher WS97: told about an EB announcement the instant its ChainSync header is
 *     decoded — the earliest safe point, well before the announcing RB's body is even fetched
 *     ({@code empty} ⇒ no header-time prefetch trigger; the apply-time trigger inside {@link
 *     EbFoldingBlockSink}'s fold is unaffected either way)
 * @param dumpDir directory a corrupt-block dump is written under (CLEAN-3); defaults to {@code
 *     Path.of("db")} — the historical cwd-relative behaviour — so an un-migrated caller is
 *     byte-identical
 * @param forensicsRef WS64 item 4: published with the follow's {@link RejectedBlockForensics} once
 *     {@link NodeFollower#follow} builds one, so {@code ServeStage}'s {@code /metrics} supplier can
 *     read its per-cause rejection counters (empty ⇒ the caller does not want it published, e.g. a
 *     test)
 */
public record FollowParams(
    String host,
    int port,
    long networkMagic,
    ChainDb chainDb,
    BooleanSupplier running,
    long reconnectBackoffMillis,
    Optional<Mempool> mempool,
    Optional<Point> fallbackStart,
    Optional<BlockSink> ledger,
    Optional<BlockValidator> blockValidator,
    Optional<HeaderMonitor> headerMonitor,
    Optional<LeiosFollowSink> leiosSink,
    Optional<LeiosProducerStore> leiosStore,
    Optional<LeiosRelayStore> demoLeiosStore,
    Optional<ForgeAdoptionTracker> forgeAdoption,
    Optional<SinglePeerForkReorg> sharedForkReorg,
    Optional<SinglePeerValidationWindow> forkValidationWindow,
    Optional<LeiosHeaderFormatDetector> leiosHeaderDetector,
    Optional<EbFoldingBlockSink.ClosurePrefetcher> closurePrefetcher,
    Path dumpDir,
    Optional<java.util.concurrent.atomic.AtomicReference<RejectedBlockForensics>> forensicsRef,
    WireGeneration demoWire,
    java.util.function.LongUnaryOperator maxEbTxBytesAt) {

  /** The required references and every {@link Optional} container must be non-null. */
  public FollowParams {
    Objects.requireNonNull(host, "host");
    Objects.requireNonNull(chainDb, "chainDb");
    Objects.requireNonNull(running, "running");
    Objects.requireNonNull(mempool, "mempool");
    Objects.requireNonNull(fallbackStart, "fallbackStart");
    Objects.requireNonNull(ledger, "ledger");
    Objects.requireNonNull(blockValidator, "blockValidator");
    Objects.requireNonNull(headerMonitor, "headerMonitor");
    Objects.requireNonNull(leiosSink, "leiosSink");
    Objects.requireNonNull(leiosStore, "leiosStore");
    Objects.requireNonNull(demoLeiosStore, "demoLeiosStore");
    Objects.requireNonNull(forgeAdoption, "forgeAdoption");
    Objects.requireNonNull(sharedForkReorg, "sharedForkReorg");
    Objects.requireNonNull(forkValidationWindow, "forkValidationWindow");
    Objects.requireNonNull(leiosHeaderDetector, "leiosHeaderDetector");
    Objects.requireNonNull(closurePrefetcher, "closurePrefetcher");
    Objects.requireNonNull(dumpDir, "dumpDir");
    Objects.requireNonNull(forensicsRef, "forensicsRef");
    Objects.requireNonNull(demoWire, "demoWire");
    // maxEbTxBytesAt is null on the W36 wire: the follower does not apply the later closure bound.
  }

  /**
   * Start a builder for a follow of {@code host:port} on {@code networkMagic}, persisting into
   * {@code chainDb}, running while {@code running} holds, reconnecting after {@code
   * reconnectBackoffMillis} ms. Every optional seam defaults to absent — i.e. the old minimal
   * nine-argument overload.
   */
  public static Builder builder(
      String host,
      int port,
      long networkMagic,
      ChainDb chainDb,
      BooleanSupplier running,
      long reconnectBackoffMillis) {
    return new Builder(host, port, networkMagic, chainDb, running, reconnectBackoffMillis);
  }

  /**
   * Fluent builder. Each {@code withX} wraps its argument with {@link Optional#ofNullable}, so
   * passing {@code null} reproduces exactly the corresponding old overload's {@code null} default.
   */
  public static final class Builder {
    private final String host;
    private final int port;
    private final long networkMagic;
    private final ChainDb chainDb;
    private final BooleanSupplier running;
    private final long reconnectBackoffMillis;
    private Optional<Mempool> mempool = Optional.empty();
    private Optional<Point> fallbackStart = Optional.empty();
    private Optional<BlockSink> ledger = Optional.empty();
    private Optional<BlockValidator> blockValidator = Optional.empty();
    private Optional<HeaderMonitor> headerMonitor = Optional.empty();
    private Optional<LeiosFollowSink> leiosSink = Optional.empty();
    private Optional<LeiosProducerStore> leiosStore = Optional.empty();
    private Optional<LeiosRelayStore> demoLeiosStore = Optional.empty();
    private Optional<ForgeAdoptionTracker> forgeAdoption = Optional.empty();
    private Optional<SinglePeerForkReorg> sharedForkReorg = Optional.empty();
    private Optional<SinglePeerValidationWindow> forkValidationWindow = Optional.empty();
    private Optional<LeiosHeaderFormatDetector> leiosHeaderDetector = Optional.empty();
    private Optional<EbFoldingBlockSink.ClosurePrefetcher> closurePrefetcher = Optional.empty();
    private Path dumpDir = Path.of("db");
    private Optional<java.util.concurrent.atomic.AtomicReference<RejectedBlockForensics>>
        forensicsRef = Optional.empty();
    private WireGeneration demoWire = WireGeneration.W36;
    private java.util.function.LongUnaryOperator maxEbTxBytesAt;

    private Builder(
        String host,
        int port,
        long networkMagic,
        ChainDb chainDb,
        BooleanSupplier running,
        long reconnectBackoffMillis) {
      this.host = host;
      this.port = port;
      this.networkMagic = networkMagic;
      this.chainDb = chainDb;
      this.running = running;
      this.reconnectBackoffMillis = reconnectBackoffMillis;
    }

    public Builder withMempool(Mempool mempool) {
      this.mempool = Optional.ofNullable(mempool);
      return this;
    }

    public Builder withFallbackStart(Point fallbackStart) {
      this.fallbackStart = Optional.ofNullable(fallbackStart);
      return this;
    }

    public Builder withLedger(BlockSink ledger) {
      this.ledger = Optional.ofNullable(ledger);
      return this;
    }

    public Builder withBlockValidator(BlockValidator blockValidator) {
      this.blockValidator = Optional.ofNullable(blockValidator);
      return this;
    }

    public Builder withHeaderMonitor(HeaderMonitor headerMonitor) {
      this.headerMonitor = Optional.ofNullable(headerMonitor);
      return this;
    }

    public Builder withLeiosSink(LeiosFollowSink leiosSink) {
      this.leiosSink = Optional.ofNullable(leiosSink);
      return this;
    }

    public Builder withLeiosStore(LeiosProducerStore leiosStore) {
      this.leiosStore = Optional.ofNullable(leiosStore);
      return this;
    }

    public Builder withDemoLeiosStore(LeiosRelayStore demoLeiosStore) {
      this.demoLeiosStore = Optional.ofNullable(demoLeiosStore);
      return this;
    }

    public Builder withForgeAdoption(ForgeAdoptionTracker forgeAdoption) {
      this.forgeAdoption = Optional.ofNullable(forgeAdoption);
      return this;
    }

    public Builder withSharedForkReorg(SinglePeerForkReorg sharedForkReorg) {
      this.sharedForkReorg = Optional.ofNullable(sharedForkReorg);
      return this;
    }

    public Builder withForkValidationWindow(SinglePeerValidationWindow forkValidationWindow) {
      this.forkValidationWindow = Optional.ofNullable(forkValidationWindow);
      return this;
    }

    public Builder withLeiosHeaderDetector(LeiosHeaderFormatDetector leiosHeaderDetector) {
      this.leiosHeaderDetector = Optional.ofNullable(leiosHeaderDetector);
      return this;
    }

    /**
     * WS97: schedule a closure prefetch the instant an EB announcement is decoded from a ChainSync
     * header — before the announcing RB's body is even fetched. {@code null} (never called) leaves
     * this header-time trigger off; the apply-time trigger inside {@code EbFoldingBlockSink}'s fold
     * runs regardless.
     */
    public Builder withClosurePrefetcher(EbFoldingBlockSink.ClosurePrefetcher closurePrefetcher) {
      this.closurePrefetcher = Optional.ofNullable(closurePrefetcher);
      return this;
    }

    /**
     * CLEAN-3: directory a corrupt-block dump is written under. Defaults to {@code Path.of("db")}
     * (the historical cwd-relative behaviour) when never called.
     */
    public Builder withDumpDir(Path dumpDir) {
      this.dumpDir = dumpDir == null ? Path.of("db") : dumpDir; // AD9: null means the default
      return this;
    }

    /**
     * WS64 item 4: publish the follow's {@link RejectedBlockForensics} here once built, so {@code
     * ServeStage}'s {@code /metrics} supplier can read its per-cause rejection counters. {@code
     * null} (never called) leaves it unpublished — a test or tool that does not run a live {@code
     * /metrics} server.
     */
    public Builder withForensicsRef(
        java.util.concurrent.atomic.AtomicReference<RejectedBlockForensics> forensicsRef) {
      this.forensicsRef = Optional.ofNullable(forensicsRef);
      return this;
    }

    /**
     * The demo LeiosNotify / LeiosFetch generation this follow speaks when the demo wire is opened
     * on the bearer. Defaults to {@link WireGeneration#W36}, the generation every caller spoke
     * before the armed generation was threaded through.
     */
    public Builder withDemoWire(WireGeneration demoWire) {
      this.demoWire = demoWire == null ? WireGeneration.W36 : demoWire;
      return this;
    }

    /**
     * {@code maxEndorserBlockTxsSize} at an EB's slot, for a demo wire past W36. Null (the default)
     * is the W36 follower: no closure bound is applied.
     */
    public Builder withMaxEbTxBytesAt(java.util.function.LongUnaryOperator maxEbTxBytesAt) {
      this.maxEbTxBytesAt = maxEbTxBytesAt;
      return this;
    }

    public FollowParams build() {
      return new FollowParams(
          host,
          port,
          networkMagic,
          chainDb,
          running,
          reconnectBackoffMillis,
          mempool,
          fallbackStart,
          ledger,
          blockValidator,
          headerMonitor,
          leiosSink,
          leiosStore,
          demoLeiosStore,
          forgeAdoption,
          sharedForkReorg,
          forkValidationWindow,
          leiosHeaderDetector,
          closurePrefetcher,
          dumpDir,
          forensicsRef,
          demoWire,
          maxEbTxBytesAt);
    }
  }
}
