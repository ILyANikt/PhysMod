# Справочник Valkyrien Skies 2.4.x API (Minecraft 1.20.1 Forge / Java)

> **Важно:** Этот проект таргетирует **VS 2.4.11+** (публичная стабильная ветка 2.4.x).
> Не используйте устаревшие туториалы для VS 2.3.x: `ShipForcesInducer`, `LoadedServerShip.saveAttachment(...)` и `org.valkyrienskies.core.apigame.constraints.*` (`VSAttachmentConstraint`, `createNewConstraint`) **удалены/заменены** в VS 2.4.x.

## 1. Поиск кораблей (физических объектов) и координаты

### Публичный фасад (`org.valkyrienskies.mod.api.ValkyrienSkies`)
- `ValkyrienSkies.api()` — доступ к `VsApi` (регистрация attachments, события загрузки кораблей).
- `ValkyrienSkies.getDimensionId(level)` — строка `DimensionId` для мира.
- `ValkyrienSkies.isBlockInShipyard(level, blockPos)` — находится ли позиция в верфи (shipyard).
- `ValkyrienSkies.getShipManagingBlock(level, blockPos)` — `Ship` (или `null`).
- `ValkyrienSkies.getShipById(level, shipId)` — `Ship` по `long` ID.
- `ValkyrienSkies.positionToWorld(level, vec3)` / `ValkyrienSkies.positionToShip(ship, vec3)`.

### Типизированный доступ (`org.valkyrienskies.mod.common.VSGameUtilsKt`)
- `VSGameUtilsKt.getShipObjectWorld(serverLevel)` → `VsiServerShipWorld` (`getLoadedShips()`, `getAllShips()`).
- `VSGameUtilsKt.getLoadedShipManagingPos(serverLevel, blockPos)` → `LoadedServerShip` (или `null`).
- `VSGameUtilsKt.getLoadedShipManagingPos(clientLevel, blockPos)` → `ClientShip` (на клиенте используйте `clientShip.getRenderTransform()` для интерполированного рендера!).
- Для преобразования `world -> ship` используйте `ship.getWorldToShip().transformPosition(src, new Vector3d())` или `ValkyrienSkies.positionToShip(...)`.

## 2. Программное создание физического объекта из блоков

Используйте `org.valkyrienskies.mod.common.assembly.ShipAssembler`:
```java
ServerShip ship = ShipAssembler.assembleToShip(serverLevel, blockPosSet, 1.0);
// или с возвратом центров сборки:
ShipAssembler.AssembleContext ctx = ShipAssembler.assembleToShipFull(serverLevel, blockPosSet, 1.0);
```
`ShipAssembler` сам переносит `BlockEntity`, учитывает `valkyrienskies:assemble_blacklist`, обновляет свет и синхронизацию чанков. В Java параметр `scale` нужно передавать явно (у Kotlin-метода нет `@JvmOverloads`).

## 3. Силы, моменты, импульсы и собственный физический тик

1. **Постоянный контроллер на корабле** — реализуйте `ShipPhysicsListener` и зарегистрируйте класс в `FMLCommonSetupEvent#enqueueWork` (не в конструкторе `@Mod` — тот выполняется параллельно) через:
   ```java
   VsApi api = ValkyrienSkies.api();
   api.registerAttachment(api.newAttachmentRegistrationBuilder(MyAttachment.class).key("frontmine:my_attachment").build());
   ```
   Прикрепляйте к `LoadedServerShip` через `ship.setAttachment(instance)` / `ship.getAttachment(MyAttachment.class)`.
   Требования: класс **`final`**, no-arg конструктор, стабильный `.key(...)`, потокобезопасность `physTick(PhysShip, PhysLevel)`.
   > Совместимость с VS 2.3 (`ShipForcesInducer.applyForces` + `saveAttachment`) выносится в compat-слой — см. `VS2_23_COMPAT.md` §4.
2. **Одиночный блок-источник силы** — реализуйте `BlockEntityPhysicsListener` (`org.valkyrienskies.mod.api`) и регистрируйте через `ValkyrienSkiesMod.addBlockEntityPhysTicker(...)`.
3. **Разовые силы и импульсы из server thread** — используйте `GameToPhysicsAdapter`:
   ```java
   GameToPhysicsAdapter gtpa = ValkyrienSkiesMod.getOrCreateGTPA(ValkyrienSkies.getDimensionId(serverLevel));
   gtpa.applyWorldForceToModelPos(shipId, forceVec, modelPos);
   ```
   Импульс (`N*s`) переводится в силу на 1 физический тик умножением на `60.0` (частота симуляции VS2 = 60 Hz).

