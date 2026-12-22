# Механика HANDLE (блок-ручка) — спецификация и маппинг на VS2

> Статус: **реализовано (Фаза 2) + БАГ 7 ИСПРАВЛЕН (2026-11-30) + аудит-фиксы W1/S1/S3/S5/S7 (2026-11-30) + H6/H7 ИСПРАВЛЕНЫ + статичные ручки (2026-11-30, раунд 2) + аудит раунда 2 W1/W2: SERVER-конфиг (2026-11-30) + РАУНД 3 (2026-12-01): анимация forced-idle, знак скролла, силы 7000/0.2 + РАУНД 4 (2026-12-01): сила В ТОЧКУ ХВАТА через SPI + AXIS-ФИКС (2026-12-02): pos = BODY-оси на ОБЕИХ версиях, 2.3 body-offset — ретро-фикс момента)** — непрерывные PD-силы вместо точечных импульсов, два режима оригинала, swing-фикс, hold-RMB (отпускание ПКМ завершает хват), maxForce 120→2500→20000→**7000**, stiffness 240→1000, хват/подтягивание к ручкам на СТАТИЧНЫХ блоках; self-TTL пружин + fallback-detach, configurable drop-slack; gameplay-tuning в синкаемом runtime-editable SERVER-конфиге. См. разделы «Багфикс 7», «Аудит-фиксы», «Багфиксы H6/H7 + статичные ручки», «Аудит раунда 2 — W1/W2 (конфиг)», «Багфиксы раунда 3», «Багфиксы раунда 4» и «Ретро-фикс осей на VS 2.3» ниже и журнал docs/PHASE_STATE.md.
> Движок оригинала: **Sable (Rapier3D / Rust JNI)**, НЕ Valkyrien Skies. Перенос = маппинг концепций, не копирование вызовов.
> Лицензия оригинала: **код MIT**, **ассеты ALL RIGHTS RESERVED**. **Решение пользователя:** базовые модели Aeronautics используются в приватной технической сборке (мод не распространяется); перед распространением заменить/получить разрешение. Референс-пути ассетов — в конце.

## ⚠️ Лицензия на ассеты
`LICENSE.md` Simulated-Project: код — MIT, **`assets/` (модели И текстуры) — All Rights Reserved**. **Решение пользователя:** базовые модели/текстуры Handle используются в **приватной технической сборке** (мод не распространяется и нигде не используется) — допустимо как внутренний placeholder. **Перед любым распространением/публичным использованием заменить на оригинальные модели или получить разрешение команды.** Пути к ассетам приведены в конце.

## Варианты и свойства блока
- 18 блоков: `iron_handle`, `copper_handle` + 16 dye (`<color>_handle`). Рецепты: iron nugget + andesite alloy; copper = iron handle + copper nugget; dyed = iron handle + dye; undye → iron.
- Свойства: stone base, `SoundType.COPPER`, `noOcclusion`, `forceSolidOn`; comparator = 15 пока игрок держит.
- **Масса = 1.0** — это *дефолт* Sable `PhysicsBlockPropertyTypes.MASS`, не явная регистрация handle. В VS2 задаём через `data/frontmine/vs_mass/*.json` (`mass: 1.0`).
- Размещение: `canSurvive` требует соседа с непустой collision shape на стороне `FACING.getOpposite()`; ломается при удалении опоры. Работает и в статичном мире, и внутри физ. объекта (sub-level ≈ VS2 ship; **не** `AbstractContraptionEntity`).
- Точка хвата `getGrabCenter()` = центр блока − (0.5 − 5/16)·facingNormal (3/16 внутрь от центра к mounting face).

## Режимы взаимодействия (фактический код `main`, НЕ дословно из брифа)
Вход: `useItemOn` при пустой руке (или Extendo Grip; wrench проходит) → клиентский `startHold`. `desiredRange = min(dist(eye→grabCenter), MAX_HANDLE_RANGE=5.0, BLOCK_INTERACTION_RANGE)`; **режим выбирается при захвате: `movingSubLevel = player.isShiftKeyDown()`** (для статичных ручек режим всегда 1 — см. раздел H6/H7). Пока держит: forced arm swing, elytra stop. **Отпускание (H6): hold активен ТОЛЬКО пока ПКМ зажат (keyUse.isDown каждый client tick); отпускание ПКМ → stop; альтернативно — attack-клавиша.**

### Режим 1 (без Shift) — «игрок относительно ручки»
> **Решение (БАГ 7, 2026-11-30, директива пользователя):** Режим 1 = **клиентское velocity-steering КАК В ОРИГИНАЛЕ `main`**, серверную силу к кораблю НЕ прилагать. Прежнее решение Фазы 2 («физическая связь игрок↔ручка ~2.2 блока через физдвижок») **отменено** баг-репортом: точечные импульсы не удерживали, а оригинал тянет игрока клиентски каждый тик. Реализовано в `ClientHandleHandler.steerMode1`. Ниже — формулы оригинала (теперь это наша реализация).
- **В текущем `main` это клиентское velocity-steering, а НЕ физический joint.** Формула оригинала:
  `goalEyePos = grabTarget + look * (-(desiredRange*0.4) - max(-look.y,0))`;
  `diff = clampLength(goalEyePos - eyePos, 2.0)`;
  `player.setDeltaMovement(deltaMovement*0.25 + diff*0.3)`; `resetFallDistance()`.
  **FrontMine раунд 3:** error gain снижен **0.3 → 0.2** (`STEER_ERROR_FACTOR`) — подтягивание себя намеренно медленнее/дольше оригинала; остальные коэффициенты без изменений.
- Скролл и W/S (±0.5) меняют `desiredRange`, clamp `[1, min(BLOCK_INTERACTION_RANGE,5.0)]`; эффективный offset = `desiredRange*0.4` → **0.4–2.0 блока**. **Знак скролла инвертирован в раунде 3** (см. «Багфиксы раунда 3»): скролл ВВЕРХ теперь УВЕЛИЧИВАЕТ дистанцию, ВНИЗ — уменьшает (подтягивает); W/S как в оригинале (W ближе, S дальше).
- Сервер **не создаёт joint** в этом режиме; отпускание просто прекращает steering (явной передачи скорости ручки в `main` нет).
- ⚠️ Описание брифа «~2.2-блочный spring joint игрок↔ручка» **не найдено в `main`** — вероятно, относится к более старому релизу. Уточнить целевой релиз, если нужен паритет.

