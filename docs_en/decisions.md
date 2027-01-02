# Design decisions

**English** · [Русская версия](../docs_ru/decisions.md)

Recorded here is what cannot be reconstructed from the code a month later: why this was
chosen, and what was rejected.

## 1. Authorization: `--dangerously-unauthenticated` does not disable the key check

The most expensive finding of the project. The expectation "the flag turns authorization
off" is wrong.

In `crates/goose-cli/src/cli.rs`:

```rust
const GOOSE_SERVER_SECRET_KEY_ENV: &str = "GOOSE_SERVER__SECRET_KEY";
// ...
require_token = env_secret.is_some();
```

That is, the token requirement follows from **the presence of the environment variable**,
not from the flag. If `GOOSE_SERVER__SECRET_KEY` is set, the server demands the key even
with `--dangerously-unauthenticated`; without the key `/acp` answers **401** while
`/status` keeps answering **200** — so "the server is alive" in the indicator is entirely
compatible with "the client cannot connect".

Two conclusions follow:

- A test stand without the key has to be brought up via `env -u GOOSE_SERVER__SECRET_KEY`
  (remove the variable), rather than counting on the flag.
- The token check is `check_acp_token` through `subtle::ConstantTimeEq`, meaning a timing
  attack on the key comparison does not work. That is a server property; all that is left
  for us is not to spoil it (not to compare the key anywhere else, not to log it).

In the client the key travels in the `X-Secret-Key` header. It is stored in `goose.prefs`,
which are excluded from backup (see §7).

## 2. Empty sessions are not visible in `session/list`

The server filters with `only_sessions_with_messages=true`, page size 50. A freshly
created session is absent from the list until something has been written into it.

We tripped over this with the test "a created session must be in the list" and rewrote the
check: the list is verified against sessions **with messages**, while a fresh session is
held by the client and surfaced in the UI locally (`touchSession`). Changing server
behaviour for client convenience is a bad trade.

## 3. Dropping core library desugaring in favour of our own ISO-8601 parser

`java.time` is available from API 26, we have `minSdk 24` → on EMUI 8 and part of
HarmonyOS this is a `NoClassDefFoundError` at the moment of parsing the session date.

| Option | Price | Verdict |
|---|---|---|
| Core library desugaring | ~3 MB added to the release APK (currently 1.9 MB), the `maven.google.com` metadata came back empty | rejected |
| `minSdk 26` | would have narrowed EMUI/HarmonyOS support | rejected |
| Our own `Iso8601` parser in `:acp` | 126 lines + 8 tests on the JVM | **chosen** |

In the UI, `SimpleDateFormat` remains for *formatting* (not parsing) — it is available from
API 1. Parsing, on the other hand, goes only through `Iso8601`.

The parser went through three bugs of its own, and all three were caught by tests, not by a
run:

1. After the hours are consumed the separator sits in `rest[0]`, but we checked `rest[1]` —
   **minutes were never parsed**, the parser returned `null` on valid dates.
2. There was no `if (rest.length < 2) return null` guard before the hours →
   `substring(2)` out of bounds on input of the form `...T1`.
3. `rest.indexOfFirst { !it.isDigit() }` returned `0`, because the dot itself is not a
   digit → `substring(1, 0)` → `StringIndexOutOfBoundsException` on fractional seconds.
   Replaced by a loop with `end = 1`.

On top of that it turned out that **the test was wrong, not the parser**: I had written
`assertNull` for `"...T23:36:47."`, while the parser tolerates a dangling dot as "there is
no fraction" and returns a moment. The behaviour is recorded as correct (`assertEquals`),
because "tolerate the tail" is exactly the purpose of the parser.

Covered separately by a fuzz test: 13 prefixes × 27 tails, the check is **no exceptions**.
That is the main requirement for a parser of someone else's output: a bad date must become
"no date", not bring the screen down.

Another trap worth remembering: **the ASCII order of ISO strings lies** when the suffixes
differ, because `'Z'(90) > '-'(45) > '+'(43)`. Sorting dates with different offsets as
strings gives a wrong newest-first order — so comparison is done by epoch milliseconds.

## 4. Locales in `SimpleDateFormat` are not static

The linter reported `ConstantLocale` ×3. Formally that is a warning about style, but behind
it stood a real UX bug: `Locale.getDefault()` in a static field is hardcoded at process
start, and after the system language changed the list would have shown "Dec" until the
application was restarted.

The solution is a `Formats(locale)` cache keyed by `toLanguageTag()`, rebuilt when the
locale changes. It did not get cheaper than three static fields, but it got correct.

A side Kotlin trap: the first version wrote `val formats = formats()` — the local variable
shadows the function with the same name. Renamed to `fmt`.

## 5. `ViewCompat.setTooltipText` instead of `tooltipText`

`View#setTooltipText` is also API 26. Calling it directly at `minSdk 24` gives the same
`NoClassDefFoundError` as with `java.time`, only the linter highlighted this one as
`NewApi` (10 errors). The `ViewCompat` wrapper costs exactly the same.

## 6. Linter: `abortOnError = false` plus a mandatory external parse

`abortOnError=false` is kept deliberately: a release build must not fail over a style
remark. But a "quiet" linter is more dangerous than a loud one — the report would lie there
silently and nobody would notice that the errors had become more numerous.

That is why the control is moved into `make lint`, which calls `tools/lint_report.py` with a
**non-zero exit code** (0 clean, 1 remarks present, 2 no report). The rule: the build does
not fall over, but a run with zero problems is part of the definition of "done"
(`make qa`).

Four checks are switched off **deliberately**, each with a justification in
`app/build.gradle.kts`:

| Check | Why it is switched off |
|---|---|
| `TrustAllX509TrustManager` | `PermissiveTrustManager` is enabled only by a checkbox in the UI, by default it is not there |
| `InsecureBaseConfiguration` | cleartext is needed for `ws://` over the home LAN without `--tls` |
| `GradleDependency` | versions are pinned for a reproducible build, "there is a newer one" is not a defect |
| `VectorPath` | `ic_settings.xml` is a standard Material icon; a raster would have cost more |

So that the list does not turn into a black box, `lint_report.py` **prints it on every
run**, pulling it out with a regex straight from the build script (without duplicating it) —
the list growing catches the eye.

Result: **61 → 6 → 0** problems. After a clean run the report weighs 86 bytes, and `mtime`
is checked to confirm that this is a fresh run and not a cache.

## 7. Backup is closed off because the key sits in .prefs

`allowBackup=false` closes backup only up to Android 11. On 12+ `dataExtractionRules` are
in charge. With `minSdk 24` you need **both**, which the linter honestly warned about
(`fullBackupContent` was missing). The file excludes `sharedpref/goose.prefs`, `file/.`,
`database/.` — for both `cloud-backup` and `device-transfer`: the secret key must not
travel either to the cloud or during a device transfer.

## 8. Signing: v2 + v3, no v1

`minSdk >= 24` → AGP **does not put in** the JAR signature (v1) regardless of
`enableV1Signing=true` — verified: the APK contains no `META-INF/*.RSA`. The flag was
removed as misleading, not kept "just in case".

v3 is enabled explicitly (AGP does not enable it by default) — useful on API 28+. The
outcome of the `apksigner verify --verbose` run: `v1=false, v2=true, v3=true`. For
installing on EMUI 15 this is enough: PackageManager there works by v2/v3.

## 9. SVG → PNG by our own means

`cairosvg` cannot be installed: PyPI is unreachable
(`ReadTimeoutError`). A path flattener of our own was written in `tools/make_icons.py`
(PIL). The colour is not hardcoded — `@color/…` references are read from
`res/values*/colors*.xml` (the icon palette lives in a separate `colors_logo.xml`), and
**the geometry is doubly not hardcoded**: the script parses
`res/drawable/ic_launcher_foreground.xml` — the group's `translate`/`scale`/`pivot`,
pathData, the radial gradient — and rasterizes exactly what Android will see. One source of
truth: after a vector edit, `make icons` regenerates `ic_launcher_monochrome.xml`,
`ic_notification.xml` and all ten PNGs (48/72/96/144/192, ordinary and round) without
manually carrying numbers over.

Checking "what actually landed in the APK" goes only through `aapt2 dump resources`: AGP
8.x in release shortens resource paths (`res/AB.png`), so `unzip -l | grep mipmap` finds
nothing and looks like lost icons.

## 10. Network on the build machine: what works and what does not

| Host | Status |
|---|---|
| `raw.githubusercontent.com`, `api.github.com`, `services.gradle.org` | work |
| `dl.google.com` | **unstable**: the IPv6 route drops, `curl -4` works |
| `maven.google.com` (metadata `desugar_jdk_libs`) | returned empty |

Hence `android.builder.sdkDownload=false` in `gradle.properties`: otherwise AGP hangs on
fetching manifests. The SDK is installed once by `tools/setup-android-sdk.sh`.

**The JVM does not know about IPv4 by default.** `curl` to `dl.google.com` works, while
`sdkmanager` answers "Failed to connect to remote repository": Java goes over the AAAA
route, which drops here. The cure is `-Djava.net.preferIPv4Stack=true` — it is set both in
`setup-android-sdk.sh` (via `JAVA_TOOL_OPTIONS`) and in the `Makefile`
(`PREFER_IPV4 ?= 1`, switched off with `make PREFER_IPV4=0`). A side effect of the same
flag: `JAVA_TOOL_OPTIONS` spoils the first line of `java -version` with a `Picked up ...`
line, so the JDK version in the script is read through `grep -v '^Picked up '`.

Another trap of the same script: `yes | sdkmanager` under `set -o pipefail` returns 141
(SIGPIPE, when `sdkmanager` closes stdin after agreeing) — that is success, not a failure;
the `run_sdkmanager()` helper treats exactly 141 as zero, the remaining codes are still
errors.

## 11. Test stand processes

A `goose serve` you did not start yourself — **do not touch**: other people's work falls
with it, and on a shared machine that shows up at once. Test servers are launched only
like this, otherwise the process dies together with the shell:

```bash
setsid nohup ... < /dev/null > log 2>&1 & disown
```

## 12. Tooling traps we have already stepped on

- **bash**: `cmd || die` with the message on the next line — the message text is executed
  as a separate command. A multi-line message is allowed only inside quotes opened on the
  same line.
- **Makefile**: recipes are obliged to use tabs (check with `sed -n ... | cat -A` → `^I`).
- **Kotlin**: `data class` always generates `toString` (hence `RpcId.content`); block
  comments are **nested**, the substring `/*` inside a `/** */` gives "Unclosed comment";
  our own `assertNotNull` does not give a smart cast, and the JUnit one returns nullable.
- **Cyrillic control** after typing text: the regex
  `[\u0410-\u042F\u0430-\u044F\u0401\u0451]*[A-Za-z][\u0410-\u042F\u0430-\u044F\u0401\u0451]+|[\u0410-\u042F\u0430-\u044F\u0401\u0451]+[A-Za-z]+[\u0410-\u042F\u0430-\u044F\u0401\u0451]*|[\u4e00-\u9fff\u3040-\u30ff]`
  (the Cyrillic upper/lower ranges plus `YO`, written here as escapes so this file stays
  Latin-only). It found two real artifacts — `Harness` with a Cyrillic look-alike of the
  leading letter (U+0425 instead of Latin `H`) in `LiveGooseTest.kt` and
  `AcpClientTest.kt`. False positives that must not be "fixed": three hits where an escape
  lost its backslash and ran into the next Russian word — `n` glued to "Provider", `n`
  glued to "Tap", `m` glued to "ERROR" — that is `\n` and `\033[31m` in front of a word.
- **`tools/lint_report.py`**: the regex `disable \+= setOf\((.*?)\)` broke off at the first
  `)` — and it occurs in the comment `(docs_ru/install-emui15.md)` inside the list itself, so
  the report showed 4 disabled checks instead of 6. The block close is now searched for
  from a new line: `disable \+= setOf\((.*?)\n\s*\)`.
- **SDK**: `WifiManager.WifiLock` has no `acquire(timeout)` — the compiler answers "Too many
  arguments", and that is not the toolchain version but the public API
  (`javap -cp android.jar`). See §13.
- **AGP 8.x in release shortens resource paths** (`res/9w.png`), so `unzip -l`/`grep mipmap`
  over the APK gives an empty result even when the icons are in place. Check only with
  `aapt2 dump resources`, and the version with `aapt2 dump badging`.
- **Duplicate keys in `strings.xml`**: `aapt2` falls over on a repeated `name=`, and when
  editing both locales in one pass it is easy to introduce a duplicate yourself. Control:
  `grep -o 'name="[^"]*"' values/strings.xml | sort | uniq -d`.
- **Renaming a field without editing every usage**: `networkJob` → `networkCallback`
  remained in the `observeNetwork()` guard — an unresolved reference is visible only at
  compile time, which is why after any refactoring you need a `make test`/`make apk` run,
  not just reading it with your eyes.
