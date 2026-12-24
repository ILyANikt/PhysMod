# FrontMine — Mapgen: процедурный 3D-генератор карт из заготовленных структур
## План / Функционал / Техническое задание (подфаза 13.0, ROADMAP §2)

> **Статус документа:** параметры генератора **ПОДТВЕРЖДЕНЫ пользователем** + внесены дополнения (v2). Конкретизация якорей/дополнений: `docs/mapgen/ANCHORS_TZ.md` (v2, утверждено).
> **Порядок:** база (13.1–13.4) + её тесты → затем привязка всех модулей FrontMine (13.5) → подробный GUI/конфиг (13.6). ТЗ финализировано; исследование fidelity завершено (§15). Стадии 13.1–13.6 реализованы в v0.1.44–0.1.56; 13.7/13.8 — в v0.1.57 (PHASE_STATE.md, VERSIONING.md). **13.9 (теги сокетов + настраиваемые правила стыковки) — ТЗ и скелет согласованы по Q1–Q10 (`docs/mapgen/SOCKETS_TZ.md`, `docs/mapgen/SOCKETS_SKELETON.md`), реализация PLANNED (13.9a/13.9b).**
> Основано на: (а) разведке текущего кода FrontMine v0.1.41, (б) сетевом исследовании методов генерации и Minecraft-механизмов (источники в §13).
> **Конкретизация якорей:** отдельный прообраз `docs/mapgen/ANCHORS_TZ.md` (роли якоря, RMB/GUI/команды, NBT, интерфейс к генерации) — УТВЕРЖДЕНО (v2).

---

## 0. Резюме и выбранная архитектура

**Задача:** собирать связную 3D-карту из вручную построенных заготовок (комнаты, коридоры, лестницы, шахты лифтов) с гарантированной связностью от фиксированных центральных структур, изоляцией тематических зон, вертикальностью и полным переносом всех подсистем FrontMine + пропов + командных блоков при повороте/сдвиге.

**Выбранный backbone (по исследованию):** **mod-side graph-based template assembly**:
- комнаты/коридоры = узлы графа; коннекторы = типизированные рёбра с **матрицей совместимости** (собственной, богаче ванильного jigsaw name/target);
- фиксированные лендмарки размещаются первыми в точных координатах; связность = **остовное дерево (MST) + контролируемые дополнительные циклы**; валидация flood-fill от каждого лендмарка;
- маршрутизация коридоров = **3D A\*** по грубой occupancy-сетке;
- вертикальность = слой графа на этаж; шахты/лифты = специальные вертикальные рёбра;
- вставка каждой заготовки = ванильный `StructureTemplate.placeInWorld(...)` через **tick-spread очередь на серверном треде**;
- **WFC — только как constrained local filler** между фиксированными кусками (лендмарки как pre-observed клетки), НИКОГДА как гарантия связности;
- ванильный jigsaw/datapack — опционально только если нужен seed-детерминированный естественный спавн тех же шаблонов в обычном worldgen (помня лимиты 1.20.1: depth≤7, нет priority, нет pool_aliases).

**Почему не другие методы:** WFC/CA/digger не дают глобальной связности и контроля лендмарков; BSP годится лишь для layout зон; L-systems/ASP — overkill. Graph-assembly даёт полный контроль, гарантированную связность и простые лендмарки.

---

## 1. Термины и модель данных

- **Template (`MapTemplate`)** — захваченная заготовка: `StructureTemplate` NBT + метаданные: `id`, `zoneGroup`, `connectorType`-ы по сторонам, габариты (AABB), роль (room/corridor/stair/shaft/landmark/gate), вес спавна.
- **Connector** — точка стыка на границе шаблона: локальный offset + направление (N/S/E/W/UP/DOWN) + `connectorType` + `zoneGroup` + joint-режим (`rollable`/`aligned`; aligned фиксирует поворот — для лифтов/лестниц).
- **ConnectorType** — enum/registry: `corridor_small`, `corridor_wide`, `create_elevator_shaft`, `stairwell`, `airlock_transition`, `room_door`, …
- **ZoneGroup** — тематическое семейство (`zone_a`, `zone_b`, `bunker_core`, …). Правило: коннектор стыкуется только с тем же `zoneGroup`, переход между зонами — только через `airlock_transition` с парой `from/to`.
- **Landmark** — фиксированная центральная структура с мировыми координатами (хаб/выход/главный зал); неизменяема при регенерации.
- **MapPlan** — результат планирования: список размещённых узлов (template id + pos + rotation + zone), рёбра графа, seed, boundingBox, бюджеты.
- **Seed** — детерминизм планирования и выбора шаблонов.

