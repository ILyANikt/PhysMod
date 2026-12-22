# Совместимость с Valkyrien Skies 2.3.0-beta.9 (и 2.4.x) — Maven, API-различия, стратегия

> Статус: исследование завершено; **compat-слой РЕАЛИЗОВАН (Фаза 0, 2026-11-30)** — `com.physmod.physics.compat` (VsCompat SPI + VsCompat24 прямой + VsCompat23 reflection + VsCompatProvider runtime-детект), сборка против 2.4.11 зелёная; 2.3-runtime smoke — отдельный прогон. Детали реализации и проверенные байткод-факты — в `PHASE_STATE.md` (журнал).
> Цель: FrontMine (Forge 1.20.1) работает и на **VS 2.3.0-beta.9** (желательно beta.5+), и на текущем baseline **2.4.11**.
> Примечание: публичный репозиторий `vs-core` удалён (404) → факты по 2.3 core взяты из опубликованных sources jars (авторитетно для артефактов компиляции).

## 1. Проверенные Maven-координаты (`org.valkyrienskies:valkyrienskies-120-forge`)

| Версия | Существует? | Core (`org.valkyrienskies.core:impl`, runtime) | Forge сборки |
|---|---|---|---|
| `2.3.0-beta.5` | только `+hash` CI-билды (latest `2.3.0-beta.5+3696741082`) | `1.1.0+da86725858` (билд); tag пинит `1.1.0+b19b27c4a4` | `1.20.1-47.2.0` |
| `2.3.0-beta.6` | только `+hash` (latest `2.3.0-beta.6+fe1b77de29`) | `1.1.0+cf7b0d3c5b` (билд); tag `1.1.0+b19b27c4a4` | `1.20.1-47.2.0` |
| `2.3.0-beta.7` | ✅ plain | `1.1.0+b19b27c4a4` | `1.20.1-47.2.0` |
| `2.3.0-beta.8` | ✅ plain | `1.1.0+cf6990a85d` | `1.20.1-47.4.2` |
| **`2.3.0-beta.9`** | ✅ plain | **`1.1.0+cf6990a85d`** | `1.20.1-47.4.2` |
| `2.4.11` (baseline) | ✅ plain | `1.1.0+cf208d8b56` | `1.20.1-47.4.2` |

**Рекомендация:** целиться в plain **`2.3.0-beta.9`** (beta.8 — идентичный core). beta.5/beta.6 `+hash` — CI-снапшоты с дрейфующими зависимостями (напр. mixinextras 0.3.5 vs 0.2.0) — избегать без необходимости.

### ⚠️ Набор core-артефактов РАЗЛИЧАЕТСЯ по эпохам (критично для Gradle)
- **2.3.x core:** `org.valkyrienskies.core:{api, api-game, util, impl}`; `impl → api-game + util`, `api-game → api`. **`internal` НЕ существует** ни для одной 2.3 core-версии.
- **2.4.11 core:** `{api, internal, util, impl}`; `impl → internal + util`, `internal → api`. **`api-game` НЕ существует** для 2.4 core.
- В опубликованных POM **нет свойства `vs_core_version`** — оно в `gradle.properties` репозитория; POM хардкодит `core:impl:<version>` (runtime, joml excluded); остальные core-модули резолвятся транзитивно на той же версии.
- Kotlin: 2.3 core — **1.8.22**; 2.4.11 core — **2.1.0**.
- **kotlinforforge** обязателен в runtime для ОБЕИХ эпох (Modrinth required dep `ordsPcFz`); не в `mods.toml`, не bundled. `kotlin_version=3.12.0` в forge/gradle.properties — **устаревшее dev-значение** (KFF 3.12.0 = MC 1.18–1.19.2). Для 1.20.1 — **KFF 4.x** (наш 4.11.0 корректен).
- `mods.toml` Forge range: beta.9 `[40.2.4,)`; 2.4.11 `[47.2.0,),[47.1.21,47.1.47]` (синтаксис union-диапазона Forge — перепроверить по опубликованному mods.toml). Оба работают на Forge 47.4.2.

