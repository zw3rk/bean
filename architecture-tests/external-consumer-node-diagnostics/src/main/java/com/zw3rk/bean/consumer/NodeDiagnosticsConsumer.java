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
package com.zw3rk.bean.consumer;

import com.zw3rk.bean.diagnostics.BlockDiagnostics;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics;
import com.zw3rk.bean.diagnostics.EtaDiagnostics;
import com.zw3rk.bean.diagnostics.Phase2Diagnostics;
import com.zw3rk.bean.diagnostics.UtxoDiagnostics;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalInt;
import java.util.OptionalLong;

/** Compile-only proof that every supported diagnostic facade exposes a JDK-shaped signature. */
public final class NodeDiagnosticsConsumer {

  private NodeDiagnosticsConsumer() {}

  public static void compileAgainstSupportedSurface() throws Exception {
    UtxoDiagnostics health = UtxoDiagnostics.check(OptionalLong.of(1), OptionalLong.of(2), 10);
    CheckpointDiagnostics.ByteDiff difference =
        CheckpointDiagnostics.compare(new byte[] {1}, new byte[] {1});
    EtaDiagnostics.NonceState nonces =
        new EtaDiagnostics.NonceState(
            new byte[0], new byte[0], new byte[0], new byte[0], new byte[0]);
    Phase2Diagnostics.DataArguments arguments =
        new Phase2Diagnostics.DataArguments(List.of(new byte[] {0}));
    CheckpointDiagnostics.RealDbSoakRequest soak =
        new CheckpointDiagnostics.RealDbSoakRequest(
            Path.of("immutable"),
            Path.of("snapshot"),
            "preprod",
            Path.of("work"),
            2160,
            1024 * 1024,
            1024 * 1024,
            100,
            1024 * 1024,
            10_000,
            1,
            2,
            3,
            false);
    EtaDiagnostics.HeaderContribution contribution =
        new EtaDiagnostics.HeaderContribution(7, 1, new byte[32], new byte[64], new byte[32]);
    EtaDiagnostics.RefoldRequest refold =
        new EtaDiagnostics.RefoldRequest(
            Path.of("immutable"), new byte[32], 100, 10, 0.05, 100, List.of(contribution));
    Phase2Diagnostics.RcaRequest rca =
        new Phase2Diagnostics.RcaRequest(
            Path.of("immutable"), new byte[32], 0, 10, 1024, 100, "preprod", OptionalInt.of(9));
    EtaDiagnostics.ImmutableTip immutableTip =
        EtaDiagnostics.inspectImmutable(Path.of("immutable"), 100).orElse(null);
    EtaDiagnostics.Transition transition =
        new EtaDiagnostics.Transition(
            1, new byte[32], 100, OptionalLong.empty(), EtaDiagnostics.TransitionSource.PEER);
    byte[] eta0 = EtaDiagnostics.initialNonce(new byte[] {1});
    Phase2Diagnostics.CaptureRequest capture =
        new Phase2Diagnostics.CaptureRequest(
            Path.of("immutable"), List.of(new byte[32]), 0, 10, 1024, 100);
    CheckpointDiagnostics.RealDbSoakResult soakResult =
        CheckpointDiagnostics.runRealDbSoak(soak, System.out, event -> {});
    CheckpointDiagnostics.RealDbSoakEvent soakEvent =
        new CheckpointDiagnostics.ImmutableFrontier(1, OptionalLong.of(0), 0, 0);
    EtaDiagnostics.RefoldObserver refoldObserver =
        new EtaDiagnostics.RefoldObserver() {
          @Override
          public void onTransition(EtaDiagnostics.Transition observed) {}

          @Override
          public void onStoreFolded(EtaDiagnostics.RefoldResult stored) {}
        };
    EtaDiagnostics.PeerHeaderStream peerHeaders = sink -> sink.accept(contribution);
    EtaDiagnostics.RefoldResult refoldResult =
        EtaDiagnostics.refoldStreaming(refold, refoldObserver, peerHeaders);
    Phase2Diagnostics.RcaReport rcaReport = Phase2Diagnostics.analyzeImmutable(rca, System.out);
    Phase2Diagnostics.RcaArtifacts artifacts = rcaReport.artifacts();
    Phase2Diagnostics.CaptureReport captured =
        Phase2Diagnostics.captureTransactions(capture, System.out);
    Phase2Diagnostics.CaptureReport scanOrdered =
        Phase2Diagnostics.captureTransactionsInScanOrder(capture, System.out);
    Phase2Diagnostics.TransactionArtifact transactionArtifact =
        new Phase2Diagnostics.TransactionArtifact(
            java.util.HexFormat.of().formatHex(new byte[32]), new byte[] {1});
    Phase2Diagnostics.NamedArtifact namedArtifact =
        new Phase2Diagnostics.NamedArtifact("script.flat", new byte[] {1});
    byte[] byronHash =
        BlockDiagnostics.byronBlockHash(
            java.util.HexFormat.of()
                .parseHex(
                    "82008385015820d4b8de7a11d929a323373cbab6c1a9bdc931beffff11db111cf9d57356ee"
                        + "19375820afc0da64183bf2664f3d4eec7238d524ba607faeeab24fc100eb861dba"
                        + "69971b8200810081a09fff81a0"));
    String banner =
        EtaDiagnostics.scheduleProbeBanner(
            new byte[0],
            0,
            1,
            BigInteger.ONE,
            BigInteger.TEN,
            BigInteger.ONE,
            BigInteger.valueOf(20));

    if (health.isInvariantViolated()
        || !difference.identical()
        || nonces.epoch().length != 0
        || arguments.values().isEmpty()
        || soak.volatileDepth() == 0
        || soakResult.detail().isEmpty()
        || soakEvent == null
        || refold.continuation().isEmpty()
        || refoldResult.storedBlocksFolded() < 0
        || transition.legacyLine().isEmpty()
        || refoldResult.transitionDetails().size() < 0
        || eta0.length != 32
        || rca.maxTransactions() == 0
        || rcaReport.transactionsScanned() < 0
        || artifacts.producers().size() < 0
        || artifacts.analysis().length() < 0
        || captured.captured().size() < 0
        || scanOrdered.captured().size() < 0
        || transactionArtifact.bytes().length == 0
        || namedArtifact.bytes().length == 0
        || (immutableTip != null && immutableTip.blocksVisited() < 0)
        || byronHash.length != 32
        || banner.isEmpty()) {
      throw new AssertionError("unreachable compile fixture guard");
    }
  }
}
