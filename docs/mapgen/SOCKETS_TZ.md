# FrontMine — Mapgen: сокеты с индексами/тегами и настраиваемые правила стыковки
## План / Функционал / Техническое задание (подфаза 13.9, ROADMAP §2)

> **Статус документа:** ПРОЕКТ (ТЗ + скелет `docs/mapgen/SOCKETS_SKELETON.md`) — **ожидает ревью/утверждения пользователем**; реализация не начата.
> **База:** `docs/mapgen/TZ.md` (v2), `docs/mapgen/ANCHORS_TZ.md` (v2), стадии 13.1–13.8 в v0.1.44–v0.1.57. Текущий максимум кода — `6a0a594` (v0.1.57, 10 наборов 10093 PASS).
> **Порядок:** ревью ТЗ → (вопросы §10) → 13.9a backend (метки сокетов + движок правил + legacy-инвариант + headless-тесты) → 13.9b команды/сеть/GUI → запись в `VERSIONING.md`/`PHASE_STATE.md`.
> **Идея пользователя (дословно по смыслу):** присвоение определённым сокетам заготовок своих индексов/тегов + настраиваемые правила соединения сокетов с любыми / конкретными / любыми кроме конкретных сокетов. Примеры: (а) заготовки коридоров, соединяемые между собой проёмами сокетов с индексом A; (б) заготовки вентиляционных шахт, генерируемые вместе с комнатами, подключаемые к комнатам и соединяемые между собой сокетами с индексом или тегом B.

---

## 0. Резюме и выбранная архитектура

- **Сокет = существующий коннектор.** Новый термин «сокет» вводится как синоним `Connector` (якорь) / `TemplateConnector` (шаблон). Новых геометрических сущностей нет: сокет наследует offset/направление/`type`/`zone`/`joint`/`targetRef` и всю существующую логику стыка (центр `T(rel+0.5)`, face-dock, inset-толерантность, vertical lock).
- **Метка сокета** — опциональное строковое поле `label` (она же «индекс/тег») на коннекторе: `""` = не задано (legacy). Семантика: индекс — короткая метка (`A`, `B`, `1`, `2`), тег — произвольная метка (`vent`, `corridor_main`). Хранится на якоре (редактируется в GUI/командах), копируется при захвате в `MapTemplate`, переносится при трансформации, пишется в NBT/сеть только когда непустая.
- **Правила стыковки** — упорядоченный список декларативных правил в `MapProject` (per-map, как whitelist/веса/квоты зон), каждое правило: **источник** (описание сокета-источника) → **разрешённые цели** (описание набора сокетов-целей) + режим `ALLOW`/`DENY` и приоритет «первое совпавшее». Описания поддерживают ровно запрошенные формы: `ANY`, `SPECIFIC` (конкретные метки/типы), `ANY_EXCEPT` (любой, кроме перечисленных), а также `TAG` как синоним `SPECIFIC` для меток. Правила **дополняют** фиксированную матрицу `ConnectorMatcher`: при отсутствии правил (пустой список) планы байт-в-байт совпадают с v0.1.57.
- **Точка применения** — единая `SocketRuleEngine` (stateless/контекстная), вызываемая через новый `ConnectorMatcher`-фасад с контекстом правил; старые статические вызовы делегируют в «дефолтный контекст без правил» и остаются нетронутыми для диагностики/утилит.
- **Инварианты, которые правила НЕ ломают** (по умолчанию): противоположные мировые направления (`canDock`), вертикальный лок (`Rotation.NONE/Mirror.NONE` для `isVerticalType`), изоляция зон (кроме airlock) — правила **сужают или расширяют** только пару «сокет↔сокет» после направления; вертикальность и `airlock`-канал настраиваются отдельными булевыми флагами правила (`crossZone`, `allowVerticalPair`) с дефолтом `false`, чтобы не открыть случайно.
- **Слои совместимости:** никаких изменений в существующих NBT-ключах; новые ключи (`SocketLabel`, `SocketRules`) пишутся только при непустом значении; `fromTag` отсутствие-safe; wire-протоколы `mapgen` 6→7 и `structure` 2→3 (клиент и сервер вместе, `displayTest=MATCH_VERSION`).

---

## 1. Термины и модель данных

- **Сокет (`Socket`)** — точка стыка на границе заготовки. Технически: `StructureAnchorBlockEntity.Connector` на якоре (редактируемый источник) и `TemplateConnector` в `MapTemplate` (иммутабельная копия при захвате). Поля: `relX/relY/relZ` (от центра корневого якоря), `direction` (N/S/E/W/UP/DOWN), `type` (`connectorType`), `zone` (`zoneGroup`), `joint` (`ROLLABLE`/`ALIGNED`), `targetRef` (не читается планировщиком), **`label` (новое)**.
- **Индекс сокета** — значение `label`, используемое как короткий код (`A`, `B`, `1`, `2`). Отдельного числового поля нет: индекс — частный случай метки. Регистр сводится к нижнему (`A` ≡ `a`) для правил; в отображении сохраняется исходное написание. Допустимые символы: `[a-z0-9_\-.]`, длина ≤ 32 (cap `MAX_SOCKET_LABEL_LEN`, отдельный от `MAX_NAME_LEN=64`).
- **Тег сокета** — то же поле `label` со свободной семантикой (`vent`, `corridor_main`, `aspect_a`). Синонимы в документации: «метка/индекс/тег сокета».
- **Селектор сокета (`SocketSelector`)** — описание множества сокетов, используемое в правиле:
  - `ANY` — любой сокет (в рамках области правила, см. ниже);
  - `SPECIFIC` — перечисление меток (`labels: ["a"]`) и/или типов (`types: ["vent_shaft"]`) и/или зон (`zones: ["zone_a"]`); внутри селектора условия AND по измерению, между измерениями — AND; пустой список = «не фильтровать по этому измерению»;
  - `ANY_EXCEPT` — `ANY`, из которого исключены перечисленные метки/типы/зоны;
  - `TAG` — алиас `SPECIFIC` по меткам (в парсере `tag=b` ≡ `label=b`).