## 2. API 2.3, удалённый/заменённый в 2.4 (точные сигнатуры из sources jars)

### ShipForcesInducer — `org.valkyrienskies.core.api.ships.ShipForcesInducer` (core `api`)
```kotlin
@Deprecated("sus")  // уже deprecated в 2.3!
interface ShipForcesInducer {
    fun applyForces(physShip: PhysShip)  // PHYSICS THREAD
    fun applyForcesAndLookupPhysShips(physShip: PhysShip, lookupPhysShip: (ShipId)->PhysShip?) {}
}
```
**Поправка к брифу: метод `applyForces(PhysShip)`, НЕ `physTick`.** `physTick` — у 2.4-only `ShipPhysicsListener`. В 2.4.11 `ShipForcesInducer` — пустой интерфейс с `DeprecationLevel.ERROR` (compile error), `ReplaceWith("ShipPhysicsListener")`.

### Attachment-механизм
- **2.3** (`@ApiStatus.Experimental`): `ServerShip.saveAttachment(clazz, value?)` / `getAttachment(clazz): T?` (персистентный); `LoadedServerShip.setAttachment(clazz, value?)` (неперсистентный) + reified inline extensions. VS сам делает `ship.setAttachment(GameTickForceApplier())` при загрузке; `GameTickForceApplier : ShipForcesInducer` ставит силы в очередь и дренирует в `applyForces`.
- **2.4.11:** `saveAttachment/getAttachment` — ERROR-deprecated, `@JvmSynthetic`, return `Nothing`/`TODO()` (непригодны). Замена: `LoadedServerShip : AttachmentHolder` (`core.api.attachment`): `getAttachment(clazz)`, `setAttachment(value): T?` (ключ = класс значения), `getOrPutAttachment(clazz, supplier)`, `removeAttachment(clazz)`. **Классы attachment должны быть `final` и зарегистрированы** (`VsCoreApi.registerAttachment`) при init мода. Старый `LoadedServerShip.setAttachment(clazz,value)` остаётся WARNING-deprecated default-методом (Java-мост).

### Constraints — `org.valkyrienskies.core.apigame.constraints.*` (core `api-game`; пакет целиком исчез в 2.4)
```kotlin
typealias ShipId = Long; typealias VSConstraintId = Int
data class VSAttachmentConstraint(shipId0, shipId1, compliance: Double, localPos0: Vector3dc, localPos1: Vector3dc, maxForce: Double, fixedDistance: Double)
data class VSPosDampingConstraint(shipId0, shipId1, compliance, localPos0, localPos1, maxForce, posDamping: Double)
data class VSHingeOrientationConstraint(shipId0, shipId1, compliance, localRot0: Quaterniondc, localRot1: Quaterniondc, maxTorque: Double)
data class VSFixedOrientationConstraint(... localRot0, localRot1, maxTorque)
data class VSRotDampingConstraint(... localRot0, localRot1, maxTorque, rotDamping: Double, rotDampingAxes: VSRotDampingAxes)
enum class VSRotDampingAxes { PARALLEL, PERPENDICULAR, ALL_AXES }
```
World: публичный интерфейс **`org.valkyrienskies.core.apigame.world.ServerShipWorldCore`** (`ShipObjectServerWorld` — 2.3 **impl**-класс `core.impl.game.ships`):
```kotlin
fun createNewConstraint(vsConstraint: VSConstraint): VSConstraintId?  // nullable Int
fun updateConstraint(id: VSConstraintId, updated: VSConstraint): Boolean
fun removeConstraint(id: VSConstraintId): Boolean
```
Доступ через `VSGameUtilsKt` extension `Level?.shipObjectWorld` / `MinecraftServer.shipObjectWorld: ServerShipWorldCore`.

