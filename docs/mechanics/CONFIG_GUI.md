# FrontMine — in-game GUI редактирования SERVER-конфига (раунд 7, v0.1.6)

Полноценный runtime-редактор `frontmine-server.toml` из игры. Работает на **dedicated multiplayer**
(OP level 2) и в **singleplayer / опубликованном LAN** (хост integrated-server, OP не нужен).
Механики Rope/PUNCH/HANDLE/PUSH/Ambient и существующий config-pipeline (`bake`/`pushToClients`/
`REMOTE_APPLY`) **не менялись** — GUI только добавляет удобный клиентский путь правки того же файла.

## Точки открытия
| Способ | Механизм |
|---|---|
| **Mods → FrontMine → Config** | `PhysModClient.onClientSetup` → `ModLoadingContext.registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory, (mc, parent) -> new ServerConfigScreen(parent))`. `Done` возвращает на родительский экран (список Mods). |
| **`/fmconfig`** / **`/frontmine-config`** | Клиентская команда (`RegisterClientCommandsEvent`, `Dist.CLIENT`). **Отложенное открытие**: команда лишь взводит флаг `pendingOpen`, экран открывается на следующем `TickEvent.ClientTickEvent` END (`ClientConfigScreenOpener`). |

> **Ловушка ChatScreen (проверено):** клиентская команда выполняется синхронно внутри
> `ChatScreen.keyPressed`, после чего ChatScreen СРАЗУ вызывает `minecraft.setScreen(null)`. Прямое
> открытие (или `Minecraft.tell(...)`, который на main-thread выполняется синхронно) было бы мгновенно
> закрыто. Поэтому используется паттерн отложенного открытия (Create `ScreenOpener`). Mods→Config
> factory этого не требует (ChatScreen не участвует).

## Реестр ключей — `com.physmod.config.ServerConfigRegistry`
Статическая `Map<String, ConfigEntry>` (path → метаданные) на **все 49 ключей**: physics 5, punch 5,
handle 9, rope 16, push 7, ambientPlay 7. Типы только **BOOLEAN / INT / DOUBLE** (в SERVER-спеке нет
String/List/Enum). Метаданные читаются из построенной спеки без рефлексии:
- `SPEC.getSpec().get(pathList)` → `ForgeConfigSpec.ValueSpec`;
- `ValueSpec.getClazz()` → тип; `getRange()` → `Range.getMin()/getMax()` (публичные в Forge 47.4.2);
- `ValueSpec.getComment()` → **полный комментарий** (Forge сам дописывает «Range: …») для tooltip;
- `ConfigValue.getDefault()` → дефолт; `step` задаётся при регистрации (шаг слайдера).

`ConfigEntry.live()` = `SPEC.isLoaded() ? value.get() : defaultValue` — безопасно до загрузки
(главное меню): `ConfigValue.get()` кидает `IllegalStateException` в dev при `!isLoaded()`, поэтому
используется guard. `ConfigEntry.coerce(raw)` валидирует finite + clamp к range и приводит к
Boolean/Integer/Double (INT округляется, DOUBLE точный, BOOLEAN порог 0.5).

## Сеть — `com.physmod.network.C2SUpdateServerConfigPacket`
- `ConfigEdit(String path, byte type, double value)`; boolean = 1.0/0.0. Лимиты: **≤64 правок**,
  путь **≤128 символов** (decode ограничивает аллокацию до чтения). Регистрация в `ModNetwork.register()`
  (ID 9, после `S2CServerConfigSyncPacket`); protocol канала не менялся.
- `handle`: `enqueueWork` (server thread) → `sender = ctx.getSender()` →
  **`ServerConfigEditor.canEdit`** = `sender.hasPermissions(2)` **ИЛИ**
  `(!server.isDedicatedServer() && server.isSingleplayerOwner(sender.getGameProfile()))` →
  **`tryEdit`** per-player cooldown **10 тиков** (game time; очистка на logout / server start через
  `ModCommonEvents`). Нет прав → chat `message.frontmine.config.gui.no_permission`; cooldown →
  `…cooldown`; успех → `…applied` (N ключей); нечего применять → `…nothing`; ошибка записи → `…failed`.

### Атомарное применение — `ServerConfigEditor.applyBatch` (ОДНА запись на батч)
```
ModConfig config = ConfigTracker.INSTANCE.fileMap().get("frontmine-server.toml");   // spec == SPEC
CommentedConfig data = config.getConfigData();                                       // single read
CommentedConfig working = InMemoryCommentedFormat.defaultInstance().createConfig(LinkedHashMap::new);
// ГЛУБОКАЯ копия: каждый leaf-ключ реестра + его комментарий + комментарии секций копируются явно.
// (Config.putAll — ПООВЕРХНОСТНЫЙ valueMap().putAll(), проверено по байткоду: он разделил бы
//  секционные subconfig'и с авторитетными данными, и working.set(path,…) мутировал бы live-конфиг —
//  поэтому НЕ используется.)
for (edit : edits) { entry = registry.get(path); проверить type; typed = entry.coerce(value);
                     working.set(entry.pathList(), typed); }
try (BufferedWriter w = Files.newBufferedWriter(config.getFullPath())) {
    new TomlWriter().write(working, w);                                              // ОДИН раз
}
```
Комментарии копируются **verbatim** из авторитетных данных → Forge `correct()` не видит расхождений →
**нет повторной перезаписи** файла (один watcher-reload / один broadcast). Существующий `FileWatcher`
подхватывает изменение → `load()` → `afterReload()` → `ModConfigEvent.Reloading` → `PhysModServerConfig.bake()`
→ `pushToClients()` рассылает `S2CServerConfigSyncPacket` всем игрокам. Никаких per-key autosave-циклов
и прямого `ConfigValue.set`.

