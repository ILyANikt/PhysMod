# Custom Ambient — профиль и план переизобретения (будущее)

> **Актуальная схема (рефактор 2026-12-01): РЕСУРСПАК УДАЛЁН ПОЛНОСТЬЮ.** Все клиенты модовые. Серверная и клиентская
> библиотека = `frontmine/audio/` (server working dir / client game-dir). Доставка = S2C **manifest** (id/ext/size/sha1)
> при заходе + broadcast при изменении / `/fm sound reload`, HTTP-докачка оригиналов `/files/<token>/<id>.<ext>`,
> AutoModpack-зеркало `host-modpack/main/frontmine/audio/`. ВСЕ форматы (WAV/MP3/FLAC/OGG) играет клиентский javax.sound
> движок; транскод (ffmpeg/jVorbisEnc) удалён. Зоны — на тысячи блоков (`maxZoneSpan` 4096/65536, членство = точка ног в
> AABB, stereo uniform). Детали: **docs/ambient/HYBRID_DESIGN.md** (переписан). Ниже — исторический профиль/план
> (ресурспак-пункты УСТАРЕЛИ, сохранены как исторический контекст).
> Статус ядра: зоны/жезл/GUI/гейты/режимы реализованы (5.1/5.2); клиентский javax.sound + manifest-sync РЕАЛИЗОВАНЫ
> (build ✅, статусы фаз в PHASE_STATE.md не менялись до forge-reviewer).
> Источник механик: Screamix «Custom Ambient» (CurseForge `custom-ambient`). Лицензия оригинала: **LGPLv3**, исходники публичны (zip-дампы `Screamix1/CustomAmbient`).

## Важная поправка к исходной посылке
Мод **НЕ** является «неподходящим по лоадеру»: у него есть сборка **Forge 1.20.1**, и он работает и на клиенте, и на сервере. Реальные ограничения для server-only цели:
- обязательная установка клиентского мода каждым игроком;
- кастомные аудиофайлы (WAV/OGG/MP3) должны лежать **локально на диске каждого игрока** (`Screamixmods/sounds/`);
- воспроизведение, панорамирование, окклюзия и per-player resume — целиком клиентские;
- ванильный клиент **не может** проигрывать произвольные MP3/OGG.

## Что делает оригинал
- Зоновый ambient-звук для мапмейкеров: блок **Sound Player** + жезл **Sound Configurator** (sneak+ПКМ → два угла зоны; add/cut секции для непрямоугольных форм; подсветка контура при удержании жезла).
- Плейлисты на зону: ванильные/модовые звуки или кастомные файлы; громкость на плейлист и на трек.
- Позиционное аудио: равномерная громкость по зоне либо затухание по дистанции (+ окклюзия стенами), стерео-панорама при повороте.
- Режимы: loop / shuffle / play-once; гейты по **времени суток и погоде**; пропуск трека.
- **Per-player resume** (только WAV): выход/вход в зону продолжает трек с места остановки.
- Мультиплеер: каждому игроку нужна локальная копия аудиофайлов.

## Технические системы Forge 1.20.1 для переизобретения (server-authoritative)
- **Реестр зон:** `SavedData` на измерение (кубоиды/составные регионы: пары углов + add/cut sub-boxes) либо capability уровня.
- **Жезл:** `DeferredRegister<Item>`, двухкликовый выбор углов; подсветка для ванильных клиентов — частицы (server-side).
- **Sound Player:** `Block` + `BlockEntity` с конфигом плейлиста; `MenuType` + `ContainerData` для GUI-редактора; `SimpleChannel` для синхронизации (аналог пакетов оригинала `PacketStopSound`, `PacketSyncWandArea`, `PacketUpdateSoundPlayer`).
- **Членство в зоне и гейты:** `TickEvent.PlayerTickEvent` / проверка смены позиции → AABB игрока против зон; гейты `level.getDayTime()`, `level.isRaining()/isThundering()`.
- **Воспроизведение:** сервер решает *что/когда* (вход/выход, порядок, seed shuffle) и шлёт play/stop. **Ванильно-совместимый путь:** только зарегистрированные `SoundEvent` (аудио как server resource pack + `sounds.json`). Произвольные файлы требуют небольшого клиентского компаньона (локальная папка или HTTP-загрузка). Resume-позиция — по сути клиентское состояние; сервер хранит только выбор зоны/плейлиста.
- **Позиционное затухание:** ванильный `SoundSource` + volume/range дают дистанционное затухание бесплатно; окклюзия стенами — клиентские raycast (опционально).