### Силы 2.3 `PhysShip` (`core.api.ships.PhysShip`)
```kotlin
fun applyInvariantForce(force: Vector3dc)        // world-direction, at COM
fun applyRotDependentForce(force: Vector3dc)     // ship-rotated, at COM
fun applyInvariantTorque(torque: Vector3dc)
fun applyRotDependentTorque(torque: Vector3dc)
fun applyInvariantForceToPos(force: Vector3dc, pos: Vector3dc)   // pos = COM offset, BODY-оси (KDoc в 2.3 api НЕТ; см. дополнения Фазы 0)
fun applyRotDependentForceToPos(force: Vector3dc, pos: Vector3dc)   // force в ship-осях, pos = BODY-оси; KDoc «in world coordinates» — у ЭТОГО метода (источник misattribution раунда-4; сам KDoc недостоверен)
```
**Эти ШЕСТЬ методов есть и в 2.4.11 `PhysShip` (WARNING-deprecated, не ERROR)** → пригодны как **общий словарь сил** для сил В ЦМ и торка. ✅ **pos-пространство `applyInvariantForceToPos` ОДИНАКОВО в обеих версиях: BODY-оси** (байткод обоих core + дизasm натива KrunchJni64; round-4 claim «2.3=world / 2.4=body» был ЛОЖНЫМ: KDoc «in world coordinates» принадлежит `applyRotDependentForceToPos`, у `applyInvariantForceToPos` KDoc нет — сверено по 2.3 api sources jar; исправлено 2026-12-02). Натив САМ вращает body-offset кватернионом тела и считает `torque = rot(pos) × force` (force = WORLD). Передача world-offset → двойной поворот → неверный момент на повёрнутом/перевёрнутом корабле. Сила В ТОЧКУ из физ-тика — через `VsCompat.applyWorldForceAtGrab` (2.4: dedicated `applyWorldForceToModelPos`; 2.3: legacy с body-offset `anchorLocal − positionInShip`). ⚠️ Расхождение при scale≠1 остаётся только у `applyRotDependentForceToPos` (2.4 дополнительно масштабирует силу scale³). 2.4 добавляет `applyWorldForce/applyModelForce/applyBodyForce/...ToModelPos/...ToBodyPos` (позиции **non-null**).

### 2.4-only — подтверждено ОТСУТСТВУЕТ в 2.3.0-beta.9
- `ShipPhysicsListener` (`core.api.ships`): `physTick(PhysShip, PhysLevel)` + overload с `delta: Double`.
- `GameToPhysicsAdapter` (**mod-side** `mod.common.util`): `applyWorldForce(ShipId, forceInWorld, posInWorld?)`, `addJoint(VSJoint, delay=0, Consumer<VSJointId>)`, `updateJoint(VSJointAndId)`, `removeJoint(VSJointId)`; через `ValkyrienSkiesMod.getOrCreateGTPA(dimensionId: String)`.
- `VSJoint` family (`core.internal.joints`): `VSFixedJoint, VSDistanceJoint, VSPrismaticJoint, VSSphericalJoint, VSRevoluteJoint, VSGearJoint, VSRackAndPinionJoint, VSD6Joint`; `typealias VSJointId = Int`; compliance default `1e-10`. **Нет 1:1 маппинга VSConstraint→VSJoint.**
- Фасад `org.valkyrienskies.mod.api.ValkyrienSkies` (`@file:JvmName`) — **2.4-only**. 2.3 entry point — `object mod.common.ValkyrienSkiesMod` (`vsCore: VSCore`).

## 3. ОБЩЕЕ / стабильное ядро (проверено совместимо в обеих)
- **`VSGameUtilsKt`**: `getShipManagingPos(...)` → `Ship?` (обе); `toWorldCoordinates(Ship/Level, BlockPos/Vec3/x,y,z[,dest])` (обе); `getShipsIntersecting(AABBdc)`, `getShipMountedTo(Entity): LoadedShip?`, `isBlockInShipyard` (обе).
  - **`getLoadedShipManagingPos` НЕТ в 2.3.** 2.3-эквивалент — `getShipObjectManagingPos(...)` → `LoadedShip?`; **2.4 сохраняет старое имя (WARNING-deprecated)** → `getShipObjectManagingPos` можно использовать как ОБЩЕЕ.
