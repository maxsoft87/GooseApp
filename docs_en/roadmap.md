# Roadmap

**English** · [Русская версия](../docs_ru/roadmap.md)

In 1.11.0 the reasoning trace stopped fighting with the person reading it. It is
no longer truncated: measuring our own database showed that the 30,000-character
limit was hitting every third turn, not a rare giant. And a block you expanded with
the button stays expanded through any history reload — the auto-reload behind the
watch strip used to fold it, which read as "I collapsed it myself and it opened the
other way round".
In 1.10.0 the phone stopped losing part of a conversation and started seeing
somebody else's work. A chat that was continued on the desktop now opens in full:
four client-side causes of "it loaded incompletely" were found and fixed — from an
aborted history replay that replaced the whole feed with itself, to a chat list cut
at the first page. A job started on the PC is now visible from the phone: a sync
strip appears above the input field, the transcript pulls in new records on its
own, a "Refresh" button loads what the automatic path deliberately declined to
touch, and a "Stop" button cancels the foreign run — but only when pressed, never
by itself.
In 1.9.0 the chat stopped behaving on its own while the agent works. Links in the
transcript finally open the browser — the span was always there in the text, but
nothing was listening for the click on it. The feed no longer sticks to the last
message during an agent turn: you can scroll up and read while the agent keeps
writing beside you. Your own message can now be edited: an "Edit" button sits
under the bubble, the edited text goes back to the server, and the tail of the
history is honestly rewound first.
In 1.8.0 reasoning gets finished where it was read: an expanded reasoning block
now has a "Collapse" button at its bottom right, so finishing a long turn no
longer means dragging a finger back up to the header across the whole screen.
In 1.7.0 the chat learned to move house: under the input field a working
directory chip appeared — it shows where on the server this chat lives, and moves
it to another folder without leaving the conversation. The list it opens contains
real server paths, because the protocol has no filesystem listing. In 1.6.0 the
reasoning was tidied up: the reasoning of one request is collected into a single
card, collapsed by default, and expanding and collapsing it is one button. In
1.5.0 there was an amusing little thing: a chat opened not where you left it, but
at the very beginning of the conversation. Now an open chat lands on the last
message and holds that position until you yourself scroll up the transcript. In
1.4.0 we sorted out two small things that irritated every day: an open chat shows
its name rather than its identifier, and a "down" button appeared above the
transcript when the last messages are more than one screen away. The earlier
1.3.0 story — model selection, the provider chip, the composer, and
send-equals-stop — still holds. Below is what stayed out of scope, and why.

## Done in 1.11.0

- **The reasoning trace is no longer truncated.** The `THOUGHT_TEXT_LIMIT = 30 000`
  cap introduced in 1.10.0 is gone. A reasoning card is the sum of the `thinking`
  blocks of one question, and on our own database its median is 11,244 characters,
  p90 is 63,977, p99 is 100,789 and the maximum is 127,687, with **32.95% of cards**
  (608 out of 1,845) crossing the 30,000 line — so it was cutting every third turn,
  not a rare giant. The worst card is 255 KB in UTF-16, and concatenating its chunks
  costs 48 ms on the JVM across a turn that runs for tens of seconds. The agent's
  answer text was never cut; a tool body keeps its limit (`TOOL_TEXT_LIMIT = 8 000`)
  ([decisions.md §40](decisions.md)).
- **The expanded state survives a history reload.** `expanded` lived in `ChatItem`,
  while `session/load` assembles the feed as a new `Transcript` and swaps it in —
  every card of that draft was born collapsed. History reloads are triggered by the
  auto-reload behind the watch strip, the "Refresh" button and a reconnect after a
  drop. The person's intent now lives in `expandedKeys` (one set per session in
  `GooseConnection`), the same set is handed to the replay draft, and the state is
  applied to the new feed by itself. Tool cards are cured by the same mechanism:
  the "Details" button disappeared in exactly the same way.
- **Collapsing is remembered just like expanding.** `toggleExpanded` both writes and
  removes the key: a load has no right to open a card and none to fold one — whatever
  the person set is what comes back.
- **The card key is a number within its kind, not an `id`.** The local `m1…` is
  renumbered on every replay and shifted by a local user message, while the order of
  cards of one kind inside a history stays the same: `thought:2`, `tool:1`. Rewinding
  the history takes away the keys of the cards it cut, and `deleteSession` drops the
  session's set entirely — otherwise a new turn would arrive expanded on somebody
  else's memory.
- **Tests: `:app` — 38** (`TranscriptTest` 23 + `ChatLinksTest` 6 + `WorkdirsTest` 9,
  pure JVM). Five new tests covering reload and rewind; the test about the reasoning
  cap was deleted along with the cap rather than flipped into its opposite, otherwise
  it would have been preserving the old decision. Overall **106 tests, 0 failures,
  6 skipped**, linter clean.

## Done in 1.10.0

- **An incompletely loaded chat turned out to be four bugs.** Before fixing
  anything, the server was cleared: on our own `sessions.db` (72 sessions) the six
  largest chats are replayed by `session/load` in full, the visible user texts match
  the database one for one, zero losses. Then we looked at our own side and found:
  an aborted history replay (a `ReplayFinished` with no sign of the abort) replaced
  a finished feed with the 40 % of chunks that had arrived; the history load lived
  in `lifecycleScope`, so rotating the screen killed it halfway while the
  `loadAttempted` flag refused a second attempt; the chat list took only the first
  page of 50, so a "missing" chat looked like lost history; and the watcher baseline
  was written with `maxOf`, which after a message edit (the history gets shorter)
  left it larger than reality forever
  ([decisions.md §37](decisions.md)).
- **The history loads on the connection scope.** `ensureHistory(sessionId)`
  survives both a rotation and the Activity being recreated; instead of an
  attempt flag there is a `loaded` set, cleared everywhere the history stops being
  current (`Disconnected`, `stopInternal`, `deleteSession`). The `ReplayFinished`
  handler swaps the feed in only when the replay was not aborted.
