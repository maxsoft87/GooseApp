#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Воспроизводимая подготовка окружения для Goose Mobile.
#
# Делает: JDK-проверка -> cmdline-tools (если нет) -> лицензии ->
# platforms;android-34 + build-tools;34.0.0 + platform-tools -> Gradle 8.9 ->
# src/local.properties -> контрольная проверка.
#
# Скрипт идемпотентен: повторный запуск ничего не ломает и докачивает только
# то, чего не хватает. Все пути и версии переопределяются переменными.
#
#   ./tools/setup-android-sdk.sh
#   ANDROID_HOME=/opt/android-sdk ./tools/setup-android-sdk.sh
#
# ПРО СЕТЬ. К dl.google.com IPv6-маршрут рвётся чаще, чем IPv4, поэтому
# качаем через `curl -4`. Если на вашей машине IPv4 наоборот нет (чистый
# IPv6-стенд), поставьте CURL_FORCE_IPV6=1 и скрипт пойдёт без флага.
# Скачивание ретраится, так что оборванный коннект — это «попробовать ещё
# раз», а не ошибка.
# ---------------------------------------------------------------------------
set -euo pipefail

# --- Настройки (всё переопределяется из окружения) -------------------------
ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
TOOLS_VERSION="${TOOLS_VERSION:-11076708}"          # commandlinetools-linux-<build>_latest.zip
GRADLE_VERSION="${GRADLE_VERSION:-8.9}"             # AGP 8.5.2 требует Gradle >= 8.6
# Gradle кладём вне дерева проекта — в каталог, который переживает пересоздание
# окружения разработки. Если держать его в ~/tools, а домашний каталог не
# сохраняется, то через неделю `make` падает с «gradle: not found», и 130 МБ
# приходится качать заново. ~/.local/share — принятое место для несъёмных
# инструментов.
TOOLS_DEST="${TOOLS_DEST:-$HOME/.local/share/goose-tools}"
COMPILE_SDK="${COMPILE_SDK:-34}"
BUILD_TOOLS="${BUILD_TOOLS:-34.0.0}"
MINIMAL_JDK="${MINIMAL_JDK:-17}"
CURL_FORCE_IPV6="${CURL_FORCE_IPV6:-0}"
# sdkmanager и Gradle ходят в сеть из JVM, и там IPv6 ломается так же: sdkmanager
# без явного IPv4 отвечает «Failed to connect to remote repository», хотя curl в это
# время проходит. Для curl есть CURL_FORCE_IPV6 выше, для JVM — этот флаг.
PREFER_IPV4="${PREFER_IPV4:-1}"

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
project_root="$(dirname "$here")"
gradle_root="$project_root/src"

say() { printf '\n\033[1m==> %s\033[0m\n' "$*"; }
warn() { printf '    \033[33m!\033[0m %s\n' "$*"; }
ok() { printf '    \033[32m✓\033[0m %s\n' "$*"; }
die() { printf '\n\033[31mОШИБКА:\033[0m %s\n' "$*" >&2; exit 1; }

if [[ "$PREFER_IPV4" == "1" ]]; then
    export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Djava.net.preferIPv4Stack=true"
fi

# --- Скачивание -------------------------------------------------------------
# curl есть почти везде (7.88+), wget может не быть.
fetch() {
    local url="$1" dest="$2" attempt=1 max=5
    local -a flags=(--fail --location --connect-timeout 20 --retry 3
                    --retry-delay 2 --show-error --silent)
    # -4 держим по умолчанию: к dl.google.com IPv6-маршрут рвётся чаще.
    [[ "$CURL_FORCE_IPV6" == "1" ]] || flags+=(-4)
    while :; do
        if curl "${flags[@]}" --output "$dest.part" "$url"; then
            mv -f "$dest.part" "$dest"
            return 0
        fi
        rm -f "$dest.part"
        if (( attempt >= max )); then
            warn "не скачалось за $max попыток: $url"
            return 1
        fi
        warn "попытка $attempt сорвалась, повторяю через 3 с (маршрут к google нестабилен)"
        sleep 3
        ((attempt++))
    done
}