- **Lines glued together by an edit**: an automated replacement can fuse two lines into one
  (`HEARTBEAT_MS = 30_000L        private const val ...`) — a Kotlin syntax error that is
  noticeable only at build time.

## 13. Locked screen: a foreground service of type `specialUse`

The symptom: the phone lies in a pocket screen-down — half a minute later the agent's turn
breaks off, the indicator goes into "reconnecting". There are three causes, and all three
have to be closed:

1. **The process is stopped** (Doze / EMUI) — the socket closes on our side.
2. **The CPU sleeps** — we are not reading the socket even if it is alive: the TCP buffer
   overflows, the server receives an RST on the next ping.
3. **The Wi-Fi radio drops into low power** — latency mode breaks a "quiet" long-lived WS.

The cure is `GooseForegroundService`: a notification watchdog + `PARTIAL_WAKE_LOCK` +
`WifiLock`. None of the three points is sufficient on its own — on EMUI only the
combination works.

**The service type is `specialUse`, not `dataSync`.** `dataSync` on Android 14 has a limit
of 10 hours per day, after which the system simply stops letting you into the foreground:
the watchdog would have "eaten" the daily quota in a single long session. `specialUse`
requires `FOREGROUND_SERVICE_SPECIAL_USE` and a mandatory
`<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE">` with a
human-readable justification — without it the application crashes on service start.

**The service was tied to the turn — that turned out to be too little (see section 16).**
Originally `keeperNeeded` was `busy || pending || reconnecting`: the watchdog came up when
a message was sent and went out after `STOP_GRACE_FOREGROUND_MS = 2 s` in the foreground or
`STOP_GRACE_BACKGROUND_MS = 45 s` in the background. Grace is needed so that between chunks
and on short reconnects the notification does not blink. Those grace timeouts are alive
even now, but the watchdog itself is now raised not "for a turn" but in advance: section 16
explains why a request from the background did not work.

`RECONNECT_HOLD_MS = 5 min` is about something else: how long to keep the process awake
**when there is no active turn**, while the connection is still in `RECONNECTING`. The
server can be switched off for an hour, and waking the CPU for background attempts during
that whole hour means draining the battery for no benefit at all. After 5 minutes the
watchdog goes out, while the reconnection attempts continue: their loop lives in
`WebSocketTransport` (exponential backoff 1 s → 32 s, with no cap on the number of
attempts), simply now they proceed in the ordinary power-saving mode. There is no "turn
declared lost" logic here — a turn is lost only by whoever was waiting for it without a
connection.

**`startForeground` is wrapped in `runCatching` and retried.** From Android 12 starting a
foreground service from the background is forbidden, and an application that treats this as
fatal crashes exactly when the user can already see nothing. Silently swallowing the
refusal, however, is also not an option: the system kills a service without a notification,
and that would have looked like a watchdog that disappeared. Therefore on failure
`promote()` repeats the attempt after `PROMOTE_RETRY_MS = 1 s` (usually that is enough: the
refusal is almost always a race with a state transition), and on the second failure it stops
itself — honestly, rather than hanging around as a half-dead process.

**`WifiLock` without a timeout — because the API cannot do otherwise.** In the public
android-34 stubs `WifiManager.WifiLock` has only `acquire()` with no arguments (unlike
`PowerManager.WakeLock`, where a timeout does exist; verified with `javap` over
`android.jar`). This does not make it indefinite: the lock belongs to the process, and the
process lives exactly as long as the foreground service — `release()` in `onDestroy` frees
the radio, and if the process dies, the kernel takes the lock down with it. `wakeLock`,
meanwhile, is acquired with `MAX_HOLD_MS = 1 h` — insurance against "the service was
forgotten to be stopped".

**`setReferenceCounted(false)` on both locks.** Otherwise a paired `release()` during a
reconnect would have left a lock hanging.

## 14. Tool calls are hidden by default, `agent_thought_chunk` is kept

"Show tools" is a toggle in settings, `Prefs.showTools = false` by default. On a narrow
screen a `tool_call` card with arguments eats up a screenful for every call, and there is
no useful information in it for a phone: the agent has already made the decision, the user
is not editing it.

**The reasoning is kept deliberately.** `agent_thought_chunk` is not transport noise, it is
what a person sees while the agent thinks: without it a turn a minute long looks frozen.

The filter is done **in `ChatActivity.renderItems`, not in `Transcript.apply`**. The first
variant seemed cleaner — discard the events on input — but `Transcript` is responsible for
session state, not for display: filtering there would have meant that `session/load`
returns a transcript without tools, and when the toggle was switched on they would have had
to be pulled out again by re-requesting the session from the server. With the filter on
display, the toggle only changes the transcripts, the history is not touched.

## 15. Transcript jitter: remove the animations, not the update rate

The screen shakes not from the volume of data but from four overlapping causes:

- `MutableStateFlow` + `Dispatchers.Main.immediate` → `publish()` on **every**
  chunk, that is, dozens of times a second;
- a full `DiffUtil` on every publish;
- `markwon.setMarkdown` re-parses the markdown of the whole last message;
- `DefaultItemAnimator` smears the neighbouring lines with a crossfade on every change.

What was done:

1. **`itemAnimator = null`.** A crossfade between states of the same message is pure harm:
   the user is looking at growing text, and the animation each time covers it with a
   translucent copy.
2. **Throttling of `renderItems` at 90 ms, trailing-edge, with NO shifting of the
   deadline.** The key word is "without shifting": naive throttling, which moves the
   deadline on every chunk, never renders on a fast stream. trailing-edge guarantees that
   the last state gets drawn.
3. **Skipping `submitList` when the list equals the previous one.** Publishes also happen
   for housekeeping reasons (`usage_update`, a mode change), when the transcript has not
   changed.
4. **A cache of rendered text in `binding.agentText.tag`.** Markwon is called only when the
   message text has really changed.
5. **The turn indicator is an overlay bar `turnBar` above the transcript, not a row inside
   it.** A "thinking" row at the end of the list, when it appeared, shifted the entire
   transcript by its own height — that was the most noticeable jerk. A separate row also
   broke the position counting in DiffUtil on every turn.
6. **Auto-scroll down only when `isFollowing()`** — if the user has scrolled up to read,
   the stream does not drag them back.
7. **`flush()` on send** — an update waiting behind the throttle is drawn immediately, so
   that the new message appears without a 90 ms delay.

`RENDER_MIN_MS = 90` is a compromise: below 60 ms the eye stops distinguishing individual
updates, above 120 ms the stream looks choppy.

## 16. The watchdog lives permanently, not "for a turn"

Section 13 described a watchdog tied to the turn — and on a live phone that did not come
together: the connection kept breaking while the screen was locked. The cause turned out to
be in our own start-up logic.

**A request from the background is doomed.** From Android 12 `startForegroundService()`
from background applications throws `ForegroundServiceStartNotAllowedException`, and our
request was wrapped in `runCatching` — that is, it failed silently exactly at the moment
when the user had already put the phone away in a pocket. Hence the main conclusion: the
watchdog has to be raised **in advance**, while the application is still in the foreground,
not "when it becomes needed".

Hence `Prefs.keepAlive = true` by default: if the server address is filled in, the watchdog
lives all the time, and not only during a turn. The first legal window is caught in
`Application.ActivityLifecycleCallbacks.onActivityPreStopped` — that is where
`holdForBackground()` is called, and it runs **before** the decrement of the foreground
counter, while the application is still considered foreground.

**Two modes instead of one.** Holding a continuous wake lock around the clock means
draining the battery overnight, therefore `KeeperMode`:

| Mode | Condition | Wake lock | What it does |
|---|---|---|---|
| `ACTIVE` | there is an active turn, an unresolved request, or `RECONNECTING` | continuously, `MAX_HOLD_MS` | reads the socket in real time |
| `IDLE` | `keepAlive` && a connection is configured | not held | Wi-Fi lock + an alarm, a check on wake-up |
| `NONE` | none of the above | — | releases everything, the service stops |

`KeeperMode` is computed by a single function `keeperMode()` from states that already lie in
the `StateFlow`, rather than from a separate flag: a separate flag would inevitably drift
apart from reality. The notification reflects the mode ("Listening to the server" versus
"Goose is answering"), so that a person can see whether they are paying with battery right
now or not.

**Two feedback loops without which the state lied.** The **Stop** button in the
notification used to call only `stopSelf()`, and the observer in `GooseConnection`
immediately raised the service back up — the button looked broken. Now it calls
`dismissByUser()`, which switches off both `keepAlive` and the watchdog. The reverse loop:
if the service was taken down by someone else (a swipe, EMUI), the `keeperRunning` flag
stayed `true` and the application kept sending `startService` to a dead service — now
`onDestroy` calls `keeperStoppedBySystem()`, which resets the flag and tries again after
`RETRY_KEEPER_MS`.

## 17. Doze: an alarm instead of `delay`, and the battery allowlist

In sleep mode `Handler.postDelayed` and coroutine `delay` do not fire at all: they
need a CPU, and the CPU is asleep. The only signal that reaches the app in doze is
`AlarmManager.setAndAllowWhileIdle(ELAPSED_REALTIME_WAKEUP)`. That is what the
standing watchdog is built on: once every `PULSE_INTERVAL_MS = 60 s` an impulse
arrives, the watchdog takes a wake lock for `PULSE_HOLD_MS = 5 s` and performs a
real connection check, after which the lock is released. `ELAPSED_REALTIME` rather
than `RTC_WAKEUP`, because the user's clock can be shifted, monotonic ticks cannot.

**Honestly about the limitation.** Outside the battery allowlist the system squeezes
even `setAndAllowWhileIdle` down to roughly one firing every 15 minutes, and no code
gets around that. Exact alarms (`setExactAndAllowWhileIdle`) require
`SCHEDULE_EXACT_ALARM`, whose grant is not guaranteed on EMUI, and on refusal the app
crashes — not our path. So the app asks to be put on the allowlist:
`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` removes the throttling.