- **The chat list walks its pages.** `listSessions` returns a
  `SessionListPage(sessions, nextCursor)`, `refreshSessions()` follows cursors up to
  `SESSION_PAGES_MAX = 20` and stops when the server returns the cursor we just
  sent.
- **A big chat stopped hitting the memory ceiling.** The history replay is
  assembled into a draft and put in with one swap instead of redrawing the feed per
  chunk; the card lookup scans `TAIL_SCAN = 64` positions from the end (it used to
  be an `indexOfFirst` over the whole chat — O(n²) on a replay of tens of thousands
  of records); a tool body is cut by `TOOL_TEXT_LIMIT = 8 000` with an honest
  marker "N characters in total" (the record on the live database is 3 419 552
  characters in one message); reasoning got a 30,000 ceiling then (removed in
  1.11.0, see above and §40); and the manifest gained `largeHeap`
  ([decisions.md §38](decisions.md)).
- **A turn from another client is visible.** There is no subscription in the
  protocol — on goose 1.65.0 the server does not broadcast `session/update` to a
  second client, and `session/live` does not exist at all (`-32601`); so we poll
  `_goose/unstable/session/info`: `_meta.messageCount` for "the feed changed" and
  `_meta.goose.activeRunId` for "a foreign run is going". The cadence is 4 s for
  the first tick, 4 s while a foreign run arrives, 25 s at rest. Above the input
  field sits the `syncBanner` strip with the record counter
  ([decisions.md §39](decisions.md)).
- **Auto-reload does not always engage.** A history reload does not start when
  another load is running, the connection is not ready, this is our own run, or the
  history is bigger than `AUTO_RELOAD_MAX_MESSAGES = 3 000` records (the threshold
  comes from our own distribution: median 84.5, p90 2 297, maximum 36 486), and no
  oftener than every `AUTO_RELOAD_MIN_MS = 10 000`. Where the automatic path
  declined, a "Refresh" button appears — a manual load is not limited by size.
- **"Stop" is human-only.** `session/cancel` also drops a foreign run (verified
  live: a second client cancelled the first client's job and that one got
  `stopReason: cancelled`), which is why it is a button and not an automation; after
  it the feed gets a `watch_stop_notice`. While a foreign run arrives from the
  server, sending is refused before the request goes out and the text stays in the
  field: a second `prompt` into a session with an active run
  the server cuts off in 0.0 s (`-32602 … session already has active run`), and the
  error text is translated in `explainDrop` in case of a race.
- **Minor trouble no longer silences the polling.** The watcher gives up only on
  `-32601` — the server has no `session/info` method and poking it is pointless.
  A drop, a timeout and an overload each cost one skipped tick; previously three
  errors in a row switched the watcher off until the Activity restarted.
- **Tests: 90 → 101, 0 failures, 6 skipped.** New in `:acp` — an aborted replay
  closes the bracket with `aborted`, the `session/list` cursor is handed back to the
  caller, `session/info` signals are decoded, an empty `activeRunId` is not a run,
  `-32601` propagates while `sessionWorkingDir` still does not throw, and a huge
  tool output is cut during decoding. New in `:app` — a thought stops growing at the
  cap, and a thought fragment plus a tool update find their card deep in a feed of
  80+ records. Strings still match in both locales (148 + 2 plurals), `make lint` —
  zero problems; the record counter moved into `<plurals>` because the linter was
  right to ask for "1 entry / 2 entries".

## Done in 1.9.0

- **Links in the transcript open the browser.** The cause was neither permissions
  nor markdown: `URLSpan` has been in the text from the start, but every text
  block in the feed is `textIsSelectable="true"`, which means
  `ArrowKeyMovementMethod`, and that movement method ignores `ClickableSpan`.
  Tapping a link only ever worked from the notification, where it was wired
  separately. Fixed with an `OnTouchListener`: it runs before
  `TextView.onTouchEvent`, so it sees the tap on a span without cancelling text
  selection ([decisions.md §34](decisions.md)).
- **Why not `LinkMovementMethod`.** It turns links on at the price of selection:
  people copy text out of the transcript (a path, a command, an error), and losing
  that for the sake of links is a bad trade. The second rejected route was a
  custom movement method on top of `ArrowKeyMovementMethod`: its delegation chain
  in AOSP makes an override either dead code or recursion.
- **The link gets tidied up first.** `ChatLinks.normalize` strips wrappers from
  both ends (`(https://…).`, `«https://…»`) and prepends `https://` to a bare
  address — but only against a closed list of schemes (`http`, `https`, `mailto`,
  `tel`). Without the list, `example.com:8080/ui` counted as "has a scheme" (per
  RFC it really is one syntactically) and reached the browser broken. A trailing
  bracket is stripped only on the right; bracket balancing is deliberately not
  attempted.
- **No browser is not silence.** `openLink` starts `ACTION_VIEW` with
  `FLAG_ACTIVITY_NEW_TASK`, and on `ActivityNotFoundException` it puts the address
  on the clipboard and says so (`link_no_browser`). Deliberately left as plain
  text: `thoughtText`, `toolDetails` and `errorText` — they hold no links anyway,
  and linkifying reasoning would fight selection.
- **The feed no longer sticks during a turn.** The decision to "follow the
  bottom" used to be `stickToBottom || isFollowing()`, and `isFollowing()` means
  "the last item is visible" — which is true exactly when the last (tall and
  growing) card is on screen. So scrolling inside that very card pulled you back
  down, every 90 ms. Now `follow = stickToBottom && scrollState == IDLE`,
  `isFollowing()` is deleted, and sticking re-arms only when, at idle, it becomes
  clear that the bottom cannot be reached further (`!canScrollVertically(1)`)
  ([decisions.md §35](decisions.md)).
