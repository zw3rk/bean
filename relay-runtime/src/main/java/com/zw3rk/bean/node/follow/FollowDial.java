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
package com.zw3rk.bean.node.follow;

/**
 * The dial-side connection knobs a {@link FollowSession#followOnce} caller varies — the small set
 * of differences between the relay's two dialing follow shells (the producer-follow ingress and the
 * swarm peer-follow). Everything else about bringing up an initiator follow connection is
 * identical.
 *
 * @param networkMagic the handshake network magic.
 * @param handshakeTimeoutMillis connect/handshake timeout (ingress 10s; the swarm's 6PN net 5s).
 * @param keepAliveCookie the per-connection-class KeepAlive cookie (a debugging discriminator).
 * @param initialKeepAliveProbe whether to send one synchronous probe before parking (the ingress
 *     producer-follow does, to fail fast on a dead dial; the swarm relies on the periodic prober).
 */
public record FollowDial(
    long networkMagic,
    int handshakeTimeoutMillis,
    int keepAliveCookie,
    boolean initialKeepAliveProbe) {}
