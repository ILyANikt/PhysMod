# Custom Ambient — manifest-sync доставка аудио БЕЗ ресурспака (FrontMine, Forge 1.20.1)

> **Текущая схема (раунд 6, 2026-12-02).** Ресурспак удалён ПОЛНОСТЬЮ. Все клиенты модовые (ванильных нет).
> Серверная библиотека = `frontmine/audio/` в working dir сервера; клиентская = `frontmine/audio/` в game-dir.
> Доставка = S2C **manifest** (id/ext/size/sha1) при заходе и при каждом изменении библиотеки +
> **передача файлов ПОВЕРХ существующего MC-соединения** (C2S FileRequest → S2C FileChunk, ОСНОВНОЙ канал —
> работает через NAT/Docker/любой проброшенный MC-порт, отдельный порт не нужен).
> **HTTP и AutoModpack — FALLBACK**: HTTP `/files/<token>/<id>.<ext>` используется только при явно настроенных
> `publicHost`/`publicUrl` И после исчерпания MC-ретраев; AutoModpack-зеркало доставляет файлы при launch/join.
> Причина раунда 6: сервер в Docker, auto-detected url base = внутренний IP контейнера
> (`http://172.18.0.25:25580`) → SocketTimeoutException по ВСЕМ трекам у интернет-клиентов.
> Воспроизведение — ВСЕ форматы (WAV/MP3/FLAC/OGG) через клиентский javax.sound движок.
> Транскодирование (ffmpeg / jVorbisEnc) удалено — клиент декодирует оригиналы сам.
> История гибрида/транскода (раунды 3–4) и manifest-HTTP рефактора (раунд 5) — в журнале docs/PHASE_STATE.md.

## 1. Общая схема
```
СЕРВЕР: frontmine/audio/*.ogg|wav|mp3|flac
   └─ SoundLibrary.scan → Catalog (id, ext, size, mtime, SHA-1 контента, метаданные probe)
        ├─ S2C ManifestSync (login + broadcast при изменении / /fm sound reload)
        │     └─ КЛИЕНТ: сравнение с local frontmine/audio/ → PIPELINING C2S FileRequest(id):
        │           ≤8 трансферов в полёте, следующий missing запрашивается по мере установки
        │           предыдущего (pumpSession); большие библиотеки (>16) дозаправляются
        │           └─ СЕРВЕР: AudioFileTransferManager — очередь на серверном тике,
        │                 S2C FileChunk(id, seq, totalChunks, ≤16KiB, size+sha1 всего файла),
        │                 троттлинг 8 чанков/тик/игрок (глобально ≤64 чанков/тик,
        │                 access-order ротация: обслуженный игрок → в хвост, без голодания)
        │                 └─ КЛИЕНТ: ClientFileReceiver — сборка .mctmpN (уникальный temp),
        │                       verify size+SHA-1, atomic move; таймаут 5с → повторный
        │                       FileRequest ТОЛЬКО зависшего трансфера (≤3 ретраев)
        ├─ HTTP /files/<token>/<id>.<ext> — FALLBACK (только explicit publicHost/publicUrl;
        │     при пустом urlBase клиент НЕ пытается HTTP — нет timeout-спама)
        └─ AutoModpack mirror (если установлен): host-modpack/main/frontmine/audio/
              + /automodpack generate при изменении → MC-порт → frontmine/audio/ клиента (доп. канал)
КЛИЕНТ: frontmine/audio/<id>.<ext> → AudioDecode (WAV/MP3/FLAC/OGG → PCM16) → ClientSoundEngine
        (SourceDataLine, resume/окклюзия/fade/pan, MASTER × volumePercent;
         missing при play → FileRequest по MC, load-retries подхватывают файл)
СЕРВЕР: PlaybackEngine (зоны/гейты/режимы) → S2C ClientSoundPlay/Stop (все форматы, без ванили)
```
- **Ванильного пути НЕТ.** `ClientboundSoundPacket`/`ClientboundStopSoundPacket`/`AmbientSounds` (dynamic
  SoundEvent catalog) удалены. Клиент без движка (`clientSoundEnabled=false` / нет кодеков) — тишина + loud-fail.
