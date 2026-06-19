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
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * CBOR codec for an {@link IngestBatch}: {@code [schemaVersion, sensorId, sensorBootId,
 * [eventRecord…], [rawRecord…]]}. The record lists hold verbatim spool bytes (each a bstr), so the
 * edge ships without re-encoding and the server decodes each element with the per-record codecs.
 */
public final class IngestBatchCodec {

  private IngestBatchCodec() {}

  /** A hard ceiling on records per batch, rejected at decode (a malformed/hostile length guard). */
  public static final int MAX_RECORDS = 1_000_000;

  public static byte[] encode(IngestBatch batch) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(5);
    w.writeUInt(batch.schemaVersion());
    w.writeText(batch.sensorId());
    w.writeText(batch.sensorBootId());
    w.writeArrayHeader(batch.eventRecords().size());
    for (byte[] record : batch.eventRecords()) {
      w.writeBytes(record);
    }
    w.writeArrayHeader(batch.rawRecords().size());
    for (byte[] record : batch.rawRecords()) {
      w.writeBytes(record);
    }
    return w.toByteArray();
  }

  public static IngestBatch decode(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    if (r.readArrayHeader() != 5) {
      throw new IllegalArgumentException("IngestBatch: expected a 5-element array");
    }
    int schemaVersion = (int) r.readUInt();
    String sensorId = r.readTextString();
    String sensorBootId = r.readTextString();
    List<byte[]> events = readRecords(r);
    List<byte[]> raws = readRecords(r);
    return new IngestBatch(schemaVersion, sensorId, sensorBootId, events, raws);
  }

  private static List<byte[]> readRecords(CborReader r) {
    long n = r.readArrayHeader();
    if (n < 0 || n > MAX_RECORDS) {
      throw new IllegalArgumentException("IngestBatch: implausible record count " + n);
    }
    List<byte[]> out = new ArrayList<>((int) n);
    for (long i = 0; i < n; i++) {
      out.add(r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    }
    return out;
  }
}