### Режим 2 (Shift) — «конструкция относительно игрока» (серверный constraint)
- `HandleBlockEntity.HandleConstraint.physicsTick` (каждый физ. substep; joint удаляется и пересоздаётся каждый тик):
  - `CONSTRAINT_STIFFNESS = 240.0`, `CONSTRAINT_DAMPING = 30.0`.
  - `goal = eyePosition + look * max(2.0, scrollDistance)`; `validRange = BLOCK_INTERACTION_RANGE + 2.0` (drop если дальше).
  - `pipeline.addConstraint(null /*world*/, subLevel, FreeConstraintConfiguration(goal, grabCenter, new Quaterniond()))`.
  - Линейные оси: `setMotor(axis, 0.0, 240, 30, true, maxForce)`; угловые: `setMotor(axis, 0.0, 0.0, 4.5, true, maxForce)`.
  - **`maxForce` = config `handleMaxForce`, default 120.0** — лимит для тяжёлых тел (тяжёлый sub-level просто не поднимется; явного «fallback climb mode» в коде нет, кроме существования Режима 1).
  - Скролл clamp **≤ 2.5**, floor дистанции **2.0** → удержание 2.0–2.5 блока.
- Гейты: constraint только пока `onGround() || isInWater() || flying || onClimbable()`, и **не стоя на том же sub-level** (`getTrackingSubLevel(player) != subLevel`). Без joint — `resetFallDistance()`.
- Cleanup: `checkPlayers()` каждый тик убирает мёртвых/пропавших; `remove()` снимает все joints.

## Маппинг Sable → Valkyrien Skies 2 (1.20.1 Forge) — РЕАЛИЗОВАНО (баг 7)
| Sable / Simulated | FrontMine реализация (единая для VS2 2.4.x и 2.3.x) |
|---|---|
| sub-level + `BlockEntitySubLevelActor.sable$physicsTick` | существующий attachment-путь: 2.4 `PhysObjectAttachment` (`ShipPhysicsListener.physTick`), 2.3 persisted `PhysObjectCore` + `ShipForcesInducer` proxy → общий `PhysObjectCore.tick()` @60Hz |
| `FreeConstraintConfiguration` + PD `setMotor(axis,target,P,D,hasMax,maxForce)` каждый сабстеп | **непрерывная PD-пружина в `PhysObjectCore.applyHandleSprings` КАЖДЫЙ физ-тик**: `F=k·(goal−pointWorld)−c·vPoint`, `vPoint=v+ω×r`, clamp `handleMaxForce`, применение **в точку хвата через SPI `VsCompat.applyWorldForceAtGrab(F, anchorLocal)`** (2.4 → `PhysShip.applyWorldForceToModelPos(F, anchorLocal)`, 2.3 → `applyInvariantForceToPos(F, anchorLocal − positionInShip)`; **pos = BODY-оси на ОБЕИХ версиях** — axis-фикс 2026-12-02, round-4 claim «2.3 world / 2.4 body» опровергнут, см. «Ретро-фикс осей на VS 2.3»). БЕЗ joint'ов |
| угловой мотор D=4.5 | момент `−angularDamping·I_world·ω` (один раз на корабль пока ≥1 пружина активна), clamp maxForce, `applyInvariantTorque` |
| Режим 1 client velocity steering | клиентский steering каждый client tick (`ClientHandleHandler.steerMode1`) + серверные гейты/TTL; серверной силы к кораблю НЕТ |
| `handleMaxForce=120` лимит | `PhysModServerConfig [handle] maxForce` (SERVER-конфиг, runtime-editable), **default 7000 N** (баг 7: 120 N не поднимали multi-block → 2500; H7: 2500 всё ещё слабо → 20000; раунд 3: 20000 слишком резко → **7000**, ~714 кг), configurable 1..1e6 |
| масса блока 1.0 | `data/frontmine/vs_mass` JSON |

### Архитектура (фактическая)
`com.physmod.content.handle`: `HandleBlock` (FACING + AXIS_ALONG_FIRST, 18 вариантов), `HandleBlockEntity` (stateless, grab-точки);
`com.physmod.physics.handle`: `HandleHoldController` (серверный, per-player TTL-map 20 тиков; публикует goal в пружину корабля @20Hz);
`com.physmod.physics`: `PhysObjectCore.handleSprings` (эфемерный реестр UUID→{anchorLocal, volatile goalWorld}, `@JsonIgnore transient`; физ-поток применяет силу @60Hz);
`com.physmod.client.handle`: `ClientHandleHandler` (steering Режима 1, scroll/W-S, swing-фикс, перехват attack);
`com.physmod.network`: `C2SHandleStartPacket(pos, mode2, desiredRange)`, `C2SHandleStopPacket`, `C2SHandleScrollPacket(pos, desiredRange)` (keepalive), `S2CHandleHoldersPacket` (delta-список держащих, TTL 20).

## Багфикс 7 (2026-11-30) — непрерывные силы + режимы + swing + сила
**Корневая причина (подтверждена первоисточником):** старый Handle применял ТОЧЕЧНЫЕ импульсы `applyWorldImpulseToModelPos(F·dt)` @20Hz — толчок без удержания. Оригинальный `HandleConstraint.physicsTick` пересоздаёт constraint КАЖДЫЙ физ-сабстеп с PD-моторами (P=240, D=30, angular D=4.5, maxForce). VS2 не имеет impulse-методов; непрерывность = сила КАЖДЫЙ physTick через attachment (FIX_PLAN Вариант A).
**Что изменено:**
1. `PhysObjectCore`: реестр непрерывных пружин + `applyHandleSprings` в `tick()` (60Hz физ-поток, оба runtime 2.3/2.4, ZERO compat-изменений). D-термин использует скорость ТОЧКИ `v+ω×r` (угловая стабильность). Goal volatile-публикуется сервером @20Hz; пружины transient (не сериализуются, умирают с кораблём).
2. `HandleHoldController`: Режим 2 — только goal `eye+look·max(holdFloor, desiredRange)` + гейты; Режим 1 — серверной силы НЕТ (клиентский steering). Гейт `dist(goal,grab)≤(reach+dropDistanceSlack)²` (S1: slack configurable, default 4, оригинал хардкод 2); soft-гейты (stance/same-ship) снимают пружину, hold persists; detach на всех путях релиза (+ W1 fallback-скан измерений). Передача скорости ручки при релизе убрана (в оригинале `main` её нет).
3. `ClientHandleHandler`: Режим 1 steering `setDeltaMovement(old·0.25+clamp(diff,2.0)·0.3)` (раунд 3: gain 0.3→**0.2**), `goalEye=grab+look·(−(desiredRange·0.4)−max(−look.y,0))`, resetFallDistance; desiredRange при захвате = дистанция хвата clamp [1,min(maxRange,reach)].
4. **Swing-фикс (5 приёмов оригинала):** (а) заморозка `swingTime=0; swinging=true; swingingArm=MAIN_HAND` каждый client tick — старый код только ставил `swinging=true`, ваниль циклила swingTime 0→8 → бесконечная анимация удара; (б) одноразовый `swing()` при захвате + `keyAttack.setDown(false)` + дренаж `consumeClick()` (в 1.20.1 НЕТ instance `KeyMapping.release()` — сверено javap); (в) `InputEvent.InteractionKeyMappingTriggered.isAttack()` → cancel + release (consume, чтобы не бил/не ломал); (г) useCooldown 4 тика после релиза; (д) remote holders — статичная поза (та же заморозка).
5. **Сила подъёма:** `handle.maxForce` default **120 → 2500 N** (~250 кг при g≈10). Лёгкие структуры далеко ниже clamp (подъём не обрезается); тяжёлые провисают `sag=m·g/k` (при k=240: 100 кг → ~4 блока), но тянутся. stiffness/damping/angularDamping configurable (дефолты оригинала 240/30/4.5).
**Открыто:** живой тюнинг k/c/maxForce под тяжёлые конструкции; на VS 2.3 D-термин использует game-stage snapshot скорости (≤50ms stale — как существующий generic damping).

