# FrontMine — Фаза 8: Модуль визуальной постобработки, атмосферных зон и кастомных шейдеров (`com.physmod.postfx.*`)

> **Статус:** Утверждённое ТЗ (до начала реализации Фазы 8).  
> **Целевая платформа:** Minecraft Forge 1.20.1, Java 17, OpenGL 3.2 Core / GLSL `#version 150`.  
> **Совместимость (обязательный стек):** Valkyrien Skies 2 (`2.3.x` + `2.4.x`), Create `0.5.1.f`, **DecorMod `1.0.14` (`decormod`)**, **Axiom `6.1.5`**, Embeddium `0.3.31`, Oculus `1.8.0` (опционально у части игроков), Distant Horizons `3.0.3` (опционально у части клиентов), True Darkness, Sinytra Connector + `mixin-transmog`, AutoModpack.

---

## 1. Цели и ключевые сценарии

Модуль `com.physmod.postfx.*` — финальный крупный модуль FrontMine перед релизом **1.0.0**. Он даёт картоделам, ивентоделам и разработчикам серверов:

1. **Зональные визуальные эффекты (Visual Fields):** блок-якорь + палка-редактор с CSG-кубоидами (добавление/вырезание, как в Custom Ambient) применяют постпроцесс, цветокоррекцию, текстурные оверлеи и/или кастомные шейдеры ко всем игрокам внутри зоны, **кроме исключённых** (индивидуальный список исключений/белый список в GUI и командах).
2. **Персональные эффекты по командам (Target-only):** команды `/fm fx apply ...` накладывают любой пресет, слой, оверлей или кастомный `.fsh`-шейдер **строго на выбранных игроков** (`@p`, `@a[tag=monster]`, ники) — визуал виден **только целевым клиентам**.
3. **Серверная библиотека пресетов + готовый дефолтный пак:** настроенный в GUI эффект можно сохранить на сервере под именем (например `tunnel_dark`, `monster_blood`, `cctv_vhs`) и мгновенно использовать как в блоках-зонах, так и одной короткой строкой в командных блоках. Из коробки мод поставляет готовый набор атмосферных и ролевых пресетов.
4. **Простой встроенный конструктор в GUI (без кода):** цветовые заливки/тинты, цветокоррекция (экспозиция, контраст, насыщенность, температура/оттенок, Lift/Gamma/Gain, 3D LUT), виньетка, текстурные PNG-оверлеи (кровь/вены, визор, иней, рамка камеры) и базовые математические анимации (плавный fade, синус, пульс/сердцебиение, треугольник, пила, мерцание/flicker, шум, затухание).
5. **Сложные постпроцесс-пайплайны и кастомные GLSL-шейдеры:** встроенные комбинируемые эффекты (старая камера / VHS / CRT / глитч, хроматическая аберрация, зернистость плёнки, размытие / DoF, глубинный туман, ПНВ, тепловизор, сонар, контуры, пикселизация, тепловое/подводное искажение) **плюс** загрузка произвольных `.fsh`-шейдеров, `.png`-оверлеев и `.png` 3D LUT из серверной папки `frontmine/postfx/` с автоматической доставкой клиентам по MC-каналу (как `frontmine/audio/`) и горячей перезагрузкой без ресурс-паков.
6. **Точная передача цвета во всех редакторах:** автоматическая пауза всех постпроцесс-эффектов, когда открыт **Axiom** (`AxiomBridge`), **DecorMod** (`DecorModBridge`) или собственный редактор **FrontMine** (кроме режима активного предпросмотра самого `PostFxEditorScreen`), плюс быстрый клиентский тумблер для строителей.

---

## 2. Архитектурные решения и контракты совместимости

### 2.1. Собственный Raw OpenGL 3.2 Core / GLSL `#version 150` Ping-Pong FBO (БЕЗ Veil и БЕЗ `PostChain`)

