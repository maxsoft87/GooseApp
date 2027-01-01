# ACP as Goose Mobile understands it

**English** · [Русская версия](../docs_ru/acp-protocol.md)

Server implementation: `goose serve` (repository [aaif-goose/goose][g], modules
`crates/goose-cli/src/cli.rs` and `crates/goose/src/acp/`). Everything listed
below was verified against a live **goose 1.64.0**, not against the
specification: the two disagree in places.

[g]: https://github.com/aaif-goose/goose

## Transport

ACP is JSON-RPC 2.0 over HTTP/WebSocket. The server exposes:

| Endpoint | Method | Purpose |
|---|---|---|
| `/acp` | `GET` + upgrade | WebSocket channel, the main path |
| `/acp` | `POST` | the same JSON-RPC in a single request (not used by the client) |
| `/acp` | `DELETE` | close the connection |
| `/status` | `GET` | status, does not require an ACP handshake |
| `/health` | `GET` | the text `ok` |

The client opens a WebSocket and keeps it up. `ws://` and `wss://` in the
settings are accepted as they are, `http(s)://` turn into `ws(s)://` on their
own, and the `/acp` path is appended if it is missing.

**Frame encoding**: camelCase, `protocolVersion` is the **number** `1` (not a
string).

### Headers

- `X-Secret-Key: <key>` — authorization. The client sends it both on the
  upgrade and on the `POST`. The server's alternative is `?token=` in the query;
  the client does not use it.
- `acp-connection-id` / `acp-session-id` — the server issues them in its
  response and expects them from the client. For a browser client to see them
  they must be listed in CORS `expose_headers`; we don't need them, OkHttp reads
  headers regardless of CORS.
- **We deliberately do not send `Origin`.** OkHttp does not add it, and goose
  skips the check when Origin is absent (`enforce_websocket_origin`). If we ever
  want to send `Origin`, we will have to check it against an allow list,
  otherwise we get 403 where it currently works.

### Response codes on connect

| Code | What it means | How the client explains it |
|---|---|---|
| 200/101 | ok | — |
| 401 | no key, or the key is wrong | "the server requires a secret key" |
| 403 | Origin not in the allow list | unlikely, we don't send it |

401 counts as a **fatal** error: reconnecting is pointless until the user fixes
the key. 403 and a dropped connection are recoverable.

## Handshake

```
client → initialize { protocolVersion: 1, clientCapabilities, clientInfo }
       ← { protocolVersion, agentInfo, capabilities, authMethods }
[if it asks] authenticate { methodId: "goose-provider" }
client → session/new { cwd }  →  sessionId
```

The `clientCapabilities` we advertise:

```json
{ "fs": { "readTextFile": false, "writeTextFile": false }, "terminal": false }
```

File access and the terminal are switched off: the phone must not become the
agent's filesystem. Because of `fs.readTextFile=false` the server reads files
itself and puts the contents into `embeddedContext`.

What goose 1.64.0 answers:

- `agentInfo` — `goose v1.64.0`
- `AgentCapabilities` — `loadSession=true`, `canList=true`, `canDelete=true`,
  `canClose=true`, `image=true`, `embeddedContext=true`
- `authMethods` — one method, `goose-provider`

The client does **not** call methods that are absent from `capabilities`. For
example, `refreshSessions()` looks at `canList` first, and otherwise shows
`err_no_sessions` instead of leaving a request hanging until it times out.

## Client methods

Called from `AcpClient.kt` (`:acp`). The default timeout is **30 s**
(`defaultTimeoutMs`); some methods set it explicitly and it is given in the
table.

