# Installing and setting up on EMUI 15 (Huawei)

**English** · [Русская версия](../docs_ru/install-emui15.md)

EMUI 15 is built on Android 12 (API 31). The app is built for
`minSdk 24 / targetSdk 34`, so it also installs on older EMUI/HarmonyOS builds
with Android compatibility. Google Play Services are not used — you need neither a
Huawei account nor the Play Store.

## 1. The server must be reachable from the phone

The phone and the server have to be on the same network, and the server must not
listen on `127.0.0.1`:

```bash
goose serve --host 0.0.0.0 --port 3000
```

Find your address with: `ip -4 addr show | grep inet`. From the phone,
`localhost` is the phone itself, not the server.

If the server runs behind `--tls` with a self-signed certificate — see step 4.

## 2. Installing the APK

The finished release sits in `out/`, and it is published to the outside from there
too (see §2.1). Two ways to install:

**Over the air** — download the APK with the phone's browser and open it. EMUI
will ask you to allow installing from an unknown source for that browser; this is a
one-off permission, not a permanent mode.

**Over adb** — from the machine where the project was built:

```bash
adb devices                 # the phone must be visible (USB debugging enabled)
# build file name: goose-mobile-<version>-b<build>-<sha>-release.apk
adb install -r out/goose-mobile-*-release.apk
```

`-r` installs over an existing installation; data and settings are kept. The file
name is self-explanatory: version, build number (`b106` — the `versionCode`) and a
short SHA. Android refuses to update an app when the new APK's `versionCode` is not
greater than the installed one — which is why the number is computed at build time:
`BUILD_BASE` from the `Makefile` plus the commits on top of it. If you are
installing an artifact older than what is already on the phone, you need
`adb install -r -d`.

Which build is actually on the phone is shown at the bottom of the **Settings**
screen ("Version 1.11.0 · build 108 · <sha>"), or:

```bash
adb shell dumpsys package app.goose.mobile | grep versionName
```

### 2.1. Where the APK lives: the public release and your own distribution