- **Почему НЕ Veil:** ветка Veil 1.20.1 Forge официально заброшена (`FoundryMC/Veil#87`), не распознаёт Embeddium/Oculus, несёт ~45 миксинов и встроенный ImGui (конфликт `GImGui` с `DecorMod` и `Axiom`).
- **Почему НЕ ванильный `PostChain`:** не умеет грузить `.fsh`/`.png` с диска в рантайме, жёстко завязан на JSON ресурс-паков, падает на `GL_DEPTH32F_STENCIL8` (`enableStencil()` в Forge/Create) и конфликтует с Oculus.
- **Наш движок (`PostFxRenderer`):**
  - Строится поверх уже проверенных в FrontMine `LightGl`, `LightShaderCompat` и `CopyTarget` — **0 новых внешних библиотек**, **0 `imgui-java`**, **0 `invokeinterface org/joml/`**.
  - **2-ступенчатый бюджет рендера (60+ FPS):**
    1. **Uber Point Pass (~0.2–0.5 мс @ 1080p):** все активные слои с точечными операциями (цветокоррекция, 3D LUT `GL_TEXTURE_3D`, заливка/тинт, виньетка, зерно IGN, сканлайны, хроматика, PNG-оверлеи, depth-туман/ПНВ/тепловизор/сонар) вычисляются за **1 проход** с coherent uniform-бранчингом.
    2. **Ping-Pong FBO (`A ↔ B`, color-only `GL_RGBA8` / `GL_RGBA16F`):** активируется **только** если в активном стеке присутствуют пространственные фильтры (Vogel-Disk Blur/DoF, бочкообразное искажение CRT, Roberts-Cross контуры, пикселизация, distortion) либо пользовательские `.fsh`-шейдеры или многослойное смешивание с нестандартным режимом блендинга. Когда активных эффектов нет — **0 аллокаций FBO, 0 копий экрана, 0 мс накладных расходов**.

### 2.2. Точки врезки и порядок слоёв (Ниже UI / Выше HUD)

Каждый эффект/слой (и пресет, и зона, и командный слой) имеет переключатель **`renderLayer`**:
- **`BELOW_UI` (по умолчанию — «Ниже UI / Только 3D-мир»):**
  - Исполняется сразу после `LightRenderer.afterHand(...)` внутри `GameRendererMixin.frontmine$afterHand` (`GameRenderer.renderLevel RETURN`) — **после** мира, 3D-пропов DecorMod, руки, Custom Lights и восстановления True Darkness, но **до** хотбара, чата, инвентаря, меню, DecorMod ImGui и Axiom ImGui.
  - Имеет доступ к буферу глубины мира (`WORLD_DEPTH` от `LightRenderer` либо собственный безопасный `GL_R32F` снимок глубины, если Custom Lights выключены — исключает любые ошибки `GL_DEPTH24_STENCIL8` / `GL_DEPTH32F_STENCIL8`).
- **`ABOVE_HUD` («Поверх HUD»):**
  - Исполняется на `RenderGuiEvent.Post` (или хуке после `Gui.render`, строго **ДО** `Screen.render` и строго **ДО** `RenderSystem.flipFrame` / ImGui!).
  - Позволяет накладывать заливки (флеш/ослепление/затемнение), рамку старой камеры или кровавые края монстра **поверх хотбара и прицела**, при этом **экраны меню/инвентаря, чат в паузе, панели DecorMod и окна Axiom ВСЕГДА остаются поверх и полностью чистыми!**
  - В режиме `ABOVE_HUD` глубина мира недоступна для пересчёта поверх HUD-элементов (либо используется ранее снятая `WORLD_DEPTH` только для фоновых расчётов), а цвет читается из `mainRenderTarget` (уже содержащего мир + HUD).

**Жёсткий контракт GL-стейта:** каждый проход `PostFxRenderer` обёрнут в `try / finally` с обязательным восстановлением `LightGl.bindMainWrite(true)`, viewport, blend, depthMask, scissor, cull, colorMask, activeTexture `GL_TEXTURE0`, VAO и `LightShaderCompat.forgetBoundShader()` — гарантия того, что `ImGuiFrame` (DecorMod) и `Axiom` всегда рисуют в корректный `mainRenderTarget`.

### 2.3. Автопауза во всех редакторах (чистая цветопередача)

