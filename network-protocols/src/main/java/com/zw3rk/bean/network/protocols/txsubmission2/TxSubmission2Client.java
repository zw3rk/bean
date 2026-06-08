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
package com.zw3rk.bean.network.protocols.txsubmission2;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Initiator side of TxSubmission2 — the tx <em>provider</em>: we offer our mempool to a peer that
 * pulls from it. Sends {@link TxSubmission2Message.Init} first, then answers each request the
 * consumer ({@link TxSubmission2Server}) drives: acknowledge the oldest announced txids, announce up
 * to {@code reqNo} fresh ones from the {@link TxProvider}, and serve the full transactions on
 * demand.
 *
 * <p>Per-peer state is the mempool cursor (how far we have announced) and a FIFO of
 * announced-but-unacknowledged entries (keyed by txid for {@code MsgRequestTxs} lookup). On a
 * blocking request with nothing left to offer we answer {@link TxSubmission2Message.Done}; a live
 * relay would instead hold the reply open until its mempool grows. Run {@link #run} on its own
 * (virtual) thread.
 */
public final class TxSubmission2Client {

  private final MuxChannel channel;
  private final TxProvider provider;
  private int cursor; // mempool index of the next entry to announce
  // announced-not-acknowledged entries in FIFO (announce) order, keyed by hex txid for lookup
  private final LinkedHashMap<String, TxProvider.Entry> outstanding = new LinkedHashMap<>();

  public TxSubmission2Client(MuxChannel channel, TxProvider provider) {
    this.channel = channel;
    this.provider = provider;
  }

  /** Announce + serve our mempool until the peer is done or the channel closes. */
  public void run() {
    channel.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    while (true) {
      TxSubmission2Message request;
      try {
        request = channel.receive(TxSubmission2::decode);
      } catch (MuxException closed) {
        return; // peer disconnected
      }
      switch (request) {
        case TxSubmission2Message.RequestTxIds r -> {
          if (!announce(r)) {
            return; // we answered Done
          }
        }
        case TxSubmission2Message.RequestTxs r -> serve(r);
        // The consumer never sends these to us; treat as end-of-conversation.
        case TxSubmission2Message.Init ignored -> {
          return;
        }
        case TxSubmission2Message.ReplyTxIds ignored -> {
          return;
        }
        case TxSubmission2Message.ReplyTxs ignored -> {
          return;
        }
        case TxSubmission2Message.Done ignored -> {
          return;
        }
      }
    }
  }

  /** Acknowledge then announce; returns false when we answered {@code Done} (nothing left). */
  private boolean announce(TxSubmission2Message.RequestTxIds request) {
    Iterator<String> oldest = outstanding.keySet().iterator();
    for (int i = 0; i < request.ackNo() && oldest.hasNext(); i++) {
      oldest.next();
      oldest.remove();
    }
    List<TxProvider.Entry> fresh = provider.entriesFrom(cursor, request.reqNo());
    if (request.blocking() && fresh.isEmpty()) {
      channel.send(TxSubmission2.encode(new TxSubmission2Message.Done()));
      return false;
    }
    List<TxSubmission2Message.TxIdAndSize> announced = new ArrayList<>(fresh.size());
    for (TxProvider.Entry e : fresh) {
      cursor++;
      outstanding.put(key(e.txId()), e);
      announced.add(new TxSubmission2Message.TxIdAndSize(e.txId(), e.size()));
    }
    channel.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(announced)));
    return true;
  }

  private void serve(TxSubmission2Message.RequestTxs request) {
    List<byte[]> txs = new ArrayList<>(request.txIds().size());
    for (byte[] txId : request.txIds()) {
      TxProvider.Entry e = outstanding.get(key(txId));
      if (e != null) {
        txs.add(e.tx()); // a tx we no longer hold is simply omitted (allowed)
      }
    }
    channel.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(txs)));
  }

  private static String key(byte[] txId) {
    return HexFormat.of().formatHex(txId);
  }
}
