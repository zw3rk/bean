---
type: Research
title: "Mux wire format (SDU framing)"
---

# Mux wire format (SDU framing)

**Verified** against `foliage/_cache/network-mux/0.1.0.0/src/Network/Mux/Codec.hs`.

The multiplexer runs many mini-protocols over one bearer (TCP for N2N). Each
segment ("SDU") is an 8-byte header + payload, **big-endian**:

```
 0                   1                   2                   3
 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                     transmission time (u32)                   |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|M|        mini-protocol num (15b)|            length (u16)     |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
```

- **transmission time** — low 32 bits of the sender's monotonic clock in µs
  (`RemoteClockModel`). Informational; we stamp `monotonicMicros & 0xFFFFFFFF`.
- **M (bit 15 of word 2)** — direction: `0` = Initiator, `1` = Responder
  (`n .|. 0x8000` on encode; `a .&. 0x8000` on decode).
- **mini-protocol num** — `a .&. 0x7fff`.
- **length** — payload byte length; **max 65535**, so messages larger than one
  SDU's `maxSduSize` (~12288 in practice) are split across multiple SDUs and
  reassembled per `(num, dir)`.

## Java shape (target)

```java
record SduHeader(int transmissionTimeMicros, int miniProtocolId,
                 boolean responder, int length) {
  static SduHeader read(ByteBuffer b) {              // 8 bytes, BE
    int ts  = b.getInt();
    int w2  = b.getShort() & 0xFFFF;
    int len = b.getShort() & 0xFFFF;
    return new SduHeader(ts, w2 & 0x7FFF, (w2 & 0x8000) != 0, len);
  }
  void write(ByteBuffer b) {
    b.putInt(transmissionTimeMicros);
    b.putShort((short) ((responder ? 0x8000 : 0) | (miniProtocolId & 0x7FFF)));
    b.putShort((short) length);
  }
}
```

## Handshake exception

The Handshake mini-protocol (num 0) runs **before** multiplexing is fully
established and its messages must not be split across SDUs. After version
negotiation, normal multiplexing applies.

## Open questions

- **OPEN:** confirm the negotiated `maxSduSize` source (handshake `versionData`
  vs a fixed default) before tuning egress splitting.