- **The "down" button stays necessary for the same reason.** If the feed can stop
  in the middle of a turn, getting back to the live text is a manual move — that
  is what the arrow from 1.5.0 is for.
- **Editing your own message and re-running it.** Under a question bubble there is
  an "Edit" button (not a long press: that gesture already owns the context menu).
  The dialog is prefilled with the original text and warns that the tail of the
  conversation will be removed. The order is deliberately "server first, feed
  second": `_goose/unstable/session/export` fetches the question marks, the texts
  are cross-checked against `composePromptText`, only then
  `conversation/truncate` runs on that question's `created` (UNIX seconds), and
  only after it succeeds does the local feed shrink and the message go out again.
  If the server did not rewind, the feed stays honest and says so
  (`edit_history_kept`) ([decisions.md §36](decisions.md)).
- **What the edit honestly does not promise.** The "edited" flag lives only in this
  app session — the protocol has nowhere to store it. The rewind granularity is
  one second: an assistant reply created in the same second leaves together with
  the question. And this is not `session/steer`: steer appends into a running
  turn, an edit rewinds and starts a new one. Only your own questions can be
  edited, and only while no turn is running (`edit_wait_turn`).
- **Tests: `:app` — 30** (`TranscriptTest` 15 + `ChatLinksTest` 6 + `WorkdirsTest` 9,
  pure JVM), `:acp` — 60, running 84 (six of them live), lint — zero problems.
  `ChatLinksTest` guards exactly the normalization (a port in the address,
  wrappers, `tel:`), and `TranscriptTest` — that a rewind hands back the
  attachments of its own question only and leaves other messages alone.
- **Strings: 142 in both locales** (was 132) — ten new: nine about editing and one
  about a missing browser.
## Done in 1.8.0

- **"Collapse" at the bottom of an expanded reasoning block.** A turn of
  reasoning runs to dozens of lines, an expanded card covers several screens, and
  the only button had lived in the header — out of view exactly when the text has
  been read. The new `thoughtFooter` row is pushed to the right edge and shown
  only while expanded: in a collapsed card it would add 44dp of height for
  nothing, and collapsed cards are the majority of the feed
  ([decisions.md §33](decisions.md)).
- **One state behind two buttons.** Tapping the bottom button calls exactly the
  same `onToggleDetails(item)` as tapping the header; the state lives in
  `Transcript`, not in the ViewHolder, so the two cannot physically show
  different things. Its label is static — `collapse_thought`: "Expand" at the
  bottom of a collapsed card would read as a promise to open the wrong block.
- **Only the button is tappable.** Unlike the header, the parent row and the text
  get no handler: `thoughtText` is selectable, and a near-miss on the button would
  have cost the selection — a path or a command is copied out of the reasoning
  precisely this way. Hence `minWidth=108dp` and `minHeight=44dp` at 13sp text.
- **The card is still never collapsed automatically** — neither mid-turn nor at
  the end of one (§30): auto-collapsing on `finishStreaming` would land exactly on
  the moment people usually read the reasoning.
- **Tests: `:app` — 19** (`TranscriptTest` 10 + `WorkdirsTest` 9, pure JVM),
  `:acp` — 60, executing 73 (six live), lint — zero problems. The new test "a
  manually collapsed card is not reopened by a new chunk" guards exactly the
  button: the next piece of thought must not open the block back up under
  a finger.
- **Strings: 132 in both locales** — no new ones were needed, `collapse_thought`
  and `expand_thought` already existed.

## Done in 1.7.0

- **Working directory chip in the composer, first on the left.** A tap opens a
  list of paths: the chat's current folder, the default path, the recent ones, and
  every unique directory from `session/list` in order of freshness (limit 12, no
  repeats — for a project with a dozen chats, one directory would otherwise look
  like ten). The short name is shown (`/home/user/projects/goose-app` →
  `goose-app`), the full path is in the tooltip: an absolute path would push the
  neighbouring chips out of the visible part of the row
  ([decisions.md §31](decisions.md)).
- **Changing the directory of an open chat** — `_goose/unstable/session/working-dir/update`
  with `{sessionId, workingDir}`. The server applies it instantly, to the live
  session, without recreating it and without `session/load`. goose's
  `capabilities` is an empty object, so we learn about support from the response:
  `-32601` turns into `WorkdirUnsupported` with a useful suggestion, not into an
  "unknown error".
- **The server decides whether the path exists**
  (`-32602 invalid directory path`); the client only checks locally that it is
  "not empty" and "absolute".
  The same error translator hangs on `session/new`: with a wrong `cwd` the server
  answers identically.
- **Manual entry** — a "Other path…" item with `TextInputLayout`: a new project on
  the server exists before the first chat ever runs in it, so it cannot possibly be
  in the list.
- **`cwd` when opening a chat** — from the `session/list` cache, if that is missing
  a `_goose/unstable/session/info` probe, and only then the default path: loading
  history with a foreign directory means continuing the conversation somewhere
  other than where it started.
- **Changing is forbidden during a turn**, and a service line about the move is
  written into the transcript: a week later there has to be an answer to "why did
  it look for files in the wrong place".
- **Recent directories** in settings (eight, newest first); the default path is
  stored normalized — `/home/user/projects/app` and `/home/user/projects/app/` were
  different strings when compared against the server's response.
- **Tests: `:app` — 18** (`TranscriptTest` 9 + `WorkdirsTest` 9, pure JVM),
  `:acp` — 60, executing 72 (six live), lint — zero problems.
- **Strings: 132 in both locales** — added `workdir_other`, `workdir_apply`,
  `workdir_changed`, `workdir_notice`, `workdir_same`, `workdir_empty`,
  `workdir_relative`, `workdir_not_found`, `workdir_no_method`, `workdir_for_new`,
  `workdir_default_saved`.

## Done in 1.6.0