Реализовать единый клиентский гейт `PostFxEditorBypass`:
- **`AxiomBridge`** (zero-dep `MethodHandles.publicLookup()`, паттерн `DecorMod 1.0.14`): проверяет `com.moulberry.axiom.editor.EditorUI.isActive()` и `com.moulberry.axiom.ContextMenuManager.getInstance().isActive()` (строго в мире, никогда на `LoadingOverlay`).
- **`DecorModBridge`** (zero-dep `MethodHandles.publicLookup()`, подтверждено по коду `DecorMod 1.0.14`): проверяет `com.decorstudio.decormod.client.editor.EditorSession.getInstance().isActive()` (и опционально `DebugOverlay.isEnabled()` — в конфиге, по умолчанию паузим именно на открытом редакторе `EditorSession.isActive()`).
- **Редакторы FrontMine:** `LightEditorScreen`, `LightGizmoScreen`, `LootSpotEditorScreen`, `LootGizmoScreen`, `SoundPlayerScreen`, `ServerConfigScreen` — при открытии любого из них постпроцесс автоматически ставится на паузу!
- **Исключение для самого `PostFxEditorScreen`:** когда открыт редактор визуальных эффектов FrontMine, работает **живой предпросмотр редактируемого пресета/зоны** (с кнопкой быстрого переключения «Предпросмотр: Вкл / Выкл» прямо в шапке окна).
- **Быстрый клиентский тумблер для Creative-строителей:** команда `/fmfx toggle` (или кнопка в GUI) временно глушит весь постпроцесс у локального креатив-игрока (в Survival/Adventure игроки не могут отключать серверные игровые эффекты — кроме клиентского ограничителя интенсивности вспышек/тряски для доступности, если разрешено сервером).
- **Хоткеи:** НЕ занимать `Right Shift`, `F6` (DecorMod) и `J` (Custom Lights).

### 2.4. Совместимость с Oculus (опционально) и Distant Horizons (опционально)

- **Без Oculus-шейдерпака (базовый стек Embeddium ± DH):** работают **100%** эффектов (color + spatial + overlays + depth-эффекты + custom `.fsh`).
- **С активным Oculus-шейдерпаком (`LightShaderCompat.isShaderPackInUse()`):**
  - В shadow-проходе (`isRenderingShadowPass()`) — мгновенный ранний выход.
  - Все **color / screen / overlay / LUT / VHS / vignette / distortion / custom color `.fsh`** эффекты работают полноценно поверх финального `mainRenderTarget`.
  - Для **depth-зависимых эффектов** (depth-туман, сонар, DoF, depth-outline) при активном шейдерпаке включается безопасный guard (проверка валидности глубины; при очищенной глубине depth-ветка мягко деградирует без артефактов вместо заливки всего экрана).
- **С Distant Horizons (клиент-опционально, на сервере DH нет):**
  - Все depth-эффекты используют мягкую sky-маску (`1.0 - smoothstep(0.9990, 0.9999, rawDepth)`), чтобы LOD-ландшафт DH не получал резкого шва на границе чанков.
  - Опциональный zero-dep мост `DhDepthBridge` (`DhApi$Delayed.renderProxy.getDhDepthTextureId()`) позволяет при желании учитывать глубину DH-ландшафта в depth-тумане/сонаре, с автоматическим fallback если DH не установлен.

---

## 3. Система приоритетов и режимы наложения (Compositing / Blend Modes)

По требованию пользователя система поддерживает **профессиональные режимы наложения слоёв** (как в Photoshop / After Effects / DaVinci Resolve / видеоредакторах) — как при **смешивании зон/слоёв друг с другом**, так и при **наложении цветовых заливок и текстурных PNG-оверлеев** на кадр!

### 3.1. Стек вычисления слоёв (от нижнего к верхнему)

1. **Зоны Visual Field** (все активные зоны, в которых находится игрок и не исключён), отсортированные по возрастанию **`priority` (`int`, по умолчанию `0`, диапазон `-1000..1000`)**.
   - Каждая зона имеет собственный плавный вес `w ∈ [0..1]` (interrupt-safe `fadeInTicks` / `fadeOutTicks` + опциональный пространственный градиент от краёв `edgeFeatherBlocks`).
2. **Персональные командные слои** (`/fm fx apply <targets> <layerId> ...`), отсортированные по `priority` (по умолчанию `100` — поверх зон, но можно задать любой `priority`, включая отрицательный — под зоны!).
   - Каждый командный слой имеет именованный `layerId` (например `role_monster`, `flashbang`, `poison`), таймер `durationTicks` (`-1` = бесконечно до `clear`) и плавную огибающую `fadeIn → hold → fadeOut`.
3. **Живой предпросмотр редактора** (если открыт `PostFxEditorScreen` и превью включено — перекрывает или показывается поверх для удобства настройки).

### 3.2. Режимы наложения слоя (`PostFxBlendMode`)