---

## 2. Текущая база кода (v0.1.41): что есть / чего нет

> Исторический срез на v0.1.41 (до mapgen). Список «Нет (построить)» реализован в 13.1–13.6; актуальное состояние — PHASE_STATE.md.

**Есть (переиспользовать):**
- `structure/StructureAnchorBlock/BlockEntity/ClientRenderer`: невидимый якорь, `FACING`, origin+savedFacing, привязки **LootSpot + STATIC Custom Lights** (rel-позиции/углы+NBT), `serverTick` детект moved/rotated → `materializeCopy` (поворот offsets `rotateXZ` CW; loot yaw −rotDeg, light yaw +rotDeg). Лимиты: 16 записей/вид, радиус 64. **Роли/типа якоря нет, RMB/GUI нет.**
- `ambient/zone/ZoneSet` (CSG add/cut/copy/bounds/sameZones, MAX_ZONES=256) у VisualField/SoundPlayer; **transform-API (поворот/сдвиг) НЕТ**. `FogEmitterConfig` (size/offset/yaw/pitch) у FogEmitter (не ZoneSet).
- Create-мост `compat/create/CreateCompat` (firewall [0.5.1,0.6)+class-probe) + `CreateRopeWinchBlock/BE`; **лифтов (`ElevatorPulley`/`RedstoneContact`) НЕТ**.
- DecorMod-мост `postfx/client/DecorModBridge` (MethodHandle fail-once, только isDecorEditorOpen); **API переноса пропов НЕТ**.
- **Командные блоки нигде не обрабатываются.**
- **`StructureTemplate`/jigsaw/захват-вставка шаблонов — отсутствуют полностью.**
- Бюджетные tick-spread пампы: `AudioFileTransferManager` (8/тик на игрока, 64 глобально), `PostFxFileTransferManager` (8/48) — образец очереди регенерации.
- 9 SavedData (per-dimension `computeIfAbsent`), паттерны GUI (`NetworkHooks.openScreen` / S2C→opener→`setScreen` с deferred-flag), `EditorPermissions` (Creative для GUI, OP2 для команд).

**Нет (построить):** роли якоря+GUI; библиотека шаблонов+захват+tick-spread вставка; матрица коннекторов+граф+лендмарки+связность; вертикальность+Create-лифты runtime; transform ZoneSet; привязка Fog/VisualField/SoundPlayer/пропов/командных блоков к якорю; планировщик регенерации; команды `/fm mapgen`; GUI mapgen; конфиг.

---

## 3. Функциональные требования (FR)