**Asked once, not as a saw.** The dialog is shown on the first successful connection
(`link.ready`), marks `Prefs.batteryHintShown`, and is **not shown at all** if the app
is already on the allowlist. It never comes back: nagging is a cost too. The permanent
entry stays in settings, and all the logic is moved out into `BatteryHelp` (alongside
the walk over EMUI's autostart screens) so that both settings and the start dialog use
it instead of copying it.

**`RECEIVE_BOOT_COMPLETED` is deliberately not requested.** Starting a foreground
service after a reboot is not allowed from Android 12 under the same restriction from
§16, so the feature would be half-working: permission requested, service not starting.
The return after a reboot is handed to EMUI's "Autostart" — the only mechanism that can
do it.

## 18. Network: heartbeat over `/status` and dropping the zombie socket

The symptom from the previous fix: "it still disconnects when the screen is locked",
with the watchdog in place. It turned out there was nothing to wake — the socket was
already dead, and the app considered it alive.

**Zombie socket.** When the route changes — Wi-Fi ↔ mobile, a VPN brought up or torn
down, the router moved on — the TCP connection receives neither FIN nor RST: it hangs
and stays silent. The standard detection is the OkHttp ping, that is, no earlier than
two `pingInterval`s (20 s → ≈40 s), and reconnecting by backoff climbs into the same
route that no longer exists. The cure is
`ConnectivityManager.registerDefaultNetworkCallback`: `onLost` and `onUnavailable` drop
the socket forcibly (`revive(force = true)` → restart the transport even when the state
is `OPEN`), `onAvailable` reconnects immediately with the backoff reset (`poke()`). The
same `revive()` is called on `USER_PRESENT` and `SCREEN_ON` from the watchdog's
receiver: after a pocket there is usually no connection left.

**The heartbeat is `GET /status`, not a ping over WS.** Every `HEARTBEAT_MS = 30 s`,
`HEARTBEAT_FAILURES = 2` failures — action. The endpoint choice is not accidental:
`/status` answers `200` **without the secret key**, so the check works both on a direct
connection in the LAN and through VPN, and it does not require going into the ACP
channel, where a concurrent request could desynchronise the identifiers. A separate
OkHttpClient exists for the check, with `readTimeout = 10 s`, `callTimeout = 12 s` and
`pingInterval = 0` — the shared client with `readTimeout(0)` will not do for this: a
hung request would hang forever. The check is asynchronous (`enqueue` +
`suspendCancellableCoroutine`), because doing it synchronously on the main thread is not
allowed.

Then the paths fork: if the state appeared to be `OPEN`, this is a zombie and
`restart()` is needed (reset the socket); if the connection is closed — `poke()`
(connect immediately, without waiting for the backoff queue, but also without shaking a
live socket).

**The turn after a break is not lost.** On a disconnect `openSessionId` is remembered,
and on the next `Connected` the open chat is loaded in through `session/load`. Important
detail: only **after a break**, not on the first handshake, otherwise every app start
would re-request the session and show it all over again. The `ReplayStarted` /
`ReplayFinished` frames clear the transcript during loading so that duplicates do not
pile up on each other.

## 19. The icon in notifications: largeIcon and clearing old ones on a version change

The complaint "the logo wasn't changed everywhere, notifications still have the old
one" was checked against the artefact, and in the released APK the resources are
**new** (`aapt2 dump resources` over mipmap matched the sources, `roundIcon` is not
declared in the manifest, there are no old assets). So the source of the problem is
outside the APK, and there are three of them:

1. EMUI draws the **app** icon in the shade from the PackageManager/launcher cache, not
   from the notification.
2. An old notification from the previous build is still hanging in the shade with its
   own picture.
3. The debug build is a separate package (`app.goose.mobile.debug`) with its own icon,
   and the "old logo" comes from it.

What was done with what is under our control: (a) `largeIcon` is set **explicitly** from
`R.mipmap.ic_launcher` in both notifications — rendered into a bitmap of the system size
(`android.R.dimen.notification_large_icon_width`, with a fallback if the system returned
0) and rounded with `clipPath`, because on EMUI without an explicit large icon the
picture was taken from wherever it happened to be; the bitmap is cached so it is not
redrawn for every notification. (b) on a version change
(`VERSION_NAME + BUILD_CODE - GIT_SHA` in `Prefs.versionSeen`) **all** of the app's own
notifications are dismissed via `cancelAll()` — the shade is clean after an update, and
the old icon leaves it.

`cancelAll()` dismisses only this package's notifications; it does not touch anyone
else's.

### Correction in 1.2.0: largeIcon removed entirely

The next check on the phone produced the opposite complaint: "the logo in the
notifications is not the one added to the message itself, it has to be removed". We
sorted it out against the artefact:

- `largeIcon` was drawn from resources **on every notification**, that is, the shade
  always showed the new art — the "notification ↔ message logo" mismatch came not from a
  cache but from two places showing different graphics, which the user does not need at
  all.
- The **app** icon in the shade (the one to the left of the title) is taken by the system
  from PackageManager/the launcher cache. The APK check confirmed that everything there
  is new: `smallIcon` = the fresh vector (`res/…xml` after AGP name shortening),
  application icon = the fresh adaptive, round rasters of the new generation,
  `android:roundIcon` declared. `install -r` does not invalidate the icon cache — hence
  "it did not change".

The user's decision was taken literally: `setLargeIcon` was deleted from both
notifications together with the bitmap rendering, the bitmap cache, the size and rounding
constants, and all six imports that became redundant. In `NotificationHelper.kt` only
`smallIcon` (mandatory — without it the notification is not shown) and `cancelAll()` on a
version change remain. The kdoc of both methods carries a link to this section so that
"bring largeIcon back" does not look like an oversight.

What to do about the EMUI cache is described in
[install-emui15.md §7](install-emui15.md): a reboot or
uninstall+reinstall (all session state lives on the server, locally there is only the
address, the key and the settings — deleting is cheap).

## 20. Version at build time: git counts it, Makefile passes it

`versionCode` is no longer hardcoded (it used to be `1` forever). `versionCode` is the
number of commits in HEAD (`git rev-list --count HEAD`), `versionName` is the `VERSION`
variable from the Makefile, plus the short SHA in `BuildConfig.GIT_SHA`.

**Why a commit count and not a date.** `versionCode` must be monotonic and an integer:
Android refuses to update the app in place if the new APK's number is not greater. A
date (`20261222`) is formally monotonic, but with throttling of repeated builds it does
not grow; the commit count grows on its own and survives the move from `1` to
meaningful versions — an installed `1.0.0` (versionCode 1) updates to 4 without losing
data.

**Why the values arrive via `-P` from the Makefile instead of being read in
`build.gradle.kts`.** Gradle's configuration phase is cached: `buildSrc`/the config cache
and a plain daemon do not re-read what was computed once, so a `git rev-parse` directly
in `build.gradle.kts` would get stuck in the daemon cache and show an old SHA and an old
number on new commits. The `-PgooseVersion*` properties are an external input, and that
is always re-read. A side consequence: running `gradle :app:assembleRelease` directly
(bypassing the Makefile) gives `0.0.0`/`1` — this is deliberately visible on the settings
screen rather than hidden.

**`-dirty` in `BuildConfig` only, not in the file name.** An uncommitted tree is marked
honestly (`GIT_SHA = "d996f21-dirty"`), but the marker does not go into the artefact
name: otherwise the APK name would change on every edit and the link to the push would
die for no reason at all.

**The `BUILD_BASE` offset.** When the published history starts fresh (the public tree is
squashed into a single commit), the commit count resets, while `versionCode` has to stay
greater than what is already installed on the phones. The build number is therefore
`BUILD_BASE` (100) plus the commit count, which gives 101 on a history of one commit. The
offset is a Makefile variable, and it is raised only together with a history restart.

Example of a name: `goose-mobile-1.1.0-b4-d996f21-release.apk` — the build in which this
scheme was introduced keeps a SHA from the pre-publication history; the number grows by the
same formula after that (`1.2.0-b5-59c3b3a`, and on to whichever build is current).

## 21. What is left as it is

- The `buildConfig` deprecated warning (`android.defaults.buildfeatures.buildconfig=true`)
  — migrating now costs more than putting up with the warning.
- `Unchecked cast of 'AcpEvent!' to 'T'` in the tests (`AcpClientTest.kt:445`,
  `LiveGooseTest.kt:152`) — the test wrapper for waiting on an event.
- The Gradle warning `platform-tools package is not installed` — `adb` is not needed for
  the build.
- The backgrounds on `MaterialToolbar` are kept, although the linter calls it `Overdraw`:
  they cover the content while scrolling. On the root elements of the activities the
  backgrounds were removed (it is set by the theme via `windowBackground`).

## 22. Attachments: an image block for pictures, text as text

From 1.64.0 the server declares `promptCapabilities.image=true`, the client could only do
text. The implementation in 1.2.0: paperclip button → file picker → a chip above the
input field → it goes into the same `session/prompt`.

**Why an image block rather than "upload the file somewhere".** ACP does not transfer
files as a separate entity: the content goes as blocks in `session/prompt`. Goose accepts
`{"type":"image","mimeType":…,"data":base64}` — this was verified live, not from the
sources: `LiveGooseTest` starts a real `goose serve`, sends a red 4×4 square with the
question "what colour is this square?", gets `stopReason = END_TURN` and the answer "Red".
Until that moment "the transport is ready" was a guess.

**Why a text file travels inside a text block rather than a `resource`.**
`resource`/`embeddedContext` were never verified live, and a mistake in the block format
would bring down the whole turn — the user would see "the server fell over" instead of
the file. There is exactly one format with verified behaviour: text. So a file is
expanded into "📎 name (mime)" plus a fenced body (`composePromptText`), and the model
sees it exactly as if the user had pasted the contents by hand. The fence is chosen longer
than the longest run of `` ` `` in the body (`fenceFor`), otherwise a file containing a
markdown example would tear the block apart. When goose gets a confirmed resource block,
this becomes a one-line replacement — and only then.

**Binary non-images are rejected.** PDF, docx, apk, archives — `RejectReason.UNSUPPORTED`
with a clear reason. Turning the client into "attach anything, hopefully the model sorts
it out" is not on: the base64 of such a file would go into the turn and be eaten by the
model's context for no purpose whatsoever.

**Image compression.** `MAX_EDGE = 1280`, `MAX_IMAGE_BYTES = 1_200_000`. A phone photo at
4000×3000 in base64 is ~10 MB in the WebSocket body, and the model will downscale it
anyway. The pipeline: `inJustDecodeBounds` → `sampleSize` → decode → EXIF rotation → if
the PNG is small (≤900 KB) and has no alpha — keep PNG, otherwise a JPEG ladder
85→72→60→48→42. Alpha is filled with white, otherwise `JPEG_COMPRESS` throws "Can't write
to JPEG" on transparent images. The 1.2 MB cap is not a goose limit, it is ours: more
makes no sense, the quality is already at the edge.

**A limit of 4 files (`MAX_COUNT`).** Four images at 1.2 MB each is ~6.4 MB of base64 in a
single request. Beyond that begins a zone where the answer depends on the provider's
limit rather than on us, and nobody is going to untangle that from a phone.

**`equals`/`hashCode` of `Attachment` without `payload`.** DiffUtil pulls `equals` on
every frame of the transcript, and `payload` is a string of hundreds of kilobytes;
comparing it would put back into the transcript exactly the flickering we moved away from
in §15. At the same time the preparer puts the `id` into the object, so different files
will not collapse into one.

**The contents are held in memory as base64, not as a `uri`.** The grant that
`ACTION_OPEN_DOCUMENT` gives lives until the process is restarted. Holding the `uri` and
reading the file at send time means getting a `FileNotFoundException` after EMUI has
killed the process in the background. So the contents are prepared immediately on
selection, and the chip already shows the real size after compression.

**`OpenDocument("*/*")`, not PhotoPicker.** `PickVisualMedia`/PhotoPicker on EMUI 15
without GMS works unstably (either an empty list, or the selection never comes back), and
the MIME filter in `OpenDocument` hides files whose type the system does not know —
sources, logs, configs. We have time to reject what is excess ourselves, and with a
concrete reason, which the system filter will not give. No permissions were added to the
manifest at all: SAF hands out a temporary grant by itself.

**Thumbnails.** `Thumbnails` is an `LruCache` of 8 entries keyed by `id@size`.
A separate entry for full-screen viewing (edge 1600) is needed so that opening a large
image does not push the transcript thumbnails out of the cache, and vice versa.
Full-screen display is a `MaterialAlertDialog` with an `ImageView`; we are not adding a
new Activity for this: a manifest edit for a single dialog costs more than the dialog.
`ShapeableImageView` for the thumbnail rather than a plain `ImageView` with a rounded
background: the background rounds the plate, but the raster itself stays square.

**Feedback while reading is done by disabling the button, without a "Reading…" line.**
While the file is being read and compressed, `btnAttach` is inactive: that is both
protection against selecting twice and an honest indicator. A separate reading caption
would be a line nobody has time to read, and the linter rightly marked it as unused.

**What is known about the limits.** `session/load` replays history without the `data` of
image blocks, so after a restart your own pictures in the transcript are shown with a
`[image]` marker (details in
[acp-protocol.md](acp-protocol.md)). The `image` capability is deliberately not checked
in the UI: before the connection is established `capabilities` are empty, and a ban on
attachments would show on every cold start.

## 23. Model selection: a scalar in `value`, and why the previous test did not catch the bug

It worked like this: "Model" in the menu → dialog → the server answered with an error,
nothing changed in the UI. The cause lay in `:acp` — `setConfigOption` sent the value
wrapped:

```json
{"configId":"model","value":{"value":"gpt-6.2-sol"}}
```

goose describes the value as an `untagged enum SessionConfigOptionValue` and expects a
scalar. The response:

```json
{"code":-32602,"message":"Invalid params","data":{
  "error":"data did not match any variant of untagged enum SessionConfigOptionValue",
  "phase":"deserialization"}}
```

**The fix is flat.** `put("value", value)` — a string, or a `Boolean` when
`type == "boolean"`. With the same edit the wrapper started returning a
`List<ConfigOption>` from the server response instead of `Unit`: the UI needs the fresh
list, because the settings are cascaded (see
[§24](#24-the-provider-chip-and-the-honest-setting-value)).

**Why the tests missed this.** In `AcpClientTest` there was a test
`set mode and config option send the shapes goose expects` — it checked that the *frame*
was built: `method`, `sessionId`, the presence of the `value` key. Any value would have
passed as long as it was called `value`. The shape of the value itself was not asserted in
any test, and a live test on the settings appeared only together with the fix. The lesson
went into the test code: it now asserts the type as well —
`assertTrue(select["value"] !is JsonObject)`, plus a separate test that the nested form is
rejected with `-32602` and an explanation in `data.error`.

**Added to error handling.** `displayMessage()` reads `data.details`, then
`data.message`, and now also `data.error` — that is exactly where goose puts the
explanation on deserialization errors. Without this the user would see a bare "Invalid
params", which for a bug of the "model selection does not work" kind was the main source
of helplessness.

## 24. The provider chip and the honest setting value

On a live server the model chip opened a list with a single entry — "the choice does not
work" looked like a UI bug, but the bug was in the expectation. A measurement with the
probes script (goose 1.64.0, test stand on 3184): `provider` — 95 variants, `model` with
the current provider — 1, and with `aihubmix` — 140. Model selection lives higher up the
hierarchy: change the provider → the response carries a different list of models.

**That is why the composer has three chips: model, provider, mode** (these used to be
menu items). A menu does not work for this: 95 providers in a dropdown menu is not an
interface, it is a quest. `setSingleChoiceItems` with a checkmark on the current value is
the only readable option when there are dozens of entries.

**The server is entitled not to apply a setting and not to say so.** A provider without
keys is accepted without an error, but in the response `currentValue` stays the same:

```
provider: custom_strata -> goose, confirmed=custom_strata
```

**So optimistic tinting is forbidden.** The first thing written was "the user chose it, so
show the choice and the server will catch up". After the measurement this was thrown out:
`chooseConfigOption` returns a `Result<String?>` with the value confirmed by the server,
`mergeConfigOptions` takes `currentValue` from the response rather than from the request,
and on a mismatch the UI says "The server kept the previous value: … is not available
here". Showing a provider that does not exist means sending the next turn into nowhere.

**A single model variant is not "the server offers no choice".** For one variant the chip
suggests changing the provider (`model_single_hint`), otherwise it looks as if exactly the
thing that was just fixed has broken.

## 25. The composer as one card, and a send that becomes a stop

The screen consisted of a `TextInputLayout` with a hint, a row of metadata and a row of
buttons under it: two lines of usable space for input, and half the screen went on trim.
The request was "like in the screenshot": field on top, and inside the same rounded card —
the setting chips on the left and two round buttons on the right.

**The `bg_composer` card instead of `TextInputLayout`.** One `shape` (`surface`, `outline`
border, 22dp radius) over the whole block, on top of it a plain `EditText` with a
transparent background, `gravity=top|start`, `minLines=1`, `maxLines=8`.
`TextInputEditText` outside `TextInputLayout` did not work: it is designed for a
layout wrapper and without one behaves like an EditText with extra padding, and a
floating hint in a field that already has chips only gets in the way.
`imeOptions=actionSend|flagNoExtractUi` — sending from the keyboard and a ban on the
full-screen input mode, which on EMUI ate the entire screen. The field is marked
`importantForAutofill="no"`: autofill has nothing to take from a chat field, and without
the refusal EMUI shoves a "choose a saved item" panel right on top of the input — which is
also the only lint complaint the new layout brought (`Autofill: Missing autofillHints`,
the old `TextInputLayout` took the hint on itself).

**`metaRow` now empties and hides.** The row with the model and the tokens moved out:
model/provider/mode live as chips, only the usage tokens remain in `metaRow`, and if there
is nothing to say the row is `GONE`, not empty height.

**The setting chips are `Chip.Goose.Action` on top of `Widget.Material3.Chip.Suggestion`:**
transparent background, thin border, `primary` for text and icon, `chipMinHeight` 32dp,
and necessarily `android:checkable=false` — the chips open a dialog, they do not toggle.
The attribute is named exactly `android:checkable`; the unprefixed variant breaks resource
linking with the error `style attribute 'attr/checkable' not found` (verified against
`values.xml` from material-1.12.0.aar). The chip row sits in a `HorizontalScrollView`,
because goose's mode choices sometimes come with Russian labels, and on a narrow screen
the third chip must not push the buttons off the edge.

**One button instead of button+button.** `btnSend` is the only one, and it is also the
stop: the handler looks at `turnRunning`, icon `ic_send` ↔ `ic_stop_filled`,
`contentDescription` `send` ↔ `stop`, `backgroundTint` `primary` ↔ `danger`. This cannot
be done with a second invisible button: the touch area shifts, and TalkBack keeps two
buttons in its list, one of which is always a lie.

**Recolouring only on a state change.** Material rebuilds the button background on every
`setBackgroundTintList`, and a naive `renderBusy`, driven by transcript events, made the
circle jitter right in the middle of generation — the same screen-jitter bug that was
worked through in 1.1.0. Hence `if (running != turnRunning)` around all three edits.

**The button does not go dark during a turn.** `isEnabled` stays `true`: the stop must be
reachable, while a repeated send is cut off by the guard in `send()` and by the
`turn_in_progress` `Snackbar` for keyboard sends. The server would not accept a second
`session/prompt` in one turn anyway.

**Our own colours, not the screenshot's.** In the reference the buttons are blue; here it
is `primary` (amber in the dark theme, terracotta in the light one) and `danger` for the
stop. A copy of someone else's palette next to the MTS logo looks like someone else's app,
and the colour changes nothing about what the buttons mean.

**The "Model" and "Mode" menu items are deleted.** They became chips; keeping them would
mean two entrances into one dialog and two places where the UI can drift from the server.
Only "Reconnect" remains in `menu_chat.xml`.

## 26. The toolchain outside the project tree, and why `make` suddenly stopped running

`make live` failed with `gradle: not found` on a project that had not changed. The cause
turned out to live outside the repository: the toolchain is not part of the project, it
gets downloaded onto the machine, and half of the "working environment" is a pile of
extras that a fresh copy does not have.

**About the ephemerality of the home directory.** A CI runner, a clean VM or a container
that gets re-created all preserve the home directory selectively: some directories survive
the re-creation, some do not. Gradle sat in `~/tools` and disappeared. Then it emerged that
`platforms/android-34` and `build-tools/34.0.0` were gone with it: the 34 platform had once
been downloaded on top by `sdkmanager` into a system SDK directory, which is not persistent
either. Conclusion: "the machine where everything is already set up" is not a given — its
state has to be reproducible with one command.

**Where to put Gradle.** In a directory under `~/.local/share`, which is the conventional
place for non-removable tools and survives a re-creation more often than a folder picked at
random under home. `tools/setup-android-sdk.sh` treats it as the default path and moves an
already downloaded `~/tools/gradle-8.9` there, so that 130 MB is not pulled a second time;
the address is overridden with `GRADLE_HOME`. The Gradle cache (`GRADLE_USER_HOME`) is kept
in the same place.

**Why recovery is a script in the project, not an edit of the environment.** The build
environment may not belong to you, and adding a platform to it for the sake of one project
is not the project's call. The script in the repository is idempotent and brings up what is
missing in a couple of minutes; `make sdk` is the recovery point itself. If a platform is
needed permanently, one asks whoever owns the environment rather than rewriting the recovery
spell in every README.

**Why the `Makefile` searches instead of using one path.** There used to be a line
`GRADLE ?= $(HOME)/tools/gradle-8.9/bin/gradle`. Now it is a list: the persistent tools
directory → the historical `~/tools` → `gradle` from PATH, with overrides through
`GRADLE_VERSION`/`GRADLE_HOME`. The system `gradle` in PATH is 9.x, and AGP 8.5.2 is not
compatible with nine, so PATH comes last in the list and only under the supervision of the
check.

**A separate `tools-check` target instead of working quietly.** It stands before `test`,
`live`, `lint`, `apk`, `release` and says in plain words: no gradle — here is how to bring
it up; gradle from PATH with major version 9 — 8.x is needed; no `aapt2` — release will
come out without zipalign and signature verification (this is a warning, not an error: the
signature is checked separately afterwards, and on a machine without build-tools the build
is still needed). We check the gradle version only when the PATH variant was taken:
`gradle --version` is a JVM start, and doing it for every target because of a fixed path
whose version is already known means paying two seconds for information that is no longer
new.

## 27. The chat name in the header: why there was a date in it and where the name actually comes from

**The header of the open chat did not show a date, it showed a `sessionId`.** In goose
a session identifier looks like `20260101_1` — a date plus a sequence number within the
day. The header was built as `sessionId.take(8)`, that is, it honestly displayed the
first eight characters of the identifier, and the user saw "20260101". The bug was not in
the formatting but in the fact that there was no name there at all.

**What the protocol probe showed.** We ran the chain `initialize` → `session/new` →
`session/prompt` → `session/list` → `session/load` and printed every field of every
response:

| Method | Is there a `title` | What the response contains |
|---|---|---|
| `session/new` | no | `_meta`, `configOptions`, `modes`, `sessionId` |
| `session/load` | no | `_meta`, `configOptions`, `modes` |
| `session/list` | **yes** | `sessionId`, `cwd`, `title`, `updatedAt`, `_meta` |
| `session_info_update` | **it happens** | a notification from the server, contents not guaranteed |

In the `_meta` of `new` and `load` sit `extensionResults` — the results of extension
initialization (`computercontroller` and further on) — they have nothing to do with the
chat name. In other words, the history load we already perform when entering a chat
cannot share the name in principle.

`session/list` always has the name, and the useful company sits there with it:
`messageCount`, `createdAt`, `lastMessageAt`, `userSetName`, `providerId`,
`modelId`. An example from a live run: `{"sessionId": "20260101_10", "title":
"Two plus two", "updatedAt": "2026-01-01T14:34:58+00:00", …}` — the list on the
"Sessions" screen is built from exactly there, which is why the name was already visible
there. The difference between the two screens was the whole substance of the complaint:
the list knows the name, the open chat does not.

**The `session_info_update` notification is a best-effort channel, and this is where we
tripped over it.** Runs differed. In one, `goose` sent a `session_info_update` with a
finished `title` right in the middle of a turn, and it looked like that would be enough.
In the control run on 23.12 the same notification arrived empty — inside only
`_meta.goose.activeRunId: null`, while `session/list` by that moment already contained
"Two plus two". Conclusion: the notification hands over the name when it feels like it,
and you cannot build the only road on top of it. Hence `fetchTitle()` — after a
successful turn, if the name still has not arrived, we pull `session/list` once and take
the `title` from there.

**How it is assembled in code.** Three places, and all three work on top of a cache that
already exists:

1. `openSession()`, before `session/load`, checks whether the name is present in the
   session metadata and in the `session/list` cache; if it is not, and the server can
   list (`canList`) — the list is pulled once, right here. The name lands in the header
   together with the history, not a second after entering.
2. `adoptTitle()` takes `title`/`updatedAt` from the list cache **only if there is no
   name of its own** — a live name from the notification outranks the cache, and
   overwriting it with the list is not allowed.
3. `Update.Info` (that same notification) still updates the name live whenever the
   server deigns to send it.

`requireClient()` before `loadSession` is called again rather than reusing the same
object as before the listing: between the `canList` check and the load there is a
suspending point, and during that time the transport could have reconnected.

**What was rejected.**
- *Showing `sessionId` as the fallback.* An identifier in the header is broadcasting
  protocol problems into the interface. The fallback is a neutral "New chat"
  (`chat_untitled`) — honest, and it does not ask the user to decrypt anything.
- *Keeping our own chat names in `prefs`.* Divergence from the server is inevitable:
  goose has `userSetName`, renaming lives on the server and is visible to other clients.
  Two names for one chat are worse than a temporary "New chat".
- *Listing `session/list` on every open.* An extra roundtrip on every chat entry for a
  field that in 99 % of cases already sits in the `metas` cache. We pull the list only
  when the name is genuinely missing.
- *Inventing a name from the user's first message.* It would agree with the title goose
  generates itself — and disagree at the very first `Update.Info`.

## 28. The "down" button: a one-screen threshold, the RecyclerView estimate, and why the recount is not only on scroll

**The threshold is phrased in the user's own words: "more than one screen above its
end".** The formula is `computeVerticalScrollRange() - extent - offset > extent`, where
`extent = computeVerticalScrollExtent()` (how much of the transcript is visible). That is,
the button appears when there is more left to scroll below the bottom edge of the screen
than a screen itself. That is exactly the boundary where "read to the end with a gesture"
ends: with half a screen left over there is no button, with one and a half there is.

**Why not "the last message is not visible".** That threshold would give a button that
hovers during any reading of history: the last message is above average, its edge slips
half a line off screen — and the button has already slid out. Separately important,
`isFollowing()` (auto-scroll following the stream) stayed soft, `last >= itemCount - 2`:
auto-scroll should forgive small things and not fall off over one pixel. The button
answers a different question — "is it far to the end" — and two criteria must not be
mixed in one predicate: either we start yanking the transcript around, or we get a button
that shows up at the wrong moment.

**The RecyclerView estimate must not be treated as the only one.** On
`LinearLayoutManager`, `computeVerticalScrollRange()` is an estimate based on the average
item size, and our transcript is varied: a three-line user message, a two-screen
assistant card, a system line. On such a mix the estimate is wrong, and the error is not
"by a couple of lines" but on the order of a screen. That is why the exact check of the
actual end comes first: if the last element is visible and its `bottom` is no lower than
`height - paddingBottom` within a 4 dp slack (`SCROLL_EDGE_SLACK_DP`), the end has been
reached — no button, no matter what the estimate computed. Without this check the button
would keep hanging over empty space at the very end of a long chat.

**Recounting not only on scroll — the second biggest trap.** New content lengthens the
transcript **with no scroll events at all**: `onScrolled` does not arrive when the list
has grown under the user's feet while they stand still. Which means a chat being appended
to by streaming would have stayed without a button until the first gesture. The recount
was placed in three spots: `onScrolled` (the button must ride right behind the gesture,
not after it stops), `SCROLL_STATE_IDLE` (the end of a fling, when `onScrolled` has
already fired ten times and the position may still have drifted) and inside
`adapter.submitList(items) { … post { … } }` (after the new content has been applied).

**`show()`/`hide()` and the local bool.** Material's appearance/disappearance animation
comes from those two calls; there is no need to write your own `alpha`/`scale`. But we
keep the state in a separate field `scrollDownVisible` instead of reading `visibility`:
during the animation `visibility` has not been updated yet, and a naive "it is shown not
the way it should be" check would duplicate the call and restart the animation on every
`onScrolled`. Hence the early `return` when the states match.

**A 44 dp fab with a 48 touch target.** `Widget.Material3.FloatingActionButton.Surface`
+ `fabCustomSize=44dp` + `maxImageSize=22dp` + `ensureMinTouchTargetSize=true`:
visually the button is compact and does not eat into the transcript, while the system
requirement for the touch area is met. `elevation=4dp` — so that it reads above the
cards, `hoveredFocusedTranslationZ=0` — there is no hovering on a phone.

**`tint` is set by the style, not inside the vector.** `FloatingActionButton` colors
`src` with its own `tint` attribute, and it overrides `android:tint` in the icon XML —
the icon would have come out white on white. In `ic_arrow_down.xml` the `tint` is left
just in case the icon is used outside a FAB, but it is the style that actually works.

**A background color of its own for the night theme (`fab_scroll_bg`).** The night
`surface` (`#161B22`) differs from the night transcript background (`#0D1117`) by units in
the channels — the button would have dissolved, and a shadow on a dark background does
not save it. For the fab we took `surface_alt` (`#1F262E`); by day that is still
`surface`. `rippleColor` is deliberately left alone here: with `surface_alt` the night
ripple would have matched the button background and become invisible — the themed one stays.

**What was rejected.**
- *Adding `paddingBottom` to the transcript for the fab.* The button appears and
  disappears — the transcript jumps with its content at exactly the moment the user is
  reading. The price is not justified: the fab covers literally a quarter of a line in
  the corner.
- *An "N new" badge instead of the arrow.* The server does not hand out read markers
  (`session/list` gives `messageCount`, but not "where you stopped"), so the counter
  would have to be kept locally and lie when you enter from another client.
- *A permanently visible button.* An appearing one was asked for; a fab hanging in the
  corner over the last message gets in the way of reading exactly where the text most
  often ends.

## 29. The chat opens on the last message: why auto-scrolling was not enough and what replaced it

**Symptom.** You enter a chat — the transcript is sitting in the middle or at the
beginning, and you have to scroll down to the last message. At the same time, while
streaming, the transcript followed the answer. That is, a scrolling mechanism existed but
did not fire on open.

**History does not arrive as a single list.** `session/load` returns the conversation as
an echo of `ReplayStarted`/`ReplayFinished` frames: at the start of the replay the
transcript is **cleared**, then every `session/update` appends to it and calls
`publish()`, at the finish — once more. Which means during the open `transcriptFlow`
emits not one value but batches: 0 → 3 → 19 → 40 → … The delay between redraws is the
`RENDER_MIN_MS` (90 ms) throttling — it appeared so that streaming would look even (§15).

**Why the predicate alone was not enough.** Auto-scrolling was solved geometrically:
`isFollowing()` compares `findLastVisibleItemPosition()` with `adapter.itemCount`.
The trouble is that these two quantities update at different moments. `itemCount` becomes
new the second `AsyncListDiffer` applies the diff on the main thread, while
`findLastVisibleItemPosition()` describes **the last layout that actually happened** —
that one comes later, on the next frame. While frames are short, a one-frame difference
can be ignored. On opening a long chat you cannot: a diff over several hundred elements
plus measuring several hundred `TextView`s — the frames are exactly those tens of
milliseconds, and the flushes come every 90 ms. In the end the check turned into "item
299 is visible out of 400" — not at the end, so no scroll. The transcript stayed where
the first batch had landed, that is, at the beginning of the chat, and the following
batches could no longer shift it: each next check was even more wrong.

**The second source — `stackFromEnd`.** It packs content from the bottom up, but it is
anchored to the zero element: if nobody asks the transcript to sit at the end, what you
see is the **beginning** of the conversation, packed up from the bottom edge. Hence the
feeling of "it opened in the wrong place".

**The solution is an intention, not geometry.** A state `stickToBottom` was introduced:
"the user has not touched the transcript yet, so it has to be held at the end". In
`flushPendingItems` auto-scrolling is now `stickToBottom || isFollowing()`: the geometry
stayed as a safety net for the case where the user came back to the end on their own and
wants to keep reading the answer, and on open the intention decides. The flag is true on
every entry into a chat and holds until a gesture clears it.

**Only `SCROLL_STATE_DRAGGING`/`SCROLL_STATE_SETTLING` clear the flag.** This is the key
part: a finger emits them. Programmatic `scrollToPosition` and `scrollBy` do not change
the scroll state — they produce `onScrolled`, but the state stays `SCROLL_STATE_IDLE`.
Which means by these two states we catch exactly the user's first touch and do not drop
the sticking on our own scrolls. Two places raise the flag back up: tapping the "down"
arrow, and sending a message — in both cases a person plainly wants to see the end.

**Finishing the edge at pre-draw.** `scrollToPosition` is a request that is fulfilled on
the next layout, while `View.post {}` runs **before** it (the post goes into the main
thread's queue, and the layout arrives a frame later). So checking the edge inside
`post {}` means checking a stale layout. For this a one-shot `OnPreDrawListener` is
installed: pre-draw happens immediately after measure/layout, so by that moment the item
heights are real. Then two cases: the last element is not in the layout yet (the batch
was large, layout did not get all the way to the end) — we ask the transcript once more
and check on the next frame; the element is there and overhangs the bottom edge — we pull
it in with `scrollBy` by exactly the size of the overhang (a message can be taller than
the screen, and there is nowhere to scroll past the last element). The number of repeats
is capped at `MAX_EDGE_PASSES = 3`: three frames is about a quarter of a second, beyond
that persistence would look like twitching, and the transcript would reach the end on the
next update anyway.

**We remove the listener from the current `ViewTreeObserver`, not from the one we
attached it to.** Before the view is attached to a window the observer is "floating", and
on attachment it dies after being merged into the real one. Removing from a dead object
is a silent no-op, and the listener would have stayed in the real tree forever: one
callback on every window draw for the whole life of the activity. Hence `removeEdgeListener`,
which takes `chatList.viewTreeObserver` afresh every time. There is always exactly one
listener (`dropEdgeCheck()` before installing), otherwise a batch of stale checks would
pile up during streaming.

**The "down" arrow must not blink while the edge is being finished.** As long as
`stickToBottom` is set and the edge check has not finished (`edgeCheck != null`), the
button is not shown: the user has not moved away from the end, and on history batches the
button would slide out and retreat every 90 ms. Once the check completes, the ordinary
one-screen rule (§28) is computed — that is, if we still did not manage to reach the end,
the arrow stays on screen and the user has a way down.

**The intention survives activity recreation.** A new entry into a chat
(`savedInstanceState == null`) — always at the end. A screen rotation or a restoration by
the system — a continuation of the same viewing session: whoever went off to read history
does not need to jump to the end after a rotation, which is why the flag goes into
`onSaveInstanceState`.

**What was rejected.**
- *Scrolling once on the first non-empty list.* Exactly the bug we are fixing: the next
  batch of history would arrive lower down, and there would be no scroll anymore.
- *`smoothScrollToPosition`.* Smooth scrolling emits `SCROLL_STATE_SETTLING`, that is, it
  would clear the sticking by itself; plus a brand-new animation on every streaming
  frame, and the transcript was throttled precisely for a calm screen.
- *`scrollBy(0, Int.MAX_VALUE)` as a "guaranteed" end.* That is an overshoot across every
  intermediate element in a single step, relying on the `computeVerticalScrollRange()`
  estimate and on LayoutManager clamping; on a varied transcript it is no more accurate
  than the edge check, and the overflow risk in the scroll arithmetic is unneeded.
- *Remembering the "last position" in `prefs`.* Item identifiers are recreated on every
  replay (after `Transcript.clear()`), so there is nothing to match a saved position
  against in the new content.
- *Turning off throttling during the load.* What would arrive is precisely the jerkiness
  that `RENDER_MIN_MS` appeared to prevent; the problem was not in the frequency but in a
  false predicate.

**Check.** `:app` compiles, `make test` — 60 tests, 0 failures, 6 skipped (the live
ones; `:acp` untouched), `make lint` — clean. The transcript behavior lives in
`RecyclerView`, and the project has no UI-level test harness (`Robolectric`), so the main
control is a checklist on a phone (`roadmap.md`): open a long chat, a short one, a chat
with an answer taller than the screen, go off to read history and make sure streaming no
longer drags you to the end, and that after the process is killed the chat opens at the
bottom again.

## 30. Reasoning — one card per request, collapsed by default

**Symptom.** For one request there are several cards, and on a turn with tools a good
ten — "Reasoning" cards of two or three words each, scattered between pieces of the
answer. Reading them in order is impossible: every one breaks off in the middle of a sentence,
and tools stand between them. On top of that the transcript twitched: new cards appeared
under a finger where the person was reading.

**Why it turned out this way.** Goose sends `agent_thought_chunk` not as one message but
in fragments around each step: thought → text → tool → thought again. In `Transcript`
there was a pointer `openThought` per thought, and it closed at the very first boundary —
on `agent_message_chunk`, `tool_call`, `plan`. For answer text this behavior is correct:
if a tool got between the pieces, they really are different messages. For thoughts it is
not: a reasoning is not a message, it is a commentary on **one turn**, and chopping it up
along transport boundaries is pointless.

**The turn boundary is the user's message.** The live path is simple: `addUserText()`
calls `startTurn()`, and the next thought fragment opens a new card. The replay is the
sneaky one: `session/load` arrives all at once, and `TurnEnded` never reaches the
transcript — it comes as a separate `AcpEvent` and is spent in `finishStreaming()`. That
is why, on a replay, the boundary is placed by the first `user_message_chunk` after a
closed `openUser`. Had the boundary been placed only in `addUserText()`, then when opening
history the thoughts of **every** request in the chat would have fused into one card — an
error that mirrors the original one and shows itself not at once but only after re-entering
the chat.

**Fragments are separated by a paragraph, not glued flush.** `interruptThought()` raises a
flag "something got into the transcript after the thought", and before the next fragment a
`\n\n` separator is inserted. Without it "let me think about X" + "and now Y" would have
become "let me think about Xand now Y". The flag is cleared after the write, so adjacent
fragments within the same batch are glued as they are.

**What is not a boundary.** System lines (`addNotice`), errors, cancellation and
`finishStreaming()`: a reconnect happens in the middle of a request, and that request's
reasoning must stay in its own card rather than start a second one. Because of this
`finishStreaming()` switches off the blinking cursor but leaves `turnThought` alone — the
single reset is done by `startTurn()`.

**"Collapse" means remove, not truncate.** Earlier the collapsed look was done through
`maxLines = 6`: six lines still occupied space in the transcript, the middle of the
thought was visible, and the button — the entire root layout, which also conflicted with
text selection. Now `thoughtText` goes to `View.GONE`, and the card header holds
`thoughtToggle` labeled "Expand ▾" / "Collapse ▴". The handler hangs on both the button
and the header as a whole: hitting 13sp text on a narrow screen is hard, and next to the
button there is nothing else worth tapping anyway. The `expanded` state defaulted to
`false` in `ChatItem` before as well, but it barely worked — precisely because a collapsed
card still showed six lines.

**The ellipsis on the card is about right now, not about generally.** While the block is
still growing, the label reads "Reasoning…"; `interruptThought()` removes it as soon as
something else has got into the transcript after the thought, and the next fragment brings
it back. The signal has to be honest, because tools are hidden by default
(`showTools = false`, §14): a collapsed reasoning card is the only visible sign that the
goose is alive, and an ellipsis hanging there while a tool is running would lie just as
badly as lying about "connection lost".

**Collapsed text is not re-laid out.** While the card is collapsed, `item.text` is not
written into the `TextView`: a field with `textIsSelectable` is re-laid out in its
entirety, and during streaming that would have happened several times a second — the same
extra layouts that made the transcript twitch (§15). On expanding, `bind` is called again
(`expanded` is part of `equals ChatItem`, and `DiffUtil` compares elements in full), and
the text appears.

**What was rejected.**
- *Gluing only adjacent fragments* (separate by `thoughtGap`, but close the card at a tool
  boundary). That is exactly the bug we are fixing: between two thoughts there is almost
  always a tool.
- *One card for the whole session.* Thoughts from different requests would mix, and on a
  replay this would be obvious immediately: one block for ten questions.
- *An "expand by default" switch in settings.* A fourth switch for a habit that takes one
  tap to acquire; the "expanded" state is already remembered per specific card and
  survives the fragments of the same turn.
- *`maxLines` instead of `visibility`.* A six-line stub is not a collapsed block, it is a
  spoiler.
- *Remembering `expanded` in `prefs`.* Item identifiers are recreated on every replay
  after `Transcript.clear()`, so there is nothing to match a saved flag against in the new
  content.

**Check.** The splitting rules are covered by the first unit tests in `:app`
(`TranscriptTest`, 9 of them): fragments around a tool land in one card, adjacent
fragments glue without a separator, a new fragment does not collapse an expanded one, a
user message starts a new block, a system line does not break a block, on a history replay
the cards stay on their own requests, the end of a turn switches off the cursor, an empty
chunk does not create a card, and while a tool runs the ellipsis goes away. No emulator is
needed for this: `Transcript` is plain JVM, neither `ChatItem` nor `Attachment` touch
Android, so neither Robolectric nor a running server is required. `make test` now runs
both modules (`:acp` and `:app:testDebugUnitTest`) — earlier the `:app` tests had to be
remembered by hand. `make lint` — clean. The behavior of the card itself (the button,
GONE/VISIBLE) lives in `RecyclerView`, and there is no UI harness in the project — that
part goes to a phone, checklist in `roadmap.md`.
## 31. Chat working directory: where the paths in the list come from and why changing it is an unstable method

**Task.** The path the goose works in was visible only in settings — that is, before the
chat. An open chat is handed its directory once (`cwd` in `session/new`), and to move it
to another project you had to go to the server. What we want is a chip next to the model
picker: show where the chat is right now, and move it to wherever the user is looking.

**What the protocol does not have.** Not a single way to look at the server's filesystem.
ACP has no directory method; `_goose/unstable/tools/list` returns the agent's tools
(46 KB of JSON), not the contents of folders. The only legitimate source of real paths is
the ones the server itself named: `working_dir` in `session/list` records and `cwd` in
`_goose/unstable/session/info`.

The decision was made for exactly this reason: **the picker dialog is built from the
directories of real chats**, not from walking the tree. Making someone else's machine run
a command (`ls`) just so we have something to show in a list means executing code on the
server from the client, and that is precisely what the project has forbidden itself from
the very beginning: the client executes nothing itself. On top of that, the "down the
tree" route also requires read permission, reaction to symlinks, and dozens of round-trips
for a single dialog.

That is why the dialog contains: the chat's current directory, the default path from
settings, the recent ones, and all unique directories from `session/list` in order of
freshness — plus an "Other path…" entry with manual input. Manual input covers the case
where "a new project appeared on the server before the first chat ran in it", which
cannot be in the list.

**The change applies to the live session, not just to future chats.**
`_goose/unstable/session/working-dir/update` with `{sessionId, workingDir}` applies
instantly: the server changes the directory of the open session, without recreating it and
without a repeated `session/load` (checked on my own live session — the cwd in goose's
context followed it right away). The cheap alternative of "only change the setting for new
chats" did not solve the task: the conversation that needs moving is the current one, not
the next.

`unstable` in the name is honesty, not concealment: the method exists, it works, but
`capabilities` on goose is an empty object (`{}` on 1.64.0), so support cannot be known in
advance. Hence the behaviour: `-32601 METHOD_NOT_FOUND` is not an "unknown error" but an
explicable case of "this server cannot do it", for which a single useful action is offered
— start a new chat in that folder. The `WorkdirUnsupported` type instead of comparing
message text: tying code to a translation string would have meant getting a different
logic branch when the locale changes.

**The server settles the errors, the client does not guess.** A nonexistent directory —
`-32602 Invalid params` with `data: "invalid directory path"`, and `session/new` with a
wrong `cwd` answers exactly the same way. That is why `explainDirError()` is one function
for both paths, and the client checks locally only what it can check without assumptions:
a non-empty and absolute path (`Workdirs.isAbsolute`, the windows variant `C:\…` too).
Not doing this means sending `stat` through the server just for a hint and still getting a
race.

**We set the new value only after a successful response.** The chat, the feed and the chip
must all show what actually exists: on a refusal the chip stays at the previous path,
otherwise it would be lying about a directory in which nothing was really happening.

**Small things that are worth a paragraph of their own.**
- `Workdirs.normalize` — because `/home/user/projects/goose-app` and
  `/home/user/projects/goose-app/` are different strings for `==` but one directory for
  the filesystem. Without normalization the chip would show a "change" that never happened,
  and the comparison against the server's response would break on the trailing slash.
  `prefs.workdir` is stored normalized as well.
- Short name in the chip (`/home/user/projects/goose-app` → `goose-app`), full path in the
  tooltip: an absolute path would push the neighbouring chips out of the visible part, and
  the row is horizontal. The root stays `/`, not an empty string: an empty label next to
  the icon reads as a broken chip.
- The chip goes **first from the left**. The folder name explains what this chat is about
  better than any other label in the row, and the left edge of the row is visible without
  scrolling.
- Changing is forbidden during a turn (`turn_in_progress`): otherwise the tools would have
  moved to another directory in the middle of the work, and the user would have learned
  about it from the result rather than beforehand.
- A service line `workdir_notice` goes into the feed — through the same `notice()` as the
  other system markers. A path change changes the agent's behaviour, and this should be
  visible in the chat history: a week later there would be no answer to "why was it looking
  for files in the wrong place".
- `openSession` takes cwd from the `session/list` cache, if that is missing it pulls
  `session/info`, and only then falls back to `prefs.workdir`. The order matters: loading
  chat history with a foreign directory means continuing a conversation somewhere other
  than where it started. The probe is wrapped in `runCatching`: an old server does not have
  it, and that must not stop you from opening the chat.
- Recent directories (`prefs.recentDirs`, eight, separator — newline): a path name never
  contains a newline, while `:` and `,` occur in both unix and windows names.

**What was rejected.**
- *Directory listing through the `shell` tool or a separate endpoint.* See above: the
  client executes nothing on the server.
- *Only a "working directory" setting, without changing the open chat.* Does not solve the
  task that was set.
- *Silently rewriting `prefs.workdir` on every change of a chat's cwd.* The user may have
  opened a chat of a project that lives somewhere other than the rest; replacing its
  default setting unasked means sending new chats to a random folder a week later. That is
  why "And for new chats" is an action in the Snackbar, not a side effect.
- *Automatic `session/load` after a path change.* The server applies it itself, the
  transcript on the phone does not depend on the directory; reloading history would have
  cost a lost reading position.
- *A separate screen for entering the path.* One field — it lives in the dialog.
- *Textual comparison of error messages* for the "old server" branch — see the note on
  `WorkdirUnsupported`.

**Check.** `WorkdirsTest` — 9 tests of pure JVM (normalization of trailing separators and
of `///` to root, short name for unix and windows, comparison with the server's response
without a false "changed", absoluteness, the current folder first and without duplicates,
freshness order not re-sorted, empty paths excluded, limit at 40 sessions, one project
with nine chats = one row). `:app` — 18 tests, `:acp` — 60, `make lint` — zero problems,
locale parity 132/132. The protocol part is confirmed by a live run against goose 1.64.0:
the `{sessionId,
workingDir}` shape, an empty `{}` in the response, `-32602` on an invalid path, `-32601`
on an unknown method. The measurements changed the directory of a **test** session (created
→ measured → deleted); touching your own live session for this is the way you can easily
leave yourself working in `/tmp`, and at the same time it is the only one that confirms:
the server applies the change instantly.


## 32. The PNG icon was fully transparent: 0..1 masks instead of a 0..255 byte

**Symptom.** `logo-preview.png`, handed out so one could see the icon without
installing anything, turned out to be a blank picture: over the alpha channel the
minimum is 0 and the maximum is 1, opaque pixels — zero out of 589,824.

**Cause.** `tools/make_icons.py` writes PNG with `save(rgb, alpha, ...)`, while
the `rounded_mask` and `circle_mask` functions return a **coverage fraction** of
0..1 (1 inside, 0 outside, anti-aliasing on the edge). In `save` that value went
straight into the alpha channel, where a byte 0..255 is expected — so what landed
on disk was an icon with `alpha=1`, that is 99.6% transparent.

**Why it did not surface at once.** On API 26 and up the launcher takes the
adaptive icon from `mipmap-anydpi-v26/ic_launcher.xml` and reads the
`ic_launcher_background` and `ic_launcher_foreground` vectors directly, skipping
the raster — on a phone with EMUI 15 the icon was always the real one. Such PNGs
get lost wherever the file itself is read: launchers on API 24-25 (the app's
`minSdk` is 24), a store listing, any image viewer, and the preview built with
`--preview`.

**What was done.** `save` accepts alpha either as a fraction or as a byte
(rescaled by the array maximum) and reads the file back after writing it: if less
than a percent of pixels are opaque, the build fails. An empty PNG no longer
passes as a result. After the rebuild `ic_launcher.png` has 97% opaque pixels and
`ic_launcher_round.png` 78% — exactly what the circular mask leaves.

**What did not change.** The vectors themselves: the goose and the background in
`res/drawable/` are the same. Only the raster `mipmap-*` changed, and only
because until now they were empty.

**Follow-up.** The logo became part of the repository: `assets/logo/` holds PNG
versions of it, and `make icons` renders them from the same vectors as the
launcher icon (`make_icons.py --logo`). A picture for a site or a README is
therefore drawn from the vector, not exported by hand, and the mark on a
transparent background drops the `glow` layer for the same reason the tile
keeps it. The scale rule the renderer follows — the artwork is sized by its own
bounding box to about 82% of the tile — is described in the header of
`tools/make_icons.py`.


## 33. A Collapse button at the bottom of the expanded reasoning block

**Request.** "Add a collapse button at the bottom right of the reasoning block,
in its expanded state."

**Why a separate record and not a line in §30.** §30 decided how many cards one
request gets and what state they start in. This is a different question: where
the control lives once a card has been opened. A goose turn of reasoning is not
two lines — a request that touches tools runs to dozens of them, an expanded
card covers several screens, and the only button had stayed in the header, which
is out of view precisely at the moment a person has finished reading.

**What was done.** Below `thoughtText` in `item_thought.xml` there is now a row
`thoughtFooter` holding the `thoughtCollapse` button:

- `gravity="end"` — pushed to the right edge;
- visible only while expanded: `bind` sets `VISIBLE`/`GONE` from
  `item.expanded`. In a collapsed card the row would add 44dp of height for
  nothing, and collapsed cards are the majority of the feed;
- tapping it calls exactly the same `onToggleDetails(item)` as tapping the
  header. The state lives in `Transcript` (`toggleExpanded`), not in the
  ViewHolder, so the header and the bottom cannot physically disagree;
- its label is static — `collapse_thought`. It never takes the
  `expand_thought` string: in the collapsed state it is not visible, and
  "Expand" at the bottom of a collapsed card would read as a promise to open
  the wrong block.

**What did not become tappable.** Unlike the header, the parent row and the
text get no handler: `thoughtText` is selectable (`textIsSelectable`), and a
near-miss on the button would have cost the selection — and selecting reasoning
text here is exactly how a path or a command gets copied. Hence
`minWidth=108dp` and `minHeight=44dp` around 13sp text, with the ripple
`?attr/selectableItemBackgroundBorderless`: this is a button, not a caption, and
captions are what fingers miss.

**Test.** `TranscriptTest` gained a mirror of the earlier test — "a manually
collapsed card is not reopened by a new chunk": expand, collapse, then a new
`agent_thought_chunk` and the end of the turn arrive, and the card must stay
collapsed. Without that condition the button at the bottom would be decoration:
the next piece of thought would open the block back up under the finger.

**What it is not.** It is not auto-collapsing: the card still does not close
mid-turn or at the end of one (§30) — a person decides to collapse.
Auto-collapsing on `finishStreaming` would have looked like care, but that is
the moment people usually read the trace.

**Check.** `make test` — 79 tests, 0 failures, 6 skipped (`:app` — 19, of which
`TranscriptTest` 10), `make lint` — "ИТОГО: чисто" (clean), the
`thoughtFooter` and `thoughtCollapse` ids made it into the APK. The layout
under EMUI — the button's distance from the card edge, the row's behaviour on a
long word in another locale — has not been looked at on a real phone: there is
no emulator in the sandbox, which is the same gap as the other entries in
"not verified on real hardware".


## 34. Links in the chat text: the span is there, the navigation is not

**Request.** "The links still do not work, as if there is not even an attempt to
open a browser."

**"As if no attempt" was a precise diagnosis, not a mood.** Links in the text
have always been there as spans: a markdown link becomes a `LinkSpan` from
`io.noties.markwon.core.spans`, a bare address in prose becomes one through
`LinkifyPlugin`. We did not take that on faith but read it out of the jars in the
Gradle cache: `linkify-4.6.2` shows `android/text/style/URLSpan` in the constant
pool of `LinkifyPlugin$LinkifyTextAddedListener`, and `core-4.6.2` gives
`LinkSpan extends android.text.style.URLSpan`. So both kinds come out of one
`getSpans(..., URLSpan::class.java)` — there is nothing to distinguish "a link
from markdown" from "a link from text".

A span opens nothing by itself: its `onClick` calls the text's scrolling method.
Ours is `ArrowKeyMovementMethod`, installed by `textIsSelectable="true"`, and it
knows nothing about `ClickableSpan`. The touch reaches the TextView, the cursor
lands, the span is ignored. Hence "no attempt": `ACTION_VIEW` appeared exactly
once in the whole app — in `NotificationHelper`, from the notification shade.

**What we tried and rejected.**

- `LinkMovementMethod` instead of the current one. There is one per text view and
  it does either links or selection. Selection matters more in a chat: a path, a
  command and an error string get copied exactly that way, and trading them is
  treatment by amputation.
- Subclassing `ArrowKeyMovementMethod` and overriding `onTouchEvent`. In AOSP the
  three-argument version calls the five-argument one, which calls the
  three-argument one again, but on the superclass: override the wrong one and you
  get either dead code or infinite recursion. Besides, one such object is shared
  by every text view at once.
- Assigning `movementMethod` in `ViewHolder.bind` — same reason: cards are
  recycled, and another holder's method would stay on the text.

**What we did — a `View.OnTouchListener`.** It runs BEFORE
`TextView.onTouchEvent`, so it catches the tap without cancelling anything else:

- `DOWN` records the point and the link under the finger, and always returns
  `false`;
- `MOVE` beyond `scaledTouchSlop` forgets the link — that is a scroll or a
  selection gesture and must not be touched;
- `UP` on that same link returns `true`, so the event never reaches the TextView;
  otherwise `false`;
- anything else (`CANCEL`) — the parent took the finger, the feed started
  scrolling.

`urlAt` turns view coordinates into a layout offset: the line by height, a
mandatory check that the tap is not to the right of a short line's end (otherwise
a link would open from a tap on the empty space beside it),
`getOffsetForHorizontal`, then `getSpans`.

Wired into `agentText` and `bubbleText`. Deliberately not wired into `thoughtText`,
`toolDetails` and `errorText`: those are plain text without spans, and linkifying
a reasoning trace — where selection is needed most — is not this fix's job.

**Address normalization — `ChatLinks.normalize`.** A separate object so the rule
is testable without Android:

- `ACTION_VIEW` understands only a full scheme, so a bare address gets `https://`;
- the scheme list is closed: `http`, `https`, `mailto`, `tel`. Per RFC,
  `example.com:8080/ui` is also a scheme — and there is nothing to open it with,
  so a bare host with a port must become `https://` rather than go to a handler
  that does not exist;
- the wrapper is stripped from both ends. The first version stripped only the
  tail, so "«https://x.ru/y»" would have reached the browser with a quote in it;
  the leading side was added after the first test on real prose;
- bracket balance is deliberately not counted: the tail is cleaned, the middle is
  left alone (`https://x.ru/y?a=1)b` stays one address). One rule instead of
  three, and "(a link)" at the end of a sentence is vastly more common than a
  parenthesis inside a query.

**Opening.** `openLink` → `Intent.ACTION_VIEW` + `FLAG_ACTIVITY_NEW_TASK`. On
`ActivityNotFoundException` — no browser on the phone, or nobody registered that
scheme — the address goes to the clipboard and `link_no_browser` is shown.
"The link did not open" without a copy of the address is a dead end, not an error.

**Check.** `ChatLinksTest` — 6 tests over normalize (schemes, bare address,
wrapper, brackets, whitespace, emptiness), `make test` — 90 tests, 0 failures,
6 skipped (`:app` — 30), `make lint` — "ИТОГО: чисто" (clean). Not looked at on a
real phone: whether the Huawei browser opens as its own task and whether the
listener gets in the way of a long press — there is no emulator in the sandbox.

## 35. The feed stuck to the bottom while the agent was working

**Request.** "Noticed a problem: while the agent works the chat sticks hard to
the end, although I need to be able to scroll it at that moment."

**Why "hard".** Sticking is deliberate: `stickToBottom` means "a person is at the
bottom and new pieces of the turn should arrive in view". Next to it
`flushPendingItems` kept a second hook:

```kotlin
val follow = stickToBottom || isFollowing()
```

where `isFollowing()` was `findLastVisibleItemPosition() >= itemCount - 2`, that
is "the last element is on screen". While the answer is short, that is true. But
a goose turn is one growing card (§30): as soon as it is taller than the screen,
the last element is still visible, a person scrolls **inside** it, and
`findLastVisibleItemPosition()` does not change — it counts items, not lines.
Every chunk of thought (at most once per `RENDER_MIN_MS` = 90 ms) recomputed
`follow` to `true` and dragged the feed back down. Hence "hard": scrolling is not
forbidden, it is just undone every 90 ms.

**What was done.** `isFollowing()` is gone entirely, and sticking is left with
exactly one condition that means an intention rather than the geometry of a
frame:

```kotlin
val follow = stickToBottom && binding.chatList.scrollState == RecyclerView.SCROLL_STATE_IDLE
```

`stickToBottom` is that intention: it is dropped when a person starts scrolling
(`DRAGGING` or `SETTLING` — fling counts too), and it comes back when the feed
ended up at the bottom edge by that same person's doing:

```kotlin
if (newState == RecyclerView.SCROLL_STATE_IDLE) {
    if (!recyclerView.canScrollVertically(1)) stickToBottom = true
    ...
}
```

**Why the recount happens on `IDLE`.** A programmatic scroll
(`scrollToPosition`) never calls `onScrollStateChanged` at all, so §29 — "the
chat opens on the last message", where the feed is filled by a batch of
programmatic scrolls — cannot fall under this condition and cannot break.
Re-arming inside `onScrolled` (the first temptation) would fire exactly during
that batch and bring the old bug back: §29 would break the same second.

**The resulting behaviour.** Scroll up during a turn — the feed stays where you
put it, answers arrive at the end of the list. Drag to the bottom (or press the
arrow from §28) — sticking returns and the next pieces are in view again. No
"follow mode" to switch on with a button: the state is derived from what a person
did.

**Check.** The same run: 90 tests, 0 failures, `make lint` — "ИТОГО: чисто"
(clean). Not looked at on a real phone, and here that matters more than usual:
the scroll state machine (`DRAGGING`/`SETTLING`/`IDLE`) is `RecyclerView`
behaviour under a finger, not our logic, and without an emulator all that is left
is to trust the widget's documentation.

## 36. Editing your own message: rewind the server, then the feed

**Request.** "A feature that lets me edit my own messages in the chat, so I can
apply the edits and run the processing again after the edit."

**Why this is not "put the text back into the input".** A messenger that edits
only the local feed is lying: the server remembers the old question and the whole
answer to it, and the next turn is built from a context that is no longer on
screen. So an edit has to rewind the server's history — and that had to be found
first, not assumed.

**What the protocol offers (measured against a live goose 1.65.0 on our own
stands).**

- `_goose/unstable/session/export` with `{sessionId}` answers
  `{"data": "<the session JSON as a string>"}`; inside, `conversation` holds
  entries with the keys `content`, `created`, `id`, `metadata`, `role`, where
  `created` is unix seconds.
- `_goose/unstable/session/conversation/truncate` with
  `{sessionId, truncateFrom}` removes entries with `created >= truncateFrom`
  (measured: 9 entries → `truncate(1798762215)` → 6, the first two turns intact).
- `metadata` shows which entry is a real user turn: `role == "user"` and
  `userVisible != false`. `<turn-context>` is also `user`, but with
  `userVisible: false`, and it must not be counted as a question.
- A rewind does not break reopening the chat: replaying a truncated session
  through `session/load` returns exactly what is left.

**The ordering, which is the main decision here.** Rewind the server first and
cut the local feed only afterwards. The first version did the opposite, and that
was a bug: if `truncate` failed (no permission, the server does not know the
method, the session died), the feed had already lost messages the server still
remembers, and a person was looking at a chat that does not exist. Now, on
failure, the old part stays, `edit_history_kept` goes into the feed and the edit
is sent as a plain new message. An honest extra answer is better than a vanished
one.

**How a server-side message is recognised as "this one".** `userIndexOf` counts
the position among questions (not among all feed items), `export` gives the list
of visible user turns, and we take the k-th. But an index is not an identity:
before the rewind the entry's text is compared with
`composePromptText(original.text, TEXT attachments)` — exactly what was sent to
the server (text files are inlined into the text as "📎 name" plus a fence, so
the comparison has to use that joined text, not `original.text`). No match, no
rewind. It is cheaper to skip a rewind once than to cut somebody else's messages.

**UX.** Under the bubble there is an explicit "Edit" button (`editAction`), not a
long press: a long press inside selectable text belongs to selection, and taking
it away is the same trade as in §34. The dialog
(`dialog_edit_message.xml`) shows the text unnormalized, warns that the edit
rewinds history, and never opens on empty. Editing is impossible while a turn is
running: checked both in the dialog (`edit_wait_turn`) and in the connection
(`_busy`) — there is nothing to rewind in the middle of a turn. The message sent
after an edit keeps the attachments of the original and is marked "edited":
`ChatItem.edited` takes part in the data class equality, otherwise DiffUtil would
see two identical items and would not rebind the mark.

**What "edited" means and does not.** The flag lives only in this app session:
there is nowhere on the server to read it from, and reopening the chat from
history loses it. The second consequence comes from the protocol:
`truncateFrom` is in seconds, so if the previous answer landed in the same second
as the edited question, it goes with it. That is the server's granularity, not
the client's — there is nothing finer to rewind by.

**What it is not.** `_goose/unstable/session/steer` is not an edit: it mixes text
into a running turn (it requires `expectedRunId`) and does not cancel the old
question. "Fix the question and run it again" is a rewind plus a resend, which is
what was built.

**Check.** `TranscriptTest` gained 5 tests (the mark changes the item for
DiffUtil, a rewind removes the message and everything below it, returns
attachments and leaves foreign ids alone, after a rewind a thought lands in a new
card, and the index counts questions only). `make test` — 90 tests, 0 failures,
6 skipped (`:app` — 30), `make lint` — "ИТОГО: чисто" (clean); `editAction`,
`bubbleEdited`, `userFoot`, `editMessageInput` and `editMessageWarning` made it
into the APK. A live edit run on the phone was not done: it needs a full agent
turn, and the sandbox provider is local and slow — only the protocol level was
verified (the measurements above).

## 37. "The chat did not load in full": four causes, all of them client-side

The symptom: from time to time a chat opens incomplete — the last messages are
there, the middle of the conversation is gone. It shows up most clearly on a chat
that was continued on the desktop client and then read from the phone.

**The server was cleared before anything was fixed.** Measured against our own
`~/.local/share/goose/sessions/sessions.db` (72 sessions): take the six largest
chats and compare the visible user texts read from the database with the set of
`user_message_chunk` events that `session/load` replays — exact match, zero
losses. The server replays the whole history; the client is what loses it. That is
where the search had to continue, and it turned up not one bug but four.

**First cause — an aborted replay replaced the history.** `AcpClient.loadSession`
closed the replay bracket with `ReplayFinished` both on success and on failure, and
`GooseConnection` moved the accumulated draft into the visible feed on **any**
`ReplayFinished`. A timeout (60 s), a connection drop on the way, or leaving for
another screen — and a complete history got replaced by the 40 % of the replay that
had arrived. That is "loaded incompletely" in its pure form: the user saw a tidy
but partial conversation and had no way to notice. Fixed with a
`ReplayFinished.aborted` field: it is `true` on the `catch` path, and the handler
does **not** swap the feed when the replay was aborted — it keeps the previous
feed, clears the flags and drops the "history loaded" mark so that the next attempt
actually happens.

**Second cause — the load lived in the Activity's lifecycle.** The history was
fetched with `lifecycleScope.launch { connection.openSession(…) }`. Rotating the
screen kills that scope together with the unfinished `session/load`, while the
`loadAttempted` flag stayed `true` and allowed no second attempt. In other words,
rotating the phone while entering a large chat was enough to keep that chat
incomplete until it was closed. The load moved onto the connection scope
(`ensureHistory(sessionId)`), which survives both a rotation and the Activity being
recreated; `loadAttempted` is gone and a `loaded` set on the connection side plays
its role. Idempotency rests on the same set: entering an already loaded chat does
not start a second replay. `loaded` is cleared everywhere the history stops being
current — `Disconnected`, `stopInternal`, `deleteSession`.

**Third cause — the chat list was cut at the first page.** goose uses
`SESSION_LIST_PAGE_SIZE=50` and `session/list` answers with `nextCursor` while
there are more pages. The client ignored the cursor: on a base of 72 sessions only
50 reached the list, and a "missing" chat looked like lost history.
`refreshSessions()` now walks cursors up to `SESSION_PAGES_MAX = 20` pages, folds
the rows into a `LinkedHashMap` (identity is `sessionId`, a repeat does not
duplicate the row) and stops when the server returns the same cursor we sent —
that is treading on the spot, not an invitation to loop forever.

**Fourth cause — a baseline built with `maxOf`.** The feed watcher compares the
record count on the server with what is already rendered (`renderedCounts`). After
a message edit the history gets shorter (`conversation/truncate`), but
`syncBaseline` wrote `maxOf(old, new)`, so the baseline stayed larger than reality
forever. Every later comparison then read as "it grew", and the sync spinner would
spin without end. The baseline is now assigned exactly as it arrived: truncation is
a legitimate operation, and a history is allowed to become shorter.

**Check.** `AcpClientTest` — "load that fails closes the replay as aborted" (a load
error closes the bracket with `aborted = true`, no chunks arrive along the way, the
connection stays alive) and "list sessions hands the cursor back to the caller"
(the cursor is passed back, the last page carries none). `make test` — 101 tests,
0 failures, 6 skipped; `make lint` — clean.

## 38. Why a big chat would not open: a copy per chunk and a gigabyte per card

The second layer of the same complaint. A chat of 36 486 records (93.6 MB in the
database) on a phone either spun the indicator forever or crashed — and that read
as "loaded incompletely" too.

**Quadratic cost of a replay.** The transcript appended messages to a list, and
every incoming chunk looked for its card with `items.indexOfFirst { … }` — across
the whole list. On a replay of tens of thousands of records that is O(n²) on the
main thread: not "slow", but effectively forever. On top of that, `publish()`
redrew the entire feed per chunk. What was done:

- the history replay is assembled into a **draft** (`staged[sessionId]`) instead of
  the live feed: while it runs, the screen keeps its previous content and the
  finished feed is put in with a single swap;
- replay events do not publish the draft outward per chunk;
- the card lookup scans the first `TAIL_SCAN = 64` positions from the end and only
  makes a full pass when the window holds nothing (and if the feed is shorter than
  the window it returns `-1` right away). A card being appended to right now sits
  near the end of the feed almost always, so in a normal turn this is one check
  instead of a walk over the whole chat. The semantics did not change: the fallback
  is the same `indexOfFirst` that used to be the only path. There is a separate
  test for a feed of 80+ cards.

**One tool call weighed more than the whole screen.** goose puts the full output
into `tool_call`: on the live database 11 messages are heavier than 1 MB, the
record is 3 419 552 characters. A Kotlin `String` is UTF-16, so such a card costs
three times its byte size and gets copied once more on redraw. Enter
`TOOL_TEXT_LIMIT = 8 000`: a tool body is cut with an honest marker
`…[обрезано: всего N символов]` ("truncated: N characters in total") — a real
number, not just "truncated". A tool body is not the agent's answer: people read it
rarely and can always open it on the same PC. The answer text is deliberately **not**
cut — that one is read in full.

**Reasoning got a cap here — and lost it again in 1.11.0.** This is where
`THOUGHT_TEXT_LIMIT = 30 000` used to live: the card is collapsed by default (§30),
a person reads it selectively, and a long turn makes the goose accumulate thoughts
chunk by chunk. The cap turned out to cost more than it saved. A reasoning card is
the sum of `thinking` for one question, and on our own database its median is
11,244 characters, p90 is 63,977 and the maximum is 127,687 — **32.95% of cards**
(608 out of 1,845) crossed the 30,000 line. So the cut was hitting every third
turn, not a rare giant. Removed in §40; reasoning now matches the agent's answer,
which was never cut. Tool bodies keep `TOOL_TEXT_LIMIT`: different text, different
price.

**`android:largeHeap="true"`.** A one-off decision, not a safety net: replaying a
93.6 MB chat means megabytes of UTF-16 at the same time. The default heap is not
enough for it, and "the app crashed while opening a chat" is indistinguishable for
the user from "the app lost half of the conversation".

**Check.** `ProtocolDecodeTest` — "huge tool output is cut while decoding"
(200 000 characters → ≤ 8 000 plus a marker naming the original size) and
"clampToolText spares short values and names the real size" (the boundary is
inclusive: exactly at the limit we do not cut). `TranscriptTest` — "ход рассуждений
не обрезается" ("reasoning is not truncated"; it replaced the old test about the
cap in 1.11.0) and "кусок мысли находит свою карточку в глубине ленты" (a thought
fragment finds its card deep in the feed).

