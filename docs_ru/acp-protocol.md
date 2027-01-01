# ACP в том виде, как его понимает Goose Mobile

**Русская версия** · [English](../docs_en/acp-protocol.md)

Реализация сервера: `goose serve` (репозиторий [aaif-goose/goose][g], модули
`crates/goose-cli/src/cli.rs` и `crates/goose/src/acp/`). Всё перечисленное ниже
проверено против живого **goose 1.64.0**, а не по спецификации: местами они
расходятся.

[g]: https://github.com/aaif-goose/goose

## Транспорт

ACP — это JSON-RPC 2.0 поверх HTTP/WebSocket. Сервер отдаёт:

| Эндпоинт | Метод | Назначение |
|---|---|---|
| `/acp` | `GET` + upgrade | WebSocket-канал, основной путь |
| `/acp` | `POST` | тот же JSON-RPC одним запросом (клиентом не используется) |
| `/acp` | `DELETE` | закрыть соединение |
| `/status` | `GET` | статус, не требует ACP-рукопожатия |
| `/health` | `GET` | текст `ok` |

Клиент поднимает WebSocket и держит его. `ws://` и `wss://` в настройках
принимаются как есть, `http(s)://` сами превращаются в `ws(s)://`, путь
`/acp` дописывается, если его нет.

**Кодировка кадров**: camelCase, `protocolVersion` — **число** `1` (не строка).

### Заголовки

- `X-Secret-Key: <ключ>` — авторизация. Клиент шлёт его и на upgrade, и на
  `POST`. Альтернатива сервера — `?token=` в query, клиент ей не пользуется.
- `acp-connection-id` / `acp-session-id` — сервер выставляет их в ответе и
  ждёт от клиента. Чтобы браузерный клиент их увидел, они должны быть в
  CORS `expose_headers`; нам они не нужны, OkHttp читает заголовки не глядя на CORS.
- **`Origin` намеренно не отправляем.** OkHttp его не добавляет, а goose при
  отсутствующем Origin проверку пропускает (`enforce_websocket_origin`).
  Если когда-нибудь захотим слать `Origin` — надо будет сверять белый список,
  иначе получим 403 там, где сейчас работает.

### Коды ответов при подъёме

| Код | Что это значит | Как клиент это объясняет |
|---|---|---|
| 200/101 | ок | — |
| 401 | нет ключа или ключ неверный | «сервер требует секретный ключ» |
| 403 | Origin не из белого списка | маловероятно, мы его не шлём |

401 считается **фатальной** ошибкой: переподключаться бессмысленно, пока
пользователь не поправит ключ. 403 и обрыв — recoverable.

## Рукопожатие

```
клиент → initialize { protocolVersion: 1, clientCapabilities, clientInfo }
       ← { protocolVersion, agentInfo, capabilities, authMethods }
[если просит] authenticate { methodId: "goose-provider" }
клиент → session/new { cwd }  →  sessionId
```

`clientCapabilities`, которые объявляем:

```json
{ "fs": { "readTextFile": false, "writeTextFile": false }, "terminal": false }
```

Файловый доступ и терминал выключены: телефон не должен становиться файловой
системой агента. Из-за `fs.readTextFile=false` сервер сам читает файлы и
кладёт содержимое в `embeddedContext`.

Что отвечает goose 1.64.0:

- `agentInfo` — `goose v1.64.0`
- `AgentCapabilities` — `loadSession=true`, `canList=true`, `canDelete=true`,
  `canClose=true`, `image=true`, `embeddedContext=true`
- `authMethods` — один метод, `goose-provider`

Клиент **не** вызывает методы, которых нет в `capabilities`. Например,
`refreshSessions()` сначала смотрит на `canList`, иначе показывает
`err_no_sessions` вместо зависшего запроса на таймауте.

## Методы клиента

Вызываются из `AcpClient.kt` (`:acp`). Таймаут по умолчанию — **30 с**
(`defaultTimeoutMs`), у отдельных методов он задан явно и указан в таблице.

