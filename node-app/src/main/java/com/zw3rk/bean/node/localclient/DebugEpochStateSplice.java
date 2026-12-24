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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.FutureStakePool;
import com.zw3rk.bean.ledger.conway.GenesisDelegations;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.MemPackTxOutPacker;
import com.zw3rk.bean.ledger.conway.NonMyopicLikelihoods;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RatifyRules;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.node.CommitteeMembership;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.CommitteeAuth;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.CommitteeStateView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.ConstitutionView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.DRepStateView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.FuturePoolRowView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.FuturePParamsView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.GovActionIdView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.GovRelationView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.PoolRowView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.StakePoolSnapShotView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.StakeWithDelegationView;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * DEBUG-EPOCHSTATE (tag 8) assembly: {@code query leadership-schedule --next} reads the whole
 * epoch state through this splice.
 *
 * <p>The section encoders ({@link DebugEpochStateEncoder}) and the TxOut MemPack packer ({@code
 * MemPackTxOutPacker}) carry the wire shapes; this class binds every section from held state and
 * refuses — fail-closed, naming the first missing or underivable input — rather than fabricate.
 *
 * <p><b>Servability rule.</b> The splice serves only while the tip is in the snapshot's epoch:
 * every boundary-frozen section (snapshots, future pparams, the pulsing snapshot, the ratify
 * state, the proposal roots) is then the snapshot's value verbatim, and the live sections
 * (accounts, pools, committee auths, UTxO, votes) are read under one ledger-gate hold. Past the
 * snapshot's epoch the pulser would have to be re-run (reward-pulser state bean does not hold),
 * so the query refuses.
 *
 * <p>Within the snapshot's epoch a proposal tabled after the snapshot also refuses: new tabled
 * proposals rewrite the proposal-roots forest, which bean does not retain. Votes alone never
 * refuse — the served items are re-serialised from the held procedure plus the live votes.
 */
public final class DebugEpochStateSplice {

  private DebugEpochStateSplice() {}

  /** Fail-closed refusal: names the first missing or underivable input. */
  public static final class Unservable extends RuntimeException {
    public Unservable(String reason) {
      super("DebugEpochState not servable: " + reason);
    }
  }

  /** One snapshot's inputs: the active stake, the pool rows, and the full delegation map. */
  public record SnapInput(
      Map<Credential, StakeWithDelegationView> active,
      Map<byte[], StakePoolSnapShotView> pools,
      Map<Credential, byte[]> delegations) {}

  /**
   * Every section input, gathered under one ledger-gate hold (live parts) plus snapshot decodes
   * (frozen parts). UTxO entries stream separately through {@link #assemble} (bounded heap).
   */
  public record Inputs(
      long epochNo,
      boolean dijkstra,
      int networkId,
      long treasury,
      long reserves,
      Map<Credential, DebugEpochStateEncoder.AccountView> accounts,
      Map<String, GenesisDelegations.Delegate> genDelegs,
      Map<Credential, DRepStateView> dreps,
      Map<Credential, CommitteeAuth> committee,
      long dormantEpochs,
      Map<byte[], PoolRowView> pools,
      Map<byte[], FuturePoolRowView> future,
      Map<byte[], Long> retiring,
      Map<byte[], Long> deposits,
      SnapInput mark,
      SnapInput set,
      SnapInput go,
      long snapshotFee,
      CommitteeStateView committeeOrNull,
      ConstitutionView constitution,
      byte[] curPParams,
      byte[] prevPParams,
      Map<Credential, Long> withdrawals,
      GovRelationView prevGovActionIds,
      GovRelationView proposalRoots,
      List<byte[]> govProposals,
      FuturePParamsView futureParams,
      List<byte[]> pulsingProposals,
      Map<DelegationCerts.DRep, Long> drepDistr,
      Map<Credential, DRepStateView> pulsingDrepState,
      Map<byte[], Long> poolDistr,
      byte[] ratifyEnactState,
      List<byte[]> ratifyEnacted,
      List<GovActionIdView> ratifyExpired,
      boolean ratifyDelayed,
      Map<byte[], List<Float>> likelihoods,
      long rewardPot,
      long deposited,
      long fees,
      long donation,
      Map<Credential, Long> instantStake,
      DijkstraSnapshotsView dijkstraView) {}

  /**
   * The Dijkstra snapshot-wrapper inputs: the mark's size and age bound plus the set's seats.
   * Null on Conway (bare {@code SnapShot} items). The sizes are schedule reads, not live
   * pparams: the mark froze after enactment at the epoch's start boundary, so the in-force size
   * then is the schedule's serve-epoch entry, and the set's memoized committee was seated with
   * the captured (serve-epoch − 1) size.
   */
  public record DijkstraSnapshotsView(
      long markSize, long maxKeyAge, List<DebugEpochStateEncoder.LeiosSeatView> setSeats) {}

  /** Refuse with the missing source named. */
  private static <T> T required(T value, String name) {
    if (value == null) {
      throw new Unservable(name + " is not bound");
    }
    return value;
  }

  /**
   * Serve tag 8 at the tip: gather every section input, stream the UTxO, and GetCBOR-wrap the
   * epoch state. Throws {@link Unservable} (the dispatcher's empty answer) when any input is
   * missing or underivable.
   *
   * @param tipSlot the acquire point's slot (must lie in the snapshot's epoch)
   * @param dijkstra the negotiated era's row width (Conway 9-field vs Dijkstra 10-field params)
   */
  public static byte[] serve(SnapshotNodeQueryState state, long tipSlot, boolean dijkstra) {
    DebugEpochStateTimings.Sample timings = DebugEpochStateTimings.start("serve");
    Inputs in = gather(state, tipSlot, dijkstra);
    timings.gathered();
    SnapshotUtxoView utxo = required(state.tag8Utxo(), "live UTxO view");
    byte[] epochState = assemble(in, utxo, maxUtxoSectionBytes());
    timings.scanned(-1);
    byte[] out = StakingQueryCodec.wrapCbor(epochState);
    timings.finish(epochState.length);
    return out;
  }

  /**
   * Serve tag 8 with bounded heap: the UTxO map entries stream from the LSM scan into a spool
   * file (one entry resident at a time), then the whole reply — the in-memory prefix, the spool
   * file, the in-memory suffix — is emitted to {@code out} in wire order. The bytes are identical
   * to {@link #serve}: the same section encoders run in the same order; only the staging of the
   * entry bytes differs (file instead of a growable array).
   *
   * <p>The 256 MiB {@link #maxUtxoSectionBytes()} cap stays on the materialised path. The
   * streamed path is guarded by {@link #maxStreamedUtxoSectionBytes()} instead: the spool aborts
   * past it, and the total is re-checked before anything is emitted.
   *
   * @param clientOpen aborts the scan when the N2C client is gone (a dead client must not hold
   *     the single-flight slot through a GB scan); null means open
   */
  public static void serveStreamed(
      SnapshotNodeQueryState state,
      long tipSlot,
      boolean dijkstra,
      OutputStream out,
      java.util.function.BooleanSupplier clientOpen) {
    DebugEpochStateTimings.Sample timings = DebugEpochStateTimings.start("serveStreamed");
    Inputs in = gather(state, tipSlot, dijkstra);
    timings.gathered();
    SnapshotUtxoView utxo = required(state.tag8Utxo(), "live UTxO view");
    emitStreamed(in, utxo, out, maxStreamedUtxoSectionBytes(), clientOpen, timings);
  }