## 39. Progress from another client: why polling and not a subscription

The task: start a job on the PC and see it move from the phone, without restarting
the app.

**There is nothing to subscribe to.** Verified with a live run against goose
1.65.0: if two clients hold the same ACP connection and the second one opens the
same session, the server does **not** broadcast `session/update` to the second
client. It hands the events to whoever called `session/prompt`, and that is all.
There is no `session/live` method on the server (`-32601 METHOD_NOT_FOUND`), and
the stable part of the protocol says nothing about "watching somebody else's run".
So the only way to learn the truth is to ask.

**The question goes to `_goose/unstable/session/info`.** The answer is the session
record, and inside it `_meta.messageCount` (how many records the history holds) and
`_meta.goose.activeRunId` (whose run is in progress). Nothing is cheaper: a full
history reload per poll would cost tens of megabytes. A growing counter means "the
feed changed", a non-empty `activeRunId` means "a run is going". During a run with
tool calls messageCount grows 1 → 3 → 5 → 7 → 9, so the indicator comes alive
within seconds.

**The polling cadence.** The first tick is 4 s after entering a chat (give the live
stream a chance to land if this is our own turn). While a foreign run is arriving
from the server — the same 4 s: it matters that a person sees movement. At rest —
25 s: more often makes no sense, and it grinds the battery and the data plan.