- **Ship-интерфейсы** (`core.api.ships`): `Ship/ServerShip/LoadedShip/LoadedServerShip` — те же пакеты. Стабильные члены `Ship`: `id, slug, transform, prevTickTransform, chunkClaim, chunkClaimDimension, worldAABB, shipAABB, velocity, omega, shipToWorld, worldToShip, activeChunksSet` (2.4 переименовывает `omega→angularVelocity`, но `omega` остаётся алиасом). `ServerShip.isStatic/slug/inertiaData` стабильны.
- **Assembly — НЕ общее:** 2.3 `mod.common.assembly.ShipAssembly.createNewShipWithBlocks(center: BlockPos, blocks: DenseBlockPosSet, level: ServerLevel): ServerShip` (top-level fun); 2.4 `object ShipAssembler.assembleToShip(level, blocks: Set<BlockPos>, scale=1.0): ServerShip`.
- Старые typealiases `ShipData/ShipObject/ShipObjectServer` (`core.game.ships.Aliases`) — deprecated в 2.3, не строить на них.

## 4. Стратегия двойной совместимости (`com.physmod.physics.compat`)

### Что расходится (требует per-version реализации)
(a) force-callback attachment: `ShipForcesInducer`+`saveAttachment` (2.3) vs зарегистрированный `ShipPhysicsListener`+`AttachmentHolder` (2.4);
(b) constraints (`VSConstraint`/`createNewConstraint`) vs joints (`VSJoint`/GTPA);
(c) assembler (`ShipAssembly` vs `ShipAssembler`);
(d) фасад (`ValkyrienSkies` — **2.4-only**; `ValkyrienSkiesMod` существует в обеих, но его API-поверхность различается — `getOrCreateGTPA`/`getVsCore` есть в 2.4).

### Что можно компилировать один раз (общее)
- Lookup/transforms/ship-интерфейсы (стабильное ядро §3), `getShipObjectManagingPos` как общий lookup.
- **Словарь сил:** шесть legacy `PhysShip` методов (`applyInvariantForce/...ToPos`, `applyRotDependentForce/...`, torque) — присутствуют в ОБЕИХ (2.4 WARNING). Это даёт общий путь приложения сил без reflection в физическом тике (`applyForces`/`physTick`). Силы В ЦМ (`applyInvariantForce`) и world-торк (`applyInvariantTorque`) — общие прямые. Сила В ТОЧКУ (`applyInvariantForceToPos`): **pos = BODY-оси в ОБЕИХ версиях** (axis-фикс 2026-12-02; round-4 claim «2.3 world / 2.4 body» опровергнут дизasm натива — натив сам вращает body-offset, torque=rot(pos)×force, force=WORLD); общий вызов с body-offset `modelPos − positionInShip` корректен в обеих. Из физ-тика сила В ТОЧКУ идёт через SPI `VsCompat.applyWorldForceAtGrab` (2.4 использует 2.4-only `applyWorldForceToModelPos`, 2.3 — legacy с body-offset). ⚠️ Единственное расхождение семантики при scale≠1 — `applyRotDependentForceToPos` (2.4 масштабирует силу scale³, 2.3 нет).

### Рекомендуемый подход (SPI + runtime-детект) — **ВЫБРАН: один jar + reflection**
1. `com.physmod.physics.compat.VsCompat` — интерфейс: `lookupLoadedShip(level,pos)`, `assemble(level,blocks,scale)`, `registerForceCallback(...)`, `createDistanceConstraint(...)`, `createHingeConstraint(...)`, `removeConstraint(id)`, `applyImpulse(...)`, `version()`.
2. **`VsCompat24`** — прямая реализация против baseline 2.4.11 (текущий classpath): `ShipPhysicsListener`+`registerAttachment`, `VSDistanceJoint`/`VSRevoluteJoint` через GTPA, `ShipAssembler`.
3. **`VsCompat23`** — реализация против 2.3 через **reflection** (классы 2.3 отсутствуют в 2.4 compile-classpath): `ShipForcesInducer`+`saveAttachment`, `VSAttachmentConstraint`/`VSPosDampingConstraint` через `ServerShipWorldCore.createNewConstraint`, `ShipAssembly.createNewShipWithBlocks`. Горячие силы — через общие legacy `PhysShip` методы (без reflection).
4. **Runtime-детект версии:** наличие класса `org.valkyrienskies.core.api.ships.ShipPhysicsListener` / фасада `ValkyrienSkies` → 2.4; иначе 2.3. Выбор impl при `FMLCommonSetupEvent`.
5. Альтернатива (если reflection нежелателен): **Gradle product flavors / два source set** (`vs23`/`vs24`), каждый компилируется против своего core-набора (`api-game` vs `internal`), общий `main` — против стабильного ядра. Сборка двух jar-вариантов либо один jar с обоими impl + детект.

