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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetch;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeException;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmission;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitor;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression for codebase-review finding H-9 — message <em>arity</em> not validated, so a frame
 * with the wrong number of elements is silently mis-read and the stream desyncs (the same failure
 * class as the indefinite-array bug). Each decoder must reject a count that does not match the
 * shape it expects, rather than reading a fixed prefix and leaving (or over-reading) the rest.
 */
final class Regression_message_arity_validation {

  private static CborReader reader(String hex) {
    return new CborReader(MemorySegment.ofArray(HexFormat.of().parseHex(hex.replace(" ", ""))));
  }

  // ----- ChainSync -----

  @Test
  void readPointRejectsArityOtherThanZeroOrTwo() {
    assertThrows(ProtocolException.class, () -> ChainSync.readPoint(reader("83 00 40 00")));
  }

  @Test
  void readTipRejectsWrongArity() {
    assertThrows(ProtocolException.class, () -> ChainSync.decode(reader("83 03 80 83 80 00 00")));
  }

  @Test
  void decodeRequestRequestNextRejectsWrongArity() {
    // [0, extra] — RequestNext with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> ChainSync.decodeRequest(reader("82 00 00")));
  }

  @Test
  void decodeRequestFindIntersectRejectsWrongArity() {
    // [4, [...], extra] — FindIntersect with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> ChainSync.decodeRequest(reader("83 04 80 00")));
  }

  @Test
  void decodeRequestClientDoneRejectsWrongArity() {
    // [7, extra] — ClientDone with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> ChainSync.decodeRequest(reader("82 07 00")));
  }

  @Test
  void decodeAwaitReplyRejectsWrongArity() {
    // [1, extra] — AwaitReply with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> ChainSync.decode(reader("82 01 00")));
  }

  @Test
  void decodeRollForwardRejectsWrongArity() {
    // [2, raw, extra] — RollForward with arity 4 instead of 3 (raw = empty bstr)
    assertThrows(ProtocolException.class, () -> ChainSync.decode(reader("84 02 40 80 00 00")));
  }

  @Test
  void decodeRollBackwardRejectsWrongArity() {
    // [3, point] — RollBackward with arity 2 instead of 3 (point = origin)
    assertThrows(ProtocolException.class, () -> ChainSync.decode(reader("82 03 80")));
  }

  @Test
  void decodeIntersectFoundRejectsWrongArity() {
    // [5, point] — IntersectFound with arity 2 instead of 3 (point = origin)
    assertThrows(ProtocolException.class, () -> ChainSync.decode(reader("82 05 80")));
  }

  @Test
  void decodeIntersectNotFoundRejectsWrongArity() {
    // [6, tip, extra] — IntersectNotFound with arity 3 instead of 2 (tip = [origin, 0])
    assertThrows(ProtocolException.class, () -> ChainSync.decode(reader("83 06 82 80 00 00")));
  }

  @Test
  void decodeDoneRejectsWrongArity() {
    // [7, extra] — Done with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> ChainSync.decode(reader("82 07 00")));
  }

  // ----- BlockFetch -----

  @Test
  void decodeRequestRequestRangeRejectsWrongArity() {
    // [0, point] — RequestRange with arity 2 instead of 3 (point = origin)
    assertThrows(ProtocolException.class, () -> BlockFetch.decodeRequest(reader("82 00 80")));
  }

  @Test
  void decodeRequestClientDoneBlockFetchRejectsWrongArity() {
    // [1, extra] — ClientDone with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> BlockFetch.decodeRequest(reader("82 01 00")));
  }

  @Test
  void decodeStartBatchRejectsWrongArity() {
    // [2, extra] — StartBatch with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> BlockFetch.decode(reader("82 02 00")));
  }

  @Test
  void decodeNoBlocksRejectsWrongArity() {
    // [3, extra] — NoBlocks with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> BlockFetch.decode(reader("82 03 00")));
  }

  @Test
  void decodeBlockRejectsWrongArity() {
    // [4] — Block with arity 1 instead of 2
    assertThrows(ProtocolException.class, () -> BlockFetch.decode(reader("81 04")));
  }

