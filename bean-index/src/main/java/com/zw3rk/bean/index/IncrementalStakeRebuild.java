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
package com.zw3rk.bean.index;

import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * Streams the complete live UTxO from an index into an accounting-provider seed.
 *
 * <p>The old aggregate-only stake rebuild was not continuable: it omitted enterprise outputs, every
 * native asset, and the per-output spend index the provider needs. This adapter instead pages every
 * distinct address, resolves every output through {@link QueryIndex#getMatch(OutputRef)} so layered
 * spent overlays win, filters spent outputs, and projects the complete value.
 *
 * <p>The iterable is lazy and valid only inside {@link #withUtxoSeeds}. The whole consumer call
 * runs under one {@link QueryIndex#read} lock, with the exact expected tip checked before and after
 * iteration. Address, output-ref, and asset ordering are all deterministic.
 */
public final class IncrementalStakeRebuild {

  /** Bounds the number of address keys retained by one page. */
  private static final int ADDRESS_PAGE = 4_096;

  private static final Comparator<LedgerTransactionProjection.Asset> ASSET_ORDER =
      (left, right) -> {
        int policy = Arrays.compareUnsigned(left.policyId(), right.policyId());
        return policy != 0 ? policy : Arrays.compareUnsigned(left.assetName(), right.assetName());
      };

  private IncrementalStakeRebuild() {}

  /**
   * Consume a single-use, lazy full-UTxO seed while holding the index read lock.
   *
   * @param index source index
   * @param expectedTip exact index tip the snapshot/provider seed is bound to
   * @param consumer synchronous consumer; the iterable cannot escape this call
   * @return the consumer result
   * @throws IllegalStateException when the index is not at {@code expectedTip}, changes despite its
   *     read contract, or a secondary-index row disagrees with the primary match
   */
  public static <T> T withUtxoSeeds(
      QueryIndex index,
      IndexPoint expectedTip,
      Function<? super Iterable<LedgerAccountingProvider.UtxoSeed>, ? extends T> consumer) {
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(expectedTip, "expectedTip");
    Objects.requireNonNull(consumer, "consumer");
    return index.read(
        () -> {
          requireTip(index, expectedTip, "before UTxO seed scan");
          SeedIterable seeds = new SeedIterable(index);
          try {
            T result = consumer.apply(seeds);
            requireTip(index, expectedTip, "after UTxO seed scan");
            return result;
          } finally {
            seeds.close();
          }
        });
  }

  private static void requireTip(QueryIndex index, IndexPoint expectedTip, String when) {
    Optional<IndexPoint> actual = index.tip();
    if (actual.isEmpty() || !expectedTip.equals(actual.orElseThrow())) {
      throw new IllegalStateException(
          "index tip "
              + actual.map(Object::toString).orElse("origin")
              + " does not match expected UTxO seed tip "
              + expectedTip
              + " "
              + when);
    }
  }

  private static final class SeedIterable implements Iterable<LedgerAccountingProvider.UtxoSeed> {

    private final QueryIndex index;
    private boolean active = true;
    private boolean iterated;

    private SeedIterable(QueryIndex index) {
      this.index = index;
    }

    @Override
    public Iterator<LedgerAccountingProvider.UtxoSeed> iterator() {
      if (!active) {
        throw new IllegalStateException("UTxO seed iterable escaped its index read lock");
      }
      if (iterated) {
        throw new IllegalStateException("UTxO seed iterable is single-use");
      }
      iterated = true;
      return new SeedIterator(index, this);
    }

    private void requireActive() {
      if (!active) {
        throw new IllegalStateException("UTxO seed iterator escaped its index read lock");
      }
    }

    private void close() {
      active = false;
    }
  }

  private static final class SeedIterator implements Iterator<LedgerAccountingProvider.UtxoSeed> {

    private final QueryIndex index;
    private final SeedIterable owner;
    private Iterator<byte[]> addresses = List.<byte[]>of().iterator();
    private Iterator<OutputRef> outputRefs = List.<OutputRef>of().iterator();
    private byte[] afterAddress;
    private boolean addressesExhausted;
    private LedgerAccountingProvider.UtxoSeed next;

    private SeedIterator(QueryIndex index, SeedIterable owner) {
      this.index = index;
      this.owner = owner;
    }

    @Override
    public boolean hasNext() {
      owner.requireActive();
      if (next == null) {
        next = advance();
      }
      return next != null;
    }

    @Override
    public LedgerAccountingProvider.UtxoSeed next() {
      owner.requireActive();
      if (!hasNext()) {
        throw new NoSuchElementException();
      }
      LedgerAccountingProvider.UtxoSeed value = next;
      next = null;
      return value;
    }

    private LedgerAccountingProvider.UtxoSeed advance() {
      while (true) {
        while (outputRefs.hasNext()) {
          OutputRef ref = outputRefs.next();
          Match current =
              index
                  .getMatch(ref)
                  .orElseThrow(
                      () ->
                          new IllegalStateException(
                              "address secondary index references missing output " + ref));
          if (current.isUnspent()) {
            return seed(current);
          }
        }

        if (addresses.hasNext()) {
          byte[] address = addresses.next();
          TreeSet<OutputRef> refs = new TreeSet<>();
          for (Match secondary : index.matchesByAddress(address)) {
            if (!Arrays.equals(address, secondary.address())) {
              throw new IllegalStateException(
                  "address secondary index returned an output under the wrong address");
            }
            refs.add(secondary.ref());
          }
          outputRefs = refs.iterator();
          continue;
        }

        if (addressesExhausted) {
          return null;
        }
        List<byte[]> page = index.pageDistinctAddresses(afterAddress, ADDRESS_PAGE);
        if (page.isEmpty()) {
          addressesExhausted = true;
          continue;
        }
        List<byte[]> owned = validateAddressPage(page, afterAddress);
        afterAddress = owned.get(owned.size() - 1).clone();
        addresses = owned.iterator();
      }
    }
  }

  private static List<byte[]> validateAddressPage(List<byte[]> page, byte[] after) {
    if (page.size() > ADDRESS_PAGE) {
      throw new IllegalStateException(
          "address page exceeded requested limit: " + page.size() + " > " + ADDRESS_PAGE);
    }
    List<byte[]> owned = new ArrayList<>(page.size());
    byte[] previous = after;
    for (byte[] candidate : page) {
      byte[] address = Objects.requireNonNull(candidate, "address page entry").clone();
      if (address.length == 0) {
        throw new IllegalStateException("address page contains an empty address");
      }
      if (previous != null && Arrays.compareUnsigned(address, previous) <= 0) {
        throw new IllegalStateException("address page is not strictly increasing");
      }
      owned.add(address);
      previous = address;
    }
    return List.copyOf(owned);
  }

  private static LedgerAccountingProvider.UtxoSeed seed(Match match) {
    List<LedgerTransactionProjection.Asset> assets =
        match.assets().quantities().entrySet().stream()
            .map(IncrementalStakeRebuild::asset)
            .sorted(ASSET_ORDER)
            .toList();
    LedgerDryRun.InputRef input =
        new LedgerDryRun.InputRef(match.ref().txId(), match.ref().index());
    LedgerTransactionProjection.Output output =
        new LedgerTransactionProjection.Output(
            match.address(), new LedgerTransactionProjection.Value(match.coin(), assets));
    return new LedgerAccountingProvider.UtxoSeed(input, output);
  }

  private static LedgerTransactionProjection.Asset asset(
      java.util.Map.Entry<AssetId, java.math.BigInteger> entry) {
    return new LedgerTransactionProjection.Asset(
        entry.getKey().policyId(), entry.getKey().assetName(), entry.getValue());
  }
}