| Метод | Обёртка | Таймаут | Примечание |
|---|---|---|---|
| `initialize` | `initialize()` | 15 с | см. рукопожатие |
| `authenticate` | `authenticate(methodId, env)` | 30 с | `env` — пару ключ/значение, обычно пусто |
| `session/new` | `newSession(cwd)` | | возвращает `sessionId` + снимок |
| `session/load` | `loadSession(id, cwd)` | | переигрывает историю, причём **до** ответа — см. ниже |
| `session/list` | `listSessions(cwd?, cursor?)` | | постранично через `nextCursor`, см. ниже |
| `session/delete` | `deleteSession(id)` | | |
| `session/close` | `closeSession(id)` | notification | ответа нет |
| `session/cancel` | `cancel(id)` | notification | отмена текущего хода; **снимает и чужой ход** — см. «Ход с другого клиента» |
| `session/prompt` | `prompt(id, blocks)` | **без таймаута** | долгий ход |
| `session/set_mode` | `setMode(id, modeId)` | | |
| `session/set_config_option` | `setConfigOption` / `setConfigBool` | | скаляр в `value`, см. «Настройки сессии» |
| `_goose/unstable/session/info` | `sessionSignals(id)` / `sessionWorkingDir(id)` | 30 с | `cwd` и сигналы хода (`_meta.messageCount`, `_meta.goose.activeRunId`), см. ниже |
| `_goose/unstable/session/working-dir/update` | `updateWorkingDir(id, dir)` | 30 с | смена рабочей директории живой сессии |
| `_goose/unstable/session/export` | `userMessageMarks(id)` | 30 с | JSON сессии строкой, см. «Экспорт и откат истории» |
| `_goose/unstable/session/conversation/truncate` | `truncateConversation(id, from)` | 30 с | удаляет записи с `created >= from` |
| *(любой)* | `rawRequest(method, params, timeoutMs)` | переопределяемый | для всего остального |

`session/prompt` идёт с `timeoutMs = null` намеренно: ход агента с инструментами
может идти минутами, и обрывать его по таймеру — значит врать пользователю.
Отменяется он отдельно, через `session/cancel`.

### Блоки контента в `session/prompt`

`prompt(id, blocks)` принимает массив `ContentBlock`. Goose 1.64.0 объявляет
`image=true` в `promptCapabilities`, и форма image-блока проверена живьём
(`LiveGooseTest`, «live server accepts an image block in prompt»):

```json
{ "type": "image", "mimeType": "image/png", "data": "<base64 без переносов>" }
```

Три блока, которыми оперирует клиент:

| Блок | Конструктор | Когда |
|---|---|---|
| `text` | `textBlock(text)` | текст сообщения |
| `image` | `imageBlock(PromptImage(base64, mimeType))` | картинка-вложение |
| *(текст с встроенным файлом)* | тот же `text`, но с fence'ом | текстовый файл-вложение |

`AcpClient.blocksOf(text, images)` собирает порядок: **текст первым, потом
картинки** — так агент читает вопрос до того, как увидит изображение. Пустой или
полностью из пробелов текст в массив не попадает: сообщение «только картинка»
законно, а пустой текстовый блок сервер передаёт модели как мусор.

`PromptImage` требует непустых `base64` и `mimeType` (`require` в `init`) —
пустой image-блок goose принимает, а модель отвечает невнятицей, поэтому дешевле
отловить это на клиенте.

Про `resource` / `resource_link`: ACP описывает и их, но мы не пользуемся.
`resource` — это ссылка, которую агент должен прочитать сам, у нас
`fs.readTextFile=false`; `embeddedContext` сервер формирует из своих чтений, а не
по нашей просьбе. Проверенного живьём формата «приложи файл к ходу» кроме text +
image нет, а слепой эксперимент стоил бы падения хода. Текстовые вложения
поэтому едут **внутри** текстового блока:

````
📎 config.yaml (application/yaml)
```
…содержимое…
```
````

