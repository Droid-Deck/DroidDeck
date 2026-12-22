# Xbox backend for DroidDeck

DroidDeck uses the Nexus backend protocol with a native Linux AArch64 CLI and
service. It does not install the Nexus desktop launcher or x86 Linux Wine.
`backend.lock.json` pins the Nexus backend (domsvoboda/nexus-backend, a fork of
Xodus that carries Nexus's changes as commits), its Xodus base, Rust and the
Cargo.lock checksum. `runtime.lock.json` pins the Nexus Windows runtime release
(domsvoboda/nexus-runtime) and each extracted PE DLL. `prepare.py` verifies the
source revision and Cargo.lock before applying the local transport, launch and
library patches.

`droiddeck-cloud-token.patch` adds `xodus-cli cloud-token`: the stored account's
Xbox Cloud Gaming sign-in (XSTS for `http://gssv.xboxlive.com/`, then the streaming
service's `/v2/login/user`) and the login proof token a session's `/connect` step
takes. It prints one JSON object and never opens a login or provisions a device.
Ported from Bannerlator.

`droiddeck-library-subscriptions.patch` queries fresh subscription membership
alongside product entitlements using the same Store session, account and market.
Android can validate a Game Pass child's parent plan when that plan is absent
from the product response. A failed membership query fails the refresh and
preserves the previous library. Empty membership results add no plan evidence;
valid plans already present in the product response retain their existing checks.

Build on AArch64 Ubuntu 24.04 with Rust from the lock, a C/C++ compiler, OpenSSL
development headers, pkg-config, protoc, CMake, Git, Python 3 and xz:

```sh
bash tools/xbox/build.sh
```

On macOS, `bash tools/xbox/build-local.sh` uses an AArch64 Ubuntu container.
`tools/build_local.sh` includes this step and caches it by recipe inputs. CI
builds the same recipe on `ubuntu-24.04-arm` and transfers the result to the APK
job. Cache hits still download that build's Xbox artifact before APK assembly.
The build runs account-free CLI, credential and streaming tests. It retains the
patched backend source archive and the checksum-verified runtime source archive
in the build cache and publishes both in CI's `xbox-corresponding-source`
artifact; distribute corresponding sources with published binaries.

`droiddeck-credential-fallback.patch` names the reason when the backend cannot reach the
app's credential socket (`NEXUS_CREDENTIAL_ERROR_V1 socket-refused`, `-denied`, ...) and then
uses a keyed loopback port the app also listens on; some devices refuse the abstract socket
from inside PRoot. The key is passed in the backend's environment only.

`droiddeck-licensing-device-ticket.patch` sends a delegation-compact device ticket to content
licensing in the licensing wire form (`t=` or a bare compact JWE), as user tickets already are;
a plain compact device ticket is sent unchanged. Store license tokens already do this in
nexus-backend 0.2.15 ([@domsvoboda](https://github.com/domsvoboda)'s commit `27c335e`); the
content licensing path does not yet (xodus-gaming/xodus#238).

`droiddeck-dlc-mount.patch`: the C++ XGameRuntime mounts downloadable content only inside a
host-owned workspace named by `XODUS_MOUNT_ROOT`. DroidDeck starts Wine itself, so the
`droiddeck:prepare` session creates that workspace in its launch directory, reports it as
`mountRoot`, and removes it when the session ends; `droiddeck-xbox` passes it to the game.

`droiddeck-credential-diagnostics.patch` names the step behind a `credential-io` failure: the
session lock (`lock-dir-owner`, `lock-file-mode`, `lock-flock-<reason>`, ...), a socket or loopback
exchange that broke after connecting (`socket-exchange-<reason>`), a malformed host reply, or a
missing socket name, port or key. Errno values without a name are spelled with letters, a = 0 ... j = 9.

`droiddeck-credentials.patch` replaces Linux Secret Service with a bounded,
Android abstract socket restricted to the backend process started by the host. The Android host encrypts every persistent
write using its existing Keystore cipher, verifies backend read-backs, and
rejects writes when Keystore is unavailable. No token values enter process
arguments, external storage, application logs or a plaintext credential file.
Account-generation invalidation prevents a signed-out child's later writes from
restoring credentials. Each backend gets its own socket. The host checks the peer UID, the PRoot tracer
owned by its live child, and an executable mapping of the backend file with a matching inode and
SHA-256 against the APK asset. PRoot's loader can occupy `/proc/<pid>/exe`, so
authentication checks the mapped backend image instead. A socket name alone grants no credential operations, including to another
copy of Xodus started by the guest.

Licensed launch-view preparation runs in an Android-owned Xodus child, which
never starts Wine or a game. Steam and DroidDeck launch paths can request
preparation for an installed Xbox title during a live session with an Xbox
account. The reply contains a random launch lease, a materialized executable
path, a game-service socket and the existing PlayFab game token; it contains no
account credential endpoint.
Leases bind product, account and session, expire without heartbeats, and release
idempotently. Cancellation, session stop and account changes revoke leases;
closing the child's stdin lets it remove its private view. Suspension preserves
live leases.
The Proton initialization and game processes do not inherit the raw credential
channel or command-file environment variables. The authenticated GDK bridge
remains available to the game. Like the other stores, games share DroidDeck's
Linux environment and Android UID. The process checks close the direct
credential-socket route; they do not isolate writable runtime files, prevent
same-UID process tampering, or provide a sandbox against malicious games.

Microsoft sign-in uses Nexus's private stdio protocol in an isolated Android
WebView process. Its page bridge is restricted to the allowed Microsoft/Xbox
HTTPS origins and the main frame; it has no credential-store or launcher API.
Cookies and page storage are cleared for each attempt. This protocol requires
an embedded host for CloudExperienceHost messages; opening its URL in an ordinary
Android browser does not complete it. Passkey behavior needs device testing.

`droiddeck-launch-view.patch` materializes all licensed encrypted images,
including DLLs, in a private temporary directory. Original package files remain
encrypted, and the temporary view is removed after the Wine child exits. Wine
receives normal files with no Xodus FD-map requirement. This costs temporary
storage proportional to the encrypted images. The app keeps the account service
alive for the session; an authenticated loopback bridge carries GDK requests.
Wine's builtin PE marker makes `WINEDLLOVERRIDES=n` reject the Nexus modules.
The extractor verifies their original hashes, then changes only that 16-byte DOS
stub marker to `DroidDeck native`; code, imports and exports stay unchanged. This
lets ARM64EC Wine load the AMD64 modules through its normal native DLL path.
Only each Xbox game's prefix receives these Windows modules. Existing
Steam games and other store prefixes retain their selected runtimes.

`droiddeck-legacy-packages.patch` lets the plan, license and extract verbs handle a legacy
package. A bundle is expanded in place, nesting is bounded at three, and each inner EAppx
container is decrypted with the same content keys; inner files without an EAppx header are left
as extracted. `streaming` still serves MSIXVC only.

`droiddeck-legacy-install.patch` adds `xodus-cli legacy-install`: resolve, license, download,
extract, hoist. Resolution asks the Xbox content service first and Windows Update
(`fe3cr.delivery.mp.microsoft.com`, SOAP) second, because some legacy products return no files
from the content service. The WU endpoint needs no Xbox credential but chains to Microsoft's ECC
Product Root CA 2018, which Android's CA bundle does not carry, so that one public root is
pinned in `wu-root.pem` for these requests. Only `.eappx`/`.eappxbundle` files from a WU result
are kept; the `.appx` framework packages and `.cab` metadata beside them are dropped. Licensing
runs before the first byte and must return content keys. Bundle members are read in place, and
where the filesystem can punch holes the container blocks already decrypted are freed as the
unpack runs, so an install needs about the size of the download free before it starts. After the
download, the packages' blockmaps give an exact check before anything is unpacked: growth from
inflation, two blocks per file and the data in flight; a failed check keeps the download. Storage
that cannot punch holes needs the download plus the largest container and a tenth of it before the
download, and the container plus its full unpacked size after it; a package that cannot be measured
(a bundle with compressed members) counts its own size and a tenth. A container is renamed to
`.unpacking` before its first block is freed, so an interrupted unpack downloads it again, and it is
renamed back when the filesystem refuses the first punch. An intact download is reusable, but
only writable containers count toward reclaimable space. If a tight-space install cannot reclaim
blocks from its actual container, it stops rather than treating reclaim as optional. Extraction
writes to a marked staging area and records when it finishes before checking publish collisions.
Before publishing, the installer verifies the license for the recorded build. If that build is
permanently refused before any live files move, it can try another build. An interrupted publication
finishes the already-licensed file moves for that exact build, without combining builds or downloading
again. Updates leave unrelated files in place. Android retires the completed receipt only after
recording the install, so an interrupted registration can also retry without another download.
The download has no control channel: cancelling kills it and the next attempt starts that
container from zero.

`droiddeck-legacy-offer-parent.patch` keeps an entitlement whose `satisfiedByProductId` is a GUID.
A purchased original Xbox or Xbox 360 title names its marketplace offer there (Red Faction II did),
not a Store product, so it is not a subscription plan; the backend dropped the whole row as malformed
and the game never reached the library. The row keeps its own status, trial, sharing and expiry
checks, and any other parent that is not a product id is still rejected.

`droiddeck-msixvc2.patch` installs MSIXVC2 packages, the format Xbox 360 backward-compatible
titles ship in. The package Windows Update serves is only an index (`XboxPackage.cbor`, chunk and
file tables); the files are encrypted, Brotli-compressed segments inside `.box` blobs on the Xbox
content hosts. `streaming` unpacks the index, licenses its content id, derives the package key from
the content key (SP800-108 HMAC-SHA256, label `MSIXVC2:PackageData:AES_256_CBC`), unwraps each
segment key with AES-256-CBC, fetches adjacent segments in one ranged request, and checks the
SHA-384 of every stored segment, decompressed segment and finished file before it is renamed into
place. Files already complete are skipped on a retry.

Cloud saves and in-game identity use the reused XGameRuntime/service interfaces;
those are game-dependent. Entitlements distinguish purchases from Game Pass
access, and the backend performs a fresh license check for downloads and launch.
The store lists PC packages it can install: streamed MSIXVC, and the legacy EAppx bundles older
desktop titles still ship as. It does not emulate Xbox consoles. A package whose manifest names
a view entry point is started through the app-model host in `compat/uwp-host.dll` (built from
`tools/xbox/uwp-host`); a package naming `Windows.FullTrustApplication` still starts as an
ordinary Win32 executable. Update / verify refreshes an installed package through the normal licensed
streaming path. Manage content resolves manifest-related licensed PC DLC into
separate content roots and checks its parent identity after download. These
flows still require game/account validation; runtime API presence does not
establish that they work on Thor.

## Horizon Life and the Live Configuration service

Forza Horizon 4's online mode asks its own Live Configuration service for a
matchmaking configuration. The endpoint is a literal in the title's executable, so
nothing in this backend or on the device supplies it; find it with
`tools/xbox/inspect-live-endpoint.py <title.exe> maelstrom`, which prints the
title's own endpoint table without this repository storing any address.

That name currently answers NXDOMAIN to every resolver asked, including the one on
a PC that plays online normally, and the route POST it is used for fails on the
device and on that PC alike (`err=12007`, `0x80072ee7`). It is therefore **not**
the reason a join stalls: the failure is present in traces that go on to complete
the rest of the matchmaking sequence.

What the traces do show, and what is still unexplained, is how far the sequence
gets. Lobby creation and host assignment succeed (`201`, then `412`/`200`),
presence and the RTA WebSocket are up, `serviceconfigs`/`sessionTemplates` traffic
continues, `gameserverds` deployments and `xplatqosservers` are fetched, and the
`InsecureQosTraffic` endpoint pair template is looked up — but the QoS server list
comes back with no device addresses attached, and no QoS probe is sent to any
server FQDN. So the stall sits between the QoS server list and the first probe,
not at the Live Configuration POST.

The omission is on the remote side, not the local one. The title does serialize
its own address — `xbl_devaddr GetLocal`, then `GetSnapshotAsBase64 len=72
valid=1` — from this device's link-local IPv6 and its LAN IPv4, and after each of
the two `GameSession` queries that come back empty it looks the
`InsecureQosTraffic` template up again. What it never calls is
`CreateFromSnapshotBase64`, the call that turns a QoS entry's address into a peer
to measure: with no address on any entry there is nothing to build, so no pair is
created and no probe leaves. The lobby it created also carries an empty member
record (`PUT .../LobbySession/sessions/<id>` with `{"members":{"me":null}}`,
`membersInfo count 0`), and a list of candidates with no address is the same
absence one layer up.

`tools/xbox/fh4-online-run.py` reports this state as `not_joined`; joining needs a
working reference trace from a PC on the same account before the difference can be
named — specifically whether that PC's `xplatqosservers` response carries a
non-empty `serverSecureDeviceAddress` and what request differs when it does.

Upstream contribution restrictions are respected: these are launcher, storage,
build and file-lifecycle adapters in DroidDeck, not submitted reverse-engineering
contributions to Xodus.

Sources and licenses:

- Nexus backend: https://github.com/domsvoboda/nexus-backend, a fork of Xodus
  https://github.com/xodus-gaming/xodus (GPL-3.0, `LICENSE.xodus`).
- Nexus launcher and runtime compatibility files: https://github.com/domsvoboda/nexus-launcher
  (formerly xodus-nexus; MIT, `LICENSE.nexus`, `LICENSE.runtime-compat`).
- XGameRuntime/Wine modules: the exact source archive is identified in
  `runtime.lock.json` (LGPL-2.1, `LICENSE.LGPL-2.1`).
- `libnghttp2.dll`: nghttp2, MIT; its license is retained in the runtime source
  archive and is packaged as `LICENSE.nghttp2`.