- **Ресурспака НЕТ.** `ResourcePackBuilder`/`PackSnapshot`/`sendTexturePack`/`requiredPack`/`maxPackSizeMiB` удалены.
- **Транскода НЕТ.** `Transcoder` (ffmpeg), `JavaTranscoder` (jVorbisEnc), конфиг-ключи
  `ffmpegPath/transcodeEnabled/transcodeEngine/vorbisQuality/transcodeMono` удалены; jVorbisEnc убран из jarJar
  (декодеры mp3spi/jlayer/tritonus-share/jflac-codec/jorbis остались).

## 2. Сервер — библиотека + manifest + HTTP
**SoundLibrary** (`ambient/pack`, имя пакета историческое): скан `frontmine/audio/` (конфиг `[ambient] soundDir`,
default `frontmine/audio`, relative → game dir = working dir выделенного сервера). Форматы `.ogg/.wav/.mp3/.flac`.
Метаданные probe — self-contained, без внешних процессов: OGG `OggProbe`, WAV `WavProbe` (javax.sound header),
MP3 `Mp3Probe` (MPEG frame-parser, Xing/Info VBR), FLAC `FlacProbe` (STREAMINFO). Сайдкар `<name>.json`:
category/stream/attenuationDistance/duration. **SHA-1 контента каждого файла** считается при скане (фоновый
build-поток) — это freshness-токен manifest. Лимит `[ambient] maxRawSizeMiB` (default 2048) — кумулятивный бюджет
оригиналов; пакового лимита больше нет. id ≤64 (`sanitizeId`), category ≤64 UTF-8 байт. Fingerprint каталога =
hash(id:size:mtime:sha1 + sidecar) — правки метаданных тоже детектятся.

**AudioDeliveryManager** (бывш. PackDeliveryManager): жизненный цикл HTTP + watcher + скан + MC-передача.
- `ServerStartedEvent`: создать `frontmine/audio/` (+ README в `frontmine/`), token (128-bit random), HTTP start,
  первичный скан, watcher (`[ambient] watchEnabled`, debounce `[ambient] debounceTicks`).
- `PlayerLoggedInEvent`: послать manifest; если каталог ещё не готов (первичный скан) — игрок в `PENDING_MANIFEST`,
  получит manifest по готовности скана.
- Изменение библиотеки (watcher / `/fm sound scan`) → скан → broadcast manifest всем онлайн, если fingerprint
  изменился; `/fm sound reload` (force) → broadcast ВСЕГДА (runtime re-sync всем).
- Скан + SHA-1 на фоновом daemon-потоке; результат применяется через `server.execute`; generation-counter
  инвалидирует задачи при смене мира (singleplayer/LAN).
- **soundDir ВСЕГДА `frontmine/audio/`**: legacy-значения (`config/frontmine/ambient/sounds`,
  `config/physmod/ambient/sounds`, `physmod/ambient/sounds`) нормализуются при каждом resolve (Forge не
  перезаписывает записанный toml-ключ) + одноразовая МИГРАЦИЯ файлов (move, copy+delete fallback) в
  `frontmine/audio/` если тот пуст — на фоновом build-потоке ПЕРЕД сканом, INFO-лог. Непустая каноническая
  папка НИКОГДА не трогается.
- `ServerTickEvent END`: `AudioFileTransferManager.tickAll` — стриминг очередей MC-передачи (см. ниже).

**AudioFileTransferManager** (раунд 6, ОСНОВНОЙ канал доставки): очередь передач поверх MC-соединения.
- C2S `FileRequest(id)` → валидация: alive/non-spectator, enabled, id regex `[a-z0-9_.-]+` ≤64 +
  Windows-reserved reject (`SoundTrack.sanitizeId`), id резолвится ТОЛЬКО по опубликованному каталогу
  (никаких путей с провода), per-file cap 1 GiB, очередь ≤8 job/игрок.
- **B1 (аудит): queue-cap — ЕДИНСТВЕННЫЙ гейт приёма.** Сплошной per-player cooldown 20т УБРАН —
  он дропал N−1 запросов легитимного burst (клиент шлёт все missing сразу) → ≤4 файла за сессию,
  primary-канал не работал для >4 треков. Cooldown применяется ТОЛЬКО к probe полного queue
  (троттлинг debug-лога). `LAST_REQUEST` пишется ПОСЛЕ успешного enqueue (S4). Same-id повторный
  запрос (рестарт) освобождает свой слот ПЕРЕД cap-проверкой → loss-recovery клиента не блокируется.
