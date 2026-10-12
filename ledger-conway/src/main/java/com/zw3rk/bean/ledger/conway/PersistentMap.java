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
import java.util.Comparator;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * An immutable hash map whose updates share structure with the map they start from: {@link #with}
 * and {@link #without} return a new map and copy only the path to the changed key, a few small
 * arrays, so an update costs about the same whether the map holds ten keys or a million. The map a
 * reader holds never changes. This is what lets {@link VoteDelegationState} hand out the state
 * after every block without copying it (a hash array mapped trie; Bagwell, "Ideal Hash Trees").
 *
 * <p>It is an unmodifiable {@link Map}: the mutators of that interface throw, and a {@code null}
 * key or value is refused with a {@link NullPointerException}, in lookups too, as the maps of
 * {@link Map#copyOf} do.
 *
 * <p><b>Iteration order is a function of the keys alone.</b> Entries come out ordered by the bits
 * of the key's hash, and keys whose hashes are equal by the tie-break order given at construction.
 * Two maps with the same keys iterate in the same order whatever sequence of updates built them, in
 * every JVM, provided the keys' {@code hashCode} is itself stable (a {@link Credential}'s is: it is
 * computed from its bytes).
 *
 * <p>Layout. A {@link Branch} consumes five bits of the hash and holds up to 32 slots, present
 * slots only, in index order. A slot is an {@link Entry}, a {@link Collision} (two or more keys
 * with the same hash) or a deeper {@link Branch}. Seven levels consume all 32 bits, so the trie is
 * at most seven branches deep. A removal collapses a branch that is left with a single entry back
 * into its parent.
 */
final class PersistentMap<K, V> extends AbstractMap<K, V> {

  private static final int BITS = 5;
  private static final int MASK = (1 << BITS) - 1;

  /** Branch levels: shifts 0, 5, ..., 30. */
  private static final int MAX_DEPTH = 7;

  /** One mapping; a slot that holds a single key. {@code hash} is the spread hash of the key. */
  private static final class Entry<K, V> implements Map.Entry<K, V> {
    final int hash;
    final K key;
    final V value;

    Entry(int hash, K key, V value) {
      this.hash = hash;
      this.key = key;
      this.value = value;
    }

    @Override
    public K getKey() {
      return key;
    }

    @Override
    public V getValue() {
      return value;
    }

    @Override
    public V setValue(V ignored) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Map.Entry<?, ?> e && key.equals(e.getKey()) && value.equals(e.getValue());
    }

    @Override
    public int hashCode() {
      return key.hashCode() ^ value.hashCode();
    }

    @Override
    public String toString() {
      return key + "=" + value;
    }
  }

  /** Two or more mappings whose keys share one hash, in tie-break order. */
  private static final class Collision<K, V> {
    final int hash;
    final Entry<K, V>[] entries;

    Collision(int hash, Entry<K, V>[] entries) {
      this.hash = hash;
      this.entries = entries;
    }
  }

  /** An inner node. Bit {@code i} of {@code bitmap} is set when index {@code i} has a slot. */
  private static final class Branch {
    final int bitmap;
    final Object[] slots;

    Branch(int bitmap, Object[] slots) {
      this.bitmap = bitmap;
      this.slots = slots;
    }
  }

  private final Branch root; // null: empty
  private final int size;
  private final Comparator<? super K> tieBreak;

  private PersistentMap(Branch root, int size, Comparator<? super K> tieBreak) {
    this.root = root;
    this.size = size;
    this.tieBreak = tieBreak;
  }

  /**
   * The empty map. {@code tieBreak} orders keys whose hashes are equal; it must return 0 only for
   * keys that are {@code equals}.
   */
  static <K, V> PersistentMap<K, V> empty(Comparator<? super K> tieBreak) {
    return new PersistentMap<>(null, 0, Objects.requireNonNull(tieBreak, "tieBreak"));
  }

  /** A map with the mappings of {@code source}. */
  static <K, V> PersistentMap<K, V> copyOf(
      Map<? extends K, ? extends V> source, Comparator<? super K> tieBreak) {
    PersistentMap<K, V> out = empty(tieBreak);
    for (Map.Entry<? extends K, ? extends V> e : source.entrySet()) {
      out = out.with(e.getKey(), e.getValue());
    }
    return out;
  }

  // ---- updates ---------------------------------------------------------------------------------

  /**
   * This map with {@code key} mapped to {@code value}. Returns {@code this} when the key already
   * maps to that very object.
   */
  PersistentMap<K, V> with(K key, V value) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(value, "value");
    Entry<K, V> entry = new Entry<>(spread(key.hashCode()), key, value);
    if (root == null) {
      return new PersistentMap<>(new Branch(bit(entry.hash, 0), new Object[] {entry}), 1, tieBreak);
    }
    boolean[] added = new boolean[1];
    Branch next = put(root, 0, entry, added);
    return next == root ? this : new PersistentMap<>(next, added[0] ? size + 1 : size, tieBreak);
  }

  /** This map without {@code key}. Returns {@code this} when the key is not mapped. */
  PersistentMap<K, V> without(Object key) {
    Objects.requireNonNull(key, "key");
    if (root == null) {
      return this;
    }
    Object next = remove(root, 0, spread(key.hashCode()), key);
    if (next == root) {
      return this;
    }
    if (next == null) {
      return new PersistentMap<>(null, 0, tieBreak);
    }
    // The root stays a branch: a single entry that collapsed out of it is wrapped again.
    Branch nextRoot =
        next instanceof Branch b ? b : new Branch(bit(hashOf(next), 0), new Object[] {next});
    return new PersistentMap<>(nextRoot, size - 1, tieBreak);
  }

  private Branch put(Branch node, int shift, Entry<K, V> entry, boolean[] added) {
    int bit = bit(entry.hash, shift);
    int index = Integer.bitCount(node.bitmap & (bit - 1));
    if ((node.bitmap & bit) == 0) {
      added[0] = true;
      return new Branch(node.bitmap | bit, inserted(node.slots, index, entry));
    }
    Object slot = node.slots[index];
    Object next =
        slot instanceof Branch child
            ? put(child, shift + BITS, entry, added)
            : putAtLeaf(slot, shift + BITS, entry, added);
    return next == slot ? node : new Branch(node.bitmap, replaced(node.slots, index, next));
  }

  /**
   * {@code leaf} is an {@link Entry} or a {@link Collision}; the result replaces it in its slot.
   */
  @SuppressWarnings("unchecked")
  private Object putAtLeaf(Object leaf, int shiftBelow, Entry<K, V> entry, boolean[] added) {
    int leafHash = hashOf(leaf);
    if (leafHash != entry.hash) {
      added[0] = true;
      return split(leaf, leafHash, entry, shiftBelow);
    }
    if (leaf instanceof Entry<?, ?>) {
      Entry<K, V> existing = (Entry<K, V>) leaf;
      if (existing.key.equals(entry.key)) {
        return existing.value == entry.value ? existing : entry;
      }
      added[0] = true;
      Entry<K, V>[] pair =
          tieBreak.compare(existing.key, entry.key) <= 0
              ? new Entry[] {existing, entry}
              : new Entry[] {entry, existing};
      return new Collision<>(entry.hash, pair);
    }
    Collision<K, V> collision = (Collision<K, V>) leaf;
    Entry<K, V>[] entries = collision.entries;
    for (int i = 0; i < entries.length; i++) {
      if (entries[i].key.equals(entry.key)) {
        if (entries[i].value == entry.value) {
          return collision;
        }
        Entry<K, V>[] copy = entries.clone();
        copy[i] = entry;
        return new Collision<>(collision.hash, copy);
      }
    }
    added[0] = true;
    int at = 0;
    while (at < entries.length && tieBreak.compare(entries[at].key, entry.key) <= 0) {
      at++;
    }
    Entry<K, V>[] grown = new Entry[entries.length + 1];
    System.arraycopy(entries, 0, grown, 0, at);
    grown[at] = entry;
    System.arraycopy(entries, at, grown, at + 1, entries.length - at);
    return new Collision<>(collision.hash, grown);
  }

  /** The branch that holds {@code leaf} and {@code entry}, whose hashes differ, from this level. */
  private static Branch split(Object leaf, int leafHash, Entry<?, ?> entry, int shift) {
    int a = (leafHash >>> shift) & MASK;
    int b = (entry.hash >>> shift) & MASK;
    if (a == b) {
      // The hashes differ, so they part at a later level: at most the seventh.
      return new Branch(1 << a, new Object[] {split(leaf, leafHash, entry, shift + BITS)});
    }
    return new Branch(
        (1 << a) | (1 << b), a < b ? new Object[] {leaf, entry} : new Object[] {entry, leaf});
  }

  /**
   * {@code node} without {@code key}: the same node when the key is absent, {@code null} when the
   * node becomes empty, the one remaining entry or collision when only that is left, else a new
   * branch.
   */
  private Object remove(Branch node, int shift, int hash, Object key) {
    int bit = bit(hash, shift);
    if ((node.bitmap & bit) == 0) {
      return node;
    }
    int index = Integer.bitCount(node.bitmap & (bit - 1));
    Object slot = node.slots[index];
    Object next =
        slot instanceof Branch child
            ? remove(child, shift + BITS, hash, key)
            : removeAtLeaf(slot, hash, key);
    if (next == slot) {
      return node;
    }
    if (next == null) {
      if (node.slots.length == 1) {
        return null;
      }
      if (node.slots.length == 2 && !(node.slots[1 - index] instanceof Branch)) {
        return node.slots[1 - index];
      }
      return new Branch(node.bitmap & ~bit, removed(node.slots, index));
    }
    if (node.slots.length == 1 && !(next instanceof Branch)) {
      return next;
    }
    return new Branch(node.bitmap, replaced(node.slots, index, next));
  }

  /** As {@link #remove} for a slot that is an {@link Entry} or a {@link Collision}. */
  @SuppressWarnings("unchecked")
  private Object removeAtLeaf(Object leaf, int hash, Object key) {
    if (leaf instanceof Entry<?, ?> entry) {
      return entry.hash == hash && entry.key.equals(key) ? null : leaf;
    }
    Collision<K, V> collision = (Collision<K, V>) leaf;
    if (collision.hash != hash) {
      return leaf;
    }
    Entry<K, V>[] entries = collision.entries;
    for (int i = 0; i < entries.length; i++) {
      if (entries[i].key.equals(key)) {
        if (entries.length == 2) {
          return entries[1 - i];
        }
        Entry<K, V>[] shrunk = new Entry[entries.length - 1];
        System.arraycopy(entries, 0, shrunk, 0, i);
        System.arraycopy(entries, i + 1, shrunk, i, entries.length - i - 1);
        return new Collision<>(collision.hash, shrunk);
      }
    }
    return leaf;
  }

  // ---- the mutators of java.util.Map: refused, whatever the argument ---------------------------

  @Override
  public V put(K key, V value) {
    throw new UnsupportedOperationException();
  }

  @Override
  public V remove(Object key) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void putAll(Map<? extends K, ? extends V> source) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void clear() {
    throw new UnsupportedOperationException();
  }

  // ---- lookups ---------------------------------------------------------------------------------

  @Override
  public V get(Object key) {
    Entry<K, V> entry = find(key);
    return entry == null ? null : entry.value;
  }

  @Override
  public boolean containsKey(Object key) {
    return find(key) != null;
  }

  @SuppressWarnings("unchecked")
  private Entry<K, V> find(Object key) {
    Objects.requireNonNull(key, "key");
    int hash = spread(key.hashCode());
    Branch node = root;
    for (int shift = 0; node != null; shift += BITS) {
      int bit = bit(hash, shift);
      if ((node.bitmap & bit) == 0) {
        return null;
      }
      Object slot = node.slots[Integer.bitCount(node.bitmap & (bit - 1))];
      if (slot instanceof Branch child) {
        node = child;
      } else if (slot instanceof Entry<?, ?> entry) {
        return entry.hash == hash && entry.key.equals(key) ? (Entry<K, V>) entry : null;
      } else {
        Collision<K, V> collision = (Collision<K, V>) slot;
        if (collision.hash == hash) {
          for (Entry<K, V> entry : collision.entries) {
            if (entry.key.equals(key)) {
              return entry;
            }
          }
        }
        return null;
      }
    }
    return null;
  }

  @Override
  public int size() {
    return size;
  }

  @Override
  public boolean isEmpty() {
    return size == 0;
  }

  @Override
  public void forEach(BiConsumer<? super K, ? super V> action) {
    Objects.requireNonNull(action, "action");
    if (root != null) {
      forEach(root, action);
    }
  }

  @SuppressWarnings("unchecked")
  private void forEach(Branch node, BiConsumer<? super K, ? super V> action) {
    for (Object slot : node.slots) {
      if (slot instanceof Branch child) {
        forEach(child, action);
      } else if (slot instanceof Entry<?, ?> entry) {
        action.accept((K) entry.key, (V) entry.value);
      } else {
        for (Entry<K, V> entry : ((Collision<K, V>) slot).entries) {
          action.accept(entry.key, entry.value);
        }
      }
    }
  }

  @Override
  public Set<Map.Entry<K, V>> entrySet() {
    return new AbstractSet<>() {
      @Override
      public Iterator<Map.Entry<K, V>> iterator() {
        return new EntryIterator();
      }

      @Override
      public int size() {
        return size;
      }

      @Override
      public boolean contains(Object o) {
        if (!(o instanceof Map.Entry<?, ?> e) || e.getKey() == null) {
          return false;
        }
        Entry<K, V> mine = find(e.getKey());
        return mine != null && mine.value.equals(e.getValue());
      }
    };
  }

  /** Walks the trie in slot order with an explicit stack, one frame per branch level. */
  private final class EntryIterator implements Iterator<Map.Entry<K, V>> {
    private final Object[][] slots = new Object[MAX_DEPTH][];
    private final int[] cursor = new int[MAX_DEPTH];
    private int depth = -1;
    private Entry<K, V>[] collision;
    private int collisionCursor;
    private Entry<K, V> next;

    EntryIterator() {
      if (root != null) {
        depth = 0;
        slots[0] = root.slots;
      }
      next = advance();
    }

    @SuppressWarnings("unchecked")
    private Entry<K, V> advance() {
      while (true) {
        if (collision != null) {
          if (collisionCursor < collision.length) {
            return collision[collisionCursor++];
          }
          collision = null;
        }
        if (depth < 0) {
          return null;
        }
        Object[] level = slots[depth];
        int i = cursor[depth];
        if (i == level.length) {
          depth--;
          continue;
        }
        cursor[depth] = i + 1;
        Object slot = level[i];
        if (slot instanceof Branch child) {
          depth++;
          slots[depth] = child.slots;
          cursor[depth] = 0;
        } else if (slot instanceof Entry<?, ?> entry) {
          return (Entry<K, V>) entry;
        } else {
          collision = ((Collision<K, V>) slot).entries;
          collisionCursor = 0;
        }
      }
    }

    @Override
    public boolean hasNext() {
      return next != null;
    }

    @Override
    public Map.Entry<K, V> next() {
      Entry<K, V> current = next;
      if (current == null) {
        throw new NoSuchElementException();
      }
      next = advance();
      return current;
    }
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static int hashOf(Object leaf) {
    return leaf instanceof Entry<?, ?> entry ? entry.hash : ((Collision<?, ?>) leaf).hash;
  }

  private static int bit(int hash, int shift) {
    return 1 << ((hash >>> shift) & MASK);
  }

  /**
   * The finalizer of MurmurHash3: every input bit reaches every output bit, so the low five bits
   * that pick the first slot are as good as any others. A bijection: two keys collide here exactly
   * when their {@code hashCode}s are equal. Package-visible so a test can choose a key's place.
   */
  static int spread(int h) {
    h ^= h >>> 16;
    h *= 0x85ebca6b;
    h ^= h >>> 13;
    h *= 0xc2b2ae35;
    h ^= h >>> 16;
    return h;
  }

  private static Object[] inserted(Object[] slots, int index, Object value) {
    Object[] out = new Object[slots.length + 1];
    System.arraycopy(slots, 0, out, 0, index);
    out[index] = value;
    System.arraycopy(slots, index, out, index + 1, slots.length - index);
    return out;
  }

  private static Object[] replaced(Object[] slots, int index, Object value) {
    Object[] out = slots.clone();
    out[index] = value;
    return out;
  }

  private static Object[] removed(Object[] slots, int index) {
    Object[] out = new Object[slots.length - 1];
    System.arraycopy(slots, 0, out, 0, index);
    System.arraycopy(slots, index + 1, out, index, slots.length - index - 1);
    return out;
  }
}