Fence подбирается длиннее самой длинной цепочки обратных кавычек в теле
(`fenceFor`), иначе файл с ``` внутри разорвёт блок.

**Ограничение replay.** При `session/load` сервер переигрывает историю, и для
image-блока присылает `type: "image"` без поля `data` (или с `uri`). Наш декодер
в этом случае ставит маркер `[изображение]` (`Models.kt`, `contentBlockText`).
Картинки собственных прошлых сообщений лента после перезапуска не показывает —
виден только маркер. Это ограничение протокола на стороне сервера, а не потерянные
данные: ход с картинкой сервер помнит и агент её видит.

### session/list и пустые сессии

У goose `only_sessions_with_messages=true` и `SESSION_LIST_PAGE_SIZE=50`.
Практическое следствие, об которое мы споткнулись: **свежесозданная пустая
сессия в списке отсутствует**. Она появляется только после первого сообщения.

Второе следствие того же `SESSION_LIST_PAGE_SIZE` — страницы. Когда записей
больше 50, ответ несёт `nextCursor`; без него в руках у клиента ровно первая
пятидесятка, и «пропавший» чат выглядит потерянным. Обёртка `listSessions`
возвращает `SessionListPage(sessions, nextCursor)`, курсор шлётся только когда он
не пустой, а `GooseConnection.refreshSessions()` идёт по курсорам до
`SESSION_PAGES_MAX = 20` страниц и останавливается, если сервер вернул тот же
курсор, что мы послали (топтание на месте). Подробности —
[decisions.md §37](decisions.md).

Поэтому список сессий — не источник истины про «что открыто прямо сейчас»:
свежую сессию клиент держит у себя и поднимает её в списке сам
(`touchSession`), а не ждёт, пока сервер её покажет.

Формат `updatedAt` у живого сервера — chrono с точностью до секунды и
смещением: `2026-12-21T23:36:47+00:00`.

### Рабочая директория сессии: `_goose/unstable/…`

`session/new` и `session/load` берут `cwd`, но не умеют его менять: открытому
чату путь выдаётся один раз. В goose 1.64.0 есть метод вне стабильной части
протокола (имя начинается с `_goose/unstable/`), и он меняет директорию **живой**
сессии — без пересоздания и без повторного `session/load`. Замеры сделаны
непосредственно против `ws://127.0.0.1:3000/acp` живого сервера.

| Метод | params | Успешный ответ |
|---|---|---|
| `_goose/unstable/session/working-dir/update` | `{"sessionId": …, "workingDir": "…"}` | `{}` |
| `_goose/unstable/session/info` | `{"sessionId": …}` | `{"session": {sessionId, cwd, title, updatedAt, _meta}}` |

В `_meta` у записи сессии, кроме прочего, живут два поля, на которых держится
наблюдение за чужим ходом: `messageCount` (число записей в истории) и
`goose.activeRunId` (идентификатор идущего прогона; пустая строка — прогона нет).

Что показал прогон и что из этого следует для клиента:

- **Поля строго camelCase.** `working_dir` и `workingDir` — не синонимы: с
  первым сервер отвечает `-32602 Invalid params / missing field workingDir`,
  с `session_id` — `missing field sessionId`.
- **Существование пути проверяет сервер.** Несуществующая директория — тот же
  `-32602`, но с `data: "invalid directory path"`. Тот же ответ даёт
  `session/new` с неверным `cwd`, поэтому у клиента один переводчик ошибок на
  смену пути и на создание чата. Клиент своей валидацией не пользуется, кроме
  проверки «путь абсолютный».
- **`capabilities` не помогает.** На goose 1.64.0 `initialize` отвечает
  `agentInfo {name: goose, version: 1.64.0}` и `capabilities: {}` — пустой
  объект. Флага «я умею менять директорию» нет, поэтому про поддержку узнаём
  только из ответа: старый сервер отвечает `-32601 METHOD_NOT_FOUND`.
- **`session/info` — авторитетный `cwd`.** `session/list` несёт тот же путь, но
  это снимок на момент запроса; если чат открыт давно и каталог у него сменили из
  другого клиента, спрашивать надо сервер. Клиент берёт путь из `session/list`
  (он уже приезжает при входе) и только при его отсутствии дергает
  `session/info`.
