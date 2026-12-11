# OriginOS Global Icons

[🇷🇺 Русский](#-русский) | [🇬🇧 English](#-english)

---

## 🇷🇺 Русский

### О проекте
**OriginOS Global Icons** — универсальный LSPosed/Xposed-модуль с приложением настроек на Material 3 для **всех смартфонов на китайской OriginOS 7** (`vivo X200 Pro / Ultra`, `X100`, `iQOO 13`, `iQOO Neo9S Pro+` и др., Android 15–17). Модуль автоматически подстраивается под любую сборку `BBKLauncher2` без привязки к конкретной прошивке и добавляет глобальный перекрас всех иконок, живой эффект **LiquidGlass**, поддержку растянутых плиток, размытие обоев и исключения приложений без влияния тёмной темы.

**Скачать готовый APK:** [GitHub Releases](https://github.com/softerflex/originos-global-icons/releases/latest)
**Автор:** [@softerflex](https://t.me/softerflex)

### Возможности
- **Три режима оформления иконок:**
  - **Обычные (`HYBRID`)** — перекрашивает сторонние и растянутые иконки в выбранную палитру; системные и поддерживаемые китайские приложения сохраняют родной стиль OriginOS.
  - **Обычные + системные (`FULL_MONOCHROME`)** — переводит в монохром абсолютно все иконки, включая системные приложения, живые часы и растянутые плитки.
  - **LiquidGlass (`LIQUID_GLASS`)** — воспроизводит нативный эффект жидкого стекла OriginOS 7 в реальном времени на всех иконках (включая папки, миниатюры и живые часы) и растянутых плитках.
- **Поддержка нестандартных размеров:** корректная отрисовка растянутых плиток рабочего стола (`2×1`, `1×2`, `2×2`).
- **Улучшенный рендеринг системных векторных иконок:** точная обработка полупрозрачных слоёв (`SimpleIconThemeRes`, `fillAlpha` 0.10–0.40) и внутренних граней (`TONAL_INSET` / `TONAL_RECESS`) для сохранения деталей у системных приложений.
- **Палитры и оттенки LiquidGlass:** *Прозрачный* (1:1 стекло OriginOS), *Системный*, *Material You* и *Свой цвет* (выбор в `HEX`, `RGB` и `HSV`).
- **Независимость от тёмной темы:** вид иконок остаётся одинаковым как в светлой, так и в тёмной теме.
- **Размытие обоев рабочего стола:** настраиваемое живое размытие только главного экрана (экран блокировки остаётся чётким).
- **Исключённые приложения:** отдельный экран с поиском и фильтрами (*Все*, *Скачанные*, *Исключённые*) для сохранения оригинальных иконок выбранных программ.
- **Универсальная совместимость (v1.1.0+):** встроенный DEX-сканер автоматически находит внутренние классы лаунчера под любую версию прошивки OriginOS 7, а живой **LiquidGlass** использует прямые системные API `android.view.View`.
- **Обновление кэша:** автоматическая инвалидация дискового кэша лаунчера (прямо через `SQLiteDatabase`, работает даже без `sqlite3`) при смене настроек или обновлении модуля + кнопка ручного сброса с root-правами.

### Установка
1. **Установите APK** приложения **OriginOS Global Icons** на устройство.
2. **Активируйте модуль в Xposed / LSPosed** и выберите рекомендуемую область применения (`scope`):
   - `com.bbk.launcher2`
   - `com.android.systemui`
   - `com.vivo.recents`
   - `com.vivo.upslide`
   - `com.android.settings`
   - `com.bbk.theme`
   - `com.bbk.lite.theme`
   - `com.vivo.smartmultiwindow`
   > Не включайте модуль для GMS и банковских приложений.
3. **Выдайте root-права** в вашем root-менеджере (`SukiSU` / `KernelSU` / `Magisk`) для очистки кэша и перезапуска лаунчера.
4. **Сделайте Soft Reboot** (мягкую перезагрузку) — после этого модуль полностью вступит в силу.

### Технологии
- Kotlin `2.0.21`, Java `17`
- Android SDK `34–35` (`minSdk 34`, `targetSdk 35`), ViewBinding, Material 3 (`1.12.0`)
- Xposed / LSPosed API (`minApiVersion 93`, `targetApiVersion 100`)
- Gradle `8.9` (`AGP 8.6.1`)
- JUnit `4.13.2` + Robolectric `4.13` (**67** unit-тестов в **10** наборах)

### Сборка из исходников
1. Клонируйте репозиторий.
2. Укажите путь к Android SDK в файле `local.properties` (`sdk.dir=...`).
3. Для релизной подписи поместите собственный keystore в `keystore/release.jks` (при отсутствии файла сборка использует стандартные настройки проекта без встроенного ключа).
4. Запустите тесты и сборку APK:
   ```powershell
   .\gradlew.bat testDebugUnitTest
   .\gradlew.bat assembleRelease
   ```
   Готовый APK появится по пути `app/build/outputs/apk/release/app-release.apk`.

### Структура проекта
- `app/src/main/java/io/github/originos/globalicons/config/` — модель конфигурации, режимы, палитры и хранилище настроек (`world-readable` + root fallback).
- `app/src/main/java/io/github/originos/globalicons/render/` — математика монохрома, классификатор системных векторных слоёв, расчёты **LiquidGlass**, резолвер палитр и размытия обоев.
- `app/src/main/java/io/github/originos/globalicons/xposed/` — Xposed-хуки лаунчера (`com.bbk.launcher2`), DEX-сканер (`DexBytecodeScanner`, `LauncherSymbolResolver`), кэш, папки, живые часы (`DynamicClockIcon`), **LiquidGlass** и размытия обоев.
- `app/src/main/java/io/github/originos/globalicons/ui/` — интерфейс настроек на русском языке (`MainActivity`, `ExclusionListActivity`, `ColorPickerDialog`, `CacheRefreshController`).
- `app/src/test/java/io/github/originos/globalicons/` — модульные тесты рендеринга, классификатора, палитр и конфигурации.
- `scripts/` и `tools/` — вспомогательные скрипты проверки устройства и настройки SDK.
- `CHANGELOG.md` — история изменений.

---

## 🇬🇧 English

### Overview
**OriginOS Global Icons** is a universal LSPosed/Xposed module with a Material 3 companion app for **all Chinese OriginOS 7 devices** (`vivo X200 Pro / Ultra`, `X100`, `iQOO 13`, `iQOO Neo9S Pro+`, etc., Android 15–17). It automatically adapts to any `BBKLauncher2` APK build without hardcoded obfuscated names, delivering global icon recoloring, real-time **LiquidGlass**, stretched home screen icon support, live home-screen wallpaper blur, and per-app exclusions while keeping icons invariant to Dark Mode.

**Download APK:** [GitHub Releases](https://github.com/softerflex/originos-global-icons/releases/latest)
**Author:** [@softerflex](https://t.me/softerflex)

### Features
- **Three Icon Modes:**
  - **Regular (`HYBRID` — «Обычные»):** recolors third-party and stretched icons while preserving native OriginOS styling for system and supported Chinese apps.
  - **Regular + System (`FULL_MONOCHROME` — «Обычные + системные»):** converts all icons — including system apps, live Clock (`DynamicClockIcon`), and stretched tiles — to monochrome.
  - **LiquidGlass (`LIQUID_GLASS`):** reproduces OriginOS 7's real-time LiquidGlass refraction, specular rim, folders/thumbnails, live Clock, and stretched tiles (`2×1`, `1×2`, `2×2`).
- **System Vector Accuracy:** plateau-aware alpha correction for translucent vector paths (`SimpleIconThemeRes`, `fillAlpha` 0.10–0.40) and depth-recess handling (`TONAL_INSET` / `TONAL_RECESS`) for crisp system icons.
- **Flexible Palettes & Glass Tints:** *Clear White*, *System Default*, *Material You*, and *Custom* (`HEX`, `RGB`, `HSV` picker).
- **Dark-Theme Invariant Icons:** icons retain identical light-pinned styling regardless of system dark mode.
- **Home Screen Wallpaper Blur:** real-time adjustable blur strictly for the Home Screen while keeping the Lock Screen sharp.
- **App Exclusions:** searchable, filterable list (*All*, *User Apps*, *Excluded*) to keep original icons for selected apps.
- **Universal OriginOS 7 Compatibility (v1.1.0+):** built-in DEX bytecode scanner resolves obfuscated launcher symbols dynamically for any vivo/iQOO OriginOS 7 firmware, while live **LiquidGlass** uses direct unobfuscated `android.view.View` Material APIs.
- **Smart Cache Management:** automatic launcher icon cache invalidation directly via `SQLiteDatabase` (works even without `sqlite3`) plus manual root-assisted cache cleanup.

### Installation
1. **Install the APK** for **OriginOS Global Icons** on your device.
2. **Enable in Xposed / LSPosed** and select the recommended UI scope:
   - `com.bbk.launcher2`
   - `com.android.systemui`
   - `com.vivo.recents`
   - `com.vivo.upslide`
   - `com.android.settings`
   - `com.bbk.theme`
   - `com.bbk.lite.theme`
   - `com.vivo.smartmultiwindow`
   > Do not enable the module for GMS or banking apps.
3. **Grant root access** in your root manager (`SukiSU` / `KernelSU` / `Magisk`) for launcher icon cache cleanup.
4. **Perform a Soft Reboot** so all hooks take effect cleanly.

### Tech Stack
- Kotlin `2.0.21`, Java `17`
- Android SDK `34–35` (`minSdk 34`, `targetSdk 35`), ViewBinding, Material 3 (`1.12.0`)
- Xposed / LSPosed API (`minApiVersion 93`, `targetApiVersion 100`)
- Gradle `8.9` (`AGP 8.6.1`)
- JUnit `4.13.2` + Robolectric `4.13` (**67** unit tests across **10** suites)

### Build from Source
1. Clone the repository.
2. Set `sdk.dir=...` in `local.properties`.
3. Optionally provide a signing keystore at `keystore/release.jks`.
4. Run tests and build the release APK:
   ```powershell
   .\gradlew.bat testDebugUnitTest
   .\gradlew.bat assembleRelease
   ```
   Output APK: `app/build/outputs/apk/release/app-release.apk`.

### Project Structure
- `app/src/main/java/io/github/originos/globalicons/config/` — configuration schema, presets, and repository.
- `app/src/main/java/io/github/originos/globalicons/render/` — monochrome math, vector layer classifier, **LiquidGlass** math, palette resolution, and wallpaper blur math.
- `app/src/main/java/io/github/originos/globalicons/xposed/` — Xposed hooks for launcher (`com.bbk.launcher2`), DEX symbol scanner (`DexBytecodeScanner`, `LauncherSymbolResolver`), icon cache, folders, live Clock, **LiquidGlass**, and wallpaper blur.
- `app/src/main/java/io/github/originos/globalicons/ui/` — Russian Material 3 settings UI (`MainActivity`, `ExclusionListActivity`, `ColorPickerDialog`, `CacheRefreshController`).
- `app/src/test/java/io/github/originos/globalicons/` — unit test suites for rendering, classification, palettes, and config logic.
- `scripts/` & `tools/` — device verification and SDK bootstrap helpers.
- `CHANGELOG.md` — bilingual release history.
