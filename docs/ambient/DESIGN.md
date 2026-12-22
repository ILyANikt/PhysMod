# Custom Ambient (FrontMine) — архитектура и план реализации (Фаза 5)

> ⚠️ **УСТАРЕЛ (рефактор 2026-12-01): ресурспак-доставка УДАЛЕНА.** Актуальная схема — manifest-sync без ресурспака
> (`frontmine/audio/` сервер+клиент, S2C manifest + HTTP `/files`, AutoModpack mirror, все форматы через клиентский
> javax.sound). См. **docs/ambient/HYBRID_DESIGN.md**. Этот файл сохранён как исторический дизайн фаз 5.1/5.2
> (зоны/жезл/GUI/гейты/режимы по-прежнему актуальны; ResourcePackBuilder/PackDeliveryManager/AmbientSounds/транскод — нет).

> Платформа: Forge 1.20.1, Java 17. Server-authoritative. Пакет `com.physmod.ambient`. Независим от VS2-физики.
> Требования пользователя: гибрид-звук, **авто-доставка звуков сервер→клиент** (при входе + при пополнении для всех), составные зоны (add/cut), ВСЕ фичи (гейты время/погода, loop/shuffle/play-once+skip, позиционное аудио+окклюзия, per-player resume), жезл+GUI.
> Исследования: оригинал Screamix1/CustomAmbient (проще маркетинга; переизобретаем, не копируем — license ARR/LGPLv3 расхождение); API доставки Forge 1.20.1 (verified). Lemma: m3b44f3e763c7, mfda642e81a91, m3b57fea011e7.

## 1. Подсистемы и пакеты
```
com.physmod.ambient
├── pack/      SoundLibrary, ResourcePackBuilder, PackHttpServer, PackDeliveryManager  (авто-доставка)
├── sound/     AmbientSounds (unregistered SoundEvent catalog + Holder.direct), SoundCatalog
├── zone/      AmbientZone (AABB + CSG), ZoneSet (add/cut), ZoneMembership
├── content/   SoundPlayerBlock/BE, SoundConfiguratorItem (wand)
├── play/      PlaybackEngine (per-player state machine), PlayerAmbientState, Gates, PlaylistMode
├── menu/      SoundPlayerMenu, SoundPlayerScreen (client), ContainerData
├── network/   AmbientNetwork (SimpleChannel), C2S/S2C packets
└── client/    AmbientClient (highlight particles fallback, companion-hook)  [Dist.CLIENT]
```

## 2. Подсистема авто-доставки звука (КЛЮЧЕВОЕ требование) — `pack/` + `sound/`
**SoundLibrary**: серверная папка `config/frontmine/ambient/sounds/*.ogg` + метаданные (id, category, mono/stereo, stream, attenuation, duration). Админ кладёт .ogg → библиотека сканируется. **Решение (v1): только OGG Vorbis, БЕЗ ffmpeg-зависимости.** WAV/MP3 не поддерживаются сервером (ванильный клиент не умеет их проигрывать); админ конвертирует внешним инструментом (Audacity/ffmpeg) до помещения в папку. Произвольные WAV/MP3 без конвертации — компаньон 5.3.
**LibraryWatcher (auto-delivery, ключевое требование)**: `java.nio.file.WatchService` на папке библиотеки; daemon-поток, ENTRY_CREATE/MODIFY/DELETE (`*.ogg`/`*.json`) и OVERFLOW → дебаунс → `PackDeliveryManager.requestRebuild()` (server-thread-safe). Lifecycle: start на `ServerStartedEvent`, stop на `ServerStopped/AboutToStart` (close watcher + interrupt потока, без утечек при смене мира). Конфиг `[ambient] watchEnabled` (default true). Делает авто-доставку полностью автоматической: новый OGG в папке → rebuild + рассылка всем онлайн без команд.
**ResourcePackBuilder**: генерирует zip (`ZipOutputStream`): `pack.mcmeta` (pack_format **15**), `assets/frontmine/sounds.json` (каждый файл → событие `frontmine:ambient/<id>`, `stream:true` для музыки, `attenuation_distance`), `assets/frontmine/sounds/ambient/<id>.ogg`. SHA-1 zip (`MessageDigest SHA-1`, lowercase hex 40).
**PackHttpServer**: `com.sun.net.httpserver.HttpServer` (JDK jdk.httpserver), read-only раздача фиксированного zip (`Content-Type application/zip`, точный Content-Length), порт из конфига, неугадываемый токен в пути. Прямая ссылка без редиректов.
**PackDeliveryManager**: при `PlayerLoggedInEvent` → `ServerPlayer.sendTexturePack(url, hash, required, prompt)`; при изменении библиотеки → rebuild zip+hash → рассылка `server.getPlayerList().getPlayers()`. Дебаунс обновлений (повторный confirm-screen у PROMPT-policy). required из конфига (kick при отказе). Лимит пака **250 MiB**.
**AmbientSounds**: каталог **unregistered** `SoundEvent` (`SoundEvent.createVariableRangeEvent(id)`) + `Holder.direct` для playback. **ЗАПРЕЩЕНО писать в Forge-реестр `SOUND_EVENTS`**: реестры frozen после RegisterEvent и SOUND_EVENTS network-synced → серверные записи разорвали бы Forge-клиентов на handshake. Реализация (verified): никаких записей в реестр, playback через `Holder.direct(soundEvent)` (wire varint 0 + inline SoundEvent) — работает для ванильных И Forge-клиентов. id события == sounds.json ключ (клиентский реестр из доставленного пака).
> Ванильный клиент: mono OGG = позиционный 3D (OpenAL панорама+затухание), stereo = uniform (музыка). `stream:true` лимит 4 инстанса.
> **Радиус слышимости (аудит 5.2 W2, исправлено):** прежний claim «радиус через fixed range/attenuation_distance» НЕВЕРЕН: каталог использует `SoundEvent.createVariableRangeEvent(id)` — у него НЕТ fixed range; `attenuation_distance` в sounds.json меняет КРИВУЮ затухания, а не радиус cull'а. Ванильный клиент отбрасывает сам СТАРТ звука дальше **16 блоков** от origin пакета (volume cap 1.0 → слышимый радиус ≈ 16·volume блоков). Прагматичное дизайн-решение: **stereo/uniform музыка шлётся с origin = позиция игрока** (zone-wide: играет по всей зоне, теряет 3D-направление); **позиционный mono остаётся от anchor** — радиус старта 16 блоков, а `maxSoundDistance` — только серверный envelope (`1−dist/maxDist`) ВНУТРИ этого радиуса, он НЕ расширяет радиус cull'а. Точное решение (per-player origin/seek) — компаньон 5.3. Volume≤0 → пакет НЕ шлётся, цель считается finished до повторного входа в зону (аудит S5).

