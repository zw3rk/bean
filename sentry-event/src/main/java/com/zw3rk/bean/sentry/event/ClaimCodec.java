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
package com.zw3rk.bean.sentry.event;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.sentry.event.ClaimRequest.ClaimItem;
import com.zw3rk.bean.sentry.event.ClaimResponse.ClaimResult;
import com.zw3rk.bean.sentry.event.ClaimResponse.Decision;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * Definite-length CBOR codec for the coordinator's claim RPC (lode/plan/bean-sentry-coordinator.md
 * §1). CBOR (not JSON) so bean needs no JSON parser; the Cloudflare Worker in C2 uses a CBOR lib.
 *
 * <ul>
 *   <li>request = {@code [network, [[kind, id], …]]} — {@code kind} is the {@link RawObject.Kind}
 *       ordinal (TX=0, BLOCK=1).
 *   <li>response = {@code [[[id, decision, putUrl, expires], …]]} — {@code decision} is the {@link
 *       Decision} ordinal (SKIP=0, UPLOAD=1).
 * </ul>
 *
 * Strict on shape (this is trusted plumbing between our own components, like {@link
 * SentryEventCodec}); a malformed buffer throws.
 */
public final class ClaimCodec {

  private ClaimCodec() {}

  public static byte[] encodeRequest(ClaimRequest req) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeText(req.network());
    w.writeArrayHeader(req.items().size());
    for (ClaimItem item : req.items()) {
      w.writeArrayHeader(2);
      w.writeUInt(item.kind().ordinal());
      w.writeBytes(item.id());
    }
    return w.toByteArray();
  }

  public static ClaimRequest decodeRequest(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    requireLen(r.readArrayHeader(), 2, "ClaimRequest");
    String network = r.readTextString();
    long n = r.readArrayHeader();
    List<ClaimItem> items = new ArrayList<>((int) n);
    for (long i = 0; i < n; i++) {
      requireLen(r.readArrayHeader(), 2, "ClaimItem");
      RawObject.Kind kind = RawObject.Kind.values()[(int) r.readUInt()];
      items.add(new ClaimItem(kind, bytes(r)));
    }
    return new ClaimRequest(network, items);
  }

  public static byte[] encodeResponse(ClaimResponse resp) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1);
    w.writeArrayHeader(resp.results().size());
    for (ClaimResult res : resp.results()) {
      w.writeArrayHeader(4);
      w.writeBytes(res.id());
      w.writeUInt(res.decision().ordinal());
      w.writeText(res.putUrl());
      w.writeUInt(res.expiresEpochSec());
    }
    return w.toByteArray();
  }

  public static ClaimResponse decodeResponse(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    requireLen(r.readArrayHeader(), 1, "ClaimResponse");
    long n = r.readArrayHeader();
    List<ClaimResult> results = new ArrayList<>((int) n);
    for (long i = 0; i < n; i++) {
      requireLen(r.readArrayHeader(), 4, "ClaimResult");
      byte[] id = bytes(r);
      Decision decision = Decision.values()[(int) r.readUInt()];
      String putUrl = r.readTextString();
      long expires = r.readUInt();
      results.add(new ClaimResult(id, decision, putUrl, expires));
    }
    return new ClaimResponse(results);
  }

  private static void requireLen(long actual, int expected, String what) {
    if (actual != expected) {
      throw new IllegalArgumentException(
          what + ": expected " + expected + " elements, got " + actual);
    }
  }

  private static byte[] bytes(CborReader r) {
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }
}