- **Reasoning — one card per request.** goose thinks in fragments around each
  step: thought → text → tool → thought again, and the previous `Transcript` closed
  a card at every such boundary. One request produced up to a dozen "Reasoning"
  cards of two or three words, scattered between pieces of the answer. Now the
  fragments are glued into one reasoning block, and the boundary is the user
  message — both live and when replaying history, where `TurnEnded` never arrives
  ([decisions.md §30](decisions.md)).
- **Collapsed by default, "Expand"/"Collapse" button.** `maxLines = 6` was
  removed: a collapsed card shows no text at all, it appears only on a tap of the
  button or of the header as a whole. A new thought fragment does not fold an
  expanded card back up — `expanded` survives streaming.
- **Fragments are separated by a paragraph.** Between thoughts separated by a
  tool, an empty line is inserted; adjacent fragments of the same batch are joined
  as they come, so that "I'll think about X" + "and now Y" do not read as one word.
- **The ellipsis on the label only while the block is growing.** As long as a tool
  has taken its place in the transcript after the thought, there is no cursor on
  the card: with tools hidden by default this is the only sign of life, and it is
  obliged to be honest.
- **The first unit tests in `:app`** (`TranscriptTest`, 9 of them): `Transcript` is
  pure JVM, neither `ChatItem` nor `Attachment` touches Android, so the gluing and
  turn-boundary rules are checked without Robolectric and without a running server.
  `make test` now runs both modules: 69 tests, executing 63 (six live), lint — zero
  problems.
- **Strings: 121 in both locales** — added `thought_running`, `expand_thought`,
  `collapse_thought`.

## Done in 1.5.0

- **The chat opens on the last message.** Auto-scroll existed before as well, but
  it was decided by the predicate "we are at the end anyway", which was computed
  before `submitList` and lied on a growing transcript: `itemCount` changes right
  after the diff is applied, while `findLastVisibleItemPosition()` describes the
  previous layout, and on a history of four hundred frames it came out as "the
  299th is visible out of 400" — so no scrolling happened. History also does not
  arrive as a single list but in batches between `ReplayStarted` and
  `ReplayFinished`. Now, instead of geometry, there is an intention
  `stickToBottom`: it is on when entering a chat, a one-shot `OnPreDrawListener`
  brings the transcript to the edge (right after measure/layout — `post {}` runs
  before layout), and the flag is cleared only by the first finger gesture
  (`SCROLL_STATE_DRAGGING`/`SETTLING`, which programmatic scrolls do not produce)
  ([decisions.md §29](decisions.md)).
- **The "down" arrow does not blink during catch-up**, but stays visible if
  reaching the edge failed after three attempts — that is, the button never
  promises something it did not do.
- **The intention survives activity recreation** (`onSaveInstanceState`): rotating
  the screen does not throw out to the end someone who was reading history.
- **Tests, lint and string parity were unaffected**: 60 tests, executing 54 (six
  live), lint — zero problems, 118 strings in both locales, no new strings were
  added.

## Done in 1.4.0

- **The chat name instead of a "date" in the header.** `sessionId` in goose looks
  like `20260101_1`, and that is exactly what stood in the title of an open chat.
  The server returns the chat name only in `session/list` (and sometimes as a
  `session_info_update` notification); neither `session/new` nor `session/load`
  contains a `title` field — verified by probe. Now the name is taken from the list
  on opening, filled in after the first turn, and updated live; the fallback is
  "New chat", not the identifier ([decisions.md §27](decisions.md)).
- **A "down" button above the transcript.** It appears when more than one screen
  remains below the bottom edge (`range - extent - offset > extent`), and hides
  based on the actual edge of the last element: the `computeVerticalScrollRange()`
  estimate is off by roughly a screen on a mixed transcript, and without the exact
  check the button would hang over empty space. Recomputation happens on scroll, on
  idle after fling, and after `submitList`, because new content lengthens the
  transcript without scroll events ([decisions.md §28](decisions.md)).
- **The night-mode Fab background is a separate colour** (`fab_scroll_bg`): the
  night `surface` differs from the transcript background by units in the channels,
  the button would have dissolved.
- **Strings became 118** in both locales, no mismatches; still 60 tests, executing
  54 (six live), lint — zero problems.

## Done in 1.3.0

- **Model selection is fixed**: `session/set_config_option` expects a scalar in
  `value`, the client sent `{"value":{"value":…}}` and got `-32602`. A check of the
  value's shape now exists both in the unit test and in the live one
  ([decisions.md §23](decisions.md), [acp-protocol.md](acp-protocol.md)).
- **Provider chip**: settings as a cascade — the model list is derived from the
  provider (95 providers, 1 model at the current endpoint, 140 at `aihubmix`). The
  UI shows the value confirmed by the server: goose accepts a provider without keys
  silently and keeps the previous one ([decisions.md §24](decisions.md)).
- **The composer is one card**: the input field on top, the setting chips and the
  round buttons at the bottom of the same card, the empty metadata row no longer
  eats height ([decisions.md §25](decisions.md)).
- **Send = stop**: one button, `session/cancel` on tap, recolouring only on a state
  change — so that the circle does not twitch in the middle of generation
  ([decisions.md §25](decisions.md)).
- **Server error explanations reach the user**: `displayMessage()` reads
  `data.error`, where goose puts the reason for a refusal to deserialize.
- **Live tests became 6** (there were 4): checks for the flat `value` and for the
  "changing provider re-lists models" cascade were added. `:acp` has 60 tests in
  total, 54 run without a test stand; the six live ones were run in both modes —
  against a server without keys and against a server with `GOOSE_SERVER__SECRET_KEY`.
- **The build does not depend on the state of the machine**: Gradle lives outside
  the project tree, the `Makefile` finds it from a list, and the `tools-check`
  target says outright what is missing. A folder picked at random under the home
  directory does not always survive an environment re-creation, and `make` failed with "not
  found" ([decisions.md §26](decisions.md)).

