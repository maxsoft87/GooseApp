# Goose Mobile — клиент goose serve для Android.
#
# Gradle-корень проекта — src/ (туда же кладутся local.properties и
# keystore.properties), а релизы уезжают в out/. Пути в файле относительные,
# поэтому make работает из любого места, если запускать его отсюда.

ROOT     := $(CURDIR)
SRCDIR   := $(ROOT)/src
OUTDIR   := $(ROOT)/out

# Версия. BASE — то, что люди видят в настройках; её поднимаем руками на
# заметный релиз. Номер сборки (versionCode) и short SHA — из git, чтобы никто
# не помнил их в голове: versionCode обязан расти при каждой установке, иначе
# Android откажется обновлять приложение поверх.
#
# За номер сборки берётся число коммитов в HEAD: оно монотонно и растёт само.
# Сверху добавлен BUILD_BASE — смещение на случай, когда историю начинают заново
# (число коммитов при этом обнуляется, а versionCode обязан остаться больше
# установленного на телефонах). При обычной жизни BASE не трогают.
# Значения считаются здесь, в Makefile — единственной точке входа сборки: гонять
# git из конфигурационного периода Gradle нельзя (конфиг кэшируется, и номер
# сборки залип бы в daemon), поэтому они приезжают в :app свойствами -P.
# Нет дерева git (архив, копия без истории) — fallback, а не падающая сборка.
VERSION  ?= 1.11.0
BUILD_BASE ?= 100
BUILD    ?= $(shell expr $(BUILD_BASE) + "$$(git -C $(ROOT) rev-list --count HEAD 2>/dev/null || echo 0)")
SHA      ?= $(shell git -C $(ROOT) rev-parse --short HEAD 2>/dev/null || echo unknown)

# Имя уезжающего наружу APK содержит все три идентификатора: по нему видно,
# какая это сборка, даже без установки. «b» перед номером сборки — чтобы
# «1.1.0-42» не читалось как пре-релиз, и без «+» в имени: плюс в URL
# переживает отдачу, но спотыкается о половину инструментов вокруг.
APKBASE  := goose-mobile-$(VERSION)-b$(BUILD)-$(SHA)
VERPROPS := -PgooseVersionName=$(VERSION) -PgooseVersionCode=$(BUILD) -PgooseBuildSha=$(SHA)
# Незакоммиченное дерево: помечаем в BuildConfig (в имя файла — нет, чтобы ссылка
# на артефакт не менялась на каждом чихе).
DIRTY    ?= $(shell test -n "$$(git -C $(ROOT) status --porcelain 2>/dev/null)" && echo 1 || echo 0)
VERPROPS += -PgooseDirty=$(DIRTY)

# Gradle — фиксированной версии: `gradle` в PATH обычно новее (9.x) и с AGP 8.5.2
# несовместим. Ищем сначала в GRADLE_HOME, куда его кладёт
# tools/setup-android-sdk.sh, затем в ~/tools; если не нашли — берём из PATH, а
# tools-check проверит мажорную версию. Каталог под Gradle держат вне дерева
# проекта и вне произвольных папок домашнего каталога, чтобы сборка не зависела
# от состояния машины: падающий от этого `make` ничего полезного не сообщает.
GRADLE_VERSION ?= 8.9
GRADLE_HOME    ?= $(HOME)/.local/share/goose-tools
GRADLE_FOUND   := $(firstword $(wildcard \
	$(GRADLE_HOME)/gradle-$(GRADLE_VERSION)/bin/gradle \
	$(HOME)/tools/gradle-$(GRADLE_VERSION)/bin/gradle))
GRADLE   ?= $(if $(GRADLE_FOUND),$(GRADLE_FOUND),gradle)

# Путь к SDK даёт src/local.properties (его пишет setup-скрипт). Держать его
# зашитым нельзя: `make qa` падала на apksigner, стоило SDK переехать. Читаем
# ANDROID_HOME, иначе — local.properties.
SDK_DIR  ?= $(if $(ANDROID_HOME),$(ANDROID_HOME),\
	$(shell sed -n 's|^sdk\.dir=||p' $(SRCDIR)/local.properties 2>/dev/null | head -1))