- **Правило стыковки (`SocketRule`)** — запись:
  - `id` (уникальный в пределах карты, для GUI/команд; авто-генерируется если пуст);
  - `source` (`SocketSelector`) — сокет-источник;
  - `target` (`SocketSelector`) — допустимые/запрещаемые сокеты-цели;
  - `action`: `ALLOW` (расширяющее) или `DENY` (запрещающее);
  - `crossZone` (bool, дефолт `false`) — разрешать ли пару с разными `zone` (по умолчанию зоны по-прежнему изолированы, исключение — airlock-матрица);
  - `allowVerticalPair` (bool, дефолт `false`) — разрешать ли пару, где хотя бы один сокет «вертикального» типа/роли (стены шахты/лестницы) с горизонтальным сокетом; само направление стыка всегда проверяется `canDock` (Y-ось для вертикалей) и этим флагом не отменяется;
  - `priority` (int, дефолт 0; больше = раньше) и порядок вставки для тай-брейка.
- **Область действия (`scope`)** — глобально к карте (все пары) либо к паре `(zoneSrc → zoneDst)`; опционально фильтр по роли шаблона-источника/цели (`sourceRole`, `targetRole`). Для примера «вентшахты генерируются вместе с комнатами» используется именно роль/тег-фильтр.
- **Матч правила** — правило считается применимым к паре `(a, b)`, если `a` подходит под `source` и `b` подходит под `target` (симметрия обеспечивается автоматически: при проверке пары `compatible(a,b)` движок проверяет правило в обоих направлениях `a→b` и `b→a`, см. §6.3).
- **SocketRuleSet** — контейнер правил карты (`List<SocketRule>`, cap `MAX_SOCKET_RULES = 128`), персистится в `MapProject` (omit-when-empty), отдаётся в GUI-снимке.
- **Legacy-контекст** — `SocketRuleSet.EMPTY` (0 правил): `SocketRuleEngine.matches(a,b) == ConnectorMatcher.compatible(a,b)` бит-в-бит по поведению.

---

## 2. Текущая база кода (v0.1.57): что есть / чего нет

> Срез на `6a0a594` (v0.1.57). Точки расширения перечислены в скелете `docs/mapgen/SOCKETS_SKELETON.md` с файлами/строками.

**Есть (переиспользовать):**
- `ConnectorMatcher` (13.3) — статическая матрица: `compatible(a,b)` (тип+зона, вертикаль-изоляция, airlock↔airlock как единственный кросс-зоновый мост, unknown типы — только идентичный тип в той же зоне), `canDock(dirA,dirB,a,b)` (противоположные направления + Y-ось для вертикалей), `isVerticalType/isShaft/isStair/isAirlock/isCorridor/isNativeElevatorShaft`, `KNOWN_TYPES` (7 типов).
- `StructureAnchorBlockEntity.Connector` (`MAX_CONNECTORS=32`, `MAX_NAME_LEN=64`, NBT `RelX/RelY/RelZ/Direction/Type/Zone/Joint/[Target]`, `toBuf/fromBuf`) и `TemplateConnector` (record из 8 компонентов, те же NBT-ключи, `fromAnchor`).
- `MapTemplate` (`connectors`, `MAX_CONNECTORS=32`, `toTag/fromTag` absent-safe, `variantGroup` omitted-when-empty как образец для нового опционального поля).
- `MapProject` — per-map настройки с паттерном omitted-when-empty: `zoneAllowed`, `zoneWeights`, `globalWeights`, `roleQuotas`, `zoneTemplateQuotas`, `zoneRoleQuotas`, `layoutMode`, `banDeadEnds`, `zoneClasses`; caps `MAX_ZONES=32`, `MAX_QUOTA_ENTRIES=4096`; `MapgenSavedData` (активная карта, multi-map).
- `MapPlanner` — все точки проверки совместимости: `candidateWeight` (фильтр кандидатов, L945–954), `findPlacement` (`isVerticalType` L1055, `compatible` L1059, `canDock` L1077), `connectLandmarks` (`isCorridor(a.type())` L1164, `compatible` L1179), `findLoopPair` (`canDock` L1307), `corridorBridges` (`compatible && isCorridor` L1351), `placeStraightCorridor` (`canDock` L1441), `buildLibraryReport` (`compatible` L404, L426), `variantEligible` (`isVerticalType` L1728), `isNativeElevatorShaft` (L1826). RNG-инварианты: `pickTemplate` (порядок библиотеки + один `rng.nextDouble()`), `findPlacement` (`Collections.shuffle(connOrder, rng)`), `pickVariant` (derived `variantRng`), `addLoops`/`corridorBridges` (`Collections.shuffle(open, rng)`).
- GUI: `AnchorEditorScreen` (детальная панель коннектора: dir/joint/offset/type/zone/target + gizmo), `AnchorConnectorGizmoScreen`, `MapgenLibraryScreen` (Edit overlay роли/зоны), `MapgenGenerationScreen` (8 вкладок, `TAB_COUNT=8`, `panelW≤620`, `CELL_W=26`, `CONFIRM_W=34`, шаблон строки/armed-кнопки/`pendingConfirm`).
- Сеть: `MapgenNetwork` (`mapgen` PROTOCOL_VERSION `"6"`, per-player per-action cooldown `tryUse(player, action, ticks)`), `C2SMapgenGenerationPacket` (actions 0–21, `readBoundedInt` [-1, 4_000_000], decode reject вне диапазона), `S2COpenMapgenGenerationPacket` (19 компонентов + `wireBound`), `C2SMapgenLibraryPacket` (actions 0–5), `StructureNetwork` (`structure` protocol `"2"`, `C2SAnchorEditPacket`/`S2COpenAnchorEditorPacket` с `Connector.toBuf/fromBuf`), `MapgenCommands` (OP2, `PlanOpts`/`FLAG_SUGGEST`, `ZoneOpts`), `StructureCommands` (`/fm anchor <pos> connector add <dir> <type> <zone> [joint] [target]`).
- Тесты: 10 headless-наборов (main-раннеры, `check` зависит от всех), включая `MapgenGenerationTest` (G1 pinned SHA-256 legacy планов `a=afad8177…`, `b=3dd2ae18…`, `c=e56f96a7…`, G10 round-trip/bounds пакетов), `MapgenLayoutTest` (L1 байт-идентичность DEFAULT), `MapgenFidelityTest` (5957), `MapgenZoneTest` (вертикаль-лок, мульти-ландмарк).
- i18n: 1500/1500 ключей en/ru, CRLF, без BOM; `TemplateRole.translationKey()`, `LayoutMode.translationKey()`.