## 3. Зоны — `zone/` + `content/`
**AmbientZone**: AABB (6 double). **ZoneSet**: add = append (union «contains в любом»); cut = 6-box CSG декомпозиция A\B (left/right полные Y,Z; bottom/top X обрезан; front/back X,Y обрезаны) — алгоритм оригинала. Членство = точка ног игрока `AABB.contains`.
**Хранение**: BE-attached NBT (`Zones` ListTag) как оригинал, ИЛИ SavedData per-dimension если зоны переживают блок. Решение: BE-attached (проще, привязка к Sound Player). Синхронизация клиенту через `getUpdateTag`/`sendBlockUpdated`.
**SoundConfiguratorItem (wand)**: NBT LinkedPos/Pos1/Mode(0 add/1 remove). Серверный `useOn`: sneak+ПКМ по SoundPlayer → link; ПКМ блок1 → Pos1; ПКМ блок2 → AABB(min,max+1) → mutate BE напрямую (без C2S no-op бага оригинала); sneak+колесо → Mode. Подсветка для ванильных клиентов — `ServerLevel.sendParticles` (Dust/EndRod по рёбрам AABB); клиентский line-рендер опционально.
**SoundPlayerBlock/BE**: BaseEntityBlock, use → `NetworkHooks.openScreen`; BE хранит zones + playlist-конфиг + volume + fadeMode.

## 4. Playback engine — `play/` (инверсия оригинала: серверный)
**PlaybackEngine**: `PlayerTickEvent` (END) → для каждого игрока: определить зону (membership) → гейты (`level.getDayTime()%24000`, `isRaining/isThundering`) → per-player **PlayerAmbientState** (текущая зона, трек, seed shuffle, тик старта, fade) → play/stop.
**Режимы**: LOOP (перезапуск по известной длительности трека), SHUFFLE (seeded RNG), PLAY_ONCE, SKIP (C2S). 
**Позиционное аудио**: distance attenuation (линейно `1−dist/maxDist`, heightFade), uniform (stereo). Передавать volume в `ClientboundSoundPacket`; pan автоматом OpenAL для mono. **Origin (W2):** stereo/uniform → позиция игрока (zone-wide, ванильный start-cull 16 блоков от origin не глушит дальнюю часть зоны); mono → anchor проигрывателя (радиус старта 16 блоков; `maxSoundDistance` = envelope внутри радиуса, см. §2). Fade-out при выходе зоны (~1.25с, decrement volume per tick → stop; stepped stop+restart сохраняет origin-семантику). Окклюзия: грубо серверный `level.clip()` raycast → scale volume (честная — компаньон).
**Play/stop**: `ClientboundSoundPacket(Holder.direct(soundEvent), SoundSource.AMBIENT/RECORDS, x,y,z, volume, pitch, seed)`; stop → `ClientboundStopSoundPacket(ResourceLocation, SoundSource)`. Кастомные S2C play-пакеты не нужны для ванили.
**Per-player resume**: ваниль не умеет seek → аппроксимация «с начала»; точный resume — **компаньон** (deferred).

