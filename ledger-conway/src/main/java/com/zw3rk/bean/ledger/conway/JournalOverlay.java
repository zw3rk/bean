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
package com.zw3rk.bean.ledger.conway;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * HC21: the values a past-point view of {@link LedgerState} reads instead of the live ones, for
 * each journaled field ({@link LedgerState.JField}).
 *
 * <p>A layer holds, per field, <em>keyed</em> entries (a key's value at the view's point, or {@link
 * #ABSENT} when the key did not exist there) and optionally a <em>whole</em> field (the field's
 * complete contents at some point, used for the mutators that replace a whole field). Within a
 * layer keyed entries take precedence over the whole field. Layers are combined highest precedence
 * first with {@link #mergeUnder}: a lower layer only fills keys the combination does not cover yet,
 * and adds nothing once the combination holds a whole field. The resulting lookup for a key is: the
 * keyed entry if present, else the whole field if present, else the live field.
 *
 * <p>Not thread-safe: built and read under the ledger's writer monitor.
 */
final class JournalOverlay {

  /** A key that did not exist at the view's point. */
  static final Object ABSENT =
      new Object() {
        @Override
        public String toString() {
          return "ABSENT";
        }
      };

  final EnumMap<LedgerState.JField, Map<Object, Object>> keyed =
      new EnumMap<>(LedgerState.JField.class);
  final EnumMap<LedgerState.JField, Map<Object, Object>> whole =
      new EnumMap<>(LedgerState.JField.class);

  /** Whether this layer already determines {@code key} of {@code field}. */
  boolean covers(LedgerState.JField field, Object key) {
    if (whole.containsKey(field)) {
      return true;
    }
    Map<Object, Object> k = keyed.get(field);
    return k != null && k.containsKey(key);
  }

  /** Add a lower-precedence layer under this one. */
  void mergeUnder(
      Map<LedgerState.JField, Map<Object, Object>> lowerKeyed,
      Map<LedgerState.JField, Map<Object, Object>> lowerWhole) {
    for (Map.Entry<LedgerState.JField, Map<Object, Object>> e : lowerKeyed.entrySet()) {
      if (whole.containsKey(e.getKey())) {
        continue;
      }
      Map<Object, Object> into = keyed.computeIfAbsent(e.getKey(), f -> new HashMap<>());
      for (Map.Entry<Object, Object> kv : e.getValue().entrySet()) {
        into.putIfAbsent(kv.getKey(), kv.getValue());
      }
    }
    for (Map.Entry<LedgerState.JField, Map<Object, Object>> e : lowerWhole.entrySet()) {
      whole.putIfAbsent(e.getKey(), e.getValue());
    }
  }

  void mergeUnder(JournalOverlay lower) {
    mergeUnder(lower.keyed, lower.whole);
  }

  /** The number of keyed entries and whole-field entries this layer holds (a size estimate). */
  long entries() {
    long n = 0;
    for (Map<Object, Object> m : keyed.values()) {
      n += m.size();
    }
    for (Map<Object, Object> m : whole.values()) {
      n += m.size();
    }
    return n;
  }

  /** HC21 F6: whether this layer determines nothing (no keyed entry, no whole field). */
  boolean isEmpty() {
    if (!whole.isEmpty()) {
      return false;
    }
    for (Map<Object, Object> m : keyed.values()) {
      if (!m.isEmpty()) {
        return false;
      }
    }
    return true;
  }

  /**
   * HC21 F6: the keyed entries only, i.e. what {@link #mergeUnder} copied into this layer's own
   * maps (a whole-field entry references the frame's map, it is not copied).
   */
  long copiedEntries() {
    long n = 0;
    for (Map<Object, Object> m : keyed.values()) {
      n += m.size();
    }
    return n;
  }

  /**
   * The value of scalar {@code s} at the view's point: {@code liveValue} unless this layer holds
   * one ({@code null} for {@link #ABSENT}).
   */
  Object scalar(LedgerState.Scalar s, Object liveValue) {
    Map<Object, Object> k = keyed.get(LedgerState.JField.SCALARS);
    if (k == null || !k.containsKey(s)) {
      return liveValue;
    }
    Object v = k.get(s);
    return v == ABSENT ? null : v;
  }

  /** A read-only view of map field {@code f} at the view's point over {@code live}. */
  @SuppressWarnings("unchecked")
  <K, V> Map<K, V> map(Map<K, V> live, LedgerState.JField f) {
    Map<K, V> base = whole.containsKey(f) ? (Map<K, V>) (Map<?, ?>) whole.get(f) : live;
    Map<Object, Object> over = keyed.get(f);
    if (over == null || over.isEmpty()) {
      return Collections.unmodifiableMap(base);
    }
    return new OverlayMap<>(base, over);
  }

  /** A read-only view of set field {@code f} at the view's point over {@code live}. */
  @SuppressWarnings("unchecked")
  <K> Set<K> set(Set<K> live, LedgerState.JField f) {
    Map<Object, Object> over = keyed.get(f);
    if (whole.containsKey(f)) {
      Map<K, Object> w = (Map<K, Object>) (Map<?, ?>) whole.get(f);
      return Collections.unmodifiableSet(
          new OverlayMap<>(w, over == null ? Map.of() : over).keySet());
    }
    if (over == null || over.isEmpty()) {
      return Collections.unmodifiableSet(live);
    }
    return new OverlaySet<>(live, over);
  }

  /** {@code base} overridden by {@code over} ({@link #ABSENT} removes a key); read-only. */
  static final class OverlayMap<K, V> extends AbstractMap<K, V> {
    private final Map<K, V> base;
    private final Map<Object, Object> over;
    private int size = -1;

    OverlayMap(Map<K, V> base, Map<Object, Object> over) {
      this.base = base;
      this.over = over;
    }

    @Override
    @SuppressWarnings("unchecked")
    public V get(Object key) {
      if (over.containsKey(key)) {
        Object v = over.get(key);
        return v == ABSENT ? null : (V) v;
      }
      return base.get(key);
    }

    @Override
    public boolean containsKey(Object key) {
      if (over.containsKey(key)) {
        return over.get(key) != ABSENT;
      }
      return base.containsKey(key);
    }

    @Override
    public int size() {
      if (size < 0) {
        long n = base.size();
        for (Map.Entry<Object, Object> e : over.entrySet()) {
          boolean inBase = base.containsKey(e.getKey());
          boolean present = e.getValue() != ABSENT;
          n += (present ? 1 : 0) - (inBase ? 1 : 0);
        }
        size = (int) n;
      }
      return size;
    }

    @Override
    public Set<Map.Entry<K, V>> entrySet() {
      return new AbstractSet<>() {
        @Override
        public int size() {
          return OverlayMap.this.size();
        }

        @Override
        public Iterator<Map.Entry<K, V>> iterator() {
          return new Iterator<>() {
            private final Iterator<Map.Entry<Object, Object>> overIt = over.entrySet().iterator();
            private final Iterator<Map.Entry<K, V>> baseIt = base.entrySet().iterator();
            private Map.Entry<K, V> next = advance();

            @SuppressWarnings("unchecked")
            private Map.Entry<K, V> advance() {
              while (overIt.hasNext()) {
                Map.Entry<Object, Object> e = overIt.next();
                if (e.getValue() != ABSENT) {
                  return new SimpleImmutableEntry<>((K) e.getKey(), (V) e.getValue());
                }
              }
              while (baseIt.hasNext()) {
                Map.Entry<K, V> e = baseIt.next();
                if (!over.containsKey(e.getKey())) {
                  return new SimpleImmutableEntry<>(e.getKey(), e.getValue());
                }
              }
              return null;
            }

            @Override
            public boolean hasNext() {
              return next != null;
            }

            @Override
            public Map.Entry<K, V> next() {
              if (next == null) {
                throw new NoSuchElementException();
              }
              Map.Entry<K, V> out = next;
              next = advance();
              return out;
            }
          };
        }
      };
    }
  }

  /** {@code base} with {@code over}'s keys added ({@code TRUE}) or removed ({@link #ABSENT}). */
  static final class OverlaySet<K> extends AbstractSet<K> {
    private final OverlayMap<K, Object> map;

    @SuppressWarnings("unchecked")
    OverlaySet(Set<K> base, Map<Object, Object> over) {
      Map<K, Object> asMap =
          new AbstractMap<>() {
            @Override
            public boolean containsKey(Object key) {
              return base.contains(key);
            }

            @Override
            public Object get(Object key) {
              return base.contains(key) ? Boolean.TRUE : null;
            }

            @Override
            public int size() {
              return base.size();
            }

            @Override
            public Set<Map.Entry<K, Object>> entrySet() {
              return new AbstractSet<>() {
                @Override
                public int size() {
                  return base.size();
                }

                @Override
                public Iterator<Map.Entry<K, Object>> iterator() {
                  Iterator<K> it = base.iterator();
                  return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                      return it.hasNext();
                    }

                    @Override
                    public Map.Entry<K, Object> next() {
                      return new SimpleImmutableEntry<>(it.next(), Boolean.TRUE);
                    }
                  };
                }
              };
            }
          };
      this.map = new OverlayMap<>(asMap, over);
    }

    @Override
    public boolean contains(Object o) {
      return map.containsKey(o);
    }

    @Override
    public int size() {
      return map.size();
    }

    @Override
    public Iterator<K> iterator() {
      Iterator<Map.Entry<K, Object>> it = map.entrySet().iterator();
      return new Iterator<>() {
        @Override
        public boolean hasNext() {
          return it.hasNext();
        }

        @Override
        public K next() {
          return it.next().getKey();
        }
      };
    }
  }

  /** A map that refuses every read: a field a past-point view cannot answer from. */
  static <K, V> Map<K, V> unavailable(String what) {
    return new AbstractMap<>() {
      private IllegalStateException refuse() {
        return new IllegalStateException(what + " is not available at a past point");
      }

      @Override
      public V get(Object key) {
        throw refuse();
      }

      @Override
      public boolean containsKey(Object key) {
        throw refuse();
      }

      @Override
      public int size() {
        throw refuse();
      }

      @Override
      public Set<Map.Entry<K, V>> entrySet() {
        throw refuse();
      }
    };
  }
}