Finished builds live on the release page —
[github.com/maxsoft87/GooseApp/releases](https://github.com/maxsoft87/GooseApp/releases).
If you build the APK yourself and would rather carry it to the phone over your
home network than through GitHub, you serve it from your own host — and there is
a trap there that makes a link "not work" while the file's permissions are
perfectly fine. Both addresses below are placeholders: substitute the address of
your own distribution.

| Address | What it is | When to use it |
|---|---|---|
| `https://<distribution-address>/<thread>/out/<file>` | the host's nginx, TLS from a private CA | if the host certificate lists `<distribution-address>` in the SAN and the root CA has been added to the phone's trusted credentials |
| `http://<distribution-address>/goose-mobile/<file>` | plain HTTP on the same directory | always; there is no TLS, but there is no browser blocking either |

That is, a link to a build looks like this:
`http://<distribution-address>/goose-mobile/goose-mobile-1.11.0-b<build>-<sha>-release.apk`.
The address points not at the app but at the web server that serves the directory
with builds; if the host changes its address or port, only that has to change —
the file names stay as they were. The port comes from the range that is forwarded
to the outside on your host.

The problem with the HTTPS path: the certificate comes from a private CA with
`subject CN=<host-name>`, and the SAN list holds other services of the same
network but not `<distribution-address>`. The name resolves, the connection is
established, but on the name mismatch the browser reacts by blocking the page, and
the file is not downloaded at all. The host itself, meanwhile, serves the file
correctly (`curl` with name checking disabled answers 200 and the full size), so
this is not about permissions and not about the file.

This is fixed on the host, not here: add `<distribution-address>` to the SAN of the
certificate (or issue a separate one for it) and import the CA's root certificate
into the trusted credentials on the phone. Until that is done, the second address
is the working distribution path. And HTTP is nothing to fear on a home network:
the APK is signed v2+v3, a substituted file will not install, and the directory
contents are the same as on the HTTPS showcase.

You can check that the distribution is alive from any machine on the same network:

```bash
curl -sI http://<distribution-address>/goose-mobile/ | head -1     # expect HTTP/1.1 200
```

Both paths serve the same directory, so the build version is the same on both.

If you install the file without adb (through "Files"): the app is signed with a
release key (`CN=Goose Mobile`), not a debug one. EMUI will warn about an "unknown
source" — that is expected, not a build error.

Check that the phone ended up with the APK you wanted:

```bash
adb shell dumpsys package app.goose.mobile | grep -E "versionName|signatures"
```

A debug build installs alongside and lives as a separate app — package
`app.goose.mobile.debug`, with its own icon as well. That is convenient: the
release does not get overwritten.

## 3. First launch

1. Icon → the app opens the session list (empty if the server has not been used
   yet).
2. Gear wheel → **Settings**.
3. **Server address** — `http://<server-address>:3000` (the hint in the field shows
   the format). You can also type `ws://`/`wss://` — the app normalizes the scheme
   itself.
4. **Secret key** — the value of `GOOSE_SERVER__SECRET_KEY` on the server. If the
   variable is not set on the server — leave it empty.
5. **Check connection** — it checks `/status`, and on 404 it tries `/health`; both
   answer with plain text, no ACP handshake is needed. It works on an unprotected
   port too, which is why "there is a connection, but sessions do not open" is the
   normal diagnosis of a missing key (see step 5).
6. **Working directory on the server** — the directory on the server where the agent
   will work (`/home/user/projects`). This is a path **on the server**, not on the
   phone.
7. Back → the "+" icon → new session.

### The chat screen: the field, the chips, and the button that turns into a stop

The input field and everything else sit in one rounded card above the keyboard:
text on top (it grows up to eight lines), the setting chips at the bottom left, two
round buttons on the right — "plus" (attach a file) and send.

| Chip | What it opens |
|---|---|
| directory (folder) | working folders on the **server** — where this chat should move to |
| model (spark) | the model list of the current provider |
| provider (stack of servers) | the server's provider list |
| mode (shield) | `auto` / `approve` / `smart_approve` |

**The directory chip shows a short path, the full one is in the tooltip.**
`goose-app` instead of `/home/user/projects/goose-app` because the chip row runs
horizontally and an absolute path would push the neighbouring chips out of the
visible part; the full path is available with a long press on the chip. The list in
the dialog is assembled from paths **the server itself named**: the chat's current
folder, the default path from the settings, recent ones and the directories of all
your chats (no duplicates, the newest first), plus "Other path…" with manual entry.

**This is a path on the server, not on the phone.** A move applies to the open chat
right away: the goose's next turn already works in the new folder, and the history
and the chat itself are kept. The move leaves a service line in the transcript,
"Chat folder: …", so that a week later you can see where the files were looked for.
You cannot change the folder in the middle of a turn — the app will say "A turn is
running", because the tools would have moved to another directory halfway through
their work.

**If the folder you need is not in the list — type it in by hand** ("Other path…"):
a new project on the server appears earlier than the first chat that runs in it, so
it cannot be in the list. The path must be absolute (`/home/me/project`,
`C:\work\proj`); the app will not send a relative one. A folder that does not exist
will return "There is no such folder on the server" — the server does the checking,
not the phone, and the chip will stay at its previous value.

**"For new chats too"** — a button in the notification after a successful change.
The "Working directory on the server" setting is not quietly changed along with it:
moving this chat and the default path for new chats are two different decisions, and
nobody is entitled to substitute the second for the first. On a server older than 1.64
changing the open chat is unavailable — there this action remains the only way to
start in a new folder.

**If the model chip has only one option, that is not a breakage.** Goose returns
the model list of the current provider; on a server with one connected endpoint
there is exactly one model there, and the others arrive if you switch providers. The
app hints at this directly: "This provider has one model — switch providers."

**The check mark in the list shows the value the server confirmed.** It happens
that the server keeps the provider you selected unchanged — silently, with no error
(usually there is no key). Then you will get "The server kept the previous value: …
is unavailable here". This is not an app malfunction: the next turn would have gone
off to a provider that is not there.

**The send button turns into a red square during a turn** — tapping it stops
generation (`session/cancel`). While an answer is in flight you cannot send a second
request: from the keyboard the app will say "A turn is running — stop it first".

**The header shows the chat's name, not its identifier.** The server gives the chat
its name; the app takes it from the session list when you enter and refreshes it
when the server renames the chat. A new chat has no name yet — until the first
answer you will see "New chat" there, and after the answer the name goose came up
with appears. If the server does not serve the session list (a rare configuration),
the header will simply stay "New chat" — that is not an error, the name has not gone
anywhere and will be visible as soon as the server reports it.

**The "down" arrow appears above the transcript once you have moved more than one
screen away from the end.** Tapping it scrolls to the last message. There is no
button when you are reading history near the end (no more than a screen from the
last message) and when you are already at the end: it must not get in the way.
During generation the transcript grows beneath the button, and it appears on its
own, even if you have not scrolled the screen.

**An open chat always begins at the end.** Go into an old conversation and you are
shown the last message, not its beginning. From there the transcript behaves the way
you drive it: until you touch the screen, new messages are appended below the bottom
edge, and the answer is always visible as something being appended from below. Move
your finger up once and sticking switches off — reading history will not jerk on
every chunk of generation, and it comes back with a tap on the "down" arrow or a new
message you send. If, after opening the chat, you cannot reach the end (a message
sits above the screen), the arrow stays visible — it does not disappear after
promising and not delivering.

**The reasoning is one card per request, and it is collapsed.** Goose sends
reasoning in small pieces, and earlier every piece between answers and tool calls
became a separate "Reasoning" caption — a dozen or two per request, and the
transcript turned into a sheet of headings. Now all pieces of one request are
collected into a single card: a blank line is inserted between pieces that are not
adjacent, so that "Let me check the logs." and "Now I'll read the config." do not
stick together into one word. The card is collapsed by default — there is no text
under it, only the caption and the **"Expand"** button; tapping the button or the
caption line itself expands the block, and the button becomes **"Collapse"**. The
expanded state is remembered per card and is not lost while goose keeps writing
into it. A caption with an ellipsis — "Reasoning…" — means the block is still
growing; as soon as something else (an answer or a tool) takes its place in the
transcript after the thought, the ellipsis goes out, although the card stays in
place and will be appended to if the reasoning continues. This matters because tool
calls are hidden by default: a collapsed card is the only visible sign that the
server is working.

### About the key

The key is required by a server that has an **environment variable** set, not a
command-line flag. `--dangerously-unauthenticated` does not switch it off. What
helps you sort things out is that the endpoints behave differently:

| Symptom | Cause |
|---|---|
| `/status` is green, yet the connection fails | the server requires a key, the **Secret key** field is empty |
| "the server requires a secret key" | 401: the key is not set or does not match |
| It worked and then stopped | `GOOSE_SERVER__SECRET_KEY` was changed on the server |

Details — [decisions.md §1](decisions.md).

## 4. Self-signed TLS

If the server is started with `--tls` and its own certificate, turn on
**Accept self-signed certificates** (the check box is on by default). Without it the
handshake falls off at chain validation, and it looks like "the server is not
answering".

This is a deliberate trade-off for a home network: with the box checked the app
trusts any certificate. **For a server on the internet, untick it** and put a proper
certificate in place (for example, an internal CA). The box is on by default because
the main scenario is `ws://` over LAN, where there is no certificate at all.

## 5. The connection watchdog: what it holds and what it cannot

The **Settings → Keep connection open** switch is on by default. While it is on and
the server address is filled in, the app maintains a **resident watchdog** — a
foreground service that lives not only during an agent's turn, but the whole time
the app is configured. Earlier the watchdog was only raised for a turn, and that was
the main cause of drops: on Android 12+ requesting a foreground service from the
background is forbidden, the request threw `ForegroundServiceStartNotAllowedException`,
which the code silently swallowed. Which means that at exactly the moment "the phone
was put away in a pocket" the watchdog failed to rise. Now it is already raised in
advance — there is nothing to request.

The watchdog has two modes, and they differ substantially:

| Mode | When | What it holds | Battery |
|---|---|---|---|
| **ACTIVE** | the agent is running a turn, reconnection is in progress, there is an unresolved request | wake lock (the CPU does not sleep) + Wi-Fi lock | it spends battery, but the turn is not lost |
| **IDLE** | a connection is configured, there is no turn | Wi-Fi lock + an alarm once a minute | barely spends anything |

A continuous wake lock in standby mode is a battery drained overnight, so in IDLE
the CPU sleeps. It wakes up on `AlarmManager.setAndAllowWhileIdle`: only this alarm
reaches the app in doze, ordinary `Handler` and coroutine `delay` do not fire at all
with a sleeping CPU. A pulse arrives — the watchdog takes a wake lock for 5 seconds,
the connection check is genuinely performed, the wake lock is released. The first
legal window for raising the service is `onActivityPreStopped`, while the app is
still in the foreground; `holdForBackground()` is built in there.

**A limitation that cannot be fixed in code.** Outside the battery allowlist Android
squeezes such alarms down to roughly one firing per 15 minutes — this is not an app
bug. In ACTIVE it does not interfere (there the wake lock is held continuously), but
standby reconnection without the allowlist can take tens of minutes. Hence the
one-off **"Don't put Goose to sleep"** dialog, which appears on the first successful
connection — and is not shown at all if the app is already on the allowlist.

### Battery allowlist and autostart — mandatory

The dialog opens the system "Ignore battery optimizations" screen; if it does not
open, the app tries the EMUI background-autostart screens one by one, and if none of
them opens, it asks you to do it by hand. By hand:

1. **Settings → Apps → App settings → Goose Mobile**
2. **Launch** → **Manage manually** → turn on "Background activity", "Autostart",
   "Allow secondary launch".
3. **Battery → Background autostart** → Goose Mobile → **Manage manually**.
4. Do not clean the app with a swipe in "Optimizer" / "Phone Manager".

The same entry point is available from **Settings → Battery optimization** at any
moment — the dialog, after all, is one-off.

Item 2 — "Autostart" — is the one without which the app will not come back after a
reboot or after being killed by the system. The `RECEIVE_BOOT_COMPLETED` permission
is deliberately **not** requested: raising a foreground service after a reboot is
impossible on Android 12 anyway, and a half-working feature is worse than a missing
one. Returning after a reboot is only through EMUI's "Autostart".

### The watchdog notification

Silent, without vibration or sound (channel `goose.service`, `IMPORTANCE_LOW`, no
badge on the launcher icon). The text says what exactly is happening: "Goose is
answering", "Waiting for your permission", "Reconnecting to the server", "Listening
to the server" — that last one is IDLE. It has a **Stop** button — it switches off
both the watchdog and the "Keep connection open" switch: without that, the observer
inside the app would immediately raise the service back up and the button would look
broken. To bring it back — switch it on again in the settings.

In the background the notification disappears 45 s after the turn ends (in the
foreground — after a couple of seconds), so that it does not blink between chunks. If
the watchdog was taken down by someone other than us (a swipe, EMUI), the app notices
this through the service's `onDestroy`, resets its own flag and, after a few seconds,
tries to raise it again.

There are two channels: `goose.turns` — the turn outcome (success/error) when the app
is minimized, and `goose.service` — the watchdog. With notifications forbidden (the
system prompt on Android 13+) the watchdog is not shown on screen, but it does not
stop being a foreground service: it keeps the connection, you simply do not see that
it keeps it.

## 6. Network: the same Wi-Fi, VPN, a changed route

A server on the same network is the ordinary case: `http://<server-address>:3000` or
`ws://<server-address>:3000`. If you reach the server through a VPN, it is all the
same, but two things appear that you need to know about.

**Zombie socket.** When the route changes (Wi-Fi → mobile network, a VPN went up or
came down, the router moved), the TCP connection does not break — it hangs there and
says nothing. OkHttp's ping will notice this no earlier than after two ping
intervals, and reconnection over backoff will keep pushing into the same
nonexistent route. That is why the app listens to `ConnectivityManager`: on `onLost`
the socket is thrown out immediately, on `onAvailable` reconnection goes at once,
without waiting in the queue and with the backoff reset. On top of that, unlocking
the screen (`USER_PRESENT` / `SCREEN_ON`) also wakes reconnection up — after the
phone has lain in a pocket, the connection is often already gone.

**Heartbeat.** Every 30 seconds the watchdog makes a `GET /status` to the same host —
a cheap "is the peer alive at all" check. `/status` answers `200` without a secret
key, so it works both with a direct connection and through a VPN, and it does not
touch the ACP channel. Two failures in a row: if the connection looked open — it is
restarted (that is exactly the treatment for a zombie socket), if closed —
reconnection goes immediately. It is the heartbeat that catches that stuck socket,
which would otherwise hang until you send the first message.

Practical consequences:

- `goose serve` must listen on `0.0.0.0`, not `127.0.0.1`, and the port must not be
  closed by the host's firewall.
- A VPN that does not give you the home subnet is treated with a route to the
  server's subnet, not with app settings.
- If the server is reachable only by a name from the VPN's DNS — put the IP in the
  server address instead, so you do not depend on the phone's resolver.
- **Check connection** goes to `/status` (on 404, to `/health`), that is, the same
  path the heartbeat uses: a green check means there is a route to the server.
- After a drop, the open chat is topped up through `session/load`, so a turn the
  agent was finishing without the phone is not lost — you see it in full.

## 7. The app icon and "the old logo in the shade"

The icon source is a single one (`ic_launcher_foreground.xml`), and from it
`make icons` generates all PNG densities, the adaptive and monochrome variants, plus
`ic_launcher.png` (in the rounded mask) and `ic_launcher_round.png` (in a circle) —
the rasters are deliberately different, this is not "the old one next to the new
one". It is verified like this (in a release APK the resource paths are shortened by
AGP, so `grep mipmap` over the APK will find nothing — you need `aapt2`):