## 5. GUI — `menu/`
`SoundPlayerMenu` (`IForgeMenuType.create` + `NetworkHooks.openScreen`), `ContainerData` (int; float масштабировать). `SoundPlayerScreen` (client): список треков библиотеки, volume slider, fadeMode toggle, playlist-конфиг (режим, гейты). Изменения → C2S UpdateConfig. Валидация отправителя (права, дистанция, размер зоны) — добавить (в оригинале нет).

## 6. Сеть — `network/`
`AmbientNetwork` SimpleChannel (protocol "1"). C2S: UpdateConfig(pos, playlist/volume/fadeMode/gates), WandArea(pos, AABB, remove), SkipTrack(pos). S2C: Stop (или ванильный stop), LibrarySync (каталог треков для GUI), PackStatus. enqueueWork + setPacketHandled + валидация.

## 7. Клиентский компаньон (гибрид, DEFERRED — отдельная итерация)
Для per-player resume (seek), честной окклюзии, произвольных WAV/MP3 без конвертации. Отдельный client-mod или optional component. Авто-accept resource pack. Проектируется позже.

## 8. План подфаз (последовательно, gate: build + forge-reviewer)
- **5.1 — Доставка звука** (`pack/`+`sound/`): SoundLibrary, ResourcePackBuilder, PackHttpServer, PackDeliveryManager, AmbientSounds (unregistered catalog + Holder.direct, без записи в Forge-реестр), конфиг (порт/url/required), команды админа (`/fm sound reload/scan`). Foundation.
- **5.2 — Зоны + контент + playback + GUI** (`zone/`+`content/`+`play/`+`menu/`+`network/`): CSG-зоны, wand, SoundPlayer BE, PlaybackEngine (гейты/режимы/позиционное/fade), GUI, пакеты. Использует 5.1.
- **5.3 — Компаньон** (deferred, по запросу): resume/окклюзия/произвольные файлы.

## 9. Ключевые API-факты (verified, Forge 1.20.1)
- `ClientboundResourcePackPacket(String url, String hash, boolean required, @Nullable Component prompt)`; `ServerPlayer.sendTexturePack(url, hash, required, prompt)`. UUID появился в **1.20.3** (не 1.20.2).
- Клиент кэш `<gameDir>/server-resource-packs/<hash>`; тот же hash → без re-download; новый hash → reload. Per-server policy PROMPT/ENABLED/DISABLED (ванильного silent auto-accept нет). Лимит 250 MiB.
- `SoundEvent.createVariableRangeEvent(ResourceLocation)` / `createFixedRangeEvent(id, float)` (конструктор private). Forge-реестр `ForgeRegistries.SOUND_EVENTS`.
- `ClientboundSoundPacket(Holder<SoundEvent>, SoundSource, double x,y,z, float volume, float pitch, long seed)`; для кастомных — `Holder.direct`. Volume cap 1.0, pitch 0.5–2.0.
- sounds.json: `assets/<ns>/sounds.json`, ключи без префикса, `name:"<ns>:<path>"` без .ogg, `stream`, `attenuation_distance`, `subtitle`. Невалидная запись → игнор всего sounds.json. OGG vorbis only.
- `HttpServer.create(InetSocketAddress, backlog)` (jdk.httpserver, Java 17). pack_format 15. SHA-1 lowercase hex 40.
- `PlayerEvent.PlayerLoggedInEvent` (MinecraftForge.EVENT_BUS), fired в конце placeNewPlayer (PLAY-фаза).

## 10. Открытые решения (уточнить при реализации)
- HTTP порт/URL по умолчанию; required pack default (рекоменд false чтобы не кикать).
- Конвертация WAV/MP3→OGG: **РЕШЕНО — только OGG в v1, без ffmpeg-зависимости** (внешняя конвертация админом; произвольные файлы = компаньон 5.3).
- Авто-доставка при пополнении: **РЕШЕНО — LibraryWatcher (WatchService) + дебаунс requestRebuild**, конфиг `watchEnabled` (default true).
- Зоны: BE-attached (выбрано) vs SavedData.
- Окклюзия v1: грубый серверный clip (да/нет).
