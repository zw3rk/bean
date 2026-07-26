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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.commons.json.BoundedJson;
import com.zw3rk.bean.diagnostics.EtaDiagnostics;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Offline epoch-nonce refold over a copied immutable store, optionally continued from an
 * operator-trusted peer.
 */
public final class EtaRefoldMain {

  private static final int MAX_GENESIS_BYTES = 16 * 1024 * 1024;
  private static final long MAX_STORED_BLOCKS = 100_000_000L;

  private EtaRefoldMain() {}

  public static void main(String[] args) throws Exception {
    Path immutableDirectory = null;
    Path genesisFile = null;
    String peer = null;
    long stopSlot = Long.MAX_VALUE;
    for (int index = 0; index < args.length - 1; index++) {
      switch (args[index]) {
        case "--immutable" -> immutableDirectory = Path.of(args[++index]);
        case "--shelley-genesis" -> genesisFile = Path.of(args[++index]);
        case "--peer" -> peer = args[++index];
        case "--stop-slot" -> stopSlot = Long.parseLong(args[++index]);
        default -> {}
      }
    }
    if (immutableDirectory == null || genesisFile == null) {
      System.err.println(
          "usage: EtaRefoldMain --immutable <dir> --shelley-genesis <file>"
              + " [--peer host:port:magic --stop-slot N]");
      System.exit(2);
    }

    byte[] genesisBytes = readGenesis(genesisFile);
    GenesisParameters genesis = parseGenesis(genesisBytes);
    byte[] eta0 = EtaDiagnostics.initialNonce(genesisBytes);
    System.out.printf(
        "η-refold: η₀=%s epochLength=%d k=%d f=%s%n",
        HexFormat.of().formatHex(eta0),
        genesis.epochLength(),
        genesis.securityParameter(),
        genesis.activeSlotCoefficient());

    Optional<EtaDiagnostics.ImmutableTip> tip =
        EtaDiagnostics.inspectImmutable(immutableDirectory, MAX_STORED_BLOCKS);
    System.out.printf(
        "chain copy: %d block(s), tip %s%n",
        tip.map(EtaDiagnostics.ImmutableTip::blocksVisited).orElse(0L),
        tip.map(
                value ->
                    "slot "
                        + value.slot()
                        + " block "
                        + value.blockNo()
                        + " hash "
                        + HexFormat.of().formatHex(value.hash()))
            .orElse("(empty)"));

    var request =
        new EtaDiagnostics.RefoldRequest(
            immutableDirectory,
            eta0,
            genesis.epochLength(),
            genesis.securityParameter(),
            genesis.activeSlotCoefficient(),
            MAX_STORED_BLOCKS,
            List.of());
    EtaDiagnostics.PeerHeaderStream peerStream =
        peer == null || tip.isEmpty()
            ? sink -> {}
            : peerStream(peer, stopSlot, tip.orElseThrow(), System.out, System.err);
    EtaDiagnostics.RefoldResult result =
        EtaDiagnostics.refoldStreaming(
            request,
            new EtaDiagnostics.RefoldObserver() {
              @Override
              public void onTransition(EtaDiagnostics.Transition transition) {
                System.out.println(transition.legacyLine());
              }

              @Override
              public void onStoreFolded(EtaDiagnostics.RefoldResult stored) {
                System.out.printf(
                    "store fold: %d block(s); epoch %d η=%s%n",
                    stored.storedBlocksFolded(),
                    stored.currentEpoch(),
                    HexFormat.of().formatHex(stored.nonces().epoch()));
              }
            },
            peerStream);

    System.out.printf(
        "final: epoch %d η=%s; next-epoch η frozen=%s (candidate=%s)%n",
        result.currentEpoch(),
        HexFormat.of().formatHex(result.nonces().epoch()),
        result.nextEpochNonceFrozen() ? "yes" : "no",
        HexFormat.of().formatHex(result.nextEpochNonce()));
  }