**Нет (построить в 13.9):**
- Поле `label` у коннектора (якорь + шаблон), его NBT/сеть/трансформ/GUI/команды.
- Тип/класс `SocketSelector`, `SocketRule`, `SocketRuleSet` + парсинг/сериализация/валидация/caps.
- `SocketRuleEngine` и проводка правил во все точки `MapPlanner` (с сохранением RNG-инвариантов и legacy-байт-идентичности при пустых правилах).
- Персистентность `SocketRules` в `MapProject`, `SocketLabels`/`labels` в `MapTemplate`/`TemplateLibrary.IndexEntry` (для GUI/диагностики), wire-поля в `S2COpenMapgenGenerationPacket` (protocol `mapgen` 7), wire-поле label в `Connector.toBuf/fromBuf` (`structure` protocol 3).
- Команды `/fm mapgen socket ...` (или `rule`), `/fm anchor ... connector label`, GUI-редактор правил (новая вкладка/под-вью), lang-ключи.
- Тесты: новый набор `MapgenSocketTest` + расширение G10/L-тестов + pinned-хеши для legacy.

---

## 3. Функциональные требования (FR)

- **FR-1 Метка сокета.** У каждого коннектора якоря и каждого `TemplateConnector` есть опциональная строковая метка `label` (индекс или тег). Пустая = не задана (legacy). Санитизация: trim, lowercase для сравнения, допустимые символы `[a-z0-9_\-.]`, длина ≤ 32; пустая после санитизации = не задана. Метка не влияет на существующую матрицу без правил. Метки видны в GUI (редактор якоря: список и строка детали; gizmo; библиотека: счётчик/список меток шаблона; команды `template info`, `anchor info`).
- **FR-2 Селекторы.** Поддержать `ANY`, `SPECIFIC` (метки/типы/зоны, AND между измерениями, OR внутри), `ANY_EXCEPT` (исключения по меткам/типам/зонам), `TAG` (алиас `SPECIFIC` по метке). Селектор по сокету матчится по полям `(label, type, zone)` и (опционально) роли шаблона. Пустой `SPECIFIC` (ни одной метки/типа/зоны) — невалиден (ошибка парсинга/валидации).
- **FR-3 Правила соединения.** В `MapProject` хранится `SocketRuleSet` (упорядоченный список правил, cap 128). Правило: `source`, `target`, `action ∈ {ALLOW, DENY}`, `crossZone`, `allowVerticalPair`, `priority`, `sourceRole`, `targetRole` (опционально, `ANY`/конкретная роль), `id`. Семантика пары `(a, b)`:
  1. Сначала базовые инварианты: `worldDirA == worldDirB.getOpposite()`; если оба/один вертикальный тип — направление обязано быть по Y-оси; при `crossZone=false` и разных зонах пара запрещена (кроме базового airlock-случая, если правило не переопределяет explicitly).
  2. Действует **первое (по убыванию `priority`, затем по порядку добавления) правило**, где `a` подходит под `source` и `b` под `target` (или симметрично `b→a`). Если правило найдено: `ALLOW` → пара разрешена (при соблюдении флагов `crossZone`/`allowVerticalPair` и базовой Y-оси), `DENY` → запрещена.
  3. Если ни одно правило не сработало → результат базовой `ConnectorMatcher.compatible(a,b)` (legacy-матрица).
  4. При пустом `SocketRuleSet` результат ТОЧНО равен `ConnectorMatcher.compatible(a,b)` и планы/диагностика/выбор шаблонов/RNG — байт-в-байт как в v0.1.57.
- **FR-4 Примеры пользователя (обязательные тест-кейсы):**
  - **«Коридоры по сокету A»:** шаблоны-коридоры имеют два сокета с `label=a` (вход/выход); правило `source={tag:a}, target={tag:a}, action=ALLOW` (опционально `sourceRole=corridor`, `targetRole=corridor`) разрешает коридор↔коридор по A; при этом сокеты с другими метками (B, без метки) ведут себя по legacy-матрице. «Сделать коридоры, которые соединяются между собой проёмами сокетов с индексом A».
  - **«Вентиляционные шахты по метке/тегу B»:** шаблоны вентшахт имеют сокеты с `label=b` (или `tag=b`); правило(я) разрешают `vent ↔ room` (метка B на вентшахте к сокету комнаты) и `vent ↔ vent` по B, при этом вентшахты могут генерироваться вместе с комнатами (роль `SHAFT`/`CORRIDOR`/`ROOM` + вес/квота/вариант-группа), а не только быть вертикальными. Для этого правило задаёт `allowVerticalPair=true` (если вентшахта имеет вертикальный тип) и/или `crossZone=true` (если зоны различаются); без этих флагов пара сокетов сохраняет вертикальную/зонную изоляцию.
  - Обратная форма: правило `DENY` с `target={any_except:[a,b]}` или `source={any}, target={tag:b}, action=DENY` для запрета нежелательных сочетаний.
