# Handshake (N2N, mini-protocol 0)

**Verified** against
`foliage/_cache/ouroboros-network/0.1.0.0/test-cddl/specs/handshake-node-to-node.cddl`
(the in-repo CDDL documents v4+; see the version caveat below).

Runs first, before multiplexing is fully established; messages are not split
across SDUs.

```cddl
handshakeMessage = msgProposeVersions / msgAcceptVersion / msgRefuse
msgProposeVersions = [0, versionTable]            ; client → server
msgAcceptVersion   = [1, versionNumber, nodeToNodeVersionData]
msgRefuse          = [2, refuseReason]
versionTable = { * versionNumber => nodeToNodeVersionData }
nodeToNodeVersionData = [ networkMagic, initiatorAndResponderDiffusionMode ]
networkMagic = 0..4294967295
refuseReason
  = [0, [ *versionNumber ]]      ; VersionMismatch
  / [1, versionNumber, tstr]     ; HandshakeDecodeError
  / [2, versionNumber, tstr]     ; Refused
```

Flow: connect → send `msgProposeVersions` with our supported versions → receive
`msgAcceptVersion` (negotiated version + their data) or `msgRefuse`.

Network magic: **Preview = 2**, Preprod = 1, Mainnet = 764824073.

## Version caveat (load-bearing)

The committed CDDL shows `versionNumber = 7/8/9/10` and a 2-element
`nodeToNodeVersionData`. **Live mainnet/Preview N2N is ~v13/14** (HardForkCombinator),
and from **v11** the version data grew to roughly
`[networkMagic, diffusionMode, peerSharing, query]`.

- **OPEN:** before implementing the codec, run a raw-socket probe against a
  Preview relay to capture the exact `versionTable` offered and the real
  `versionData` arity for v11+. Record the capture here.

## First M1 gate

`PreviewHandshakeIT`: connect to a Preview relay, propose {13,14} with magic 2,
assert an `msgAcceptVersion`. Negative: propose magic 0 → expect `msgRefuse`
(VersionMismatch/Refused) surfaced as a typed exception.