### Доступные методы приложения сил
> **Nullability:** у `PhysShip` позиции **non-null** (для ЦМ передавайте `getTransform().getPositionInWorld()/getPositionInShip()`); у `GameToPhysicsAdapter` позиция **nullable** (`null` = ЦМ). Не передавайте `null` в `PhysShip`.
- `applyWorldForce(forceInWorld, posInWorld)` — мировая сила в мировой точке (или в ЦМ).
- `applyWorldTorque(torqueInWorld)` — мировой крутящий момент.
- `applyModelForce(forceInShip, posInShipOrNull)` — сила в координатах корабля (двигатели/трастеры).
- `applyModelTorque(torqueInShip)` — момент в координатах корабля.
- `applyWorldForceToModelPos(forceInWorld, posInShipOrNull)` — мировая сила в локальной точке корабля (взрывы, плавучесть).
- `applyBodyForce` / `applyBodyTorque` — сила/момент в системе тела относительно центра масс.

## 4. Соединения (Joints API в VS 2.4.x)

Пакет `org.valkyrienskies.core.internal.joints.*`:
- `VSDistanceJoint` — трос / пружина / дистанционное ограничение.
- `VSRevoluteJoint` — шарнир / ось (совмещает оси X обоих `VSJointPose`, поддерживает лимиты и привод).
- `VSPrismaticJoint` — линейный поршень / направляющая.
- `VSSphericalJoint` — шаровой шарнир.
- `VSD6Joint` — универсальное 6-DOF соединение (если заблокировать все оси — жёсткое крепление).
- `null` в `shipId0` или `shipId1` привязывает соответствующую сторону к статичному миру.
- Создание/удаление из игрового потока выполняется через `GameToPhysicsAdapter.addJoint(joint, 0, callback)` и `removeJoint(jointId)`. В VS 2.4.11 `VSJoint.serialized()` включает автосохранение джоинта.

## 5. Масса и физические свойства блоков

### Датапак (предпочтительно для статичных блоков)
Путь: `data/<modid>/vs_mass/<name>.json`
```json
[
  {
    "block": "frontmine:heavy_block",
    "mass": 4500.0,
    "friction": 0.5,
    "elasticity": 0.1,
    "priority": 100
  }
]
```

### Программно
`PhysBlockStateInfoProvider` реализует `BlockStateInfoProvider` и регистрируется в `BlockStateInfo.INSTANCE.getREGISTRY()`.

## 6. Подводные камни Java ↔ Kotlin

- `ValkyrienSkies.kt` помечен `@file:JvmName("ValkyrienSkies")` (вызов без суффикса `Kt`), а `VSGameUtils.kt` — как `VSGameUtilsKt`.
- `VectorConversionsMCKt` находится в пакете `org.valkyrienskies.mod.common.util`.
- Методы VS2 возвращают неизменяемые JOML-интерфейсы (`Vector3dc`, `Quaterniondc`, `Matrix4dc`) — всегда передавайте свежий `new Vector3d()` как destination.
- Не инстанцируйте `ShipTeleportDataImpl` напрямую — используйте `ValkyrienSkiesMod.getVsCore().newShipTeleportData(...)` (возвращает `org.valkyrienskies.core.internal.ShipTeleportData`) и вызывайте `world.teleportShip(ship, teleportData)` на `VsiServerShipWorld`.
- В `PhysShip` методы `applyWorldForce(force, pos)` и `applyModelForce(force, pos)` принимают **non-null** позицию (в отличие от `GameToPhysicsAdapter`). Для приложения силы в центр масс передавайте `physShip.getTransform().getPositionInWorld()` или `physShip.getTransform().getPositionInShip()`.
- Коллбэк `GameToPhysicsAdapter.addJoint(joint, 0, callback)` выполняется в **60 Hz physics thread** — обязательно перенаправляйте его в `level.getServer().execute(...)`, если нужно обращаться к состоянию мира Minecraft.