| Method | Wrapper | Timeout | Note |
|---|---|---|---|
| `initialize` | `initialize()` | 15 s | see Handshake |
| `authenticate` | `authenticate(methodId, env)` | 30 s | `env` — a couple of key/value pairs, usually empty |
| `session/new` | `newSession(cwd)` | | returns `sessionId` + a snapshot |
| `session/load` | `loadSession(id, cwd)` | | replays the history, and does so **before** answering — see below |
| `session/list` | `listSessions(cwd?, cursor?)` | | paginated via `nextCursor`, see below |
| `session/delete` | `deleteSession(id)` | | |
| `session/close` | `closeSession(id)` | notification | there is no response |
| `session/cancel` | `cancel(id)` | notification | cancels the current turn; **it also cancels somebody else's turn** — see "Another client's turn" |
| `session/prompt` | `prompt(id, blocks)` | **no timeout** | long turn |
| `session/set_mode` | `setMode(id, modeId)` | | |
| `session/set_config_option` | `setConfigOption` / `setConfigBool` | | scalar in `value`, see "Session settings" |
| `_goose/unstable/session/info` | `sessionSignals(id)` / `sessionWorkingDir(id)` | 30 s | the session's `cwd` plus turn signals (`_meta.messageCount`, `_meta.goose.activeRunId`), see below |
| `_goose/unstable/session/working-dir/update` | `updateWorkingDir(id, dir)` | 30 s | changes the working directory of a live session |
| `_goose/unstable/session/export` | `userMessageMarks(id)` | 30 s | the session JSON as a string, see "Exporting and rewinding history" |
| `_goose/unstable/session/conversation/truncate` | `truncateConversation(id, from)` | 30 s | removes entries with `created >= from` |
| *(any)* | `rawRequest(method, params, timeoutMs)` | overridable | for everything else |

`session/prompt` is sent with `timeoutMs = null` deliberately: an agent turn
with tools can run for minutes, and cutting it off on a timer means lying to the
user. It is cancelled separately, through `session/cancel`.

### Content blocks in `session/prompt`