- Стриминг на серверном тике (END): ≤8 чанков/тик/игрок (128 KiB/тик ≈ 2.5 MiB/s), глобальный бюджет
  ≤64 чанков/тик (1 MiB/тик). **W1 (аудит): access-order LinkedHashMap** — снапшот ключей head→tail,
  `get()` обслуженного игрока переносит запись в хвост → ротация точки старта каждый тик, игроки
  за пределами бюджета больше НЕ голодают (раньше всегда с головы insertion-order → 9+ ждали
  >таймаута). FileChannel на job, общий reusable буфер (без per-tick аллокаций кроме payload-копий).
- Повторный FileRequest для того же id = РЕСТАРТ передачи с чанка 0 (loss recovery клиента).
- Очистка: logout (закрытие каналов), ServerStopped/AboutToStart (полный сброс), offline-игрок в тике.
- Файл изменился/обрезался mid-transfer → abort + warn; клиент перезапросит по таймауту.

**AudioHttpServer** (бывш. PackHttpServer): FALLBACK-endpoint `/files/<token>/<id>.<ext>` — оригиналы as-is.
id резолвится по каталогу (НЕ filesystem-путь из URL → traversal невозможен), ext == format, точный Content-Length,
FileChannel открывается ДО заголовков (concurrent rescan не обрежет тело). Zip-endpoint удалён.
**URL base (раунд 6): ТОЛЬКО explicit `[ambient] publicUrl` > `publicHost`; иначе ПУСТО.**
Auto-detect LAN/internal IP УДАЛЁН — в Docker/NAT он давал недостижимый внутренний адрес
(`http://172.18.0.25:25580`) и timeout по всем трекам у интернет-клиентов. Пустой urlBase → клиент
НЕ пытается HTTP вообще; доставка идёт по MC-каналу.

**Команды** (`/fm sound`, permission 2):
- `scan` — перескан, broadcast при изменении;
- `reload` — перескан + FORCE broadcast manifest всем онлайн (докачка недостающего в рантайме);
- `list` — manifest: id [category] ext stereo/mono stream/preload duration KiB sha1:8;
- `status` — канал доставки (MC primary / HTTP fallback URL), HTTP running/port/files-URL, watcher,
  AutoModpack mirror, manifest (tracks/MiB/fingerprint), delivery.

## 3. Клиент — frontmine/audio/ + manifest-sync + javax.sound
**ClientAudioSync** (`ambient/client`): обработчик `S2CManifestSyncPacket`. Сравнивает manifest с локальной
папкой `frontmine/audio/` (game-dir): файл текущий, если size совпадает И SHA-1 совпадает (sha1 пуст → size-only).
Сравнение — на одном фоновом daemon-потоке (новый manifest замещает ещё не начатую задачу). Недостающие/устаревшие
→ **PIPELINING C2S FileRequest по MC-соединению** (основной канал): **B1 (аудит)** — сессия (`SyncSession`)
держит очередь `remaining`, `pumpSession()` запрашивает следующие файлы ТОЛЬКО когда в полёте
<`MAX_IN_FLIGHT`=8 (паритет с серверным queue-cap); дозаправка по мере установки/отказа каждого трансфера
(включая play-time, они делят бюджет слотов). Синхронных retry-burst больше НЕТ. Сессия ждёт завершения ВСЕХ
передач и пишет итог-лог + actionbar/chat (`sync.done`/`sync.failed`). HTTP-download (`urlBase + id.ext`,
`.fbtmp`) — per-file FALLBACK только после исчерпания MC-ретраев И при непустом urlBase (explicit
publicHost/publicUrl). Пустой urlBase → клиент НЕ пытается HTTP (нет timeout-спама). Prune (S1): локальные
managed-файлы, исчезнувшие из manifest, удаляются (+ осиротевшие `.tmp/.part/.mctmp<N>/.fbtmp`); чужие файлы
не трогаются, expected-set защищает живые. Logout → `cancelPending()` + `ClientFileReceiver.cancelAll()`.