  /**
   * The gathered-inputs half of {@link #serveStreamed} (package-visible for the equivalence
   * tests, which drive it with synthetic inputs): spool the entries, split the small sections,
   * and emit the whole reply in wire order. The only untested glue above is gather-then-delegate.
   */
  static void emitStreamed(
      Inputs in,
      SnapshotUtxoView utxo,
      OutputStream out,
      long cap,
      java.util.function.BooleanSupplier clientOpen,
      DebugEpochStateTimings.Sample timings) {
    Spool spool = spoolUtxoEntries(utxo, in.networkId(), cap, clientOpen);
    try {
      timings.scanned(spool.entries());
      PrefixSuffix parts = splitPrefixSuffix(in, spool.entries());
      long total;
      try {
        total =
            Math.addExact(
                Math.addExact(parts.prefix().length, spool.bytes()), parts.suffix().length);
      } catch (ArithmeticException overflow) {
        throw new Unservable(
            "UTxO section exceeds " + cap + " bytes after " + spool.entries() + " entries");
      }
      if (total > cap) {
        throw new Unservable(
            "UTxO section exceeds " + cap + " bytes after " + spool.entries() + " entries");
      }
      try {
        // The MsgResult framing ([4, result], verbatim item — cf. LocalStateQuery.result),
        // then the QueryIfCurrent-success envelope ([result], array(1) — stock golden
        // Result_Conway_EpochNo is 810a), then the tag-24 wrap header: the epoch-state bytes
        // follow as prefix + spool + suffix. Omitting the 0x81 makes a stock cardano-cli fail
        // the whole reply with DeserialiseFailure "expected list len" on the tag.
        out.write(0x82);
        out.write(0x04);
        out.write(0x81);
        out.write(new CborWriter().writeTag(24).writeByteStringHeader(total).toByteArray());
      } catch (IOException e) {
        throw new Unservable("tag-8 emit failed: " + e.getMessage());
      }
      emitAll(out, parts.prefix(), spool.file(), parts.suffix());
      timings.finish(total);
    } finally {
      deleteQuietly(spool.file());
    }
  }

  /**
   * The staged UTxO map-entry bytes: the spool file plus the entry count and payload length the
   * map header and the section cap need.
   */
  record Spool(Path file, long entries, long bytes) {}

  /** The epoch-state bytes around the staged entries, in wire order. */
  record PrefixSuffix(byte[] prefix, byte[] suffix) {}

  /**
   * The streamed-path section cap: the 256 MiB materialised ceiling does not apply here (nothing
   * materialises), but the path is still fail-closed — the spool and the total refuse past this
   * bound. Override with {@code -Dcardano.bean.n2c.maxStreamedDebugEpochStateBytes}.
   */
  static long maxStreamedUtxoSectionBytes() {
    Long configured = Long.getLong("cardano.bean.n2c.maxStreamedDebugEpochStateBytes");
    if (configured != null) {
      return Math.clamp(configured, 1L, Long.MAX_VALUE);
    }
    return 8L * 1024 * 1024 * 1024;
  }

  /**
   * Where the streamed tag-8 UTxO scan spools: {@code -Dcardano.bean.tag8.spoolDir=<dir>}, or the
   * JVM temp dir when unset/blank. The spool holds the whole packed UTxO (GB-scale on mainnet),
   * so point it at a volume with room — never at a small or memory-backed tmp. The directory must
   * exist and be writable, or the scan refuses instead of spooling somewhere surprising.
   */
  static final String SPOOL_DIR_PROPERTY = "cardano.bean.tag8.spoolDir";

  static Path tag8SpoolDir() {
    String dir = System.getProperty(SPOOL_DIR_PROPERTY, "");
    if (dir == null || dir.isBlank()) {
      return Path.of(System.getProperty("java.io.tmpdir"));
    }
    return Path.of(dir);
  }

  /**
   * Scan the UTxO entries into a spool file, one entry resident at a time: each entry is packed
   * exactly as {@link #encodeUtxoStreamed} packs it (same validation, same TxIn order, same
   * forge yield every {@link #UTXO_SCAN_YIELD_EVERY} entries) and framed as the two byte
   * strings {@link DebugEpochStateEncoder#writeUtxoEntry} writes. Aborts fail-closed past {@code
   * maxSectionBytes}, or when {@code clientOpen} reports the client gone.
   */
  static Spool spoolUtxoEntries(
      SnapshotUtxoView utxo,
      int networkId,
      long maxSectionBytes,
      java.util.function.BooleanSupplier clientOpen) {
    Path tmp;
    try {
      tmp = Files.createTempFile(tag8SpoolDir(), "bean-tag8-utxo-", ".cbor");
    } catch (IOException e) {
      throw new Unservable("tag-8 UTxO spool failed: " + e.getMessage());
    }
    boolean done = false;
    try (OutputStream f = Files.newOutputStream(tmp, StandardOpenOption.WRITE)) {
      long[] count = {0};
      long[] bytes = {0};
      try {
        utxo.scanLiveEntries(
            (txId, ix, conwayTxOutCbor) -> {
              PackedEntry e = packEntry(txId, ix, conwayTxOutCbor, networkId);
              byte[] framed =
                  new CborWriter(e.key().length + e.value().length + 20)
                      .writeBytes(e.key())
                      .writeBytes(e.value())
                      .toByteArray();
              try {
                f.write(framed);
              } catch (IOException ex) {
                throw new UncheckedIOException(ex);
              }
              count[0]++;
              bytes[0] += framed.length;
              if ((count[0] & (UTXO_SCAN_YIELD_EVERY - 1)) == 0) {
                Thread.yield();
                if (clientOpen != null && !clientOpen.getAsBoolean()) {
                  throw new Unservable("tag 8 client disconnected during the UTxO scan");
                }
              }
              if (bytes[0] > maxSectionBytes) {
                throw new Unservable(
                    "UTxO section exceeds " + maxSectionBytes + " bytes after " + count[0]
                        + " entries");
              }
            });
      } catch (UncheckedIOException e) {
        throw new Unservable("tag-8 UTxO spool failed: " + e.getCause().getMessage());
      } catch (Unservable e) {
        throw e;
      } catch (RuntimeException e) {
        throw new Unservable("UTxO scan failed: " + e.getMessage());
      }
      done = true;
      return new Spool(tmp, count[0], bytes[0]);
    } catch (IOException e) {
      throw new Unservable("tag-8 UTxO spool failed: " + e.getMessage());
    } finally {
      if (!done) {
        deleteQuietly(tmp);
      }
    }
  }

  /** One packed UTxO entry: the MemPack key and value {@code writeUtxoEntry} frames. */
  record PackedEntry(byte[] key, byte[] value) {}

  /**
   * Pack one scan entry exactly as {@link #encodeUtxoStreamed} does (same validation, same
   * packers). Kept side by side with that loop so the materialised path stays untouched; the
   * streamed-equivalence tests pin them byte-equal.
   */
  static PackedEntry packEntry(byte[] txId, long ix, byte[] conwayTxOutCbor, int networkId) {
    if (txId == null || txId.length != 32) {
      throw new Unservable("UTxO key is not a 32-byte transaction id");
    }
    if (ix < 0 || ix > 0xFFFF) {
      throw new Unservable("UTxO index does not fit a Word16: " + ix);
    }
    byte[] packedKey;
    try {
      packedKey =
          DebugEpochStateEncoder.packTxIn(new DebugEpochStateEncoder.TxInView(txId, (int) ix));
    } catch (RuntimeException e) {
      throw new Unservable("UTxO key is not packable: " + e.getMessage());
    }
    byte[] packedValue;
    try {
      UtxoEntry entry = ConwayTx.decodeTxOutEntry(conwayTxOutCbor);
      packedValue = MemPackTxOutPacker.pack(entry, networkId);
    } catch (RuntimeException e) {
      throw new Unservable(
          "UTxO entry "
              + HexFormat.of().formatHex(txId)
              + "#"
              + ix
              + " is not packable: "
              + e.getMessage());
    }
    return new PackedEntry(packedKey, packedValue);
  }