Каждый слой (зона, командный слой, заливка экрана, текстурный оверлей) поддерживает выбор режима наложения:

| Режим (`id`) | Название (RU) | Формула / Поведение | Типовой сценарий |
|---|---|---|---|
| `OVERRIDE` | **Перекрыть (Приоритет)** | Плавно вытесняет слои с меньшим приоритетом по весу `w` (`mix(lower, layer, w)`) | Смена локации: улица → тёмный подземный тоннель |
| `NORMAL` | **Обычный (Alpha)** | Классическое альфа-смешивание поверх нижних слоёв: `mix(B, S, a)` | Рамка камеры, визор, кровь по краям, полупрозрачный тинт |
| `ADD` | **Аддитивный (Сложение)** | `min(1, B + S * a)` | Вспышки, свечение, блики, флешбенг, засвет плёнки |
| `SUBTRACT` | **Вычитание (Subtract)** | `max(0, B - S * a)` | Агрессивное затемнение, «высасывание» света/цвета, ужас |
| `NEGATIVE` | **Негатив (Инверсия)** | `mix(B, 1.0 - B, a)` (опционально с тинтом `mix(B, (1.0 - B) * tint, a)`) | Аномалия, шок, удар, «потустороннее зрение», глитч-импульс |
| `MULTIPLY` | **Умножение (Multiply)** | `mix(B, B * S, a)` | Глубокое цветное затемнение, виньетки, грязное стекло, тени тоннеля |
| `SCREEN` | **Экран (Screen)** | `mix(B, 1 - (1 - B)*(1 - S), a)` | Мягкое высветление, дымка, светящийся туман без клиппинга |
| `OVERLAY` | **Перекрытие (Overlay)** | Контрастный комбо Multiply (тени) + Screen (света) | Кинематографичный контраст, стилизованные текстуры шума/плёнки |
| `SOFT_LIGHT` | **Мягкий свет (Soft Light)** | Деликатное контрастное тонирование (формула Pegtop/W3C) | Атмосферная цветокоррекция локаций без потери деталей |
| `HARD_LIGHT` | **Жёсткий свет (Hard Light)** | Интенсивное контрастное наложение (инверсия Overlay) | Резкие вспышки, сирены, тревога |
| `DIFFERENCE` | **Разница (Difference)** | `mix(B, abs(B - S), a)` | Психоделический/аномальный сдвиг, телепорт, помехи |
| `EXCLUSION` | **Исключение (Exclusion)** | `mix(B, B + S - 2*B*S, a)` | Более мягкий контрастный негатив / ретро-инверсия |
| `DARKEN` | **Затемнение (Min)** | `mix(B, min(B, S), a)` | Ограничение максимальной яркости кадра |
| `LIGHTEN` | **Осветление (Max)** | `mix(B, max(B, S), a)` | Подсветка тёмных зон / минимальный пол цвета |
| `COLOR_BURN` | **Затемнение основы (Burn)** | `mix(B, 1 - min(1, (1 - B)/max(S, 0.001)), a)` | Драматические обожжённые тени / хоррор |
| `COLOR_DODGE` | **Осветление основы (Dodge)** | `mix(B, min(1, B / max(1 - S, 0.001)), a)` | Радиоактивное / магическое свечение |

> **Как комбинируются параметры между зонами:**
> - Для слоёв с `OVERRIDE` в пределах одного `renderLayer` (`BELOW_UI` / `ABOVE_HUD`) параметры цветокоррекции/шейдера интерполируются плавно по весу `w` с более низким приоритетом (interrupt-safe экспоненциальное сглаживание — выход посреди fade-in плавно разворачивает анимацию без скачка).
> - Слои с любым не-`OVERRIDE` режимом (`ADD`, `SUBTRACT`, `NEGATIVE`, `MULTIPLY`, `SCREEN`, `OVERLAY`, `DIFFERENCE`, `NORMAL` и др.) **стекируются поверх** итоговой картинки предыдущих слоёв с выбранной формулой блендинга — поэтому можно свободно совместить: *Зона тоннеля (`priority=0, OVERRIDE`)* + *Кровавый оверлей монстра (`priority=100, NORMAL/MULTIPLY`)* + *Краткий шок-негатив (`priority=200, NEGATIVE, 10 тиков`)*!

---

## 4. Модель данных: пресеты, зоны, исключения и дефолтный пак