**Auto-reload does not always engage.** Reloading a history is a heavy operation
and it has four limiters: no other load is running (`refreshing`), the connection is
ready, this is not our own run (otherwise we would overwrite the live stream), and
the history is no bigger than `AUTO_RELOAD_MAX_MESSAGES = 3 000` records. The
threshold comes from our own distribution: over 72 sessions the median is 84.5
records, p90 is 2 297, the maximum 36 486. So 3 000 means "an ordinary chat
refreshes itself", a giant one only by button. The fifth limiter is time:
`AUTO_RELOAD_MIN_MS = 10 000`. Without it, during a foreign run the counter grows
every second, "it grew" is truthfully true at each step, and you get a loop of
reloading the whole conversation every 4 s. The indicator stays alive regardless —
it is drawn from the same response as the counter.

**The "Refresh" button.** It appears exactly where the automatic path declined on
purpose: on large chats when the history changed, and on large chats during a
foreign run. A manual load is not limited by size — a person decided that waiting
is unacceptable, and the same person pays for it in traffic.

**The "Stop" button is human-only.** `session/cancel` is a notification, and it
also drops a foreign run: in the live run a second client cancelled the first
client's job and that one got `stopReason: cancelled`. A client has no right to
silently cancel somebody else's work, so this is a button and not an automation;
after a press the feed gets a `watch_stop_notice`.

