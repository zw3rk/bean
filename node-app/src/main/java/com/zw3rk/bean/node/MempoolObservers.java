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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.TxObserver;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Combinators for {@link TxObserver}s.
 *
 * <p>{@link Mempool#observe} holds a single observer slot: every {@code observe} call replaces
 * the previously installed observer, so a second installer that does not know about the first
 * silently drops it (today that is {@code MempoolBoot}'s LENIENT reject log versus {@link
 * LocliTraceHookup}'s trace observer). There is no getter for the installed observer, so the
 * discipline is: whoever installs passes the previously installed observer explicitly, and
 * combines with {@link #chain} instead of replacing — no installed observer is ever dropped.
 */
public final class MempoolObservers {

  private static final System.Logger LOG = System.getLogger(MempoolObservers.class.getName());

  private MempoolObservers() {}

  /**
   * One observer that runs each of {@code observers} in order on every observation. Null entries
   * are skipped (so callers can pass a possibly-absent previously installed observer straight
   * through); with no non-null entries the result is a no-op. Each member runs in isolation: a
   * throwing member is logged and the rest still run (the mempool already ignores observer
   * failures, but a chain must not depend on that).
   */
  public static TxObserver chain(TxObserver... observers) {
    Objects.requireNonNull(observers, "observers");
    List<TxObserver> members = new ArrayList<>(observers.length);
    for (TxObserver observer : observers) {
      if (observer != null) {
        members.add(observer);
      }
    }
    return dispatch(members);
  }

  /** As {@link #chain(TxObserver...)} over a list (which may itself hold nulls). */
  public static TxObserver chain(List<TxObserver> observers) {
    Objects.requireNonNull(observers, "observers");
    List<TxObserver> members = new ArrayList<>(observers.size());
    for (TxObserver observer : observers) {
      if (observer != null) {
        members.add(observer);
      }
    }
    return dispatch(members);
  }

  private static TxObserver dispatch(List<TxObserver> members) {
    List<TxObserver> snapshot = List.copyOf(members);
    return observation -> {
      for (TxObserver member : snapshot) {
        try {
          member.observed(observation);
        } catch (RuntimeException e) {
          LOG.log(System.Logger.Level.WARNING, "chained mempool observer failed: " + e);
        }
      }
    };
  }
}