- **FR-5 Приоритет и конфликты.** `priority` выше — раньше; при равном — раньше добавленное; `DENY` не переопределяет более приоритетный `ALLOW` и наоборот. Дубликаты `id` не допускаются (валидация). Валидация селекторов и чисел — на сервере (GUI/команды); клиент только отображает и шлёт намерения.
- **FR-6 Персистентность.** `MapProject.toTag/fromTag`: `SocketRules` (ListTag) пишется только при `!rules.isEmpty()`; `fromTag` отсутствие-safe (legacy → пусто); caps при загрузке: ≤128 правил, строки ≤32/64, при превышении — обрезка/игнор с предупреждением (как у зон). `StructureAnchorBlockEntity.Connector.toTag/fromTag`: `Label` пишется только при непустой метке. `MapTemplate.toTag/fromTag`: метка внутри каждого коннектора (через `TemplateConnector.toTag`, `Label` только при непустой) + опциональный кэш `SocketLabels` (для индекса/диагностики) — omit-when-empty. `TemplateLibrary.IndexEntry`: опциональный `socketLabels` (ListTag строк) — omit-when-empty, absent-safe; нужен для GUI/диагностики без загрузки payload (по образцу `variantGroup` M-2).
- **FR-7 Трансформация и захват.** Метка копируется: `Connector.copy/sanitized/fromTag/toTag/toBuf/fromBuf`, `TemplateConnector` compact ctor/`fromTag`/`fromAnchor`/`toTag`, `MapgenCapture` (оба пути), `StructureAnchorBlockEntity.transformMetadata` (метка не зависит от поворота). Метка не влияет на `aligned/verticalLock`, `variantEligible` (только вертикаль-тип/роль), `variantGroup` совместимость — **кроме** сигнатуры расхождения вариантов: `connectorSignature` получает суффикс `#label` (пустая не пишется — legacy-сигнатуры без изменений).
- **FR-8 Сеть.** `StructureNetwork` (`structure` `"2"` → `"3"`): `Connector.toBuf/fromBuf` дописывают в конец `writeUtf(label, MAX_SOCKET_LABEL_LEN)`; `fromBuf` читает с `buf.readUtf(MAX_SOCKET_LABEL_LEN)`; оба пакета (`C2SAnchorEditPacket`, `S2COpenAnchorEditorPacket`) обновляются автоматически через `toBuf/fromBuf` (проверить отсутствие ручных копий полей). `MapgenNetwork` (`mapgen` `"6"` → `"7"`): `S2COpenMapgenGenerationPacket` получает 20-й компонент `List<SocketRuleInfo> socketRules` (+ опционально `List<TemplateSocketInfo>` для шаблонов) с `wireBound`-капом и строгим `decode`; `C2SMapgenGenerationPacket` получает новые actions (см. скелет §4.4) с `decode`-границей, `readBoundedInt`, cooldown `tryUse(player, actionKey, ticks)`, Creative-гейтом и валидацией. `MapgenNetwork.sendGeneration` обновление снимка не ломает существующие вкладки (новое поле добавляется в конец кодеков).
- **FR-9 Команды (OP2; из командных блоков).** `/fm anchor <pos> connector add ... [label]` (расширить существующий синтаксис опциональным `label=<tag>` либо подкомандой `connector label <idx> <label>`); `/fm mapgen rule ...` (CRUD правил карты: `list`, `add <id> <src-selector> -> <dst-selector> [allow|deny] [crosszone] [vertical] [role src->dst] [priority N]`, `remove <id>`, `clear`, `test <labelA> <labelB>` — диагностика); `template info` и `anchor info` печатают метки. Парсинг устойчивый: при ошибке — понятное сообщение (`command.frontmine.*.bad_rule`), без побочных изменений.
- **FR-10 GUI (Creative-only, server-authoritative).**
  - `AnchorEditorScreen`: поле метки выбранного коннектора (EditBox, max 32, lowercase-подсказка) в строке детали/под ней + отображение в `connectorSummary` (`#i DIR type [zone] label joint → target`); `AnchorConnectorGizmoScreen`: метка в телеметрии; клик-подсказка о правилах не требуется.
  - `MapgenGenerationScreen`: новая вкладка/под-вью «Сокеты» (или секция в «Зонах»): список правил (источник → цель, ALLOW/DENY, флаги, приоритет), форма добавления (source/target selector-поля + флаги + priority), удаление (armed confirm 2-клика, `CONFIRM_W=34`), очистка. Ширина панели ≤620: если новая вкладка не влезает в строку, объединить её как под-вью вкладки «Зоны» по образцу `zoneAllowView/zoneWeightView` (см. скелет §4.5). Все действия — через `C2SMapgenGenerationPacket` и `MapgenCommands`-обёртки; координаты клиент не шлёт.
  - `MapgenLibraryScreen`: показывать метки коннекторов шаблона (счётчик/строка) в Info/строке без нового Edit-режима (метки задаются на якоре до захвата).
- **FR-11 Диагностика.** `MapPlanner.buildLibraryReport`/`diagnoseLibrary` считают пары по движку с правилами карты (если проект передан) — иначе по legacy (как сейчас). `variantGroupDivergences` использует `connectorSignature` с меткой. Сообщения о 0 рёбер не ломаются; опционально новая причина `rules` в `encodeDiagnostics` (в конце строки, только при наличии правил).
- **FR-12 i18n.** Все новые GUI/команды/сообщения — ключи в `en_us.json` и `ru_ru.json` (идентичный набор, CRLF, без BOM, без дублей), в существующих namespace (`gui.frontmine.anchor.*`, `gui.frontmine.mapgengen.*`, `command.frontmine.mapgen.*`, `command.frontmine.anchor.*`), tooltips — отдельные `.tooltip`-ключи.

---

## 4. Нефункциональные требования (NFR)