### 4.1. Структура пресета (`PostFxPreset`)

Каждый пресет хранится в компактном NBT/JSON и поддерживает **Copy / Paste одной строкой** через буфер обмена:

- **Метаданные:** `id` (`[a-z0-9_/-]`), `displayName`, `builtIn` (флаг дефолтного пака — можно клонировать и переопределять), `renderLayer` (`BELOW_UI` | `ABOVE_HUD`), `blendMode` (`PostFxBlendMode`), `masterStrength` (`0..1`).
- **Блок 1 — Заливка / Тинт экрана:** `tintEnabled`, `tintColor` (RGB), `tintOpacity` (`0..1`), `tintBlendMode` (все 16 режимов!).
- **Блок 2 — Цветокоррекция (Color Grading) & 3D LUT:**
  - `exposure` (`-4..+4`), `contrast` (`0..3`), `saturation` (`0..3`), `temperature` (`-1..+1`), `tintShift` (`-1..+1`),
  - `lift` (RGB тени), `gamma` (RGB средние), `gain` (RGB света),
  - `invertAmount` (`0..1` — быстрый слайдер негатива прямо в цветокоррекции!),
  - `lutId` (опционально 2D-strip PNG из `frontmine/postfx/luts/`, грузится в `GL_TEXTURE_3D`), `lutStrength` (`0..1`).
- **Блок 3 — Виньетка:** `vignetteEnabled`, `vignetteColor`, `vignetteRadius` (`0..1.5`), `vignetteSoftness` (`0.01..1.5`), `vignetteIntensity` (`0..1`), `vignetteBlendMode`.
- **Блок 4 — Текстурный PNG-оверлей (до 2 слоёв в одном пресете):**
  - `overlayId` (встроенный ресурс или `.png` из `frontmine/postfx/overlays/`), `opacity` (`0..1`), `blendMode`, `scale` (`0.25..4.0`), `scrollX/Y` (скорость прокрутки UV), `pulseScale` (дыхание масштаба), `tileMode` (`CLAMP` | `REPEAT`), `tintColor`.
- **Блок 5 — Камерные, ретро и пространственные эффекты (комбинируемые):**
  - **VHS / CRT / Старая камера:** `scanlineStrength`, `scanlineDensity`, `grainStrength`, `barrelDistortion` (`-0.5..+0.5`), `chromaticAberration` (`0..0.05`), `glitchStrength`, `glitchSpeed`, `sepiaAmount`.
  - **Размытие / DoF:** `blurStrength` (`0..1`), `dofEnabled`, `dofFocusDist`, `dofFocusRange`.
  - **Пикселизация / Искажение:** `pixelSize` (`1..32`), `waveDistortionStrength`, `waveDistortionSpeed` (подводный/тепловой эффект).
  - **Глубинные эффекты (Depth-Aware):**
    - `depthFogEnabled`, `depthFogColor`, `depthFogStart`, `depthFogDensity`,
    - `nightVisionStrength` + `nightVisionColor`,
    - `thermalStrength` + `thermalRange`,
    - `sonarEnabled` (`sonarColor`, `sonarSpeed`, `sonarRange`, `sonarWidth`),
    - `edgeOutlineStrength` (`edgeColor`, `edgeThreshold` — 4-tap Roberts Cross).
- **Блок 6 — Математическая анимация (модуляторы, до 4 дорожек на пресет):**
  - Каждая дорожка связывает **цель (`target`)** (`MASTER_STRENGTH`, `TINT_OPACITY`, `VIGNETTE_INTENSITY`, `OVERLAY_OPACITY`, `EXPOSURE`, `SATURATION`, `INVERT`, `BLUR`, `CHROMATIC`, `GLITCH`, `DISTORTION`, `CUSTOM_PARAM_1..4`) с:
    - **Кривой (`waveform`):** `SINE`, `PULSE_HEARTBEAT`, `TRIANGLE`, `SAWTOOTH`, `SQUARE`, `FLICKER`, `NOISE_1D`, `EXP_DECAY`, `FADE_LOOP`,
    - `speedHz` (`0.01..20`), `minVal`, `maxVal`, `phase` (`0..1`), `duty` (для импульса).
- **Блок 7 — Кастомный GLSL-шейдер (`.fsh`):**
  - `customShaderId` (файл из `frontmine/postfx/shaders/<id>.fsh`), `customParams` (`float[4]` — `uParam1..uParam4`, анимируются модуляторами!), `customColor` (`uColor`).

