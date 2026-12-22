# FrontMine Server Mod

Серверный мод FrontMine для **Minecraft 1.20.1 (Forge)**: физика **Valkyrien Skies 2** (rigid bodies / ships, силы, импульсы, joints), верёвки/ручки и звук/эмбиент (авто-доставка саундпака). До v0.1.1 назывался PhysMod; с v0.1.2 **modid `frontmine` ВЕЗДЕ** (namespace ресурсов, конфиги, jar, mixin, команды); Java-пакеты/классы остались `com.physmod`/`PhysMod*` как внутренние идентификаторы. Политика версий: `docs/VERSIONING.md`.

## Технический стек

| Компонент | Версия |
|---|---|
| Minecraft | `1.20.1` |
| Forge | `47.4.2` (совместимость: `[47.2.0,)`) |
| Java | `17` (настроено через Gradle Toolchain) |
| Gradle Wrapper | `8.8` (ForgeGradle `[6.0,6.2)` + MixinGradle `0.7.+`) |
| Valkyrien Skies 2 | `2.4.11` (совместимость: `[2.4.0,)`) |
| VS Core (`api`/`util`/`internal`) | `1.1.0+cf208d8b56` |
| Kotlin for Forge (runtime для VS2) | `4.11.0` |
| JOML Primitives | `1.10.0` |

## Быстрый старт

Сборка использует **Gradle Wrapper** и автоматически требует **Java 17** через `java.toolchain`.

```powershell
# Проверка компиляции (включая резолвинг Forge 1.20.1 + VS 2.4.11)
.\gradlew.bat compileJava

# Полная сборка JAR (с reobfJar и Mixin refmap)
.\gradlew.bat build

# Запуск клиента Minecraft с загруженными FrontMine + Valkyrien Skies 2 + KotlinForForge
.\gradlew.bat runClient

# Запуск выделенного сервера (--nogui)
.\gradlew.bat runServer

# Генерация ресурсов и датапаков в src/generated/resources
.\gradlew.bat runData
```

> Если в системе по умолчанию активна Java 21+, можно либо положиться на Gradle Toolchain (если JDK 17 уже установлен в `~/.gradle/jdks` или системе), либо явно указать `JAVA_HOME` на JDK 17 перед запуском.

## Структура проекта

```text
G:\PhysMod
├── build.gradle                     # ForgeGradle 6 + MixinGradle + зависимости VS2 2.4.11
├── gradle.properties                # Версии MC, Forge, VS2, VS-Core, KFF и метаданные мода
├── settings.gradle                  # Репозитории плагинов (Forge, Sponge, Parchment, Foojay)
├── gradlew / gradlew.bat            # Gradle Wrapper 8.8
├── docs/
│   ├── ARCHITECTURE.md              # Архитектура, многопоточность VS2, Client/Server правила
│   └── VS2_API_REFERENCE.md         # Справочник по актуальному API Valkyrien Skies 2.4.x
└── src/main/
    ├── java/com/frontmine/
    │   ├── PhysMod.java             # @Mod entrypoint, регистрация шин, конфигов, VS2 attachments
    │   ├── client/                  # Строго клиентский код (Dist.CLIENT)
    │   ├── command/                 # Команды /frontmine (/fm): physics status|inspect, sound …
    │   ├── config/                  # ForgeConfigSpec (Common & Client)
    │   ├── datagen/                 # Провайдеры генерации моделей, рецептов и тегов (1.20.1)
    │   ├── event/                   # Общие обработчики событий MinecraftForge.EVENT_BUS
    │   ├── mixin/                   # Пакет для Sponge Mixin (frontmine.mixins.json)
    │   ├── network/                 # Forge SimpleChannel (ModNetwork)
    │   ├── physics/                 # Слой интеграции с VS 2.4.x (VsBridge, Attachment, Joints, Mass)
    │   └── registry/                # DeferredRegister для блоков, BE, предметов, сущностей, вкладок, звуков
    └── resources/
        ├── META-INF/mods.toml       # Метаданные Forge 1.20.1 с обязательной зависимостью valkyrienskies
        ├── pack.mcmeta              # pack_format = 15 (MC 1.20.1)
        ├── frontmine.mixins.json      # Конфигурация Mixin
        ├── assets/frontmine/          # Клиентские ресурсы (lang, models, blockstates, textures, sounds)
        └── data/frontmine/            # Серверные данные (loot_tables, recipes, tags, vs_mass)
```

