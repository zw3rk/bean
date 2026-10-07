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

import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.HeaderMonitor;
import com.zw3rk.bean.node.PraosParams;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Path;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Boot glue for the settled-residue catch-up of a snapshot boot. <b>The flag does nothing.</b>
 *
 * <p>{@code BEAN_TURBO_RESIDUE=1} used to run a bulk catch-up that advanced the ChainDb and the LSM
 * UTxO directly. That bypassed the composed follow sink and checked less than the follower: the
 * stake tracker never saw the span, the multi-fork UTxO sink lost the span's spends at its first
 * publish, and the header, body and ledger checks of the follower did not run (lode/plan/
 * 2026-10-07-fast-sync-node-default.md, section 2, V6 and V7, and workstream W2). A node with a
 * wrong stake state or UTxO view forges on the wrong state.
 *
 * <p><b>Superseded by {@link SettledCatchUpBoot}</b> (workstream W4), which the boot calls instead.
 * Nothing on the node path calls this class any more. It stays only because the workstream W2 tests
 * ({@code Regression_fs_w2_turbo_residue_*}, {@code Regression_ws79_*}) pin it, and a test of an
 * earlier workstream is not edited without the owner's approval. Delete it together with those
 * tests (owner decision recorded in reports/FS-W4.md).
 */
public final class TurboResidueBoot {

  private static final System.Logger LOG = System.getLogger(TurboResidueBoot.class.getName());

  private TurboResidueBoot() {}

  /** Whether the flag is set ({@code BEAN_TURBO_RESIDUE=1}/{@code true}). */
  public static boolean enabled() {
    return enabled(System::getenv);
  }

  /** {@link #enabled()} over an injectable environment lookup (the test seam). */
  static boolean enabled(UnaryOperator<String> env) {
    String v = env.apply("BEAN_TURBO_RESIDUE");
    return v != null && (v.equals("1") || v.equalsIgnoreCase("true"));
  }

  /**
   * Runs a bulk fetch engine over a store. W4 reuses the seam. The refusal never calls it, and the
   * test hands in an engine that fails when called.
   */
  @FunctionalInterface
  interface CatchUpEngine {
    TurboResidueCatchUp.Result run(
        TurboResidueCatchUp.Config config, SyncStore store, Point snapshotPoint);
  }

  /**
   * The SINGLE-PEER ({@code --target}) boot call. With the flag set it logs one WARNING and
   * returns. Every other argument is unused: the follower catches up alone, through the composed
   * sink and with all of its checks.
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
    refuseIfSet(System::getenv, "single-peer");
  }

  /**
   * The MULTI-PEER ({@code --peers}) boot call. With the flag set it logs one WARNING and returns.
   * Every other argument is unused: the follower catches up alone, through the composed sink and
   * with all of its checks, and no nonce checkpoint is written.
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
    refuseIfSet(System::getenv, "multi-peer");
  }

  /** Test seam of {@link #maybeRunSinglePeer}: the environment and an engine that must not run. */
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
    refuseIfSet(env, "single-peer");
  }

  /** Test seam of {@link #maybeRunMultiPeer}: the environment and an engine that must not run. */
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
    refuseIfSet(env, "multi-peer");
  }

  private static void refuseIfSet(UnaryOperator<String> env, String path) {
    if (enabled(env)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "[turbo-residue] BEAN_TURBO_RESIDUE is set but ignored on the "
              + path
              + " path: the bulk catch-up bypassed the follow sink and checked less than the"
              + " follower, so it is disabled until its replacement lands. The follower catches up"
              + " normally.");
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
}