## Done in 1.2.0

- **Attachments: images and text files** — a paperclip in the input field, selection
  through SAF, chips above the field, image downscale to 1280 px and a JPEG ladder,
  an image block for pictures and fenced text for files; confirmed live (`goose`
  answered about an attached image) ([decisions.md §22](decisions.md)).
- **`largeIcon` was removed from notifications** at the user's request: only
  `smallIcon` remains in the shade, plus dismissal of the previous notifications
  when the version changes ([decisions.md §19](decisions.md), amendment).
- **Two "dead" tests came alive**: the harness `fixture` returned `T`, and two
  `@Test` methods ending in `assertNotNull(obj["key"])` ended up non-void — JUnit 5
  does not run them and they simply were not in the report. Executing tests became
  53 instead of 51 with the same number of `@Test` (details — README, "Tests"
  section).

## Done in 1.1.0

- **Version numbering at build time**: `versionCode` = number of commits (a
  `BUILD_BASE` offset was added later), `versionName` = `VERSION`, commit SHA in
  `BuildConfig` and in the APK name
  ([decisions.md §20](decisions.md)).
- **A permanent connection watchdog** instead of a "per turn" watchdog,
  `ACTIVE`/`IDLE` modes, raising from `onActivityPreStopped`, `startForeground`
  retry, honest buttons ([decisions.md §16](decisions.md)).
- **An alarm instead of `delay`** for standby mode + a one-off request for the
  battery whitelist ([decisions.md §17](decisions.md)).
- **NetworkCallback and heartbeat `/status`**: dropping the zombie socket on a
  Wi-Fi/VPN change, immediate reconnect when the network becomes available, a
  liveness check of the peer every 30 s ([decisions.md §18](decisions.md)).
- **Picking up a turn after a drop**: an open chat is topped up through
  `session/load`.
- **Removal of old notifications when the version changes**; `largeIcon` from 1.1.0
  was removed in 1.2.0 ([decisions.md §19](decisions.md)).

## Deliberately deferred

### Copying a message on long press

Removed together with the `copy` / `copied` strings, rather than "left behind
unfinished for later". The cost is low (long-press + `ClipboardManager`), but in
the current chat list long-press is already taken by session deletion, and two
gestures on one element have to be separated through a menu — that is a separate
piece of UX work, not a line of code. As soon as a proper context menu appears, it
takes an hour.

### `elicitation`

The agent asks the user for input in the middle of a turn. Not implemented: we do
not advertise this capability at `initialize`, so the server never calls it and the
client does not break. Implementing it needs a modal layer over the chat that at
the same time does not let the user send a message into that same session turn —
otherwise two inputs would start arguing. For now the agent asks questions as
ordinary text, and that works.

### `terminal/*`

A pseudoterminal on the client. Deliberately switched off at the capability level
(`terminal: false`): a phone is a poor place for an interactive TTY, and an
implementation would mean a full terminal emulator inside an app positioned as a
chat client.

### The "Thinking…" placeholder

Removed (`thinking`). Streaming `agent_thought_chunk`s are nevertheless displayed
in full — a stub between sending and the first chunk only blinked.

Since 1.6.0 the argument is weaker: the reasoning card is collapsed, so between
sending and the first chunk the transcript is empty again. If this starts reading
as "the message did not get through", the stub will have to come back above the
collapsed card rather than in place of it — otherwise it argues with the
"Reasoning…" label.

### Server filesystem listing in the directory dialog

The working-folder dialog shows the paths the server named (chat directories, the
default path, the recent ones), not a directory tree. This is not economizing on
the implementation: ACP has no directory method, and the only way to get one is to
make the server execute a command, i.e. run code on someone else's machine for the
sake of our list. The client does not work that way by definition (§31). If a
readable directory endpoint ever appears on the goose side, the dialog can be
extended with "show contents", and none of the path-change logic would have to be
rewritten for it.

## Repository maintenance

- **The release page is the only carrier of binaries.** `make release` builds and
  signs the APKs, the release page serves them; artifacts do not get into git, and
  the file name carries the version, the build
  number and the commit. The release body is maintained bilingually and must
  include the file's sha256: that is what downloaded files are reconciled against
  when a USB connection to the phone is unavailable.
- **The build number grows by itself**: `versionCode` is `BUILD_BASE` plus the
  number of commits in the history, so it is monotonic without manual counting. If
  the history is started over, the base gets raised — otherwise an app already
  installed on a phone could no longer be updated.
- **The README is bilingual**: `README.md` is English (the one GitHub shows by
  default), `README.ru.md` is Russian, with a cross-link between them in the first
  lines. Edits go into both in a single pass: the sections must match in
  composition, which is checked by `diff` of the list of headings.
- **The docs live in two directories**: `docs_ru/` holds the Russian originals,
  `docs_en/` the one-to-one translations, each file carrying a cross-link in its
  first lines. The section lists are reconciled by the same `diff` over
  `grep '^#'`. Links to a sibling document are written as bare file names without a
  directory, so a translation links to its English sibling rather than to the
  original; both READMEs sit in the root, `README.md` pointing at `docs_en/` and
  `README.ru.md` at `docs_ru/`.
- **Internal addressing never leaves the repository**: distribution hosts, working
  tree paths and real session ids are replaced with neutral placeholders —
  `/path/to/project`, `http://<distribution-address>/`, `<server-address>:3000`,
  `20260101_1`. The Russian files carry the same placeholders spelled in Russian.
  The check is a `grep` over the list of internal addresses, which must come back
  empty.
- **The public tree holds the product only**: scripts that know about one specific
  machine live outside the repository, while the tree keeps the build scripts
  everyone who clones the project needs. Before any operation that could rewrite
  history, the history is bundled with `git bundle`.

## Requires checking on a live phone

The build, the linter and 100 executing tests cannot confirm any of this — it needs
EMUI 15 in your hands:

