# История изменений / Changelog

Все заметные изменения проекта фиксируются в этом файле.
All notable changes to this project are documented in this file.

---

## [2026-12-13] — Исправление анимации выхода из папок и холодного кэша LiquidGlass / Folder Exit & Cold-Cache LiquidGlass Fix (v1.1.1)

### 🇷🇺 Русский
- **Добавлено:**
  - Дисковый LRU-кэш живых GPU-снимков `PixelCopy` (`GlassSnapshotDiskCache`) внутри кэша лаунчера (с привязкой к режиму, оттенку и ID обоев) и автоматический повтор захвата после завершения анимации выхода из приложения — теперь даже если Android выгрузил лаунчер из памяти за время долгого пребывания в Telegram/TikTok, самый первый кадр свайпа домой сразу использует настоящий снимок аппаратного **LiquidGlass**.
  - Регрессионные unit-тесты выбора `Launcher.IconUtilities`, поиска унаследованных полей `CellAndSpan` и дискового кэша снимков (`DexBytecodeScannerTest`, `GlassSnapshotDiskCacheTest`, всего 72 теста в 11 наборах).
- **Исправлено:**
  - Исправлен баг резолвера символов (`LauncherSymbolResolver`, схема кэша обновлена до `v3`), из-за которого `getViewBitmap` ошибочно привязывался к `Launcher.Utilities` вместо `Launcher.IconUtilities`, ломая отрисовку рамок **LiquidGlass** при выходе из приложений обратно в папку (`OriginFolderIcon`) с резким «выпрыгиванием» рамок в конце анимации.
  - Исправлен визуальный артефакт с горизонтальными белыми полосами при холодном кэше `IconWindow` после перезапуска лаунчера (`drawIconWindowFallbackTile` теперь полностью непрозрачен с мягкой кромкой, не позволяя `IconControllerUtils.createClampedBitmap2` растягивать белый блик поверх полупрозрачной иконки).
  - Исправлена рассинхронизация альфы `VivoAsyncAnimBoost` в `setAsyncViewAlpha` — добавлен безусловный вызов `setViewAlpha` и сброс `clearAlphaDirty` при восстановлении видимости иконки на главном потоке.
  - Исправлен поиск полей `CellAndSpan` (`getFieldOrNull` и `extractSpan`) с обходом суперклассов для корректной работы растянутых иконок (`2×1`, `1×2`, `2×2`).

### 🇬🇧 English
- **Added:**
  - Disk-backed LRU cache for live hardware GPU `PixelCopy` snapshots (`GlassSnapshotDiskCache`) stored in Launcher's cache directory (keyed by icon/folder identity, config signature, and system wallpaper ID), plus bounded post-transition retry for idle capture — ensuring seamless native **LiquidGlass** on the very first swipe-home frame even if LMK restarted Launcher during a prolonged Telegram/TikTok session.
  - Regression unit tests covering `Launcher.IconUtilities` disambiguation, superclass field lookup, and disk snapshot cache round-trip/pruning (`DexBytecodeScannerTest`, `GlassSnapshotDiskCacheTest`, 72 tests across 11 suites).
- **Fixed:**
  - Fixed `LauncherSymbolResolver` (cache schema bumped to `v3`) matching `Launcher.Utilities` instead of `Launcher.IconUtilities` for `getViewBitmap`, which prevented `OriginFolderIcon` window compositing and caused all folder icons to lose their **LiquidGlass** frames during app-exit animations before popping back at the end.
  - Fixed cold-cache `IconWindow` horizontal white-band artifacts after Launcher restarts by making `drawIconWindowFallbackTile` fully opaque with a restrained rim so `IconControllerUtils.createClampedBitmap2` can never smear bright borders over a semi-transparent tile.
  - Fixed `VivoAsyncAnimBoost` async alpha desync in `setAsyncViewAlpha` by invoking `setViewAlpha` directly and calling `clearAlphaDirty` on the main thread when restoring full icon visibility.
  - Fixed `CellAndSpan` field lookup (`getFieldOrNull` / `extractSpan`) to traverse superclasses for stretched multi-cell icons (`2×1`, `1×2`, `2×2`).

