# Механика PUSHING (толкание физ. объектов сущностями) — спецификация и маппинг на VS2

> Статус: **реализовано (Фаза 4, READY_FOR_AUDIT)** — `com.physmod.physics.push` ({@code ContactSolver}, {@code PushImpulse}, {@code EntityPushHandler}), build ✅ против 2.4.11. Скоуп: только игрок, импульс объекту, без замедления игрока, порог массы configurable. См. «Реализация» ниже и журнал docs/PHASE_STATE.md.
> В оригинале это **не код Simulated**, а движковый слой Sable: миксины `entity.entity_collision.EntityMixin`, `entity.entity_kicking.{BlockMixin,ServerLevelMixin}`, `entity.entity_aabb_lookup`, `entity.server_entities_tick` (`sable.mixins.json`).
> Для VS2 1.20.1 используем **собственную систему коллизий/трекинга сущность↔ship** VS2; портировать Simulated-класс здесь нечего.

## Концептуальная модель (Sable)
- Каждый физ. объект — отдельный Sub-Level со своей воксельной сеткой (`VoxelNeighborhoodState`) и Rapier RigidBody.
- **Игрок по умолчанию НЕ имеет физического RigidBody с массой в солвере**; коллизии игрока обрабатываются преобразованием AABB игрока в локальное пространство Sub-Level.
- Толкание сущностями (игрок/мобы/предметы) = перехват пересечения AABB сущности с воксельной сеткой Sub-Level либо кинематический/сенсорный коллайдер сущности.
- При контакте с поверхностью (и вектором движения сущности в сторону нормали грани) в физ. тик подаётся внешняя сила/импульс в точку контакта (`applyImpulseAtPoint`).
- Величина сдвига ∝ импульсу сущности и ∝ 1/(масса + тензор инерции), с учётом friction контактирующих блоков.
- Расчёт строго на сервере (`ServerLevel`) внутри физ. тика; обновлённые кватернионы/координаты синхронизируются клиентам.

## Ключевые физические величины (из Sable, проверено)
- `VoxelNeighborhoodState.isSolid` = непустая collision shape (НЕ «non-air»); состояния `EMPTY/FACE/EDGE/CORNER/INTERIOR`; INTERIOR-воксели пропускаются при построении octree → surface-only коллизия.
- Блок-свойства (datapack `physics_block_properties/`): `mass` (default 1.0), `inertia` (default [1/6,1/6,1/6]×mass), `volume`, `restitution`, `friction`, `fragile`. В VS2 аналог — `data/<modid>/vs_mass/*.json` (`mass`, `friction`, `elasticity`).
- Эффективная масса в точке: `getInverseNormalMass(pos,dir) = c·(I⁻¹·c) + 1/m`, `c = (pos−COM) × normalize(dir)` (см. PUNCH.md).
- Импульс сущности: `J = m_entity · Δv` (или текущий momentum вдоль нормали контакта); передаётся в точку контакта.

## Маппинг Sable → VS2 (1.20.1 Forge)
| Sable | VS2 2.4.x | VS2 2.3.x |
|---|---|---|
| entity AABB ↔ sub-level voxel grid | VS2 entity↔ship collision/tracking (`IEntityDraggingInformationProvider`, ship-mounted entities); детект пересечения AABB сущности с world-AABB ship + проекция в shipyard | то же (VS2 entity tracking) |
| `applyImpulseAtPoint(contact, J)` | `GTPA.applyWorldForceToModelPos(shipId, J*60, posInShipyard)` / `PhysShip.applyWorldForceToModelPos` в physTick | `ShipForcesInducer` / constraint force |
| friction / mass / inertia блоков | `vs_mass` JSON + `ship.getInertiaData()` | `BlockStateInfoProvider` + inertia data |
| server physics tick | VS2 60 Hz physics thread (через attachment/очередь) или GTPA из server tick | VS2 phys tick |

### Подход к детекту контакта (предложение)
1. На серверном тике для сущностей рядом с ship: получить world-AABB ship (`ship.getWorldAABB()`), проверить пересечение с AABB сущности.
2. Проецировать позицию/скорость сущности в shipyard (`VsBridge.toShipPosition`), найти ближайший твёрдый воксель/грань → нормаль контакта и точка.
3. Если velocity сущности имеет компоненту вдоль нормали внутрь тела → вычислить импульс `J = m_entity · v_normal` (clamp), передать в точку контакта через GTPA/physTick.
4. Учесть friction блока (из `vs_mass`) и эффективную массу тела; не толкать статичные (`isStatic`) тела.
5. Опц. reaction: лёгкое замедление сущности (3-й закон), чтобы игрок не проходил сквозь лёгкие объекты.

