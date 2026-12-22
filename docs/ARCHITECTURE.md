# Архитектура FrontMine (Minecraft 1.20.1 Forge + Valkyrien Skies 2.4.x)

## 1. Модель потоков (критически важно для VS 2)

В связке Minecraft Forge + Valkyrien Skies 2 работают три разных потока. Нарушение границ между ними ведёт к гонкам данных, `ConcurrentModificationException` или крашам физического движка.

| Поток | Что здесь выполняется | Что разрешено / запрещено |
|---|---|---|
| **Server Game Thread** (20 TPS) | Тики мира Minecraft, `BlockEntity`, `Entity`, команды, сетевые C2S-хендлеры (`ctx.enqueueWork`), сборка кораблей (`ShipAssembler`). | Можно читать/менять `ServerLevel`, ставить силы через `GameToPhysicsAdapter` или класть команды в потокобезопасную очередь `PhysObjectAttachment`. |
| **VS2 Physics Thread** (60 Hz) | `ShipPhysicsListener.physTick`, `BlockEntityPhysicsListener.physTick`, `EntityPhysicsListener.physTick`, коллбэки `gtpa.addJoint(...)`. | **ЗАПРЕЩЕНО** обращаться к `Level`, `BlockState`, `Entity`, `ForgeConfigSpec` напрямую! Читать только `PhysShip`, `PhysLevel`, `volatile`/atomic поля и `ConcurrentLinkedQueue`. |
| **Client Render Thread** | Рендер, HUD, ввод, `ClientShip.getRenderTransform()`. | Строго изолировано в пакете `com.physmod.client`. Никаких импортов `net.minecraft.client.*` в common/server-классах! |

## 2. Строгое разделение сторон (Physical Client / Dedicated Server)

- Весь код рендеринга, моделей, частиц и клиентских ивентов размещается **только** в `com.physmod.client.*` и регистрируется через `@Mod.EventBusSubscriber(..., value = Dist.CLIENT)` или через `DistExecutor.safeRunWhenOn(Dist.CLIENT, ...)`.
- `PhysMod.java`, `physics/*`, `network/*`, `registry/*`, `command/*` не имеют права импортировать `net.minecraft.client.*`.

## 3. Слои кодовой базы

1. **`com.physmod.physics`** — единственная точка соприкосновения с VS2 API:
   - `VsBridge` — фасад для запросов кораблей, преобразования координат `world <-> ship`, сборки физических объектов (`ShipAssembler`), применения импульсов через `GameToPhysicsAdapter` и телепортации через `ValkyrienSkiesMod.getVsCore().newShipTeleportData(...)`.
   - `PhysObjectCore` — версионно-нейтральное ядро attachment (персистентное демпфирование + потокобезопасная очередь сил); горячий тик использует только общий словарь из шести legacy-методов `PhysShip` (идентичны в 2.3 и 2.4). `PhysObjectAttachment` — final-наследник core + `ShipPhysicsListener` для 2.4 (класс `final`, регистрируется через `ValkyrienSkies.api().registerAttachment(builder.key(...).build())` в `FMLCommonSetupEvent#enqueueWork`); на 2.3 тот же core персистится через `saveAttachment` и тикается через `ShipForcesInducer`-прокси. Оба пути выбираются compat-слоем.
   > Двойная совместимость с VS 2.3 (`ShipForcesInducer`/constraints) достигается через compat-слой `com.physmod.physics.compat` — см. `VS2_23_COMPAT.md` §4; приведённые здесь 2.4-API — baseline-путь.
   - `PhysJointHelper` — создание и удаление PhysX-совместимых соединений VS 2.4 (`VSDistanceJoint`, `VSRevoluteJoint`, и др.) через `GameToPhysicsAdapter`.
   - `PhysBlockStateInfoProvider` — хук для динамической массы/типов блоков (статические массы задаются датапаком в `data/frontmine/vs_mass/*.json`).
2. **`com.physmod.registry`** — все `DeferredRegister` с использованием `ForgeRegistries` и `Registries` (1.20.1).
3. **`com.physmod.network`** — `SimpleChannel` с версией протокола `"1"`. Все пакеты обязаны валидировать отправителя, дистанцию, `level.hasChunkAt(...)` и значения чисел (`Double.isFinite`) перед применением.
4. **`com.physmod.config`** — разделённые `COMMON` (лимиты сборки и максимальной силы) и `CLIENT` (debug-визуализация) конфиги.
5. **`com.physmod.datagen`** — Forge 1.20.1 `GatherDataEvent` провайдеры, пишущие в `src/generated/resources` (с соблюдением множественных путей 1.20.1: `loot_tables/`, `tags/blocks/`, `tags/items/`).

## 4. Правила зависимостей Gradle

- `org.valkyrienskies:valkyrienskies-120-forge` подключается через `fg.deobf(...)` с обязательным `{ transitive = false }`, потому что POM VS2 публикует его runtime-зависимости совместимости (Create, Mekanism, CC:Tweaked и т.д.).
- `org.valkyrienskies.core:{api,util,internal}` подключаются как `compileOnly` с `{ transitive = false }` и версией `vs_core_version`, **строго совпадающей** с POM целевой версии `valkyrienskies-120-forge`. В runtime эти артефакты и `joml-primitives` уже встроены в JAR VS2 через Jar-in-Jar.
- `thedarkcolour:kotlinforforge` обязателен для dev-запусков (`runClient`/`runServer`), даже если сам FrontMine написан полностью на Java — без него VS2 не сможет запуститься.
