# История изменений / Changelog

Все заметные изменения проекта фиксируются в этом файле.
All notable changes to this project are documented in this file.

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