### 4.2. Серверная библиотека пресетов + встроенный дефолтный пак

- **Хранение на сервере:** `PostFxPresetSavedData` (`frontmine_postfx_presets.dat`, глобально на мир — Overworld data) + экспорт/импорт JSON в `frontmine/postfx/presets/` при желании.
- **Дефолтный встроенный пак (~16 готовых пресетов + базовые процедурные/PNG текстуры в ресурсах мода):**
  1. `tunnel_dark` — холодная тёмная цветокоррекция подземных тоннелей (поджатые тени, слабая сине-зелёная дымка, мягкая виньетка).
  2. `bunker_gritty` — тяжёлый бункерный грейдинг (высокий контраст, десатурация, лёгкое зерно плёнки).
  3. `old_camera_vhs` — анимированная старая VHS-камера (сканлайны, зерно, хроматика, периодические глитч-строки, лёгкая бочка CRT).
  4. `cctv_green` — камера наблюдения (монохромный зелёный/серый тинт, сканлайны, виньетка, статика).
  5. `film_noir` — ч/б нуар с высоким контрастом и тёплым зерном.
  6. `monster_blood` — **ролевой визуал монстра**: текстурный красный краёвой оверлей (пульсирующие вены/кровь по бокам), лёгкий красный тинт, пульсация сердцебиения, повышенный контраст.
  7. `monster_hunter` — хищное ночное/тепловое зрение с красной виньеткой.
  8. `night_vision` — классический ПНВ (зелёный фосфор, усиление яркости, шум, круглая рамка).
  9. `thermal_vision` — тепловизор (4-ступенчатая палитра по глубине и яркости).
  10. `sonar_pulse` — расширяющаяся глубинная волна сонара с подсветкой контуров.
  11. `negative_anomaly` — инверсия цветов (`NEGATIVE`) с пульсацией и хроматической аберрацией.
  12. `flashbang` — резкая белая вспышка (`ABOVE_HUD`, `ADD`) с экспоненциальным затуханием и кратким размытием.
  13. `blackout` — плавное полное затемнение экрана (`ABOVE_HUD`, `NORMAL`, чёрная заливка — идеально для переходов/катсцен).
  14. `frost_edges` — текстурный оверлей инея по краям + холодная температура.
  15. `heat_mirage` — тёплое марево с волновым искажением и золотистым грейдингом.
  16. `underwater_abyss` — глубоководный синий depth-туман + мягкое волновое искажение.

*(Любой дефолтный пресет можно сразу назначать на зону или вызывать командой, а также клонировать и донастраивать в GUI.)*

### 4.3. Блок зоны, палка-редактор и списки исключений

- **Блок `frontmine:visual_field`** (`VisualFieldBlock` + `VisualFieldBlockEntity` + `VisualFieldSavedData` по измерениям — мега-зоны работают даже при выгруженном чанке блока, полностью аналогично `SoundPlayerSavedData`).
- **Палка `frontmine:visual_configurator`** (`VisualConfiguratorItem` — строго Creative-only):
  - `Shift + ПКМ` по блоку `Visual Field` — привязка палки к зоне (без ограничения дистанции).
  - `ПКМ` по двум углам — добавление или вырезание CSG-кубоида (`ZoneSet`, до 256 боксов; переключение `Add ↔ Cut` колёсиком / `Shift + ПКМ` в воздух).
  - `ПКМ` по блоку `Visual Field` — открывает GUI-редактор зоны (`VisualFieldScreen`).
  - При удержании палки — 3D x-ray подсветка границ всех кубоидов привязанной зоны (общий переиспользуемый `ClientZoneHighlightRenderer.drawZone`, цвет бирюзово-фиолетовый, чтобы визуально отличаться от зелёного Sound Player).