  /**
   * The small sections around the staged entries: the prefix runs from the epoch-state head
   * through the UTxO map header, the suffix from the map break through the epoch-state tail.
   * The same encoders {@link #assemble} uses, in the same order — so prefix + entries + suffix
   * is {@link #assemble}'s epoch state byte for byte.
   */
  static PrefixSuffix splitPrefixSuffix(Inputs in, long entryCount) {
    byte[] account = DebugEpochStateEncoder.encodeChainAccountState(in.treasury(), in.reserves());
    byte[] dstate = DebugEpochStateEncoder.encodeDState(in.accounts(), in.genDelegs());
    byte[] vstate =
        DebugEpochStateEncoder.encodeVState(in.dreps(), in.committee(), in.dormantEpochs());
    byte[] pstate =
        DebugEpochStateEncoder.encodePState(
            in.pools(), in.future(), in.retiring(), in.deposits(), in.networkId(), in.dijkstra());
    byte[] gov = assembleGovSection(in);
    byte[] snapshots = assembleSnapshotsSection(in);
    byte[] nonMyopic =
        DebugEpochStateEncoder.encodeNonMyopic(in.likelihoods(), in.rewardPot());
    CborWriter pre = new CborWriter();
    pre.writeArrayHeader(4);
    pre.writeEncoded(account);
    pre.writeArrayHeader(2);
    pre.writeArrayHeader(3);
    pre.writeEncoded(vstate);
    pre.writeEncoded(pstate);
    pre.writeEncoded(dstate);
    DebugEpochStateEncoder.beginUtxoState(pre, entryCount);
    CborWriter suf = new CborWriter();
    DebugEpochStateEncoder.finishUtxoState(
        suf, entryCount, in.deposited(), in.fees(), gov, in.instantStake(), in.donation());
    suf.writeEncoded(snapshots);
    suf.writeEncoded(nonMyopic);
    return new PrefixSuffix(pre.toByteArray(), suf.toByteArray());
  }

  /** The gov section the UTxO trailer re-emits (same encoder {@link #assemble} uses). */
  private static byte[] assembleGovSection(Inputs in) {
    return DebugEpochStateEncoder.encodeConwayGovState(
        in.proposalRoots(),
        in.govProposals(),
        in.committeeOrNull(),
        in.constitution(),
        in.curPParams(),
        in.prevPParams(),
        in.futureParams(),
        DebugEpochStateEncoder.encodeDRepPulsingState(
            DebugEpochStateEncoder.encodePulsingSnapshot(
                in.pulsingProposals(), in.drepDistr(), in.pulsingDrepState(), in.poolDistr()),
            DebugEpochStateEncoder.encodeRatifyState(
                in.ratifyEnactState(), in.ratifyEnacted(), in.ratifyExpired(), in.ratifyDelayed())));
  }

  /**
   * The snapshots section (same encoders {@link #assemble} uses), era-gated on the querying
   * client's era. A Dijkstra client gets this chain's {@code SnapShot} rows (stake → {@code
   * [stake, poolId]} pairs, BLS-carrying pool rows) inside the {@code Mark/Set/Go} wrappers —
   * the form the magic-164 section oracle compares. A pre-Dijkstra client (cardano-cli 10.11
   * vintage) gets the ledger-core 1.17 bare {@code SnapShot} 3-lists instead: the Dijkstra
   * 4-list would fault its snapshot walker (round-4 {@code expected word} +35), and one
   * client decodes the whole reply, so every section shares the PState/DState vintage.
   */
  private static byte[] assembleSnapshotsSection(Inputs in) {
    if (in.dijkstra()) {
      byte[] markSnap =
          DebugEpochStateEncoder.encodeSnapShot(in.mark().active(), in.mark().pools());
      byte[] setSnap = DebugEpochStateEncoder.encodeSnapShot(in.set().active(), in.set().pools());
      byte[] goSnap = DebugEpochStateEncoder.encodeSnapShot(in.go().active(), in.go().pools());
      DijkstraSnapshotsView view = required(in.dijkstraView(), "Dijkstra snapshot wrappers");
      byte[] mark =
          DebugEpochStateEncoder.encodeMarkSnapShot(
              markSnap, in.epochNo(), view.markSize(), view.maxKeyAge());
      byte[] set = DebugEpochStateEncoder.encodeSetSnapShot(setSnap, view.setSeats());
      byte[] go = DebugEpochStateEncoder.encodeGoSnapShot(goSnap);
      return DebugEpochStateEncoder.encodeSnapShots(mark, set, go, in.snapshotFee());
    }
    byte[] mark =
        DebugEpochStateEncoder.encodeSnapShotConway(
            in.mark().active(), in.mark().delegations(), in.mark().pools(), in.networkId());
    byte[] set =
        DebugEpochStateEncoder.encodeSnapShotConway(
            in.set().active(), in.set().delegations(), in.set().pools(), in.networkId());
    byte[] go =
        DebugEpochStateEncoder.encodeSnapShotConway(
            in.go().active(), in.go().delegations(), in.go().pools(), in.networkId());
    return DebugEpochStateEncoder.encodeSnapShots(mark, set, go, in.snapshotFee());
  }

  /** Emit the prefix, the spool file (64 KiB pumps) and the suffix, in wire order. */
  private static void emitAll(OutputStream out, byte[] prefix, Path spoolFile, byte[] suffix) {
    try {
      out.write(prefix);
      try (InputStream f = Files.newInputStream(spoolFile, StandardOpenOption.READ)) {
        byte[] buf = new byte[65536];
        int n;
        while ((n = f.read(buf)) != -1) {
          if (n > 0) {
            out.write(buf, 0, n);
          }
        }
      }
      out.write(suffix);
      out.flush();
    } catch (IOException e) {
      throw new Unservable("tag-8 emit failed: " + e.getMessage());
    }
  }

