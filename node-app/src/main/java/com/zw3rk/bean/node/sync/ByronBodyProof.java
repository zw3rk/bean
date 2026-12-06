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
import com.zw3rk.bean.crypto.Blake2b;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * AD75: the binding of a Byron <em>main</em> block's body to its header's body proof. A Byron
 * header carries {@code bodyProof = [txProof, sscProof, dlgProof, updProof]}; the block store used
 * to keep the served body without checking it, so one peer could substitute a genuine header's body
 * (the header hash, hence the chain link, is unchanged) and poison the permanent store.
 *
 * <p>This is upstream's {@code validateHeaderMatchesBody} ({@code
 * eras/byron/ledger/impl/src/Cardano/Chain/Block/Validation.hs:307-326} at cardano-ledger {@code
 * a8202cd7f3}), which checks three of the four proofs and not the ssc proof ({@code SscProof} is a
 * unit stub):
 *
 * <ul>
 *   <li>delegation: {@code proofDelegation == Blake2b256(raw delegation payload)} ({@code
 *       hashDecoded});
 *   <li>update: {@code proofUpdate == Blake2b256(raw update payload)} ({@code Update.recoverProof});
 *   <li>transactions: {@code recoverTxProof} ({@code UTxO/TxProof.hs:99-105}) = {@code [count,
 *       merkleRoot, witnessesHash]}: the count of {@code [tx, witnesses]} pairs; the Merkle root
 *       over the raw {@code tx} items ({@code Common/Merkle.hs}: leaf {@code H(0x00 ‖ raw)}, branch
 *       {@code H(0x01 ‖ l ‖ r)}, split at the largest power of two below the length, empty root
 *       {@code H("")}); and {@code H(0x9f ‖ raw witnesses… ‖ 0xff)} ({@code
 *       TxPayload.hs:82-92}).
 * </ul>
 *
 * Every hash is over the raw bytes as served, never a re-encoding. The epoch boundary block's proof
 * is not checked here (upstream's {@code validateHeaderMatchesBody} is for main blocks).
 */
final class ByronBodyProof {

  private ByronBodyProof() {}

  /**
   * Whether the main block's body matches its header's body proof.
   *
   * @param header the raw header {@code [magic, prev, bodyProof, consensus, extra]}
   * @param body the raw body {@code [txPayload, sscPayload, dlgPayload, updPayload]}
   * @return {@code true} iff the delegation, update and transaction proofs all match
   * @throws RuntimeException when either item is not of the Byron shape
   */
  static boolean matches(byte[] header, byte[] body) {
    CborReader hr = new CborReader(MemorySegment.ofArray(header));
    if (hr.readArrayHeader() != 5) {
      throw new IllegalArgumentException("Byron header is a 5-field array");
    }
    hr.skipValue(); // protocolMagic
    hr.skipValue(); // prevBlock
    CborReader pr = new CborReader(hr.readRawItem());
    if (pr.readArrayHeader() != 4) {
      throw new IllegalArgumentException("Byron main bodyProof is a 4-field array");
    }
    CborReader tp = new CborReader(pr.readRawItem()); // txProof
    if (tp.readArrayHeader() != 3) {
      throw new IllegalArgumentException("Byron txProof is a 3-field array");
    }
    long txCount = tp.readUInt();
    byte[] txRoot = bytes32(tp);
    byte[] witnessesHash = bytes32(tp);
    pr.skipValue(); // sscProof: a stub upstream, never compared
    byte[] dlgProof = bytes32(pr);
    byte[] updProof = bytes32(pr);

    CborReader br = new CborReader(MemorySegment.ofArray(body));
    if (br.readArrayHeader() != 4) {
      throw new IllegalArgumentException("Byron body is a 4-field array");
    }
    MemorySegment txPayload = br.readRawItem();
    br.skipValue(); // ssc payload
    MemorySegment dlgPayload = br.readRawItem();
    MemorySegment updPayload = br.readRawItem();

    if (!Arrays.equals(dlgProof, Blake2b.hash256(dlgPayload))
        || !Arrays.equals(updProof, Blake2b.hash256(updPayload))) {
      return false;
    }
    CborReader xr = new CborReader(txPayload);
    long n = xr.readArrayHeader();
    List<MemorySegment> txs = new ArrayList<>();
    ByteArrayOutputStream witnesses = new ByteArrayOutputStream();
    witnesses.write(0x9f);
    for (long i = 0; n < 0 ? !xr.tryReadBreak() : i < n; i++) {
      if (xr.readArrayHeader() != 2) { // TxAux = [tx, witnesses]
        throw new IllegalArgumentException("Byron TxAux is a 2-field array");
      }
      txs.add(xr.readRawItem());
      witnesses.writeBytes(xr.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    witnesses.write(0xff);
    if (txs.size() != txCount
        || !Arrays.equals(txRoot, merkleRoot(txs))
        || !Arrays.equals(witnessesHash, Blake2b.hash256(witnesses.toByteArray()))) {
      return false;
    }
    return true;
  }

  private static byte[] bytes32(CborReader r) {
    byte[] b = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    if (b.length != 32) {
      throw new IllegalArgumentException("Byron proof hash must be 32 bytes, was " + b.length);
    }
    return b;
  }

  /** {@code mtRoot (mkMerkleTreeDecoded txs)}, the empty tree rooting at {@code H("")}. */
  static byte[] merkleRoot(List<MemorySegment> txs) {
    if (txs.isEmpty()) {
      return Blake2b.hash256(new byte[0]);
    }
    return node(txs, 0, txs.size());
  }

  private static byte[] node(List<MemorySegment> xs, int from, int len) {
    if (len == 1) {
      byte[] raw = xs.get(from).toArray(ValueLayout.JAVA_BYTE);
      byte[] leaf = new byte[raw.length + 1]; // 0x00 prefix
      System.arraycopy(raw, 0, leaf, 1, raw.length);
      return Blake2b.hash256(leaf);
    }
    // powerOfTwo: for a power of two, half of it; otherwise the highest power of two below it.
    int i = (len & (len - 1)) == 0 ? len >> 1 : Integer.highestOneBit(len);
    byte[] l = node(xs, from, i);
    byte[] r = node(xs, from + i, len - i);
    byte[] branch = new byte[65];
    branch[0] = 1;
    System.arraycopy(l, 0, branch, 1, 32);
    System.arraycopy(r, 0, branch, 33, 32);
    return Blake2b.hash256(branch);
  }
}
