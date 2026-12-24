# Live test stand and `make live`

**English** · [Русская версия](../docs_ru/live-stand.md)

The `:acp` unit tests live on the JVM and don't need a server — `make test` works
without a test stand. `LiveGooseTest` is annotated with
`@EnabledIfEnvironmentVariable(named = "GOOSE_LIVE", matches = "1")` and without
that variable it is simply skipped.

## Why TWO servers are needed

One with a key, the second one without. The second one is mandatory: **it is the
only one that exercises the `X-Secret-Key` header** in a real exchange. A run
against a keyless server does not prove that authorization works — it only proves
that the client can speak ACP when nobody asks it to authenticate.

| Port | Mode | Launch command |
|---|---|---|
| 3184 | no key | `env -u GOOSE_SERVER__SECRET_KEY goose serve --host 127.0.0.1 --port 3184 --dangerously-unauthenticated --platform desktop` |
| 3185 | with key | `env GOOSE_SERVER__SECRET_KEY=mobile-live-test-key goose serve --host 127.0.0.1 --port 3185 --platform desktop` |

The `--dangerously-unauthenticated` flag on 3184 is there for clarity; what
actually disables authorization is unsetting the environment variable, not the
flag (see [decisions.md §1](decisions.md)).

⚠️ A shared `goose serve` you did not start yourself (on 3000, say) — do not
touch it: other people's work falls with it. Use your own ports for testing.

## Bringing the stand up

Start them exactly like this, otherwise the processes die together with the shell:

```bash
cd /tmp
setsid nohup env -u GOOSE_SERVER__SECRET_KEY goose serve \
  --host 127.0.0.1 --port 3184 --dangerously-unauthenticated --platform desktop \
  < /dev/null > goose-3184.log 2>&1 & disown

setsid nohup env GOOSE_SERVER__SECRET_KEY=mobile-live-test-key goose serve \
  --host 127.0.0.1 --port 3185 --platform desktop \
  < /dev/null > goose-3185.log 2>&1 & disown
```

Check that both came up and behave differently (that is exactly the point of the
test):

```bash
for p in 3184 3185; do
  printf "%s /health: " $p
  curl -s -o /dev/null -w "%{http_code}\n" --max-time 4 http://127.0.0.1:$p/health
done
# The locked server must answer 401 on /acp without a key, while /status stays 200:
curl -s -o /dev/null -w "3185 /acp without key: %{http_code}\n" \
  -X POST http://127.0.0.1:3185/acp
```

Expected: `200`/`200` and `401`. If the locked server also answers 200, the
environment variable did not get through and the test will lie.

## Run

```bash
cd /path/to/project
make live LIVE_KEY=mobile-live-test-key
```

The `live` target runs `LiveGooseTest` twice: first against `LIVE_URL_OPEN`
(3184, without a key), then against `LIVE_URL_KEYED` (3185) with `GOOSE_LIVE_KEY`.
Both passes use `--rerun`, so that Gradle cannot hand back a cached "green".

Variables: `GOOSE_LIVE`, `LIVE_URL_OPEN`, `LIVE_URL_KEYED`, `LIVE_KEY` — all of
them can be overridden from the environment or from the make command line.

Directly through gradle, if you need a single pass:

```bash
cd /path/to/project/src
GOOSE_LIVE=1 GOOSE_LIVE_URL=http://127.0.0.1:3185 \
GOOSE_LIVE_KEY=mobile-live-test-key \
gradle --console=plain :acp:test --tests 'app.goose.acp.LiveGooseTest' --rerun
```

## `LiveGooseTest` environment variables

| Variable | Default | Meaning |
|---|---|---|
| `GOOSE_LIVE` | *(not set → tests are skipped)* | enable the live run, value `1` |
| `GOOSE_LIVE_URL` | `http://127.0.0.1:3184` | server address |
| `GOOSE_LIVE_KEY` | empty | value of `X-Secret-Key` |
| `GOOSE_LIVE_CWD` | `/tmp` | working directory of the session being created |

## Expected result

6 tests, `6/6 PASSED` in **each** of the two passes. The full `:acp` suite is
60 tests (8 + 28 + 18 + 6) with 0 failures; of those, the 6 live ones run only
with `GOOSE_LIVE=1`.

## What exactly the live run checks

What MockWebServer will never show: that `protocolVersion: 1` is accepted as a
number, that goose 1.64.0 really does return `goose v1.64.0` and the declared
capabilities, that `updatedAt` arrives in the `2026-12-21T23:36:47+00:00` format,
and that a created turn reaches the client. The session-list check is formulated
in terms of sessions **with messages** — an empty session is absent from
`session/list` ([decisions.md §2](decisions.md)).

A separate test runs **an attachment**: it brings up a session, sends
`session/prompt` with an image block (a 4×4 red square, base64 directly in the
test) and requires `stopReason` to be `END_TURN` and the agent's reply to be
non-empty. The run log shows the model's actual answer: on a test stand with a
vision model it is "Red". This is the only check that `promptCapabilities.image=true`
on goose means exactly the block shape the client builds, and not "the capability
was declared, the format is different". The test additionally verifies that after
the turn the session was not left busy.

A separate test runs **settings**: it brings up a session, selects a different
`model` option with a flat `value` and requires a complete fresh `configOptions`
with the selected `currentValue` to come back in the response. The same request
also touches the **nested** form (`{"value":{"value":…}}`) via `rawRequest`: live
goose rejects it, and the test prints the actual response —

```
applied: qwen3.8-flash-next-unsloth-ud-q4_k_xl, settings in response: [provider, mode, model, thinking_effort]
nested value rejected, as expected: Invalid params data did not match any variant of untagged enum SessionConfigOptionValue
```

If goose ever accepts the nested form, the test will not fail, it will print
"ACCEPTED the nested value — the shape can be relaxed". It was this test that
caught the "model selection does not work" bug that the unit tests missed (see
[decisions.md §23](decisions.md)).

The third settings test is the **provider cascade**: it changes `provider` and
looks at whether `model` got re-listed. It deliberately does not count it as a
failure that the server kept the previous provider: a provider without keys is
accepted without an error, and the only honest check is that the value in the
response is confirmed by the server. A real test-stand log where only one endpoint
has keys:

```
provider: custom_strata -> goose, confirmed=custom_strata, model options: 1 -> 1
server kept the previous provider: custom_strata
```

On a test stand with keys the cascade itself is visible as well: a probed
`session/set_config_option` prints the same numbers — `provider` — 95 options,
`model` under the current provider — 1, under `aihubmix` — **140**.
Hence the provider chip in the UI ([decisions.md §24](decisions.md)).

## Full check before release

```bash
make qa    # = test + lint + release
```

`release` additionally runs `zipalign -c -v 4` and `apksigner verify --verbose`;
both steps are skipped with a message if build-tools are not installed.
