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
package com.zw3rk.bean.ledger.byron;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * A decoded Byron transaction (genesis-sync M8.5, ledger) — the era's UTxO-bearing payload, for the
 * Byron part of a from-genesis mainnet replay. Byron's tx format predates Shelley's:
 *
 * <pre>
 *   block body  = [txPayload, sscPayload, dlgPayload, updPayload]
 *   txPayload   = [* [tx, [* witness]]]            ; per tx: the tx + its witnesses
 *   tx          = [[+ txin], [+ txout], attributes]
 *   txin        = [0, #6.24(bstr .cbor [txid, u32])]   ; the common "regular" input
 *   txout       = [address, u64]                       ; address = the Byron [#6.24(...), crc] form
 * </pre>
 *
 * <p><b>TxId</b> = {@code Blake2b256(verbatim tx bytes)} (cardano-ledger {@code
 * serializeCborHash}). Confirmed against real mainnet Byron: replaying chunks 0–60, 990,861 of
 * 1,004,275 inputs resolve to a previous tx's id under this rule (the rest spend genesis/AVVM
 * outputs). Real mainnet Byron uses <b>indefinite-length</b> CBOR arrays, so the decoder is
 * length-form agnostic.
 *
 * <p>The UTxO replay consumes {@link Input}s and produces {@link Output}s keyed by {@code (txId,
 * index)}; each input is authorised by the parallel {@link #witnesses} ({@link ByronWitness} —
 * Ed25519 signature + address binding). {@code byte[]} accessors return internal references; treat
 * as read-only.
 */
public record ByronTx(
    byte[] txId, List<Input> inputs, List<Output> outputs, List<ByronWitness> witnesses) {

  /** A spent input: a previous tx's id and output index. */
  public record Input(byte[] txId, long index) {}

  /** A produced output: the verbatim Byron address bytes and the lovelace amount. */
  public record Output(byte[] address, long coin) {}

  /**
   * Decode all transactions in a Byron block (the body's {@code txPayload}). An EBB (tag 0) or a
   * main block with no txs yields an empty list. Each tx's id is {@code Blake2b256} of its verbatim
   * bytes; only the common {@code [0, #6.24(...)]} regular-input form is decoded (other input tags,
   * unused on the real chain, are skipped).
   */
  public static List<ByronTx> decodeBlockTxs(byte[] rawBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawBlock));
    r.readArrayHeader(); // [tag, block]
    if (r.readUInt() != 1) {
      return List.of(); // EBB or malformed: no txs
    }
    CborReader ir = new CborReader(MemorySegment.ofArray(bytes(r.readRawItem())));
    ir.readArrayHeader(); // [header, body, extra]
    ir.readRawItem(); // header
    CborReader br = new CborReader(MemorySegment.ofArray(bytes(ir.readRawItem())));
    br.readArrayHeader(); // body = [txPayload, ssc, dlg, upd]

    List<ByronTx> txs = new ArrayList<>();
    forEach(
        br,
        () -> {
          br.readArrayHeader(); // [tx, witnesses]
          byte[] txBytes = bytes(br.readRawItem());
          List<ByronWitness> witnesses = decodeWitnesses(bytes(br.readRawItem()));
          txs.add(decodeTx(txBytes, witnesses));
        });
    return txs;
  }

  /**
   * Decode a tx's witness list: each {@code [tag, #6.24(bstr .cbor [key, sig])]} (tag 0 VK / 2
   * redeem).
   */
  private static List<ByronWitness> decodeWitnesses(byte[] witnessCbor) {
    CborReader wr = new CborReader(MemorySegment.ofArray(witnessCbor));
    List<ByronWitness> witnesses = new ArrayList<>();
    forEach(
        wr,
        () -> {
          wr.readArrayHeader(); // [tag, payload]
          long tag = wr.readUInt();
          if (tag == 0 || tag == 2) {
            wr.readTag(); // #6.24
            CborReader ir = new CborReader(MemorySegment.ofArray(bytes(wr.readByteString())));
            ir.readArrayHeader(); // [key, sig]
            byte[] key = bytes(ir.readByteString());
            byte[] sig = bytes(ir.readByteString());
            witnesses.add(new ByronWitness(tag == 2, key, sig));
          } else {
            wr.readRawItem(); // script/unknown witness forms (not on the real chain) — skip
          }
        });
    return witnesses;
  }

  /** Decode one Byron {@code tx = [[+ txin], [+ txout], attributes]} from its verbatim bytes. */
  private static ByronTx decodeTx(byte[] txBytes, List<ByronWitness> witnesses) {
    byte[] txId = Blake2b.hash256(txBytes);
    CborReader tr = new CborReader(MemorySegment.ofArray(txBytes));
    tr.readArrayHeader(); // [inputs, outputs, attrs]

    List<Input> inputs = new ArrayList<>();
    forEach(
        tr,
        () -> {
          tr.readArrayHeader(); // txin = [tag, …]
          long tag = tr.readUInt();
          if (tag == 0) {
            tr.readTag(); // #6.24
            CborReader er = new CborReader(MemorySegment.ofArray(bytes(tr.readByteString())));
            er.readArrayHeader(); // [txid, index]
            byte[] inputTxId = bytes(er.readByteString());
            long index = er.readUInt();
            inputs.add(new Input(inputTxId, index));
          } else {
            tr.readRawItem(); // other input forms (not on the real chain) — skip the payload
          }
        });

    List<Output> outputs = new ArrayList<>();
    forEach(
        tr,
        () -> {
          tr.readArrayHeader(); // txout = [address, coin]
          byte[] address = bytes(tr.readRawItem()); // verbatim Byron address item
          long coin = tr.readUInt();
          outputs.add(new Output(address, coin));
        });

    return new ByronTx(txId, inputs, outputs, witnesses);
  }

  /** Iterate a CBOR array, definite or indefinite (real mainnet Byron uses indefinite arrays). */
  private static void forEach(CborReader r, Runnable each) {
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        each.run();
      }
    } else {
      for (long i = 0; i < n; i++) {
        each.run();
      }
    }
  }

  private static byte[] bytes(MemorySegment s) {
    return s.toArray(ValueLayout.JAVA_BYTE);
  }
}