### Сетевая синхронизация
C→S: желаемая дистанция / отпускание / BlockPos (валидация: пустая рука, дистанция ≤ reach, чанк загружен, игрок не на том же ship). S→C: список держащих игроков (для рендера чужого хвата). Режим 2 — серверный constraint; Режим 1 — клиентский steering с серверной проверкой.

## Аудит-фиксы forge-reviewer (2026-11-30): W1/S1/S3/S5/S7
> Точечные правки по аудиту бага 7 (**Blocker нет**). Rope/PUNCH/compat-ядро (VsCompat/VsCompat24/VsCompat23/Vs23Handles) НЕ тронуты; сеть handle сохранена; статусы фаз не менялись. Сборка `gradlew clean build` ✅.

### W1 — ghost-пружина при промахе detach + self-TTL (обязательно)
Две независимые защиты от «вечной» силы ≤2500 N к замороженному goal:
1. **Self-TTL пружины** — `PhysObjectCore.HandleSpring.lastPublishNanos` (`volatile long`): сервер обновляет метку в `putHandleSpring` каждый goal-тик (20 Hz); физ-поток в `applyHandleSprings` удаляет пружину, если `System.nanoTime() − lastPublishNanos > 500 ms` (= 10 пропущенных goal-тиков = мёртвый hold). `System.nanoTime` — чистые часы, НЕ MC-состояние → допустимо на физ-потоке. Удаление через `ConcurrentHashMap.values().iterator().remove()`; конкурентная повторная публикация сервером просто пересоздаёт пружину следующим тиком (benign, self-healing — hold жив, пока сервер публикует каждые 50 ms). Метка сеется в конструкторе (нет zero-окна между `putIfAbsent` и первой публикацией). Угловой damping-торк теперь применяется только пока остаётся ≥1 живая пружина.
2. **Fallback `detachSpring`** (`HandleHoldController`): при промахе lookup в `hold.dimension` (уровень выгружен / корабль телепортирован в другое измерение пока держат / 2.3 reflection-промах) сканируются `server.getAllLevels()` по `shipId`. Id корабля глобально уникален → ложных совпадений нет. Пружина снимается ВСЕГДА, а не no-op (раньше промах → ghost-сила навсегда). Self-TTL (п.1) — вторая линия обороны, если и fallback не нашёл корабль.

### S1 — потолок подъёма и тюнинг (важно для цели «поднимать multi-block»)
Практический потолок подъёма ограничен **drop-гейтом**, а не только `maxForce`:
- PD-пружина провисает под весом: `sag = m·g / k` (k = `handle.stiffness`, g ≈ 9.81).
- Hold сбрасывается, когда `dist(goal, grab) > (reach + slack)²`. Равновесный провис должен укладываться в гейт: `m·g/k ≤ reach + slack`.
- **Два потолка:** drop-гейт `m ≤ (reach + slack)·k / g` и силовой `m ≤ maxForce / g`. Практический = **минимум** из двух.
- Оригинал: slack захардкожен **2** → при reach 4.5, k 240: `m ≤ 6.5·240/9.81 ≈ 159 кг`. 250 кг провисают ~10.2 блока > 6.5 → **drop ДО равновесия**, хотя силы хватает (250·9.81 ≈ 2452 N < 2500 N; силовой потолок ~255 кг).
- **Фикс:** `handle.dropDistanceSlack` — configurable (range **0..16**, default **поднят 2 → 4**). Гейт `dist ≤ (reach + slack)²`. При slack 4: `m ≤ 8.5·240/9.81 ≈ 208 кг`. Гейт-значения живут в **SERVER-конфиге** (`frontmine-server.toml`, W1 раунда 2): Forge синкает SERVER server→client при подключении + FrontMine re-sync при runtime-правке файла → клиентский (`ClientHandleHandler`) и серверный (`HandleHoldController.tick`) гейты совпадают. (Прежний claim «COMMON синкается» был ложен: COMMON НЕ синкается, каждая сторона читает свой файл.)
- **Тюнинг-рычаги для тяжёлых структур:** поднимать `dropDistanceSlack` (больше допустимый провис) **И/ИЛИ** `stiffness` k (меньше провис `sag=m·g/k`), и `maxForce` (силовой потолок). Пример: 250 кг при k 240 требуют `reach+slack ≥ 10.2` → slack ≥ ~6 (reach 4.5), либо k ↑ (например k 480 → sag 5.1 блока ≤ 8.5 при slack 4).
- ⚠️ **Угловой момент — паритет Sable, знать при тюнинге:** damping-торк `−angularDamping·I_world·ω` клампится тем же `handle.maxForce`, интерпретируемым как **N·m** (в Sable угловой мотор `setMotor(axis, 0, 0, 4.5, true, maxForce)` делит лимит `maxForce` с линейным). Подъём `maxForce` поднимает И линейную силу подъёма (N), И кламп углового торка (N·m).

### S3 — остаточный swing после релиза
`freezeSwing` оставляет `swinging=true`; без сброса ваниль доигрывает `swingTime` 0→8 («призрачный удар» после релиза). Фикс: `unfreezeSwing` (`swinging=false; swingTime=0`) на всех путях релиза — `sendStop` (локальный игрок), S2C-inactive для локального игрока и для remote holder (prune `REMOTE_HOLDS`). Remote-сущность, ушедшая из tracking, уже null → сбрасывать нечего.

### S5 — устаревший javadoc `C2SHandleStopPacket`
Убран claim «Mode 1 releases transfer the grab point's velocity» — передача скорости при релизе **УДАЛЕНА** в редизайне бага 7 (в оригинале `main` её нет). Комментарий приведён к факту: сервер снимает mode 2 пружину и hold; Режим 1 просто прекращает клиентский steering; скорость не передаётся.

