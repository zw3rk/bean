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

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchSendObservers;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.node.relay.LoggingChainReader;
import com.zw3rk.bean.observability.trace.TraceEvents;
import java.util.function.Supplier;

/**
 * N2N locli listeners for BlockFetch server sends and ChainSync header announces. Installed once
 * from {@link StorageStage}, before authenticated relay clients dial. Both holders stay no-ops
 * until {@link #install}, and the trace
 * payload is built inside {@link LocliTraceHookup#emit(Supplier)} so a disabled trace does not
 * encode a hash or read the tip. N2C and the capture BlockFetch server do not consult them.
 */
public final class LocliN2nTrace {

  private LocliN2nTrace() {}

  /** Publish the N2N send and announce listeners for this process. */
  public static void install() {
    BlockFetchSendObservers.install(LocliN2nTrace::sendObserver);
    LoggingChainReader.setHeaderAnnounce(LocliN2nTrace::announce);
  }

  /** Test seam: both holders back to no-op. */
  public static void reset() {
    BlockFetchSendObservers.reset();
    LoggingChainReader.setHeaderAnnounce(null);
  }

  private static BlockFetchServer.SendObserver sendObserver(String remoteLabel) {
    return new BlockFetchServer.SendObserver() {
      @Override
      public void sendingBlock(byte[] blockHash) {
        LocliTraceHookup.emit(
            () ->
                TraceEvents.blockFetchServerSendBlock(
                    TraceEvents.peer(remoteLabel),
                    blockHash == null || blockHash.length == 0
                        ? "GenesisHash"
                        : LocliTraceHookup.hex(blockHash)));
      }
    };
  }

  /**
   * One served header: the rising edge with {@code risingEdge: true} (what locli counts as the
   * announce) immediately followed by its falling-edge twin without the key — exactly the pair
   * the upstream node traces per update. Both lines are built inside the supplier, so a disabled
   * trace neither reads the tip nor encodes a hash.
   */
  private static void announce(
      Point header, boolean blockingRead, Supplier<Tip> tipSupplier, String peerLabel) {
    LocliTraceHookup.emit(
        () -> {
          Tip tip = tipSupplier.get();
          return TraceEvents.serverHeaderUpdate(
              addBlock(header),
              blockingRead,
              tip.point().slotNo(),
              tipBlock(tip),
              tip.blockNo(),
              TraceEvents.peer(peerLabel));
        });
    LocliTraceHookup.emit(
        () -> {
          Tip tip = tipSupplier.get();
          return TraceEvents.serverHeaderFallingEdge(
              addBlock(header),
              blockingRead,
              tip.point().slotNo(),
              tipBlock(tip),
              tip.blockNo(),
              TraceEvents.peer(peerLabel));
        });
  }

  /** Served header as {@code <64 lowercase hex>@<slot>}. Origin is the SendBlock sentinel. */
  private static String addBlock(Point header) {
    if (header.isOrigin() || header.hash().length == 0) {
      return "GenesisHash@" + header.slotNo();
    }
    return LocliTraceHookup.hex(header.hash()) + "@" + header.slotNo();
  }

  /** Tip header hash hex. Origin renders as {@code genesis}, not {@code GenesisHash}. */
  private static String tipBlock(Tip tip) {
    Point point = tip.point();
    if (point.isOrigin() || point.hash().length == 0) {
      return "genesis";
    }
    return LocliTraceHookup.hex(point.hash());
  }
}