- **Настройки каждой зоны:**
  - `enabled` (вкл/выкл), `name`, `priority` (`-1000..1000`),
  - `presetId` (ссылка на серверный пресет **ИЛИ** встроенный inline-эффект прямо в блоке!),
  - переопределение `blendMode` и `renderLayer` (`BELOW_UI` / `ABOVE_HUD`) и множителя силы `strength` (`0..1`),
  - `fadeInTicks` (`0..400`), `fadeOutTicks` (`0..400`), `edgeFeatherBlocks` (`0..32` — плавное нарастание при входе внутрь границ),
  - **Список исключений / Белый список:**
    - `filterMode`: **`BLACKLIST` (Исключения — по умолчанию: работает на всех, КРОМЕ списка)** | **`WHITELIST` (Только для списка)**.
    - Записи фильтра: ник игрока (резолвится в UUID + хранит имя), `uuid:<uuid>`, `tag:<scoreboardTag>` (например `tag:monster` или `tag:admin`), `team:<teamName>`.
    - Редактируется прямо в GUI блока (поле ввода + кнопки `+ Добавить` / `× Удалить` + быстрая кнопка «Добавить себя») и через команды `/fm fx zone ...`.
- **Дополнительно:** поддержка привязки блока `Visual Field` к `frontmine:structure_anchor` (или естественный перенос блока/NBT через WorldEdit, с авто-пересчётом относительных координат `ZoneSet` при вставке — по аналогии с `StructureAnchorBlockEntity`).

---

## 5. Кастомные шейдеры и доставка файлов (`frontmine/postfx/`)

Зеркалирует проверенный пайплайн `frontmine/audio/` (`AudioDeliveryManager`, `LibraryWatcher`, `S2CFileChunkPacket`, `ClientFileReceiver`, `AutoModpackBridge`):

- **Каноническая папка на сервере:**
  - `frontmine/postfx/shaders/*.fsh` — пользовательские GLSL `#version 150` фрагментные шейдеры (макс. 256 КБ на файл),
  - `frontmine/postfx/overlays/*.png` — текстурные оверлеи (RGBA8, макс. 8 МБ),
  - `frontmine/postfx/luts/*.png` — 2D-strip 3D LUT (`256×16` или `1024×32`, авто-конвертация в `GL_TEXTURE_3D`),
  - `frontmine/postfx/presets/*.json` — опциональные JSON-пресеты для массового импорта/бэкапа.
- **Автодоставка клиентам:** поверх MC-соединения (`frontmine:postfx`, 16 KiB чанки, SHA-1 верификация, `MAX_IN_FLIGHT=2`, кэш в `<gameDir>/frontmine/postfx/`) + опциональное зеркало в `automodpack/host-modpack/main/frontmine/postfx/` + `WatchService` hot-reload.
- **Контракт кастомного `.fsh` (GLSL `#version 150`):**
  - Мод автоматически подставляет вертексный fullscreen-треугольник (`in vec2 vUv;`) и стандартные uniform'ы (в духе Veil):
    ```glsl
    uniform sampler2D uSceneColor;   // текущий цвет кадра
    uniform sampler2D uWorldDepth;   // глубина мира (0..1; 1.0 = небо)
    uniform sampler2D uOverlayTex;   // привязанная PNG-текстура оверлея (если выбрана)
    uniform vec2  uScreenSize;       // ширина, высота в пикселях
    uniform float uTime;             // монотонное время в секундах
    uniform float uStrength;         // итоговый вес эффекта 0..1 (уже с fade и анимацией!)
    uniform vec4  uColor;            // выбранный в GUI цвет (RGBA)
    uniform vec4  uParams;           // uParam1..uParam4 (настраиваемые в GUI + анимируемые!)
    uniform float uNear;             // ближняя плоскость
    uniform float uFar;              // дальняя плоскость
    uniform mat4  uInvProj;          // обратная матрица проекции
    uniform mat4  uViewToWorld;      // поворот view -> world
    ```
  - **Безопасность компиляции:** при синтаксической ошибке в пользовательском `.fsh` игра **не крашится**; шейдер помечается как `FAILED`, точная строка ошибки GLSL логируется и показывается в чате Creative-редактору при попытке предпросмотра/reload.

---

## 6. Команды (`/frontmine fx` / `/fm fx`, OP level 2)

Все команды работают от игроков-OP, из консоли и **из командных блоков**:

- **Персональные эффекты (видны ТОЛЬКО выбранным целям):**
  - `/fm fx apply <targets> <layerId> <presetId> [durationTicks] [fadeInTicks] [fadeOutTicks] [strength] [blendMode] [layer:below_ui|above_hud] [priority]`
  - `/fm fx shader <targets> <layerId> <shaderId> [durationTicks] [fadeIn] [fadeOut] [strength] [p1] [p2] [p3] [p4]`
  - `/fm fx tint <targets> <layerId> <hexColor> <opacity> [blendMode] [durationTicks] [fadeIn] [fadeOut] [below_ui|above_hud]` — быстрый однострочный тинт/вспышка/затемнение без создания пресета!
  - `/fm fx clear <targets> [layerId|all] [fadeOutTicks]`