  /** Best-effort spool cleanup (the emit path always runs it, success or refusal). */
  private static void deleteQuietly(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException ignored) {
      // The temp dir reaps it; a failed delete must not mask the serve result.
    }
  }

  /**
   * R4 forge yield: the UTxO scan is the long pole of a tag-8 (millions of entries on mainnet).
   * Every this many scanned entries the worker yields, so the host scheduler can run the forge
   * thread even where thread priorities are ignored. Best-effort and output-neutral.
   */
  static final int UTXO_SCAN_YIELD_EVERY = 8192;

  /** The UTxO section cap: the whole-UTxO precedent (heap-relative, 256 MB ceiling). */
  static long maxUtxoSectionBytes() {
    Long configured = Long.getLong("cardano.bean.n2c.maxDebugEpochStateBytes");
    if (configured != null) {
      return Math.clamp(configured, 1L, Integer.MAX_VALUE - 8);
    }
    long maxHeap = Runtime.getRuntime().maxMemory();
    long heapRelative =
        maxHeap == Long.MAX_VALUE ? 64L * 1024 * 1024 : Math.max(16L * 1024 * 1024, maxHeap / 8);
    return Math.min(heapRelative, 256L * 1024 * 1024);
  }

  /** The snapshot decodes every frozen section comes from. */
  private record SnapshotInputs(
      byte[] rawGov,
      SnapshotGovStateLoader.SnapshotGovState snap,
      SnapshotGovStateLoader.SnapshotFuturePParams future,
      SnapshotGovStateLoader.Constitution constitution,
      byte[] prevPParams,
      Map<Governance.GovActionId, byte[]> proposals,
      Map<Governance.GovActionId, byte[]> pulsingProposals,
      Map<Credential, SnapshotGovStateLoader.PulsingDRepState> pulsingDreps,
      List<byte[]> ratifyEnacted,
      SnapshotGovStateLoader.DecodedRatifyState ratify,
      SnapshotGovStateLoader.EnactStateFields enactFields,
      Map<String, GenesisDelegations.Delegate> genDelegs,
      NonMyopicLikelihoods.Decoded nonMyopic) {}

  private static SnapshotInputs readSnapshot(byte[] snapshot) {
    byte[] rawGov = section("gov-slice", () -> SnapshotLoader.rawConwayGovState(snapshot));
    try {
      return new SnapshotInputs(
          rawGov,
          section("gov-state", () -> SnapshotGovStateLoader.decode(rawGov)),
          section("future-pparams", () -> SnapshotGovStateLoader.decodeFuturePParams(rawGov)),
          section("constitution", () -> SnapshotGovStateLoader.decodeConstitution(rawGov)),
          section(
              "prev-pparams",
              () ->
                  SnapshotGovStateLoader.decodePrevPParams(rawGov)
                      .orElseThrow(() -> new Unservable("snapshot carries no prevPParams"))),
          section(
              "proposals", () -> SnapshotGovStateLoader.loadProposalGovActionStatesRaw(rawGov)),
          section(
              "pulsing-proposals",
              () -> SnapshotGovStateLoader.loadPulsingSnapshotProposalsRaw(rawGov)),
          section(
              "pulsing-drep-state",
              () -> SnapshotGovStateLoader.decodePulsingDRepStateMap(rawGov)),
          section(
              "ratify-enacted-items",
              () -> SnapshotGovStateLoader.decodeRatifyEnactedItems(rawGov)),
          section(
              "ratify-state",
              () ->
                  Optional.ofNullable(
                          SnapshotGovStateLoader.decodeRatifyStateIfPresent(rawGov))
                      .orElseThrow(() -> new Unservable("snapshot carries no RatifyState"))),
          section(
              "ratify-enact-fields",
              () -> SnapshotGovStateLoader.decodeRatifyEnactFields(rawGov)),
          section("gen-delegs", () -> SnapshotLoader.loadGenDelegs(snapshot)),
          section(
              "non-myopic",
              () -> NonMyopicLikelihoods.decodeItem(SnapshotLoader.rawEsNonMyopic(snapshot))));
    } catch (Unservable e) {
      throw e;
    } catch (RuntimeException e) {
      throw new Unservable("snapshot decode failed: " + e.getMessage());
    }
  }

  /**
   * Decode one snapshot section, naming it in the fail-closed refusal (R4/B3: the live mainnet
   * tag-8 serve failed inside {@code readSnapshot} without saying which of its fourteen
   * section decodes threw, so the section name rides the message).
   */
  static <T> T section(String name, java.util.function.Supplier<T> decode) {
    try {
      return decode.get();
    } catch (Unservable e) {
      throw e;
    } catch (RuntimeException e) {
      throw new Unservable("snapshot " + name + " decode failed: " + e.getMessage());
    }
  }

  /**
   * R6/F7: the live tabled set must still contain the snapshot's proposals. Order alone is not a
   * change — both maps are insertion-ordered and the live set is reordered by enactments/removals
   * that keep the membership. Only a MEMBERSHIP change refuses (a snapshot proposal that left the
   * tabled set, or proposals tabled after the snapshot whose roots are unreplayable); a reorder
   * serves in snapshot order (the roots replay from the snapshot). Package-visible for tests.
   */
  static void checkProposalMembership(
      List<Governance.GovActionId> snapOrder, List<Governance.GovActionId> liveOrder) {
    if (!liveOrder.equals(snapOrder)
        && !new HashSet<>(liveOrder).equals(new HashSet<>(snapOrder))) {
      if (!liveOrder.containsAll(snapOrder)) {
        throw new Unservable("a snapshot proposal left the tabled set after the snapshot");
      }
      throw new Unservable("proposals were tabled after the snapshot (roots unreplayable)");
    }
  }

  /** Gather every section input. Throws {@link Unservable} naming the first gap. */
  static Inputs gather(SnapshotNodeQueryState state, long tipSlot, boolean dijkstra) {
    var toEpoch = required(state.tag8SlotToEpoch(), "slot-to-epoch map");
    long tipEpoch = toEpoch.applyAsLong(tipSlot);
    long snapEpoch = state.tag8SnapshotEpoch();
    if (snapEpoch == Long.MIN_VALUE) {
      throw new Unservable("snapshot epoch is not bound");
    }
    if (tipEpoch != snapEpoch) {
      throw new Unservable(
          "tip epoch " + tipEpoch + " is past the snapshot epoch " + snapEpoch);
    }
    byte[] snapshot = required(state.tag8SnapshotBytes(), "snapshot bytes");
    SnapshotInputs snap = readSnapshot(snapshot);

    GovState liveGov = required(state.tag8LiveGovState(), "live gov state").get();
    if (liveGov == null) {
      throw new Unservable("live gov state is not bound");
    }
    List<Governance.GovActionId> snapOrder = List.copyOf(snap.proposals().keySet());
    List<Governance.GovActionId> liveOrder = List.copyOf(liveGov.tabledProposals().keySet());
    checkProposalMembership(snapOrder, liveOrder);
    List<byte[]> govItems = new ArrayList<>(snapOrder.size());
    for (Governance.GovActionId id : snapOrder) {
      govItems.add(state.tag8GovActionItem(id, liveGov));
    }

    VoteDelegationState voteDelegations =
        required(state.tag8VoteDelegation(), "vote delegations").get();
    if (voteDelegations == null) {
      throw new Unservable("vote delegations are not bound");
    }

    CommitteeMembership membership =
        required(state.tag8CommitteeMembership(), "committee membership")
            .apply(tipEpoch)
            .orElseThrow(() -> new Unservable("no committee membership for epoch " + tipEpoch));
    Map<Credential, Optional<Credential>> hotAuths =
        required(state.tag8CommitteeHotAuths(), "committee hot authorizations").get();
    Map<Credential, byte[]> anchors =
        required(state.tag8CommitteeAnchors(), "committee resignation anchors").get();
    var anchorsKnown = required(state.tag8CommitteeAnchorsKnown(), "committee anchors flag");
    if (!anchorsKnown.getAsBoolean()) {
      throw new Unservable("committee resignation anchors are not known complete");
    }
    Map<Credential, CommitteeAuth> committee = fuseCommittee(membership, hotAuths, anchors);

    Live live =
        state.tag8Read(ls -> readLive(ls, tipEpoch, voteDelegations, liveGov, dijkstra));

    DijkstraSnapshotsView dijkstraView =
        dijkstra
            ? dijkstraSnapshotsView(
                state, tipEpoch, live.set(), live.setSeatKeys(), live.committeeFromPoolDistr())
            : null;

    CommitteeStateView committeeView =
        membership.present()
            ? new CommitteeStateView(
                Map.copyOf(membership.members()),
                membership.quorum().numerator().longValueExact(),
                membership.quorum().denominator().longValueExact())
            : null;
    ConstitutionView constitutionView =
        new ConstitutionView(
            snap.constitution().anchor(), snap.constitution().guardrails().orElse(null));
    GovRelationView rootsView = toRelationView(snap.snap().govRelation());
    GovRelationView ratifyRelationView = toRelationView(snap.ratify().prevGovActionIds());

    FuturePParamsView futureView;
    var future = snap.future();
    if (future.noUpdate()) {
      futureView = new FuturePParamsView.NoUpdate();
    } else if (future.definite()) {
      futureView = new FuturePParamsView.Definite(future.pparamsOrNull());
    } else {
      futureView = new FuturePParamsView.Potential(future.pparamsOrNull());
    }

    byte[] ratifyEnact =
        encodeRatifyEnactState(snap.enactFields(), snap.ratify(), committeeView);
    List<GovActionIdView> expired = new ArrayList<>();
    for (Governance.GovActionId id : snap.ratify().expired()) {
      expired.add(new GovActionIdView(id.txId(), id.index()));
    }
    Map<Credential, DRepStateView> pulsingDrepState = new LinkedHashMap<>();
    for (Map.Entry<Credential, SnapshotGovStateLoader.PulsingDRepState> e :
        snap.pulsingDreps().entrySet()) {
      var v = e.getValue();
      pulsingDrepState.put(
          e.getKey(),
          new DRepStateView(v.expiry(), v.anchorOrNull(), v.deposit(), v.delegators()));
    }
    Map<byte[], Long> poolDistr = new LinkedHashMap<>();
    for (Map.Entry<Credential, Long> e : snap.snap().poolStakes().entrySet()) {
      poolDistr.put(e.getKey().hash().clone(), e.getValue());
    }

    return new Inputs(
        tipEpoch,
        dijkstra,
        state.tag8NetworkId(),
        live.treasury(),
        live.reserves(),
        live.accounts(),
        snap.genDelegs(),
        live.dreps(),
        committee,
        live.dormantEpochs(),
        live.pools(),
        live.future(),
        live.retiring(),
        live.deposits(),
        live.mark(),
        live.set(),
        live.go(),
        live.snapshotFee(),
        committeeView,
        constitutionView,
        required(state.protocolParametersCbor(), "protocol parameters"),
        snap.prevPParams(),
        snap.enactFields().withdrawals(),
        ratifyRelationView,
        rootsView,
        govItems,
        futureView,
        List.copyOf(snap.pulsingProposals().values()),
        snap.snap().dRepDistribution().perDRep(),
        pulsingDrepState,
        poolDistr,
        ratifyEnact,
        snap.ratifyEnacted(),
        expired,
        snap.ratify().delayed(),
        snap.nonMyopic().likelihoods(),
        snap.nonMyopic().rewardPot(),
        live.deposited(),
        live.fees(),
        live.donation(),
        live.instantStake(),
        dijkstraView);
  }

  /**
   * The Dijkstra snapshot-wrapper inputs over the set snapshot's frozen rows. The mark epoch is
   * the serve epoch (the mark froze at its start boundary); the mark size is the schedule's
   * in-force entry for the serve epoch (enactment precedes the freeze at every boundary, so no
   * mid-epoch change can separate them); the set seats run the upstream top-by-count selection
   * over the set rows with the captured (serve-epoch − 1) size. Every gap refuses: an unbound
   * schedule, a missing epoch entry, or a non-positive age bound. Keyed seats are exact here
   * because {@code toSnapInput} retained each frozen key's freeze-relative registration epoch:
   * a key honoured for {@code maxKeyAge} epochs after its registration seats with its 96-byte
   * verification key, an aged-out key seats keyless (the pool stays seated, upstream {@code
   * selectLeiosCommittee}); a key with no retained epoch refuses.
   */
  static DijkstraSnapshotsView dijkstraSnapshotsView(
      SnapshotNodeQueryState state,
      long tipEpoch,
      SnapInput set,
      Map<String, DebugEpochStateEncoder.SeatKey> setSeatKeys) {
    return dijkstraSnapshotsView(state, tipEpoch, set, setSeatKeys, false);
  }

  static DijkstraSnapshotsView dijkstraSnapshotsView(
      SnapshotNodeQueryState state,
      long tipEpoch,
      SnapInput set,
      Map<String, DebugEpochStateEncoder.SeatKey> setSeatKeys,
      boolean committeeFromPoolDistr) {
    var paramsForEpoch = required(state.tag8LeiosParamsForEpoch(), "Leios parameter schedule");
    long maxKeyAge = state.tag8LeiosMaxKeyAgeEpochs();
    if (maxKeyAge <= 0) {
      throw new Unservable("Leios key-age bound is not bound");
    }
    com.zw3rk.bean.consensus.leios.LeiosParams inForce = paramsForEpoch.apply(tipEpoch);
    if (inForce == null) {
      throw new Unservable("Leios parameter schedule has no entry for epoch " + tipEpoch);
    }
    com.zw3rk.bean.consensus.leios.LeiosParams seating;
    try {
      seating =
          com.zw3rk.bean.node.leios.LeiosProducerService.seatingParamsFor(paramsForEpoch, tipEpoch);
    } catch (NullPointerException missing) {
      throw new Unservable("Leios parameter schedule has no entry for epoch " + (tipEpoch - 1));
    }
    List<DebugEpochStateEncoder.LeiosSeatView> seats =
        DebugEpochStateEncoder.selectSnapshotSeats(
            set.pools(),
            seating.committeeSize(),
            setSeatKeys,
            tipEpoch,
            maxKeyAge,
            committeeFromPoolDistr);
    return new DijkstraSnapshotsView(inForce.committeeSize(), maxKeyAge, List.copyOf(seats));
  }

  /** The enact-state bytes the ratify section re-emits (verbatim snapshot values). */
  private static byte[] encodeRatifyEnactState(
      SnapshotGovStateLoader.EnactStateFields fields,
      SnapshotGovStateLoader.DecodedRatifyState ratify,
      CommitteeStateView committeeView) {
    CommitteeStateView committee =
        fields.committeePresent()
            ? new CommitteeStateView(
                fields.committeeMembers(),
                fields.committeeThresholdNum(),
                fields.committeeThresholdDen())
            : null;
    if ((committee == null) != (committeeView == null)
        || (committee != null
            && (!committee.members().equals(committeeView.members())
                || committee.thresholdNum() != committeeView.thresholdNum()
                || committee.thresholdDen() != committeeView.thresholdDen()))) {
      throw new Unservable("snapshot ratify committee differs from the snapshot gov committee");
    }
    return DebugEpochStateEncoder.encodeEnactState(
        committee,
        new ConstitutionView(fields.constitutionAnchor(), fields.guardrailsOrNull()),
        ratify.curPParams(),
        fields.prevPParams(),
        ratify.treasury(),
        fields.withdrawals(),
        toRelationView(ratify.prevGovActionIds()));
  }

  private static GovRelationView toRelationView(RatifyRules.GovRelation relation) {
    return new GovRelationView(
        relation.pparams().map(id -> new GovActionIdView(id.txId(), id.index())),
        relation.hardFork().map(id -> new GovActionIdView(id.txId(), id.index())),
        relation.committee().map(id -> new GovActionIdView(id.txId(), id.index())),
        relation.constitution().map(id -> new GovActionIdView(id.txId(), id.index())));
  }

  /**
   * Fuse the enacted membership with the hot authorizations and the resignation anchors: a
   * resignation (anchor or bare marker) wins over a hot key. Members with neither on file
   * authorised nothing and are absent upstream, so they are skipped.
   */
  private static Map<Credential, CommitteeAuth> fuseCommittee(
      CommitteeMembership membership,
      Map<Credential, Optional<Credential>> hotAuths,
      Map<Credential, byte[]> anchors) {
    Map<Credential, CommitteeAuth> out = new LinkedHashMap<>();
    for (Credential cold : membership.members().keySet()) {
      byte[] anchor = anchors.get(cold);
      if (anchor != null) {
        out.put(cold, new CommitteeAuth.Resigned(anchor));
        continue;
      }
      Optional<Credential> hot = hotAuths.get(cold);
      if (hot == null) {
        continue;
      }
      if (hot.isPresent()) {
        out.put(cold, new CommitteeAuth.Hot(hot.get()));
      } else {
        out.put(cold, new CommitteeAuth.Resigned(null));
      }
    }
    return out;
  }

  /** The gate-held live reads. */
  private record Live(
      long treasury,
      long reserves,
      Map<Credential, DebugEpochStateEncoder.AccountView> accounts,
      Map<Credential, DRepStateView> dreps,
      long dormantEpochs,
      Map<byte[], PoolRowView> pools,
      Map<byte[], FuturePoolRowView> future,
      Map<byte[], Long> retiring,
      Map<byte[], Long> deposits,
      SnapInput mark,

      SnapInput set,
      SnapInput go,
      long snapshotFee,
      long deposited,
      long fees,
      long donation,
      Map<Credential, Long> instantStake,
      Map<String, DebugEpochStateEncoder.SeatKey> setSeatKeys,
      boolean committeeFromPoolDistr) {}

  private static Live readLive(
      LedgerState ls,
      long tipEpoch,
      VoteDelegationState voteDelegations,
      GovState liveGov,
      boolean dijkstra) {
    if (ls.currentEpoch() != tipEpoch) {
      throw new Unservable(
          "ledger epoch " + ls.currentEpoch() + " is not the tip epoch " + tipEpoch);
    }
    Pots pots = ls.pots().orElseThrow(() -> new Unservable("pots are not bound"));

    DRepActivity activity = liveGov.drepActivity();
    if (!activity.tracked()) {
      throw new Unservable("DRep activity is not tracked");
    }

    Map<Credential, DebugEpochStateEncoder.AccountView> accounts = new LinkedHashMap<>();
    for (Credential cred : ls.registeredStakeCredentials()) {
      long balance = ls.rewardBalanceOf(cred);
      // stakeDepositOf already falls back to the bootstrap snapshot map (LedgerStateTest
      // seededBootstrapDepositServedForPreSnapshotCredential pins this). The old orElse argument
      // copied the whole multi-million-entry bootstrap map on EVERY account — O(n^2) gather that
      // stalled a mainnet tag-8 serve for over an hour — and could only ever evaluate to null.
      Long deposit = ls.stakeDepositOf(cred).orElse(null);
      if (deposit == null) {
        throw new Unservable("account " + cred + " carries no deposit");
      }
      byte[] pool = ls.delegatedPool(cred).map(HexFormat.of()::parseHex).orElse(null);
      DelegationCerts.DRep drep = voteDelegations.delegationOf(cred).orElse(null);
      accounts.put(
          cred, new DebugEpochStateEncoder.AccountView(balance, deposit, pool, drep));
    }

    Map<Credential, DRepStateView> dreps = new LinkedHashMap<>();
    Map<Credential, byte[]> anchors = ls.drepAnchors();
    for (Map.Entry<Credential, Long> e : ls.drepDeposits().entrySet()) {
      Credential drep = e.getKey();
      if (e.getValue() == CertState.DEPOSIT_UNKNOWN) {
        throw new Unservable("DRep " + drep + " carries no known deposit");
      }
      long expiry =
          activity.expiryOf(drep).orElseThrow(() -> new Unservable("DRep " + drep + " has no expiry"));
      dreps.put(
          drep,
          new DRepStateView(expiry, anchors.get(drep), e.getValue(), List.copyOf(ls.delegatorsOf(drep))));
    }

    Map<String, List<Credential>> delegatorsByPool = ls.stakeDelegatorsByPool();
    Map<String, LedgerState.LeiosKeyState> leiosKeys = ls.poolLeiosKeys();
    Map<byte[], PoolRowView> pools = new LinkedHashMap<>();
    Map<byte[], Long> deposits = new LinkedHashMap<>();
    for (String hex : ls.registeredPoolIds()) {
      PoolParameters p =
          ls.currentPoolParametersOf(hex).orElseThrow(() -> new Unservable("pool " + hex + " has no params"));
      byte[] vrf =
          ls.poolVrfKeyHash(hex).orElseThrow(() -> new Unservable("pool " + hex + " has no VRF key"));
      deposits.put(HexFormat.of().parseHex(hex), ls.poolDepositOf(hex));
      byte[] blsItem = liveBlsStateItem(ls, hex, p, dijkstra);
      byte[] relays =
          p.rawRelays().orElseThrow(() -> new Unservable("pool " + hex + " has no relay bytes"));
      pools.put(
          HexFormat.of().parseHex(hex),
          new PoolRowView(
              vrf,
              blsItem,
              p.pledge(),
              p.cost(),
              p.margin().numerator().longValueExact(),
              p.margin().denominator().longValueExact(),
              p.rewardAccount(),
              p.owners(),
              relays,
              p.rawMetadata().orElse(null),
              ls.poolDepositOf(hex),
              delegatorsByPool.getOrDefault(hex, List.of())));
    }
    Map<byte[], FuturePoolRowView> future = new LinkedHashMap<>();
    for (Map.Entry<String, FutureStakePool> e : ls.futureStakePools().entrySet()) {
      String hex = e.getKey();
      PoolParameters p = e.getValue().params();
      byte[] blsItem = futureBlsKeyItem(p, hex, dijkstra);
      byte[] relays =
          p.rawRelays().orElseThrow(() -> new Unservable("future pool " + hex + " has no relay bytes"));
      future.put(
          HexFormat.of().parseHex(hex),
          new FuturePoolRowView(
              e.getValue().vrfKeyHash(),
              blsItem,
              p.pledge(),
              p.cost(),
              p.margin().numerator().longValueExact(),
              p.margin().denominator().longValueExact(),
              p.rewardAccount(),
              p.owners(),
              relays,
              p.rawMetadata().orElse(null)));
    }
    Map<byte[], Long> retiring = new LinkedHashMap<>();
    for (Map.Entry<String, Long> e : ls.pendingRetirements().entrySet()) {
      retiring.put(HexFormat.of().parseHex(e.getKey()), e.getValue());
    }

    StakeSnapshots snapshots =
        ls.stakeSnapshots().orElseThrow(() -> new Unservable("stake snapshots are not bound"));
    SnapInput mark =
        toSnapInput(
            snapshots.mark(),
            leiosKeys,
            floorStampFor(ls, tipEpoch),
            ls::currentPoolParametersOf);
    SnapInput set =
        toSnapInput(
            snapshots.set(),
            leiosKeys,
            floorStampFor(ls, tipEpoch - 1),
            ls::currentPoolParametersOf);
    SnapInput go =
        toSnapInput(
            snapshots.go(),
            leiosKeys,
            floorStampFor(ls, tipEpoch - 2),
            ls::currentPoolParametersOf);

    long deposited = 0;
    for (long d : ls.stakeDeposits().values()) {
      deposited = Math.addExact(deposited, d);
    }
    for (long d : ls.bootstrapStakeDeposits().values()) {
      deposited = Math.addExact(deposited, d);
    }
    for (Map.Entry<Credential, Long> e : ls.drepDeposits().entrySet()) {
      if (e.getValue() == CertState.DEPOSIT_UNKNOWN) {
        throw new Unservable("DRep " + e.getKey() + " carries no known deposit");
      }
      deposited = Math.addExact(deposited, e.getValue());
    }
    for (LedgerState.ProposalDeposit p : ls.proposalDeposits().values()) {
      deposited = Math.addExact(deposited, p.deposit());
    }

    Map<Credential, Long> instantStake = new LinkedHashMap<>();
    for (Map.Entry<Credential, Long> e : ls.incrementalStakeByCredential().entrySet()) {
      if (e.getValue() < 0) {
        throw new Unservable("instant stake of " + e.getKey() + " is negative");
      }
      if (e.getValue() > 0) {
        instantStake.put(e.getKey(), e.getValue());
      }
    }

    return new Live(
        pots.treasury(),
        pots.reserves(),
        accounts,
        dreps,
        activity.numDormantEpochs(),
        pools,
        future,
        retiring,
        deposits,
        mark,
        set,
        go,
        ls.rewardFeeSnapshot(),
        deposited,
        pots.fees(),
        ls.pendingTreasuryDonation(),
        instantStake,
        setSeatKeys(snapshots.set(), floorStampFor(ls, tipEpoch - 1)),
        ls.leiosPrototype().selectsLeiosCommitteeFromPoolDistr());
  }

  /**
   * The freeze-relative registration-epoch lookup: the latest stamp at or before the snapshot
   * frozen at {@code markEpoch} (cardano-ledger prototype {@code 9df9f98} {@code
   * StakePool.hs:294-320}: a same-key re-registration keeps its original epoch, so the floor —
   * not the live stamp — is what the frozen key's lifetime is judged from). Empty when the pool
   * has no retained stamp (a pre-tracking registration): the caller refuses fail-closed rather
   * than seating an un-aged key.
   */
  static java.util.function.Function<String, Optional<Long>> floorStampFor(
      LedgerState ls, long markEpoch) {
    return hex -> ls.leiosKeyStampFor(hex, markEpoch + 1);
  }

  /**
   * One snapshot's inputs from the frozen stake, delegations and pool params. Pools with stake
   * but no frozen params (a pre-freeze checkpoint) refuse — falling back to the live params
   * would silently serve a re-registration. A frozen BLS key rides its freeze-relative stamp
   * (upstream {@code BlsKeyState}); a frozen key with no retained stamp refuses, as does a
   * snapshot whose params lack a key the live fold holds with a stamp at or before this freeze
   * (a snapshot decode gap, not a post-freeze registration). Zero-stake entries are skipped
   * (upstream's {@code ActiveStake} holds no zeros); a negative entry refuses.
   */
  /**
   * Build one snapshot's serve inputs. The snapshot file's frozen reward-state rows carry no
   * relays or metadata (that shape only keeps reward-relevant fields), so those two 2025 row
   * fields fall back to the pool's live registration params when the frozen row lacks them —
   * correct whenever the pool has not re-registered since the snapshot boundary (relays and
   * metadata do not enter the leadership schedule either way). Fail-closed only when neither
   * source has relay bytes.
   *
   * @param liveParams the live registration params by pool-id hex (for the relay/metadata
   *     fallback)
   */
  static SnapInput toSnapInput(
      StakeSnapshot snap,
      Map<String, LedgerState.LeiosKeyState> liveKeys,
      java.util.function.Function<String, Optional<Long>> floorStamp,
      java.util.function.Function<String, Optional<PoolParameters>> liveParams) {
    Map<String, PoolParameters> frozen = snap.poolParams();
    Map<String, byte[]> vrfs = snap.poolVrfs();
    Map<String, List<Credential>> delegatorsByPool = new HashMap<>();
    for (Map.Entry<Credential, byte[]> e : snap.delegations().entrySet()) {
      delegatorsByPool
          .computeIfAbsent(HexFormat.of().formatHex(e.getValue()), k -> new ArrayList<>())
          .add(e.getKey());
    }
    Map<Credential, StakeWithDelegationView> active = new LinkedHashMap<>();
    for (Map.Entry<Credential, Long> e : snap.stake().entrySet()) {
      if (e.getValue() < 0) {
        throw new Unservable("snapshot stake of " + e.getKey() + " is negative");
      }
      if (e.getValue() == 0) {
        continue;
      }
      byte[] pool = snap.delegations().get(e.getKey());
      if (pool == null) {
        continue;
      }
      active.put(e.getKey(), new StakeWithDelegationView(e.getValue(), pool.clone()));
    }
    Map<String, Long> stakeByPool = snap.stakeByPool();
    long total = 0;
    for (long s : stakeByPool.values()) {
      total = Math.addExact(total, s);
    }
    if (frozen == null) {
      throw new Unservable("snapshot carries no frozen pool params");
    }
    Map<byte[], StakePoolSnapShotView> pools = new LinkedHashMap<>();
    // The row domain is every pool of the frozen params (= psStakePools at snapshot time),
    // including pools with no stake and no delegators (upstream resetStakePoolsSnapShot).
    for (String hex : frozen.keySet()) {
      if (vrfs == null || !vrfs.containsKey(hex)) {
        throw new Unservable("snapshot pool " + hex + " carries no frozen VRF key");
      }
      PoolParameters p = frozen.get(hex);
      byte[] blsItem = frozenBlsStateItem(p, hex, liveKeys, floorStamp);
      List<Credential> delegators = delegatorsByPool.getOrDefault(hex, List.of());
      List<byte[]> selfOwners = new ArrayList<>();
      long selfOwnersStake = 0;
      for (Credential owner : p.owners()) {
        if (delegators.contains(owner)) {
          selfOwners.add(owner.hash().clone());
          selfOwnersStake =
              Math.addExact(selfOwnersStake, snap.stake().getOrDefault(owner, 0L));
        }
      }
      long stake = stakeByPool.getOrDefault(hex, 0L);
      long g = gcd(stake, total);
      pools.put(
          HexFormat.of().parseHex(hex),
          new StakePoolSnapShotView(
              stake,
              stake / g,
              total / g,
              selfOwners,
              selfOwnersStake,
              vrfs.get(hex).clone(),
              blsItem,
              p.pledge(),
              p.cost(),
              p.margin().numerator().longValueExact(),
              p.margin().denominator().longValueExact(),
              delegators.size(),
              p.rewardAccount(),
              p.owners(),
              p.rawRelays()
                  .orElseGet(
                      () ->
                          liveParams
                              .apply(hex)
                              .flatMap(PoolParameters::rawRelays)
                              .orElseThrow(
                                  () ->
                                      new Unservable(
                                          "snapshot pool "
                                              + hex
                                              + " has no relay bytes (frozen or live)"))),
              p.rawMetadata()
                  .orElseGet(
                      () ->
                          liveParams
                              .apply(hex)
                              .flatMap(PoolParameters::rawMetadata)
                              .orElse(null))));
    }
    Map<Credential, byte[]> delegations = new LinkedHashMap<>();
    for (Map.Entry<Credential, byte[]> e : snap.delegations().entrySet()) {
      delegations.put(e.getKey(), e.getValue().clone());
    }
    return new SnapInput(active, pools, delegations);
  }

  private static long gcd(long a, long b) {
    long x = Math.abs(a);
    long y = Math.abs(b);
    while (y != 0) {
      long t = x % y;
      x = y;
      y = t;
    }
    if (x == 0) {
      throw new Unservable("snapshot stake ratio has no common divisor");
    }
    return x;
  }

  /**
   * The canonical {@code BlsKey} item bytes for a 96-byte verification key and 48-byte proof of
   * possession (upstream {@code BlsKey} {@code [bstr96, bstr48]}). Re-encoded rather than passed
   * through verbatim so a non-canonical registration spells the same bytes upstream writes.
   */
  static byte[] encodeBlsKeyItem(byte[] vk, byte[] pop) {
    if (vk == null || vk.length != 96) {
      throw new Unservable("BLS verification key must be 96 bytes");
    }
    if (pop == null || pop.length != 48) {
      throw new Unservable("BLS possession proof must be 48 bytes");
    }
    return new CborWriter().writeArrayHeader(2).writeBytes(vk).writeBytes(pop).toByteArray();
  }

  /**
   * The canonical {@code BlsKeyState} item bytes for a key and its registration epoch
   * (upstream {@code [BlsKey, EpochNo]}): what the snapshot and live pool rows carry in their
   * {@code bls} slot, and what a keyed seat's weight is judged from.
   */
  static byte[] encodeBlsStateItem(byte[] vk, byte[] pop, long stamp) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeEncoded(encodeBlsKeyItem(vk, pop))
        .writeUInt(stamp)
        .toByteArray();
  }

  /**
   * A snapshot row's {@code bls} slot for a pool whose frozen params carry a key: the canonical
   * {@code BlsKeyState} item with the freeze-relative stamp. Null for a keyless pool. A frozen
   * key with no retained stamp refuses, as does a snapshot whose params lack a key the live
   * fold holds with a stamp at or before this freeze (a snapshot decode gap — a genuinely
   * post-freeze registration has no stamp at or before the freeze).
   */
  static byte[] frozenBlsStateItem(
      PoolParameters p,
      String hex,
      Map<String, LedgerState.LeiosKeyState> liveKeys,
      java.util.function.Function<String, Optional<Long>> floorStamp) {
    Optional<PoolParameters.BlsKey> frozen = parsedBlsKey(p, hex);
    if (frozen.isEmpty()) {
      if (liveKeys.containsKey(hex)
          && floorStamp.apply(hex).isPresent()) {
        throw new Unservable(
            "snapshot pool " + hex + " params lack the frozen BLS key the live fold holds");
      }
      return null;
    }
    long stamp =
        floorStamp
            .apply(hex)
            .orElseThrow(
                () ->
                    new Unservable(
                        "pool " + hex + " BLS key has no retained registration epoch"));
    PoolParameters.BlsKey key = frozen.get();
    return encodeBlsStateItem(key.publicKey(), key.possessionProof(), stamp);
  }

  /** Parse a params {@code leios_key} slot (fail-closed on malformed bytes). */
  static Optional<PoolParameters.BlsKey> parsedBlsKey(PoolParameters p, String hex) {
    try {
      return p.blsKey();
    } catch (RuntimeException e) {
      throw new Unservable("pool " + hex + " BLS key slot is not well-formed: " + e.getMessage());
    }
  }

  /**
   * A live pool row's {@code bls} slot: the canonical {@code BlsKeyState} item with the live
   * registration epoch (the same triple tag 40 reports, via {@link W42LedgerQueries#blsKey}).
   * Null for a keyless pool. A keyed pool with no retained epoch refuses; a keyed pool on a
   * non-Dijkstra serve refuses (Conway rows never carry keys).
   */
  static byte[] liveBlsStateItem(
      LedgerState ls, String hex, PoolParameters p, boolean dijkstra) {
    W42StakingQueries.BlsKeyState bls = W42LedgerQueries.blsKey(ls, hex, p);
    if (bls == null) {
      return null;
    }
    if (!dijkstra) {
      throw new Unservable("pool " + hex + " has a BLS key bean cannot encode exactly");
    }
    if (bls.epoch().signum() < 0) {
      throw new Unservable("pool " + hex + " BLS key has no retained registration epoch");
    }
    return encodeBlsStateItem(bls.publicKey(), bls.possessionProof(), bls.epoch().longValueExact());
  }

  /**
   * A future pool row's {@code bls} slot: the canonical {@code BlsKey} item (params carry no
   * epoch). Null for a keyless pool. A keyed future pool on a non-Dijkstra serve refuses (the
   * flat 9-field form has no key slot).
   */
  static byte[] futureBlsKeyItem(PoolParameters p, String hex, boolean dijkstra) {
    Optional<PoolParameters.BlsKey> key = parsedBlsKey(p, hex);
    if (key.isEmpty()) {
      return null;
    }
    if (!dijkstra) {
      throw new Unservable("future pool " + hex + " has a BLS key bean cannot encode exactly");
    }
    return encodeBlsKeyItem(key.get().publicKey(), key.get().possessionProof());
  }

  /**
   * The set snapshot's keyed seats: pool id hex → its frozen verification key with the
   * freeze-relative stamp. Unknown stamps refuse (the row encoding needs the epoch, so an
   * un-aged key cannot be seated exactly).
   */
  static Map<String, DebugEpochStateEncoder.SeatKey> setSeatKeys(
      StakeSnapshot set, java.util.function.Function<String, Optional<Long>> floorStamp) {
    Map<String, DebugEpochStateEncoder.SeatKey> out = new LinkedHashMap<>();
    Map<String, PoolParameters> frozen = set.poolParams();
    if (frozen == null) {
      return out;
    }
    for (Map.Entry<String, PoolParameters> e : frozen.entrySet()) {
      Optional<PoolParameters.BlsKey> key = parsedBlsKey(e.getValue(), e.getKey());
      if (key.isEmpty()) {
        continue;
      }
      long stamp =
          floorStamp
              .apply(e.getKey())
              .orElseThrow(
                  () ->
                      new Unservable(
                          "pool " + e.getKey() + " BLS key has no retained registration epoch"));
      if (key.get().publicKey().length != 96) {
        throw new Unservable("pool " + e.getKey() + " BLS verification key must be 96 bytes");
      }
      out.put(e.getKey(), new DebugEpochStateEncoder.SeatKey(key.get().publicKey(), stamp));
    }
    return out;
  }

  /**
   * Assemble the epoch state from gathered inputs, streaming the UTxO entries straight from
   * the LSM scan into the section writer. Only the first 24 packed entries are buffered — just
   * enough to pick the definite small-map form ({@code <= 23} entries) without a counting pass;
   * beyond that the indefinite form streams entry by entry. The working set is bounded by one
   * packed entry either way; the section itself grows to the reply size (guarded by {@code
   * maxSectionBytes}).
   */
  static byte[] assemble(Inputs in, SnapshotUtxoView utxo, long maxSectionBytes) {
    byte[] account = DebugEpochStateEncoder.encodeChainAccountState(in.treasury(), in.reserves());
    byte[] dstate = DebugEpochStateEncoder.encodeDState(in.accounts(), in.genDelegs());
    byte[] vstate =
        DebugEpochStateEncoder.encodeVState(in.dreps(), in.committee(), in.dormantEpochs());
    byte[] pstate =
        DebugEpochStateEncoder.encodePState(
            in.pools(), in.future(), in.retiring(), in.deposits(), in.networkId(), in.dijkstra());
    // Era-gated like the streamed twin: wrapped Dijkstra form for Dijkstra querying clients,
    // bare Conway 3-lists otherwise (see `assembleSnapshotsSection`).
    byte[] snapshots = assembleSnapshotsSection(in);
    byte[] nonMyopic =
        DebugEpochStateEncoder.encodeNonMyopic(in.likelihoods(), in.rewardPot());
    byte[] pulsing =
        DebugEpochStateEncoder.encodePulsingSnapshot(
            in.pulsingProposals(), in.drepDistr(), in.pulsingDrepState(), in.poolDistr());
    byte[] ratify =
        DebugEpochStateEncoder.encodeRatifyState(
            in.ratifyEnactState(), in.ratifyEnacted(), in.ratifyExpired(), in.ratifyDelayed());
    byte[] pulsingState = DebugEpochStateEncoder.encodeDRepPulsingState(pulsing, ratify);
    byte[] gov =
        DebugEpochStateEncoder.encodeConwayGovState(
            in.proposalRoots(),
            in.govProposals(),
            in.committeeOrNull(),
            in.constitution(),
            in.curPParams(),
            in.prevPParams(),
            in.futureParams(),
            pulsingState);
    byte[] utxoState =
        encodeUtxoStreamed(
            utxo,
            maxSectionBytes,
            in.networkId(),
            in.deposited(),
            in.fees(),
            gov,
            in.instantStake(),
            in.donation());
    byte[] ledger =
        DebugEpochStateEncoder.encodeLedgerState(vstate, pstate, dstate, utxoState);
    return DebugEpochStateEncoder.encodeEpochState(account, ledger, snapshots, nonMyopic);
  }

  static byte[] encodeUtxoStreamed(
      SnapshotUtxoView utxo,
      long maxSectionBytes,
      int networkId,
      long deposited,
      long fees,
      byte[] govState,
      Map<Credential, Long> instantStake,
      long donation) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(6);
    List<byte[][]> buffered = new ArrayList<>(24);
    boolean[] indefinite = {false};
    long[] count = {0};
    try {
      utxo.scanLiveEntries(
          (txId, ix, conwayTxOutCbor) -> {
            if (txId == null || txId.length != 32) {
              throw new Unservable("UTxO key is not a 32-byte transaction id");
            }
            if (ix < 0 || ix > 0xFFFF) {
              throw new Unservable("UTxO index does not fit a Word16: " + ix);
            }
            byte[] packedKey;
            try {
              packedKey =
                  DebugEpochStateEncoder.packTxIn(
                      new DebugEpochStateEncoder.TxInView(txId, (int) ix));
            } catch (RuntimeException e) {
              throw new Unservable("UTxO key is not packable: " + e.getMessage());
            }
            byte[] packedValue;
            try {
              UtxoEntry entry = ConwayTx.decodeTxOutEntry(conwayTxOutCbor);
              packedValue = MemPackTxOutPacker.pack(entry, networkId);
            } catch (RuntimeException e) {
              throw new Unservable(
                  "UTxO entry "
                      + HexFormat.of().formatHex(txId)
                      + "#"
                      + ix
                      + " is not packable: "
                      + e.getMessage());
            }
            count[0]++;
            if ((count[0] & (UTXO_SCAN_YIELD_EVERY - 1)) == 0) {
              Thread.yield();
            }
            if (!indefinite[0] && buffered.size() < 24) {
              buffered.add(new byte[][] {packedKey, packedValue});
              return;
            }
            if (!indefinite[0]) {
              indefinite[0] = true;
              DebugEpochStateEncoder.beginUtxoMap(w, 24);
              for (byte[][] e : buffered) {
                DebugEpochStateEncoder.writeUtxoEntry(w, e[0], e[1]);
              }
              buffered.clear();
            }
            DebugEpochStateEncoder.writeUtxoEntry(w, packedKey, packedValue);
            if (w.size() > maxSectionBytes) {
              throw new Unservable(
                  "UTxO section exceeds " + maxSectionBytes + " bytes after " + count[0]
                      + " entries");
            }
          });
    } catch (Unservable e) {
      throw e;
    } catch (RuntimeException e) {
      throw new Unservable("UTxO scan failed: " + e.getMessage());
    }
    if (!indefinite[0]) {
      DebugEpochStateEncoder.beginUtxoMap(w, buffered.size());
      for (byte[][] e : buffered) {
        DebugEpochStateEncoder.writeUtxoEntry(w, e[0], e[1]);
      }
    }
    long size = indefinite[0] ? 24 : buffered.size();
    if (w.size() > maxSectionBytes) {
      throw new Unservable("UTxO section exceeds " + maxSectionBytes + " bytes");
    }
    DebugEpochStateEncoder.finishUtxoState(
        w, size, deposited, fees, govState, instantStake, donation);
    if (w.size() > maxSectionBytes) {
      throw new Unservable("UTxO section exceeds " + maxSectionBytes + " bytes");
    }
    return w.toByteArray();
  }
}