  @Test
  void decodeBatchDoneRejectsWrongArity() {
    // [5, extra] — BatchDone with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> BlockFetch.decode(reader("82 05 00")));
  }

  // ----- TxSubmission2 -----

  @Test
  void decodeInitRejectsWrongArity() {
    // [6, extra] — Init with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader("82 06 00")));
  }

  @Test
  void decodeDoneTxRejectsWrongArity() {
    // [4, extra] — Done with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader("82 04 00")));
  }

  @Test
  void decodeRequestTxIdsRejectsWrongArity() {
    // [0, bool, uint] — RequestTxIds with arity 3 instead of 4
    assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader("83 00 f5 00")));
  }

  @Test
  void decodeReplyTxIdsRejectsWrongArity() {
    // [1, extra, extra] — ReplyTxIds with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader("83 01 00 00")));
  }

  @Test
  void decodeRequestTxsRejectsWrongArity() {
    // [2, extra, extra] — RequestTxs with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader("83 02 00 00")));
  }

  @Test
  void decodeReplyTxsRejectsWrongArity() {
    // [3, extra, extra] — ReplyTxs with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader("83 03 00 00")));
  }

  // ----- NodeToClientHandshake -----

  @Test
  void decodeProposalN2cRejectsWrongArity() {
    // [0, {}, extra] — MsgProposeVersions with arity 3 instead of 2
    assertThrows(
        HandshakeException.class, () -> NodeToClientHandshake.decodeProposal(reader("83 00 a0 00")));
  }

  @Test
  void decodeResponseAcceptRejectsWrongArity() {
    // [1, version] — MsgAcceptVersion with arity 2 instead of 3
    assertThrows(
        HandshakeException.class, () -> NodeToClientHandshake.decodeResponse(reader("82 01 0d")));
  }

  @Test
  void decodeResponseRefuseRejectsWrongArity() {
    // [2, reason, extra] — MsgRefuse with arity 3 instead of 2
    assertThrows(
        HandshakeException.class, () -> NodeToClientHandshake.decodeResponse(reader("83 02 00 00")));
  }

  // ----- Handshake (N2N) -----

  @Test
  void decodeProposalRejectsWrongArity() {
    // [0, {}, extra] — a 3-element MsgProposeVersions (should be 2).
    assertThrows(HandshakeException.class, () -> Handshake.decodeProposal(reader("83 00 a0 00")));
  }

  @Test
  void decodeAcceptRejectsWrongArity() {
    // [1, 13] — MsgAcceptVersion with arity 2 (missing versionData; should be 3).
    assertThrows(HandshakeException.class, () -> Handshake.decodeResponse(reader("82 01 0d")));
  }

  @Test
  void decodeVersionDataRejectsWrongArity() {
    // versionData with arity 3 (should be 2 or 4) — outer array [1, version, [3 fields]]
    assertThrows(HandshakeException.class, () -> Handshake.decodeResponse(reader("83 01 0d 83 00 f5 00")));
  }

  // ----- LocalTxSubmission (N2C) -----

  @Test
  void decodeSubmitTxRejectsWrongArity() {
    // [0, tx, extra] — SubmitTx with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> LocalTxSubmission.decode(reader("83 00 40 00")));
  }

  @Test
  void decodeAcceptTxRejectsWrongArity() {
    // [1, extra] — AcceptTx with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> LocalTxSubmission.decode(reader("82 01 00")));
  }

  @Test
  void decodeRejectTxRejectsWrongArity() {
    // [2, reason, extra] — RejectTx with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> LocalTxSubmission.decode(reader("83 02 40 00")));
  }

  @Test
  void decodeDoneTxSubmissionRejectsWrongArity() {
    // [3, extra] — Done with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> LocalTxSubmission.decode(reader("82 03 00")));
  }

  // ----- LocalStateQuery (N2C) -----

  @Test
  void decodeAcquireRejectsWrongArity() {
    // [0, point, extra] — Acquire with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> LocalStateQuery.decode(reader("83 00 80 00")));
  }

  @Test
  void decodeAcquireVolatileTipRejectsWrongArity() {
    // [8, extra] — Acquire volatile tip with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> LocalStateQuery.decode(reader("82 08 00")));
  }

  @Test
  void decodeAcquiredRejectsWrongArity() {
    // [1, extra] — Acquired with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> LocalStateQuery.decode(reader("82 01 00")));
  }

  @Test
  void decodeFailureRejectsWrongArity() {
    // [2, code, extra] — Failure with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> LocalStateQuery.decode(reader("83 02 00 00")));
  }

  @Test
  void decodeQueryRejectsWrongArity() {
    // [3, query, extra] — Query with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> LocalStateQuery.decode(reader("83 03 40 00")));
  }

  @Test
  void decodeResultRejectsWrongArity() {
    // [4, result, extra] — Result with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> LocalStateQuery.decode(reader("83 04 40 00")));
  }

  @Test
  void decodeReleaseRejectsWrongArity() {
    // [5, extra] — Release with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> LocalStateQuery.decode(reader("82 05 00")));
  }

  @Test
  void decodeReAcquireRejectsWrongArity() {
    // [6, point, extra] — ReAcquire with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> LocalStateQuery.decode(reader("83 06 80 00")));
  }

  @Test
  void decodeReAcquireVolatileTipRejectsWrongArity() {
    // [9, extra] — ReAcquire volatile tip with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> LocalStateQuery.decode(reader("82 09 00")));
  }

  @Test
  void decodeDoneStateQueryRejectsWrongArity() {
    // [7, extra] — Done with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> LocalStateQuery.decode(reader("82 07 00")));
  }

  // ----- LocalTxMonitor (N2C) -----

  @Test
  void decodeDoneTxMonitorRejectsWrongArity() {
    // [0, extra] — Done with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> LocalTxMonitor.decode(reader("82 00 00")));
  }

  @Test
  void decodeAcquireTxMonitorRejectsWrongArity() {
    // [1, extra] — Acquire with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> LocalTxMonitor.decode(reader("82 01 00")));
  }

  @Test
  void decodeAcquiredTxMonitorRejectsWrongArity() {
    // [2, slotNo, extra] — Acquired with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> LocalTxMonitor.decode(reader("83 02 00 00")));
  }

  @Test
  void decodeReleaseTxMonitorRejectsWrongArity() {
    // [3, extra] — Release with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> LocalTxMonitor.decode(reader("82 03 00")));
  }

  @Test
  void decodeNextTxRejectsWrongArity() {
    // [5, extra] — NextTx with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> LocalTxMonitor.decode(reader("82 05 00")));
  }

  @Test
  void decodeReplyNextTxRejectsWrongArity() {
    // [6, tx, extra] — ReplyNextTx with arity 3 (neither 1 nor 2)
    assertThrows(ProtocolException.class, () -> LocalTxMonitor.decode(reader("83 06 40 00")));
  }

  @Test
  void decodeHasTxRejectsWrongArity() {
    // [7, txId, extra] — HasTx with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> LocalTxMonitor.decode(reader("83 07 40 00")));
  }

  @Test
  void decodeReplyHasTxRejectsWrongArity() {
    // [8, bool, extra] — ReplyHasTx with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> LocalTxMonitor.decode(reader("83 08 f5 00")));
  }

  @Test
  void decodeGetSizesRejectsWrongArity() {
    // [9, extra] — GetSizes with arity 2 instead of 1
    assertThrows(ProtocolException.class, () -> LocalTxMonitor.decode(reader("82 09 00")));
  }

  @Test
  void decodeReplyGetSizesRejectsWrongArity() {
    // [10, [...], extra] — ReplyGetSizes with arity 3 instead of 2
    assertThrows(ProtocolException.class, () -> LocalTxMonitor.decode(reader("83 0a 83 00 00 00 00")));
  }
}
