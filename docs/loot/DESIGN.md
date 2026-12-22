# FrontMine — Loot Spots (Фазы 6.1–6.2, v0.1.10–0.1.11)

> Модульная серверно-авторитетная подсистема 3D-точек лута (`com.physmod.loot.*`) с поддержкой
> **Valkyrien Skies 2** (корабли), **Embeddium** и **Oculus/Iris**.

---

## 1. Архитектура и разделение сторон

Все классы изолированы в пакете `com.physmod.loot.*` с жёстким разделением common/server и client:

| Пакет / файл | Сторона | Назначение |
|---|---|---|
| `com.physmod.loot.data.LootSpotMode` | Common | Режим спота: `LOOT_SPOT` (взвешенный пул / таблица; `0:00` = мгновенный респавн) и `SHOWCASE` (фиксированный предмет; `0:00` = одноразовый `discard()`, `> 0:00` = респавн). |
| `com.physmod.loot.data.LootPoolEntry` | Common | Запись пула `(ItemStack stack, int weight >= 1)` с полным сохранением NBT предмета. |
| `com.physmod.loot.entity.LootSpotEntity` | Common | Персистентная сущность `frontmine:loot_spot` (`MobCategory.MISC`, `0.4×0.4`, `fireImmune`, `isPickable=false`). |
| `com.physmod.loot.LootShipHelper` | Common | Сервер-безопасные worldspace-трансформации VS2 (`ship.getTransform().getShipToWorld()`), поиск спотов по радиусу и по `spotId` (мир + корабли), расчёт точки спавна на поверхности блока. |
| `com.physmod.loot.network.LootNetwork` | Common | Выделенный `SimpleChannel` `frontmine:loot` (protocol `"1"`), серверная карта фокуса `FOCUS_MAP` и очистка на logout / смене измерения / старте-остановке сервера. |
| `com.physmod.loot.network.C2SFocusLootSpotPacket` | C2S | Уведомление о начале/потере прицеливания по кольцу (`entityId` или `-1`). |
| `com.physmod.loot.network.C2SPickupLootSpotPacket` | C2S | Запрос подбора; полная серверная валидация дистанции (worldspace), угла взгляда, LOS и времени зарядки. |
| `com.physmod.loot.command.LootCommands` | Server | Ветка `/frontmine loot ...` (`/fm loot ...`, OP level 2), подключённая в `PhysModCommands`. |
| `com.physmod.loot.client.OculusCompat` | Client | Zero-dep `MethodHandles`-обёртка над `IrisApi.getInstance().isRenderingShadowPass()` (`net.irisshaders` → fallback `net.coderbot`). |
| `com.physmod.loot.client.ClientLootShipHelper` | Client | Клиентские worldspace-трансформации через `ClientShip.getRenderTransform()` + инверсия вращения корабля для билборда кольца. |
| `com.physmod.loot.client.LootSpotRenderer` | Client | Рендерер 3D-предмета (`ItemDisplayContext.FIXED`) и glowing-кольца + радиальной дуги зарядки (`RenderType.beaconBeam`). |
| `com.physmod.loot.client.LootClientHandler` | Client | Ray-sphere прицеливание по кольцу (`ClientTickEvent.END`), прогресс заряда и перехват ПКМ (`InteractionKeyMappingTriggered`). |
| `com.physmod.loot.client.ClientLootSetup` | Client | Регистрация `LootSpotRenderer` через `EntityRenderersEvent.RegisterRenderers`. |

---

## 2. Сущность `frontmine:loot_spot` и формат NBT

### 2.1 Синхронизируемые данные (`SynchedEntityData`)
Используются **только** встроенные сериализаторы Minecraft 1.20.1 (`EntityDataSerializers`, никаких кастомных сериализаторов):