```bash
$AAPT dump resources out/goose-mobile-*-release.apk | grep -A2 mipmap
$AAPT dump badging out/goose-mobile-*-release.apk | grep application-icon
```

**What the app does with notifications (since 1.2.0).** We deliberately put no
picture into the notification itself: `largeIcon` was removed (see
[decisions.md §19](decisions.md)). Earlier it was rendered from resources on every
notification — that is, the shade always held new art in it, and it is exactly why
the notification and the message logo started arguing. Only `smallIcon` remains
(it is mandatory: without it the notification is not shown at all) and the removal of
all of the app's own notifications when the version changes (`cancelAll()`), so that
the shade is clean after an update.

If the **app icon** in the shade or on the home screen is still the old one, that is
the shell's cache, not the APK. Three reasons, none of which is treated by
rebuilding:

1. **EMUI's PackageManager/launcher cache.** The shade draws the app icon from the
   cache, and `adb install -r` does not invalidate it. What helps, in increasing
   order of reliability: (a) rebooting the phone, (b) deleting the app and installing
   the new APK from scratch. The second way is the surest and costs almost nothing:
   locally in the app live only the server address, the secret key and the settings,
   while all sessions and history are on the server, so after a reinstall the chats
   are where they were. Before deleting, just write down the server address (the
   settings screen) — the app will ask you to enter the key again.