- **NFR-1 Legacy-инвариант.** При `SocketRuleSet.EMPTY` и пустых метках: все планы, диагностика, RNG-потребление, порядок перебора, NBT существующих полей — **байт-в-байт** как v0.1.57; G1/L1 pinned-хеши (`afad8177…`, `3dd2ae18…`, `e56f96a7…`) не меняются; `MapTemplate.toTag` для шаблонов без меток не меняется; `MapProject.toTag` без правил не меняется.
- **NFR-2 Детерминизм.** Правила не добавляют RNG-вызовов: порядок правил/селекторов детерминирован, канонический (сортировка при необходимости — только по ключу, не по hash). Один seed + одинаковые правила → идентичный план.
- **NFR-3 Производительность.** Проверка пары — O(R·S) при R≤128 и малом числе селекторов; предварительно компилировать правила в `SocketRuleSet` (нормализованные lowercase-наборы), горячие пути (`candidateWeight`) не аллоцируют на каждый вызов (кэш списков/`boolean[]` меток на `TemplateConnector` не обязателен; допустимо линейное сравнение строк ≤32). Не влиять на tick-бюджет вставки.
- **NFR-4 Безопасность.** Все C2S-мутации: Creative-гейт (`EditorPermissions.canUseEditor`), cooldown (`MapgenNetwork.tryUse`), range/loaded/mayInteract (где применимо), строгая валидация входа (action range, длины строк, caps, конечность чисел), клиент никогда не задаёт мировые координаты. S2C: `wireBound` + строгий `decode` (оба направления согласованы).
- **NFR-5 Dedicated-server safe.** Ноль клиентских импортов в общем коде (`DistExecutor`-паттерн как в существующих opener-ах); GUI/рендер только `client`. `MapgenCommands`/`StructureCommands` работают с сервера и из командных блоков (OP2).
- **NFR-6 Совместимость.** Никаких жёстких зависимостей (DecorMod/Create/VS2/и др. не затрагиваются); метка не меняет auto-bind нативного лифта (`isNativeElevatorShaft`) и Create-пути; вертикаль-лок и airlock-матрица по умолчанию сохранены.
- **NFR-7 Caps.** `MAX_SOCKET_LABEL_LEN = 32`; `MAX_SOCKET_RULES = 128`; в селекторе ≤16 меток/типов/зон на измерение (валидация); `MAX_CONNECTORS=32` не меняется; `wireBound` для `socketRules` = `MapProject.MAX_SOCKET_RULES`; строки в wire — `writeUtf` с `MAX_SOCKET_LABEL_LEN`/`MAX_NAME_LEN`.
- **NFR-8 Наблюдаемость/ошибки.** Ошибки парсинга правил в командах — человекочитаемые сообщения; при загрузке битых правил из NBT — пропуск с логом (fail-safe, не краш); GUI показывает только валидные правила.
- **NFR-9 Сохранение протоколов.** Протоколы `mapgen` → `"7"`, `structure` → `"3"`; остальные протоколы (`main`, ambient, loot, lights, postfx, nvg, elevator) не меняются. Обновление версии — отдельный патч 0.1.58 (после утверждения).

---

## 5. Архитектура и компоненты (предварительно)

```
structure/StructureAnchorBlockEntity.Connector   + label (String)
mapgen/model/TemplateConnector                   + label в record (новый компонент или компактный доп. ctor-совместимость — см. §10 Q2)
mapgen/model/SocketSelector                      ANY | SPECIFIC(labels, types, zones) | ANY_EXCEPT(...) [+PARSE/SERIALIZE]
mapgen/model/SocketRule                          id, source, target, action, crossZone, allowVerticalPair, priority, sourceRole, targetRole
mapgen/model/SocketRuleSet                       List<SocketRule> (cap 128) + parse/serialize/validate + EMPTY
mapgen/gen/SocketRuleEngine                      matches(SocketRuleSet, a, b) / canDock(...) — вызывается из MapPlanner через контекст
mapgen/gen/ConnectorMatcher                      + перегрузки compatible(ruleSet,a,b)/canDock(ruleSet,dirs,a,b); старые = EMPTY-делегаты
mapgen/gen/MapPlanner (Ctx)                      + ruleSet в Ctx (из project; null/EMPTY = legacy) — прокинуть во все точки §2
mapgen/data/MapProject                           + socketRules (List<SocketRule>), toTag/fromTag omit-when-empty, cap-валидация
mapgen/data/TemplateLibrary.IndexEntry           + socketLabels (List<String>) omit-when-empty (диагностика/GUI)
mapgen/MapgenCapture                             + перенос label (уже через fromAnchor/toTag)
mapgen/network/S2COpenMapgenGenerationPacket     + List<SocketRuleInfo> socketRules (+ TemplateSocketInfo опц.)
mapgen/network/C2SMapgenGenerationPacket         + actions (добавляются в конец, decode границы)
mapgen/command/MapgenCommands                    + /fm mapgen rule ... ; runRuleForGui-обёртки
structure/StructureCommands                      + /fm anchor ... connector label ... ; индексация add с label
structure/client/AnchorEditorScreen / Gizmo      + поле/показ метки
structure/client/MapgenGenerationScreen          + вкладка/под-вью «Сокеты» (+ форма правила)
mapgen/network/MapgenNetwork / StructureNetwork   protocol 7 / 3
```

- **Слой движка:** `SocketRuleEngine` — чистые статические функции без Minecraft-state (headless-тестируемо). `ConnectorMatcher` остаётся владельцем матрицы и базовых предикатов; новые методы принимают `@Nullable SocketRuleSet` (null = legacy). Планировщик получает `ruleSet` один раз в `Ctx` (из `project.socketRules()`), чтобы не читать его в горячих циклах повторно.
- **Совместимость вызовов:** старые сигнатуры `ConnectorMatcher.compatible(a,b)` / `canDock(dA,dB,a,b)` **не удаляются** и эквивалентны `compatible(null, a, b)` — это гарантирует, что утилиты/тесты/внешние вызовы не ломаются и legacy-ветка идентична.
- **Не трогать:** `TemplateRole` (роли не меняются; вентшахта — это роль `SHAFT` или `CORRIDOR`/`ROOM` с меткой B и весом/квотой; «генерируется вместе с комнатами» обеспечивается ролью/весами/вариант-группой — существующие механизмы 13.6/13.7), `LayoutMode`, квоты/веса, трансфер-хуки, elevator/placer.

---

## 6. Методы и алгоритмы