- **FR-1 Роли якоря.** `StructureAnchor` получает роль/тип: `BOUNDS` (угловые маркеры AABB мин/макс), `UP`/`DOWN` (вертикальные стыки), `NORTH/SOUTH/EAST/WEST` (горизонтальные коннекторы), `ROOT` (центр/корень заготовки). Смена роли по ПКМ и/или в компактном GUI. Существующая роль (loot/light template) сохраняется как `ROOT`-совместимая.
- **FR-2 Захват шаблонов.** Инструмент/команда захвата области в `MapTemplate` (StructureTemplate NBT + метаданные §1), сохранение в библиотеку (SavedData + файлы `frontmine/mapgen/templates/`). Лимит габаритов ( vanilla save 48³; наш лимит настраиваемый).
- **FR-3 Коннекторы и матрица совместимости.** Редактирование коннекторов шаблона (offset/направление/type/zone/joint) в GUI; строгая матрица стыковки (§1 правила zone/vertical isolation).
- **FR-4 Лендмарки.** Регистрация фиксированных центральных структур с точными координатами; генерация строится от/вокруг них; они не удаляются/не двигаются при регенерации.
- **FR-5 Планирование и связность.** MST по размещённым узлам + k дополнительных совместимых рёбер (циклы); 3D A* маршрутизация коридоров по occupancy-сетке; flood-fill валидация связности от каждого лендмарка; жёсткие бюджеты (`maxRooms`, `maxDepth`, `maxBlocks`, boundingBox/макс. радиус).
- **FR-6 Вертикальность.** Слой графа на этаж; шахты лифтов/лестницы как вертикальные рёбра; `create_elevator_shaft` стыкуется только с секциями шахты (верх/низ/этажный выход), никогда со `stairwell`.
- **FR-7 Вставка.** `StructureTemplate.placeInWorld` с rotation/mirror/processors; tick-spread очередь на серверном треде; structure voids/ignore-processors чтобы не затирать террейн/лендмарки; только загруженные чанки (или форс-load в пределах бюджета).
- **FR-8 Перенос подсистем.** При вставке/повороте/сдвиге шаблона переносятся: LootSpot + Custom Lights (уже есть), **FogEmitter** (поворот offset+yaw), **VisualField + SoundPlayer** (поворот/сдвиг ВСЕХ CSG-AABB ZoneSet), **3D-пропы DecorMod** (reflection-мост), **командные блоки** (режим/NBT/команды + пересчёт относительных координат + защита от срабатывания при вставке).
- **FR-9 Create-лифты.** Шахты вставляются как статические шаблоны; `ElevatorPulleyBlockEntity` + контакты/рельсы/кабина **спавнятся/настраиваются в runtime кодом** (не paste собранных contraption-ов). Опционально (Create optional).
- **FR-10 Регенерация.** `/fm mapgen regen [seed]`: асинхронная размазанная по тикам очистка старых сгенерированных комнат (НЕ трогая лендмарки) + связанных Loot/Lights/Fog/VisualField/SoundPlayer/пропов/командных блоков → генерация по новому/заданному seed.
- **FR-11 Команды.** `/fm mapgen capture|template|connector|landmark|plan|preview|regen|clear|list|info` (OP2, работают из командных блоков/.mcfunction).
- **FR-12 GUI.** Creative-only编辑器: библиотека шаблонов, редактор коннекторов/ролей якоря, настройка лендмарков/бюджетов/зон, preview плана, запуск regen. Паттерн S2C→opener→setScreen.
- **FR-13 Конфиг.** SERVER-конфиг `[mapgen]`: бюджеты, лимит габаритов, tick-budget вставки, enabled, create-elevators on/off, command-block policy.
- **FR-14 Персистентность.** `MapgenSavedData` (план, лендмарки, библиотека метаданных, размещённые узлы) per-dimension; шаблоны — файлы + SavedData-индекс.

## 4. Нефункциональные требования (NFR)

- **NFR-1 Производительность:** вставка/очистка только tick-spread с бюджетом блоков/тик (настраиваемый, дефолт ~64–256); никаких массовых block-update/lighting spikes; планирование графа — вне основного тика или бюджетно.
- **NFR-2 Детерминизм:** один seed → идентичный план и выбор шаблонов.
- **NFR-3 Безопасность:** не затирать лендмарки/террейн вне boundingBox; не выходить за бюджеты; защита командных блоков от срабатывания при вставке.
- **NFR-4 Dedicated-server safe:** zero client-only imports в common-коде; GUI/рендер только client.
- **NFR-5 Совместимость:** Create/DecorMod — guarded optional (firewall/MethodHandle fail-once); без hard compile-зависимостей; не копировать ARR-код/ассеты (WDA, Structure Gel) — только depend/study.
- **NFR-6 права:** GUI — `EditorPermissions.canUseEditor` (Creative); команды — OP2.

## 5. Архитектура и компоненты (предварительно)

