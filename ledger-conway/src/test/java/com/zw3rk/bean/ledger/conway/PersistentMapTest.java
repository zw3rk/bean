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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link PersistentMap} and {@link PersistentSet} against {@link HashMap} and {@link HashSet}: the
 * same contents after every update, earlier maps left as they were, and an iteration order that
 * depends on the keys alone. The key type lets a test choose the hash, so that the paths a real
 * hash rarely takes (a shared prefix seven levels deep, keys with one hash) run on every build.
 */
final class PersistentMapTest {

  /** A key with a chosen hash code. Equal when id and hash are equal. */
  private record Key(int id, int hash) {
    @Override
    public int hashCode() {
      return hash;
    }
  }

  private static final Comparator<Key> BY_ID = Comparator.comparingInt(Key::id);

  /**
   * The hash code that {@link PersistentMap#spread} turns into {@code placed}: the inverse of that
   * finalizer. With it a test decides which slot of which level a key lands in.
   */
  private static int placedAt(int placed) {
    int h = placed;
    h ^= h >>> 16;
    h *= 0x7ed1b41d;
    h ^= (h >>> 13) ^ (h >>> 26);
    h *= 0xa5cb9243;
    h ^= h >>> 16;
    return h;
  }

  @Test
  void placedAtIsTheInverseOfTheMapsSpread() {
    Random random = new Random(1);
    for (int i = 0; i < 100_000; i++) {
      int x = random.nextInt();
      assertEquals(x, PersistentMap.spread(placedAt(x)));
    }
  }

  // ── against HashMap ─────────────────────────────────────────────────────────────────────────

  @Test
  void randomUpdatesKeepTheContentsOfAHashMap() {
    for (long seed = 1; seed <= 80; seed++) {
      Random random = new Random(seed);
      int mode = (int) (seed % 4);
      Map<Key, String> model = new HashMap<>();
      PersistentMap<Key, String> map = PersistentMap.empty(BY_ID);
      for (int step = 0; step < 600; step++) {
        int id = random.nextInt(120);
        Key key = new Key(id, hashFor(id, mode));
        if (random.nextInt(3) == 0) {
          PersistentMap<Key, String> next = map.without(key);
          assertEquals(
              model.containsKey(key), next != map, "a removal changes the map iff present");
          model.remove(key);
          map = next;
        } else {
          String value = "v" + random.nextInt(5);
          model.put(key, value);
          map = map.with(key, value);
        }
        assertSameContents(model, map, "seed " + seed + " step " + step);
      }
    }
  }

  /**
   * The hash code of key {@code id} (below 128). Mode 0: all different and well spread. Mode 1:
   * eight hash codes, so most keys share theirs with others. Mode 2: four places that differ in the
   * top two bits only, so every key sits below seven branches and most share a place. Mode 3: every
   * key its own place, all in one slot for the first five levels.
   */
  private static int hashFor(int id, int mode) {
    return switch (mode) {
      case 0 -> id * 0x9E3779B9;
      case 1 -> id % 8;
      case 2 -> placedAt(((id % 4) << 30) | 0x2AAA_AAAA);
      default -> placedAt((id << 25) | 0x0155_5555);
    };
  }

  private static <K, V> void assertSameContents(
      Map<K, V> model, PersistentMap<K, V> map, String at) {
    assertEquals(model.size(), map.size(), at);
    assertEquals(model.isEmpty(), map.isEmpty(), at);
    assertEquals(model, map, at); // HashMap.equals reads map.get and map.size
    assertEquals(map, model, at); // AbstractMap.equals walks map's own entries
    assertEquals(model.hashCode(), map.hashCode(), at);
    Map<K, V> walked = new HashMap<>();
    for (Map.Entry<K, V> e : map.entrySet()) {
      assertNull(walked.put(e.getKey(), e.getValue()), "an entry is iterated once: " + at);
    }
    assertEquals(model, walked, at);
    Map<K, V> visited = new HashMap<>();
    map.forEach((k, v) -> assertNull(visited.put(k, v), at));
    assertEquals(model, visited, at);
    assertEquals(model.keySet(), map.keySet(), at);
    assertEquals(new HashSet<>(model.values()), new HashSet<>(map.values()), at);
    for (K key : model.keySet()) {
      assertTrue(map.containsKey(key), at);
      assertEquals(model.get(key), map.get(key), at);
      assertTrue(map.entrySet().contains(Map.entry(key, model.get(key))), at);
    }
  }

  // ── structure the hash decides ──────────────────────────────────────────────────────────────