- **`session/info` — ещё и сигналы хода.** `messageCount` меняется по мере роста
  истории (во время хода с инструментами промерено 1 → 3 → 5 → 7 → 9),
  `goose.activeRunId` непустой, пока прогон жив. Это единственное дёшево читаемое
  окно в чужой ход: полная перезагрузка истории на каждый опрос стоила бы десятки
  мегабайт. `sessionSignals(id)` в `AcpClient.kt` читает ровно эти поля и ничего
  не выдумывает: пустая строка в `activeRunId` — не ход.
- **В сессию с активным прогоном второй `prompt` не проходит.** Ответ приходит за
  0,0 с: `-32602 Invalid params`, а в `data` —
  `session already has active run \`run_…\`; use _goose/unstable/session/steer`.
  Клиент на это опирается: отказ происходит до отправки — `send()` говорит, что в
  чате уже идёт задача с другого клиента, а строка остаётся в поле; текст ошибки
  переведён в `explainDrop` на случай гонки.

Листинга файловой системы ни в стабильной части, ни в unstable нет:
`_goose/unstable/tools/list` отдаёт инструменты агента (46 КБ JSON на 1.64.0), а
не содержимое папок. Метода «показать каталог» в ACP нет вовсе — см.
[decisions.md §31](decisions.md), почему клиент из-за этого не ходит по серверу.

### Экспорт и откат истории: `session/export` и `conversation/truncate`

Нужны для правки собственного сообщения (§36): чтобы переиграть ход заново, надо
удалить из истории старый вопрос и всё, что было после него. Оба метода из
`_goose/unstable/`, промерены живым goose 1.65.0.

| Метод | params | Успешный ответ |
|---|---|---|
| `_goose/unstable/session/export` | `{"sessionId": …}` | `{"data": "<JSON сессии строкой>"}` |
| `_goose/unstable/session/conversation/truncate` | `{"sessionId": …, "truncateFrom": <unix seconds>}` | `{}` |

Два места, где легко ошибиться:

- `export` отвечает **строкой**, а не объектом: `data` надо парсить вторично.
  Внутри — `conversation`, массив записей с ключами `content`, `created`, `id`,
  `metadata`, `role`.
- `truncateFrom` — это `created` из той же записи, то есть **секунды**, а не
  миллисекунды и не id. Сервер удаляет записи с `created >= truncateFrom`
  (замер: 9 записей → `truncate(1798762215)` → 6, первые два хода целы).

`metadata` различает реплики, которые на вид одинаковые:

| Кто | `metadata` |
|---|---|
| настоящий вопрос пользователя | `{"userVisible": true, "agentVisible": true}` |
| инжектированный `<turn-context>` | `{"userVisible": false, "agentVisible": true, "turnContext": true}` |
| ответ ассистента | `{"userVisible": true, "agentVisible": true, "inference": …, "usage": …}` |

Отсюда правило, по которому клиент считает «вопросы»: `role == "user"` **и**
`userVisible != false`, и первым `content`-блоком идёт `type == "text"`. Без
фильтра `userVisible` счётчик вопросов разъехался бы с экраном на каждом ходе:
`<turn-context>` сервер пишет как реплику пользователя.

Гранулярность отката — секунда. Если прежний ответ агента попал в ту же секунду,
что и правленный вопрос, он удалён вместе с ним; гранулярнее нечем — `created` у
записей целочисленный.

### `session/load` переигрывает историю ДО ответа

Факт, на котором мы обожглись и который стоит знать всякому, кто пишет к goose
транспорт: весь реплей приезжает **до** ответа на сам `session/load`. Типичный
цикл ожидания

```python
while True:
    msg = recv()
    if msg["id"] == mid:
        return msg          # уведомления мимо
```

молча выбрасывает реплей, и выглядит это ровно как «сервер ничего не
переигрывает». Прогон с collects-подходом (сохраняем всё, что не ответ) на сессии
из двух ходов:

```
до ответа прилетело:   6   # 2×user_message_chunk, 2×agent_thought_chunk, 2×agent_message_chunk
после ответа прилетело: 2   # usage_update, available_commands_update
ключи ответа load:      ['modes', 'configOptions', '_meta']
```