**ClientFileReceiver** (`ambient/client`, раунд 6): сборка MC-передач (client main thread). Чанки пишутся в
**уникальный** per-transfer temp `<id>.<ext>.mctmp<N>` (**S1 аудит**: монотонный счётчик — незавершённый
`submitInstall` отменённого трансфера НЕ может гоняться с новым трансфером на том же пути; `cancelAll`
НЕ удаляет temp installing-трансферов — им владеет IO-executor). После последнего чанка — verify size+SHA-1
и atomic move на общем фоновом IO-потоке (`frontmine-audio-io`, тяжёлое IO не на main thread). Таймаут
100 клиентских тиков (5с) без прогресса → повторный FileRequest ТОЛЬКО этого трансфера (сервер рестартует
с чанка 0), ≤3 ретраев; seq-mismatch (перекрытие рестартов) сбрасывает сборку БЕЗ расхода ретрая. Пауза игры
замораживает таймауты (singleplayer). Исчерпание ретраев → HTTP fallback (если urlBase есть) иначе
failed-репорт; слот освобождается СРАЗУ → pump следующего. Play-time запросы (`requestFromPlay`) — без сессии.
Identity-guard `finishInstall` (superseded transfer не трогает чужой temp/ACTIVE) сохранён.

**ClientSoundEngine** (`ambient/client`): единственный путь воспроизведения. Источник файла — ТА ЖЕ папка
`frontmine/audio/` (manifest-sync / AutoModpack доставляют туда). При play: валидация size+SHA-1 из
`S2CClientSoundPlayPacket`; missing без URL → **FileRequest по MC** + load-retry подхватывает файл по готовности
передачи (3 попытки, 2с/4с); stale+URL → HTTP-fetch fallback; stale без URL → играет с warning вместо тишины.
Декод `AudioDecode` (direct-SPI, Forge-TCCL-safe): WAV нативно,
MP3 mp3spi/jlayer, FLAC jflac (ID3v2-скип, 24→16), OGG `OggVorbisDecoder` (jorbis low-level API, EOS-drain).
Рендер `SourceDataLine` daemon-поток: gain/pan smoothing 0.95, mono→stereo upmix + software pan, resume
`getLongFramePosition` + read-and-discard (`discardPcmFrames`, НЕ `skip()` — сломан у провайдеров), окклюзия
`level.clip`/10 тиков, fade, `!isPaused()` guard, cleanup LoggingOut + при ошибке render-потока.
**Громкость = MASTER × volumePercent Sound Player'а** (RECORDS/AMBIENT НЕ используются).
**Stereo = uniform по всей зоне** (без distance/occlusion/pan) — эмбиент локаций любого размера;
**mono = позиционный** (distance fade / occlusion / pan от anchor-блока) — эффекты малых зон.
Loud-fail кодеков: `checkCodecs()` в FMLClientSetupEvent → ERROR + chat при логине + статус DISABLED.

## 4. Протокол (AmbientNetwork, protocol "3")
- **S2C ManifestSync**: urlBase (≤512, ПУСТОЙ без explicit publicHost/publicUrl) + entries (id ≤64, ext ≤8,
  size varlong, sha1 ≤40; ≤8192 записей; невалидный count → DecoderException, не пустой manifest).
- **C2S FileRequest** (раунд 6): id ≤64 — запрос оригинала по MC-каналу; валидация sender/id/каталог/cooldown/queue.
- **S2C FileChunk** (раунд 6): id ≤64, seq varint, totalChunks varint (≤65536 = 1GiB/16KiB), size varlong (≤1GiB),
  sha1 ≤40, payload ≤16 KiB (`readByteArray(CHUNK_BYTES)`); decode проверяет seq/totalChunks/size-консистентность
  (`totalChunks == ceil(size/16KiB)`) + **S3 (аудит): sha1 = пустой ИЛИ ровно 40 lowercase-hex** (пустой легален
  как в manifest — size-only freshness) → DecoderException при нарушении. 16 KiB ≪ 1 MiB play-phase лимита payload.