  @Test
  void keysWithOneHashLiveTogetherAndComeApartAgain() {
    Key a = new Key(1, 0x1234_5678);
    Key b = new Key(2, 0x1234_5678);
    Key c = new Key(3, 0x1234_5678);
    // Placed where the three are but for the top bit: it parts from them only at the seventh level.
    Key other = new Key(4, placedAt(PersistentMap.spread(0x1234_5678) ^ 0x8000_0000));
    PersistentMap<Key, String> map =
        PersistentMap.<Key, String>empty(BY_ID)
            .with(b, "b")
            .with(other, "o")
            .with(c, "c")
            .with(a, "a");
    assertEquals(4, map.size());
    assertEquals("a", map.get(a));
    assertEquals("b", map.get(b));
    assertEquals("c", map.get(c));
    assertEquals("o", map.get(other));
    assertNull(map.get(new Key(5, 0x1234_5678)), "the same hash, another key");
    assertNull(map.get(new Key(1, other.hash())), "the same id, another hash");

    PersistentMap<Key, String> replaced = map.with(b, "B");
    assertEquals(4, replaced.size());
    assertEquals("B", replaced.get(b));
    assertEquals("b", map.get(b), "the map before the replacement keeps the old value");

    PersistentMap<Key, String> two = map.without(b);
    assertEquals(Map.of(a, "a", c, "c", other, "o"), two);
    PersistentMap<Key, String> one = two.without(c).without(other);
    assertEquals(Map.of(a, "a"), one);
    assertTrue(one.without(a).isEmpty());
    assertSame(one, one.without(b), "removing an absent key of the same hash changes nothing");
    assertEquals(4, map.size(), "and the first map still has all four");
  }

  @Test
  void anUpdateThatChangesNothingReturnsTheSameMap() {
    Key a = new Key(1, 7);
    String value = "v";
    PersistentMap<Key, String> map = PersistentMap.<Key, String>empty(BY_ID).with(a, value);
    assertSame(map, map.with(a, value), "the same key and the same value object");
    assertSame(map, map.without(new Key(2, 7)));
    assertSame(map, map.without(new Key(2, 99)));
    assertNotSame(map, map.with(a, new String("v")), "another object is a replacement");
    PersistentMap<Key, String> empty = PersistentMap.empty(BY_ID);
    assertSame(empty, empty.without(a));
  }

  // ── a reader's map does not change ──────────────────────────────────────────────────────────

  @Test
  void everyEarlierMapStaysWhatItWasWhileLaterOnesAreBuiltFromIt() {
    Random random = new Random(42);
    List<PersistentMap<Key, String>> versions = new ArrayList<>();
    List<Map<Key, String>> contents = new ArrayList<>();
    Map<Key, String> model = new HashMap<>();
    PersistentMap<Key, String> map = PersistentMap.empty(BY_ID);
    for (int step = 0; step < 400; step++) {
      int id = random.nextInt(60);
      Key key = new Key(id, id % 5); // five hashes: collisions throughout
      if (random.nextBoolean()) {
        model.put(key, "v" + step);
        map = map.with(key, "v" + step);
      } else {
        model.remove(key);
        map = map.without(key);
      }
      versions.add(map);
      contents.add(new HashMap<>(model));
    }
    // Branch off the middle version too: the later versions must not see it, nor it them.
    PersistentMap<Key, String> branch = versions.get(200);
    for (int i = 0; i < 60; i++) {
      branch = branch.without(new Key(i, i % 5));
    }
    assertTrue(branch.isEmpty());
    for (int i = 0; i < versions.size(); i++) {
      assertSameContents(contents.get(i), versions.get(i), "version " + i);
    }
  }

  // ── iteration order ─────────────────────────────────────────────────────────────────────────

  @Test
  void iterationOrderDependsOnTheKeysAloneNotOnHowTheMapWasBuilt() {
    List<Key> keys = new ArrayList<>();
    for (int id = 0; id < 300; id++) {
      keys.add(new Key(id, id % 3 == 0 ? 17 : id * 0x9E3779B9)); // a hundred keys share hash 17
    }
    PersistentMap<Key, Integer> ascending = PersistentMap.empty(BY_ID);
    for (Key key : keys) {
      ascending = ascending.with(key, key.id());
    }
    List<Key> expected = new ArrayList<>(ascending.keySet());
    assertEquals(new HashSet<>(keys), new HashSet<>(expected));

    for (long seed = 1; seed <= 20; seed++) {
      List<Key> shuffled = new ArrayList<>(keys);
      Collections.shuffle(shuffled, new Random(seed));
      PersistentMap<Key, Integer> map = PersistentMap.empty(BY_ID);
      // Add everything plus some keys that are removed again, in a shuffled order.
      for (Key key : shuffled) {
        map = map.with(key, key.id()).with(new Key(key.id() + 1000, key.hash()), -1);
      }
      Collections.shuffle(shuffled, new Random(seed + 100));
      for (Key key : shuffled) {
        map = map.without(new Key(key.id() + 1000, key.hash()));
      }
      assertEquals(expected, new ArrayList<>(map.keySet()), "seed " + seed);
      List<Key> visited = new ArrayList<>();
      map.forEach((key, value) -> visited.add(key));
      assertEquals(expected, visited, "forEach walks in the iterator's order, seed " + seed);
    }
    // Keys of one hash come out in the tie-break order.
    List<Integer> sameHash = new ArrayList<>();
    for (Key key : expected) {
      if (key.hash() == 17) {
        sameHash.add(key.id());
      }
    }
    List<Integer> sorted = new ArrayList<>(sameHash);
    Collections.sort(sorted);
    assertEquals(sorted, sameHash);
  }