`prompt(id, blocks)` takes an array of `ContentBlock`. Goose 1.64.0 advertises
`image=true` in `promptCapabilities`, and the shape of the image block has been
verified against a live server (`LiveGooseTest`, "live server accepts an image
block in prompt"):

```json
{ "type": "image", "mimeType": "image/png", "data": "<base64 without line breaks>" }
```

The three blocks the client works with:

| Block | Constructor | When |
|---|---|---|
| `text` | `textBlock(text)` | message text |
| `image` | `imageBlock(PromptImage(base64, mimeType))` | image attachment |
| *(text with an embedded file)* | the same `text`, but with a fence | text file attachment |

`AcpClient.blocksOf(text, images)` assembles the order: **text first, then
images** — that way the agent reads the question before it sees the image. Empty
or entirely whitespace text does not make it into the array: an "image only"
message is legitimate, while an empty text block is passed on to the model as
noise.

`PromptImage` requires non-empty `base64` and `mimeType` (`require` in `init`) —
goose accepts an empty image block and the model answers with gibberish, so it
is cheaper to catch this on the client.

About `resource` / `resource_link`: ACP describes those as well, but we don't
use them. `resource` is a link that the agent is supposed to read itself, and we
have `fs.readTextFile=false`; the server builds `embeddedContext` from its own
reads, not at our request. Apart from text + image there is no live-verified
format for "attach a file to a turn", and a blind experiment would cost a failed
turn. Text attachments therefore travel **inside** the text block:

````
📎 config.yaml (application/yaml)
```
…contents…
```
````

The fence is picked longer than the longest run of backticks in the body
(`fenceFor`), otherwise a file containing ``` inside will tear the block apart.

**Replay limitation.** On `session/load` the server replays the history, and for
an image block it sends `type: "image"` without a `data` field (or with a `uri`).
Our decoder puts the marker `[image]` in that case (`Models.kt`,
`contentBlockText`). After a restart the transcript does not show images from
our own earlier messages — only the marker is visible. This is a protocol
limitation on the server side, not lost data: the server remembers the turn with
the image and the agent sees it.

### session/list and empty sessions

goose has `only_sessions_with_messages=true` and `SESSION_LIST_PAGE_SIZE=50`.
The practical consequence we tripped over: **a freshly created empty session is
absent from the list**. It appears only after the first message.

The same `SESSION_LIST_PAGE_SIZE` has a second consequence — pages. Once there
are more than 50 rows, the response carries `nextCursor`; without it the client
holds exactly the first fifty, and a "missing" chat looks like lost history. The
`listSessions` wrapper returns `SessionListPage(sessions, nextCursor)`, the cursor
is only sent when it is non-empty, and `GooseConnection.refreshSessions()` walks
the cursors up to `SESSION_PAGES_MAX = 20` pages and stops when the server returns
the cursor we just sent (treading on the spot). The reasoning:
[decisions.md §37](decisions.md).

The session list is therefore not the source of truth for "what is open right
now": the client keeps a fresh session on its own side and brings it into the
list itself (`touchSession`) instead of waiting for the server to show it.

The `updatedAt` format on a live server is chrono with second precision and an
offset: `2026-12-21T23:36:47+00:00`.

### Session working directory: `_goose/unstable/…`

`session/new` and `session/load` take `cwd`, but cannot change it: an open chat
is given its path once. goose 1.64.0 has a method outside the stable part of the
protocol (the name starts with `_goose/unstable/`), and it changes the directory
of a **live** session — without recreating it and without a second
`session/load`. The measurements were taken directly against
`ws://127.0.0.1:3000/acp` on a live server.

| Method | params | Successful response |
|---|---|---|
| `_goose/unstable/session/working-dir/update` | `{"sessionId": …, "workingDir": "…"}` | `{}` |
| `_goose/unstable/session/info` | `{"sessionId": …}` | `{"session": {sessionId, cwd, title, updatedAt, _meta}}` |

Inside `_meta` of the session record, among other things, live two fields that
the watch on a foreign turn is built on: `messageCount` (how many records the
history holds) and `goose.activeRunId` (the id of the run in progress; an empty
string means there is no run).

What the run showed, and what follows from it for the client:

- **Fields are strictly camelCase.** `working_dir` and `workingDir` are not
  synonyms: with the first the server answers
  `-32602 Invalid params / missing field workingDir`, with `session_id` —
  `missing field sessionId`.
- **The server checks that the path exists.** A non-existent directory gets the
  same `-32602`, but with `data: "invalid directory path"`. `session/new` with a
  bad `cwd` gives the same answer, which is why the client has one error
  translator for both changing the path and creating a chat. The client does no
  validation of its own, apart from checking that "the path is absolute".
- **`capabilities` does not help.** On goose 1.64.0 `initialize` answers
  `agentInfo {name: goose, version: 1.64.0}` and `capabilities: {}` — an empty
  object. There is no flag for "I can change the directory", so we learn about
  support only from the response: an older server answers
  `-32601 METHOD_NOT_FOUND`.
- **`session/info` is the authoritative `cwd`.** `session/list` carries the same
  path, but that is a snapshot taken at request time; if a chat has been open for
  a long time and its directory was changed from another client, you have to ask
  the server. The client takes the path from `session/list` (it already arrives
  when you enter the chat) and only reaches for `session/info` when it is
  missing.
- **`session/info` also carries the turn signals.** `messageCount` moves as the
  history grows (during a turn with tools we measured 1 → 3 → 5 → 7 → 9),
  `goose.activeRunId` is non-empty while the run is alive. This is the only
  cheaply readable window into somebody else's turn: reloading the whole history
  per poll would cost tens of megabytes. `sessionSignals(id)` in `AcpClient.kt`
  reads exactly these fields and invents nothing: an empty string in
  `activeRunId` is not a run.
- **A second `prompt` into a session with an active run does not go through.**
  The answer comes in 0.0 s: `-32602 Invalid params`, and in `data` —
  `session already has active run \`run_…\`; use _goose/unstable/session/steer`.
  The client relies on this: it refuses before sending and says that another client
  is running the chat, while the text stays in the field; the error wording is
  translated in `explainDrop` in case of a race.

Neither the stable part nor unstable has a filesystem listing:
`_goose/unstable/tools/list` returns the agent's tools (46 KB of JSON on
1.64.0), not the contents of folders. ACP has no "show a directory" method at
all — see [decisions.md §31](decisions.md) for why the client does not walk the
server tree because of this.

### Exporting and rewinding history: `session/export` and `conversation/truncate`

Both exist for editing your own message (§36): to run a turn again you have to
remove the old question and everything after it. Both come from
`_goose/unstable/`, measured against a live goose 1.65.0.

| Method | params | Success answer |
|---|---|---|
| `_goose/unstable/session/export` | `{"sessionId": …}` | `{"data": "<the session JSON as a string>"}` |
| `_goose/unstable/session/conversation/truncate` | `{"sessionId": …, "truncateFrom": <unix seconds>}` | `{}` |

Two places to get it wrong:

- `export` answers with a **string**, not an object: `data` has to be parsed a
  second time. Inside there is `conversation`, an array of entries with the keys
  `content`, `created`, `id`, `metadata`, `role`.
- `truncateFrom` is the `created` of one of those entries, that is **seconds**,
  not milliseconds and not an id. The server removes entries with
  `created >= truncateFrom` (measured: 9 entries → `truncate(1798762215)` → 6,
  the first two turns intact).

`metadata` tells apart replicas that look the same:

