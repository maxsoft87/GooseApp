import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
}

// Подпись релиза. Файл keystore.properties лежит рядом (проект собирается и
// распространяется напрямую, без Google Play), но сборка не должна падать,
// если его нет — тогда release выходит неподписанным.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) FileInputStream(f).use { load(it) }
}
val signingReady = keystoreProps.getProperty("storeFile") != null &&
    rootProject.file(keystoreProps.getProperty("storeFile") ?: "").exists()

// Версия. Её считает Makefile и передаёт свойствами -PgooseVersion*, потому что
// конфигурационный период Gradle кэшируется: дёрнем git отсюда — и номер сборки
// залипнет в daemon-кэше, пережив следующую коммиту. Запуск gradle напрямую, без
// Makefile, даст 0.0.0 / 1 — это видно на экране настроек, так что промах
// заметен, а не тихий.
val versionNameIn = (findProperty("gooseVersionName") as? String)?.takeIf { it.isNotBlank() }
    ?: "0.0.0"
val versionCodeIn = (findProperty("gooseVersionCode") as? String)?.trim()?.toIntOrNull() ?: 1
val buildShaIn = (findProperty("gooseBuildSha") as? String)?.takeIf { it.isNotBlank() }
    ?: "unknown"
// Сборка из незакоммиченного дерева помечается в BuildConfig (в имя APK — нет,
// чтобы имя артефакта оставалось адресуемым). Иначе, разбирая через неделю
// «что же стояло на телефоне», SHA указал бы на коммит, которого сборка не
// содержала.
val dirtyIn = (findProperty("gooseDirty") as? String)?.trim() == "1"
val gitShaIn = buildShaIn + if (dirtyIn) "-dirty" else ""

android {
    namespace = "app.goose.mobile"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.goose.mobile"
        // EMUI 15 построена на Android 12 (API 31). minSdk 24 покрывает всё,
        // что когда-либо ходило под EMUI/HarmonyOS с Android-совместимостью.
        minSdk = 24
        targetSdk = 34
        versionCode = versionCodeIn
        versionName = versionNameIn
        // Экран настроек показывает их: «1.1.0 (сборка 4 · d996f21)». Без номера
        // сборки невозможно понять, та ли это APK на телефоне, когда два файла
        // отличаются толькоmtime.
        buildConfigField("int", "BUILD_CODE", versionCodeIn.toString())
        buildConfigField("String", "GIT_SHA", "\"$gitShaIn\"")
        resourceConfigurations += listOf("en", "ru")
    }

    signingConfigs {
        if (signingReady) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                // v2 включает AGP по умолчанию, v3 — нет, а он полезен на API 28+
                // (проверка подписи без разбора всего APK). v1 при minSdk >= 24
                // AGP не кладёт независимо от этого флага — проверено, в APK нет
                // META-INF/*.RSA. Для установки на EMUI 15 этого достаточно: там
                // PackageManager работает по v2/v3.
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (signingReady) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/*.kotlin_module",
            "META-INF/AL2.0",
            "META-INF/LGPL2.1",
            "META-INF/DEPENDENCIES",
        )
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
        // Сознательные исключения. Каждая из этих проверок разобрана, и решение по
        // ней — «не чиним, а фиксируем с обоснованием». Ошибки (в отличие от
        // предупреждений) по-прежнему попадают в отчёт, так что abortOnError = false
        // не должен проглотить ничего нового: за этим и нужен разбор lint-results.
        disable += setOf(
            // PermissiveTrustManager нужен для goose serve с самоподписанным
            // сертификатом в домашней сети. Он включается только настройкой
            // «доверять любому сертификату», которую пользователь видит в UI,
            // а не включена навсегда. Разбор — WebSocketTransport.kt.
            "TrustAllX509TrustManager",
            // network_security.xml разрешает cleartext, потому что ws:// по LAN —
            // штатный режим goose serve без --tls. На https:// это не влияет.
            "InsecureBaseConfiguration",
            // Версии зависимостей зафиксированы ради воспроизводимой сборки: стенд
            // без стабильного доступа к dl.google.com, а «самая свежая версия» из
            // lint ничего не гарантирует. Обновления — отдельная задача.
            "GradleDependency",
            // ic_settings.xml — стандартная иконка Material: один path на 900
            // символов, рисуется один раз на экране настроек. Растр обошёлся бы
            // APK дороже, чем этот path стоит производительности.
            "VectorPath",
            // REQUEST_IGNORE_BATTERY_OPTIMIZATIONS — единственный способ донести
            // приложение до пользователя на EMUI, где фон снимают молча. Проверка
            // стережёт от политики Play Store, а мы там не публикуемся: APK
            // ставится вручную (docs_ru/install-emui15.md). Диалог показывается один
            // раз и только по нажатию в настройках, не сам собой.
            "BatteryLife",
            // targetSdk 34 держим осознанно: сборка воспроизводима на том наборе
            // платформ, который ставит tools/setup-android-sdk.sh, а 34 — потолок
            // EMUI 15 (Android 15 ещё не у пользователей). Проверка оживает, как
            // только в SDK появляется платформа новее, и это про версии, а не про
            // наш код.
            "OldTargetApi",
        )
    }
}

dependencies {
    implementation(project(":acp"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    // EXIF у картинок из галереи: framework-версия читает теги только из JPEG,
    // androidx — из PNG/WebP/HEIF тоже. Поворот берём отсюда.
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-service:2.8.6")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Рендер markdown от агента
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:linkify:4.6.2")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> { useJUnitPlatform() }