## Требования пользователя (Фаза 5, зафиксированы)
- **Источник звука: ГИБРИД** — зарегистрированные `SoundEvent` + server resource pack для ванильных клиентов, ПЛЮС опциональные кастомные WAV/OGG/MP3 для клиентов с компаньоном.
- **Авто-доставка звука (ключевое требование):** сервер ДОЛЖЕН автоматически загружать новые звуковые файлы на клиент **при заходе клиента** и **при добавлении новой музыки на сервере — для всех клиентов**, чтобы использовать их для эмбиента/музыки в отдельных локациях.
  - Технический подход: сервер ведёт библиотеку звуков (папка .ogg + метаданные), генерирует/обновляет **resource pack** (zip: `assets/frontmine/sounds/...` + `sounds.json`, регистрирующий каждый файл как `SoundEvent`), считает SHA1, хостит через встроенный HTTP-сервер, рассылает `ClientboundResourcePackPacket` при входе и при изменении библиотеки (новый hash → пере-загрузка). Ванильные клиенты принимают пак → звуки доступны как `SoundEvent` без клиентского мода. Для «авто для всех без prompt» — опциональный клиентский компаньон (auto-accept) или required-пак.
- **Форма зон: СОСТАВНЫЕ** (add/cut секции для непрямоугольных форм, как оригинал).
- **Функции 1-й итерации (ВСЕ):** гейты время суток/погода; режимы плейлиста loop/shuffle/play-once + пропуск трека; позиционное аудио (затухание по дистанции + опциональная окклюзия стенами); per-player resume.
- **Редактор:** жезл-конфигуратор (два клика = углы) + GUI-экран Sound Player для плейлиста.

## Открытые вопросы (уточнить при дизайне)
- Авто-доставка: ванильный resource-pack prompt (required) vs клиентский компаньон auto-accept? Внешний URL vs встроенный HTTP-сервер?
- Формат библиотеки: только .ogg (ваниль поддерживает ogg vorbis) vs конвертация WAV/MP3→ogg на сервере?

## Технический разбор оригинала (verified по zip-исходникам 1.0.1/1.0.2)
> ⚠️ **Исходники ≠ маркетинг:** публичные zip значительно проще описания CurseForge. В коде НЕТ плейлистов/shuffle/loop-режимов/гейтов время-погода/skip/resume/окклюзии/OGG. Папка `<gameDir>/CustomAmbient/music/` (WAV-only). Playback через `javax.sound.sampled` (SourceDataLine, daemon-поток) — **мимо движка MC и внутриигровых ползунков**. Loop эмерджентный (WAV доиграл → перезапуск). Лицензия: CurseForge заявляет LGPLv3, но `mods.toml` = «All Rights Reserved» → **переизобретаем, не копируем**.
- **Зоны:** BE NBT (`Zones` ListTag из 6 double Min/Max). Add = append (union «contains в любом»). Cut = 6-box CSG декомпозиция A\B (left/right/bottom/top/front/back). Членство = точка ног игрока `AABB.contains`.
- **Жезл:** NBT LinkedPos/Pos1/Mode(0 add/1 remove); sneak+ПКМ по SoundPlayer → link; ПКМ блок1 → Pos1; ПКМ блок2 → AABB(min,max+1); sneak+колесо → Mode. Серверный `useOn`.
- **Позиционное аудио:** fadeMode 0=Uniform, 1=ByDistance (линейно `1−dist/maxDist` default 64, heightFade, pan через right-vector, behind −25%, elevation). Fade-out при выходе ~1.25с. Окклюзии в коде НЕТ.
- **Сеть:** C2S PacketUpdateSoundPlayer(pos,sound,volume,fadeMode), C2S PacketSyncWandArea(pos,AABB,remove), S2C PacketStopSound(pos). Валидации нет.