**While a foreign run is going, sending does not go out.** A message cannot be sent
into a session with an active run: the server answers `-32602 Invalid params`, puts
`session already has active run` in `data` and advises using
`_goose/unstable/session/steer` — in 0.0 s. The client does not wait for that
answer: `send()` refuses on its own and says what is in the way, and the text stays
in the field, so nothing has to be typed again; the error wording is translated in
`explainDrop` in case of a race (the foreign run started in the very second we
pressed send). `_goose/unstable/session/steer` was deliberately **not**
implemented: its parameter shape is not documented, it requires an `expectedRunId`
and it does not cancel the old question — the job "fix the question and run it
again" is solved by editing with a rewind (§36), not by mixing text in.

**When the polling stops.** For exactly one reason: the server answered `-32601` —
it has no `session/info` method, and poking it every few seconds is pointless until
the next time you enter the chat. Every other error — a drop, a timeout, an
overload — costs one skipped tick. It used to be different: three errors in a row
killed the watcher until the Activity restarted, and after a short network outage
the phone stopped seeing foreign runs until the evening.

**A baseline, not trust.** The record count from the server is compared with what
is rendered (`renderedCounts`); if there is no baseline — the server was silent
during our load — it gets caught silently, otherwise the next comparison would
count everything that followed as growth. After every load the baseline is written
exactly as it arrived (why not `maxOf` — §37).

