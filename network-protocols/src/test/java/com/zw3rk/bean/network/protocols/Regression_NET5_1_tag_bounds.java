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
package com.zw3rk.bean.network.protocols;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetch;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchMessage;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchRequest;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncRequest;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitor;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorMessage;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmission;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionMessage;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * NET5-1: the mini-protocol codecs must validate the 64-bit CBOR message tag before narrowing it to
 * {@code int}. Without the bounds check a frame carrying tag {@code 2^32 + k} truncated to {@code
 * (int) tag == k} and was dispatched as the valid message {@code k} instead of raising {@link
 * ProtocolException}.
 */
final class Regression_NET5_1_tag_bounds {

  /** {@code 2^32}: the smallest tag whose low 32 bits alias a valid message tag. */
  private static final long BIG = 0x1_0000_0000L;

  /** An {@code [tag]} frame with an 8-byte uint tag (never the canonical shortest form). */
  private static CborReader reader(long tag) {
    byte[] frame = new byte[10];
    frame[0] = (byte) 0x81;
    frame[1] = (byte) 0x1b;
    for (int i = 0; i < 8; i++) {
      frame[2 + i] = (byte) (tag >>> (56 - 8 * i));
    }
    return new CborReader(MemorySegment.ofArray(frame));
  }

  private static CborReader reader(String hex) {
    int n = hex.length() / 2;
    byte[] bytes = new byte[n];
    for (int i = 0; i < n; i++) {
      bytes[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
    }
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  @Test
  void chainSyncRequestNextRejectsTruncatedTag() {
    ProtocolException e =
        assertThrows(
            ProtocolException.class,
            () -> ChainSync.decodeRequest(reader(BIG + 0)),
            "tag 2^32 must not decode as RequestNext");
    assertTrue(e.getMessage().contains("tag"), "rejection names the tag, got: " + e.getMessage());
  }

  @Test
  void chainSyncAwaitReplyRejectsTruncatedTag() {
    assertThrows(
        ProtocolException.class,
        () -> ChainSync.decode(reader(BIG + 1)),
        "tag 2^32+1 must not decode as AwaitReply");
  }

  @Test
  void blockFetchRequestRangeRejectsTruncatedTag() {
    // RequestRange needs arity 3; send [2^32, <origin>, <origin>] so only the tag is at fault.
    byte[] from = ChainSyncDoneOrigin.ORIGIN_FRAME;
    byte[] frame = new byte[2 + 8 + from.length * 2];
    frame[0] = (byte) 0x83;
    frame[1] = (byte) 0x1b;
    for (int i = 0; i < 8; i++) {
      frame[2 + i] = (byte) ((BIG + 0) >>> (56 - 8 * i));
    }
    System.arraycopy(from, 0, frame, 10, from.length);
    System.arraycopy(from, 0, frame, 10 + from.length, from.length);
    byte[] frozen = frame;
    assertThrows(
        ProtocolException.class,
        () -> BlockFetch.decodeRequest(new CborReader(MemorySegment.ofArray(frozen))),
        "tag 2^32 must not decode as RequestRange");
  }

  @Test
  void blockFetchStartBatchRejectsTruncatedTag() {
    assertThrows(
        ProtocolException.class,
        () -> BlockFetch.decode(reader(BIG + 2)),
        "tag 2^32+2 must not decode as StartBatch");
  }

  @Test
  void localTxSubmissionDoneRejectsTruncatedTag() {
    assertThrows(
        ProtocolException.class,
        () -> LocalTxSubmission.decode(reader(BIG + 3)),
        "tag 2^32+3 must not decode as Done");
  }

  @Test
  void localTxMonitorDoneRejectsTruncatedTag() {
    assertThrows(
        ProtocolException.class,
        () -> LocalTxMonitor.decode(reader(BIG + 0)),
        "tag 2^32 must not decode as Done");
    assertThrows(
        ProtocolException.class,
        () -> LocalTxMonitor.decodeClientAgency(reader(BIG + 1)),
        "tag 2^32+1 must not decode as Acquire");
  }

  @Test
  void negativeLongTagsAreRejected() {
    // 2^64 - 1 reads back as the negative long -1: also out of range, never a valid tag.
    assertThrows(
        ProtocolException.class,
        () -> ChainSync.decodeRequest(reader(-1L)),
        "tag 2^64-1 must not decode");
  }

  @Test
  void smallTagsStillDecode() {
    assertInstanceOf(ChainSyncRequest.RequestNext.class, ChainSync.decodeRequest(reader("8100")));
    assertInstanceOf(ChainSyncMessage.AwaitReply.class, ChainSync.decode(reader("8101")));
    assertInstanceOf(BlockFetchRequest.ClientDone.class, BlockFetch.decodeRequest(reader("8101")));
    assertInstanceOf(BlockFetchMessage.StartBatch.class, BlockFetch.decode(reader("8102")));
    assertInstanceOf(LocalTxSubmissionMessage.Done.class, LocalTxSubmission.decode(reader("8103")));
    assertInstanceOf(LocalTxMonitorMessage.Done.class, LocalTxMonitor.decode(reader("8100")));
    assertInstanceOf(
        LocalTxMonitorMessage.Acquire.class, LocalTxMonitor.decodeClientAgency(reader("8101")));
  }

  /** An origin {@code Point} frame ({@code []}, one byte) for the BlockFetch range test. */
  private static final class ChainSyncDoneOrigin {
    static final byte[] ORIGIN_FRAME = {(byte) 0x80};
  }
}