- **An expanded block across a reload (1.11.0, build 108).** Expand "Reasoning" in a
  chat where a job is running from the PC and wait for the strip to auto-refresh (the
  "Refresh" button works too): the block must stay expanded and keep growing with
  text. Then collapse it yourself and wait for the next reload — it must stay
  collapsed. Same with the "Details" button on a tool card. Then edit your own message
  above that turn (history rewind): a new block in the same place must not arrive
  expanded.
- **A long reasoning trace with no truncation (1.11.0).** Open the biggest chat,
  expand the block on a turn with tools and read it to the end: the text must end
  together with the thought, not with a truncation marker; scrolling a long expanded
  block must not yank the feed around and must not kill the process.
- **The connection watchdog behind a locked screen.** The mechanics (standby
  foreground service + `ACTIVE`/`IDLE` + wake lock + Wi-Fi lock + alarm + heartbeat)
  are written and compile, but EMUI's behaviour after 10–15 minutes in a pocket is
  shell policy, not our code. Measure it with two runs: a long turn (`goose` on a
  big task), screen off, unlock after 15 minutes — the transcript must be written
  out to the end; and a second run with no turn, just leave the phone overnight,
  open the chat in the morning — the connection must recover on its own (in `IDLE`
  without a battery whitelist this can take up to 15 minutes, and that is the norm,
  not a drop).
- **The battery whitelist on EMUI 15.** The
  `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` dialog and the four EMUI autostart
  screens are iterated over by component names — on a particular firmware some of
  the screens may be absent. Checked simply: after granting, the line on the
  settings screen "not optimized" must stop calling you into settings.
- **Network change mid-flight.** Turn on a VPN with a route to the server's subnet,
  start a turn, turn the VPN off: the connection must recover from just unlocking
  the screen, without "reconnecting for minutes".
- **Return after the process is killed.** If EMUI does kill the process, the
  watchdog will not come back on its own: recovery is the "Autostart" item from the
  install instructions, not the app's (we deliberately do not request
  `RECEIVE_BOOT_COMPLETED`, [decisions.md §17](decisions.md)).
- **The "Stop" button in the notification** on EMUI 15: the system may render it
  differently from stock Android, and after a tap the watchdog must not rise again
  (check it via the switch in settings — it must go out together with the button).
- **The icon in the shade after an update.** Check on a phone that already had a
  build with the old logo installed: on the first launch of the new version the
  shade must clear. There is no large icon in notifications at all anymore, so the
  only disputed pixel is the app icon, and that one is held by the EMUI cache
  (cured by a reboot or by delete+install, [install-emui15.md §7](install-emui15.md)).
- **Attachments on a live phone.** Check four things: (a) "plus" opens both the
  gallery and "Files" (on EMUI without GMS, SAF lives its own life); (b) a 12 MP
  photo gets through — the size in the chip must be well below the original, and the
  agent must say what is in the picture; (c) HEIF from a Huawei camera is either
  read or honestly refused; (d) the agent retells a text file (~50 KB of log) based
  on its contents.
- **Attachments after a process restart.** Open a chat with an image, kill the app,
  come back in: your own images must be shown with the `[image]` marker, and the
  agent must still answer about them (the turn lives on the server).
- **The composer on a narrow screen and in the Russian locale.** There can be three
  chips (model, provider, mode) and the labels are long: the row must scroll
  horizontally, and the "plus" and send buttons must stay in place. Check separately
  that the field grew to eight lines and that EMUI does not raise an autocomplete
  panel over the input (the field is marked `importantForAutofill="no"`).
- **Send = stop on a long turn.** Start a long turn: the button must recolour into a
  red square **once** and must not twitch on every chunk (the twitching circle is
  exactly the bug that was fixed by transcript throttling in 1.1.0); a tap on it is
  obliged to cut off the turn, not the connection. Sending from the keyboard during
  a turn must produce a hint, not a second `session/prompt`.
- **Model and provider selection against a real server.** Change the model — the
  chip must show the selection; choose a provider without keys — the app is obliged
  to say "The server kept the previous value", not draw a provider that does not
  exist. After a provider change the model list must re-list without a restart.
- **The chip with a single option.** On a server with one endpoint the list has one
  model: the tooltip text about switching providers must appear, not the feeling of
  a broken button.
- **The chat name in the header.** An old chat from the list: the name must be
  visible right on entry, without "20260101". A new chat: before the first answer —
  "New chat", after the first answer — the real title assigned by goose. A separate
  case — entering a chat right after killing the app (the list cache is empty): the
  name must still be retrieved, just a fraction of a second later. If the server
  does not serve `session/list` (`canList` = false), the title keeps "New chat" —
  that is the norm, not an error.
- **The "down" button on a long chat.** Go to the start of a large chat: the button
  must slide out when there is more than one screen below the screen, and disappear
  exactly at the end — not earlier (otherwise it hangs over emptiness) and not
  later. Check separately that it does NOT appear during ordinary reading, when the
  edge of the last message has gone off-screen by a couple of lines.
- **The "down" button during streaming.** Stand in the middle of a long answer: the
  button must appear and stay calm — the transcript grows beneath it, with no scroll
  events at all. A tap on it must drag all the way to the end and switch it off, not
  switch on auto-following if the user has scrolled back up.
- **The Fab in the night theme.** In the dark theme the button must read as a
  separate circle (`surface_alt` background over the `#0D1117` background), the
  arrow amber, the press with a visible ripple.
- **Opening a long chat at the bottom.** Enter a chat with a hundred or two hundred
  messages: right after loading, the tail of the last answer must be visible, not
  "Hello" in the first line. Check a short chat too (three messages) — the
  transcript must not twitch and the arrow must not appear.
- **Edge catch-up on a message taller than the screen.** Open a chat where the last
  answer is a long table or a sheet of code: one `scrollToPosition` is not enough,
  the transcript must finish polishing the position to the real edge (no more than
  three passes, without a visible "jump back and forth").