**Check.** `AcpClientTest` — "session signals expose record count and a foreign
run", "empty active run is not a run" (an empty string in `activeRunId` is not a
run), "a server without session info says so and the client survives"
(`-32601` propagates, `sessionWorkingDir` does not throw, the connection stays
alive). The whole `syncBanner` strip is only visible on a real phone: it is about
two devices at once.

## 40. Reasoning: do not cut it, and do not collapse what a person expanded

Two complaints about the same place in the feed — the "Reasoning" card:

> "The reasoning must not be truncated" and "if I expanded it with the button, it
> must not collapse on its own".

### The truncation went away because it cut every third turn

`THOUGHT_TEXT_LIMIT = 30 000` arrived in 1.10.0 (§38) as a defense against
megabyte-sized cards. Measuring our own database
(`~/.local/share/goose/sessions/sessions.db`, 34,968 records carrying `thinking`,
1,845 turns) showed the defense missing its target: a reasoning card is the sum of
the `thinking` blocks of one question, and it looks like this

| metric | characters |
|---|---|
| median | 11,244 |
| p90 | 63,977 |
| p99 | 100,789 |
| maximum | 127,687 |

**32.95% of the cards** (608 out of 1,845) crossed the 30,000 line. The cut was not
hitting rare giants, it was hitting every third turn — exactly the text a person
opens to understand why the agent did what it did. A truncated reasoning is useless
precisely where it is needed: the beginning of a thought explains the intention, and
the outcome sits at the end.

