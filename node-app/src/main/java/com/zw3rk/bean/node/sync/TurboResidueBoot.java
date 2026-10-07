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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.HeaderMonitor;
import com.zw3rk.bean.node.PraosParams;
import com.zw3rk.bean.node.TurboResidueNonceCheckpoint;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ChainDb;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Boot glue: opt-in TURBO catch-up over the settled residue of a snapshot boot, run once before the
 * live follower starts (lode/plan/turbo-snapshot-residue.md). Encapsulated here so {@code
 * FullNodeMain}'s boot sequence adds a single guarded call, and the guards/wiring stay reviewable
 * in one place.
 *
 * <p><b>Opt-in + default-OFF.</b> Enabled only by {@code BEAN_TURBO_RESIDUE=1}. With the flag unset
 * (the default), {@link #maybeRunSinglePeer} is an immediate no-op — the live producer's boot is
 * byte-for-byte unchanged. This is <b>experimental and owner-gated</b>: it advances live state
 * (ChainDb + LSM UTxO + Praos nonce) in bulk before the follower, so it must clear a mainnet soak
 * (handoff parity vs a conventional catch-up) before being enabled on a producer.
 *
 * <p><b>Two follow paths, one goal — the nonce sits at T−k at handoff.</b> The follower's leader
 * election needs the epoch nonce folded through every settled header S→T−k, else it forges on a
 * stale-epoch η. The two paths carry the nonce differently, so turbo hands it off differently:
 *
 * <ul>
 *   <li><b>Single-peer ({@code --target})</b> — the nonce lives in one {@link HeaderMonitor};
 *       {@link #maybeRunSinglePeer} folds the settled headers through it as turbo stores them, so
 *       at handoff the monitor's η sits at T−k where the follower continues.
 *   <li><b>Multi-peer ({@code --peers}/{@code --ledger-peers}, the mainnet producer topology)</b> —
 *       the nonce lives in per-peer {@code PeerHeaderValidator}s seeded on boot from a {@link
 *       PraosNonceCheckpoint}. {@link #maybeRunMultiPeer} therefore writes that checkpoint at T−k
 *       ({@link TurboResidueNonceCheckpoint}) so the next {@code --peers} boot seeds every
 *       validator + {@code LiveEpochNonce} at the handoff η — exactly the #78 resume path.
 * </ul>
 */
public final class TurboResidueBoot {

  private static final System.Logger LOG = System.getLogger(TurboResidueBoot.class.getName());

  private TurboResidueBoot() {}

  /** Whether the opt-in flag is set ({@code BEAN_TURBO_RESIDUE=1}/{@code true}). */
  public static boolean enabled() {
    return enabled(System::getenv);
  }

  /** {@link #enabled()} over an injectable environment lookup (the test seam). */
  static boolean enabled(UnaryOperator<String> env) {
    String v = env.apply("BEAN_TURBO_RESIDUE");
    return v != null && (v.equals("1") || v.equalsIgnoreCase("true"));
  }

  /** Runs the bulk fetch engine over a store. The seam lets a test supply an in-process span. */
  @FunctionalInterface
  interface CatchUpEngine {
    TurboResidueCatchUp.Result run(
        TurboResidueCatchUp.Config config, SyncStore store, Point snapshotPoint);
  }

  private static final CatchUpEngine FETCH_ENGINE =
      (config, store, snapshotPoint) -> new TurboResidueCatchUp(config).run(store, snapshotPoint);

  /**
   * Run the settled-residue catch-up for the SINGLE-PEER follow path, if opted in and applicable.
   * Best-effort: any failure logs and returns — turbo is an optimisation, never a boot dependency,
   * so the follower always takes over (and re-validates the volatile tail, and any residue turbo
   * did not reach).
   *
   * @param singlePeerFollow whether the node follows one {@code --target} (the HeaderMonitor path)
   * @param targetHost the single upstream relay host
   * @param targetPort the single upstream relay port
   * @param networkMagic the network magic
   * @param snapshotStateBytes the loaded snapshot state (null ⇒ not a snapshot boot ⇒ skip)
   * @param snapshotPoint the snapshot chain point S (the header stream resumes here)
   * @param securityParam k — the settled/volatile boundary depth (blocks)
   * @param chainDb the live block store to advance
   * @param snapshotUtxo the live UTxO (must be a {@link SnapshotUtxoLsm} to advance)
   * @param headerMonitor the single-peer nonce folder (null ⇒ no nonce handoff ⇒ skip)
   */
  public static void maybeRunSinglePeer(
      boolean singlePeerFollow,
      String targetHost,
      int targetPort,
      long networkMagic,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      long securityParam,
      ChainDb chainDb,
      LiveUtxo snapshotUtxo,
      HeaderMonitor headerMonitor) {
    maybeRunSinglePeer(
        singlePeerFollow,
        targetHost,
        targetPort,
        networkMagic,
        snapshotStateBytes,
        snapshotPoint,
        securityParam,
        chainDb,
        snapshotUtxo,
        headerMonitor,
        System::getenv,
        FETCH_ENGINE);
  }

  static void maybeRunSinglePeer(
      boolean singlePeerFollow,
      String targetHost,
      int targetPort,
      long networkMagic,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      long securityParam,
      ChainDb chainDb,
      LiveUtxo snapshotUtxo,
      HeaderMonitor headerMonitor,
      UnaryOperator<String> env,
      CatchUpEngine engine) {
    if (!enabled(env)) {
      return; // default-OFF: the live boot path is unchanged
    }
    if (snapshotStateBytes == null || snapshotPoint == null || snapshotPoint.isOrigin()) {
      return; // not a snapshot boot — from-genesis already turbos; nothing to catch up here
    }
    if (!singlePeerFollow) {
      return; // the multi-peer follow is handled by maybeRunMultiPeer (writes the nonce checkpoint)
    }
    if (!(snapshotUtxo instanceof SnapshotUtxoLsm lsm) || headerMonitor == null) {
      LOG.log(
          System.Logger.Level.INFO,
          "[turbo-residue] no LSM UTxO / header monitor to advance — skipping (the follower catches"
              + " up serially)");
      return;
    }
    try {
      // The witness verifier: a MultiEraReplay's per-signature libsodium pass, across cores.
      MultiEraReplay replay = new MultiEraReplay(2_000_000L);
      ResidueLedgerStore store =
          new ResidueLedgerStore(
              chainDb,
              lsm,
              ResidueLedgerStore.batchVerifier(replay),
              raw -> headerMonitor.check(conwayHeaderBytes(raw)), // fold the Praos nonce per header
              snapshotPoint);
      TurboResidueCatchUp.Config cfg =
          TurboResidueCatchUp.Config.forNetwork(
              List.of(new FromGenesisSync.Peer(targetHost, targetPort)),
              networkMagic,
              21600, // Byron slots/epoch — only used for a Byron arm, which a Conway residue never
              // has
              securityParam);
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "[turbo-residue] EXPERIMENTAL bulk catch-up over the settled residue from snapshot"
                  + " slot %d via %s:%d (k=%d)",
              snapshotPoint.slotNo(), targetHost, targetPort, securityParam));
      engine.run(cfg, store, snapshotPoint);
    } catch (RuntimeException e) {
      logAbort("", e);
    }
  }

  /**
   * Run the settled-residue catch-up for the MULTI-PEER follow path ({@code --peers}), if opted in
   * and applicable. Bulk-fetches + witness-verifies the settled residue and advances the ChainDb +
   * LSM UTxO exactly as the single-peer path does, then — the multi-peer nonce handoff — writes a
   * {@link PraosNonceCheckpoint} at the handoff tip T−k ({@link TurboResidueNonceCheckpoint}),
   * folding the settled headers through the same {@code PeerHeaderValidator} engine the follow
   * validators use. So the {@code followMultiPeer} boot that follows this call reads that
   * checkpoint (its normal #78 resume read) and seeds every per-peer validator + {@code
   * LiveEpochNonce} at the correct η.
   *
   * <p>Best-effort: any failure logs and returns — turbo is an optimisation, never a boot
   * dependency, so {@code followMultiPeer} always takes over. When the checkpoint is refused (a
   * seed gap) or not written, the follower falls back to its normal seed (snapshot re-derivation
   * over the contiguous chain, or a prior checkpoint) — never a silently-wrong η.
   *
   * @param peers the {@code host:port} follow set — also the turbo bulk-fetch peer set
   * @param networkMagic the network magic
   * @param network the network name (for the epoch schedule the nonce fold ticks over)
   * @param snapshotStateBytes the loaded snapshot state (null ⇒ not a snapshot boot ⇒ skip)
   * @param snapshotPoint the snapshot chain point S (the seed the settled fold starts from)
   * @param praos the genesis Praos constants: k is the settled/volatile boundary depth (blocks),
   *     and the nonce checkpoint freezes the candidate nonce at their {@code ⌈4k/f⌉} (KGP-RESIDUE)
   * @param chainDb the live block store to advance (its tip after the run IS the handoff point)
   * @param dbDir the per-node state dir — the checkpoint lives at {@code <dbDir>/praos-nonce}, the
   *     same path {@code followMultiPeer} reads (honouring {@code --db-dir}, FX4)
   * @param snapshotUtxo the live UTxO (must be a {@link SnapshotUtxoLsm} to advance)
   */
  public static void maybeRunMultiPeer(
      List<String> peers,
      long networkMagic,
      String network,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      PraosParams praos,
      ChainDb chainDb,
      Path dbDir,
      LiveUtxo snapshotUtxo) {
    maybeRunMultiPeer(
        peers,
        networkMagic,
        network,
        snapshotStateBytes,
        snapshotPoint,
        praos,
        chainDb,
        dbDir,
        snapshotUtxo,
        System::getenv,
        FETCH_ENGINE);
  }

  static void maybeRunMultiPeer(
      List<String> peers,
      long networkMagic,
      String network,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      PraosParams praos,
      ChainDb chainDb,
      Path dbDir,
      LiveUtxo snapshotUtxo,
      UnaryOperator<String> env,
      CatchUpEngine engine) {
    if (!enabled(env)) {
      return; // default-OFF: the live boot path is unchanged
    }
    if (snapshotStateBytes == null || snapshotPoint == null || snapshotPoint.isOrigin()) {
      return; // not a snapshot boot — from-genesis multi-peer seeds from its own fold, not a
      // snapshot
    }
    if (peers == null || peers.isEmpty()) {
      return; // no peers to bulk-fetch from
    }
    if (!(snapshotUtxo instanceof SnapshotUtxoLsm lsm)) {
      LOG.log(
          System.Logger.Level.INFO,
          "[turbo-residue] no LSM UTxO to advance — skipping (the follower catches up serially)");
      return;
    }
    List<FromGenesisSync.Peer> fetchPeers = parsePeers(peers);
    if (fetchPeers.isEmpty()) {
      LOG.log(
          System.Logger.Level.INFO,
          "[turbo-residue] no parseable peers for the bulk fetch — skipping");
      return;
    }
    try {
      MultiEraReplay replay = new MultiEraReplay(2_000_000L);
      // The multi-peer nonce is NOT folded during the store (unlike single-peer's HeaderMonitor):
      // it
      // is written as a PraosNonceCheckpoint AFTER the run, folding the on-disk chain S→T−k — so
      // the
      // handoff is crash-robust (re-reads the whole contiguous chain, not a store-coupled fold).
      ResidueLedgerStore store =
          new ResidueLedgerStore(
              chainDb, lsm, ResidueLedgerStore.batchVerifier(replay), raw -> {}, snapshotPoint);
      TurboResidueCatchUp.Config cfg =
          TurboResidueCatchUp.Config.forNetwork(
              fetchPeers, networkMagic, 21600, praos.securityParam());
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "[turbo-residue] EXPERIMENTAL multi-peer bulk catch-up over the settled residue from"
                  + " snapshot slot %d via %d peer(s) (k=%d)",
              snapshotPoint.slotNo(), fetchPeers.size(), praos.securityParam()));
      TurboResidueCatchUp.Result result = engine.run(cfg, store, snapshotPoint);
      if (!result.ran() || store.storedBlocks() == 0) {
        return; // nothing settled to hand off — the follower does the whole gap + its own seed
      }
      writeMultiPeerNonceCheckpoint(
          chainDb, dbDir, network, praos, snapshotStateBytes, snapshotPoint.hash());
    } catch (RuntimeException e) {
      logAbort("multi-peer ", e);
    }
  }

  /**
   * WS79 (WS77-REVIEW F6): a turbo-residue catch-up abort is loud — WARNING, naming which path
   * aborted, the cause, and the remedy — not the INFO this used to be, which sits below a node's
   * default console routing (INFO goes to stdout; only WARNING/ERROR reach stderr). The abort
   * itself stays benign by design: turbo is an optimisation, never a boot dependency, so the
   * follower always takes over and replays this residue normally.
   *
   * @param phase {@code ""} for the single-peer path, {@code "multi-peer "} for the other
   * @param cause the exception the catch-up run threw
   */
  static void logAbort(String phase, RuntimeException cause) {
    LOG.log(
        System.Logger.Level.WARNING,
        "[turbo-residue] "
            + phase
            + "catch-up aborted ("
            + cause.getMessage()
            + ") — no action needed: the follower takes over and replays this residue normally");
  }

  /**
   * Fold the settled residue's headers from the snapshot seed and write the multi-peer nonce
   * checkpoint at the turbo handoff tip (the ChainDb tip after the bulk run). Seeds from the
   * snapshot η/epoch/op-cert — the fold is deterministic from there, and a refusal (seed gap, e.g.
   * a pruned db) simply leaves any prior checkpoint intact for the follower to fall back on.
   */
  private static void writeMultiPeerNonceCheckpoint(
      ChainDb chainDb,
      Path dbDir,
      String network,
      PraosParams praos,
      byte[] snapshotStateBytes,
      byte[] snapshotHash) {
    PraosNonces snapNonces = SnapshotLoader.loadNonces(snapshotStateBytes);
    long snapshotEpoch = SnapshotLoader.loadEpoch(snapshotStateBytes);
    Map<String, Long> snapOcert = SnapshotLoader.loadOcertCounters(snapshotStateBytes);
    EpochSchedule epochs = EpochSchedule.forNetwork(network);
    // KGP-RESIDUE: ⌈4k/f⌉ from the genesis f — it was 80·k, which is the window only at f = 1/20.
    long stabilityWindow = praos.randomnessStabilisationWindow();
    Path checkpointFile = PraosNonceCheckpoint.defaultPath(dbDir);
    TurboResidueNonceCheckpoint.writeAtHandoff(
        chainDb,
        snapNonces,
        snapshotEpoch,
        snapOcert,
        snapshotHash, // the snapshot base — the point the first stored residue block links onto
        Long.MIN_VALUE, // the snapshot base is unstored — fold from the store's earliest block
        epochs,
        stabilityWindow,
        checkpointFile);
  }

  /** Parse {@code host:port} follow strings into bulk-fetch peers (unparseable ones dropped). */
  private static List<FromGenesisSync.Peer> parsePeers(List<String> hostPorts) {
    List<FromGenesisSync.Peer> out = new ArrayList<>();
    for (String hp : hostPorts) {
      int c = hp.lastIndexOf(':');
      if (c <= 0) {
        continue;
      }
      String host = hp.substring(0, c);
      if (host.startsWith("[") && host.endsWith("]")) {
        host = host.substring(1, host.length() - 1); // strip [ipv6] brackets
      }
      try {
        out.add(new FromGenesisSync.Peer(host, Integer.parseInt(hp.substring(c + 1))));
      } catch (NumberFormatException skip) {
        // a non-numeric port → drop this peer
      }
    }
    return out;
  }

  /** The Conway header bytes ({@code eraBlock[0]}) of an era-tagged segwit block. */
  private static byte[] conwayHeaderBytes(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader(); // [arm, eraBlock]
    r.readUInt(); // arm
    r.readArrayHeader(); // eraBlock = [header, bodies, witnessSets, aux, invalid?]
    return r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }
}