- **Moving into history does not drag you along.** During streaming, move up with a
  finger: the transcript must stop where it was left and must not twitch on every
  chunk; the "down" arrow must slide out. A tap on the arrow restores sticking, and
  the next chunk is again written "under the finger".
- **Opening after a process kill.** Kill the app, enter the same chat from the list:
  it too must open on the last message, not at the beginning (history is pulled from
  scratch, and that is the same replay path).
- **Screen rotation in the middle of reading.** Stand in the middle of a long chat
  and rotate the phone: the position must stay where it was, not jump to the end.
  This is the only check where the intention is read from saved state.

- **One reasoning card per request.** Ask a question on which goose manages to call
  a couple of tools: the transcript must have one "Reasoning" card for the whole
  request, not one card per tool and not one between every piece of the answer.
  Re-enter the chat (the same path, but history replay): the card must remain a
  single one and must not merge with the reasoning of previous requests.
- **The "Expand"/"Collapse" button.** Collapsed, the card is a single header line,
  there is no text under it. A tap on the button and a tap on the header both
  expand it, the text scrolls and can be selected (the button hangs separately from
  the body precisely for the sake of selection), a repeated tap collapses it. A
  separate case: expand a card in the middle of a running turn — it must stay
  expanded until the end of the turn and not tug the transcript on any following
  thought fragment.
- **"Collapse" at the bottom of an expanded block.** Open a long reasoning (several
  screens): a "Collapse" button must be visible at the bottom right, pushed to the
  right edge of the card, and tapping it must collapse the block exactly the way
  tapping the header does. Check three things: in the collapsed state the row with
  the button is not visible (the card did not grow by 44dp), a tap that misses the
  button and lands on the text does not collapse the card but selects a word, and
  the button does not climb over the text scroller or the card border in either
  the Russian or the English locale.
- **The ellipsis without deceiving.** The "Reasoning…" label is acceptable only
  while thought fragments are arriving: on a working tool and after the end of the
  turn there must be no ellipsis. And the other way round — while it is reasoning,
  it must be there, otherwise with hidden tools the screen looks hung.
- **Collapsed reasoning must not interfere with scrolling.** Open a chat with a lot
  of reasoning: the transcript opens at the end just as tightly (§29), the "down"
  arrow is computed from the actual heights, and a tap on "Expand" does not drag
  someone who was reading the middle down to the end.
- **The directory chip shows the real path.** Open a chat that began in
  `/home/user/projects/goose-app`: the chip must show `goose-app`, and the tooltip
  (long press or long touch) — `/home/user/projects/goose-app`. Check the root as
  well: the chip must contain `/`, not an empty plate with an icon. A separate case
  — a chat for which the server did not hand over a directory (`canList` = false and
  `session/info` does not answer): there must be no chip in the row, that is the
  norm.
- **Moving an open chat.** Pick another folder from the list and ask goose a
  question about files: it is obliged to work in the new directory already, on the
  same chat, without creating a new one and without losing history. The transcript
  must carry the service line "Chat folder: …". Check the move back as well — the
  old path stays in the list, the recent ones are not lost.
- **Server refusal.** Enter a path that does not exist — the app must say "There is
  no such folder on the server", not show JSON-RPC, and the chip must stay at its
  previous value. Check a relative path (`docs/tmp`) separately — a local hint,
  without a round-trip.
- **An old server (without the unstable method).** If you come across goose older
  than 1.64: the message "This server cannot change the folder of an open chat" and
  an active action "For new chats too", after which a new chat starts in that
  folder. The chip must meanwhile show the current path, not disappear.
- **Changing during a turn is forbidden.** Start a long turn and tap the chip: a
  "turn in progress" hint must appear, the dialog must not open, the turn must not
  be interrupted.
- **The chip row on a narrow screen got longer.** There are four of them now; the
  "plus" and send buttons must stay in place, the row must scroll horizontally, and
  the directory chip must be visible without scrolling, because it is first. Check
  the Russian locale separately: `workdir_no_method` is the longest new string, and
  it lives in a Snackbar that on a narrow screen must fit into three lines.
- **The "For new chats too" action.** After a successful change: tap the action in
  the Snackbar → in settings the "Working directory on the server" field must
  contain the new path, and the next chat must start in it. Without a tap the
  setting must stay as it was — this checks that the app did not silently rewrite
  the user's choice.
- **The sync strip on two devices.** Start a job on the PC and enter the same chat
  from the phone: the strip above the input field must appear within ~4 s, spin and
  show a growing record counter; the transcript must pull in new messages on its
  own. On an ordinary chat (a few dozen records) the strip has to disappear once the
  turn ends, not stay hanging. A separate check: in the Russian locale the counter
  changes its form («запись / записи / записей»), in English — "1 entry / 2
  entries".
- **Your own message during a foreign run.** While a foreign run arrives from the
  server, the composer must be closed and a tap on it must give a hint rather than
  `-32602`. A race is still possible (the foreign run started in the same second):
  check that the error text is translated, not shown as raw JSON-RPC.
- **"Stop" drops a foreign run, and only on tap.** The strip with the "Stop"
  button on a job started from the PC: tapping the button must break the run on the
  PC (the desktop shows `cancelled`), put a service line on the feed, and unlock the
  composer. Without a press nothing must be cancelled, even if the foreign job has
  been running for ten minutes.
- **A chat of tens of thousands of records.** Open the largest chat in the database
  (ours has 36 486 records): it must open without a crash, the feed must land on the
  last message, and the strip must show the counter with a "Refresh" button instead
  of an endless auto-reload. Check that a tool card with a giant output is truncated
  and that the "truncated: N characters in total" caption matches the real size.
- **Rotation during a big chat load.** Enter a large chat and rotate the phone
  before the load finishes: the history has to finish playing and land in full, not
  stay at half (a rotation used to kill the load, and the chat stayed incomplete
  until you left it).