- **S2C ClientSoundPlay**: trackId/url/format/origin/volume/fadeMode/stereo/resume/size/**sha1** (mtime заменён на sha1).
- **S2C ClientSoundStop** (fade/saveResume), **C2S ClientEngineStatus** (clientSoundEnabled на login),
  **S2C LibrarySync** (GUI-каталог), **S2C Stop** (GUI-hook), C2S UpdateConfig/WandArea/SkipTrack/WandMode.
- Детект движка: `NetworkHooks.getChannelList` remote contains `frontmine:ambient` + CLIENT_ENGINE map;
  S2 login-grace (+100 тиков, bounded) против вечного defer. Ванильного fallback нет.
- Все C2S валидируются (sender/chunk/BE/distance/mayBuild/cooldown/bounds); enqueueWork + DistExecutor +
  setPacketHandled. Protocol "3" отвергает несовместимые сборки (клиент+сервер обновляются синхронно).

## 5. AutoModpack mirror (опционально, мягкая интеграция — ДОП./FALLBACK канал)
`AutoModpackBridge`: при `ModList.isLoaded("automodpack")` + `[ambient] autoModpackMirror=true` копирует оригиналы
каталога в `automodpack/host-modpack/main/frontmine/audio/<id>.<ext>` (host-modpack/main = .minecraft клиента →
файлы попадают прямо в клиентскую `frontmine/audio/`). size+mtime skip, mtime сохраняется, stale-аудио prune.
При изменении библиотеки — `/automodpack generate` (console, permission 4). **НЕ-config путь** (вне дефолтных
`allowEditsInFiles` `config/**` → обновления re-sync каждый generate, не one-time).
**Раунд 6 visibility:** INFO-лог активности — состояние (ACTIVE/INACTIVE + причина: mod installed / config)
при каждом изменении состояния и INFO-итог каждого mirror-pass (tracks / updated vs up-to-date / dir), чтобы
в логах сервера было видно, работает ли зеркало (раньше «не доставило» было не диагностировать).
**Настройка админу:** `automodpack-server.json` `syncedFiles` должен покрывать `"frontmine/audio/**"`,
`allowEditsInFiles` НЕ должен. AutoModpack синкает при launch/join; mid-session обновления — manifest broadcast +
**MC-канал передачи** (основной), HTTP — fallback при explicit publicHost/publicUrl.
Нет AutoModpack → no-op, manifest + MC-канал — основной путь. Config-зеркало (бывш. fallback) удалено.

## 6. Огромные зоны (тысячи блоков)
- **maxZoneSpan** (`[ambientPlay]`, SERVER-конфиг): default **4096**, max **65536** (было 512/4096). Гейты wand
  `useOn` и `C2SWandAreaPacket` читают конфиг live — лимит поднят без правки логики.
- **Членство в зоне = точка ног игрока внутри AABB зоны** (`ZoneSet.contains(feet)`), БЕЗ дистанции до блока
  Sound Player. Зона может быть огромной; игрок внутри слышит независимо от расстояния до проигрывателя.
  Единственное неявное ограничение: чанк блока Sound Player должен быть загружен (BE регистрируется в
  `SoundPlayerRegistry` при onLoad) — для удалённых мега-зон держать блок в загруженной/force-loaded области.
- **Uniform zone-wide:** stereo-треки играют равномерно по всей зоне (origin = позиция игрока, клиент НЕ применяет
  distance/occlusion/pan к stereo) — без distance-cull/затухания от anchor. `maxSoundDistance`/окклюзия действуют
  ТОЛЬКО на позиционный mono (опция для малых зон/эффектов).
- **Highlight дешёвый для мега-зон:** серверные частицы — адаптивный шаг по рёбрам + бюджет 256 точек/burst (≤4 зон);
  клиентский line-рендер — адаптивный hatch-шаг (`HATCH_TARGET_LINES=128`, O(1) линий от span) + кап 16 зон.

## 7. Конфиг
**COMMON `frontmine-common.toml [ambient]`** (инфраструктура, не синкается, применяется при старте):
`enabled`, `httpPort` (25580, FALLBACK-сервер), `publicHost`, `publicUrl`, `soundDir` (**frontmine/audio**),
`maxRawSizeMiB` (2048), `debounceTicks` (40), `watchEnabled` (true), `autoModpackMirror` (true).
- **`publicHost`/`publicUrl` (раунд 6):** пусто = HTTP URL НЕ анонсируется клиентам вообще — доставка по
  MC-соединению (работает через NAT/Docker без настройки). Заполнять ТОЛЬКО если нужен доступный из интернета
  HTTP-fallback (публичный IP/DNS + проброс httpPort). Auto-detect LAN/internal IP УДАЛЁН.
- **`soundDir` (раунд 6):** legacy-значения (`config/frontmine/ambient/sounds`, `config/physmod/ambient/sounds`,
  `physmod/ambient/sounds`) автоматически нормализуются в `frontmine/audio` + одноразовая миграция файлов, если
  каноническая папка пуста. Ручная правка старого toml больше НЕ требуется.
УДАЛЕНЫ: `requiredPack`, `maxPackSizeMiB`, `ffmpegPath`, `transcodeEnabled`, `transcodeEngine`, `vorbisQuality`,
`transcodeMono` (старые ключи в существующих файлах инертны — Forge их игнорирует).
**SERVER `<world>/serverconfig/frontmine-server.toml [ambientPlay]`** (gameplay, синкается, runtime-editable):
`maxSoundDistance` (64, mono-only), `fadeOutSpeed`, `occlusionEnabled/Factor` (mono), `defaultMode`,
`maxZoneSpan` (**4096**, 1..65536), `maxPlaylistTracks`.
**CLIENT `frontmine-client.toml [ambient]`**: `clientSoundEnabled` (true).

## 8. jarJar / лицензии
Декодеры (LGPL-2.1, вложены как nested jars): mp3spi 1.9.5.4, jlayer 1.0.1.4, tritonus-share 0.3.7.4,
jflac-codec 1.5.2, jorbis 0.0.17.4. **jVorbisEnc (энкодер) УДАЛЁН** из jarJar + JitPack-repo убран; BSD-Xiph.txt
удалён; NOTICE.txt обновлён. Distributable = основной jar (`promoteAllJar` копирует reobf-jarJar поверх основного
имени; main == -all == publish). GPL-кода нет (ffmpeg не нужен и не пакуется).

## 9. Верификация
**Раунд 6 аудит-фиксы (2026-12-02, B1/W1/S1/S3/S4):** B1 — серверный сплошной cooldown убран
(queue-cap ≤8 = единственный гейт, burst принимается; cooldown только для full-queue probe;
LAST_REQUEST после enqueue), клиентский pipelining (`SyncSession.remaining` + `pumpSession()`,
≤8 в полёте, дозаправка по мере resolution, retry только зависшего трансфера); W1 — access-order
ротация очередей (обслуженный игрок → хвост, без голодания 9+); S1 — уникальные `.mctmp<N>` +
cancelAll не трогает temp installing-трансферов (prune-regex `mctmp\d*`); S3 — decode sha1
пустой|40-hex → DecoderException. Сохранены: protocol "3" оба предиката, W-1 decode-count guard
manifest, prune managed-only + expected-set, identity-guard finishInstall, SHA-1+atomic,
dedicated-safety, lang parity (ключи не добавлялись). Сборка — единой сборкой оркестратора.
**Открыто (за пользователем):** runtime-smoke В ИГРЕ на Docker-сервере из интернета — MC-докачка
ВСЕХ треков библиотеки >8 файлов (pipelining), ретраи при потере, миграция legacy soundDir,
`/fm sound status` (канал MC, HTTP URL "-"). Деплой: клиент+сервер обновить синхронно
(**protocol "3"**); `soundDir` и перенос аудио из `config/frontmine/ambient/sounds/` теперь
АВТОМАТИЧЕСКИ (нормализация + миграция); `publicHost`/`publicUrl` можно оставить пустыми —
MC-канал самодостаточен.

**Раунд 6 (2026-12-02, MC-канал доставки):** grep-консистентность: protocol "3" в ОБОИХ предикатах
AmbientNetwork, регистрация C2SFileRequestPacket + S2CFileChunkPacket, lang en/ru parity. Новые классы:
`AudioFileTransferManager` (серверная очередь), `ClientFileReceiver` (клиентская сборка),
`C2SFileRequestPacket`, `S2CFileChunkPacket`.

**Раунд 5 (рефактор 2026-12-01):** `gradlew.bat build` ✅ BUILD SUCCESSFUL (JDK 17.0.20.1). Jar: 5 codec-jar в
META-INF/jarjar + metadata.json (все 5 listed, jVorbisEnc НЕТ); удалённых классов (ResourcePackBuilder/PackSnapshot/
Transcoder/JavaTranscoder/AmbientSounds) в jar НЕТ; AudioDeliveryManager/AudioHttpServer/ClientAudioSync/
S2CManifestSyncPacket на месте. `gradlew resumeTest` ✅ ALL PASSED (WAV24/FLAC16/FLAC24/MP3 resume байт-в-байт).
Мега-зона (тысячи блоков, stereo uniform), chained-OGG (>1 logical stream) декодируется только первый поток.

---
История: гибрид WAV/MP3/FLAC + ресурспак для ванили + ffmpeg/jVorbisEnc транскод (раунды 3–4) — см. журнал
docs/PHASE_STATE.md. Настоящий документ описывает ТОЛЬКО текущую manifest-sync схему без ресурспака.