BUILD_TOOLS ?= $(SDK_DIR)/build-tools/34.0.0
APKSIGNER := $(BUILD_TOOLS)/apksigner
ZIPALIGN  := $(BUILD_TOOLS)/zipalign

# Если сеть сборщика не отдаёт Google Maven и services.gradle.org по IPv6, JVM
# без явного IPv4 подвешивается на скачивании зависимостей (без read timeout).
# Поэтому включён IPv4-стек; тот же переключатель в tools/setup-android-sdk.sh,
# PREFER_IPV4=0 — оставить IPv6.
PREFER_IPV4 ?= 1
ifeq ($(PREFER_IPV4),1)
export JAVA_TOOL_OPTIONS := $(JAVA_TOOL_OPTIONS) -Djava.net.preferIPv4Stack=true
endif

# Live-тесты требуют поднятый goose serve. Значения по умолчанию соответствуют
# стенду из README; GOOSE_LIVE_KEY пустой — сервер без GOOSE_SERVER__SECRET_KEY.
GOOSE_LIVE      ?= 1
LIVE_URL_OPEN   ?= http://127.0.0.1:3184
LIVE_URL_KEYED  ?= http://127.0.0.1:3185
LIVE_KEY        ?=

# Номер сборки и SHA приезжают свойствами: без них :app собрался бы с
# versionName 0.0.0 (fallback в build.gradle.kts), что удобно заметить —
# об этом скажет экран настроек.
G := cd $(SRCDIR) && $(GRADLE) --console=plain $(VERPROPS)

.PHONY: help version sdk tools-check test live lint apk release icons qa clean

# Проверка тулчейна до первой сборки. Без неё `make test` падает непонятно на
# чём, хотя пропало ровно две вещи: Gradle и platform/build-tools 34 (их
# доустанавливает sdkmanager, в дистрибутив они не входят).
tools-check:
	@found=1; case '$(GRADLE)' in \
	  */*) [ -x '$(GRADLE)' ] || found=0 ;; \
	  *) command -v '$(GRADLE)' >/dev/null 2>&1 || found=0 ;; \
	esac; \
	if [ "$$found" = 0 ]; then \
		echo 'Gradle не найден: $(GRADLE)'; \
		echo 'Поднимите окружение: ANDROID_HOME=$(or $(SDK_DIR),/opt/android-sdk) bash $(ROOT)/tools/setup-android-sdk.sh'; \
		exit 1; \
	fi
	@case "$(GRADLE)" in \
	  */gradle-*/bin/gradle) : ;; \
	  *) v=$$($(GRADLE) --version 2>/dev/null | sed -n 's/^Gradle \([0-9]*\)\..*/\1/p'); \
	     if [ "$$v" != "8" ]; then \
	       echo "Gradle из PATH — версии '$$v', а с AGP 8.5.2 работает только 8.x."; \
	       echo 'Скачайте фиксированный: bash $(ROOT)/tools/setup-android-sdk.sh (или GRADLE=/путь/gradle)'; \
	       exit 1; \
	     fi ;; \
	esac
	@if [ ! -x "$(ZIPALIGN)" ]; then \
		echo '# нет $(ZIPALIGN): release выйдет без zipalign и проверки подписи. Докатите: make sdk'; \
	fi

help:
	@echo 'goose-mobile $(VERSION) (сборка $(BUILD), $(SHA)) — Android-клиент goose serve (ACP поверх WebSocket)'
	@echo ''
	@echo '  make sdk      подготовить окружение: cmdline-tools, platform 34, gradle 8.9'
	@echo '  make test     юнит-тесты :acp (протокол) и :app (транскрипт чата), сервер не нужен'
	@echo '  make live     то же плюс LiveGooseTest против реального goose serve'
	@echo '  make lint     линтер :app и разбор отчёта (цель — 0 проблем)'
	@echo '  make apk      отладочный APK в out/'
	@echo '  make release  релизный APK: minify, подпись v2+v3, zipalign, проверка'
	@echo '  make icons    перегенерировать из вектора PNG-иконки лаунчера и PNG-логотипы (assets/logo)'
	@echo '  make qa       test + lint + release — всё, что проверяется перед выдачей'
	@echo '  make version  версия, номер сборки и SHA, которые поедут в APK'
	@echo '  make tools-check проверить gradle/aapt2 перед сборкой'
	@echo '  make clean    убрать сборки gradle'
	@echo ''
	@echo 'Переменные: VERSION, BUILD_BASE, GRADLE, GRADLE_VERSION, GRADLE_HOME, SDK_DIR, PREFER_IPV4, LIVE_URL_OPEN, LIVE_URL_KEYED, LIVE_KEY'
	@echo 'Номер сборки (versionCode) и SHA берутся из git; VERSION поднимают руками.'