| Accessor | Serializer | Дефолт | Назначение |
|---|---|---|---|
| `DATA_DISPLAY_ITEM` | `ITEM_STACK` | `EMPTY` | Текущий пред-сгенерированный предмет (3D-модель в мире). |
| `DATA_ROTATION` | `VECTOR3` (`Vector3f`) | `(0, 0, 0)` | Углы `(yaw, pitch, roll)` в градусах. |
| `DATA_SCALE` | `FLOAT` | `1.0f` | Масштаб `0.1..5.0`. |
| `DATA_ACTIVE` | `BOOLEAN` | `false` | Активен ли спот (можно подобрать). |
| `DATA_RING_COLOR` | `INT` | `-1` | Переопределение RGB-цвета (`-1` → `[loot] ringColor`). |
| `DATA_CHARGE_TICKS` | `INT` | `-1` | Переопределение зарядки в тиках (`< 0` → `[loot] chargeTicks`). |
| `DATA_RING_RADIUS` | `FLOAT` | `-1.0f` | Переопределение радиуса кольца (`<= 0` → `[loot] ringHitRadius`). |
| `DATA_MODE` | `INT` | `0` | `LootSpotMode.ordinal()`. |

### 2.2 Серверные данные и NBT-схема (анти-подсмотр)
Следующие поля **не передаются** по `SynchedEntityData` и сохраняются исключительно на сервере в NBT сущности:

| NBT-ключ | Тип | Описание |
|---|---|---|
| `SpotId` | `String` | Короткий ID для команд (автогенерация `spot_XXXX`). |
| `Mode` | `String` | `"loot_spot"` или `"showcase"`. |
| `DisplayItem` | `CompoundTag` | Текущий отображаемый стек (полный NBT). |
| `ShowcaseItem` | `CompoundTag` | Фиксированный шаблон для `SHOWCASE` (полный NBT). |
| `Rotation` | `ListTag<Float>` | `[yaw, pitch, roll]`. |
| `Scale` | `Float` | `0.1..5.0`. |
| `Active` | `Boolean` | Доступность для подбора. |
| `RingColor` | `Int` | RGB `0..0xFFFFFF` или `-1`. |
| `ChargeTicks` | `Int` | `0..200` или `-1`. |
| `RingRadius` | `Float` | `0.1..0.8` или `-1.0`. |
| `Pool` | `ListTag<Compound>` | До `MAX_POOL_ENTRIES = 64` записей `{Item: CompoundTag, Weight: Int >= 1}`. |
| `LootTable` | `String` (опц.) | `ResourceLocation` ванильной/datapack `LootTable`. |
| `EmptyWeight` | `Int` | Вес пустого спавна (`>= 0`). При выпадении планирует новый цикл `max(20, respawnTicks)`. |
| `RespawnTicks` | `Int` | `0..1_728_000` (до 24 часов). |
| `ReadyAtGameTime` | `Long` | Абсолютное `level.getGameTime()` респавна — таймер точно переживает рестарт сервера. |

**Комбинирование `Pool`, `LootTable` и `EmptyWeight` в `LOOT_SPOT`:**
- Сумма весов пула `poolWeightSum = sum(entry.weight)`.
- Если `lootTableId != null`: вес таблицы = `100` (если пул пуст) либо `max(1, poolWeightSum / pool.size())` (эквивалент средней записи пула).
- Итоговый ролл: `random.nextInt(emptyWeight + poolWeightSum + tableWeight)`.
- Если `minPlayerRespawnRadius > 0` и в worldspace-радиусе есть живой не-spectator игрок — респавн откладывается на `+20` тиков.

**Атомарность подбора (`tryPickup`):**
Перед вызовом `player.getInventory().add(copy)` проверяется полная вместимость всего стека (`canFitAll`), что исключает частичное добавление и дюп при почти полном инвентаре. При нехватке места выводится actionbar `message.frontmine.loot.inventory_full`, спот не расходуется.

---

## 3. Сетевой протокол `frontmine:loot` (protocol `"1"`)

Канал `PhysMod.id("loot")`, строгий предикат `PROTOCOL_VERSION::equals` на обеих сторонах.

| ID | Пакет | Поля | Серверная валидация |
|---|---|---|---|
| 0 | `C2SFocusLootSpotPacket` | `VarInt entityId` (`-1` = сброс) | Живой не-spectator, сущность жива и активна, worldspace-дистанция `<= pickupRange + 2.0`. Идемпотентная запись `FocusState(entityId, gameTime)` (повторный пакет не сбрасывает таймер). |
| 1 | `C2SPickupLootSpotPacket` | `VarInt entityId` | Живой не-spectator; сущность жива и активна; worldspace-дистанция `<= pickupRange + 1.25`; угол взгляда `<= 28°`; LOS-проверка `level.clip(COLLIDER, NONE)` с допуском `0.15` бл у поверхности; `gameTime - focus.startGameTime >= effectiveChargeTicks - 3` (при `effectiveChargeTicks > 0`). После успешного подбора фокус сбрасывается. |