2. **Two different packages.** The debug build is a separate app
   (`app.goose.mobile.debug`) with its own icon. If debug and release stand side by
   side, the shade shows notifications from both, and "the old logo" usually comes
   from the package nobody uses. Delete the extra one.
3. **The notification was never taken down.** The previous build left a notification
   with its own styling; on the first launch of the new version it is removed
   automatically, but if you unlocked the shade before that first launch — swipe it
   away.

A quick check that it is the cache rather than the build: compare the `md5sum` of the
rasters from the APK with what `aapt2 dump resources` returns. If the art in the APK
is new and the shade is old, only a reboot/reinstall treats it.

## 8. Attachments: images and text files

At the bottom of the input card there is a round outlined "plus" button (to the left
of send). It opens the system document picker (SAF), so the gallery, "Files",
Downloads and attachments from messengers all work. No storage permissions are
requested along with it: the system grants temporary access to the chosen file by
itself.

What happens to the file:

| Type | How it goes out |
|---|---|
| PNG/JPEG/WebP/HEIF/GIF/BMP | as a separate image block, after compression |
| text (`.txt`, `.md`, `.json`, `.yaml`, `.kt`, `.py`, `.log`, `.csv`…) | as text inside the message, a block with "📎 name" |
| everything else (PDF, docx, apk, archives) | rejected with the label "unsupported format" |