# --- 1. JDK -----------------------------------------------------------------
say "JDK"
command -v java >/dev/null 2>&1 || die "java не найден. Поставьте JDK $MINIMAL_JDK+ (у нас /opt/java/current)."
# java -version с выставляемым JAVA_TOOL_OPTIONS печатает сверху «Picked up ...»,
# поэтому первую строку брать нельзя — версию ищем по шаблону.
java_line="$(java -version 2>&1 | grep -v '^Picked up ' | head -1)"
java_major="$(sed -E 's/.*version "([0-9]+).*/\1/' <<<"$java_line")"
[[ "$java_major" =~ ^[0-9]+$ ]] || die "не удалось прочитать версию JDK из: $java_line"
(( java_major >= MINIMAL_JDK )) || die "нужен JDK >= $MINIMAL_JDK, найден $java_major ($java_line)"
ok "JDK $java_major: $(command -v java)"
# JAVA_HOME нужен sdkmanager, если он запущен из-под jre-only окружения.
if [[ -z "${JAVA_HOME:-}" ]]; then
    JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
    export JAVA_HOME
    ok "JAVA_HOME подставлен: $JAVA_HOME"
fi

# --- 2. Каталог SDK и cmdline-tools ----------------------------------------
say "Android SDK: $ANDROID_HOME"
mkdir -p "$ANDROID_HOME/cmdline-tools"
SDKMANAGER="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"

if [[ -x "$SDKMANAGER" ]]; then
    ok "sdkmanager уже установлен"
else
    # В старых распаковках каталог называется просто cmdline-tools — android
    # требует именно latest/, иначе sdkmanager не находит свой ресурс.
    if [[ -x "$ANDROID_HOME/cmdline-tools/bin/sdkmanager" ]]; then
        warn "переношу cmdline-tools -> cmdline-tools/latest (так требует sdkmanager)"
        mkdir -p "$ANDROID_HOME/cmdline-tools/latest"
        find "$ANDROID_HOME/cmdline-tools" -maxdepth 1 -mindepth 1 \
            ! -name latest -exec mv {} "$ANDROID_HOME/cmdline-tools/latest/" \;
    fi
fi

if [[ ! -x "$SDKMANAGER" ]]; then
    zip="/tmp/commandlinetools-linux-${TOOLS_VERSION}_latest.zip"
    url="https://dl.google.com/android/repository/commandlinetools-linux-${TOOLS_VERSION}_latest.zip"
    say "Ставлю cmdline-tools $TOOLS_VERSION"
    # Сообщение die обязательно в этой же строке (или через \): перенос без
    # обратного слэша сделал бы из текста отдельную команду.
    [[ -f "$zip" ]] || fetch "$url" "$zip" \
        || die "не смог скачать cmdline-tools. Если режет IPv6 — CURL_FORCE_IPV6=1,
                либо скачайте $url вручную в $zip и запустите скрипт снова."
    tmp="$(mktemp -d)"
    unzip -q "$zip" -d "$tmp"
    rm -rf "$ANDROID_HOME/cmdline-tools/latest.tmp"
    mv "$tmp/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest.tmp"
    rm -rf "$ANDROID_HOME/cmdline-tools/latest"
    mv "$ANDROID_HOME/cmdline-tools/latest.tmp" "$ANDROID_HOME/cmdline-tools/latest"
    rm -rf "$tmp"
    [[ -x "$SDKMANAGER" ]] || die "sdkmanager так и не появился в $ANDROID_HOME/cmdline-tools/latest/bin"
    ok "cmdline-tools на месте"
fi

export ANDROID_HOME ANDROID_SDK_ROOT="$ANDROID_HOME"

# --- 3. Лицензии ------------------------------------------------------------
say "Лицензии SDK"
# `yes` нужен, чтобы sdkmanager не спросил «Accept? (y/N)» в неинтерактивном
# прогоне. Но sdkmanager, которому нечего читать, закрывает stdin, и `yes`
# умирает по SIGPIPE: с pipefail конвейер выглядит упавшим (141), хотя sdkmanager
# отработал нормально. Статус поэтому читаем только от sdkmanager.
run_sdkmanager() {
    local status=0
    (set -o pipefail; yes 2>/dev/null | "$SDKMANAGER" "$@") || status=$?
    # 128+13 — SIGPIPE от `yes`, не ошибка установки.
    if (( status == 141 )); then return 0; fi
    return "$status"
}

# yes | sdkmanager --licenses — стандартный способ принять всё разом; без этого
# следующий шаг падает с "Accept? (y/N)" в неинтерактивном прогоне.
if run_sdkmanager --licenses >/dev/null 2>&1; then
    ok "лицензии приняты"
else
    warn "не все лицензии приняты автоматически (обычно дело в сети) — ниже sdkmanager спросит сам"
fi