### S7 — scroll перехватывался при открытом Screen
`onMouseScroll`: guard `Minecraft.getInstance().screen == null` — открытый GUI получает свой scroll (списки и т.п.), хотбар/дистанция не перехватываются и событие не cancel'ится. Опционально: mode 1 steering (`steerMode1`) также паузится при открытом Screen (release-чеки, keepalive, W/S и замороженная поза продолжают работать → hold живёт и реконсилируется).

### S2 (опционально) — hoist `getShipToWorld()`
Вынесен из цикла пружин в `applyHandleSprings` (один вызов на физ-тик вместо вызова на каждую пружину; `final var shipToWorld = transform.getShipToWorld()`).

## Багфиксы H6/H7 + статичные ручки (2026-11-30, раунд 2)
> Источник: баг-репорт пользователя (раунд 2) + доп. требования (анимация хвата, статичные ручки). Правки только HANDLE; Rope/PUNCH/compat-ядро НЕ тронуты (P4/P5 делались отдельным пакетом в том же раунде). Статусы фаз не менялись.

### H6 — режим ручки ЗАЛИПАЛ после ПКМ (toggle → HOLD-RMB)
- **Корневая причина:** хват стартовал по `RightClickBlock`, но отпускание ПКМ ничего не завершало — выход был только по attack-клавише/гейтам/TTL. Режим (и замороженная поза хвата, см. ниже) залипал навсегда.
- **Фикс (как оригинал Sable `onUse GLFW_RELEASE → release`):** в `ClientHandleHandler.tickLocalHold` каждый client tick проверяется `minecraft.options.keyUse.isDown()` (ремаппабельный KeyMapping, урок #265 — без хардкода кнопок). **ПКМ отпущен → `sendStop()` → C2S stop + unfreeze в тот же тик**, ОБА режима. Проверка пропускается при открытом Screen: ванильный `Minecraft.setScreen` вызывает `KeyMapping.releaseAll()` (сверено по байткоду 1.20.1), т.е. GUI сбрасывает состояния клавиш; hold переживает GUI (поведение S7), после закрытия неотжатая клавиша завершает hold.
- Attack-перехват (`InteractionKeyMappingTriggered.isAttack()` → cancel + release) и swing-фикс сохранены без изменений; `keyAttack.isDown()` остаётся альтернативным способом релиза.
- Кулдаун повторного хвата (4 тика клиента + 5 тиков сервера) сохранён — защита от спама, как в оригинале.

### Анимация хвата НЕ пропадала после релиза (следствие H6 + усиление S3)
- **Корневая причина:** пока hold залипал (H6), `freezeSwing` (`swingTime=0; swinging=true`) применялся КАЖДЫЙ тик → поза висела вечно, пока игрок не ударит снова (attack-release → `sendStop` → unfreeze). Сам `unfreezeSwing` корректен: ванильный `LivingEntity.updateSwingTime()` (вызывается из `Player.serverAiStep`, сверено javap 1.20.1) при `swinging=false` ставит `swingTime=0` и `attackAnim=0` → рука возвращается в idle за 1 тик, без «доигрывания» замороженного кадра.
- **Фикс:** H6 (релиз по отпусканию ПКМ) устраняет причину; дополнительно `unfreezeSwing` теперь гарантирован на ВСЕХ путях завершения: `sendStop` (ПКМ/attack/гейты/далеко убежал), S2C-inactive для локального игрока и remote holder, **смена мира/измерения** (раньше `localHold=null` молча — теперь `sendStop` при живом player), **отключение/нулевой player** (unfreeze при живом player). Remote-сущность, ушедшая из tracking, уже null — сбрасывать нечего; при возврате в tracking снапшот шлётся только для активных holds.
- S2C-реконсиляция: при активном entry с другим `mode2` (сервер нормализовал shift-хват статичной ручки в mode 1) клиент теперь пересоздаёт LocalHold с серверным режимом (раньше режим не обновлялся → клиентский steering и серверная пружина могли разъехаться).

### H7 — игрок с трудом двигал даже один блок (mode 2) → сила ЗНАЧИТЕЛЬНО увеличена
- Проверено по байткоду VS2 2.4.11: путь пружины (`PhysShip.applyInvariantForceToPos` → `applyWorldForceToBodyPos` → очередь → `applyQueuedForces`) и путь удара (GTPA → `PhysShip.applyWorldForceToModelPos`) — ОДИН И ТОТ ЖЕ словарь сил; отдельного wake-проблемы нет. ⚠️ Поправка раунда 4: pos-пространство этих путей на 2.4 — BODY-оси (не world, как тогда предполагалось для пружины) → сила уходила не в точку хвата; исправлено version-aware SPI, см. «Багфиксы раунда 4». Вывод об отсутствии wake-проблемы остаётся в силе. Причина — тюнинг: k=240 давал провис `sag=m·g/k` ~4 блока на 100 кг и «ватную» тягу; практический потолок подъёма ограничивал drop-гейт `(reach+slack)·k/g ≈ 208 кг`, а не maxForce.
- **Новые дефолты (configurable):** `handle.maxForce` **2500 → 20000 N** (силовой потолок ~2039 кг; тем же значением клампится угловой damping-торк, N·m — паритет Sable); `handle.stiffness` **240 → 1000 N/m** (провис ~1 блок на 100 кг, потолок drop-гейта `(4.5+4)·1000/9.81 ≈ 866 кг`, тяга заметно резче); `handle.damping` **30 → 50 N·s/m** (около-критическое демпфирование для ~1 кг: `c_crit=2·sqrt(k·m)≈63`).
- **Стабильность явной интеграции 60 Hz проверена:** D-термин устойчив пока `c·dt/m_eff < 2` → при c=50 это `m_eff > 0.42 кг`; одиночный блок/ручка 1 кг с захватом не в ЦМ даёт `m_eff ≥ ~0.8 кг` (запас 2×). Пружинный термин: `ω·dt = sqrt(k/m_eff)/60 ≈ 0.58 < 2`. Поднимать damping far above `2·m_eff·60` для самых лёгких структур НЕЛЬЗЯ (осцилляция) — задокументировано в конфиге.
- Mode 1 (подтягивание себя) НЕ тронут — формулы steering те же.

### Статичные ручки — подтягивание/карабканье к ручке на СТАТИЧНЫХ блоках (доп. требование)
- **Было:** клиент гейтил `isInShipyard` (ручка вне корабля не хваталась), сервер `startHold` отвергал `ship == null || ship.isStatic()`, `validate` требовал загруженный динамический корабль.
- **Стало:** ручка на статичных блоках мира — полноценный hold БЕЗ корабля (`Hold.staticHold`, `shipId = NO_SHIP_ID = -1`):
  - **Режим всегда 1 (тяга ИГРОКА):** двигать нечего, поэтому **shift на статичной ручке тоже подтягивает игрока** (нормализация `mode2 = shift && isInShipyard` на клиенте И `effectiveMode2 = mode2 && !staticHold` на сервере; S2C-реконсиляция режима описана выше). Документированное решение: статика + shift = подтягивание игрока, не no-op.
  - Grab-точка статичной ручки = её world-координата: `VSGameUtilsKt.toWorldCoordinates(level, pos)` возвращает точку as-is, если pos не в shipyard (сверено по байткоду 2.4.11) — `getGrabCenter`/`grabCenterWorld` уже ship-aware, изменений не потребовалось.
  - Клиентский steering (`setDeltaMovement(old·0.25 + clamp(diff,2)·0.3)`, `goalEye = grab + look·(−(desiredRange·0.4) − max(−look.y,0))`) работает независимо от корабля: **взгляд вверх на ручку выше → goal выше → игрок подтягивается вверх** (карабканье). Скролл/W-S уменьшают desiredRange → подтягивание ближе к ручке.
  - `resetFallDistance()` каждый тик (клиентский steering + серверный tick) → урона при падении после релиза нет.
  - STANCE — мягкий гейт ТОЛЬКО для силы mode 2 (НЕ условие старта и НЕ условие релиза hold, см. «Багфикс хвата в воздухе»): висящий в воздухе игрок (не onGround) продолжает подтягиваться mode 1; серверный hold живёт (validate для статики пропускает ship-lookup), keepalive/TTL/drop-гейт (eye как reference) работают как для корабельных ручек.
  - H6 hold-RMB, swing-freeze/unfreeze, компаратор (15 пока держат), remote-поза — работают для статичных ручек идентично.
  - Если статичную ручку соберут в корабль mid-hold, grab-точка начнёт проектиться в world автоматически (toWorldCoordinates ship-aware) — hold остаётся mode 1 и продолжает тянуть игрока к движущейся ручке.
- Серверные гейты старта для статики: те же (пустая рука, чанк, блок-ручка, дистанция ≤ min(maxRange, reach)+0.5, кулдаун; **stance НЕ гейт старта** — хват в воздухе разрешён, см. «Багфикс хвата в воздухе»); гейт «не держи корабль под собой» применяется только к корабельным ручкам.

## Аудит раунда 2 — W1/W2: SERVER-конфиг (2026-11-30)
> Точечные правки по аудиту раунда 2 PUNCH/HANDLE (**Blocker нет**, 2 Warning про конфиг) + доп. требование пользователя: gameplay-tuning должен меняться ПРЯМО В РАНТАЙМЕ на сервере. Rope physics logic НЕ тронут (в rope-файлах только замена класса конфиг-чтения); статусы фаз не менялись.

### W1 — COMMON НЕ синкается → gameplay-значения перенесены в SERVER-конфиг
- **Факт (сверено по javadoc `ModConfig.Type` + байткоду fmlcore 47.4.x):** Forge `ModConfig.Type.COMMON` грузится на обеих сторонах, но **НЕ синкается** — каждая сторона читает свой `config/frontmine-common.toml`. Синкается server→client только `SERVER` (per-world `<world>/serverconfig/frontmine-server.toml`, синк при login handshake через `ConfigSync`). Прежний комментарий `ClientHandleHandler` и claim в разделе S1 выше («COMMON синкается → гейты совпадают») были ЛОЖНЫ: на выделенном сервере с обновлённым только серверным файлом старый клиентский `dropDistanceSlack/maxRange/holdFloor` ограничивал → hold релизился раньше задуманного.
- **Фикс:** ВСЕ gameplay-tuning значения перенесены в новый `PhysModServerConfig` (`ModConfig.Type.SERVER`, регистрация `ModLoadingContext.registerConfig` в `FrontMine`): секции `[physics]`, `[punch]`, `[handle]` (включая силы maxForce/stiffness/damping/angularDamping), `[rope]`, `[push]`, `[ambientPlay]`. Клиентские гейты (`ClientHandleHandler` drop-gate/grab-clamp) и серверные (`HandleHoldController`) читают одни и те же SERVER-значения → паритет на выделенном сервере. `PhysModCommonConfig` теперь содержит ТОЛЬКО инфраструктуру ambient-доставки (`[ambient]`: enabled, httpPort, publicHost/publicUrl, requiredPack, soundDir, pack limits, debounceTicks, watchEnabled, ffmpegPath, transcode*, vorbisQuality) — не синкается, потребители читают при старте.
- **Runtime-editable (доп. требование):** Forge watcher-ит каждый загруженный config-файл (NightConfig `FileWatcher`, регистрация в `ConfigFileTypeHandler.reader` — сверено javap): правка `<world>/serverconfig/frontmine-server.toml` в рантайме → `ConfigWatcher.run` → `load()` → `spec.afterReload()` → `ModConfigEvent.Reloading` → `bake()` volatile-полей → новые значения применяются БЕЗ рестарта. Getter'ы читают только baked volatile (до загрузки спеки — дефолты, совпадающие со спекой). Обработчики подписаны на Loading И Reloading с проверкой identity `event.getConfig().getSpec() == SPEC`.
- **Re-sync клиентам при runtime-правке:** Forge сам синкает SERVER-конфиги ТОЛЬКО при login (сверено javap: `ConfigSync.receiveSyncedConfig` вызывается лишь из `HandshakeHandler.handleConfigSync`). Чтобы клиентские гейты не отставали после правки файла, `PhysModServerConfig.pushToClients` на Reloading (hop на server thread через `server.execute`) шлёт байты файла всем игрокам (`S2CServerConfigSyncPacket`); клиент применяет их тем же путём Forge (`ModConfig.acceptSyncedConfig` → Reloading → bake). Защита от петли: ThreadLocal-guard `withRemoteApplyGuard` (acceptSyncedConfig сам fires Reloading; на singleplayer/LAN-хосте сервер живёт в клиентском процессе) + пропуск apply в singleplayer (общий config-инстанс — как в Forge `ConfigSync`).
- **S1 (опц., клиент):** после закрытия GUI ванильный `KeyMapping.releaseAll()` оставляет `keyUse.isDown=false` до нового нажатия — зажатая ПКМ релизила hold при закрытии GUI. Фикс `isUseKeyHeld`: raw GLFW state — mouse через `glfwGetMouseButton`, keyboard через `InputConstants.isKeyDown` (сверено javap 1.20.1: `isKeyDown` вызывает ТОЛЬКО `glfwGetKey`, мышиные кнопки не покрывает — отсюда ветвление по `InputConstants.Type.MOUSE`). Ремаппинг сохранён (`options.keyUse.getKey()`, урок #265).
- **S2 (опц., клиент):** устаревший in-flight S2C-active сразу после локального релиза больше НЕ воскрешает `localHold` на 1 тик (`useCooldownTicks > 0` → skip создания/смены LocalHold); сервер подтверждает stop inactive-entry/TTL, новый хват в кулдауне и так заблокирован.

### W2 — деплой-инструкция (старые config-ключи)
- Forge НЕ перезаписывает уже записанные ключи существующего файла при смене дефолта спеки. После переноса gameplay-ключей в SERVER-конфиг проблема снята автоматически: **`frontmine-server.toml` создаётся заново** в каждом НОВОМ мире с НОВЫМИ дефолтами (`punch.strengthMultiplier=20`, `handle.maxForce=7000` [раунд 3], `handle.stiffness=1000`, `handle.damping=50`, `handle.dropDistanceSlack=4` и т.д.) — старых ключей там нет. ⚠️ В мире, где файл УЖЕ создан со старым `maxForce=20000`, дефолт 7000 сам НЕ применится — удалить ключ/файл или выставить 7000 вручную (см. «Багфиксы раунда 3», баг 3).
- Старые секции `[physics]/[punch]/[handle]/[rope]/[push]/[ambientPlay]` в существующем `frontmine-common.toml` больше НЕ читаются (инертны) — их можно удалить для чистоты; если файлы правились, обновлять/удалять в ОБОИХ (сервер и клиент).
- **Тюнинг в рантайме:** менять `<world>/serverconfig/frontmine-server.toml` на сервере → применяется сразу (Reloading + bake) и рассылается подключённым клиентам (re-sync). Клиентам локально gameplay-конфиг менять НЕ нужно — значения приходят с сервера.
- Инфраструктурные ключи `[ambient]` остались в `frontmine-common.toml` (порт/пути/ffmpeg — применяются при старте).

## Багфиксы раунда 3 (2026-12-01)
> Источник: баг-репорт пользователя (раунд 3). Правки только HANDLE (+ PUNCH P6 отдельным пунктом в PUNCH.md); Rope/Ambient/конфиг-структура НЕ тронуты (отдельные фиксы). Статусы фаз не менялись.

### Баг 1 — анимация руки после хвата НЕ возвращалась в idle без нового удара (ЛКМ)
- **Расследование (сверено по байткоду 1.20.1, javap mapped official jar):** рендер-поза руки = `getAttackAnim(partialTick)` = lerp(`oAttackAnim`, `attackAnim`) (первое лицо: `ItemInHandRenderer.renderHandsWithItems`; третье: `LivingEntityRenderer`). Оба float пересчитываются из `swingTime` ТОЛЬКО в `LivingEntity.updateSwingTime()`, который вызывается лишь из `Player.serverAiStep()` (локальный игрок: `LocalPlayer.isEffectiveAi()=true` → цепочка aiStep→serverAiStep→updateSwingTime) и напрямую из `RemotePlayer.aiStep()` (remote). При `swinging=false` он ставит `swingTime=0; attackAnim=0`.
- **Корень:** прежний `unfreezeSwing` (`swinging=false; swingTime=0`) только ПЛАНИРОВАЛ сброс — до следующего пересчёта рендер продолжал показывать замороженный кадр (`attackAnim`/`oAttackAnim` оставались ≈1/6), а на путях, где пересчёт задержан/пропущен (пауза тиков, immobile-гейт, сущность не тикает), поза залипала до нового swing'а — отсюда «рука торчит, пока не ударю».
- **Фикс:** `unfreezeSwing` теперь принудительно обнуляет ВСЁ состояние swing: `swinging=false; swingTime=0; attackAnim=0; oAttackAnim=0` → рука idle на СЛЕДУЮЩЕМ кадре без ожидания ванили и без нового удара; последующий `updateSwingTime()` удерживает 0. Применяется на ВСЕХ путях завершения (без изменений списка): `sendStop` (ПКМ-up/attack/гейты/далеко), S2C-inactive для локального игрока и remote holder, смена мира/измерения, нулевой player. Freeze во время хвата не тронут.
- **Доп. найденный баг завершения (switch-handles):** при смене ручки (хват B во время хвата A) клиент шлёт stop(A)→start(B) и оптимистично создаёт LocalHold(B); S2C-inactive для A безусловно обнулял `localHold` (уже B!), а S2C-active для B затем пропускался cooldown-гардом S2 → серверный hold B оставался «сиротой» (mode 2 тянул корабль без клиентской позы/steering) до TTL 20 тиков. **Фикс:** inactive-entry очищает hold ТОЛЬКО если `localHold == null || localHold.pos.equals(entry.pos())`; inactive для ДРУГОЙ позиции (stop-ack старой ручки) не трогает новый hold, его cooldown и позу. Rejection-ack старта (та же позиция) по-прежнему очищает оптимистичный hold.

### Баг 2 — скролл дистанции при удержании был ИНВЕРТИРОВАН
- **Фикс:** знак scroll delta в `ClientHandleHandler.onMouseScroll` инвертирован: было `delta>0 → −SCROLL_STEP` (вверх = подтягивать), стало `delta>0 → +SCROLL_STEP` — **скролл ВВЕРХ УВЕЛИЧИВАЕТ desiredRange (отталкивает/держит дальше), ВНИЗ — уменьшает (подтягивает)**. Оба режима (общий `adjustRange`, clamp per-mode сохранён). W/S НЕ менялись (W = −0.5 ближе, S = +0.5 дальше). Хотбар по-прежнему не переключается во время хвата (event cancel, кроме открытого Screen — S7).

### Баг 3 — стандартная сила подъёма слишком велика + подтягивание себя слишком резкое
- **`handle.maxForce` default 20000 → 7000 N** (configurable 1..1e6, SERVER-конфиг, runtime-editable; история 120→2500→20000→7000). Силовой потолок ~714 кг (7000/9.81); при дефолтах k=1000/slack=4 drop-гейт даёт ~866 кг → теперь именно force-clamp ограничивает подъём (раньше drop-гейт). Тем же значением клампится угловой damping-торк (N·m, паритет Sable). Стабильность 60 Hz интеграции не зависит от maxForce (k/c без изменений).
- **Mode 1 steering error gain 0.3 → 0.2** (`ClientHandleHandler.STEER_ERROR_FACTOR`, клиентская константа как остальные steering-коэффициенты): `setDeltaMovement(old·0.25 + clamp(diff,2.0)·0.2)` — подтягивание себя несколько дольше/медленнее. Old-factor 0.25, clamp 2.0, range-factor 0.4, goal-формула — без изменений.
- **⚠️ Деплой (W2):** Forge НЕ перезаписывает уже записанные ключи существующего `frontmine-server.toml` — в старых мирах останется `maxForce=20000`. Для нового дефолта: удалить ключ `maxForce` из `[handle]` (или файл целиком), либо выставить 7000 вручную — runtime-правка применяется сразу и рассылается клиентам. Новые миры получают 7000 автоматически.

## Багфиксы раунда 4 (2026-12-01)
> Источник: баг-репорт пользователя (раунд 4): «сила прилагается к центру массы, а не в точку хвата (хуже с несколькими телами)». Правки только HANDLE-путь сил (`PhysObjectCore` + compat SPI); Rope/Ambient/PUNCH/конфиги НЕ тронуты (параллельные фиксы). Статусы фаз не менялись. D-терм и резолв корабля (вторичный body) корректны и НЕ менялись.
>
> ⚠️ **Диагноз раунда 4 («pos-пространство сменилось: 2.3=WORLD / 2.4=BODY») позднее ОПРОВЕРГНУТ** (байткод + дизasm натива KrunchJni64 + 2.3 api sources jar): **pos = BODY-оси на ОБЕИХ версиях**, натив сам вращает body-offset; KDoc «world coordinates» принадлежал `applyRotDependentForceToPos` (misattribution). SPI-маршрутизация раунда 4 сохранена, но 2.3-реализация переведена на body-offset — см. «Ретро-фикс осей на VS 2.3 (2026-12-02)» ниже. Исторический текст ниже сохранён как есть.

### Баг 5 — сила в ЦМ вместо точки хвата на VS 2.4 (pos-пространство `applyInvariantForceToPos` сменилось между версиями) — ⚠️ диагноз опровергнут, см. баннер выше и «Ретро-фикс осей»
- **Корневая причина (байткод-verified, lemma m243381b82419):** legacy `PhysShip.applyInvariantForceToPos(f, pos)` имеет ОДИНАКОВЫЙ JVM-дескриптор в 2.3/2.4, но РАЗНОЕ pos-пространство:
  - **2.3** (core 1.1.0+cf6990a85d): pos = смещение от ЦМ в **МИРОВЫХ осях** (очередь raw → `addInvariantForceAtPosToNextPhysTick`; KDoc «in world coordinates»).
  - **2.4** (core 1.1.0+cf208d8b56): pos = смещение от ЦМ в **BODY-осях** — метод делегирует в `applyWorldForceToBodyPos`, который кладёт pos RAW в `invPosPositions` для body-local solver (финального поворота в world нет). Подтверждение: `applyWorldForceToModelPos` вычитает `kinematics.positionInModel` и зовёт тот же body-путь; `applyWorldForce` маппит world-точку через `transform.getToModel()`.
  - Наш `PhysObjectCore.applyHandleSprings` передавал `r = pointWorld − COM` в WORLD-осях → на 2.4 эффективная точка = `COM + R·r_world` (raw offset вращается вместе с кораблём) → неверная точка и момент; на повёрнутом/многоблочном теле эффект «сила в ЦМ», тем хуже, чем больше тел/плечо. На 2.3 старый вызов был корректен. Прежний claim «семантика идентична» в `docs/VS2_23_COMPAT.md` и javadoc `PhysObjectCore` был ЛОЖНЫМ — исправлен.
- **Фикс (version-aware, через VsCompat SPI):**
  - Новый SPI-метод `VsCompat.applyWorldForceAtGrab(physShip, forceWorld, anchorLocal)` — **физ-поток** (принимает уже зарезолвленный `PhysShip`, без ServerLevel/lookup), сила предампфирована/клампнута вызывающим, реализации НЕ ре-клампят.
  - **`VsCompat24`:** 2.4-only `PhysShip.applyWorldForceToModelPos(F, anchorLocal)` — движок сам конвертирует model-точку в body-смещение (`anchorLocal − positionInModel`), однозначно точка хвата при любом повороте/масштабе.
  - **`VsCompat23`:** ~~legacy `applyInvariantForceToPos(F, r_world)`, где `r_world = shipToWorld·anchorLocal − positionInWorld` — корректное world-смещение для 2.3~~ ⚠️ опровергнуто axis-фиксом 2026-12-02: теперь legacy `applyInvariantForceToPos(F, anchorLocal − positionInShip)` — BODY-смещение (pos = BODY-оси на обеих версиях). Только общий API (без reflection в горячем тике).
  - `PhysObjectCore.applyHandleSprings`: применение силы проброшено через SPI (`VsCompatProvider.get()` hoisted на проход; init гарантированно выполнен в `FMLCommonSetupEvent#enqueueWork` до любого физ-тика → на физ-потоке это просто volatile-read). `anchorLocal` уже был в пружине; `pointWorld`/`r_world` по-прежнему считаются для **D-терма** `vPoint = v + ω×r_world` (корректен, НЕ менялся). Угловой damping-торк (`applyInvariantTorque`, world-frame в обеих версиях) НЕ менялся.
  - Очередь `applyCommand` WORLD_FORCE с pos кормится только `VsCompat23` (на 2.4 `VsBridge` шлёт силы напрямую через GTPA); в раунде 4 поведение очереди не менялось (PUNCH-путь вне скоупа) — ⚠️ axis-фикс 2026-12-02 позднее перевёл drain на BODY-offset (`modelPos − positionInShip`), ретро-починив torque PUNCH/PUSH на 2.3.
- **Что НЕ менялось:** формула PD (`k·(goal−pointWorld) − c·vPoint`), clamp `handleMaxForce`, self-TTL пружин, гейты/релиз, режим 1 (клиентский steering), конфиг-значения, резолв корабля.

## Ретро-фикс осей на VS 2.3 (2026-12-02, axis-фиксер)
> Источник: жалоба раунда 6 «PUNCH игнорирует оси повёрнутого/перевёрнутого корабля» + доказанный диагноз (байткод 2.3/2.4 + дизasm натива KrunchJni64 + official sources). Правки: `PhysObjectCore.applyCommand` WORLD_FORCE + `VsCompat23.applyWorldForceAtGrab` + javadoc/docs. RopeManager/config/Ambient/VsCompat24/SPI-сигнатуры НЕ тронуты; статусы фаз не менялись; gradle НЕ запускался (единая сборка оркестратора).

- **Истинная семантика:** `applyInvariantForceToPos(f, pos)` — **pos = BODY-оси на ОБЕИХ версиях**; натив сам вращает body-offset кватернионом тела, `torque = rot(pos) × force`, force = WORLD. KDoc «in world coordinates» принадлежал `applyRotDependentForceToPos` (у `applyInvariantForceToPos` KDoc в 2.3 api нет) — misattribution раунда 4.
- **Что было сломано на 2.3:** `VsCompat23.applyWorldForceAtGrab` передавал `r_world = shipToWorld·anchorLocal − positionInWorld` → двойной поворот → эффективная точка `COM + R·r_world` → неверный момент HANDLE-пружины на повёрнутом/перевёрнутом корабле (тяга «не в ту сторону», корабль крутит не так). Тот же баг в drain очереди `applyCommand` бил по PUNCH/PUSH.
- **Фикс:** `applyWorldForceAtGrab` → `applyInvariantForceToPos(forceWorld, anchorLocal − transform.getPositionInShip())`. **Ретро-починены на 2.3:** torque непрерывной HANDLE-пружины (mode 2) И torque явных rope-PD пружин раунда 6 (оба идут через этот метод). Формула PD, D-терм `v+ω×r_world` (r в world-осях — корректен для скорости точки), клампы, self-TTL, угловой damping-торк — НЕ менялись.
- **2.4 не затронут:** `VsCompat24.applyWorldForceAtGrab` (dedicated `applyWorldForceToModelPos`) уже корректен; очередь `applyCommand` на 2.4 пуста (GTPA).
- **Scale≠1:** натив вращает pos, но не масштабирует — плечо момента в model-единицах, идентично 2.4 (один нативный контракт). Смоук на масштабированном корабле — за пользователем.

## Багфикс хвата в воздухе (2026-12-01)
> Источник: баг-репорт пользователя: «нельзя схватиться за ручку во время падения или прыжка; при горизонтальном движении цепляется на тик и персонаж отпускает ручку; нет возможности полноценно схватиться и подтянуться падая». Правки только HANDLE (`HandleHoldController` + javadoc `C2SHandleStartPacket`); Rope/Ambient/PUNCH НЕ тронуты (параллельные фиксы). Статусы фаз не менялись. Новых конфиг-ключей НЕТ.

### Корневая причина
- **Единственный жёсткий stance-гейт стоял на СТАРТЕ hold:** `HandleHoldController.startHold` отвергал хват при `!(onGround || isInWater || flying || onClimbable)`. В прыжке/падении stance невалиден → сервер отклонял `C2SHandleStartPacket` и слал обратно S2C-inactive → клиентский оптимистичный hold сбрасывался через тик («цепляется на тик и отпускает»). Горизонтальное движение в воздухе = тот же отказ (в прыжке onGround=false).
- В tick-цикле stance УЖЕ был мягким гейтом только для силы mode 2 (hold жил), клиентский steering stance-требований не имел — т.е. после успешного старта всё работало бы; баг был исключительно в стартовом гейте.

### Фикс (паритет с оригиналом Sable)
- **Stance убран как условие СТАРТА и как условие RELEASE hold.** Хватать можно в воздухе (падение/прыжок); hold персистит в воздухе. `validate()` stance не проверяет (как и раньше); релиз-пути (TTL/logout/stop/distance/смерть/элитры/предмет в руке) от stance и горизонтального движения НЕ зависят.
- **Mode 1 (pull-player) работает в воздухе без изменений формул:** клиентский `steerMode1` каждый client tick тянет `deltaMovement` к grab-точке (`setDeltaMovement(old·0.25 + clamp(diff,2)·0.2)`), `resetFallDistance()` каждый тик и клиентом, и серверным tick → нет урона при падении, можно подтянуться к ручке падая (взгляд вверх на ручку выше → goal выше → подъём). Горизонтальное движение в пределах drop-гейта `(reach+dropDistanceSlack)²` hold не релизит; steering сам возвращает игрока к grab-точке.
- **Mode 2 (сила к кораблю):** stance-гейт сохранён ТОЛЬКО для приложения серверной силы (как оригинал `HandleConstraint`: constraint только при валидном stance, но hold живёт). В воздухе пружина снимается/не ставится, hold живёт; при возврате stance tick снова публикует goal. Дополнительно стартовая публикация пружины в `startHold` теперь тоже гейтится stance (`effectiveMode2 && hasValidStance`) — в воздухе сила не прикладывается ни на тик.
- **Сверено с оригиналом Sable:** mode 1 steering в `main` не требует stance (чистый клиентский pull + resetFallDistance); constraint mode 2 гейтится stance, но удержание не рвётся. Наше поведение теперь совпадает.

## Известные баги / уроки (из issues)
- **#265** (ЛКМ/Attack при переназначении клавиш): не хардкодить GLFW-кнопки; матчить через `KeyMapping` (`matchesMouse` / `matches(key,scanCode)`), отпускать `keyAttack` через invoker. Актуально для нашего input-слоя.
- Режим 1 в `main` ≠ бриф: сверить целевой релиз.

## Открытые вопросы (к пользователю)
- ~~Режим 1: клиентский steering или реальный joint?~~ **РЕШЕНО (баг 7):** клиентский steering как в оригинале `main`, серверной силы к кораблю нет.
- Разрешение на ассеты команды Aeronautics или оригинальные модели? (приватная сборка — placeholder допустим)
- ~~Значения handleMaxForce/stiffness/damping?~~ **РЕШЕНО (баг 7 + H7 + раунд 3):** maxForce default **7000 N** (120 → 2500 → 20000 → 7000, раунд 3: слишком резкий подъём), stiffness **1000** (240 → 1000), damping **50** (30 → 50, около-критическое для ~1 кг), angularDamping 4.5 (оригинал), всё configurable. Mode 1 steering gain **0.2** (раунд 3, было 0.3). Живой тюнинг под тяжёлые конструкции — по результатам теста; потолок подъёма = min(maxForce/g, (reach+dropDistanceSlack)·stiffness/g) ≈ min(714, 866) кг при дефолтах.

## Референс-ассеты (только справка; копирование запрещено без разрешения)
Base: `simulated/common/src/main/resources/assets/simulated/`
- Handle модели: `models/block/handle/{block_horizontal,block_vertical,item}.json` (6 элементов: grip bar ×2, end caps ×2, mounting feet 4×4×3 ×2).
- Handle текстуры: `textures/block/handle/{iron_handle,copper_handle,<color>_handle}.png` (16×16; grip UV 0–12×0–6, feet 12–16×0–7).
- Per-color generated: `src/generated/resources/assets/simulated/models/block/<name>_handle_{horizontal,vertical}.json`, `models/item/<name>_handle.json`.

## Источники
> Пути `dev/simulated_team/...` ниже — **внешние референсы** в репозитории Simulated-Project (не каталоги FrontMine).
- Код: `dev/simulated_team/simulated/content/blocks/handle/{HandleBlock,HandleBlockEntity,ClientHandleHandler,ServerHandleHoldingHandler}.java`, `index/SimBlocks.java`, `config/server/physics/SimPhysics.java`.
- Sable constraint API: `api/physics/constraint/PhysicsConstraintHandle.java` (`setMotor`), `PhysicsBlockPropertyTypes.MASS` (default 1.0).
- Wiki: https://createaeronautics.miraheze.org/wiki/Handles , https://create-aeronautics.fandom.com/wiki/Handle (числовых значений нет).
- Лицензия: https://github.com/Creators-of-Aeronautics/Simulated-Project/blob/main/LICENSE.md
- Issue #265: https://github.com/Creators-of-Aeronautics/Simulated-Project/issues/265