Пакет `com.physmod.mapgen`:
- `model/`: `MapTemplate`, `Connector`, `ConnectorType`, `ZoneGroup`, `Landmark`, `MapPlan`, `PlacedNode`, `MapgenBudgets`.
- `data/`: `MapgenSavedData` (план/лендмарки/узлы), `TemplateLibrary` (файлы+индекс).
- `gen/`: `MapPlanner` (MST+loops+A*+flood-fill), `OccupancyGrid`, `ConnectorMatcher`, `TemplatePlacer` (tick-spread очередь, placeInWorld).
- `transfer/`: `SubsystemTransfer` (Loot/Lights reuse anchor logic; Fog/VisualField/SoundPlayer zone transform; DecorMod bridge; CommandBlock transfer), `ZoneTransform` (поворот/сдвиг AABB), `CommandBlockRewriter`.
- `create/`: `CreateElevatorAssembler` (guarded, runtime spawn pulley/contacts).
- `command/`: `MapgenCommands`.
- `client/`: `MapgenEditorScreen`, `ClientMapgenOpener`, `MapgenPreviewRenderer`.
- `network/`: `MapgenNetwork` + C2S/S2C packets (protocol отдельный канал `frontmine:mapgen`).
- Эволюция `structure/StructureAnchor*`: роли + RMB/GUI + расширенные привязки.

Pipeline: capture → library → landmarks → plan (graph) → validate (flood-fill/budgets) → preview → place (tick-spread) → transfer subsystems → assemble Create elevators → persist plan. Regen: clear placed (not landmarks) → re-plan → place.

## 6. Методы и алгоритмы

- **Связность:** MST (Prim/Kruskal) по совместимым рёбрам между размещёнными узлами/лендмарками; затем k случайных совместимых рёбер для циклов; flood-fill от каждого лендмарка для валидации.
- **Коридоры:** 3D A* по грубой occupancy-сетке (клетка = комната/сегмент), стоимость = длина+повороты; избегать пересечений с существующими узлами.
- **Стыковка:** connector offset трансформируется через `StructureTemplate.calculateRelativePosition(settings,pos)`; совпадение type+zone+joint; aligned joint locks rotation.
- **Поворот:** rotation NONE/90/180/270 (mirror опционально); offsets через rotateXZ (CW шаги, как в anchor); углы yaw с учётом конвенции (loot −, light +); **ZoneSet transform** = поворот каждого AABB вокруг центра + сдвиг (новый helper).
- **WFC (опционально, 13.7):** constrained synthesis с pre-observed лендмарками; только local filler; backtracking/contradiction handling; не гарантия связности.

## 7. Перенос подсистем и поворот (детали)