### 6.1 Базовый порядок проверки пары (единый для всех точек)
1. Направления: `worldDirA == worldDirB.getOpposite()` (иначе `false`) — как сейчас.
2. Если хотя бы один сокет вертикального ТИПА (`isVerticalType(type)`): направление обязано быть по оси Y (как сейчас, `canDock`), флаг `allowVerticalPair` этого не отменяет.
3. Матч правил (если `ruleSet` не пуст): ищем первое правило (по `priority` desc, затем по порядку) в двух ориентациях: `(source~a && target~b)` или `(source~b && target~a)`; при совпадении:
   - `DENY` → `false`;
   - `ALLOW` → проверяем `crossZone` (если зоны разные и `!rule.crossZone` → `false`), `allowVerticalPair` (если смешанная вертикальность/тип и `!rule.allowVerticalPair` → `false`), и возвращаем `true` (Y-ось уже проверена в п.2; для горизонтальных пар — все 4 направления уже отфильтрованы п.1).
4. Нет матча → legacy `ConnectorMatcher.compatible(a, b)`.
> Примечание: п.4 гарантирует, что при пустых правилах результат бит-в-бит равен `compatible`; в hot-path можно проверять `ruleSet.isEmpty()` один раз и идти по старой ветке (без аллокаций).

### 6.2 Селектор
- `matches(selector, socket, roleOrNull)`:
  - `ANY` → `true`;
  - `ANY_EXCEPT` → `!matchesAnyOf(exclusions, socket)` (исключение — объединение по измерениям: если метка сокета в `labels`, или тип в `types`, или зона в `zones` → исключён);
  - `SPECIFIC` → `(labels.isEmpty() || labels.contains(lower(label))) && (types.isEmpty() || types.contains(lower(type))) && (zones.isEmpty() || zones.contains(lower(zone)))`.
  - `role`-фильтр правила: если `sourceRole`/`targetRole` задан — `tpl.role()` соответствующего шаблона обязан совпасть (для сокета-источника — это шаблон узла, для цели — шаблон кандидата; в `findLoopPair`/`corridorBridges` роли известны через `nodeTpls`). Если роль неизвестна (например, чистая проверка сокетов в диагностике) — правило с фильтром ролей не срабатывает (консервативно) или сравнивается по `role`-параметру, см. скелет.
- Нормализация: `label`/`type`/`zone` → trim + lowercase; в `SocketRuleSet` наборы — `LinkedHashSet`/`Set` (порядок не влияет на результат, влияет только на устойчивость сериализации).

### 6.3 Симметрия
Матрица `compatible(a,b)` симметрична по дизайну; правило может быть направленным («A можно в B, но B в A — нет» — по желанию). Чтобы избежать сюрпризов, по умолчанию правило симметрично: движок проверяет обе ориентации (см. 6.1 п.3); при необходимости направленного правила — опциональный флаг `directed=true` (по умолчанию false). В ТЗ это открытый вопрос §11 Q4.

### 6.4 Примеры выражений в правилах
| Сценарий | Правило |
|---|---|
| Коридоры соединяются по A | `source=tag:a target=tag:a action=ALLOW [sourceRole=corridor targetRole=corridor]` |
| Вентшахта ↔ комната по B | `source=tag:b target=ANY action=ALLOW sourceRole=shaft targetRole=room allowVerticalPair=true` (или `target=tag:room_door` / `target=zone:zone_a`) |
| Вентшахта ↔ вентшахта по B | `source=tag:b target=tag:b action=ALLOW sourceRole=shaft targetRole=shaft allowVerticalPair=true` |
| Запрет всего, кроме A и B | `source=ANY target=any_except:[a,b] action=DENY` |
| Кросс-зоновый мост (аналог airlock) | `source=tag:air target=tag:air action=ALLOW crossZone=true` |
| Направленное «из A только в B» | `source=tag:a target=tag:b action=ALLOW directed=true` |

### 6.5 RNG и legacy
- `SocketRuleSet.EMPTY` → `Ctx.ruleSet == null` → во всех точках используется старое ветвление без дополнительных вызовов/пересортировок. `findPlacement` shuffle/порядок `connOrder` не меняется (совместимые коннекторы те же). `pickTemplate` — фильтр кандидатов находится там же (L945–954), до розыгрыша; при пустых правилах состав кандидатов идентичен → RNG-потребление идентично → планы байт-в-байт.
- При непустых правилах состав кандидатов может меняться — это ожидаемо и детерминировано.
- `connectorSignature` (диагностика вариантов): `type@zone:dir` + `#label` только если метка непустая (иначе прежняя строка).

---

## 7. Этапы реализации (после утверждения ТЗ)

- **13.9a — backend-ядро (v0.1.58):** `label` в `Connector`/`TemplateConnector` (+NBT/`fromAnchor`/`copy`/`sanitized`), `SocketSelector`/`SocketRule`/`SocketRuleSet` (+parse/serialize/validate/caps), `SocketRuleEngine`, перегрузки `ConnectorMatcher`, проводка в `MapPlanner` (все точки §2), `MapProject` persistence, `TemplateLibrary.IndexEntry.socketLabels`, `connectorSignature`; `StructureNetwork` 3 и `MapgenNetwork` 7 **или** разнести: 13.9a — только `label`+persistence+движок без сети (тестируется headless), 13.9b — сеть (protocol bump), команды, GUI. Рекомендуется **a = модель+движок+планировщик+persistence+тесты (без wire)**, **b = wire+команды+GUI+lang**.
- **13.9b — wire/команды/GUI (v0.1.58 или 0.1.59):** `Connector.toBuf/fromBuf` + protocol `structure` 3; `S2COpenMapgenGenerationPacket` + `C2SMapgenGenerationPacket` actions + protocol `mapgen` 7; `/fm mapgen rule ...`, `/fm anchor ... connector label`; `AnchorEditorScreen` поле метки + summary; `MapgenGenerationScreen` вкладка/под-вью правил; `MapgenLibraryScreen` отображение меток; lang-ключи; тесты G10/round-trip/декодирования и headless-сценарии.
- **13.9c (опционально) — расширения:** диагностика `rules` в `encodeDiagnostics`, `template info` с метками, подсказки/автодополнение selector-полей, шаблоны правил в GUI.