| Who | `metadata` |
|---|---|
| a real user question | `{"userVisible": true, "agentVisible": true}` |
| an injected `<turn-context>` | `{"userVisible": false, "agentVisible": true, "turnContext": true}` |
| an assistant answer | `{"userVisible": true, "agentVisible": true, "inference": …, "usage": …}` |

Hence the client's rule for counting "questions": `role == "user"` **and**
`userVisible != false`, with `type == "text"` as the first `content` block.
Without the `userVisible` filter the question counter would drift from the screen
on every turn: the server writes `<turn-context>` as a user replica.

The rewind granularity is a second. If the previous answer landed in the same
second as the edited question, it is removed with it; there is nothing finer —
`created` is an integer.

### `session/load` replays history BEFORE it answers

A fact we got burned on and that anybody writing a transport for goose should
know: the whole replay arrives **before** the response to `session/load` itself.
A typical wait loop

```python
while True:
    msg = recv()
    if msg["id"] == mid:
        return msg          # notifications go past
```

silently drops the replay, and it looks exactly like "the server replays
nothing". A run that keeps everything that is not the answer, on a session of two
turns:

```
before the answer:   6   # 2×user_message_chunk, 2×agent_thought_chunk, 2×agent_message_chunk
after the answer:    2   # usage_update, available_commands_update
load result keys:    ['modes', 'configOptions', '_meta']
```

Two consequences: the `session/update` listener must be attached BEFORE the
`session/load` call, and the response is not a boundary after which one may
"assume the history loaded" — that has to be counted from the chunks that
arrived.

A second run, on a session whose tail had been rewound away, replays exactly the
entries that are left (6 entries → 2+2+2 chunks). So `truncate` does not break
reopening a chat — which matters for §29 ("the chat opens on the last message")
and for the edit in §36.

## Session settings: `session/set_config_option`

The only way to change the model, the provider and the "thinking effort".
Parameters: `sessionId`, `configId` and a **scalar `value`**.

```json
{"jsonrpc":"2.0","id":7,"method":"session/set_config_option",
 "params":{"sessionId":"20260101_4","configId":"model","value":"gpt-6.2-sol"}}
```

The response is **a complete, fresh `configOptions` list**, not an "ok":

```json
{"jsonrpc":"2.0","id":7,"result":{"configOptions":[
  {"id":"provider","type":"select","currentValue":"aihubmix","options":[...]},
  {"id":"mode","type":"select","currentValue":"auto","options":[...]},
  {"id":"model","type":"select","currentValue":"gpt-6.2-sol","options":[...]},
  {"id":"thinking_effort","type":"select","currentValue":"off","options":[...]}
]}}
```

### The value has to be flat

The nested form `{"value":{"value":"…"}}` is rejected by the server at
deserialization, and this was the first model-selection bug in the client
(1.2.0 → 1.3.0):

```json
{"code":-32602,"message":"Invalid params","data":{
  "error":"data did not match any variant of untagged enum SessionConfigOptionValue",
  "phase":"deserialization"}}
```

The rule: `value` is a string (for `type == "boolean"` — `true`/`false`). No
wrappers. The live confirmation is held by the test
`live server accepts a flat config option value` (`:acp`), which also prints
output if goose ever accepts a nested form — at that point the restriction can
be lifted.

### Cascading settings: the provider outranks the model

Measurement on a live test stand (goose 1.64.0, one connected custom endpoint):

| What | variants |
|---|---|
| `provider` | **95** |
| `model` with `provider=custom_strata` | **1** |
| `model` with `provider=aigateway` | 1 (`unset`) |
| `model` with `provider=aihubmix` | **140** |

That is, on a server with a single endpoint "choosing a model" looks like a
broken button: the list has one entry. The real choice lives one level up —
changing `provider` enumerates `model` in the response to that same request. The
protocol gives no separate "the model list has changed" notification, so the
client must take `configOptions` from the response to `set_config_option`, not
from a stale snapshot.

Hence two decisions in the UI: a **provider chip** sits next to the model chip
(`showProviderPicker`), and when there is a single model option the model chip
does not pretend to be broken — it suggests switching the provider
(`model_single_hint`).

### The server may not apply a setting — silently

A provider without keys is not rejected with an error: the request goes through,
the `result` comes back normal, but `currentValue` in it stays **the previous
one**. A live run:

```
provider: custom_strata -> goose, confirmed=custom_strata, model variants: 1 -> 1
the server kept the previous provider: custom_strata
```