- **Loot/Lights:** переиспользовать `StructureAnchorBlockEntity.materializeCopy`/`rotateXZ`/`rotateKeyframes` (уже корректны для 90° шагов).
- **FogEmitter:** поворот `offsetX/Y/Z` + `yawDeg` вместе со структурой; пересоздать `FogEmitterConfig` + `FogEmitterSavedData.upsert`.
- **VisualField/SoundPlayer:** новый `ZoneTransform.rotateTranslate(ZoneSet, center, rotSteps, offset)` → пересобрать ZoneSet (clear+load повёрнутых AABB) + `applyFromSavedData`/`upsert`; повернуть все CSG add/cut зоны.
- **DecorMod props:** reflection-мост (копирование/поворот/очистка) по образцу `DecorModBridge` (MethodHandle fail-once); только если DecorMod loaded.
- **Командные блоки:** перенос режима (Impulse/Repeating/Chain, Conditional/Auto) + NBT; **пересчёт относительных координат/имён зон в командах** при повороте/сдвиге (ванилла НЕ переписывает Command-строку — делаем сами); защита от срабатывания при вставке ( temporarily disable auto/chain до завершения).
- **Create-лифты:** статическая шахта paste; runtime spawn/config `ElevatorPulleyBlockEntity` + `RedstoneContact` + рельсы/кабина; **НЕ поворачивать собранные contraption-ы/кинетику через paste** (Create #8184, #10863, #5076); shafts axis-aligned.

## 8. Create / DecorMod интеграция и pitfalls

- Create guard: `CreateCompat` firewall [0.5.1,0.6)+class-probe; elevator assembler только при loaded.
- **Pitfalls (verified issues):** #8184 (elevator pulley misbehaves rotated by bearing), #10863 (rotation speed controller reverses on rotated schematic), #5076 (structure blocks lose superglue/contraption data) → paste Create machines as disassembled static blocks, assemble at runtime; keep shafts axis-aligned; re-validate kinetic networks after paste.
- **Command blocks:** coordinates NOT rewritten by vanilla rotate/mirror → own rewriter (§7).
- **Large pastes:** tick-spread + ignore processors/structure voids; loaded-chunk requirement.
- **Licenses:** не копировать ARR (When Dungeons Arise, Structure Gel); study/reuse MIT/Apache/LGPL только с соблюдением условий (Prefab MIT, SkyblockBuilder Apache-2.0, YUNG's LGPL-3.0, Recurrent Complex MIT original).

## 9. Этапы реализации (после утверждения ТЗ)

- **13.1 (v0.1.44):** якорь v2 по ANCHORS_TZ §9 — роли ROOT/LANDMARK, multi-box границы палочкой, коннекторы к структуре/landmark, NBT, RMB/**подробный GUI сразу**, mirror/rotation helpers, команды `/fm anchor`, регресс Loot/Lights.
- **13.2 (v0.1.47):** полная fidelity копия (захват блоков/тегов/BE/entities/пропов/предметов/командных блоков) + библиотека шаблонов + `TemplatePlacer` tick-spread вставка (placeInWorld) + команды capture/template/place.
- **13.3 (v0.1.47):** граф (MST+loops+A*+multi-box коллизии) + лендмарки + zone-классификация + общие/per-zone бюджеты + seed + заглушки выходов + preview + вертикальность + команды plan/regen/clear/list/info/preview/landmark + `MapgenSavedData` + конфиг `[mapgen]` + веса/квоты.
- **13.4 (v0.1.48):** GUI-автоматизация mapgen (захват из GUI якоря, GUI-библиотека заготовок, gizmo-полёт коннекторов, soft-совместимость Axiom/CameraOverhaul, maxCaptureAxis 128). Вертикальность поставлена в 13.3; нативный лифт FrontMine — 13.4f; Create runtime assembler — 13.5. Подэтапы 13.4b–f = v0.1.49–0.1.54 (патч фидбека; фиксы аудита; именованные флаги команд; fidelity RC-1..4+DEAD_END; мульти-лендмарки MST + зоны по координатам + вертикали Rotation.NONE/Mirror.NONE + нативный лифт).
- **13.5 (v0.1.55):** привязка всех модулей FrontMine + SPI трансфер-хуки (Loot/Lights/Fog/VisualField/SoundPlayer/DecorMod-пропы/командные блоки: rewriter+anti-trigger, политика REWRITE/VERBATIM/SKIP) + Create-лифт runtime-assemble + VS2 корабли (2.3/2.4, remap shipId, bind-time restore) + GUI привязки + `/fm mapgen bind`.
- **13.6 (v0.1.56):** изолированный аддитивный слой: подробный GUI генерации (7 вкладок, вкл. Plan/Regen/Clear), pacing через `[mapgen]blocksPerTick`, веса zone>map>template (0=exclude), квоты роль/зона-шаблон/зона-роль, вложенная рандомизация вариантов-групп (derived RNG, legacy байт-в-байт), команды gui/weight/quota/variant. Механика regen/clear + команды regen/clear/list/info + конфиг `[mapgen]` + персистентность поставлены ранее в 13.3 (v0.1.47).
- **13.7 (опционально):** WFC local filler + ванильный jigsaw/datapack reuse для естественного спавна.
- **13.9 (PLANNED; ТЗ и скелет согласованы по Q1–Q10):** один необязательный строковый `tag` на сокете; простые правила стыковки с селекторами `any` / `tag:<t>` / `except:<a,b>` (`ALLOW`/`DENY`, по умолчанию симметрично, опционально `directed`; область `MAP` или локальные `LOCAL(zone)`/`GATE(from,to)` только для зон этой карты; локальные раньше картовых, первое совпадение, иначе legacy-матрица; `ALLOW` поверх матрицы, но не геометрии; новых ролей нет); per-map opt-in запрет одинаковых смежных шаблонов `banSameTemplate`; при `banDeadEnds=true` остаток сокетов закрывается 1-сокетными завершителями (generic cap только при `banDeadEnds=false`), невалидный план не меняет мир. Протоколы: `mapgen` `"6"`→`"7"`, `structure` `"2"`→`"3"`; 9-я вкладка «Сокеты»; теги редактируются только на якоре. Документы: `docs/mapgen/SOCKETS_TZ.md` + `docs/mapgen/SOCKETS_SKELETON.md`. Этапы: 13.9a (backend+тесты, legacy байт-в-байт при пустых правилах/выключенном запрете) → 13.9b (wire/команды/GUI/lang) → 13.9c (опционально). Регрессии v0.1.57 — обязательные эксперименты §9.2 ТЗ.

Каждый этап = отдельный патч с build+resumeTest+верификация+`forge-reviewer`.

## 10. Риски и mitigations

| Риск | Mitigation |
|---|---|
| Поворот Create-кинетики/лифтов ломает соединения | runtime assemble, axis-aligned shafts, не paste contraption-ы (#8184/#10863/#5076) |
| Командные блоки: координаты не переписываются ваниллой | собственный CommandBlockRewriter + защита от срабатывания |
| Tick-spikes при больших вставках | tick-spread бюджет + ignore processors + loaded chunks |
| Несвязность/отрезанные комнаты | MST + flood-fill валидация от лендмарков |
| Затирание лендмарков/террейна | boundingBox+бюджеты+ignore/voids+запрет трогать лендмарки |
| Совместимость DecorMod/Create | guarded firewall/MethodHandle fail-once |
| Лицензии референсов | только MIT/Apache/LGPL с условиями; ARR — study/depend only |
| Объём/сложность | поэтапно 13.1–13.7, MVP раньше полного функционала |

## 11. Критерии приёмки / тесты (по этапам)

- 13.1: роли якоря переключаются ПКМ/GUI; существующий loot/light transfer не сломан (регресс).
- 13.2: захват→библиотека→вставка с поворотом 0/90/180/270 корректна; tick-budget соблюдён; нет затирания вне bbox.
- 13.3: план связен (flood-fill от всех лендмарков), бюджеты соблюдены, seed-детерминизм; матрица zone/vertical isolation работает.
- 13.4: лифт работает после вставки (runtime assemble), шахты axis-aligned; без Create — graceful skip. *(Критерий закрыт: нативный лифт FrontMine — 13.4f (v0.1.54); Create runtime-assemble — 13.5 (v0.1.55).)*
- 13.5: все подсистемы переносятся/поворачиваются (ZoneSet CSG, Fog offset/yaw, пропы, командные блоки с пересчётом координат и защитой).
- 13.6: regen очищает только сгенерированное (лендмарки целы), GUI/команды/конфиг работают, персистентность после рестарта. *(Механика regen/персистентность закрыта в 13.3 (v0.1.47); критерий 13.6 = GUI/веса/квоты/варианты + legacy байт-в-байт идентичность.)*
- Общий: build+resumeTest зелёный, lang parity, 0 JOML *fc, dedicated-server safe, `forge-reviewer` CLEAN.

## 12. Открытые вопросы к пользователю — исторические; решено в ANCHORS_TZ v2 + поставкой

> Решено: mirror включён (насколько позволяют блоки); подробный GUI сразу с 13.1; Create опционален → нативный лифт FrontMine как fallback; политика командных блоков — REWRITE по умолчанию (VERBATIM/SKIP — опции).

1. Целевые лимиты карты (макс. комнат/глубина/блоки/радиус) и типичный размер заготовки?
2. Набор тем/зон и коннекторов на старте (какие именно corridor/shaft/gate типы)?
3. Create-лифты: обязательны или опциональны (Create optional)? Допустимы ли лестницы как fallback вертикали?
4. Политика командных блоков: переносить с пересчётом координат или предпочитать mod-side логику/SavedData вместо командных блоков?
5. Нужен ли естественный seed-спавн шаблонов в обычном worldgen (jigsaw/datapack), или только mod-side regen по команде?
6. Объём GUI на старте (минимальный редактор коннекторов/лендмарков vs полный)?
7. Mirror-поддержка нужна или только 90° повороты (как сейчас в anchor)?

## 13. Источники

**Research (URL):** minecraft.wiki Jigsaw_Block/Jigsaw_structure/Structure_Block/Structure_file; pcgbook.com; roguebasin BSP/CA/Dungeon-Building; github mxgmn/WaveFunctionCollapse (+boristhebrave chiseling/DeBroglie); TelepathicGrunt/StructureTutorialMod; SkyblockBuilder (Apache-2.0); Create issues #8184/#10863/#5076/#7356 + LICENSE (code MIT/assets ARR); Modrinth/GitHub лицензии (YUNG's LGPL-3.0, WDA ARR, Structure Gel ARR, Prefab MIT, Recurrent Complex MIT, Repurposed Structures LGPL-3.0).
**Код-база (file:line):** structure/StructureAnchorBlockEntity.java (materializeCopy :238-350, rotateXZ :576-583, rotateKeyframes :585-611); ambient/zone/ZoneSet.java (add/cut/copy/bounds, no transform); compat/create/CreateCompat.java:38-60; postfx/client/DecorModBridge.java:34-93; ambient/pack/AudioFileTransferManager.java:195 tickAll; util/EditorPermissions.java:24-40; 9 SavedData.

---

## 14. Утверждённые дополнения пользователя (v2) — сводка

Детально: `docs/mapgen/ANCHORS_TZ.md` (v2). Ключевое, меняющее §§3–9:
- **1 якорь = 1 структура**; границы **сложные (multi-box)**, выбираются **палочкой с выбором зоны**, хранятся на одном якоре.
- **Connector привязывается к конкретной структуре (любой формы) и/или к landmark.**
- **Полная fidelity копии:** все теги/состояния блоков, BE NBT, сущности (вкл. мод/VS2), наши мод-структуры, пропы DecorMod, предметы в хранилищах, командные блоки + команды. Vanilla StructureTemplate частично теряет (пассажиры/UUID/координаты в командах) → собственный захват/перенос поверх.
- **Landmark** = якорь-отправная точка; **regen на тех же/других координатах** по сохранённым данным; привязанные Create/VS2 механизмы **восстанавливаются к bind-time состоянию** (логика+координаты).
- **Классификация по зонам (zone A/B/…)** + **ограничения генерации общие и per-zone**; заранее заготовленная **VFX/SFX-зона на целую зону** без прерывания на каждый модуль; лимит общей величины карты.
- **Подробный GUI** с параметрами генерации; GUI привязки модулей.
- **Привязка всех модулей (Loot/Lights/VFX/SFX zones/пропы/командные блоки) — ПОСЛЕ базы и её тестов** (13.5), чтобы они работали в локациях.
- **Generic-список оценен:** принять адаптированное (коннекторы/multi-box/повороты/loops/seed/веса/заглушки/вложенная рандомизация/швы/async+флаги/void-waterlog/LootTables/маркеры); **отклонить** baked NavMesh/Lightmaps/Occlusion-порталы/обязательный Mission Graph (не применимо к MC-вокселям / наши системы первичны).

---

## 15. Верифицированные технические факты (исследование 1.20.1) — уточнения к §§3,7

- **Fidelity захвата (`StructureTemplate.fillFromWorld/save`):** блоки = id+все properties (вкл. waterlogged); **теги блоков НЕ сериализуются** (выводятся из реестров/датапаков при загрузке — «все теги сохраняются» выполняется косвенно); неизвестные id при загрузке → AIR. **BE NBT полный** (мод-поля `saveAdditional`, ForgeCaps/ForgeData, container `Items`, command-block `Command`); при вставке NBT грузится как есть (меняется только `LootTableSeed`). **Entities (includeEntities):** игроки исключены; **пассажиры теряются (MC-103452)**; UUID сбрасывается, Pos перезаписывается, yaw поворачивается; мод-сущности работают если зарегистрированы и NBT round-trip; исключения create глотаются (тихая потеря). `structure_void` пропускается при save. При вставке существующие BE очищаются (**содержимое контейнеров высыпается**) + временный BARRIER.
- **Командные блоки:** координаты в `Command` **НЕ переписываются** при повороте/вставке → нужен **собственный Brigadier-aware rewriter** (абсолютные координаты + volume-селекторы x/y/z/dx/dy/dz трансформировать тем же поворотом/сдвигом; `~ ~ ~` относительные продолжают работать).
- **structure_void / waterlogging:** в 1.20.1 `BlockIgnoreProcessor` имеет только STRUCTURE_BLOCK/AIR/STRUCTURE_AND_AIR (**нет STRUCTURE_VOID-константы**) → `new BlockIgnoreProcessor(List.of(Blocks.STRUCTURE_VOID))` или кастомный processor. `STRUCTURE_AND_AIR` оставляет существующую воду внутри комнат → для сухих интерьеров захватывать воздух явно + герметизировать оболочку до включения fluid-ticks. `keepLiquids` default true; `setKnownShape(true)` пропускает post-place shape-pass.
- **Пакетная вставка:** флаги `2|16` (client sync, без neighbor/shape) + `setKnownShape(true)`, затем **один finalize-pass** (границы `setBlock(...,3)`/`blockUpdated`) для shape/light/physics; свет пересчитывается очередью light-engine по тикам (отдельного «relight once» API нет). Чанки должны быть загружены (force-load тикетами или tick-spread как Create Schematicannon, который паузится при !isLoaded).
- **Create/VS2 восстановление к bind-time:** **snapshot → static re-place → re-assemble**, не сырое воскрешение NBT. Create: disassemble contraption до захвата, snapshot BE NBT (powered/speeds/controller), после вставки дать Create самому re-assemble; pitfalls #5076 (superglue/waterwheel теряются), #8184 (повёрнутый elevator pulley ломается), #10863 (rotation speed controller реверсит направление при повороте schematic) → механизмы ставить в bind-time ориентации или ре-инициализировать direction-sensitive BE. **VS2:** состояние в shipyard+`ShipSavedData`; использовать **собственный copy/paste pipeline VS2** (`VSSchematicEvents`/`VSAssemblyEvents`, `ICopyableBlock.onCopy/onPaste` с remap `oldShipIdToNewId`, `ShipAssembler.assembleToShip`); сырой shipyard NBT как ванильные entities не работает; prior art **Sable** (mixins `fillFromWorld`/`fillEntityList` для захвата moving sub-levels).
- **Generic N/A подтверждено:** baked NavMesh (per-entity PathNavigation/NodeEvaluator), Lightmaps (динамический per-chunk light engine), Occlusion-порталы (ванильный frustum+VisGraph chunk culling), обязательный Mission Graph (design-layer, не engine).
- **Jigsaw 1.20.1:** depth≤7, нет priority/aliases, кусок=один прямоугольный template → **custom connector matrix + multi-box occupancy — верный выбор**; `StructureTemplate`/processors переиспользовать как substrate вставки.

> **Следующий шаг:** 13.1–13.8 реализованы (v0.1.44–0.1.57). **13.9 (теги сокетов + правила стыковки) — ТЗ `docs/mapgen/SOCKETS_TZ.md` и скелет `docs/mapgen/SOCKETS_SKELETON.md` согласованы по Q1–Q10, реализация PLANNED (13.9a → 13.9b)**; открытых вопросов нет. Далее: опциональный 13.7 (WFC/jigsaw/секретные комнаты/decor-подшаблоны) и ROADMAP §4–§6. Терраформинг/естественный спавн отложены.