## Клиентский GUI — `com.physmod.client.gui.ServerConfigScreen extends Screen`
Тёмная тема по эталону `SoundPlayerScreen`: панель `0xF0202020`, рамка `0xFF6A6A6A`, стандартный
`this.font`, `Component.translatable` везде.
- **Шапка**: заголовок + статус-баннер (не в мире → read-only дефолты; в мире без OP → read-only;
  в мире с OP/хост → «изменения применяются мгновенно ко всем игрокам»), `EditBox` поиска.
- **Вкладки**: All / Physics / Punch / Handle / Rope / Push / Ambient Play; при поиске — «All».
- **Список**: `ObjectSelectionList<ConfigRow>` (скролл, `setRenderBackground(false)`), строка ~38px:
  локализованное имя + подстрочник `[min .. max]`, tooltip с полным комментарием спеки при наведении;
  Boolean → `CycleButton` (ON/OFF), Int/Double → `AbstractSliderButton` (шаг) + `EditBox` (точный ввод);
  кнопка **Reset** к дефолту; **dirty**-индикация (подсветка + `*`).
- **Подвал**: **Save & Apply** (один C2S-батч со всеми dirty), **Discard** (сброс к серверным значениям),
  **Done**; статус («N несохранённых» / «Применение…» / «Применено» / «Актуально» / «Только чтение»).
- **Синхронизация**: в `tick()` не-dirty строки reconciliруются с `ConfigEntry.live()`; dirty-строки
  сбрасываются, когда сервер подтвердил значение (после save → write → S2C → `bake`). Таймаут подтверждения
  100 тиков — отклонённая правка не оставляет статус «Применение…» навсегда (chat-feedback объясняет причину).
- **КРИТИЧНО для 1.20.1**: override `mouseDragged` делегирует button-0 драг focused-виджету
  (паттерн `SoundPlayerScreen:117-125`) — иначе драг слайдера/скроллбара не работает. `ConfigRow`
  реализует `ContainerEventHandler`, чтобы встроенные виджеты получали ввод через фокус-делегацию списка
  (проверено по байткоду: `AbstractSelectionList.mouseDragged` сначала делегирует focused-записи).

## Права и read-only
| Ситуация | Баннер | Редактирование |
|---|---|---|
| Главное меню / нет мира | «Нет подключения… дефолты» | read-only |
| В мире, не OP (dedicated) | «Только чтение (нужен OP level 2)» | read-only |
| В мире, OP level 2 | «Подключено (OP)…» | да |
| Хост singleplayer / LAN | «Подключено (OP)…» | да (без OP) |

Клиентский gate: `mc.level != null && mc.player != null && (mc.hasSingleplayerServer() || mc.player.hasPermissions(2))`.
Серверный gate независим (см. выше) — клиентский read-only лишь UX, сервер всё равно перепроверяет права.

## Lang
`en_us.json` + `ru_ru.json` — строгий parity (191/191 ключей): GUI-хром (`gui.frontmine.server_config.*`),
7 секций, **49 имён ключей** (`gui.frontmine.server_config.key.<path>`), статусы, кнопки, feedback
(`message.frontmine.config.gui.*`). Комментарии/диапазоны в tooltip берутся из спеки, не дублируются в lang.

## Верификация
- `.\gradlew.bat build` — **BUILD SUCCESSFUL** (JDK 17 toolchain). jar `frontmine-forge-1.20.1-0.1.6.jar`
  (main == -all, SHA-256 идентичны), новые классы на месте, lang parity 191/191, `mods.toml version="0.1.6"`.
- API сверен по байткоду Forge 47.4.2 (`ForgeConfigSpec.ValueSpec/Range`, `ModConfig`, `ConfigTracker`)
  + NightConfig 3.6.6 (`CommentedConfig`, `InMemoryCommentedFormat`, `TomlWriter`, shallow `Config.putAll`).
- **Открыто (за пользователем):** runtime-smoke в игре — dedicated (OP правит → все клиенты получают
  новые значения), singleplayer/LAN host (правка без OP), read-only без прав, драг слайдера, поиск/вкладки,
  Reset/Discard, атомарность (один `RELOADED`-лог на батч). Docker bind-mount inotify может не доставлять
  watcher-событие (тогда правка применится после рестарта — существующее ограничение окружения, не GUI).