### Gradle-нюансы
- Нельзя одновременно держать `core:internal` (2.4) и `core:api-game` (2.3) на одном classpath без конфликта — отсюда flavors или reflection.
- `transitive=false` + точная версия core (наше свойство `vs_core_version`, сверенное с хардкод-координатой `core:impl:<version>` в POM целевой версии VS2) остаются обязательными (см. существующую память `mf8625431e76b`).
- KFF 4.11.0 — общий runtime для обеих эпох.
- **Диапазон зависимости:** **решено пользователем — минимум `2.3.*`**. `gradle.properties`/`mods.toml` обновлены до `[2.3.0-beta.5,)` (протестированный таргет — plain `2.3.0-beta.9`). Реальная работа под 2.3 требует compat-слоя (Фаза 0); baseline компилируется против 2.4.11.

## Открытые вопросы (к пользователю)
- Минимальная версия: точно **beta.9** или нужно тянуть beta.5/6 `+hash` (CI-снапшоты, дрейф deps)?
- Подход: **SPI + reflection** (один jar) или **flavors** (два jar / два source set)?
- Нужны ли joints (2.4) в полном объёме на 2.3 через constraints, или на 2.3 ограничиться силами/простыми constraint?

## Источники
- Maven: https://maven.valkyrienskies.org/org/valkyrienskies/valkyrienskies-120-forge/maven-metadata.xml ; POM beta.7/8/9 + core impl/api-game/internal; sources jars core api/api-game (2.3) и api/internal (2.4).
- GitHub tags: https://github.com/ValkyrienSkies/Valkyrien-Skies-2 (beta.9=`e8e23da`, 2.4.11=`9a09dd2`).
- Modrinth required dep KFF: https://api.modrinth.com/v2/project/valkyrien-skies/version ; https://api.modrinth.com/v2/project/ordsPcFz
- Lemma: `m4bd2bdc16dfb` (выводы исследователя), `mf8625431e76b`, `mb3b5a158e83d`.

