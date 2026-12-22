# Ассеты Aeronautics для переноса (Handle / Rope) — справочник писателя Фаз 2/3

> Источник: `Creators-of-Aeronautics/Simulated-Project`, ветка `main` (NeoForge 1.21+). **Модели/blockstates/текстуры версионно-независимы** — копируются как есть. **Рецепты формата 1.21 — конвертировать под 1.20.1** (правила ниже).
> Raw-база: `https://raw.githubusercontent.com/Creators-of-Aeronautics/Simulated-Project/main/<путь>`
> Лицензия: ассеты ARR — используются ТОЛЬКО в приватной тех-сборке (решение пользователя); перед распространением заменить.

## ⚠️ Create-зависимость текстур (важно)
Модели ссылаются на внешние текстуры Create: `create:block/industrial_iron_block` (particle), `create:block/axis`, `create:block/axis_top` (winch item). **Чтобы FrontMine не требовал установленный Create**, замени эти ссылки на ванильные/собственные:
- `create:block/industrial_iron_block` → `minecraft:block/iron_block` (particle) или своя текстура.
- `create:block/axis` / `create:block/axis_top` (winch item shaft) → `minecraft:block/oak_log` / `minecraft:block/oak_log_top` или своя текстура.
Все `simulated:` → `frontmine:`. `minecraft:` не трогать.

## Правила конвертации рецептов 1.21 → 1.20.1
- папка `recipe/` → `recipes/`; тег `tags/item/` → `tags/items/`.
- `"result":{"count":1,"id":"frontmine:X"}` → `"result":{"item":"frontmine:X","count":1}`.
- теги `c:nuggets/iron`→`forge:nuggets/iron`, `c:nuggets/copper`→`forge:nuggets/copper`, `c:plates/iron`→`forge:plates/iron`, `c:strings`→`forge:string`.
- `simulated:`→`frontmine:` везде кроме `create:`/`minecraft:`. `category`/`group`/`ingredients` валидны как есть.

## Структура папок (namespace frontmine)
`assets/frontmine/models/block/handle/`, `models/block/rope/`, `models/block/rope_winch/`, `models/block/rope_connector/`; `assets/frontmine/textures/block/handle/`, `textures/block/rope_winch/`, `textures/block/custom_break_particles/`; `assets/frontmine/blockstates/`; `data/frontmine/recipes/`, `data/frontmine/tags/items/`.

---

# HANDLE

## Базовые модели (общие, texture #0 = frontmine:block/handle/iron_handle)
Полный JSON `block_horizontal.json`, `block_vertical.json`, `item.json` — см. raw:
- `simulated/common/src/main/resources/assets/simulated/models/block/handle/block_horizontal.json`
- `.../block_vertical.json`, `.../item.json`
Структура: 6 elements (гриф 2 половины 7×3 + 2 кромки + 2 крепёжные площадки 4×4), `display` (thirdperson/firstperson/ground/gui/fixed/head), `groups` grip_handle. Texture `#0` = `simulated:block/handle/iron_handle`, particle = `create:block/industrial_iron_block` (заменить). UV: гриф x0..12 y0..6, торцы x12..16 y0..9.

## Blockstate (12 вариантов, facing × axis_along_first) — точная таблица iron_handle
Свойства блока: `facing` (6 направлений) + `axis_along_first` (BooleanProperty). Генератор:
```
vertical = direction.getAxis().isHorizontal() && (direction.getAxis()==X)==alongFirst
xRot = DOWN?270 : UP?90 : 0
yRot = direction.getAxis().isVertical() ? (alongFirst?0:90) : (int)direction.toYRot()
model = vertical ? block_vertical : block_horizontal
```
Точная таблица (model-ссылки для iron = `frontmine:block/handle/block_horizontal|block_vertical`):
```json
{
  "variants": {
    "axis_along_first=false,facing=down": { "model": "frontmine:block/handle/block_horizontal", "x": 270, "y": 90 },
    "axis_along_first=false,facing=east": { "model": "frontmine:block/handle/block_horizontal", "y": 270 },
    "axis_along_first=false,facing=north": { "model": "frontmine:block/handle/block_vertical", "y": 180 },
    "axis_along_first=false,facing=south": { "model": "frontmine:block/handle/block_vertical" },
    "axis_along_first=false,facing=up": { "model": "frontmine:block/handle/block_horizontal", "x": 90, "y": 90 },
    "axis_along_first=false,facing=west": { "model": "frontmine:block/handle/block_horizontal", "y": 90 },
    "axis_along_first=true,facing=down": { "model": "frontmine:block/handle/block_horizontal", "x": 270 },
    "axis_along_first=true,facing=east": { "model": "frontmine:block/handle/block_vertical", "y": 270 },
    "axis_along_first=true,facing=north": { "model": "frontmine:block/handle/block_horizontal", "y": 180 },
    "axis_along_first=true,facing=south": { "model": "frontmine:block/handle/block_horizontal" },
    "axis_along_first=true,facing=up": { "model": "frontmine:block/handle/block_horizontal", "x": 90 },
    "axis_along_first=true,facing=west": { "model": "frontmine:block/handle/block_vertical", "y": 90 }
  }
}
```

## Per-color модели (copper + 16 dye = 17 вариантов; iron использует базовую)
Block-модель `<color>_handle_horizontal.json` (3 строки, parent + texture):
```json
{ "parent": "frontmine:block/handle/block_horizontal", "textures": { "0": "frontmine:block/handle/<color>_handle" } }
```
`<color>_handle_vertical.json` — то же, parent `block_vertical`.
Blockstate `<color>_handle.json` — дословно таблица iron_handle, но model = `frontmine:block/<color>_handle_horizontal|vertical`.
Item-модель `<name>_handle.json` (18 файлов: iron/copper/16):
```json
{ "parent": "frontmine:block/handle/item", "textures": { "0": "frontmine:block/handle/<name>_handle" } }
```
Цвета: white, orange, magenta, light_blue, yellow, lime, pink, gray, light_gray, cyan, purple, blue, brown, green, red, black.