Практические следствия: слушатель `session/update` обязан быть подключён **до**
вызова `session/load`, а ответ не является границей, после которой можно
«считать, что история загрузилась» — её надо считать по пришедшим чанкам.

Второй прогон, уже на сессии, у которой откатом срезали хвост: реплей отдаёт
ровно оставшиеся записи (6 записей → 2+2+2 чанка). То есть `truncate` не ломает
повторное открытие чата — важно для §29 («чат открывается на последнем
сообщении») и для правки из §36.

## Настройки сессии: `session/set_config_option`

Единственный способ сменить модель, провайдера и «силу мысли». Параметры:
`sessionId`, `configId` и **скалярный `value`**.

```json
{"jsonrpc":"2.0","id":7,"method":"session/set_config_option",
 "params":{"sessionId":"20260101_4","configId":"model","value":"gpt-6.2-sol"}}
```

Ответ — **полный свежий список `configOptions`**, а не «ок»:

```json
{"jsonrpc":"2.0","id":7,"result":{"configOptions":[
  {"id":"provider","type":"select","currentValue":"aihubmix","options":[...]},
  {"id":"mode","type":"select","currentValue":"auto","options":[...]},
  {"id":"model","type":"select","currentValue":"gpt-6.2-sol","options":[...]},
  {"id":"thinking_effort","type":"select","currentValue":"off","options":[...]}
]}}
```

### Значение обязано быть плоским

Вложенная форма `{"value":{"value":"…"}}` сервер отвергает на десериализации,
и это был первый баг выбора модели в клиенте (1.2.0 → 1.3.0):

```json
{"code":-32602,"message":"Invalid params","data":{
  "error":"data did not match any variant of untagged enum SessionConfigOptionValue",
  "phase":"deserialization"}}
```

Формула: `value` — строка (для `type == "boolean"` — `true`/`false`). Никаких
обёрток. Живое подтверждение держит тест
`live server accepts a flat config option value` (`:acp`), он же печатает, если
goose когда-нибудь примет вложенный вид — тогда ограничение можно снять.

### Настройки каскадом: провайдер важнее модели

Замер на живом стенде (goose 1.64.0, один подключенный кастомный endpoint):

| Что | variants |
|---|---|
| `provider` | **95** |
| `model` при `provider=custom_strata` | **1** |
| `model` при `provider=aigateway` | 1 (`unset`) |
| `model` при `provider=aihubmix` | **140** |

То есть «выбор модели» на сервере с одним endpoint'ом выглядит как неработающая
кнопка: в списке одна позиция. Настоящий выбор живёт на уровень выше — смена
`provider` перечисляет `model` в ответе тем же запросом. Отдельного уведомления
«список моделей изменился» протокол не даёт, поэтому клиент обязан брать
`configOptions` из ответа на `set_config_option`, а не из старого снимка.

Отсюда два решения в UI: рядом с чипом модели стоит **чип провайдера**
(`showProviderPicker`), а при единственном варианте модели чип модели не делает
вид, что сломался, — подсказывает сменить провайдера (`model_single_hint`).

### Сервер вправе не применить настройку — молча

Провайдер без ключей не отвергается ошибкой: запрос проходит, `result` приходит
нормальный, но в нём `currentValue` остаётся **прежним**. Живой прогон:

```
провайдер: custom_strata -> goose, подтверждено=custom_strata, вариантов модели: 1 -> 1
сервер оставил прежнего провайдера: custom_strata
```

Значит «отправили — значит применилось» здесь неверно. `chooseConfigOption`
возвращает значение, **подтверждённое сервером** (`Result<String?>`), и клиент,
если оно не совпало с запрошенным, честно говорит
«Сервер оставил прежнее значение: … здесь недоступен» вместо галочки.
`mergeConfigOptions` тоже не подставляет отправленное значение в снимок — только
то, что приехало из ответа (подстраховка остаётся лишь на случай пустого ответа).

### Ответ может прийти без `options`

Если сервер вернул опцию с пустым `options` (например, перечисление считает не
нужным), клиент сохраняет прежний список вариантов этого `configId` —
иначе чип мгновенно обескровится до одной позиции. Логика в
`mergeConfigOptions` (`GooseConnection.kt`).