## Дополнения по итогам реализации Фазы 0 (проверено по байткоду 2.3.0-beta.9 / core 1.1.0+cf6990a85d)
- **PhysShip 2.3 — «тонкий»:** только `id/isStatic/transform/buoyantFactor/doFluidDrag/enableKinematicVelocity` + 6 legacy force-методов. НЕТ `getVelocity/getMass/getMomentOfInertia/getAngularVelocity` (в 2.4 они есть, т.к. PhysShip extends Ship). Демпфирование на 2.3 получает velocity/omega/mass/inertia из game-stage `Ship`-снапшота через прокси-адаптер (чтение с physics-потока, finite-guard; снапшот обновляется раз в game tick).
- **pos-пространство `applyInvariantForceToPos` = BODY-оси на ОБЕИХ версиях** (AXIS-ФИКС 2026-12-02, байткод обоих published core impl jar: 2.3=1.1.0+cf6990a85d, 2.4=1.1.0+cf208d8b56 + дизasm натива KrunchJni64 + official sources; round-4 claim «2.3=WORLD / 2.4=BODY, семантика сменилась» был ЛОЖНЫМ):
  - `applyInvariantForceToPos(f,pos)`: **2.3** — очередь raw → `PhysicsBodyReference.addInvariantForceAtPosToNextPhysTick`; **2.4** — делегирует в `applyWorldForceToBodyPos`, который кладёт pos RAW в `invPosPositions` → body-local solver Krunch. **Натив САМ вращает body-offset кватернионом тела и считает `torque = rot(pos) × force` (force = WORLD)** — финального поворота в world в Java-очереди НЕТ, он в нативе. Доказательство body-осей: `applyWorldForceToModelPos` вычитает `kinematics.positionInModel` и зовёт тот же `applyWorldForceToBodyPos`; `applyWorldForce` маппит world-точку через `transform.getToModel()` — все три пути приходят в model/body-оси. **KDoc «in world coordinates» принадлежит `applyRotDependentForceToPos`** (сверено по 2.3 api sources jar: у `applyInvariantForceToPos` KDoc НЕТ) — раунд-4 misattribution.
  - **Следствие (баг «игнорирует оси» на повёрнутом/перевёрнутом корабле):** передача world-смещения `r=pointWorld−COM` → натив вращает его ЕЩЁ РАЗ → эффективная точка `COM + R·r_world` → неверный момент на ОБЕИХ версиях (на 2.3 это било по PUNCH/PUSH/rope-импульсам через очередь и по HANDLE/rope-PD через `applyWorldForceAtGrab`). **Фикс (2026-12-02):** offset = `modelPos − transform.getPositionInShip()` (BODY), force остаётся WORLD. `PhysObjectCore.applyCommand` WORLD_FORCE + `VsCompat23.applyWorldForceAtGrab` переведены на body-offset. SPI `VsCompat.applyWorldForceAtGrab(physShip, F, anchorLocal)` (физ-поток) сохранён: 2.4 → 2.4-only `PhysShip.applyWorldForceToModelPos(F, anchorLocal)` (однозначно точка хвата); 2.3 → `applyInvariantForceToPos(F, anchorLocal − positionInShip)`. D-терм `v+ω×r_world` не менялся (r в world-осях корректен для скорости точки).
  - `applyRotDependentForceToPos(f,pos)` → 2.4 `applyBodyForce` (сила в ship-осях, поворачивается внутри; pos = BODY-оси; 2.4 дополнительно масштабирует силу scale³ — для scale≠1 расхождение, документировано; его KDoc «in world coordinates» недостоверен). `applyInvariantForce`/`applyInvariantTorque` (в ЦМ / world-торк) — идентичны в обеих, общий прямой вызов допустим.
  - Очередь `PhysObjectCore.applyCommand` (WORLD_FORCE с pos) кормится ТОЛЬКО `VsCompat23` (на 2.4 `VsBridge` шлёт силы напрямую через GTPA) → drain считает body-offset `modelPos − positionInShip`; из 2.4-кода эту очередь НЕ кормить.
  - **Scale≠1:** натив вращает pos, но НЕ масштабирует его — плечо момента = body-offset в model-единицах (без scale). Это теперь ИДЕНТИЧНО на 2.3 и 2.4 (один нативный контракт; 2.4 `applyWorldForceToModelPos` приходит в тот же body-offset). Силы world-путей (`applyInvariantForce/...ToPos`) не масштабируются в обеих.
