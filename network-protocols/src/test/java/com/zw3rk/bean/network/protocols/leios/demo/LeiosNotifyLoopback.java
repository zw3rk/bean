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
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

/**
 * A connected loopback TCP mux pair for scripted LeiosNotify (mux 18) tests: one side runs the bean
 * code under test, the test drives the other side with raw bytes. Every scripted read is bounded,
 * so a missing message fails the test instead of hanging it.
 *
 * <p>The rc-2026w41 one-element messages, written from ouroboros-consensus {@code 5cc95f4c} {@code
 * LeiosDemoOnlyTestNotify.hs:303-336} ({@code encodeListLen 1 <> encodeWord tag}): {@code MsgDone
 * [0]}, {@code MsgQuit [1]}, {@code MsgCanceled [2]}, {@code MsgLeiosNotificationRequestNext [3]}.
 */
final class LeiosNotifyLoopback implements AutoCloseable {

  static final HexFormat HEX = HexFormat.of();

  static final String W41_DONE = "8100";
  static final String W41_QUIT = "8101";
  static final String W41_CANCELED = "8102";
  static final String W41_REQUEST_NEXT = "8103";

  /** The w36-line tags bean speaks today: {@code RequestNext [0]}, {@code Done [5]}. */
  static final String W36_REQUEST_NEXT = "8100";

  static final String W36_DONE = "8105";

  /** How long a scripted read waits before the test fails. */
  static final long READ_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10);

  final Mux client;
  final Mux server;
  private final ServerSocket listener;
  private final Socket clientSocket;
  private final Socket serverSocket;

  LeiosNotifyLoopback() throws IOException {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    clientSocket = new Socket(listener.getInetAddress(), listener.getLocalPort());
    serverSocket = listener.accept();
    clientSocket.setTcpNoDelay(true);
    serverSocket.setTcpNoDelay(true);
    client =
        new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
    server =
        new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
    client.start();
    server.start();
  }

  /** The consumer's (initiator's) mux-18 channel. */
  MuxChannel consumer() {
    return client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
  }

  /** The producer's (responder's) mux-18 channel. */
  MuxChannel producer() {
    return server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
  }

  /** Send raw hex on {@code channel}. */
  static void sendHex(MuxChannel channel, String hex) {
    channel.send(HEX.parseHex(hex));
  }

  /** The next item on {@code channel} as hex, or a failure after {@link #READ_TIMEOUT_NANOS}. */
  static String readHex(MuxChannel channel) {
    return HEX.formatHex(channel.receiveItem(READ_TIMEOUT_NANOS));
  }

  @Override
  public void close() throws IOException {
    client.close();
    server.close();
    clientSocket.close();
    serverSocket.close();
    listener.close();
  }
}