- **Библиотека пресетов:**
  - `/fm fx preset list`
  - `/fm fx preset info <presetId>`
  - `/fm fx preset delete <presetId>`
  - `/fm fx preset clone <sourceId> <newId>`
  - `/fm fx preset paste <presetId> <presetString>`
- **Управление зонами (исключения и переключение из командных блоков):**
  - `/fm fx zone list`
  - `/fm fx zone enable|disable <zoneIdOrPos>`
  - `/fm fx zone preset <zoneIdOrPos> <presetId>`
  - `/fm fx zone exclude add|remove|clear|list <zoneIdOrPos> <playerOrTagOrTeam>`
  - `/fm fx zone mode <zoneIdOrPos> blacklist|whitelist`
- **Файлы и диагностика:**
  - `/fm fx reload` — пересканировать `frontmine/postfx/`, разослать манифест клиентам и перекомпилировать изменённые `.fsh`.
  - `/fm fx status` — статистика доставки, активных зон, пресетов и ошибок компиляции шейдеров.
- **Клиентская Creative-команда:**
  - `/fmfx` — открыть редактор библиотеки пресетов (`PostFxEditorScreen`, только в Creative).
  - `/fmfx preview on|off` — быстрый локальный тумблер постпроцесса для строителя в Creative.

---

## 7. Поэтапный план реализации (Фаза 8 → `v1.0.0`)

1. **Этап 8.1 — Ядро данных, библиотека пресетов, зоны и команды (`v0.1.19`):**
   - `PostFxBlendMode`, `PostFxRenderLayer`, `PostFxPreset`, `BuiltInPresets` (16 дефолтных пресетов + встроенные PNG-оверлеи крови/инея/рамки камеры), `PostFxPresetSavedData`, `PostFxClipboard`.
   - `VisualFieldBlock`, `VisualFieldBlockEntity`, `VisualFieldSavedData` (переиспользование `ZoneSet`/`AmbientZone`), `VisualConfiguratorItem`, вынесение общего `ClientZoneHighlightRenderer.drawZone`.
   - Канал `frontmine:postfx` (v1), серверный тикер оценки зон + исключений (`blacklist`/`whitelist` по UUID/имени/`tag:`/`team:`), персональные командные слои, полное дерево команд `/fm fx ...`.
2. **Этап 8.2 — GLSL `#version 150` движок, редакторы и `AxiomBridge`/`DecorModBridge` (`v0.1.20`):**
   - `PostFxRenderer` (Uber Point Pass + Ping-Pong FBO + все 16 режимов блендинга + 3D LUT + `BELOW_UI` / `ABOVE_HUD` слои + безопасный `GL_R32F` depth snapshot + Oculus/DH guards).
   - `PostFxEditorBypass` (`AxiomBridge` + `DecorModBridge` + автопауза во всех редакторах FrontMine).
   - Creative-only GUI: `VisualFieldScreen` (настройка зоны, приоритет, fade, фильтр исключений, выбор пресета) и `PostFxEditorScreen` (конструктор пресета с HSV-колесом, слайдерами, модуляторами анимаций, выбором оверлеев/шейдеров, Copy/Paste, живым предпросмотром).
3. **Этап 8.3 — Серверная доставка `frontmine/postfx/` и кастомные `.fsh` (`v0.1.21`):**
   - `PostFxDeliveryManager`, `PostFxLibrary`, `PostFxWatcher`, `PostFxFileTransferManager`, `ClientPostFxSync`, `ClientPostFxReceiver`, `AutoModpackBridge` расширение.
   - Живая компиляция пользовательских `.fsh` с отчётом об ошибках в чат редактора, загрузка `.png` оверлеев и 2D-strip → `GL_TEXTURE_3D` LUT.
4. **Финализация `v1.0.0`:**
   - Полный аудит `forge-reviewer`, проверка `javap` (0 JOML `invokeinterface`), `gradlew build resumeTest`, финальная документация и релизный чек-лист для связки **FrontMine + DecorMod + Axiom + Embeddium + DH + Oculus + VS2 + True Darkness**.