- **ShipLoadEvent отсутствует и в 2.3, и в 2.4.11.** Ре-attach inducer-прокси после загрузки мира — скан загруженных кораблей 1 раз/сек (ServerTickEvent END, каждый 20-й тик), идемпотентный.
- **`setAttachment(clazz, value)` в 2.3** сразу регистрирует value в живом списке `forceInducers`, если `value instanceof ShipForcesInducer` (`ShipObjectServer.applyAttachmentInterfaces`) — тот же механизм, что VS использует для `GameTickForceApplier`. Прокси хранится только non-persistent; персистентное состояние — `PhysObjectCore` через `saveAttachment`.
- **Constraint shipId0/shipId1 в 2.3 — non-null `long`**; привязка к статичному миру = ground body id измерения (`ServerShipWorldCore.getDimensionToGroundBodyIdImmutable()`), НЕ null.
- **JVM-дескрипторы, РАЗНЫЕ между версиями** (нельзя вызывать напрямую из общего кода): `VSGameUtilsKt.getShipObjectWorld(...)` (2.3 → `ServerShipWorldCore`, 2.4 → `VsiServerShipWorld`), `getLoadedShipManagingPos` (2.4-only), фасад `ValkyrienSkies`, `ValkyrienSkiesMod.getOrCreateGTPA/getVsCore`, `BlockStateInfoProvider.getBlockStateType` (2.3 → apigame `BlockType` + доп. методы). **Идентичные (общие прямые):** `getShipObjectManagingPos(ServerLevel,Vec3i)→LoadedServerShip`, `getShipManagingPos(Level,BlockPos)→Ship`, `getDimensionId`, `isBlockInShipyard(Level,BlockPos)`, `toWorldCoordinates(Level,Vec3)→Vec3`, `getShipsIntersecting(Level,AABB)`, `getShipMountedTo(Entity)`, `Ship.getVelocity/getOmega/getTransform/getShipToWorld/getWorldToShip`, `ShipTransform`-геттеры, `ShipInertiaData.getMass/getMomentOfInertiaTensor`, `QueryableShipData.getById(long)`, `DenseBlockPosSet()`+`add(int,int,int)` (core:util в обеих эпохах).
- **2.3 `VSRopeConstraint`** (slack ниже ropeLength) — лучший маппинг distance joint с min=0; `VSAttachmentConstraint` — fixed distance. Hinge/fixed orientation не фиксируют позицию → композит attachment(fixedDistance=0)+orientation, companion-id трекается per-dimension.
- **РАУНД 6 (2026-12-02): native `VSRopeConstraint` НЕ enforce в custom-билде 2.3.0-beta.9 пользователя** (верёвка рендерится, но не держит/не тянет при любом числе узлов; поднятие `rope.jointStiffness`/compliance инертно — constraint не применяется солвером). Верёвка на 2.3 переведена на **явный односторонний PD distance-spring через ДОКАЗАННЫЙ world-force path** (тот же, что HANDLE): `PhysObjectCore.putRopeSpring` (сервер 20 Hz immutable-снапшот дальнего конца) → `tick` каждый физ-тик 60 Hz → `VsCompat.applyWorldForceAtGrab` (2.3 `applyInvariantForceToPos(F, anchorLocal − positionInShip)` — body-offset; корректный момент после axis-фикса 2026-12-02, прежний world-offset давал двойной поворот). Аддитивный SPI **`VsCompat.requiresExplicitRopePd()`**: 2.3 → true (PD, native rope-constraint для верёвки НЕ создаётся — без double-count), 2.4 → false (native `VSDistanceJoint` enforce, PD не используется). Стабильность явной схемы: `k_eff=min(rope.pdStiffness, m_eff/0.05²)`, `c=min(2√(k_eff·m_eff), m_eff/0.05)` (адаптивный кламп по приведённой массе; P-обратная связь по своему якорю 60 Hz, дальний конец 20 Hz game-stage). Новых reflection-handles НЕ нужно — PD на общем `Ship` API (`getVelocity/getOmega/getInertiaData/getTransform`, идентичны в обеих) + существующий `applyWorldForceAtGrab`. Generic distance-constraint SPI (`createDistanceConstraint`/`updateDistanceConstraint`/`removeOrphanedDistanceConstraints`) НЕ изменён — используется другими механиками и 2.4-верёвкой. Детали: `docs/mechanics/ROPE.md` «Раунд 6 — явный PD на 2.3».
- **2.3 assembly:** `ShipAssemblyKt.createNewShipWithBlocks(BlockPos center, DenseBlockPosSet, ServerLevel)` (top-level fun → класс `ShipAssemblyKt`); scale применяется отдельно через `VSCoreCommands.scaleShip(world, ship, scale)` (`ValkyrienSkiesMod.vsCore`).
- **2.3 teleport:** `org.valkyrienskies.core.impl.game.ShipTeleportDataImpl(Vector3dc, Quaterniondc, Vector3dc, Vector3dc, String, Double)` + `ServerShipWorldCore.teleportShip` (в 2.3 `VSCore` НЕ имеет `newShipTeleportData`).
- `ServerShip.saveAttachment/getAttachment` в 2.4 — `@JvmSynthetic` (невидимы javac) → reflection даже при наличии типа на compile-classpath.
