# Live-стенд и `make live`

**Русская версия** · [English](../docs_en/live-stand.md)

Юнит-тесты `:acp` живут на JVM и сервера не требуют — `make test` работает без
стенда. `LiveGooseTest` помечен `@EnabledIfEnvironmentVariable(named =
"GOOSE_LIVE", matches = "1")` и без этой переменной просто пропускается.

## Почему нужны ДВА сервера

Один с ключом, второй без. Второй обязателен: **только он проверяет заголовок
`X-Secret-Key`** в реальном обмене. Прогон против сервера без ключа не доказывает,
что авторизация работает, — он доказывает только то, что клиент умеет говорить по
ACP, когда его не спрашивают.

| Порт | Режим | Команда запуска |
|---|---|---|
| 3184 | без ключа | `env -u GOOSE_SERVER__SECRET_KEY goose serve --host 127.0.0.1 --port 3184 --dangerously-unauthenticated --platform desktop` |
| 3185 | с ключом | `env GOOSE_SERVER__SECRET_KEY=mobile-live-test-key goose serve --host 127.0.0.1 --port 3185 --platform desktop` |

Флаг `--dangerously-unauthenticated` на 3184 — для наглядности, реально авторизацию
отключает снятие переменной окружения, а не флаг (см.
[decisions.md §1](decisions.md)).

⚠️ Общий `goose serve`, поднятый не вами (например, на 3000), не трогать: вместе
с ним падает чужая работа. Для тестов — свои порты.

## Поднятие

Запускать именно так, иначе процесс умрёт вместе с оболочкой:

```bash
cd /tmp
setsid nohup env -u GOOSE_SERVER__SECRET_KEY goose serve \
  --host 127.0.0.1 --port 3184 --dangerously-unauthenticated --platform desktop \
  < /dev/null > goose-3184.log 2>&1 & disown

setsid nohup env GOOSE_SERVER__SECRET_KEY=mobile-live-test-key goose serve \
  --host 127.0.0.1 --port 3185 --platform desktop \
  < /dev/null > goose-3185.log 2>&1 & disown
```

Проверка, что оба поднялись и ведут себя по-разному (это и есть суть теста):

```bash
for p in 3184 3185; do
  printf "%s /health: " $p
  curl -s -o /dev/null -w "%{http_code}\n" --max-time 4 http://127.0.0.1:$p/health
done
# Закрытый должен ответить 401 на /acp без ключа, а /status остаться 200:
curl -s -o /dev/null -w "3185 /acp без ключа: %{http_code}\n" \
  -X POST http://127.0.0.1:3185/acp
```

Ожидаем `200`/`200` и `401`. Если на закрытом тоже 200 — переменная окружения не
дошла, тест будет врать.

## Прогон

```bash
cd /путь/к/проекту
make live LIVE_KEY=mobile-live-test-key
```

Цель `live` прогоняет `LiveGooseTest` дважды: сначала против `LIVE_URL_OPEN`
(3184, без ключа), затем против `LIVE_URL_KEYED` (3185) с `GOOSE_LIVE_KEY`.
Оба прохода с `--rerun`, чтобы Gradle не выдал закэшированный «зелёный».

Переменные: `GOOSE_LIVE`, `LIVE_URL_OPEN`, `LIVE_URL_KEYED`, `LIVE_KEY` — все
переопределяются из окружения или из командной строки make.

Прямо через gradle, если нужен один проход:

```bash
cd /путь/к/проекту/src
GOOSE_LIVE=1 GOOSE_LIVE_URL=http://127.0.0.1:3185 \
GOOSE_LIVE_KEY=mobile-live-test-key \
gradle --console=plain :acp:test --tests 'app.goose.acp.LiveGooseTest' --rerun
```

## Переменные окружения `LiveGooseTest`

| Переменная | По умолчанию | Смысл |
|---|---|---|
| `GOOSE_LIVE` | *(не задана → тесты пропущены)* | включить живой прогон, значение `1` |
| `GOOSE_LIVE_URL` | `http://127.0.0.1:3184` | адрес сервера |
| `GOOSE_LIVE_KEY` | пусто | значение `X-Secret-Key` |
| `GOOSE_LIVE_CWD` | `/tmp` | рабочий каталог создаваемой сессии |

## Ожидаемый результат

6 тестов, `6/6 PASSED` в **каждом** из двух проходов. Полный набор `:acp` —
60 тестов (8 + 28 + 18 + 6), 0 провалов; из них 6 живых — только с `GOOSE_LIVE=1`.

## Что именно проверяет живой прогон

То, чего MockWebServer не покажет: что `protocolVersion: 1` принимается как
число, что goose 1.64.0 действительно отдаёт `goose v1.64.0` и объявленные
способности, что `updatedAt` приходит в формате `2026-12-21T23:36:47+00:00`, и
что созданный ход доходит до клиента. Проверка списка сессий формулируется через
сессии **с сообщениями** — пустая сессия в `session/list` отсутствует
([decisions.md §2](decisions.md)).

Отдельный тест прогоняет **вложение**: поднимает сессию, шлёт `session/prompt` с
image-блоком (красный квадрат 4×4, base64 прямо в тесте) и требует, чтобы
`stopReason` был `END_TURN`, а ответ агента — непустым. В логе прогона видно
фактический ответ модели: на стенде с vision-моделью это «Красный». Это единственная
проверка, что `promptCapabilities.image=true` у goose означает ровно ту форму
блока, которую строит клиент, а не «способность объявили, формат другой».
Тест дополнительно сверяет, что после хода сессия не осталась занятой.

Отдельный тест прогоняет **настройки**: поднимает сессию, выбирает другой
вариант `model` плоским `value` и требует, чтобы в ответе приехал полный свежий
`configOptions` с выбранным `currentValue`. Тем же запросом тест трогает
**вложенную** форму (`{"value":{"value":…}}`) через `rawRequest`: живой goose её
отвергает, и тест печатает фактический ответ —

```
применено: qwen3.8-flash-next-unsloth-ud-q4_k_xl, настроек в ответе: [provider, mode, model, thinking_effort]
вложенный value отвергнут, как и ожидалось: Invalid params data did not match any variant of untagged enum SessionConfigOptionValue
```

Если goose когда-нибудь примет вложенный вид, тест не упадёт, а напишет
«ПРИНЯЛ вложенный value — форму можно ослабить». Именно этот тест поймал баг
«не работает выбор модели», который юнит-тесты пропускали (см.
[decisions.md §23](decisions.md)).

Третий тест про настройки — **каскад провайдера**: меняет `provider` и смотрит,
перечислился ли `model`. Он принципиально не считает падением то, что сервер
оставил прежнего провайдера: провайдер без ключей принимается без ошибки, и
единственная честная проверка — что значение в ответе подтверждено сервером.
Реальный лог стенда, где ключи есть только у одного endpoint'а:

```
провайдер: custom_strata -> goose, подтверждено=custom_strata, вариантов модели: 1 -> 1
сервер оставил прежнего провайдера: custom_strata
```

На стенде с ключами виден и сам каскад — прозондированный `session/set_config_option`
печатает те же цифры: `provider` — 95 вариантов, `model` при текущем
провайдере — 1, при `aihubmix` — **140**. Отсюда чип провайдера в UI
([decisions.md §24](decisions.md)).

## Полный контроль перед выдачей

```bash
make qa    # = test + lint + release
```

`release` дополнительно делает `zipalign -c -v 4` и `apksigner verify --verbose`;
оба шага пропускаются с сообщением, если build-tools не установлены.