  private static EtaDiagnostics.PeerHeaderStream peerStream(
      String peer,
      long stopSlot,
      EtaDiagnostics.ImmutableTip storedTip,
      PrintStream out,
      PrintStream err) {
    return sink -> {
      String[] parts = peer.split(":");
      String host = parts[0];
      int port = Integer.parseInt(parts[1]);
      long magic = Long.parseLong(parts[2]);
      Point ourTip = Point.at(storedTip.slot(), storedTip.hash());
      out.printf(
          "peer continuation: %s:%d magic=%d from slot %d to stop-slot %d%n",
          host, port, magic, ourTip.slotNo(), stopSlot);
      try (Mux mux = Mux.connectTcp(host, port, 10_000)) {
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), magic);
        if (!(handshake instanceof HandshakeResult.Accepted)) {
          err.println("handshake refused: " + handshake);
          System.exit(1);
          return;
        }
        KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
        Thread.ofVirtual()
            .name("eta-refold-keepalive")
            .start(() -> KeepAliveRunner.runPeriodic(keepAlive, 0xBEA7, 20_000, () -> true));

        ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        ChainSyncMessage intersection = chainSync.findIntersect(List.of(ourTip));
        if (!(intersection instanceof ChainSyncMessage.IntersectFound found)) {
          err.println(
              "intersect NOT found at the store tip — the peer does not carry this chain: "
                  + intersection);
          System.exit(1);
          return;
        }
        if (!Arrays.equals(found.point().hash(), ourTip.hash())) {
          err.println("intersect found at a DIFFERENT point than the store tip — aborting");
          System.exit(1);
          return;
        }
        out.printf(
            "intersect found at store tip; peer tip slot %d%n", found.tip().point().slotNo());

        boolean positioned = false;
        long streamed = 0;
        byte[] lastHash = storedTip.hash();
        while (true) {
          ChainSyncMessage message = chainSync.requestNext();
          if (message instanceof ChainSyncMessage.RollBackward rollback) {
            if (!positioned && rollback.point().slotNo() == ourTip.slotNo()) {
              positioned = true;
              continue;
            }
            err.println(
                "unexpected mid-stream RollBackward to slot "
                    + rollback.point().slotNo()
                    + " — a live reorg reached the streamed range; re-run");
            System.exit(1);
            return;
          }
          ChainSyncMessage.RollForward forward = (ChainSyncMessage.RollForward) message;
          BlockHeader header = BlockHeader.decode(forward.header());
          if (!header.isParsed()) {
            err.println("unparsed era header mid-stream — aborting");
            System.exit(1);
            return;
          }
          if (!Arrays.equals(header.prevHash(), lastHash)) {
            err.printf(
                "contiguity BREAK at slot %d: prev=%s… != last=%s… — aborting%n",
                header.slot(),
                HexFormat.of().formatHex(header.prevHash()).substring(0, 16),
                HexFormat.of().formatHex(lastHash).substring(0, 16));
            System.exit(1);
            return;
          }
          if (header.slot() > stopSlot) {
            break;
          }
          sink.accept(
              new EtaDiagnostics.HeaderContribution(
                  header.era().orElseThrow().blockArm(),
                  header.slot(),
                  header.prevHash(),
                  header.vrfOutput(),
                  header.headerHash()));
          streamed++;
          lastHash = header.headerHash();
        }
        out.printf("peer continuation: folded %d streamed header(s)%n", streamed);
      }
    };
  }

  static GenesisParameters parseGenesis(byte[] bytes) {
    Object parsed = BoundedJson.parse(new String(bytes, StandardCharsets.UTF_8));
    if (!(parsed instanceof Map<?, ?> root)) {
      throw new IllegalArgumentException("shelley-genesis must be a JSON object");
    }
    return new GenesisParameters(
        number(root, "epochLength").longValueExact(),
        number(root, "securityParam").longValueExact(),
        number(root, "activeSlotsCoeff").doubleValue());
  }

  static byte[] readGenesis(Path genesisFile) throws java.io.IOException {
    long declaredSize = Files.size(genesisFile);
    if (declaredSize < 1 || declaredSize > MAX_GENESIS_BYTES) {
      throw new IllegalArgumentException(
          "raw Shelley genesis length must be in [1," + MAX_GENESIS_BYTES + "]");
    }
    try (InputStream input = Files.newInputStream(genesisFile)) {
      byte[] bytes = input.readNBytes(MAX_GENESIS_BYTES + 1);
      if (bytes.length == 0 || bytes.length > MAX_GENESIS_BYTES) {
        throw new IllegalArgumentException(
            "raw Shelley genesis length must be in [1," + MAX_GENESIS_BYTES + "]");
      }
      return bytes;
    }
  }

  private static java.math.BigDecimal number(Map<?, ?> object, String field) {
    Object value = object.get(field);
    return switch (value) {
      case Long integer -> java.math.BigDecimal.valueOf(integer);
      case Double decimal -> java.math.BigDecimal.valueOf(decimal);
      default -> throw new IllegalArgumentException(field + " must be numeric");
    };
  }

  record GenesisParameters(
      long epochLength, long securityParameter, double activeSlotCoefficient) {}
}