The limits and what they mean in practice:

- **4 files per message.** More than that only makes sense with a server where you
  control the model's context limits.
- **An image — up to 1280 px on the long side and ~1.2 MB.** A snapshot from the
  phone is squeezed automatically; the chip shows the size already after compression,
  so you can see what the file turned into. Quality for "look at this
  screenshot/photo" does not suffer: the model downscales the input anyway.
- **A text file — up to 200 KB.** Beyond that the model starts losing the beginning,
  and there is no sense in it; trim the file or ask the agent to read it by path on
  the server.

An image in the transcript can be opened at full size with a tap on the thumbnail.

Two limitations you should know in advance:

1. **HEIF from new Huawei phones.** It does not always decode — if the app said it
   "cannot be read", re-save it as JPEG (a screenshot, or "convert" in the gallery).
   This is treated on the model/Android side, not the client's.
2. **After an app restart, your own images in the transcript are shown with the
   `[image]` marker.** This is not a loss: the turn with the image lies on the
   server, the agent remembers it and answers from it. It is just that `session/load`
   replays the history without binary data, and the client has nowhere to show the
   raster a second time.

Voice input and the camera are not connected directly: "plus" means files, and a
photo taken with the camera first becomes a file in the gallery, which is where it is
taken from.

## 9. Dark theme and language

