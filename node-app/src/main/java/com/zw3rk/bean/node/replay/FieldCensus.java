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

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Measurement aid for {@link HeapProbe} (default off, {@code -Dcardano.bean.replay.heapProbeCensus
 * =true}): a reflective census of the collections the replay's object graph holds. From a root
 * object it follows instance fields of {@code com.zw3rk.bean} classes (and atomic references)
 * and, for every {@link Map}, {@link Collection} and large array found, records the field path, the
 * type, the element count and the class of one sample key/value. It never iterates a collection and
 * never changes a field, so it is cheap at ten-million-entry maps and read-only. Run on the fold
 * thread. Pairs the class histogram's instance counts with the field that owns them.
 */
final class FieldCensus {

  private static final int MAX_DEPTH = 12;
  private static final int MIN_ARRAY = 1000;
  private static final String BEAN = "com.zw3rk.bean";

  private record Row(String path, String type, long size, String sample) {}

  private FieldCensus() {}

  static String of(Object root) {
    List<Row> rows = new ArrayList<>();
    if (root != null) {
      walk(root, root.getClass().getSimpleName(), 0, new IdentityHashMap<>(), rows);
    }
    rows.sort(Comparator.comparingLong(Row::size).reversed());
    StringBuilder sb = new StringBuilder("size\ttype\tpath\tsample(key -> value)\n");
    for (Row r : rows) {
      sb.append(r.size())
          .append('\t')
          .append(r.type())
          .append('\t')
          .append(r.path())
          .append('\t')
          .append(r.sample())
          .append('\n');
    }
    return sb.toString();
  }

  private static void walk(
      Object o, String path, int depth, IdentityHashMap<Object, Boolean> seen, List<Row> out) {
    if (o == null || depth > MAX_DEPTH || seen.put(o, Boolean.TRUE) != null) {
      return;
    }
    if (o instanceof ThreadPoolExecutor pool) {
      out.add(
          new Row(
              path + ".queue",
              "ThreadPoolExecutor",
              pool.getQueue().size(),
              "active=" + pool.getActiveCount()));
      return;
    }
    if (o instanceof Map<?, ?> m) {
      out.add(new Row(path, o.getClass().getSimpleName(), m.size(), sampleOf(m)));
      return;
    }
    if (o instanceof Collection<?> c) {
      out.add(new Row(path, o.getClass().getSimpleName(), c.size(), sampleOf(c)));
      return;
    }
    if (o.getClass().isArray()) {
      int n = Array.getLength(o);
      if (n >= MIN_ARRAY) {
        out.add(new Row(path, o.getClass().getSimpleName(), n, ""));
      }
      return;
    }
    if (o instanceof AtomicReference<?> ref) {
      walk(ref.get(), path + ".get()", depth + 1, seen, out);
      return;
    }
    if (!o.getClass().getName().startsWith(BEAN)) {
      return;
    }
    for (Class<?> k = o.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
      for (Field f : k.getDeclaredFields()) {
        if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
          continue;
        }
        try {
          f.setAccessible(true);
          walk(f.get(o), path + "." + f.getName(), depth + 1, seen, out);
        } catch (ReflectiveOperationException | RuntimeException e) {
          out.add(new Row(path + "." + f.getName(), "UNREADABLE", -1, e.toString()));
        }
      }
    }
  }

  /** The class names of one entry (without iterating): "key -> value" or the element class. */
  private static String sampleOf(Object coll) {
    try {
      if (coll instanceof Map<?, ?> m) {
        for (Map.Entry<?, ?> e : m.entrySet()) {
          return name(e.getKey()) + " -> " + name(e.getValue());
        }
      } else if (coll instanceof Collection<?> c) {
        for (Object x : c) {
          return name(x);
        }
      }
    } catch (RuntimeException e) {
      return "(sample failed: " + e + ")";
    }
    return "(empty)";
  }

  private static String name(Object o) {
    return o == null ? "null" : o.getClass().getSimpleName();
  }
}