  // ── the Map and Set contracts a reader relies on ────────────────────────────────────────────

  @Test
  void theMapIsUnmodifiableAndRefusesNull() {
    Key a = new Key(1, 1);
    PersistentMap<Key, String> map = PersistentMap.<Key, String>empty(BY_ID).with(a, "a");
    assertThrows(UnsupportedOperationException.class, () -> map.put(new Key(2, 2), "b"));
    assertThrows(UnsupportedOperationException.class, () -> map.remove(a));
    assertThrows(UnsupportedOperationException.class, map::clear);
    assertThrows(
        UnsupportedOperationException.class, () -> map.entrySet().iterator().next().setValue("x"));
    Iterator<Key> keys = map.keySet().iterator();
    keys.next();
    assertThrows(UnsupportedOperationException.class, keys::remove);
    assertThrows(NoSuchElementException.class, keys::next);
    assertEquals(Map.of(a, "a"), map, "nothing above changed it");

    assertThrows(NullPointerException.class, () -> map.get(null));
    assertThrows(NullPointerException.class, () -> map.containsKey(null));
    assertThrows(NullPointerException.class, () -> map.with(null, "x"));
    assertThrows(NullPointerException.class, () -> map.with(a, null));
    assertThrows(NullPointerException.class, () -> map.without(null));
    assertThrows(NullPointerException.class, () -> PersistentMap.empty(null));
    Map<Key, String> withNull = new HashMap<>();
    withNull.put(a, null);
    assertThrows(NullPointerException.class, () -> PersistentMap.copyOf(withNull, BY_ID));
    assertFalse(map.containsKey("a key of another type"));
    assertFalse(map.entrySet().contains("not an entry"));
  }

  @Test
  void copyOfHoldsTheSourcesMappings() {
    Map<Key, String> source = new HashMap<>();
    for (int id = 0; id < 500; id++) {
      source.put(new Key(id, id % 7 == 0 ? 3 : id * 31), "v" + id);
    }
    PersistentMap<Key, String> copy = PersistentMap.copyOf(source, BY_ID);
    assertSameContents(source, copy, "copyOf");
    source.clear();
    assertEquals(500, copy.size(), "a copy, not a view");
  }

  @Test
  void theSetBehavesAsAHashSetAndKeepsEarlierSetsAsTheyWere() {
    Random random = new Random(7);
    Set<Key> model = new HashSet<>();
    PersistentSet<Key> set = PersistentSet.empty(BY_ID);
    List<PersistentSet<Key>> versions = new ArrayList<>();
    List<Set<Key>> contents = new ArrayList<>();
    for (int step = 0; step < 500; step++) {
      int id = random.nextInt(80);
      Key key = new Key(id, id % 6);
      if (random.nextInt(3) == 0) {
        PersistentSet<Key> next = set.without(key);
        assertEquals(model.remove(key), next != set);
        set = next;
      } else {
        PersistentSet<Key> next = set.with(key);
        assertEquals(model.add(key), next != set, "adding a member returns the same set");
        set = next;
      }
      assertEquals(model, set);
      assertEquals(set, model);
      assertEquals(model.hashCode(), set.hashCode());
      assertEquals(model.size(), set.size());
      assertEquals(model.isEmpty(), set.isEmpty());
      assertEquals(model, new HashSet<>(set));
      Set<Key> visited = new HashSet<>();
      set.forEach(visited::add);
      assertEquals(model, visited);
      versions.add(set);
      contents.add(new HashSet<>(model));
    }
    for (int i = 0; i < versions.size(); i++) {
      assertEquals(contents.get(i), versions.get(i), "version " + i);
    }
    PersistentSet<Key> last = set;
    assertThrows(UnsupportedOperationException.class, () -> last.add(new Key(999, 1)));
    assertThrows(NullPointerException.class, () -> last.contains(null));
    assertThrows(NullPointerException.class, () -> last.with(null));
    assertEquals(model, PersistentSet.copyOf(model, BY_ID));
  }
}