Каждый этап = отдельный патч с `build resumeTest` + все 10 наборов + verify + `forge-reviewer` CLEAN; `VERSIONING.md`/`PHASE_STATE.md` обновляются после реализации (как в 13.1–13.8).

---

## 8. Риски и mitigations

| Риск | Mitigation |
|---|---|
| Сломать legacy-байт-идентичность (G1/L1 pinned hashes) | `EMPTY`-ветка = старый код; тест до/после; отдельный тест «пустые правила == v0.1.57»; не менять порядок перебора/RNG |
| `TemplateConnector` record: новый компонент ломает ~50 вызовов в тестах | добавить компонент `label` с каноническим компакт-конструктором и overload-конструктором без `label` (8-арг делегат в `""`) — тесты и `fromAnchor` не придётся массово править; либо обновить все вызовы (см. §11 Q2) |
| `Connector.toBuf/fromBuf` меняют wire anchor-editor | protocol `structure` 2→3; обновить оба пакета и `Metadata` только через общий кодек; проверить, что нет ручных копий полей |
| `S2C` превышает лимиты/ломает decode | `wireBound(MAX_SOCKET_RULES)`, строгий decode с `DecoderException` на превышение; тест round-trip в `MapgenGenerationTest` (G10-стиль) |
| Правила случайно открывают вертикаль/кросс-зону | флаги `allowVerticalPair`/`crossZone` по умолчанию false; Y-ось направлений не отменяется; airlock-поведение сохраняется |
| «Вентшахты вместе с комнатами» конфликтуют с ролью `SHAFT` (вертикальная, не growable?) | проверить `TemplateRole.SHAFT.isGrowable()` (true в текущем коде) и что `variantEligible` не блокирует; вентшахта как `SHAFT`/`CORRIDOR` с меткой B и весом — без новых ролей; при необходимости — опция роли-ветки (не в этом ТЗ) |
| Путаница «индекс vs тег» | одна строка `label`; индекс — соглашение (`A`/`B`/`1`); GUI/команды показывают одинаково; документация фиксирует синонимы |
| Производительность O(R) на каждую пару | предкомпилированные lowercase-наборы в `SocketRuleSet`; ранний выход при `isEmpty()`; горячий фильтр — без аллокаций |
| GUI не влезает в 620px (8→9 вкладок) | под-вью «Сокеты» внутри вкладки «Зоны» по образцу `zoneAllowView` (см. скелет) или уменьшение подписи таба; решить при реализации 13.9b |
| Забытые точки планировщика (`connectLandmarks`, `loops`, bridges) | чек-лист всех 14 вызовов из §2 + тесты на loop/bridge/landmark с правилами |
| Битые правила в старых/ручных NBT | absent-safe загрузка, cap-обрезка, лог и пропуск невалидных правил (как fail-safe зон) |

---

## 9. Критерии приёмки / тесты (по этапам)

- **13.9a:** (1) `label` round-trip: `Connector.toTag/fromTag` (пустая метка не пишется), `TemplateConnector` (`fromAnchor`/`toTag`/`fromTag`), `MapgenCapture` (оба пути), `transformMetadata`; (2) `SocketRuleSet` parse/serialize/validate/caps (≤128, длина ≤32, пустой selector невалиден, дубли id, битые строки); (3) движок: таблица «ANY/SPECIFIC/ANY_EXCEPT/TAG × ALLOW/DENY × priority × crossZone × allowVerticalPair × симметрия/направленность»; (4) legacy: `EMPTY` → G1/L1 pinned hashes неизменны, планы байт-в-байт; (5) сценарии пользователя: «коридоры по A» (коридор↔коридор по A соединяются, по другим меткам — нет/по матрице), «вентшахты по B» (вентшахта↔комната и вентшахта↔вентшахта по B подключаются, генерируются вместе с комнатами по роли/весу), `ANY_EXCEPT` запрет; (6) все 10 существующих наборов зелёные; (7) новый `MapgenSocketTest` зарегистрирован в `build.gradle` и в `check.dependsOn` (11-й набор); (8) dedicated-server safe (компиляция без клиентских импортов в общих классах).
- **13.9b:** (9) wire round-trip `Connector.toBuf/fromBuf` с меткой (пустая и заполненная), protocol `structure` 3; (10) `S2COpenMapgenGenerationPacket` round-trip `socketRules` (0, 1, 128, >128 усечение `wireBound`), decode reject на >cap/невалидный action; (11) `C2SMapgenGenerationPacket` новые actions: decode-границы, cooldown, Creative-гейт, невалидный selector отклоняется сервером, `mapgen` 7; (12) команды `/fm mapgen rule list/add/remove/clear/test`, `/fm anchor connector label` (OP2, из командного блока), вывод `template info`/`anchor info` с метками; (13) GUI: `AnchorEditorScreen` сохраняет метку через `C2SAnchorEditPacket`; `MapgenGenerationScreen` вкладка/под-вью добавляет/удаляет правило (armed confirm), `MapgenLibraryScreen` показывает метки; lang-parity 1500+N/1500+N (CRLF, без BOM); (14) `forge-reviewer` CLEAN.
- **Общий:** `gradlew build resumeTest` зелёный, все 11 наборов PASS, lang parity, 0 JOML `*fc`, dedicated-server safe, `forge-reviewer` CLEAN, `VERSIONING.md` строка 0.1.58 (после реализации), `PHASE_STATE.md` строка 13.9.

---

## 10. Открытые вопросы к пользователю (до реализации)