## Сообщения от агента

### `session/update` (notification)

Один поток, внутри discriminated by `sessionUpdate`. Что понимает клиент
(`Update.decode`):

| `sessionUpdate` | В модель |
|---|---|
| `user_message_chunk` | `Update.UserText` |
| `agent_message_chunk` | `Update.AgentText` |
| `agent_thought_chunk` | `Update.Thought` |
| `tool_call`, `tool_call_update` | `Update.Tool` |
| `plan`, `plan_update`, `plan_removed` | `Update.Plan` (`removed` → пустой список) |
| `current_mode_update` | `Update.Modes` |
| `config_option_update` | `Update.ConfigOptions` |
| `available_commands_update` | `Update.Commands` |
| `usage_update` | `Update.TokenUsage` |
| `session_info_update` | `Update.Info` (заголовок, `updatedAt`) |
| `*(неизвестное)*` | `Update.Skipped(kind)` |

Неизвестный `kind` — **не ошибка**. Протокол расширяется, клиент обязан пережить
новое поле и тихо его проглотить (тип `Skipped` существует именно для этого, и
он покрыт тестом).

### Ход с другого клиента: рассылки нет

Прозвучало живьём на goose 1.65.0: если тот же `goose serve` держат два клиента и
второй открыл ту же сессию (`session/load` прошёл), сервер **не** шлёт второму
`session/update` от чужого `session/prompt`. События уходят только тому, кто вызвал
prompt. Метода «подписаться» нет: `session/live` — `-32601 METHOD_NOT_FOUND`, и в
стабильной части протокола про слепое наблюдение ничего нет.

Отсюда два следствия. Первое: ходить за правдой надо в
`_goose/unstable/session/info` (сигналы выше) — это единственный работающий
межклиентский примитив, и он опрос, а не подписка. Второе: `session/cancel` —
уведомление без привязки к автору, поэтому оно отменяет и чужой ход (в прогоне
второй клиент снял задачу первого, тот получил `stopReason: cancelled`). Клиент
использует это только по явной кнопке «Остановить»: молча отменять чужую работу
нельзя. Разбор — [decisions.md §39](decisions.md).

### `session/request_permission` (запрос, ждёт ответа)

Агент останавливается и ждёт. Приходит `PermissionRequest` с `requestId`
(id JSON-RPC-запроса), `sessionId`, описанием инструмента и списком опций.
Ответ — `answerPermission(requestId, optionId)`, где `optionId = null`
означает «отвергнуть».

Если в настройках включено «авто-подтверждать», клиент сам выбирает опцию
нужного `kind` и не показывает диалог.

### Поток `AcpEvent`

UI подписан на один `SharedFlow` (`AcpClient.events`), а не на несколько:

`Connected` · `Disconnected(reason, fatal, retryInMs)` · `TurnStarted` ·
`TurnEnded(reason, usage)` · `TurnFailed(message, code)` · `SessionUpdate` ·
`PermissionNeeded` · `ReplayStarted` / `ReplayFinished` · `Verbose`.

`Replay*` обрамляют переигровку истории при `session/load`, чтобы чат не
мигал halfway. У `ReplayFinished` есть `aborted`: на ошибке или обрыве он `true`,
и ленту в этом случае не подменяют — недоигранный проигрыш не должен притворяться
историей (§37).

`Disconnected` при активном ходе не дублирует ошибку: `TurnFailed` уже
показал причину, и второй тост поверх был бы шумом.

## Что специально не реализовано

`elicitation` (агент просит у пользователя ввод) и `terminal/*` (агент открывает
псевдотерминал на клиенте). Оба объявляются способностями на `initialize`, мы их
не заявляем — значит сервер их не зовёт. Подробности и цена —
[roadmap.md](roadmap.md).

Из unstable не реализован `_goose/unstable/session/steer` (подмешать текст в
идущий ход): форма параметров в документации не описана, он требует `expectedRunId`
и старый вопрос не отменяет. Задача «исправить вопрос и запустить заново» решается
правкой с откатом истории (§36), а не подмешиванием.