So "we sent it, therefore it applied" is wrong here. `chooseConfigOption`
returns the value **confirmed by the server** (`Result<String?>`), and if it does
not match the requested one, the client says plainly "The server kept the
previous value: … is not available here" instead of showing a checkmark.
`mergeConfigOptions` also does not substitute the sent value into the snapshot —
only what arrived in the response (a safety net remains just in case the
response comes back empty).

### The response may come without `options`

If the server returned an option with empty `options` (for example, it considers
enumeration unnecessary), the client keeps the previous list of variants for that
`configId` — otherwise the chip instantly drains down to a single entry. The
logic is in `mergeConfigOptions` (`GooseConnection.kt`).

## Messages from the agent

### `session/update` (notification)

One stream, internally discriminated by `sessionUpdate`. What the client
understands (`Update.decode`):

| `sessionUpdate` | Into the model |
|---|---|
| `user_message_chunk` | `Update.UserText` |
| `agent_message_chunk` | `Update.AgentText` |
| `agent_thought_chunk` | `Update.Thought` |
| `tool_call`, `tool_call_update` | `Update.Tool` |
| `plan`, `plan_update`, `plan_removed` | `Update.Plan` (`removed` → empty list) |
| `current_mode_update` | `Update.Modes` |
| `config_option_update` | `Update.ConfigOptions` |
| `available_commands_update` | `Update.Commands` |
| `usage_update` | `Update.TokenUsage` |
| `session_info_update` | `Update.Info` (title, `updatedAt`) |
| `*(unknown)*` | `Update.Skipped(kind)` |

An unknown `kind` is **not an error**. The protocol is being extended; the
client has to survive a new field and quietly swallow it (the `Skipped` type
exists precisely for this, and it is covered by a test).

### Another client's turn: there is no fan-out

Measured live on goose 1.65.0: if two clients hold the same `goose serve` and the
second one opens the same session (`session/load` succeeded), the server does
**not** send the second client any `session/update` produced by a foreign
`session/prompt`. Events go to whoever called prompt, and that is it. There is no
"subscribe" method: `session/live` answers `-32601 METHOD_NOT_FOUND`, and the
stable part of the protocol says nothing about watching blindly.

Two consequences follow. First, the truth has to be fetched from
`_goose/unstable/session/info` (the signals above) — it is the only working
cross-client primitive, and it makes this polling, not a subscription. Second,
`session/cancel` is a notification with no attachment to the author, so it cancels
a foreign turn too (in the run, the second client dropped the first client's job
and that one got `stopReason: cancelled`). The client uses this only behind an
explicit "Stop" button: silently cancelling somebody else's work is not
acceptable. The reasoning: [decisions.md §39](decisions.md).

### `session/request_permission` (a request, it waits for an answer)

The agent stops and waits. A `PermissionRequest` arrives with `requestId` (the
JSON-RPC request id), `sessionId`, a tool description and a list of options. The
answer is `answerPermission(requestId, optionId)`, where `optionId = null` means
"reject".

If "auto-confirm" is enabled in the settings, the client picks the option of the
required `kind` itself and does not show a dialog.

### The `AcpEvent` stream

The UI subscribes to one `SharedFlow` (`AcpClient.events`), not to several:

`Connected` · `Disconnected(reason, fatal, retryInMs)` · `TurnStarted` ·
`TurnEnded(reason, usage)` · `TurnFailed(message, code)` · `SessionUpdate` ·
`PermissionNeeded` · `ReplayStarted` / `ReplayFinished` · `Verbose`.

`Replay*` bracket the history replay during `session/load`, so that the chat does
not flicker halfway. `ReplayFinished` carries `aborted`: it is `true` on an error
or a drop, and the feed is not swapped in that case — a half-played replay must not
pretend to be a history (§37).

`Disconnected` during an active turn does not duplicate the error: `TurnFailed`
has already shown the reason, and a second toast on top of it would be noise.

## What is deliberately not implemented

`elicitation` (the agent asks the user for input) and `terminal/*` (the agent
opens a pseudo-terminal on the client). Both are announced as capabilities at
`initialize`, we do not claim them — which means the server never calls them.
Details and the price: [roadmap.md](roadmap.md).

From unstable, `_goose/unstable/session/steer` (mix text into a running turn) is
not implemented: its parameter shape is not documented, it requires an
`expectedRunId` and it does not cancel the old question. The job "fix the question
and run it again" is solved by editing with a rewind of the history (§36), not by
mixing text in.
