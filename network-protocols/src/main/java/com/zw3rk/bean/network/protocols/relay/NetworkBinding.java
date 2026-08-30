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
package com.zw3rk.bean.network.protocols.relay;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * Everything {@link RelayServer#serve} needs to answer a peer on ONE network magic — the ten
 * per-connection reads that, before Plan B, were instance fields read unconditionally under the
 * assumption that a {@code RelayServer} only ever owns one magic.
 *
 * <p>{@code magic} identifies the network this binding answers for; {@link RelayServer} keys its
 * {@code bindings} map by it. {@code txConsumer}, {@code leiosStore}, and {@code peerSource} are
 * nullable — each toggles an optional serving layer (mempool pull, Leios relay, PeerSharing) off
 * when absent, exactly as the single-network fields did.
 *
 * <p>This record is deliberately dumb data: for the PRIMARY network, {@link
 * RelayServer#effectiveBinding} overlays the still-mutable {@code violations} / {@code
 * leiosStore} / {@code peerSource} volatiles onto a freshly-built instance on every call, so a
 * live {@code violationLog}/{@code leiosRelay}/{@code servePeerSharing} swap keeps taking effect —
 * a secondary network's binding (added via {@code addNetwork}) is a plain immutable value with no
 * such overlay.
 *
 * <p>{@code maxServing} (Plan B step B4) is a per-network POST-handshake serving sub-budget,
 * nested strictly inside the listener's GLOBAL connection cap: it bounds how many of THIS
 * network's peers are served concurrently, so one network on a shared listener cannot starve a
 * sibling's serving capacity. It cannot widen admission — the global cap and per-IP cap still gate
 * every connection before the magic is even known — only narrow one network's share of it. The
 * primary network's binding always carries the listener's full {@code maxConnections} here (a
 * no-op budget, since the global semaphore already bounds it at least as tightly), so a
 * single-network listener can never observe the new code path.
 */
public record NetworkBinding(
    long magic,
    ChainReader reader,
    TxConsumer txConsumer,
    BiFunction<ChainReader, String, ChainReader> perPeerReader,
    Consumer<String> onPeerConnected,
    Consumer<String> onPeerDisconnected,
    ProtocolViolationLog violations,
    TxIngestActivity ingest,
    LeiosRelayStore leiosStore,
    IntFunction<List<PeerAddress>> peerSource,
    int maxServing) {}