- **More than fifty chats.** On a base of 72 sessions the list must contain all of
  them, including those older than the first page: the client used to take exactly
  50 and a chat looked lost.
- **A foreign run on an older server.** If you come across a goose without
  `_goose/unstable/session/info`: the strip must not appear at all, the polling must
  stop after the first `-32601`, and the chat must work as before (editing, rewind,
  streaming).

## Technical debt (small, nothing it gets in the way of)

- **Migration to AGP 9.x / Gradle 9.** `gradle` in a PATH is usually 9.x next to
  Kotlin 2.2.x, while the project is pinned to AGP 8.5.2 + Gradle 8.9 —
  deliberately: it was built and checked on them. The
  migration is not mechanical: AGP 9 requires dropping `kotlin("android")` (built-in
  Kotlin support), turning on `buildFeatures { buildConfig }` explicitly and moving
  `kotlinOptions` into `kotlin { compilerOptions }`. Do it as a separate pass with a
  run of all 101 tests, not alongside something else.
- The `android.defaults.buildfeatures.buildconfig` deprecated warning — migrate to
  `buildFeatures { buildConfig = true }` on the next visit to the build script
  (partly the same thing as the item above).
- `Unchecked cast of 'AcpEvent!' to 'T'` in `AcpClientTest.kt:445` and
  `LiveGooseTest.kt:152` — a wrapper for waiting on an event, typed through a
  reified parameter.
- Gradle warning `platform-tools package is not installed` — `adb` is not needed to
  build, install it only if we install the APK from that same environment.
- **There is no logging in the app at all** (`Log.*` / Timber are not used). This is
  not forgetfulness but protection: the secret key and the session contents must not
  end up in the shared system log, which other tools and report collectors read. But
  there is also nothing to diagnose remotely. The right solution — log only the
  event structure (session id, error code, message length), the key text and the
  turn contents are never written to the log, and this is enabled only in a debug
  build or via a switch in settings.

## What is worth doing next, in descending order of usefulness

1. **What exactly the agent is doing right now** — there is a turn indicator
   (overlay bar, §15 in decisions), but it only says "a turn is running". With the
   tools switched off that is the only signal, and one would like "running
   `read_file`" without going back to tool cards: a short label above the input
   field, updated less often than the transcript.
2. **A gallery instead of a single "plus"** — pick several images at once
   (`OpenMultipleDocuments`). The attachment mechanics are already ready, all that
   is needed is multiple selection and a preparation loop; the limit of 4 files
   stays in place.
3. **Search across sessions** — with the list now paginated (1.10.0) it is needed
   more than ever: nobody will page through twenty cursor pages by hand.
4. **`session/set_mode` in the UI** — the method is wrapped, modes arrive
   (`Update.Modes`), but there is no switch.
5. **Several servers** in settings (currently one address).

## What must not change

Explicitly, so that nobody "fixes" it:

- `abortOnError = false` in the linter — `make lint` with a non-zero exit code
  stands in for it ([decisions.md §6](decisions.md)).
- `env -u GOOSE_SERVER__SECRET_KEY` in the test stand — the
  `--dangerously-unauthenticated` flag does not disable authorization
  ([decisions.md §1](decisions.md)).
- Our own ISO-8601 parser instead of `java.time` — desugaring costs ~3 MB against a
  release APK of 1.9 MB ([decisions.md §3](decisions.md)).
- `minSdk 24` — that is coverage for older EMUI/HarmonyOS.
- The missing `Origin` in the WebSocket-upgrade — with it goose would start checking
  a whitelist and would return 403.
- Do not bring `enableV1Signing` back: with `minSdk >= 24` AGP does not put a JAR
  signature in anyway.
- `foregroundServiceType="specialUse"` — not "for lack of anything better": `dataSync`
  has a limit of 10 hours per day, the watchdog would eat the quota in one long
  session ([decisions.md §13](decisions.md)).
- `keepAlive = true` by default — the watchdog is needed exactly when the phone is
  not in your hands; asking to enable it on every connection guarantees a drop
  ([decisions.md §16](decisions.md)).
- In standby mode (`IDLE`) the wake lock is **not** held continuously, and the alarm
  is not switched to `setExactAndAllowWhileIdle`: the first drains the battery
  overnight, the second requires `SCHEDULE_EXACT_ALARM`, being denied which crashes
  the app ([decisions.md §17](decisions.md)).
- Do not add `RECEIVE_BOOT_COMPLETED` — a foreground service cannot be raised after
  a reboot on Android 12, the feature would be half-working
  ([decisions.md §17](decisions.md)).
- The version is computed by the `Makefile` and passed as `-P` properties rather
  than read from git in `build.gradle.kts`: Gradle's configuration phase is cached,
  and the number would stick in the daemon ([decisions.md §20](decisions.md)).
- The battery whitelist dialog is shown **once** and is not shown at all if the app
  is already on the whitelist. It must not be turned into a permanent nag.
- `itemAnimator = null` on the chat transcript. Line-appearance animation here is
  not decoration but a source of jitter: the crossfade overlays growing text
  ([decisions.md §15](decisions.md)).
- Transcript throttling **without moving the deadline**. A classic debounce that
  shifts the deadline on every chunk never renders on a fast stream — trailing-edge
  is mandatory.
- `WifiLock.acquire()` without a timeout — there is no public API with a timeout,
  and the lock lives exactly as long as the process.
- `-Djava.net.preferIPv4Stack=true` in the `Makefile` and `setup-android-sdk.sh` —
  this is about the network of the build machine, not about the build itself:
  without it `sdkmanager` cannot reach `dl.google.com`
  ([decisions.md §10](decisions.md)).
- Gradle is looked up from a list instead of one fixed path: `gradle` in a PATH is
  usually major version 9, incompatible with AGP 8.5.2.
