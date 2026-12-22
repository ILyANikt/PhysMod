# FrontMine Custom Lights — Архитектура и дизайн (`com.physmod.lights.*`)

> **Фаза 7.1 (v0.1.12):** прямой CC0-порт deferred screen-space освещения `cotiipriv/customlights` на Forge 1.20.1 с расширениями FrontMine:
> изолированный full-res пасс для теневых/анимированных огней (идея 1.0.5), прогрев GLSL-шейдеров, полная совместимость с **Embeddium** / **Oculus (Iris)** / **Distant Horizons**, и нативная поддержка кораблей **Valkyrien Skies 2** (якорение в shipyard-координатах + честные тени переборок корабля без пересборки 3D-сетки при движении!).

---

## 1. Лицензия и происхождение (CC0-1.0)

- 6 GLSL-шейдеров (`src/main/resources/assets/frontmine/shaders/light/`): `light.vsh`, `common.glsl`, `gbuffer.fsh`, `surface.fsh`, `atmosphere.fsh`, `composite.fsh` и алгоритмы рендера/3D-окклюзии основаны на [`cotiipriv/customlights`](https://github.com/cotiipriv/customlights) (**CC0-1.0 Universal**).
- Полная атрибуция и уведомление поставляются внутри jar в `META-INF/licenses/CC0-1.0.txt`.
- Все 6 шейдеров используют чистый OpenGL **`#version 150`** без UBO/SSBO и без зависимостей от ядра Minecraft `ShaderInstance` (собственный загрузчик `LightShader` с поддержкой `#include "common.glsl"`).

---

## 2. Серверный авторитет, хранение и сеть (Track A)

- **Модель (`com.physmod.lights.model.*`, dedicated-server safe):**
  - `LightAnchorType`: `STATIC`, `FOLLOW`, `FLASHLIGHT`, `VS_SHIP`.
  - `LightShape`: 26 процедурных форм (shader ID `0..27`, без устаревших 9 и 19):
    - Статические (12): `SPHERE`, `PAD`, `CONE`, `INVERTED_CONE`, `SPOTLIGHT`, `BEAM`, `RING`, `BOX`, `STAR`, `CROSS`, `TRIANGLE`, `FLASHLIGHT`.
    - Анимированные (14): `SIREN`, `FIRE`, `PORTAL`, `LIGHTNING`, `AURORA`, `RIPPLE`, `PLASMA`, `TORNADO`, `SINGULARITY`, `RUNE`, `FLARE`, `MIST`, `COMET`, `LASER_DOOR`.
  - `LightColors`: 24 именованных цвета, `#RRGGBB`, анимированный `"party"` (HSV-радуга), а также тёмные/затемняющие источники (`"black"`, `"shadow"`, `"#000000"`).
  - `LightData`: неизменяемый `record` со строгой санитизацией, NBT и `FriendlyByteBuf` сериализацией.
- **Персистентность (`LightSavedData`):**
  - Хранится на сервере в `data/frontmine_lights.dat` (`SavedData` на Overworld / по измерениям), заменяя Paper-плагин оригинала.
  - Сервер периодически резолвит `tag:<name>` в списки `UUID` и рассылает дельты клиентам (клиенты не получают scoreboard-теги сущностей от ванильного сервера).
- **Сетевой канал (`frontmine:lights`):**
  - Выделенный Forge `SimpleChannel` (`S2CFullSync`, `S2CUpsert`, `S2CRemove`, `S2CTagTargets`).
  - Точки входа на клиенте (`ClientLightManager`): `onFullSync(dimension, lights)`, `onUpsert(light)`, `onRemove(id)` (`""` = clear all), `onTagTargets(map)`.
- **Команды:** `/frontmine light ...` (`/fm light ...`) для создания, редактирования, привязки к сущностям/кораблям VS2, фонарика, групп, списка и удаления.

---

## 3. Клиентский 4-проходный пайплайн (`com.physmod.lights.client.*`)

### 3.1 Хуки в цикл рендера (6 компактных миксинов, БЕЗ MixinExtras)

Все миксины зарегистрированы строго в `"client"` в `frontmine.mixins.json` и используют только стандартный SpongePowered Mixin 0.8.5:

1. `GameRendererMixin` (`@Mixin(GameRenderer.class)`):
   - `renderLevel` `HEAD` → `LightRenderer.beginFrame(mainCamera, partialTicks)`
   - `renderItemInHand` `HEAD` → `LightRenderer.beforeHand()`
   - `renderLevel` `RETURN` → `LightRenderer.afterHand(RenderSystem.getProjectionMatrix())`
2. `ClientLightEvents` (`RenderLevelStageEvent.Stage.AFTER_LEVEL`):
   - Срабатывает ровно между `LevelRenderer.renderLevel(...)` и `GameRenderer.renderItemInHand(...)` с точными `poseStack` (view rotation) и `projectionMatrix` (world projection) → вызывает `LightRenderer.afterWorld(poseStack, projection)` без `LocalCapture`/`@WrapOperation`!
3. `ShaderInstanceAccessor`: сброс `lastProgramId = -1` и `lastAppliedShader = null` после наших raw GLSL программ (`forgetBoundShader()`).
4. `LightTextureAccessor`: доступ к in-memory `lightPixels` для адаптации `surfaceGain` и `AreaLight` под ванильную освещённость.
5. `LevelRendererAccessor` + `RenderChunkInfoAccessor`: список видимых чанк-секций `renderChunksInFrustum` для ванильного section-culling (когда Embeddium не установлен).
6. `ClientLevelMixin`: `@Inject(method = "sendBlockUpdated", at = @At("TAIL"))` → `OcclusionGrids.blockChanged(pos)` (автоматически покрывает и мир, и shipyard-блоки VS2!).

### 3.2 Четыре прохода рендера + Isolated Full-Res Pass (1.0.5)

1. **Захват сцены (`CopyTarget`):**
   - После `AFTER_LEVEL` копируется буфер глубины мира (`WORLD_DEPTH`), а в `afterHand` — цвет и глубина с рукой (`SCENE_COPY`).
   - Внутренний формат глубины (`GL_TEXTURE_INTERNAL_FORMAT`) определяется автоматически (поддерживает и `GL_DEPTH_COMPONENT*`, и `GL_DEPTH24_STENCIL8` / `GL_DEPTH32F_STENCIL8` при активных шейдерпаках Oculus), пересоздавая FBO при смене формата.
2. **Pass 1 — G-Buffer (`RGBA32F`, `gbuffer.fsh`):**
   - Реконструирует мировые нормали (`rgb`) из буфера глубины с защитой краёв и знаковую глубину (`a`: `< 0` для руки от первого лица, `0` для неба).
   - Компенсирует view bobbing через `WorldEye`/`HandEye`, извлечённые из `InvWorldProjection`/`InvHandProjection`.
3. **Pass 2 — Surfaces (`RGBA16F`, `surface.fsh`) с изолированным full-res пассом:**
   - Блендинг `GL_ONE, GL_ONE / GL_ONE, GL_ONE_MINUS_SRC_ALPHA` (аддитивный RGB + ассоциативное затемнение, порядок источников не важен).
   - Scissor-тест по 8 углам локального OBB света.
   - **Изолированный full-res пасс (1.0.5):** если пресет качества имеет `lightDivisor > 1` (`LOW=4`, `MEDIUM=2`, `HIGH=2` — дефолт), обычные источники (`!castsShadows && !isAnimated`) рисуются в half/quarter-res `LIGHTING`, а источники с тенями или анимированным силуэтом — в отдельный full-res таргет `LIGHTING_FULL` (со своим `GBUFFER_FULL`). Одна лампа с тенью больше не сбрасывает все остальные 50 сфер в full-res!
   - Плавный fade-out мелких далёких огней (`MIN_PIXELS = 1.0` → `FADE_PIXELS = 3.5` px, аналогично `4..8` px для атмосферы).
4. **Pass 3 — Volumetric Atmosphere (`RGBA16F`, `atmosphere.fsh`):**
   - Аналитический интеграл `sphereGlow` для сфер и jittered raymarching с цилиндрическим клиппингом для конусов/прожекторов/анимированных форм + эмиссивный `Luminosity`.
   - Адаптивный бюджет шагов (`HAZE_SHARE = 8`, `screenCoverageBudget`).
5. **Pass 4 — Composite (`composite.fsh`):**
   - Быстрый early-discard по 2×2-выборке (`nearbyLight`).
   - 4×4 depth-aware bilateral upsample для `Lighting` и `Atmosphere`, прямое `texelFetch` слияние `LightingFull` при `HasFullLighting == 1`.
   - Мягкий shoulder roll-off по `AreaLight` и яркости пикселя (сохраняет контраст текстур и цветность).
   - Полное восстановление всех GL-состояний (VAO, юниты текстур 0..7 включая 3D, программа 0, `forgetBoundShader()`, маски, блендинг, cull, depth).

### 3.3 Прогрев шейдеров (Warmup) и конфиг

- `PhysModClientConfig`: `lights.lightsEnabled` (`true`) и `lights.lightsQuality` (`0..3`, default `2 = HIGH`).
- На первом `ClientTickEvent.END` (и после `F3+T` через `RegisterClientReloadListenersEvent`) вызывается `LightRenderer.warmupIfNeeded()`, компилирующий все 4 шейдера и создающий VAO заранее — без микрофриза при появлении первого света.
- На `LoggingOut` очищаются списки огней и 3D-сетки; на `GameShuttingDownEvent` освобождаются все FBO, текстуры, VAO и GLSL-программы.

---

## 4. Совместимость: Embeddium, Oculus/Iris, Distant Horizons

- **`LightShaderCompat`** работает без compile-зависимостей через `MethodHandles` (lazy-init, fail-open):
  - **Oculus / Iris:** биндит `net.irisshaders.iris.api.v0.IrisApi` (fallback `net.coderbot.iris.api.v0.IrisApi`):
    - `isRenderingShadowPass()` — полный пропуск всех хуков во время shadow-прохода (свет не ломает shadow map).
    - `isShaderPackInUse()` — отключает двойную компенсацию `vanillaLights()` (`surfaceGain = 1.0`) и корректно помечает `handDrawn = false` (шейдерпаки рисуют руку в своём буфере).
  - **Embeddium / Sodium:** биндит `EmbeddiumWorldRenderer` / `SodiumWorldRenderer` (`instanceNullable()` + `isBoxVisible(...)`) для точного отсечения огней за стенами/под землёй.
  - **Distant Horizons:** корректно работает поверх основного depth-буфера MC; `FarDistance` ограничивает атмосферный raymarch дальностью рендера.

---

## 5. Valkyrien Skies 2: якорение на кораблях и Shipyard-тени

- **Якорение (`LightAnchorType.VS_SHIP`):**
  - Свет хранит `shipId` и фиксированные локальные координаты `(x, y, z)` + локальную ориентацию `(yaw, pitch, roll)` в shipyard-пространстве корабля.
  - Каждый кадр `ClientLightManager` находит `ClientShip` (быстрый ABI-стабильный путь `VsBridge.getShipAt` + рефлективный fallback `getShipObjectWorld().getLoadedShips().getById(shipId)`, безопасный на **VS 2.3 и VS 2.4**).
  - Позиция преобразуется через интерполированный `ClientShip.getRenderTransform().getShipToWorld()`, ортонормированный 3×3 базис поворачивается кватернионом `getShipToWorldRotation()` — прожектор/сирена/фонарь движется плавно на частоте кадров и освещает **и сам корабль, и окружающий статичный мир**!
  - Для `VS_SHIP` пропускается Embeddium/vanilla world chunk-section culling (остаётся точный frustum-тест по мировому AABB), так как блоки корабля физически лежат в shipyard-чанках.
- **Shipyard-тени (`OcclusionGrids` + `common.glsl`):**
  - 3D-текстура `GL_R8` (до `36×36×36`, 8-битная маска октантов `VoxelShape` + теги `#frontmine:blocks_light` и `#frontmine:passes_light`) кэшируется по ключу `(shipId, snapX, snapY, snapZ, size)` в **shipyard-координатах**.
  - При движении и вращении корабля локальная позиция света не меняется → **ноль пересборок 3D-сетки**! Пересборка происходит только при реальном изменении блока на корабле (`ClientLevelMixin.sendBlockUpdated`).
  - В `common.glsl` добавлены `uniform int uOccIsShip;` и `uniform mat4 uOccWorldToShip;`.
  - На CPU в **64-битной `double`-точности** собирается матрица:
    `uOccWorldToShip = T(-gridMin) * ClientShip.getRenderTransform().getWorldToShip() * T(cameraPos)`
    что полностью устраняет потерю точности `float32` на огромных координатах shipyard (`±20_000_000`), после чего полублочный DDA в `blockVisibility(...)` трассирует луч прямо по `Occupancy` корабля — переборки, палубы и закрытые двери корабля отбрасывают честные тени как на интерьер корабля, так и на землю под кораблём!

---

## 6. План Фазы 7.2 (Редактор, Gizmo, Анимации)

- Переиспользование общего `com.physmod.client.gizmo.WorldGizmo` (`MOVE` / `ROTATE` / `SCALE` + `Ctrl`-снап) для интерактивного перемещения, вращения и растяжки источников света прямо в 3D-мире (включая `VS_SHIP` через `worldToShip`).
- Полноценный GUI-редактор (`LightEditorScreen` в тёмной теме FrontMine) + инструмент мапмейкера (`frontmine:light_editor`).
- 32 пресета серверно-синхронизируемых анимаций (`PULSE`, `BREATHE`, `FLICKER`, `ROTATION`, `SWAY`, `STROBE`, `LIGHTNING`, и т.д.) + групповое включение/выключение (`LightGroups`) с плавным fade.
- Клиентские подкоманды качества/статистики (`/fm light client quality|toggle|stats`) и опциональный экран настройки в Mods → Config.

## Раунд 0.1.14 (2026-12-05) — overhaul по 12+3 пунктам обратной связи
- **Gizmo (п.1,12):** новый `com.physmod.client.gizmo` по `GIZMO_SYSTEM_REFERENCE.md`: `GizmoMatrices` (concrete-only JOML, 0 `invokeinterface org/joml`), `ClientGizmoHook` (захват V/P/cameraPos/partialTick на `AFTER_TRANSLUCENT_BLOCKS` + skip Oculus shadow pass, double-precision camera-relative проекция и unproject курсорного луча), `WorldGizmo` (аналитические 3D-ray пересечения: ось/плоскость/кольцо; RGB-стрелки, белый квадрат free-move, зелёное/красное кольца yaw/pitch, оранжевый Aim-knob, жёлтый Radius-ромб, cyan Stretch-квадраты, purple Pivot; Ctrl-снап 0.5/15°/0.1, Shift fine; экспоненциальная интерполяция позиции; release-only sync), `GizmoMovementFreeze` (пин игрока на время drag).
- **Loot (п.2,6):** per-spot `showRing` (`DATA_SHOW_RING`, NBT `ShowRing`, protocol `frontmine:loot` v3), тумблер в Marker-вкладке и `/fm loot ring <true|false> [<id>]`; кольцо скрыто для обычных игроков (подбор работает), тусклый маркер только для креатива с жезлом; ВСЕ редакторы loot строго Creative (`EditorPermissions`).
- **Lights volumetric (п.3):** пресеты форм из оригинала 1.0.5+ (`LightShape.default*`: atmosphere 1.2..7.0, radius/distance/intensity/angle/color, seeThrough=false у cone/spotlight/beam/flashlight/siren) применяются при создании и смене формы; `SCATTER 0.65`, чёткая граница lit/unlit воздуха (`spotlightDensity`/`density` с soft от blur), hazeDivisor=lightDivisor (half-res максимум), шаги 16..48.
- **Тени (доп.п.):** `OcclusionGrids.MAX_HALF=24`, учёт `canOcclude+isCollisionShapeFullBlock`, DDA `startCell` вместо `startBlock` (тонкие стены больше не пропускают свет), адаптивный normal bias в `surface.fsh`/`atmosphere.fsh`, отсечение back-facing поверхностей; GPU DDA по 3D R8-текстуре (экономичнее per-light raycast).
- **Редактор (п.4,5,7,8,10):** `LightEditorScreen` rebuilt: докируемая слева/справа resizable/collapsible панель, вкладки Light/Saved, живой 3D-мир с рамками/маркерами/ID-бейджами (`LightWorldOverlayRenderer`) и inline `WorldGizmo`; HSV/RGB color wheel + value bar (`ColorWheelWidget`); слайдеры с reset-кнопками; переключатель anchor Static/Follow/Flashlight/Ship; Rename/TP/ON-OFF; History-панель справа сверху с Restore + Undo/Redo (Ctrl+Z/Y, `LightHistoryManager`, `config/frontmine/light_history.json`, 16 записей); нижняя paste/command-строка (`LightPasteParser`, Copy cmd/Paste/Copy props/Paste props/Save); WASD+Space/Shift полёт и ПКМ-обзор при открытой панели; хоткей `J` ребиндится через Controls (consumeClick + matches), закрытие тем же кейбиндом.
- **Предмет (п.7):** `frontmine:light_editor` (креатив-вкладка, тултип, ПКМ/Shift+ПКМ), строго Creative.
- **Команды (п.9):** полный `/fm light`: set (pos+shape presets или aim), follow, flashlight [off], enable/disable/toggle, tp, move <pos> [easing ticks], rotate, rename, anchor, prop (все свойства), stretch/pivot/angle/luminosity/seethrough/vanillagrid, paste, group enable/disable/remove/list, attachship/detachship, remove [all]/removegroup/clear, animate, editor/editoritem, list ([TP]/[ON-OFF]/[EDIT]/[DEL]); работают из командных блоков/консоли (OP2), editor — только Creative.
- **Привязка к сущностям (п.11):** `delayedLook` теперь для ВСЕХ целей (remote-игроки/мобы тоже плавно, минимум 0.45 тика), offset по right/up/look-базису, `cameraDelay` 0..20, `visibleFirstPerson`; свет синхронизируется всем игрокам измерения (S2C upsert).
- **Верёвка (доп.п.):** pay-out больше не блокируется stretch-gate; retract floor (immovable ends → endDist; physical → endDist/(1+stretch%)); extendBase снап при перетянутом старом сейве; reducedMass вместо max(mA,mB); k=500*mEff (cap 1e8); mass-scaled maxForce (150*mEff, 2.5e4..2.5e7) в VsCompat23/24; односторонний осевой damper 60 Hz в `PhysObjectCore` (только taut+separating, impulse-clamp, TTL); `rope.debugLog` default false + периодические tick-логи переведены в DEBUG (спам консоли устранён).
- **Сеть:** `frontmine:lights` protocol `"3"` (+ `C2STeleportToLightPacket`, `S2CLightMovePacket`, rename/enable/group actions); NBT 100% совместим с 0.1.12/0.1.13.
- Lang parity **416/416**; jar `frontmine-forge-1.20.1-0.1.14.jar` = 1 484 839 B (main == -all).

## Раунд 0.1.15 (2026-12-05) — фиксы кодировки, видимости Gizmo/HSV-круга, Keyframes, Ambient Fade-In и производительности
- **Кодировка (п.1):** восстановлен чистый UTF-8 без BOM в `ru_ru.json` и `en_us.json`, добавлен `filteringCharset = 'UTF-8'` в `build.gradle`.
- **Видимость Gizmo и RGB-круга (п.2, 4):** исправлен winding order (CCW в NDC / отрицательная ориентированная площадь в screen space Y-down) для `ColorWheelWidget` (сектора + кольцо) и `WorldGizmo` (`drawThickLine` + наконечники стрелок + автоматический front-face guard в `emitQuad`); цветные пресеты переписаны на `ColorSwatchWidget` (рендерятся поверх панели, живой градиент для `party`, tooltip с названием цвета).
- **Ключевые состояния (п.3):** добавлены `LightKeyframe` и `LightKeyframes` (до 32 кадров на свет, `Loop`/`Ping-Pong`, 6 easing, детерминированная серверно-синхронная интерполяция позиции/углов/цвета/размеров/атмосферы/растяжки/угла, zero-GC hot path), UI-секция Keyframes в `LightEditorScreen` с режимом правки кадра (пауза воспроизведения), команды `/fm light keyframe ...` + `animate color_transition`/`size`, поддержка `kf:`/`colors:`/`size:` в `LightPasteParser`. Протокол `frontmine:lights` → `"4"`, NBT обратно совместим.
- **Производительность больших светов и теней (п.6):** тени выключены по дефолту у всех 26 форм (`defaultSeeThrough = true`); `LightQuality` hazeDivisor 8/4/4/2 (как в оригинале), `OcclusionGrids.MAX_HALF = 16` (36³), большие и внутрикамерные света остаются на half-res + 4×4 bilateral upsample (`isDetailed` только для компактных теневых на HIGH с `screenCoverage < 0.30`), адаптивный `coverageThrottle` для `hazeSteps`, кэш целого блока в `blockVisibility` (`common.glsl`) и stride-2 shadow cache в `atmosphere.fsh`.
- **Плавное движение и создание света (п.7, 8):** удалён дёрганый `player.move()` в `LightEditorScreen.tick()`, движение при открытом редакторе идёт нативно через `MovementInputUpdateEvent` в `GizmoMovementFreeze`; кнопка `+ Новый свет` добавлена на пустую вкладку Light и в footer; `Shift+ПКМ` жезлом спавнит `SPHERE`.
- **Ambient Fade-In (п.5):** добавлена опция `fadeInOnEnter` (default `false`, NBT `"FadeIn"`) в `SoundPlayerBlockEntity`/`SoundPlayerSavedData`/`SoundPlayerMenu`/`SoundPlayerScreen`/`PlaybackEngine`/`ClientSoundEngine` (`frontmine:ambient` protocol `"5"`).

## Раунд 0.1.16 (2026-12-05) — Color 2, Flashlight aim, 2-level Mipmap + SSRS тени, свободная правка Keyframes, Scale, Ambient Spatial Fade
- **Color 2:** переключатель слота `Ц1`/`Ц2` + автопереключение при клике в `colorHexBox`/`color2Box` + кнопка очистки `×`; HSV-колесо и все 12 свотчей работают для обоих цветов.
- **Flashlight:** сброс `yaw/pitch/offset` при смене anchor на `FLASHLIGHT` (GUI и `/fm light anchor`), убран хардкодный сдвиг `+0.22 right / -0.18 up` в `ClientLightManager.emitFlashlight`.
- **Гибридные тени (2-level 3D Occupancy Mipmap + SSRS):** `OcclusionGrids` строит level 0 (8-bit полублоки, `MAX_HALF = 24`) + level 1 (`2×2×2` OR-маска, `mipScratch` buffer); `common.glsl` делает AABB `tEnter` clipping + иерархический coarse empty-space skip (`tExit - 1e-3`) + 10-шаговый `screenSpaceShadow` (SSRS по `GBuffer` depth с `WorldProjection`) за пределами 3D-сетки.
- **Свободное редактирование Keyframes:** перенос всего пути за Gizmo (`LightEditorScreen` и `LightGizmoScreen`), авто-пауза предпросмотра с откатываемым снапшотом (`Ко всем` / `+ Состояние` / `Откат`), ручная пауза, чистый откат при закрытии.
- **Масштаб:** квадратичные слайдеры и полный ввод `radius` `0.05..128`, `stretch`/`pivot` `-64..64`, `blur` `0..64`, `intensity` `-10..20`, пропорциональный драг Gizmo до `128`, `LightAnimation.clampRadius` до `16`, `LootSpotEntity.MAX_SCALE` до `16`.
- **Ambient Spatial Fade:** `spatialFade` (default `false`) + `fadeDistance` (`1..256` бл, default `24`) в блоке звука (smoothstep по приближённости к источнику для stereo и mono, `frontmine:ambient` protocol `"6"`).

## Раунд 0.1.18 (2026-12-06) — Distant Lights (Chunk-Unload / Distant Horizons Fog) + Fabulous Depth Safety + DecorMod 3D Props
- **Per-light флаги (`LightData`, `frontmine:lights` protocol `"5"`):** добавлены `unloadWithChunk` (default `true`, NBT `"UnloadWithChunk"`) и `ignoreFog` (default `false`, NBT `"IgnoreFog"`), полностью обратно совместимые со старыми мирами и `StructureAnchor`. Поддержаны в `LightPasteParser` (`unloadwithchunk`/`chunkunload`, `distant`/`keepbeyondchunks`, `ignorefog`/`nofog`), `LightCommands` (`/fm light unloadwithchunk`, `/fm light ignorefog`, `/fm light prop ...`), `LightClipboard` (Copy/Paste props) и `LightEditorScreen` (пара кнопок с тултипами под `Shadows` / `VanillaGrid`).
- **Синхронизируемый SERVER-конфиг `[lights]` + клиентский opt-out:** `PhysModServerConfig` (`lights.retainDistantLights` default `true`, `lights.maxDistantLightDistance` default `512` `[64..4096]`, `lights.extendFogForDistantLights` default `true`) зарегистрирован в `ServerConfigRegistry` (60 ключей, вкладка `Lights` / `Свет` в `ServerConfigScreen`); в `PhysModClientConfig` добавлен локальный переключатель `lights.lightsRetainDistant` (default `true`) для слабых ПК.
- **Zero-dep `DhFogBridge` (`com.physmod.lights.client.DhFogBridge`):** по паттерну `DecorMod` (`DhFogBridge` + `FarFogPolicy`), без compile-зависимости на Distant Horizons (гейт `ModList.get().isLoaded("distanthorizons")`, `MethodHandles.publicLookup()` по `DhApi$Delayed` с fallback на legacy-поле `Delayed`, чтение `chunkRenderDistance * 16` и `farFogStartDistance`/`farFogEndDistance`, однократный WARN при сбое). Эффективный радиус при активном DH: `min(4096, max(serverMax, dhLodRadius))`. Кривая `distantVisibilityFactor`: жёсткий предел `effectiveMaxDist + 64`; при `ignoreFog=true` — 100% до `0.90*maxDist` и плавный smoothstep-спад до `maxDist`; при `ignoreFog=false && extendFog=true` — smoothstep по окну DH far-fog или `[0.70*maxDist, maxDist]` без DH; при `extendFog=false` — `[0.75*vanillaRd, vanillaRd]`.
- **Дальний рендер (`LightRenderer` / `LightFrame`):** для `retainDistant`-огней отключается world section culling и vanilla far-plane frustum clip (5-плоскостная маска `DISTANT_FRUSTUM_MASK`), порог видимости снижен до `0.25..1.5` px (включая атмосферу), `FarDistance` в `atmosphere.fsh` выставляется индивидуально до `sortDistance + 2*boundRadius + 64` (огни/маяки/прожекторы рендерятся поверх неба и LOD-террейна DH, но корректно перекрываются ближними блоками), гарантировано сохранение до `min(24, maxLights/4)` дальних огней и `min(8, maxHazyLights/3)` hazy-слотов без аллокаций (`LightFrame.swap`/`truncate`), пропущена лишняя сборка 3D occlusion-гридов за пределами загруженных чанков.
- **Fabulous Graphics Depth Safety + совместимость с 3D-пропами DecorMod:** в режиме графики *Fabulous* (`Minecraft.useShaderTransparency()`) `LevelRenderer.transparencyChain.process()` перезаписывает буфер глубины `mainRenderTarget` константной плоскостью `0.6` до вызова `GameRendererMixin.frontmine$afterWorld`. `ClientLightEvents` (`RenderLevelStageEvent.Stage.AFTER_WEATHER`, `EventPriority.LOWEST`) вызывает `LightRenderer.captureFabulousWorldDepth()` ровно ДО `transparencyChain.process()`, копируя истинную глубину мира (блоки, сущности, 3D-пропы DecorMod) с точным сохранением/восстановлением привязок FBO (`WEATHER_TARGET`). Если в редком случае хук не сработал — кадр освещения чисто пропускается вместо артефактной плоскости `0.6`.