---

## [2026-12-11] — Универсальная совместимость OriginOS 7 / Universal OriginOS 7 Support (v1.1.0)

### 🇷🇺 Русский
- **Добавлено:**
  - Универсальный DEX-сканер и кэшируемый резолвер символов лаунчера (`DexBytecodeScanner`, `LauncherSymbolResolver`) для поддержки **всех устройств на OriginOS 7** (`vivo X200 Pro / Ultra`, `X100`, `iQOO`, будущие OTA-обновления `BBKLauncher2`) без привязки к R8-именам конкретной прошивки.
  - Автоматическая синхронизация настроек из `MODE_PRIVATE` в `MODE_WORLD_READABLE` сразу после активации модуля в LSPosed (`ensureWorldReadableSynced`), а также отдельный `refresh_nonce` для гарантированного сброса кэша иконок.
  - Автоматический фоллбэк на статичную подложку **LiquidGlass**, если на конкретном устройстве/ядре не поддерживается аппаратное стекло.
  - Unit-тесты DEX-парсера и байткод-сканера (`DexBytecodeScannerTest`, всего 67 тестов в 10 наборах).
- **Изменено:**
  - Движок живого **LiquidGlass** (`LiquidGlassViewHooks`) переведён на прямые необфусцированные системные API `android.view.View` (`setMaterial*`, `setGlassEffect*`, `setBlurDynamicColorParams`, `clearMaterial`) и `android.view.VivoAsyncAnimBoost` вместо привязки к внутренним обфусцированным обёрткам `MaterialSDK` конкретного APK.
  - Перехватчики отрисовки иконок (`IconRedrawManger`, `IconRedrawManager`, `DynamicIcon`), тёмной темы (`DarkModeHooks`) и размытия обоев (`WallpaperBlurHooks`) переведены на `hookAllMethods` с динамическим разбором аргументов (устойчивость к изменению числа параметров в разных сборках OriginOS 7).
  - Очистка кэша `launcher.db` внутри процесса лаунчера (`LauncherCacheHooks`) переведена на прямой `android.database.sqlite.SQLiteDatabase` с проверкой колонок `PRAGMA table_info` (работает без `sqlite3` и безопасна для таблиц без `icon`).
- **Исправлено:**
  - Устранена несовместимость модуля v1.0.0 на `vivo X200 Pro` и других моделях линейки vivo/iQOO на OriginOS 7.
  - Убраны ложные ошибки хуков `onAttachedToWindow` / `onDetachedFromWindow` у подклассов иконок за счёт единого перехвата на `android.view.View`, а ID анимационного тега папок (`tag_os6_0_folder_anim_params`) теперь определяется динамически по имени ресурса.

### 🇬🇧 English
- **Added:**
  - Built-in pure-Kotlin DEX structural scanner and per-APK cached symbol resolver (`DexBytecodeScanner`, `LauncherSymbolResolver`) enabling universal **OriginOS 7** compatibility across all devices (`vivo X200 Pro / Ultra`, `X100`, `iQOO`, and future `BBKLauncher2` OTA builds) with zero hardcoded R8 symbol names.
  - Automatic first-launch sync from `MODE_PRIVATE` to `MODE_WORLD_READABLE` once LSPosed activates (`ensureWorldReadableSynced`), plus a dedicated `refresh_nonce` for reliable in-process icon cache invalidation even without `sqlite3`.
  - Automatic static glass plate fallback if hardware `View` LiquidGlass APIs are unsupported on a given device/ROM.
  - Unit tests for DEX binary parsing and bytecode scanning (`DexBytecodeScannerTest`, 67 tests across 10 suites).
