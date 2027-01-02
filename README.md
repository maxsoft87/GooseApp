<p align="center">
  <img src="assets/logo/goose-mobile-logo-256.png" alt="Goose Mobile"
       width="112" height="112" />
</p>

# Goose Mobile

**English** · [Русская версия](README.ru.md)

Android client for `goose serve` over the Agent Client Protocol (ACP). Client
only: the app executes nothing on its own, it connects to a running goose
server and shows its sessions.

The server comes from the goose project of the
[aaif-goose](https://github.com/aaif-goose) organization —
[github.com/aaif-goose/goose](https://github.com/aaif-goose/goose). This
repository holds the phone side only: it does not build, bundle or fork the
server, and the app is useless without one running somewhere else.

Verified against a live **goose 1.64.0–1.65.0** (agentInfo `goose v1.65.0`): the 1.10.0 protocol work was measured against 1.65.0.

```
Phone (EMUI 15 / Android 12)               Server
┌────────────────────────┐            ┌──────────────────────┐
│ Goose Mobile           │    WS      │ goose serve          │
│  ChatActivity          │◄──────────►│  GET /acp (JSON-RPC) │
│  SessionsActivity      │    HTTP    │  /status  /health    │
│  SettingsActivity      │───────────►│                      │
│  GooseForegroundService│            │                      │
└────────────────────────┘            └──────────────────────┘
   connection watchdog: holds the WS open while the screen is locked
```

## Repository layout

| Path | What is in it |
|---|---|
| `Makefile` | single build entry point (`make help`) |
| `src/` | Gradle root: `:acp` (protocol, pure JVM) and `:app` (UI) modules |
| `tools/` | `setup-android-sdk.sh`, `make_icons.py`, `lint_report.py` |
| `assets/logo/` | PNG logos of the app, rendered from the same vector |
| `docs_en/` | protocol, decisions, installing on EMUI (English) |
| `docs_ru/` | the same five documents in Russian |
| `out/` | finished APKs (not tracked; releases carry them) |
| `keystore/` | release signing key (never committed) |
| `README.ru.md` | Russian version of this README |

The Gradle root is deliberately not at the project root: `local.properties` and
`keystore.properties` live in `src/`, and build output goes to `out/`.

## Quick start

```bash
make sdk       # environment: cmdline-tools, platform 34, build-tools, gradle 8.9
make test      # unit tests for :acp (protocol) and :app (chat feed, server paths); no server needed
make lint      # :app lint, target is 0 problems
make apk       # debug APK -> out/
make release   # release APK: minify, v2+v3 signing, zipalign, verification
make icons     # launcher PNG/monochrome icons + PNG logos in assets/logo,
               # all from the ic_launcher_foreground.xml vector
make qa        # test + lint + release
make version   # version, build number and SHA that will go into the APK
make tools-check # check gradle and aapt2 before building
```

Overridable variables: `GRADLE`, `GRADLE_VERSION`, `GRADLE_HOME`, `SDK_DIR`, `BUILD_TOOLS`, `VERSION`,
`GOOSE_LIVE`, `LIVE_URL_OPEN`, `LIVE_URL_KEYED`, `LIVE_KEY`, `PREFER_IPV4`.

### Versioning

`versionName` is `VERSION` (`1.10.0` by default), bumped by hand for a release
worth noticing. `versionCode` is `BUILD_BASE` (100) plus the number of
commits in HEAD: it must grow on every install, otherwise Android refuses to update
the app in place. Both, plus
the short SHA, are computed by the `Makefile` and passed into `:app` as
`-PgooseVersion*` properties — you cannot call git from Gradle's configuration
phase (the configuration is cached, so the build number would get stuck in the
daemon). Consequence: build with `make`; running
`gradle :app:assembleRelease` directly gives `0.0.0`, which is visible on the
settings screen.

The artifact name carries everything: `goose-mobile-<version>-b<build>-<short sha>-release.apk`.
A build from an uncommitted tree is marked `-dirty` in `BuildConfig` (but not in
the file name, so that an artifact link does not change every other second).

`make sdk` prepares the environment: cmdline-tools, `platforms;android-34`,
`build-tools;34.0.0`, platform-tools and Gradle 8.9, then writes
`src/local.properties`. It is idempotent, and every path and version can be
overridden from the environment.

Two things about the toolchain save time. Gradle is pinned, because the `gradle`
in a PATH is usually major version 9 and AGP 8.5.2 only works with 8.x — so
`tools-check` (it runs before `test`, `live`, `lint`, `apk`, `release`) answers
directly: no Gradle, here is how to get it; Gradle from PATH is version 9, only
8.x works; no `aapt2`, the release would ship without zipalign and signature
verification. And if your network reaches Google Maven over IPv4 but not IPv6,
the JVM hangs on downloading dependencies with no read timeout to save it, so
both the script and the `Makefile` set `-Djava.net.preferIPv4Stack=true`
(disable with `make PREFER_IPV4=0`).

Toolchain requirements: JDK 21, Gradle 8.9, AGP 8.5.2, Kotlin 2.0.21,
compileSdk/targetSdk 34, minSdk 24. Google Play Services are not used.

## Installing on a phone

The APK is signed with the release key, so it installs directly. Release assets
are attached to [GitHub Releases](https://github.com/maxsoft87/GooseApp/releases);
the file name carries the version, build number and commit — take the one you
just built or downloaded:

```bash
adb install -r goose-mobile-*-release.apk
```

If the phone has a build with a higher `versionCode`, `adb` refuses — then use
`adb install -r -d`. When the version changes, the app removes all its own
earlier notifications. The **app** icon in the EMUI shade comes from EMUI's own
cache, and `install -r` does not refresh it: a reboot helps, or uninstall +
install from scratch (all sessions live on the server; locally there are only
the address, the key and the settings — deleting is cheap). Details in
[docs_en/install-emui15.md](docs_en/install-emui15.md).

The in-app flow and the mandatory EMUI battery settings are also in
[docs_en/install-emui15.md](docs_en/install-emui15.md).

## Tests

```
:acp  — 68 tests (62 always run, 6 live ones only with GOOSE_LIVE=1)
  Iso8601Test ...........  8   date parser (our own, no java.time)
  ProtocolDecodeTest .... 31   ACP frame decoding, image block shape
  AcpClientTest ......... 23   client against MockWebServer/FakeAgent
  LiveGooseTest .........  6   against a live goose (skipped without GOOSE_LIVE=1)

:app  — 38 tests, pure JVM (no Robolectric, no running server)
  TranscriptTest ........ 23   merging thoughts into one turn block, replay borders,
                       feed rollback, and remembering which card a person expanded
  ChatLinksTest .........  6   link normalization: schemes, wrappers, a port inside the address
  WorkdirsTest ..........  9   path normalization, short name for the chip, candidate list
```

The live run goes through two modes and only against running servers:

```bash
make live LIVE_KEY=mobile-live-test-key
```

How to bring the stand up — [docs_en/live-stand.md](docs_en/live-stand.md). One of the
live tests sends an image and requires the agent to answer about it — that
checks that attachments reach the model, not just the socket.

Note for future test edits: a `@Test` method in JUnit 5 must be `void`. Kotlin
infers the return type from the last expression, and a test ending with
`assertNotNull(obj["key"])` silently **does not run** — it is simply absent from
the report. That is why the harness wrappers (`fixture`, `live`) return `Unit`
explicitly.

## Features

- **Sessions**: list, create, open, delete, close; sorted by last-modified date,
  pull-to-refresh. The list walks every page of `session/list`: the server hands
  out 50 chats plus a cursor, and a chat that missed the first page looked like a
  chat with no history.
- **Chat**: markdown answers, streaming chunks, agent "thoughts", plan with
  progress, token and cost counters. Tool calls are hidden by default (the
  "Show tools" switch in settings) — on a narrow screen they eat a screenful per
  call and carry no decision you could fix from a phone. The header shows the
  **chat name**, not the identifier: goose returns titles only in
  `session/list`, so the name is picked up from there on entry and filled in
  after the first answer; until a name exists it says "New chat"
  ([docs_en/decisions.md §27](docs_en/decisions.md)).
- **Expanded stays expanded.** A reasoning block and a tool card remember that a
  person pressed "Expand": the state lives in a per-session set of keys rather than
  in the feed itself, so it survives a history load — the auto-reload behind the
  watch strip, the "Refresh" button and a reconnect after a drop. Collapsing is
  remembered the same way: a load has no right to open a card, and none to fold one
  ([docs_en/decisions.md §40](docs_en/decisions.md)).
- **The reasoning trace is one card per request, collapsed by default.** The
  `agent_thought_chunk` pieces between two user messages are stitched into a
  single block (a paragraph break is inserted between non-adjacent ones), so
  where a request used to produce dozens of fragments there is now one caption,
  "Reasoning". The card starts collapsed and the text is only laid out when
  expanded — an "Expand"/"Collapse" button sits in the header and tapping the
  header does the same. While the block is open, "Collapse" is repeated at its
  bottom right: a turn of reasoning runs to dozens of lines, and someone who
  has just read them should not have to drag a finger back to the header across
  the whole screen. An ellipsis on the caption honestly means "still thinking":
  it goes away as soon as anything else lands in the feed after the thought
  ([docs_en/decisions.md §30](docs_en/decisions.md) and
  [§33](docs_en/decisions.md)).
- **The chat opens on the last message**: `session/load` streams history in
  batches between `ReplayStarted` and `ReplayFinished`, so a "we are already at
  the end" predicate never held on a growing feed and the chat stayed at the
  start of the conversation. On entry an intent to "stick to the bottom" is now
  enabled: the feed is pulled to the edge during pre-draw (after measure and
  layout), and the intent is cleared only by the first finger gesture —
  programmatic scrolls do not reset it, so streaming no longer drags up anyone
  who scrolled away to read history
  ([docs_en/decisions.md §29](docs_en/decisions.md)).
- **A "down" button above the feed**: it appears when the last messages are more
  than one screen away, and behaves calmly during streaming — new content
  arrives without scroll events, so the recalculation also runs after the list
  updates. Tapping the button restores sticking; while the feed is being pulled
  to the edge the button does not flicker
  ([docs_en/decisions.md §28](docs_en/decisions.md)).
- **Links in the text open the browser** — in the agent's answers and in our own
  messages (there the app adds linkification itself). For a long time the span was
  in the text but the tap was not: every text block in the feed is selectable, and
  selectable text lives on `ArrowKeyMovementMethod`, which does not notice
  `ClickableSpan`. The tap is caught by an `OnTouchListener` — it runs before
  `TextView.onTouchEvent`, so it interferes with neither selection nor scrolling.
  A bare address gets `https://`, but only against a closed list of schemes;
  wrappers (`(…)`, `«…»`, a trailing dot) are stripped from both ends. With no
  browser installed the address goes to the clipboard and the app says so
  ([docs_en/decisions.md §34](docs_en/decisions.md)).
- **The feed can be scrolled while the agent works.** The "follow the bottom"
  decision used to trigger on the last card merely being visible — and that card
  grows mid-turn, so scrolling inside it pulled you straight back down. Now
  sticking applies only while the list is idle (`scrollState == IDLE`) and re-arms
  only when the bottom cannot be reached any further; scroll up and the agent
  keeps writing without moving you ([docs_en/decisions.md §35](docs_en/decisions.md)).
- **Edit your own message and re-run it.** Under a question bubble there is an
  "Edit" button: you fix the text in a dialog and it goes back to the server.
  Before sending, the tail of the history is rewound —
  `_goose/unstable/session/export` hands back the question marks,
  `conversation/truncate` cuts everything from that question onwards, and only
  after that succeeds does the local feed shrink. Keeping the old wording next to
  the new one is not an option, so "could not rewind" means "did not send"
  ([docs_en/decisions.md §36](docs_en/decisions.md)).
- **A run started on another client is visible.** Start a task on the desktop and
  the phone shows its progress and that the server's feed has moved ahead. There
  is no subscription in the protocol: the server does not fan `session/update` out
  to a second connection on the same session, and `session/live` does not exist.
  So the client polls `_goose/unstable/session/info` — `_meta.messageCount`
  answers "did the feed change", `_meta.goose.activeRunId` answers "is somebody
  else's run going". The cadence is 4 s for the first tick, 4 s while a foreign run
  is in progress, 25 s at rest. Above the input field there is a strip with a
  record counter, and where an automatic reload would not be safe it offers a
  "Refresh" button ([docs_en/decisions.md §39](docs_en/decisions.md)).
- **A big chat opens.** The history is replayed into a draft and swapped in once
  instead of redrawing the feed on every chunk; a card is looked up in the last 64
  positions instead of scanning the whole chat; a tool body is cut at 8 000
  characters with an honest "N characters in total" marker; the reasoning trace
  itself is not cut at all; the manifest asks for `largeHeap`. The automatic reload leaves histories longer
  than 3 000 records alone — a threshold taken from a live distribution where the
  median is 84.5 and the maximum 36 486
  ([docs_en/decisions.md §38](docs_en/decisions.md)).
- **A live connection behind a locked screen**: the foreground watchdog holds the
  WebSocket both during a turn (wake lock + Wi-Fi lock, the CPU does not sleep)
  and in standby (Wi-Fi lock + alarm pulses, the CPU sleeps between checks). The
  notification says what exactly is happening (answering / waiting for
  permission / listening to the server / reconnecting), and there is a stop
  button. The "Keep connection open" switch is in settings; on first connect the
  app asks to be added to the battery allow-list — without it EMUI wakes the
  watchdog once every 15 minutes.
- **Network changes go unnoticed by the user**: `ConnectivityManager` drops a
  stuck socket on `onLost` and reconnects on `onAvailable` — which fixes breaks
  when switching between Wi-Fi and VPN; a background `GET /status` heartbeat
  revives the connection even if the TCP peer died silently. After a break, an
  unfinished turn is picked up again through `session/load`.
- **Attachments**: the "plus" button at the bottom of the composer — images and
  text files (up to 4 at a time). An image is downscaled to 1280 px on the long
  edge and sent as an image block (`promptCapabilities.image`); a text file goes
  as an embedded block captioned "📎 name" right inside the message text, so the
  agent sees its contents without reading from disk. A thumbnail in the feed
  opens full size on tap. No storage permissions are requested: picking goes
  through SAF. Limits and details —
  [docs_en/install-emui15.md §8](docs_en/install-emui15.md).
- **Model, provider and mode as chips under the composer**: a tap opens a list
  with a tick on the current value. The provider is a separate chip because in
  goose the model list is derived from the provider (measured: 95 providers, one
  endpoint has exactly one `model` variant, `aihubmix` has 140), and a single
  variant is a hint to switch provider rather than pretending to be broken. The
  value shown is the one the **server confirmed**: goose accepts a provider
  without keys silently and keeps the previous one, and the app says so plainly
  instead of showing a tick
  ([docs_en/acp-protocol.md](docs_en/acp-protocol.md), [decisions.md §24](docs_en/decisions.md)).
- **The chat working directory is a chip to the left of the model.** It shows the
  short folder name on the **server** (the full path is in the tooltip); a tap
  opens the picker: the current directory, the default path, recent folders and
  the directories of every chat from `session/list`, most recent first. The move
  applies to the **open** chat immediately via
  `_goose/unstable/session/working-dir/update` — no new chat, no lost history,
  and a system line about the move lands in the feed. The client never asks for
  a filesystem listing: ACP has no directory method, and executing anything on
  someone else's machine just to show folders is not its business, so the list
  contains paths the server itself named plus manual entry ("Another path…"). A
  nonexistent path answers "No such folder on the server"; a server older than
  1.64 answers "cannot change the folder of an open chat" with an "And for new
  chats" action ([docs_en/acp-protocol.md](docs_en/acp-protocol.md), [decisions.md §31](docs_en/decisions.md)).
- **A send button that turns into stop**: one round button on the right. While no
  turn is running it is ↑ (`primary`), during a turn a square (`danger`), and a
  tap cancels via `session/cancel`; a repeated send is rejected with a hint. Only
  a person presses stop: `session/cancel` drops somebody else's run too, so during
  a task driven from another client the round button does nothing on its own, the
  input field is closed, and "Stop" moves to the strip above it.
- **Slash commands**: chips and autocompletion from `available_commands_update`.
- **Permissions**: a modal prompt on `session/request_permission`, with an
  "auto-approve" option in settings.
- **Cancellation** of a turn, automatic reconnection with an indicator and a
  countdown, a toast about the break reason (401/403 are translated into human
  language).
- **Settings**: address, secret key, working directory, trusting a self-signed
  certificate, theme (light/dark/system), connection watchdog, connection test;
  at the bottom of the screen — version, build number and commit, so you know
  what exactly is installed on the phone.
- `en`/`ru` locales, dark theme, notifications about a finished turn while the
  app is in the background.

Not implemented (deliberately, see the roadmap): copying a message on long
press, `elicitation`, `terminal/*`.

## Protocol and decisions

- [docs_en/acp-protocol.md](docs_en/acp-protocol.md) — ACP exactly as the client
  understands it: handshake, methods, the `session/update` stream, authorization.
- [docs_en/decisions.md](docs_en/decisions.md) — why it is done this way and not
  otherwise: the server secret and `--dangerously-unauthenticated`, empty
  sessions in `session/list`, dropping desugaring, signing, disabled lint
  checks, the connection watchdog behind a locked screen, hidden tools and the
  fight against feed jitter, the permanent watchdog and doze, version numbering
  at build time, where the chat name comes from, why the "down" button appears
  at one screen of distance, why the chat opens on the last message, why the
  reasoning trace is one collapsed card per request, why the working-folder list
  is assembled from server-provided paths rather than a filesystem listing.
- [docs_en/live-stand.md](docs_en/live-stand.md) — the stand and `make live`.
- [docs_en/roadmap.md](docs_en/roadmap.md) — what stayed out of the current build.

The protocol is defined and implemented on the server side, in
[aaif-goose/goose](https://github.com/aaif-goose/goose); the client follows it,
and [docs_en/acp-protocol.md](docs_en/acp-protocol.md) names the server modules
it was read from.

## Secrets

The server secret key is stored in `SharedPreferences` (`goose.prefs`), backups
are closed on every branch (`allowBackup=false`, `fullBackupContent=false`,
`dataExtractionRules`). The files `src/keystore.properties`,
`src/local.properties` and `keystore/` contain paths and passwords — they are
never committed.

## Releases

Finished APKs do not go into git: `make release` builds and signs them, and the release page carries the binaries —
[github.com/maxsoft87/GooseApp/releases](https://github.com/maxsoft87/GooseApp/releases).
The file name is the whole identity of a build: version, build number and
commit, so an APK on a phone can always be traced back to a commit here.

## Logo

`assets/logo/` carries the logo as PNG: the launcher tile (rounded, square,
circle) and the goose alone on a transparent background. The artwork itself
lives in `src/app/src/main/res/drawable/ic_launcher_*.xml`, and `make icons`
re-renders every PNG from it, so the icon on the phone and the pictures in
that directory are always the same drawing — see
[assets/logo/README.md](assets/logo/README.md).