---

## 4. Совместимость: Embeddium + Oculus + Valkyrien Skies 2

1. **Valkyrien Skies 2:**
   - `data/frontmine/vs_entities/loot_spot.json` задаёт `{"handler": "valkyrienskies:shipyard"}` — сущность остаётся в координатах shipyard и движется/вращается вместе с кораблём.
   - `LootShipHelper` (сервер) и `ClientLootShipHelper` (клиент, `ClientShip.getRenderTransform()`) преобразуют визуальный центр `(pos + (0, 0.2, 0))` в worldspace для дистанции, LOS, проксимити-респавна и поиска команд `/fm loot`.
   - `LootSpotRenderer` отменяет вращение корабля (`shipToWorldRotation.invert()`) перед `entityRenderDispatcher.cameraOrientation()`, чтобы кольцо всегда было плоским билбордом к камере.
   - `LootClientHandler` обходит `ClientLevel.entitiesForRendering()`, поэтому находит споты и в основном мире, и на любых кораблях VS2.
2. **Oculus / Iris:**
   - `OculusCompat` через bound `MethodHandle` проверяет `IrisApi.getInstance().isRenderingShadowPass()` — кольцо и дуга прогресса полностью пропускаются на shadow-pass.
   - Кольцо (`textures/misc/loot_ring.png`, 64×64 RGBA) и 32-сегментная дуга заряда (`textures/misc/white_1x1.png`, 1×1 RGBA) рисуются через `RenderType.beaconBeam(tex, true)` (полупрозрачный fullbright без альфа-обрезания под BSL/Complementary) со сдвигом `+0.02f` и `+0.024f` к камере (без z-fighting).
3. **Embeddium / освещение на полках:**
   - Расширенный `shouldRenderAtSqrDistance` и `getBoundingBoxForCulling` предотвращают преждевременный frustum-culling.
   - `computeSafeLight` берёт `LevelRenderer.getLightColor(level, pos)` и при `isSolidRender` или нулевом свете берёт покомпонентный `max` с `pos.above()` (предметы на полках и полублоках не чернеют).

---

## 5. SERVER-конфиг `[loot]` и `/fmconfig`

8 ключей в `frontmine-server.toml` (синхронизируются сервер→клиент, доступны в `/fmconfig` на вкладке **Loot**):

| Ключ | Тип | Диапазон | Дефолт |
|---|---|---|---|
| `loot.ringEnabled` | `boolean` | `true/false` | `true` |
| `loot.ringColor` | `int` | `0x000000..0xFFFFFF` | `0x55FFFF` |
| `loot.ringVisibleRange` | `double` | `2.0..64.0` | `16.0` |
| `loot.pickupRange` | `double` | `1.5..8.0` | `4.0` |
| `loot.ringHitRadius` | `double` | `0.1..0.8` | `0.25` |
| `loot.chargeTicks` | `int` | `0..200` | `12` |
| `loot.pulseSpeed` | `double` | `0.0..5.0` | `1.0` |
| `loot.minPlayerRespawnRadius` | `double` | `0.0..64.0` | `0.0` |

---

## 6. Команды `/frontmine loot ...` (`/fm loot ...`, OP level 2)