- **Changed:**
  - Migrated live **LiquidGlass** (`LiquidGlassViewHooks`) directly onto unobfuscated `android.view.View` Material APIs (`setMaterial*`, `setGlassEffect*`, `setBlurDynamicColorParams`, `clearMaterial`) and `android.view.VivoAsyncAnimBoost`, removing all dependency on obfuscated `MaterialSDK` wrapper classes (`ok.f0`, `bn.l`).
  - Converted icon redraw (`IconRedrawManger`, `IconRedrawManager`, `DynamicIcon`), dark mode (`DarkModeHooks`), and wallpaper blur (`WallpaperBlurHooks`) hooks to arity-resilient `hookAllMethods` interception.
  - Replaced obfuscated SQL helpers in `LauncherCacheHooks` with direct `SQLiteDatabase` cleanup on both CE and DE `launcher.db` paths using `PRAGMA table_info` column checks (safely skipping `location_allapps`).
- **Fixed:**
  - Resolved v1.0.0 hook/reflection failures on `vivo X200 Pro` and other non-`PD2403` OriginOS 7 devices.
  - Replaced subclass `onAttachedToWindow` / `onDetachedFromWindow` hooks with unified `android.view.View` lifecycle hooks and dynamic resource ID lookup for `tag_os6_0_folder_anim_params`.

---

## [2026-12-11] — Первый релиз / Initial Release (v1.0.0)

### 🇷🇺 Русский
- **Добавлено:**
  - Базовая архитектура LSPosed-модуля **OriginOS Global Icons** для OriginOS 7 с независимостью иконок от тёмной темы.
  - Три режима оформления: **Обычные** (`HYBRID`), **Обычные + системные** (`FULL_MONOCHROME`) и **LiquidGlass** с поддержкой растянутых плиток (`2×1`, `1×2`, `2×2`).
  - Размытие обоев рабочего стола в реальном времени (с сохранением чёткости экрана блокировки) и экран исключённых приложений с поиском и фильтрами.
  - Обновлённый интерфейс настроек на русском языке с плашкой `@softerflex`, статусом `Module Active` и пошаговой инструкцией по установке (APK → Xposed → Root → Soft Reboot).
- **Изменено:**
  - Убрано окно предпросмотра с главного экрана ради компактного и чистого расположения карточек режимов.
  - Оптимизированы отступы, карточки выбора режимов и отображение оттенков **LiquidGlass** при крупном системном шрифте.
- **Исправлено:**
  - Анимация окантовки **LiquidGlass**, миниатюры папок и рендеринг живых часов (`DynamicClockIcon`).
  - Коррекция альфа-канала полупрозрачных контуров (`fillAlpha` 0.10–0.40) и внутренних граней (`TONAL_INSET` / `TONAL_RECESS`) для системных векторных иконок.
  - Автоматический сброс дискового кэша иконок лаунчера при обновлении модуля (`RENDERER_SIG_VERSION`).

### 🇬🇧 English
- **Added:**
  - Core **OriginOS Global Icons** LSPosed module for OriginOS 7 with dark-theme invariant icon rendering.
  - Three icon modes: **Обычные** (`HYBRID`), **Обычные + системные** (`FULL_MONOCHROME`), and **LiquidGlass** with stretched multi-cell icon support (`2×1`, `1×2`, `2×2`).
  - Real-time home-screen wallpaper blur (keeping lock screen sharp) and searchable/filterable excluded apps list.
  - Redesigned Russian Material 3 settings UI featuring `@softerflex` badge, `Module Active` status banner, and expandable 4-step setup guide.
- **Changed:**
  - Removed the live preview card from the main settings screen for cleaner first-screen visibility of all three modes.
  - Refined typography and spacing across mode cards, LiquidGlass tint controls, and the exclusions list.
- **Fixed:**
  - **LiquidGlass** rim animations, folder previews, and live Clock (`DynamicClockIcon`) rendering.
  - Translucent vector path alpha lifting (`fillAlpha` 0.10–0.40) and tonal recess handling (`TONAL_INSET` / `TONAL_RECESS`) for `SimpleIconThemeRes` system icons.
  - Automatic launcher icon cache invalidation across module upgrades (`RENDERER_SIG_VERSION`).