## Маппинг на FrontMine (server-authoritative, Forge 1.20.1)
- **Зоны:** BE-attached NBT (как оригинал) или SavedData; 6-box CSG повторить по алгоритму. Жезл — серверный useOn; подсветка для ванильных клиентов — `ServerLevel.sendParticles` (Dust/EndRod по рёбрам).
- **Playback (инверсия оригинала):** серверный `PlayerTickEvent` → членство + гейты (`getDayTime()%24000`, `isRaining/isThundering`) → per-player state machine (зона/трек/seed shuffle/тик старта) → `playSeededSound`/`ClientboundSoundPacket` (SoundEvent, SoundSource, pos×8, volume, pitch, seed); stop → `ClientboundStopSoundPacket`. Кастомные S2C play-пакеты не нужны.
- **Звук:** `DeferredRegister<SoundEvent>` + **OGG** в server resource pack (`pack_format 15`) + `sounds.json`; авто-доставка пака (см. требование). **mono OGG = позиционный 3D** (панорама OpenAL автоматом), **stereo = uniform** (не позиционируется); `stream:true` для музыки; `SoundSource.AMBIENT/RECORDS`. Loop = серверный перезапуск по длительности; shuffle = seeded RNG.
- **GUI:** `MenuType` через `IForgeMenuType.create` + `NetworkHooks.openScreen`; ContainerData int (float масштабировать).

## Feasibility (ванильный клиент + server-only vs компаньон)
| Фича | Server-only? |
|---|---|
| Зоны add/cut, жезл, GUI, гейты время/погода, loop/shuffle/play-once, skip | ✅ серверная логика |
| Distance attenuation, pan | ✅ mono OGG + volume/range |
| Uniform volume | ✅ stereo OGG |
| Произвольные WAV/MP3 | ⚠️ конвертация в OGG на сервере + resource pack, ИЛИ компаньон |
| Wall occlusion | ⚠️ грубо серверный `level.clip()` → scale volume; честно — компаньон |
| **Per-player resume (с места остановки)** | ❌ ваниль не умеет seek → **только компаньон**; ваниль — аппроксимация «с начала» |
| Подсветка контура | ⚠️ частицы (сервер) вместо line-рендера |

> **Вывод для дизайна:** ядро (зоны+CSG, жезл, uniform/distance, fade-out, гейты, режимы) — server-authoritative с ванильными клиентами через OGG+resource pack. **Resume/окклюзия/произвольные файлы** — опциональный клиентский компаньон (гибрид, как просил пользователь). Авто-доставка звука — динамический server resource pack.

## Багфиксы раунда 3 — звук/GUI (B5–B9, 2026-12-01, APPLIED)

> Исправлено по доказанному root-cause анализу (оригинал Custom Ambient + наш код). Статусы фаз не менялись; Rope/PUNCH/HANDLE/команды-дерево/modid не тронуты (параллельные фиксы).