# --- 4. Платформа и build-tools --------------------------------------------
say "Пакеты SDK: platforms;android-$COMPILE_SDK, build-tools;$BUILD_TOOLS, platform-tools"
packages=(
    "platforms;android-$COMPILE_SDK"
    "build-tools;$BUILD_TOOLS"
    "platform-tools"
)
if ! run_sdkmanager "${packages[@]}"; then
    die "sdkmanager не довёл пакеты до конца. Пересоберите с повтором: маршруту к
         dl.google.com нужны повторы. Можно докачать вручную:
           $SDKMANAGER '${packages[0]}'"
fi
[[ -d "$ANDROID_HOME/platforms/android-$COMPILE_SDK" ]] || die "platforms/android-$COMPILE_SDK не появился"
[[ -x "$ANDROID_HOME/build-tools/$BUILD_TOOLS/aapt2" ]] || die "build-tools/$BUILD_TOOLS/aapt2 не появился"
ok "платформа и build-tools на месте"

# --- 5. Gradle --------------------------------------------------------------
say "Gradle $GRADLE_VERSION -> $TOOLS_DEST"
GRADLE_BIN="$TOOLS_DEST/gradle-$GRADLE_VERSION/bin/gradle"
if [[ ! -x "$GRADLE_BIN" && -x "$HOME/tools/gradle-$GRADLE_VERSION/bin/gradle" ]]; then
    # Машину с ~/tools не ломаем: переносим то, что уже скачано, вместо повтора.
    warn "переношу Gradle из эфемерного ~/tools в $TOOLS_DEST"
    mkdir -p "$TOOLS_DEST"
    rm -rf "$TOOLS_DEST/gradle-$GRADLE_VERSION"
    mv "$HOME/tools/gradle-$GRADLE_VERSION" "$TOOLS_DEST/gradle-$GRADLE_VERSION"
fi
if [[ -x "$GRADLE_BIN" ]]; then
    ok "Gradle уже лежит: $GRADLE_BIN"
else
    zip="/tmp/gradle-$GRADLE_VERSION-bin.zip"
    [[ -f "$zip" ]] || fetch "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip" "$zip" \
        || die "не скачался Gradle $GRADLE_VERSION; скачайте вручную и положите в $zip"
    mkdir -p "$TOOLS_DEST"
    tmp="$(mktemp -d)"
    unzip -q "$zip" -d "$tmp"
    rm -rf "$GRADLE_BIN"
    mv "$tmp/gradle-$GRADLE_VERSION" "$TOOLS_DEST/gradle-$GRADLE_VERSION.tmp"
    rm -rf "$TOOLS_DEST/gradle-$GRADLE_VERSION"
    mv "$TOOLS_DEST/gradle-$GRADLE_VERSION.tmp" "$TOOLS_DEST/gradle-$GRADLE_VERSION"
    rm -rf "$tmp"
    [[ -x "$GRADLE_BIN" ]] || die "gradle не появился после распаковки"
    ok "Gradle распакован"
fi

# --- 6. local.properties ----------------------------------------------------
say "src/local.properties"
props="$gradle_root/local.properties"
# sdk.dir — машинный путь этого компьютера, он не должен попадать в git.
if [[ -f "$props" ]] && grep -q '^sdk\.dir=' "$props"; then
    existing="$(sed -n 's/^sdk\.dir=//p' "$props" | head -1)"
    if [[ "$existing" != "$ANDROID_HOME" ]]; then
        warn "переписываю sdk.dir: $existing -> $ANDROID_HOME"
        sed -i "s|^sdk\.dir=.*|sdk.dir=$ANDROID_HOME|" "$props"
    else
        ok "sdk.dir уже верный"
    fi
else
    printf 'sdk.dir=%s\n' "$ANDROID_HOME" >> "$props"
    ok "создан $props"
fi

# --- 7. Контрольная проверка ------------------------------------------------
say "Проверка"
"$GRADLE_BIN" --version | sed -n 's/^/    /p' | grep -E 'Gradle|JVM' || true
"$ANDROID_HOME/build-tools/$BUILD_TOOLS/aapt2" version | sed -n 's/^/    aapt2 /p'
echo
ok "окружение готово"
cat <<EOF

    Дальше (из $gradle_root):
      $GRADLE_BIN :acp:test                     — юнит-тесты протокола
      $GRADLE_BIN :app:assembleDebug            — отладочный APK
      $GRADLE_BIN :app:assembleRelease          — релизный APK (нужен src/keystore.properties)

    Или просто из корня проекта:  make test / make apk / make release
EOF