## Текстуры Handle (18 PNG, все 16×16) — raw fetch
База `simulated/common/src/main/resources/assets/simulated/textures/block/handle/`: `iron_handle.png`, `copper_handle.png`, `<color>_handle.png` (16). Скачать бинарники raw-fetch'ем в `assets/frontmine/textures/block/handle/`.

## Рецепты Handle (конвертировать)
iron_handle (shaped): pattern ["N","A"], N=forge:nuggets/iron, A=create:andesite_alloy (⚠️ Create-ингредиент! заменить на vanilla, напр. minecraft:iron_ingot, если Create не требуется), result frontmine:iron_handle.
> ⚠️ Рецепт iron использует `create:andesite_alloy`. Для автономности заменить ингредиент на ванильный (например minecraft:iron_ingot) или оставить Create-опцию. Решить писателю: тех-сборка может не иметь Create.
copper_handle (shapeless): iron_handle + forge:nuggets/copper → copper_handle, group frontmine:handle_variants.
dyed `<color>_handle` (shapeless): iron_handle + minecraft:<color>_dye → <color>_handle.
handle_undye (shapeless): tag frontmine:handle_variants → iron_handle.
Тег `data/frontmine/tags/items/handle_variants.json`: 17 значений (copper + 16 dye, БЕЗ iron).

---

# ROPE

## Partial-модели для BER (у «rope» нет blockstate)
`models/block/rope/rope.json` (сегмент 3×16×3, texture #1 = frontmine:block/rope_particle):
```json
{ "parent": "minecraft:block/block", "textures": { "1": "frontmine:block/rope_particle" },
  "elements": [ { "from": [6.5,0,6.5], "to": [9.5,16,9.5], "faces": {
    "north": {"uv":[9,16,6,0],"texture":"#1"}, "east": {"uv":[6,0,9,16],"texture":"#1"},
    "south": {"uv":[10,16,7,0],"texture":"#1"}, "west": {"uv":[7,0,10,16],"texture":"#1"},
    "up": {"uv":[7,6,10,9],"texture":"#1"}, "down": {"uv":[7,6,10,9],"texture":"#1"} } } ] }
```
`models/block/rope/knot.json` (узел 4×4×4, texture_size [32,32], #1 = frontmine:block/rope_winch/winch):
```json
{ "parent": "minecraft:block/block", "texture_size": [32,32], "textures": { "1": "frontmine:block/rope_winch/winch" },
  "elements": [ { "from": [6,6,6], "to": [10,10,10], "faces": {
    "north": {"uv":[14,1.5,16,3.5],"texture":"#1"}, "east": {"uv":[14,1.5,16,3.5],"texture":"#1"},
    "south": {"uv":[14,1.5,16,3.5],"texture":"#1"}, "west": {"uv":[14,1.5,16,3.5],"texture":"#1"},
    "up": {"uv":[14,5,16,7],"texture":"#1"}, "down": {"uv":[14,5,16,7],"texture":"#1"} } } ] }
```

## Rope Winch / Connector — большие модели, raw fetch verbatim
- `simulated/common/src/main/resources/assets/simulated/models/block/rope_winch/{block_horizontal,block_vertical,item,rope_coil}.json`
- `.../models/block/rope_connector/{block_horizontal,block_vertical,item}.json`
Winch block: texture_size [16,32], #2 = frontmine:block/rope_winch/winch, particle = custom_break_particles/winch_2. Connector: texture_size [32,32], #0 = winch. **Не исправлять texture_size** (UV в пространстве объявленного размера). Winch item использует create:axis/axis_top (заменить). rope_coil.json — partial для BER (#1 = winch_coil).
Blockstates `rope_winch.json`/`rope_connector.json` — та же 12-вариантная таблица, model = `frontmine:block/rope_winch/block_horizontal|vertical` (resp. rope_connector).
Item-модели: `{"parent":"frontmine:block/rope_winch/item"}`, `{"parent":"frontmine:block/rope_connector/item"}`.

## Текстуры Rope (raw fetch, размеры из IHDR)
База `simulated/common/src/main/resources/assets/simulated/textures/`:
- `block/rope_particle.png` (16×16)
- `block/rope_winch/winch.png` (32×32), `winch_coil.png` (16×16), `winch_coil_scroll.png` (16×32)
- `block/custom_break_particles/winch.png` (16×16), `winch_2.png` (16×16)

## Рецепты Rope (конвертировать; Create-ингредиенты заменить при автономности)
rope_winch (shaped): ["I","H","S"], I=forge:plates/iron, H=create:shaft (заменить), S=create:industrial_iron_block (заменить) → frontmine:rope_winch.
rope_connector (shaped): ["I","S"], I=forge:plates/iron, S=create:industrial_iron_block → frontmine:rope_connector.
rope_coupling (shaped): [" S ","NSN"," S "], N=forge:nuggets/iron, S=forge:string → frontmine:rope_coupling.

---

## Чек-лист переноса
1. Скачать PNG raw-fetch'ем (handle 18 + rope 6) в textures/.
2. Скопировать модели JSON с заменой `simulated:`→`frontmine:` и Create-текстур на ванильные.
3. Сгенерировать 18 blockstates handle + 2 rope (12-вариантная таблица) + per-color block/item модели (34+18).
4. Рецепты конвертировать 1.21→1.20.1; Create-ингредиенты заменить на ванильные (тех-сборка без Create) — решить и задокументировать.
5. partial-модели rope/knot/rope_coil регистрировать в BER-коде.