### Архитектура пакетов (предложение)
`com.physmod.physics.push`: `EntityPushHandler` (серверный тик-обработчик), `ContactSolver` (AABB↔voxel, нормаль/точка), `PushImpulse` (расчёт J с учётом массы/трения);
`com.physmod.event`: подписка на `TickEvent.LevelTickEvent` / entity-tick для сбора кандидатов;
конфиг: `PhysModCommonConfig` (лимит импульса, радиус детекта, вкл/выкл для мобов/предметов).

## Потокобезопасность / синхронизация
- Детект и расчёт — сервер; приложение импульса — через GTPA (server tick) или очередь в `PhysObjectAttachment` (physics thread). Не читать/писать Minecraft-состояние из physics thread.
- VS2 синхронизирует позы клиентам автоматически.
- Уроки Sable: не вызывать движок изнутри step-callback; guard валидности тела; zero-mass структуры обрабатывать явно.

## Открытые вопросы (к пользователю)
- ~~Какие сущности толкают~~ → **решено: только игрок** (мобы/предметы вне скоупа первой итерации).
- Порог массы (лёгкие объекты толкаются, тяжёлые — нет) и коэффициент передачи импульса?
- Нужна ли reaction-отдача сущности и звук контакта?

## Реализация (Фаза 4, forge-mechanic-dev)

Пакет `com.physmod.physics.push`, серверный `ServerTickEvent` END (регистрация в `ModCommonEvents`, по образцу `HandleHoldController.tick`). Compat-ядро и Фазы 1–3 не тронуты, нового SPI нет.

- **`ContactSolver`** — AABB↔voxel. 8 углов player world-AABB → ship-local (`worldToShip`), bounding-box ∩ `ship.getShipAABB()` (claim) → кандидаты; окно ±6 вокселей вокруг local-центра + hard-cap 256 (защита от огромного local-экстента на tiny-scale кораблях). Обход **center-outward** (Chebyshev-оболочки вокруг local-центра): cap сохраняет ближайшие к игроку кандидаты, а не смещается к min-X краю окна (S1); покрытие полное (каждый воксель окна ровно в одной оболочке), при scale≈1 окно меньше cap → поведение как раньше. Твёрдость = непустой `getCollisionShape` (Sable `isSolid`, не «non-air»). Контакт считается в **world-осях**: collision-bounds вокселя → world (`shipToWorld`), MTV по оси наименьшего overlap даёт нормаль **наружу из тела к игроку** и точку на грани; skin 0.02 ловит touching-but-not-penetrating; выбирается глубочайший контакт (tie-break — ближайший центр вокселя). Player-box точный в world, повёрнутый воксель представлен консервативным world-AABB (documented trade-off против полного oriented-box SAT; точно для near-axis-aligned кораблей, правдоподобно для повёрнутых).
- **`PushImpulse`** — чистая математика (без MC/VS типов): `J = playerMass·intoSpeed·coefficient·friction`; при `effectiveMass > massThreshold` линейный falloff `·threshold/effectiveMass` (тяжёлые почти не двигаются); clamp `maxImpulse` **fail-closed** (S3): невалидный `maxImpulse` (≤0 или non-finite) → импульс 0, clamp никогда не отключается молча (config-диапазон [1, 1e6], guard — defense-in-depth). `effectiveMass` — нормальная эффективная масса в точке контакта (`PunchMath.getInverseNormalMass`, reuse Фазы 1, учёт линейной + угловой инерции → порог учитывает torque). **Friction**: per-block `vs_mass` friction не exposed стабильным публичным API, общим для 2.3/2.4 (2.4-holder `VSBlockStateInfo` package-private и 2.4-only) → использован единый configurable коэффициент как uniform transfer-efficiency approximation (sanctioned «иначе дефолт» путь); per-block чтение — deferred tuning.
- **`EntityPushHandler`** — гейты: alive, !spectator, !isPassenger, нет активного HANDLE-хвата (PD-контроллер владеет кораблём), per-player cooldown. Broad-phase `VSGameUtilsKt.getShipsIntersecting(playerBox.inflate(0.1))` → `VsBridge.getLoadedServerShipById`; skip static и `mounted == target` (`getShipMountedTo` — не толкать корабль под ногами при ходьбе). Импульс world-dir `−normal·J` в shipyard-точку контакта через `VsBridge.applyWorldImpulseToModelPos` (compat 2.3/2.4). Только первый принявший корабль на игрока/тик; cooldown 2 тика (декремент END, очистка logout/`ServerAboutToStart`). **Игрок не замедляется** (нет reaction, нет `setDeltaMovement`). **Self-limiting (W1):** into-speed считается ОТНОСИТЕЛЬНО скорости поверхности в точке контакта, а импульс дополнительно clamp'ится по целевому Δv (см. ниже) → объект догоняет скорость игрока и толкание прекращается, а не получает пинок каждый cooldown.
- **Sampling скорости (`computeIntoSpeed`)** — ключевое решение. VS2 entity-collision (`feature.entity_collision.MixinEntity.collideWithShips` → `adjustEntityMovementForShipCollisions`, redirect `setDeltaMovement`) клиппит into-surface компоненту actual velocity в ~0 на границах тика, когда игрок прижат к поверхности → steady walking иначе не давал бы сигнала. Поэтому `intoSpeed = max(0, intoActual, intoInput)`.
  **W1 (физическая корректность): ОБА члена считаются ОТНОСИТЕЛЬНО скорости поверхности в точке контакта**, а не в абсолютных world-осях. Скорость поверхности твёрдого тела: `vSurface = ship.getVelocity() + ship.getOmega() × r`, где `r = contact.pointWorld − ship.getTransform().getPositionInWorld()` (COM). `getVelocity()/getOmega()` стабильны в VS 2.3/2.4 (cross-version безопасно; тот же паттерн, что `HandleHoldController.grabPointVelocity`). Non-finite `vSurface` → skip корабля (fail-closed).
  - `intoActual = −(deltaMovement·20 − vSurface)·normal` (падение на корабль, sprint-jump/knockback в него, движение другим телом);
  - `intoInput = −(vInput − vSurface)·normal`, где `vInput` — текущий input `xxa/zza`, повёрнутый **точной vanilla yaw-формулой** `(ix·cos−iz·sin, iz·cos+ix·sin)` и масштабированный `getSpeed()·20·2.2` (калибровка: walk ≈4.4, sprint ≈5.7 бл/с), горизонтальный (y-компонента `vInput` = 0, но `vSurface.y` вычитается полностью); contributes только into-surface компонента и только при активном input.
  **Гейт по реальному сближению:** если поверхность уже убегает со скоростью ≥ intended walking speed, относительная into-компонента ≤0 → полный импульс НЕ вкачивается. Игрок, идущий вровень с движущимся объектом (или обогнанный им), регистрирует ≤0 и не накачивает импульс каждый cooldown — это и есть исправление W1 (раньше абсолютная скорость давала пинок лёгкому объекту Δv≈12 бл/с каждый cooldown).
