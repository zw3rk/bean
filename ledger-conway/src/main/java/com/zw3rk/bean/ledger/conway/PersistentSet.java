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

import java.util.AbstractSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * An immutable set whose updates share structure with the set they start from: the keys of a {@link
 * PersistentMap}. {@link #with} and {@link #without} return a new set and leave this one as it is.
 * An unmodifiable {@link java.util.Set}: the mutators of that interface throw, and {@code null} is
 * refused with a {@link NullPointerException}, in {@link #contains} too, as the sets of {@link
 * java.util.Set#copyOf} do. Iteration order is a function of the elements alone (see {@link
 * PersistentMap}).
 */
final class PersistentSet<K> extends AbstractSet<K> {

  private final PersistentMap<K, Boolean> members;

  private PersistentSet(PersistentMap<K, Boolean> members) {
    this.members = members;
  }

  /** The empty set; {@code tieBreak} as for {@link PersistentMap#empty}. */
  static <K> PersistentSet<K> empty(Comparator<? super K> tieBreak) {
    return new PersistentSet<>(PersistentMap.empty(tieBreak));
  }

  /** A set with the elements of {@code source}. */
  static <K> PersistentSet<K> copyOf(
      Collection<? extends K> source, Comparator<? super K> tieBreak) {
    PersistentSet<K> out = empty(tieBreak);
    for (K element : source) {
      out = out.with(element);
    }
    return out;
  }

  /** This set with {@code element}. Returns {@code this} when it is already a member. */
  PersistentSet<K> with(K element) {
    PersistentMap<K, Boolean> next = members.with(element, Boolean.TRUE);
    return next == members ? this : new PersistentSet<>(next);
  }

  /** This set without {@code element}. Returns {@code this} when it is not a member. */
  PersistentSet<K> without(Object element) {
    PersistentMap<K, Boolean> next = members.without(element);
    return next == members ? this : new PersistentSet<>(next);
  }

  @Override
  public boolean contains(Object element) {
    return members.containsKey(element);
  }

  @Override
  public int size() {
    return members.size();
  }

  @Override
  public boolean isEmpty() {
    return members.isEmpty();
  }

  @Override
  public Iterator<K> iterator() {
    return members.keySet().iterator();
  }

  @Override
  public void forEach(Consumer<? super K> action) {
    members.forEach((element, present) -> action.accept(element));
  }

  // ---- the mutators of java.util.Set: refused, whatever the argument ---------------------------

  @Override
  public boolean add(K element) {
    throw new UnsupportedOperationException();
  }

  @Override
  public boolean remove(Object element) {
    throw new UnsupportedOperationException();
  }

  @Override
  public boolean addAll(Collection<? extends K> elements) {
    throw new UnsupportedOperationException();
  }

  @Override
  public boolean removeAll(Collection<?> elements) {
    throw new UnsupportedOperationException();
  }

  @Override
  public boolean retainAll(Collection<?> elements) {
    throw new UnsupportedOperationException();
  }

  @Override
  public boolean removeIf(Predicate<? super K> filter) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void clear() {
    throw new UnsupportedOperationException();
  }
}