## Команды в игре

Корень **`/frontmine`**, короткий алиас **`/fm`** (уровень прав 2):
- `/fm physics status` — ID измерения VS2 и количество загруженных/всех физических объектов.
- `/fm physics inspect` — инспекция объекта в точке взгляда или под ногами (ID, slug, масса, `static`, мировые координаты).
- `/fm physics config` — живые значения SERVER-конфига + авторитетный путь файла + mtime + `isCorrect`.
- `/fm sound scan|reload|list|status` — авто-доставка звука: перескан библиотеки, принудительная пересборка+рассылка, каталог треков, состояние HTTP/пака/доставки.
- **`/fmconfig`** (алиас **`/frontmine-config`**) — клиентская команда: открывает in-game GUI редактирования SERVER-конфига (см. ниже).

Legacy-корень **`/physmod`** УДАЛЁН в v0.1.2 (полный ребрендинг): скрипты, макросы и smoke-harness'ы должны использовать `/frontmine` или `/fm` (`physics status|inspect`, `sound scan|reload|list|status`).

## In-game GUI редактирования SERVER-конфига (v0.1.6, раунд 7)

Полноценный runtime-редактор **`frontmine-server.toml`** прямо из игры — работает и на **dedicated multiplayer**, и в **singleplayer / опубликованном LAN**. Открывается двумя способами:
- **Mods → FrontMine → Config** (Forge `ConfigScreenFactory`);
- клиентская команда **`/fmconfig`** / **`/frontmine-config`** (отложенное открытие на следующем клиентском тике — обход ловушки `ChatScreen`, который сразу закрывает экран).

Возможности (`com.physmod.client.gui.ServerConfigScreen`, тёмная тема по эталону `SoundPlayerScreen`):
- **Все 49 ключей** SERVER-конфига (physics 5 / punch 5 / handle 9 / rope 16 / push 7 / ambientPlay 7) в скроллируемом списке с вкладками секций и поиском по имени/пути.
- Строка: локализованное имя + подстрочник диапазона `[min .. max]`, **tooltip с полным комментарием из спеки** при наведении; Boolean → `CycleButton` (ON/OFF), Int/Double → `AbstractSliderButton` (шаг) + `EditBox` (точный ввод); кнопка **Reset** к дефолту; индикация **dirty** (несохранённое изменение).
- Подвал: **Save & Apply** (шлёт один C2S-батч со всеми dirty), **Discard** (сброс к серверным значениям), **Done**; статус-строка («N несохранённых» / «Применение…» / «Применено» / «Актуально»).
- **Баннер прав**: не в мире → read-only дефолты; в мире без OP → read-only; в мире с OP (или хост integrated-server) → редактирование.

Сеть и применение (`com.physmod.network.C2SUpdateServerConfigPacket` + `com.physmod.config.ServerConfigEditor`):
- C2S-батч ≤64 правок, путь ≤128 символов; сервер проверяет **OP level 2** (`hasPermissions(2)`, как у `/fm`) **или хоста integrated-server** (`!isDedicatedServer() && isSingleplayerOwner(...)`), per-player cooldown **10 тиков**.
- **Атомарное применение**: глубокая копия авторитетных данных + комментариев в свежий `CommentedConfig`, coerce/clamp каждого значения через реестр, **ОДНА запись** `TomlWriter` в `frontmine-server.toml`. Существующий `FileWatcher` → `load()` → `ModConfigEvent.Reloading` → `bake()` → `pushToClients()` сам рассылает новый конфиг всем игрокам (`S2CServerConfigSyncPacket`). GUI reconciliрует не-dirty строки с живыми значениями и сбрасывает dirty после подтверждения сервером.
- Реестр ключей (`com.physmod.config.ServerConfigRegistry`) читает type/range/default/comment прямо из построенной спеки (`ValueSpec.getRange()/getComment()/getClazz()`, публичные в Forge 47.4.2) — без рефлексии и без дублирования текста.

Подробности: `docs/mechanics/CONFIG_GUI.md`.