- **B5 «папка пуста» при scan, хотя list видит файлы:** НЕ баг scan. `ResourcePackBuilder.build()` возвращает `null`, когда нет OGG-packable треков (mp3/wav/flac без ffmpeg), и `PackDeliveryManager.applyResult` печатал ключ `empty`, переиспользованный для двух состояний. Фикс: новый ключ `command.frontmine.ambient.no_ogg` — «N треков в библиотеке, 0 упаковано (нет OGG / нет ffmpeg) — установите ffmpeg и /fm sound reload» (+ warn в лог); `empty` остался ТОЛЬКО для действительно пустого каталога. `scan()` не тронут.
- **B6 ползунок громкости не перетаскивался (только клик):** ванильный 1.20.1 `AbstractContainerScreen.mouseDragged` обрабатывает ТОЛЬКО слоты и не делегирует фокусированному виджету (сверено по байткоду mapped jar: нет вызова `Screen.mouseDragged`). Фикс: override `SoundPlayerScreen.mouseDragged` — button-0 drag сначала делегируется `getFocused()` (`AbstractSliderButton.onDrag → setValueFromMouse`), иначе super (слоты).
- **B7 мало частиц зоны:** было 20 точек/20 тиков. Стало: dust вдоль ВСЕХ 12 рёбер с шагом 0.5 блока (интерполяция; для огромных зон шаг адаптивно расширяется, чтобы все рёбра влезли в бюджет), интервал 8 тиков, размер dust 1.75, кап 256 точек/burst (≤4 зон). ОПЦИОНАЛЬНО реализован порт оригинального `AreaHighlightRenderer` → `com.physmod.ambient.client.ClientZoneHighlightRenderer` (client-only, `RenderLevelStageEvent.AFTER_TRANSLUCENT_BLOCKS`): DEBUG_LINES рёбра lineWidth 2.8 + диагональная штриховка граней (как barrier), x-ray сквозь стены, превью зоны Pos1+взгляд, кап 16 зон. Ванильные клиенты — частицы; клиенты с модом — частицы + линии.
- **B8 звук не игрался (mp3) + FLAC:** (1) `Format.FLAC` + `FlacProbe` (self-contained STREAMINFO-парсер: sampleRate/channels/totalSamples→duration; скип ID3v2-префикса; только mono/stereo, как OggProbe) + фильтр `.flac` в scan/watcher + `audio/flac` в HTTP `/files`. ffmpeg декодирует FLAC нативно — команда транскода не менялась. **Без ffmpeg mp3/wav/flac НЕ играются у ванили** (сообщение B5). (2) Zone-wide музыка: stereo OGG → `SoundSource.RECORDS` с origin = позиция игрока (уже было в PlaybackEngine, W2) — не cull'ится 16 блоками; mono остаётся позиционным для эффектов (start-radius 16 блоков). **`transcodeMono` default true→false**: стерео mp3/flac музыка после транскода остаётся стерео (иначе forced-mono делал музыку позиционной и «пропадающей» дальше 16 блоков от блока). ⚠️ Forge не перезаписывает существующие ключи: старый `transcodeMono=true` в файле остаётся, пока не поменять вручную. (3) Pack URL для удалённых игроков: `[ambient] publicHost` (публичный IP/DNS + проброс httpPort) или `publicUrl` (полный base URL) в `frontmine-common.toml`; LAN auto-detect недоступен remote (loopback-warning в логе есть). README.txt библиотеки обновлён (FLAC, /fm, remote URL, stereo/mono семантика).
- **B9 кривые GUI/жезл:** модель жезла `parent minecraft:item/generated → minecraft:item/handheld` (хват как инструмент — главная кривизна). Текстура: оригинал 32×32 из zip-дампа `Screamix1/CustomAmbient` 1.0.2 (`resources/assets/customambient/textures/item/sound_configurator.png`, 3417 B) заменил нашу 16×16 — по явному запросу пользователя (⚠️ лицензия оригинала неоднозначна: CurseForge LGPLv3 vs mods.toml ARR — provenance зафиксирован). GUI: выделенная строка трека рендерится зелёным (0xFF55FF55 текст + светлая заливка, стиль оригинального `SoundScrollBar`) вместо ванильных Button с `[x]`; выбор читается live каждый кадр (refresh не нужен).
- **МЕТА-косметика:** подсказки `/physmod ambient scan/reload` → `/fm sound scan/reload` в комментариях `PhysModCommonConfig`, логах `LibraryWatcher`/`PackDeliveryManager`/`Transcoder`, README.txt. (v0.1.2: legacy-корень `/physmod` удалён полностью — остался только `/frontmine` + `/fm`.)
- **Верификация:** `gradlew.bat clean build` ✅ BUILD SUCCESSFUL (50s, JDK 17.0.20.1; jar `frontmine-forge-1.20.1-0.1.1.jar` 461 809 B свежий, reobfJar, без stale-jar). FlacProbe — standalone-регрессия 5 кейсов (plain stereo 10.0s / ID3v2-префикс / mono+unknown-duration / garbage-reject / surround-reject) ✅. Lang parity en/ru: 99 ключей, keysets идентичны. Runtime-smoke (drag ползунка / плотность частиц / mp3+ffmpeg / FLAC / жезл в руке) — за пользователем.