version:
	@echo 'versionName $(VERSION)  versionCode $(BUILD)  sha $(SHA)'

sdk:
	bash $(ROOT)/tools/setup-android-sdk.sh

# Тесты двух модулей. `:acp` — протокол, он живёт на JVM всегда. `:app` — то,
# как мы протокол показываем: `[Transcript]` собран из одних data class, поэтому
# его правила (склейка кусков, границы хода) проверяются тем же gradle-тестом без
# эмулятора. Раньше :app гонялся только отдельно и только по памяти о нём.
test: tools-check
	$(G) :acp:test :app:testDebugUnitTest --rerun

# Live-прогон в двух режимах: сервер без ключа и сервер с GOOSE_SERVER__SECRET_KEY.
# Второй обязателен: он единственный проверяет заголовок X-Secret-Key.
live: tools-check
	@echo '=== live: без ключа ($(LIVE_URL_OPEN)) ==='
	cd $(SRCDIR) && GOOSE_LIVE=$(GOOSE_LIVE) GOOSE_LIVE_URL=$(LIVE_URL_OPEN) \
		$(GRADLE) --console=plain :acp:test --tests 'app.goose.acp.LiveGooseTest' --rerun
	@echo '=== live: с ключом ($(LIVE_URL_KEYED)) ==='
	cd $(SRCDIR) && GOOSE_LIVE=$(GOOSE_LIVE) GOOSE_LIVE_URL=$(LIVE_URL_KEYED) \
		GOOSE_LIVE_KEY='$(LIVE_KEY)' \
		$(GRADLE) --console=plain :acp:test --tests 'app.goose.acp.LiveGooseTest' --rerun

# Отчёт разбираем python-ом, потому что в html-версии число проблем не видно,
# а abortOnError = false не даёт сборке упасть на ошибках — только этот разбор
# и заметит, что их кто-то добавил.
lint: tools-check
	$(G) :app:lintDebug
	@python3 $(ROOT)/tools/lint_report.py $(SRCDIR)/app/build/reports/lint-results-debug.xml

apk: tools-check
	$(G) :app:assembleDebug
	@mkdir -p $(OUTDIR)
	cp $(SRCDIR)/app/build/outputs/apk/debug/app-debug.apk \
	   $(OUTDIR)/$(APKBASE)-debug.apk
	@chmod 644 $(OUTDIR)/$(APKBASE)-debug.apk
	@ls -l $(OUTDIR)/$(APKBASE)-debug.apk

release: tools-check
	$(G) :app:assembleRelease
	@mkdir -p $(OUTDIR)
	cp $(SRCDIR)/app/build/outputs/apk/release/app-release.apk \
	   $(OUTDIR)/$(APKBASE)-release.apk
	@chmod 644 $(OUTDIR)/$(APKBASE)-release.apk
	@if [ -x "$(ZIPALIGN)" ]; then $(ZIPALIGN) -c -v 4 $(OUTDIR)/$(APKBASE)-release.apk >/dev/null \
		&& echo 'zipalign: OK'; else echo 'zipalign: пропущен (нет build-tools)'; fi
	@if [ -x "$(APKSIGNER)" ]; then $(APKSIGNER) verify --verbose $(OUTDIR)/$(APKBASE)-release.apk | head -6; \
		else echo 'apksigner: пропущен (нет build-tools)'; fi
	@ls -l $(OUTDIR)/$(APKBASE)-release.apk

icons:
	python3 $(ROOT)/tools/make_icons.py --out $(SRCDIR)/app/src/main/res \
		--logo $(ROOT)/assets/logo

qa: test lint release

clean:
	$(G) clean