Theme: **Settings → Theme** — light / dark / system. The language is taken from the
system (`en` / `ru`), there is no separate setting for it — as in the other apps.

## 10. What to do if it will not connect

| What you see | Where to look |
|---|---|
| The "not connected" indicator, the connection check is green | the key ran out: the server requires it, the field is empty |
| "the server requires a secret key" | 401 — check `GOOSE_SERVER__SECRET_KEY` on the server |
| A connection error right after `--tls` | the self-signed-certificate check box is off |
| Sessions open, but the list is empty | sessions that were created but are empty are not shown by the server — write a message |
| The connection drops as soon as the screen goes out | the watchdog is switched off by the "Keep connection open" switch (or by the **Stop** button in the notification) — turn it back on in the settings; then the battery allowlist, step 5 |
| A turn starts and breaks off with the phone in a pocket | EMUI battery, step 5: without the allowlist the watchdog's alarm is squeezed to ~15 minutes |
| A turn is running, but there is no watchdog notification | notifications are forbidden (Android 13+) or EMUI's "Launch" control is in the way; meanwhile the watchdog may be working silently — see step 5 |
| The watchdog is there, but the turn still did not finish being written | EMUI killed the process: a wake lock will not survive that, you need "Autostart" (step 5, item 2) |
| The connection "is there", but answers do not arrive and nothing happens | zombie socket after a Wi-Fi/VPN change, step 6; treated by unlocking the screen and by the heartbeat within 60 s |
| The "Reconnecting to the server" notification hangs for minutes | the server is down or the phone is off the network; attempts continue forever (backoff up to 32 s), and in standby mode without the battery allowlist the next attempt may only come after 15 minutes |
| After an update the shade shows the old icon | EMUI icon cache / an old notification / a debug package alongside, step 7 |
| Settings show "Version 0.0.0 · build 1" | the APK was built directly with `gradle`, not with `make`: the build number arrives as `-P` properties from the Makefile |
| A session is missing from the list after being created | that is by design, see [decisions.md §2](decisions.md) |
| `ws://` will not come up on a network with forced HTTPS | cleartext is allowed in the app (`ws://` over LAN is a working scenario), but the network gateway may be cutting it; try `wss://` |

The server log is the fastest point of diagnosis: `goose serve` writes the reason for
a 401 and for a refused handshake.

**In logcat the app writes nothing** — that is deliberate: the secret key and the
session contents must not end up in the shared system log. All diagnostics go by two
legal routes: the error text right in the UI (401/403 are translated into
human-readable strings) and the `Verbose` service events — for instance, "unknown
request from the agent", which show that the server is calling a method the client
does not know.
