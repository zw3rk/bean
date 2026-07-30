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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Keeps production outbound peer selection behind the immutable zw3rk network provider boundary. */
final class PeerSelectionOutboundNetworkBoundaryTest {

  private static final String SOURCE_ROOT =
      "sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/";

  private static final List<BoundaryRow> REMAINING_R12_ROWS =
      List.of(
          new BoundaryRow(
              "API-R12-1392",
              "CaptureConnectionManager.java",
              "import com.zw3rk.bean.network.protocols.peerselection.MutablePeerMetrics;"),
          new BoundaryRow(
              "API-R12-1416",
              "CapturePeerConnection.java",
              "import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;"),
          new BoundaryRow(
              "API-R12-1417",
              "CapturePeerConnection.java",
              "import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;"),
          new BoundaryRow(
              "API-R12-1420",
              "CapturePeerConnection.java",
              "import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;"),
          new BoundaryRow(
              "API-R12-1421",
              "CapturePeerConnection.java",
              "import com.zw3rk.bean.network.protocols.peerselection.MutablePeerMetrics;"),
          new BoundaryRow(
              "API-R12-1425",
              "CapturePeerConnection.java",
              "import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;"),
          new BoundaryRow(
              "API-R12-1437",
              "PeerSelectionOutbound.java",
              "import com.zw3rk.bean.network.protocols.peerselection.MutablePeerMetrics;"),
          new BoundaryRow(
              "API-R12-1438",
              "PeerSelectionOutbound.java",
              "import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionLoop;"),
          new BoundaryRow(
              "API-R12-1447",
              "SentryFollower.java",
              "import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;"),
          new BoundaryRow(
              "API-R12-1448",
              "SentryFollower.java",
              "import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;"),
          new BoundaryRow(
              "API-R12-1455",
              "SentryFollower.java",
              "import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;"),
          new BoundaryRow(
              "API-R12-1458",
              "SentryFollower.java",
              "import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;"),
          new BoundaryRow(
              "API-R12-1460",
              "SentryFollower.java",
              "import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;"));

  @Test
  void outboundUsesOnlyReviewedNetworkProviderFacades() throws IOException {
    Path repository = repositoryRoot();
    List<String> violations = new ArrayList<>();
    for (BoundaryRow row : REMAINING_R12_ROWS) {
      Path file = repository.resolve(SOURCE_ROOT + row.file());
      if (Files.exists(file) && Files.readString(file).contains(row.forbidden())) {
        violations.add(row.id() + "=" + row.file() + ":" + row.forbidden());
      }
    }
    assertTrue(
        violations.isEmpty(),
        () -> "sentry outbound still names private network implementation types: " + violations);
    assertFalse(
        Files.exists(repository.resolve(SOURCE_ROOT + "SentryFollower.java")),
        "API-R12-1447/1448/1455/1458/1460: the superseded legacy follower must be retired");

    String outbound =
        Files.readString(repository.resolve(SOURCE_ROOT + "PeerSelectionOutbound.java"));
    for (String facade :
        List.of("OutboundN2nCaptureTransport", "PeerDeliveryObserver", "PeerSelectionRuntime")) {
      assertEquals(
          1,
          outbound
              .lines()
              .filter(
                  line ->
                      line.equals(
                          "import com.zw3rk.bean.network.protocols.api." + facade + ";"))
              .count(),
          () -> "PeerSelectionOutbound.java must import exactly one " + facade + " facade");
    }
  }

  private static Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null && !Files.isDirectory(current.resolve("sentry-protocol"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return current;
  }

  private record BoundaryRow(String id, String file, String forbidden) {}
}