1. **Номер стадии:** `13.9` (в фазе 13, рекомендуется) или `14`?
2. **Модель метки:** одна строка `label` (индекс = короткая метка, тег = свободная) — подтверждаете? Нужно ли отдельное числовое поле-индекс в дополнение к строковому тегу, или достаточно строки?
3. **Форма правил:** описанная (`source → target`, `ALLOW/DENY`, `priority`, `crossZone`, `allowVerticalPair`, role-фильтры) — достаточно? Нужны ли `OR`/группировки правил (несколько source/target в одном правиле) или достаточно нескольких правил?
4. **Направленность:** правило по умолчанию симметрично (движок проверяет обе ориентации) или строго направленное «источник→цель» без симметрии? (В ТЗ заложен флаг `directed`, дефолт false.)
5. **Приоритет над матрицей:** правило `ALLOW` может разрешить то, что матрица запрещает (например, горизонтальный сокет комнаты ↔ вертикальный сокет вентшахты при `allowVerticalPair=true` и Y-оси направления) — подтверждаете? Или `ALLOW` только расширяет в пределах зоны/типа?
6. **Где живут правила:** только per-map (`MapProject`, рекомендуется — как whitelist/веса/квоты) или ещё и на уровне библиотеки/шаблона (портативно с шаблоном)?
7. **«Вентшахты вместе с комнатами»:** реализовать это правилами + роль/вес/квота/вариант-группа существующих механизмов (без новой роли) — или нужна новая роль (`VENT`/`SERVICE`) в `TemplateRole`?
8. **Airlock from/to:** закрывать ли в 13.9 старый пробел ТЗ (airlock-переход с парой `from/to`-зон) через эти же правила (правило `tag:air → tag:air crossZone=true`), или оставить отдельной задачей?
9. **Протоколы:** `mapgen` 6→7 и `structure` 2→3 (клиент+сервер вместе, `displayTest=MATCH_VERSION`) — ок?
10. **GUI:** новая вкладка «Сокеты» в `MapgenGenerationScreen` (9-я; проверить ширину 620px) или под-вью внутри «Зон» (как `zoneAllowView`)? И где редактировать метку: только в `AnchorEditorScreen` (перед захватом) или ещё и в `MapgenLibraryScreen` для уже захваченных шаблонов (потребует C2S-действия библиотеки)?

---

## 11. Источники (файлы/строки)

- `src/main/java/com/physmod/mapgen/gen/ConnectorMatcher.java:9-27` (правила), `:30-42` (`KNOWN_TYPES`), `:59-82` (`compatible`), `:85-98` (`canDock`), `:100-130` (предикаты), `:132-144` (`matrixMatch`).
- `src/main/java/com/physmod/mapgen/gen/MapPlanner.java:398,404,426` (диагностика), `:843-868` (`grow`), `:883-914` (`pickTemplate`), `:922-976` (`candidateWeight`, фильтр `compatible` L945–954), `:1006-1040` (`pickVariant`), `:1053-1108` (`findPlacement`, `isVerticalType` L1055, `compatible` L1059, `canDock` L1077), `:1126-1228` (`connectLandmarks`), `:1269-1319` (`addLoops`/`findLoopPair`), `:1325-1367` (`corridorBridges`), `:1387-1568` (`placeStraightCorridor`, far-dock `canDock` L1441), `:1723-1733` (`variantEligible`), `:1783-1790` (`connectorSignature`).
- `src/main/java/com/physmod/structure/StructureAnchorBlockEntity.java:73` (`MAX_CONNECTORS`), `:77-78` (`MAX_CONNECTOR_OFFSET`, `MAX_NAME_LEN`), `:89-188` (`Connector`: поля, `copy`, `sanitized`, `toTag/fromTag`, `toBuf/fromBuf`), `:1165-1240` (мутаторы/`applyEditorSnapshot`), `:1296-1316` (`writeVisualData`), `:1346-1483` (`saveAdditional/load`), `:531-562` (`transformMetadata`).
- `src/main/java/com/physmod/mapgen/model/TemplateConnector.java:27-51` (record+компакт), `:57-80` (`toTag/fromTag`), `:83-89` (`fromAnchor`).
- `src/main/java/com/physmod/mapgen/model/MapTemplate.java:38-45` (caps), `:54` (`connectors`), `:222-228` (`addConnector`), `:408-509` (`toTag/fromTag`), `:66-73` (`variantGroup` как образец omit-when-empty).
- `src/main/java/com/physmod/mapgen/data/MapProject.java:38-53` (caps), `:77-116` (коллекции правил), `:760-916` (`toTag`), `:918-1112` (`fromTag`).
- `src/main/java/com/physmod/mapgen/data/TemplateLibrary.java:49-93` (`IndexEntry`), `:95-116` (`toTag`).
- `src/main/java/com/physmod/mapgen/network/MapgenNetwork.java:35-36` (`mapgen` 6), `:111-129` (`tryUse`).
- `src/main/java/com/physmod/mapgen/network/C2SMapgenGenerationPacket.java:42-125` (record/actions/decode), `S2COpenMapgenGenerationPacket.java:46-120` (19 компонентов/`wireBound`).
- `src/main/java/com/physmod/structure/network/StructureNetwork.java:29` (`structure` 2); `C2SAnchorEditPacket.java:35-80`, `S2COpenAnchorEditorPacket.java:37-91` (используют `Connector.toBuf/fromBuf`).
- `src/main/java/com/physmod/structure/client/AnchorEditorScreen.java:270-333` (детальная строка), `:959-969` (`connectorSummary`); `MapgenGenerationScreen.java:72-80` (8 вкладок), `:283-323` (геометрия); `MapgenLibraryScreen.java:244-319` (Edit overlay).
- `src/main/java/com/physmod/mapgen/command/MapgenCommands.java:402-465` (subcommands), `:996-1005` (`template info`); `src/main/java/com/physmod/structure/StructureCommands.java:64-80` (`connector add`), `:141-188`.
- Тесты: `src/test/java/com/physmod/mapgen/gen/MapgenGenerationTest.java:94-96,125` (G1 pinned hashes), `:936+` (G10); `MapgenLayoutTest.java:64-66,90-136` (L1); `build.gradle:282-355` (10 headless suites + `check.dependsOn`).

---

> **Следующий шаг:** ревью ТЗ и ответы на вопросы §10 → реализация 13.9a (backend-ядро + `MapgenSocketTest` + legacy-инвариант) → 13.9b (wire/команды/GUI/lang) → запись 0.1.58 в `VERSIONING.md`/`PHASE_STATE.md` и коммит в GitHub.
