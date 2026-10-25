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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;

/**
 * PARAM-RESTORE (phase 2): the enacted {@code protocol_param_update} maps by ENTERING epoch, as one
 * immutable value. It is exactly what {@link LeiosParamsSchedule} and {@code RefScriptCapSchedule}
 * keep internally, and what the RATIFY monitor hands their sink at each boundary crossing: the
 * bytes are stored raw, so any consumer folds the keys it governs and a later consumer of other
 * keys needs no new persisted field.
 *
 * <p>An epoch with no enactment has no entry (an empty list is never stored). Encoded as a CBOR
 * map {@code epoch => [bstr, ...]} in ascending epoch order; {@link #decode} refuses anything else
 * (a descending or duplicate epoch, an empty list, trailing bytes), so a damaged payload cannot
 * become a different history.
 */
public final class EnactedParamHistory {

  /** No enactment at all. */
  public static final EnactedParamHistory EMPTY = new EnactedParamHistory(new TreeMap<>());

  /** Entering epoch → updates in enactment order. Deeply copied; never exposed mutable. */
  private final TreeMap<Long, List<byte[]>> byEpoch;

  private EnactedParamHistory(TreeMap<Long, List<byte[]>> byEpoch) {
    this.byEpoch = byEpoch;
  }

  /** A history of {@code entries}; an empty list is dropped, the bytes are copied. */
  public static EnactedParamHistory of(Map<Long, List<byte[]>> entries) {
    TreeMap<Long, List<byte[]>> copy = new TreeMap<>();
    for (Map.Entry<Long, List<byte[]>> e : entries.entrySet()) {
      if (e.getKey() < 0) {
        throw new IllegalArgumentException("negative epoch " + e.getKey());
      }
      if (!e.getValue().isEmpty()) {
        copy.put(e.getKey(), copyAll(e.getValue()));
      }
    }
    return copy.isEmpty() ? EMPTY : new EnactedParamHistory(copy);
  }

  /** This history with {@code epoch} set to {@code updates}; an empty list removes the epoch. */
  public EnactedParamHistory plus(long epoch, List<byte[]> updates) {
    Map<Long, List<byte[]>> next = new TreeMap<>(byEpoch);
    if (updates.isEmpty()) {
      next.remove(epoch);
    } else {
      next.put(epoch, updates);
    }
    return of(next);
  }

  /** The entries at or below {@code epoch}. */
  public EnactedParamHistory upTo(long epoch) {
    return of(byEpoch.headMap(epoch, true));
  }

  public boolean isEmpty() {
    return byEpoch.isEmpty();
  }

  public int size() {
    return byEpoch.size();
  }

  /** The entries, ascending by epoch; the lists and arrays are copies. */
  public NavigableMap<Long, List<byte[]>> entries() {
    TreeMap<Long, List<byte[]>> out = new TreeMap<>();
    byEpoch.forEach((epoch, updates) -> out.put(epoch, copyAll(updates)));
    return out;
  }

  /** Canonical CBOR: {@code {epoch: [bstr...]}} ascending. */
  public byte[] encode() {
    CborWriter w = new CborWriter().writeMapHeader(byEpoch.size());
    for (Map.Entry<Long, List<byte[]>> e : byEpoch.entrySet()) {
      w.writeUInt(e.getKey()).writeArrayHeader(e.getValue().size());
      for (byte[] update : e.getValue()) {
        w.writeBytes(update);
      }
    }
    return w.toByteArray();
  }

  /**
   * The history {@code encoded} names.
   *
   * @throws IllegalArgumentException when the bytes are not exactly what {@link #encode} writes
   */
  public static EnactedParamHistory decode(byte[] encoded) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(encoded));
      long n = r.readMapHeader();
      if (n < 0) {
        throw new IllegalArgumentException("indefinite history map");
      }
      TreeMap<Long, List<byte[]>> out = new TreeMap<>();
      long previous = -1;
      for (long i = 0; i < n; i++) {
        long epoch = r.readUInt();
        if (epoch <= previous) {
          throw new IllegalArgumentException("epochs not strictly ascending at " + epoch);
        }
        previous = epoch;
        long count = r.readArrayHeader();
        if (count <= 0) {
          throw new IllegalArgumentException("epoch " + epoch + " has no updates");
        }
        List<byte[]> updates = new ArrayList<>();
        for (long j = 0; j < count; j++) {
          updates.add(CborSegments.bytes(r.readByteString()));
        }
        out.put(epoch, Collections.unmodifiableList(updates));
      }
      if (r.hasRemaining()) {
        throw new IllegalArgumentException("trailing bytes after the history");
      }
      return out.isEmpty() ? EMPTY : new EnactedParamHistory(out);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("not an enacted-parameter history: " + e, e);
    }
  }

  private static List<byte[]> copyAll(List<byte[]> updates) {
    List<byte[]> copy = new ArrayList<>(updates.size());
    for (byte[] u : updates) {
      copy.add(Objects.requireNonNull(u, "update").clone());
    }
    return Collections.unmodifiableList(copy);
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof EnactedParamHistory other) || other.byEpoch.size() != byEpoch.size()) {
      return false;
    }
    for (Map.Entry<Long, List<byte[]>> e : byEpoch.entrySet()) {
      List<byte[]> theirs = other.byEpoch.get(e.getKey());
      if (theirs == null || theirs.size() != e.getValue().size()) {
        return false;
      }
      for (int i = 0; i < theirs.size(); i++) {
        if (!Arrays.equals(theirs.get(i), e.getValue().get(i))) {
          return false;
        }
      }
    }
    return true;
  }

  @Override
  public int hashCode() {
    int h = 17;
    for (Map.Entry<Long, List<byte[]>> e : byEpoch.entrySet()) {
      h = 31 * h + Long.hashCode(e.getKey());
      for (byte[] u : e.getValue()) {
        h = 31 * h + Arrays.hashCode(u);
      }
    }
    return h;
  }

  @Override
  public String toString() {
    return "EnactedParamHistory" + byEpoch.keySet();
  }
}