- `/fm loot spawn [<min> [<sec>]]` — создать `LOOT_SPOT` с предметом из главной руки (дефолт `5:00`), в точке взгляда (с поддержкой кораблей VS2).
- `/fm loot spawn showcase [<min> [<sec>]]` — создать `SHOWCASE` (дефолт `0:00` = одноразовый).
- `/fm loot additem [<weight> [<id>]]` — добавить предмет из руки (полный NBT) в пул ближайшего спота (8 бл) или по `spotId`.
- `/fm loot table <loot_table_id> | clear` — привязать или очистить datapack `LootTable`.
- `/fm loot emptyweight <weight>` — задать вес пустого спавна.
- `/fm loot move <dx> <dy> <dz>` — сдвинуть ближайший спот.
- `/fm loot rotate <yaw> <pitch> <roll>` — задать 3-осевой поворот.
- `/fm loot scale <value>` — задать масштаб (`0.1..5.0`).
- `/fm loot settime <min> <sec>` — задать таймер респавна.
- `/fm loot color <hex | default>` — цвет кольца (`#RRGGBB` / `default`).
- `/fm loot charge <ticks | default>` — время зарядки (`0..200` / `default`).
- `/fm loot respawn [all]` — немедленный респавн ближайшего спота (8 бл) или всех в радиусе 64 бл.
- `/fm loot list` — список спотов в радиусе 64 бл (ID, режим, мировые координаты, статус/таймер).
- `/fm loot remove` — удалить ближайший спот (8 бл).

---

## 7. Фаза 6.2 (v0.1.11): Инструмент редактора, 3D Gizmo и GUI-редактор

### 7.1 Новые компоненты и модули

| Пакет / файл | Сторона | Назначение |
|---|---|---|
| `com.physmod.client.gizmo.ClientGizmoHook` | Client | Общий переиспользуемый (также для Фазы 7 Custom Lights) захват `projection * view` и `cameraPos` в `RenderLevelStageEvent.Stage.AFTER_LEVEL` + проекция `project(Vec3, screenW, screenH) -> Vector3f(sx, sy, ndcZ)`. |
| `com.physmod.client.gizmo.WorldGizmo` | Client | Общий 2D-проецируемый 3D-манипулятор поверх `GuiGraphics` (`RenderType.gui()`): режимы `MOVE` (оси X/Y/Z со стрелками), `ROTATE` (3D-кольца Yaw/Pitch/Roll), `SCALE` (жёлтый ромб); подсветка наведения, привязка `Ctrl` (`0.25` бл / `15°` / `0.1` scale), интерфейс `WorldGizmo.Target`. |
| `com.physmod.loot.item.LootSpotEditorItem` | Common | Инструмент мапмейкера `frontmine:loot_spot_editor` (вкладка FrontMine, выдача `/fm loot editor`). ПКМ по блоку — picker спавна; ПКМ по споту — GUI-редактор; Shift+ПКМ по споту — 3D Gizmo. |
| `com.physmod.loot.client.LootClipboard` | Client | Сессионный буфер `Copy`/`Paste` (режим, поворот, масштаб, таймер, маркер, таблица, витрина, пул; позиция `(x, y, z)` не затирается; очистка на logout). |
| `com.physmod.loot.client.ClientLootEditorOpener` | Client | Изолированная точка открытия `LootGizmoScreen` / `LootSpotEditorScreen` из `S2COpenLootSpotEditorPacket` через `DistExecutor`. |
| `com.physmod.loot.client.LootSpotPickerScreen` | Client | Компактный тёмный экран 9×4 (36 слотов инвентаря игрока, `renderItem` + tooltip): режим создания нового спота (`Loot Spot`/`Showcase` + `Min:Sec` → `C2SCreateLootSpotPacket`) и callback-режим (`Consumer<ItemStack>`) для добавления предметов в пул / выбора предмета витрины. |
| `com.physmod.loot.client.LootGizmoScreen` | Client | Прозрачный экран поверх 3D-мира (без затемнения `renderBackground`), внутри `WorldGizmo` с live-конверсией `worldDelta -> shipyard` через `ClientShip.getRenderTransform().getWorldToShip()`. Верхняя панель `Move / Rotate / Scale / Full Editor / Done` + подсказка `Ctrl = Snap` + телеметрия. Live-отправка `C2SEditLootSpotPacket(ACTION_UPDATE)` ≤ 1 раз / 3 тика + обязательный flush на `mouseReleased` и `onClose`. |
| `com.physmod.loot.client.LootSpotEditorScreen` | Client | Тёмный редактор (`0xF0202020`, рамка `0xFF6A6A6A`, `isPauseScreen=false`) с 3 вкладками: **Transform** (слайдеры+EditBox Yaw/Pitch/Roll/Scale, сдвиг XYZ `±0.25/±0.05`, `3D Gizmo`, `Reset`), **Loot & Timer** (Mode, `Min:Sec`, `Empty Weight`, `LootTable`, прокручиваемый `ObjectSelectionList` пула с `renderItem`/`-`/`+`/`×`, `+ Add from Inventory` / `Pick Showcase Item`), **Marker** (HEX `Ring Color` + 6 свотчей + `Default (-1)`, `Charge Ticks`, `Ring Radius`). Подвал: `Copy`, `Paste`, `Respawn`, `Delete` (2-клик подтверждение), `Save & Apply`, `Done`. |

