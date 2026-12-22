# Custom Lights — профиль и план переизобретения (будущее)

> Статус: **исследование завершено, реализация НЕ начата**. Пользователь внесёт личные поправки перед стартом работ.
> Источник механик: Cotii_ «Custom Lights» (CurseForge `custom-lights`). Лицензия: **CC0**, исходники полностью публичны (`cotiipriv/customlights`), есть официальная wiki и клиентский API.

## Важная поправка к исходной посылке
Мод **открыт (CC0)**, и у него **есть Forge-сборки 1.20.1 и 1.20.4** (ForgeGradle, Java 17, overlay `legacy-1.20`, MixinExtras). Также Fabric & NeoForge 1.20.1→26.3. Каждый jar помечен **«MC Client»**. На выделенном сервере он лишь хранит/рассылает определения света; весь эффект требует клиентского мода у каждого игрока. Классический server-control путь — **Paper/Spigot-плагин `CustomlightsPLUGIN`** (plugin API, не Forge). Мод **не трогает ванильный `LightEngine`** → не даёт gameplay-освещения (спавн мобов, рост культур) даже модовым клиентам.

## Что делает оригинал
- Декоративный цветной объёмный свет, чисто визуальный.
- **26 форм** (sphere, pad, cone, inverted_cone, spotlight, flashlight, siren, beam, ring, box, star, cross, triangle + 13 самоанимирующихся: fire, portal, lightning, aurora, ripple, plasma, tornado, singularity, rune, flare, mist, comet, laser_door).
- Параметры: цвет (имена/HEX/`party`), радиус, blur, интенсивность (**тёмные света затемняют**), atmosphere 0–10 (объёмные лучи), luminosity 0–10 (белое ядро), yaw/pitch, stretch/pivot, угол конуса, **сквозь блоки с реальными half-block raytraced тенями** (плиты/ступени дают точные формы).
- **Follow-света** (игрок / UUID сущности / scoreboard `tag:`), приклеенный к камере **flashlight** (hotspot+halo, задержка камеры), назначаемый другим игрокам/сущностям.
- **30+ зацикленных анимаций**, keyframe-таймлайны (1.0.5+), easing (smooth/linear/step/bounce), группы, copy/paste одной командой.
- **Object lights:** привязка к предметам (per display context, custom model data), блокам (merged/LOD, ≤64 в радиусе 112), частицам, сущностям, спец-целям (маяки, горящие/светящиеся сущности, hostile mobs…), костям **GeckoLib/ModelEngine** `customlights_<id>`.
- Gizmo-редактор (клавиша J), пресеты, undo/redo; клиентский API `com.cotii.customlights.api.CustomLights` (client-only, один класс на всех лоадерах).
- **Рендер:** screen-space post-process из **depth buffer** после world+hand, half-resolution light pass, culling-aware; совместим с Sodium/Embeddium и Iris/Oculus.
- Команды: ≤1.0.2 `/customlight`; ≥1.0.5 `/light` (клиент) / `/lightserver` (сервер). Серверный режим сохраняет `<world>/customlights/lights.json`, синхронизирует модовым клиентам, резолвит `tag:` follow раз в секунду. Плагин: `plugins/CustomLights/lights.json`, перм `customlights.admin`.

## Двухуровневый план переизобретения (Forge 1.20.1)
### Уровень 1 — gameplay-освещение (ванильные клиенты, полностью серверное)
- Невидимые блоки-источники света: кастомный `Block` с `getLightEmission(state)` (или ванильный `Blocks.LIGHT` с уровнем), без коллизии/окклюзии; ставятся/убираются серверным реестром зон/определений.
- Питает ванильный `LightEngine` (block light 0–15) → влияет на спавн/видимость.
- **Жёсткое ограничение движка:** цветной/фигурный свет в ваниле невозможен — только целый уровень освещённости. Документировать как лимит.

### Уровень 2 — визуальная реплика (требует клиентский компонент)
- Screen-space deferred light pass из depth-текстуры (`RenderLevelStageEvent`/post-chain, half-res targets, per-shape SDF, additive bright + отдельный dark combine, raymarched occlusion).
- Серьёзная render-инженерия; README оригинала (CC0) подробно описывает архитектуру — можно свободно изучать/переиспользовать.

### Серверное ядро (в обоих случаях)
- Реестр определений света (id, type static/follow/flashlight/model, shape, pos, color, radius, intensity, animations, groups) в `SavedData`/JSON на мир.
- Brigadier `/lightserver set|follow|move|animate|remove ... <targets>` с `@a`/player-таргетами; полная синхронизация при входе через `SimpleChannel`; op-gated редактирование; per-second резолв scoreboard-tag для follow; серверные света не персистятся на клиенте.

### Прагматичная альтернатива (рекомендуется рассмотреть)
Поскольку CustomLights — **CC0** с Forge-1.20.1 jar и стабильным клиентским API, наш серверный мод может **опционально интегрироваться** (`compileOnly` против `customlights-forge-1.20.1`, вызывать `CustomLights.light(id)...add()` из наших серверных пакетов) вместо пересборки рендерера: игроки с модом получают полный визуал, ванильные — уровень 1.

## Открытые вопросы (к пользователю)
- Нужен ли gameplay-свет (уровень 1) или только визуал (уровень 2 / интеграция)?
- Интегрироваться с CC0-модом как опциональной зависимостью или строить свой рендер?
- Какие формы/анимации/follow-цели нужны в первой итерации?

## Источники
- CurseForge (403): https://www.curseforge.com/minecraft/mc-mods/custom-lights
- MineUniverse (матрица файлов/лоадеров): https://mineuniverse.net/mod/custom-lights
- Wiki: https://cotiiportfolio.pages.dev/wiki/customlights/ ; сервер/плагин: https://cotiiportfolio.pages.dev/wiki/customlights/server/ ; API: https://cotiiportfolio.pages.dev/wiki/customlights/api/
- GitHub (CC0): https://github.com/cotiipriv/customlights ; Paper-плагин: https://github.com/cotiipriv/CustomlightsPLUGIN