## Гибрид WAV/MP3/FLAC — клиентский javax.sound декодер (5.3b/5.3c/5.3d, РЕАЛИЗОВАНО 2026-12-01)
> Паттерн оригинала `CustomSoundManager` (javax.sound SourceDataLine, daemon-поток) переизобретён внутри единого мода FrontMine. Основной путь для сервера БЕЗ ffmpeg и мод-клиентов. Детали: docs/ambient/HYBRID_DESIGN.md §7.

- **Декодер (ОСНОВНОЙ приоритет):** `AudioDecode` (pack, headless decode-only) + `ClientSoundEngine` (client, Dist.CLIENT). Реально декодирует и играет WAV/MP3/FLAC: WAV `AudioSystem` нативно; MP3 `new MpegAudioFileReader().getAudioInputStream(file)`→`new MpegFormatConversionProvider().getAudioInputStream(PCM16,ais)`; FLAC `new FlacAudioFileReader()` + скип ID3v2-префикса перед fLaC + фикс sampleSizeInBits/frameSize NOT_SPECIFIED + 24→16 конвертация. Direct-instantiation (НЕ ServiceLoader) обходит Forge TCCL. SourceDataLine daemon-поток, per-buffer gain/pan smoothing 0.95, master-volume multiply, mono→stereo upmix+software pan, resume (getLongFramePosition+skip), occlusion raycast, fade, !isPaused guard, cleanup LoggingOut.
- **jarJar deps ОБЯЗАТЕЛЬНЫ** для клиента: mp3spi/jlayer/tritonus-share/jflac-codec вложены в jar (META-INF/jarjar + metadata.json). Без них MP3/FLAC не декодируются. Проверено: классы грузятся, реальные MP3(ID3)/FLAC декодируются в PCM16.
- **Ветвление PlaybackEngine:** WAV/MP3/FLAC → `S2CClientSoundPlayPacket` → ClientSoundEngine играет; OGG → MC SoundEngine (ClientboundSoundPacket). Детект мод-клиента: NetworkHooks.getChannelList remote contains frontmine:ambient + clientSoundEnabled (C2S на login).
- **JavaTranscoder (ВТОРИЧНЫЙ/опциональный):** pure-Java серверный транскод WAV/MP3/FLAC→OGG (jVorbisEnc) для ванильных клиентов без ffmpeg. Баг порта: mid-quality 0.3–0.5 крашится → retry [requested,0.6,0.2,0.0]. Не блокирует основной клиентский декодер.
- **Верификация:** `gradlew clean build` ✅; standalone smoke реальных MP3/FLAC/WAV + WAV→OGG encode ✅. Runtime-smoke в игре — за пользователем.

## Источники
- CurseForge (403 при прямом fetch): https://www.curseforge.com/minecraft/mc-mods/custom-ambient
- ModpackIndex: https://www.modpackindex.com/mod/137855/custom-ambient
- MineUniverse: https://mineuniverse.net/mod/custom-ambient
- GitHub (zip-исходники): https://github.com/Screamix1/CustomAmbient
- Не путать с одноимённым Fabric-модом на Modrinth (PvP sky/fog): https://modrinth.com/mod/custom-ambient