### 7.2 Сетевой протокол `frontmine:loot` v2 (`PROTOCOL_VERSION = "2"`)

К пакетам v1 (`0: C2SFocusLootSpotPacket`, `1: C2SPickupLootSpotPacket`) добавлены пакеты редактирования (все C2S защищены проверкой OP level 2 на сервере):

| ID | Пакет | Направление | Назначение и валидация |
|---|---|---|---|
| 2 | `C2SRequestLootSpotEditPacket` | C2S | `(entityId, openGizmo)` — запрос полного серверного снапшота спота (включая серверный пул) для открытия GUI или 3D Gizmo. |
| 3 | `S2COpenLootSpotEditorPacket` | S2C | Полный снапшот спота (transform, mode, timer, marker overrides, `emptyWeight`, `lootTableId`, `showcaseItem`, `pool`, `openGizmo`) → `ClientLootEditorOpener.open`. |
| 4 | `C2SEditLootSpotPacket` | C2S | Мутация спота: `ACTION_UPDATE (0)` (ограничение смещения ≤ 16 бл/пакет, конечность чисел, клэмпы, лимит пула 64, rate-limit `tryEdit`), `ACTION_RESPAWN (1)`, `ACTION_DELETE (2)`. |
| 5 | `C2SCreateLootSpotPacket` | C2S | Создание спота на блоке/корабле VS2 из `LootSpotPickerScreen` (`OP2 + mayBuild + hasChunkAt + range ≤ 16 бл`) с авто-открытием редактора. |

### 7.3 Улучшения рендера и клиентского взаимодействия

- **`LootSpotRenderer` (S2 аудита 6.1 + маркеры редактора):** фаза пульсации `(float) (gameTime % 24000L) + partialTick` (без потери точности `float` в старых мирах); `shouldRenderInactiveMarker` возвращает `true` при удержании `ModItems.LOOT_SPOT_EDITOR` в любой руке → неактивные/перезаряжающиеся споты отображаются приглушённым кольцом (альфа ~0.45, без дуги зарядки).
- **`LootClientHandler`:** при удержании `LOOT_SPOT_EDITOR` выполняется raycast `findEditorTarget` по активным и неактивным спотам в радиусе 8 бл (VS2-aware), обычный подбор/зарядка отключается; ПКМ по споту шлёт `C2SRequestLootSpotEditPacket(id, isShiftKeyDown)`, ПКМ по блоку открывает `LootSpotPickerScreen`.
- **`LootCommands`:** добавлены `/fm loot editor` (выдача инструмента), `/fm loot remove <id>` и кликабельные кнопки `[TP]` / `[DEL]` в `/fm loot list`.

## Раунд 0.1.14 (2026-12-05)
- Per-spot тумблер светящегося кольца: `LootSpotEntity.DATA_SHOW_RING` (Boolean, default true), NBT `ShowRing` (обратная совместимость), синхронизация через `SynchedEntityData`; `LootSpotRenderer` пропускает кольцо когда `!showRing` (или глобальный `loot.ringEnabled=false`), кроме тусклого editor-маркера для креатива с жезлом; подбор предмета взглядом+ПКМ работает без кольца.
- `C2SEditLootSpotPacket`/`S2COpenLootSpotEditorPacket`/`LootEditorDraft`/`LootClipboard` несут `showRing`; protocol `frontmine:loot` = `"3"`.
- Marker-вкладка редактора: кнопка `Glowing Ring: ON/OFF`; команда `/fm loot ring <true|false> [<id>]`.
- Строгий Creative-gating (`com.physmod.util.EditorPermissions`) во всех точках входа: жезл, picker, editor, gizmo, C2S-пакеты.