- **Target-Δv clamp (W1):** после `PushImpulse.computeMagnitude` импульс дополнительно ограничивается `J ≤ effectiveMass·intoSpeed`, т.е. Δv точки контакта вдоль нормали `J/effectiveMass ≤ intoSpeed` (относительная скорость сближения). Лёгкий объект за один толчок догоняет скорость игрока и останавливается относительно него, а не улетает с Δv ≫ скорости сближения. Тяжёлые объекты не затронуты (их `effectiveMass·intoSpeed` ≫ raw J). **Калибровка `maxImpulse`/`playerMass` для лёгких объектов — deferred tuning (явно).**
  Точная калибровка `WALK_SPEED_FACTOR` — deferred tuning (ROADMAP).
- **Конфиг** (`PhysModCommonConfig`, секция `push`): `enabled=true`, `playerMass=75`, `coefficient=1.0`, `friction=0.5`, `maxImpulse=120` N·s, `massThreshold=500` kg, `cooldownTicks=2`.
- **Не реализовано (опционально):** звук/частицы контакта (anti-spam при ходьбе), reaction-замедление игрока (вне скоупа по решению), мобы/предметы/снаряды (вне скоупа).

## Источники
- Sable mixins: `entity.entity_collision.EntityMixin`, `entity.entity_kicking.{BlockMixin,ServerLevelMixin}`, `entity.entity_aabb_lookup`, `entity.server_entities_tick` (`sable.mixins.json`).
- Sable: `physics/chunk/VoxelNeighborhoodState.java`, `api/physics/mass/MassData.java`, datapack `physics_block_properties/`.
- VS2 entity tracking: `org.valkyrienskies.mod.common.entity` (`IEntityDraggingInformationProvider`, `ShipMountedToData`), `VSGameUtilsKt.getShipMountedTo`.