Removing it turned out to cost almost nothing. The worst observed card is 127,687
characters, i.e. 255 KB in UTF-16 — nothing on a phone with `largeHeap`. The second
risk is the concatenation: the card grows as `old.text + sep + text`, which without
a cap means O(n²) copies. Running that same shape on the JVM (2,504 appends of 51
characters up to 127,704 characters) takes **48 ms** in total, spread over a turn
that lasts tens of seconds. For comparison: the agent's answer text was never cut
and is concatenated in exactly the same way.

What keeps a limit is `TOOL_TEXT_LIMIT = 8 000` on a tool body. That is different
text — the output of a command or a file, read rarely and always openable on the same
PC, with a live-database record of 3,419,552 characters in one message (§38).

**Check.** `TranscriptTest` — "reasoning is not truncated": 40 chunks of 1,999
characters give exactly 79,960 and not one "truncated" marker. The test about the
limit was deleted along with the limit rather than flipped into its opposite:
otherwise it would have been preserving a fast decision, not the current one.

### The expanded state was lost on any history reload

The bug here was not that the feed got collapsed, but where the state was kept.

`expanded` lives in `ChatItem`, and in a live turn there is one card per turn: a new
thought chunk rewrites that same card (`old.copy(...)`), so the expanded state
survives both further chunks and the end of the turn on its own — that was already
covered by tests ("a new chunk does not collapse a card that was expanded", "the end
of the turn kills the cursor but leaves the expanded state alone").

`session/load`, however, builds the feed as a **new** `Transcript` and swaps it in
with one move (§38), and every `ChatItem` of that draft is born with
`expanded = false`. A history reload is triggered by:

- the auto-reload behind the watch strip (1.10.0, §39) — during somebody else's turn
  it arrives every 10 s and more;
- the "Refresh" button on the same strip;
- reconnecting after a drop (`reloadAfterDrop`).

Hence the feeling of "I collapsed it myself and it got collapsed the other way
round": the person expands the reasoning on the phone while the job runs from the
PC, and the first auto-reload folds the card.

**What we did: the person's intent is stored apart from the feed.** `Transcript` got
an `expandedKeys` field — the set of keys of expanded cards — which
`GooseConnection` provides and keeps as one set per session. The replay draft is
handed **that same** set, so once the feed is swapped the expanded state is applied
to the new `ChatItem` by itself. `toggleExpanded` writes and removes the key, so
collapsing survives a reload too: a reload has no right to expand anything, just as
it has no right to collapse anything.

**Why the key is the card's number within its kind and not its id.** The local `id`
(`m1`, `m2`, …) comes from a counter of that particular `Transcript` and is renumbered
on every replay; on a live feed a local user message also sits in front, which the
history does not have yet. The order of cards of one kind inside a history, though,
stays the same, so a key is `thought:2`, `tool:1`. A tool card is cured by the same
mechanism: it broke in exactly the same way, and the "Details" button disappeared
after a reload the same way too.

**Keys have to be cleaned up.** Rewinding the history (`conversation/truncate` when
a message is edited, §36) removes the tail of the feed while the counters do not roll
back. If the keys of the cut cards stayed, a new turn landing on those same numbers
would come back expanded on somebody else's memory — so `cutFromUserMessage` takes
away the keys of everything it cut, and `deleteSession` drops the session's set
entirely.

**Check.** `TranscriptTest` — five tests: "an expanded reasoning survives a history
reload", "a manually collapsed card is not expanded by a reload", "out of several
blocks exactly the right one stays expanded" (this one catches mixed-up keys —
otherwise all of them or the wrong one would open), "an expanded tool card remembers
itself too", "rewinding takes away the memory of expanded cards below the rewind
point".
