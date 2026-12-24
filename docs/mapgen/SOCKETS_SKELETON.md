# FrontMine — Mapgen 13.9: заготовки на разработку (скелет кода)
## Подфаза 13.9 / ROADMAP §2. Парный документ к `docs/mapgen/SOCKETS_TZ.md`

> **Статус:** **PLANNED** — ТЗ `docs/mapgen/SOCKETS_TZ.md` и этот скелет согласованы по Q1–Q10 (решения §0 ТЗ); **код не изменён**. Открытых вопросов нет; 13.9a/13.9b — будущие работы в рамках подфазы 13.9.
> **Назначение:** пошаговый план файлов/классов/методов/NBT/wire/GUI/команд/тестов, чтобы реализация 13.9a и 13.9b была механической. Номера строк — по v0.1.57 (`6a0a594`).
> **Ворота:** каждый шаг — отдельный патч: `gradlew build resumeTest` (11 наборов) + verify + `forge-reviewer` CLEAN. `VERSIONING.md` и номера версий в документационном этапе не меняются.

---

## 0. Согласованные решения (Q1–Q10, канон — `SOCKETS_TZ.md §0`)

| Вопрос | Принятое решение |
|---|---|
| Q1 стадия | Только подфаза **13.9**: 13.9a (backend + тесты) → 13.9b (wire + команды + GUI + lang) → 13.9c (опциональные расширения). |
| Q2 метка | Один необязательный строковый **`tag`** на сокете (`""` = не задан); индексов и числовых/вторых полей нет. Нормализация: `trim` + lowercase, `[a-z0-9_.-]`, ≤ `MAX_SOCKET_TAG_LEN=32`. |
| Q3 форма правил | Простые отдельные правила; селекторы ровно `any`, `tag:<t>`, `except:<a,b>` (≤ `MAX_TAG_EXCEPT=16`). Без OR-групп и селекторов по типу/зоне/роли. |
| Q4 направленность | По умолчанию симметрично; флаг `directed` — одно направление, концы упорядочены детерминированно (канонический ключ). |
| Q5 ALLOW и матрица | `ALLOW`/`DENY` перекрывают вердикт матрицы в своей области, но **никогда не геометрию** (направления, Y-ось вертикалей, vertical lock, joint/aligned, offset, коллизии, бюджеты). |
| Q6 хранение и зоны | Только **per-map** правила + локальные правила для зон этой карты. Локальные раньше `MAP`; локальная зона — **фактическая зона размещения** (`PlacedNode.zone`); утечки в другие карты нет. Межзоновые шлюзы — только явный `GATE(from,to)`. |
| Q7 вентшахты | **Никаких новых ролей**: существующие роли/веса/квоты/вариант-группы; правила только разрешают/запрещают стык по тегам. |
| Q8 airlock/шлюзы | Явные `from→to` (`GATE`); обратное направление — отдельным правилом (`directed`) либо симметрично. Без правил сохраняется старая матрица, включая `airlock_transition`. |
| Q9 протоколы | `mapgen` `"6"` → `"7"`, `structure` `"2"` → `"3"`. Остальные каналы не меняются. |
| Q10 GUI/метки | 9-я вкладка **«Сокеты»** в GUI генерации; теги редактируются **только на якоре**, библиотека показывает их только для чтения. |

Дополнительно (также канон §0 ТЗ):
- **`banSameTemplate`** — per-map opt-in bool (дефолт `false`): запрещает стыковать **смежную** пару с одинаковым `template id` при любых поворотах/зеркалах/тегах; `ALLOW` не отменяет; действует на всех путях, включая мосты; одинаковые шаблоны в несоединённых местах разрешены.
- **Авторский терминал vs generic cap:** `DEAD_END` — узел-лист по замыслу (его сокеты не получают generic cap); generic cap (`MapPlan.Cap`, `STONE_BRICKS`) — только legacy-закрытие при `banDeadEnds=false`; при `banDeadEnds=true` остаток открытых сокетов закрывается **1-сокетными завершителями**, а при невозможности план невалиден.
- **Строгая неизменность мира при невалидном плане:** `plan`/`regen` (команды и GUI) не очищают/не вставляют/не ставят заглушки, пока план не валиден; отказ без побочных изменений с причиной.
- **Legacy:** пустой `SocketRuleSet` + `banSameTemplate=false` + пустые теги ⇒ планы/RNG/диагностика/NBT байт-в-байт v0.1.57; G1/L1 pinned-хеши неизменны.
- **Регрессии v0.1.57 (§9.2 R1–R4 ТЗ)** — обязательные эксперименты/автотесты ворот 13.9 (не диагнозы).

---

## 1. Модель (`com.physmod.mapgen.model`)

### 1.1 `TemplateConnector` (новый компонент `tag`)
Файл: `src/main/java/com/physmod/mapgen/model/TemplateConnector.java` (record из 8 компонентов, L27–30; ctor/`clean` L39–51, L95–101; `toTag/fromTag/fromAnchor` L57–89).

```java
public record TemplateConnector(
        double relX, double relY, double relZ,
        Direction direction, String type, String zone,
        int joint, @Nullable String targetRef,
        String tag                   // NEW: "" = не задан
) {
    public static final int MAX_NAME_LEN = 64;
    public static final int MAX_SOCKET_TAG_LEN = 32;   // NEW
    public static final int JOINT_ROLLABLE = 0, JOINT_ALIGNED = 1;

    // 8-арг совместимый конструктор (старые вызовы в коде/тестах не правим):
    public TemplateConnector(double relX, double relY, double relZ, Direction direction,
                             String type, String zone, int joint, @Nullable String targetRef) {
        this(relX, relY, relZ, direction, type, zone, joint, targetRef, "");
    }
    public TemplateConnector { /* ... + tag = cleanTag(tag); */ }
    public static String cleanTag(@Nullable String s) { /* trim, lowercase, [a-z0-9_.-], <=32 */ }
}
```
- `toTag()`: `if (!this.tag.isEmpty()) t.putString("Tag", this.tag);` (иначе NBT байт-в-байт прежний).
- `fromTag()`: `t.contains("Tag", Tag.TAG_STRING) ? t.getString("Tag") : ""` (absent-safe; legacy → `""`; компактный конструктор нормализует).
- `fromAnchor(c, sx, sy, sz)`: передаёт `c.tag` девятым аргументом (оба пути захвата `MapgenCapture` L147/L263 едут автоматически).
- `cleanTag`: пустой/`null` → `""`; режет до 32 **после** фильтрации символов (как `MapTemplate.sanitizeId`, L515–528); результат может стать `""` (невалидный тег = без тега; команды/сеттер отклоняют непустой ввод, не давший валидный тег).

### 1.2 `SocketTagSelector` (новый)
Файл: `src/main/java/com/physmod/mapgen/model/SocketTagSelector.java`.

```java
public record SocketTagSelector(Kind kind, String tag, @Nullable List<String> except) {
    public enum Kind { ANY, TAG, EXCEPT }
    public static final int MAX_TEXT_LEN = 256; // канон. строка для wire/команд
    public static final int MAX_TAG_EXCEPT = 16;
    public static SocketTagSelector any();
    public static SocketTagSelector tagOf(String tag);
    public static SocketTagSelector exceptOf(Collection<String> tags);
    /** parse("any" | "tag:<t>" | "except:<a,b>") -> null на ошибке (пусто/несколько тегов/дубликат/>cap/мусор). */
    @Nullable public static SocketTagSelector parse(@Nullable String raw);
    public String format(); // "any" | "tag:a" | "except:a,b" (исключения отсортированы)
    public boolean matches(@Nullable String socketTag);
    public CompoundTag toTag();                 // Kind + Tag (TAG) | Except ListTag (EXCEPT)
    @Nullable public static SocketTagSelector fromTag(CompoundTag t); // битый -> null (правило пропускается с логом)
    public boolean isValid();
}
```
- `matches`: `ANY` → `true`; `TAG(a)` → `cleanTag(socketTag).equals(a)` (пустой не совпадает); `EXCEPT(S)` → `!S.contains(cleanTag(socketTag))` (пустой сокет подходит, если `""` не перечислен; пустые элементы списка запрещены парсером).
- Валидация: `tag` — непустой `cleanTag`; `except` — непустой, ≤16, без дублей, каждый элемент — непустой `cleanTag`; `EXCEPT` хранит отсортированный/неизменяемый список; `parse` допускает пробелы вокруг токена, но не внутри списка/тега (простая командная форма, пригодная для функций/командных блоков).

### 1.3 `SocketRule` и `SocketScope` (новые)
Файл: `src/main/java/com/physmod/mapgen/model/SocketRule.java` (scope — вложенный record или отдельный `SocketScope.java`).

```java
public record SocketScope(Kind kind, String fromZone, String toZone) {
    public enum Kind { MAP, LOCAL, GATE }
    public static SocketScope map();
    public static SocketScope local(String zone);           // zone непустой, существует в карте (проверяет MapProject)
    public static SocketScope gate(String from, String to); // from != to, обе существуют в карте
    public String format();                                 // "map" | "local:<z>" | "gate:<from>-><to>"
    public CompoundTag toTag(); public static SocketScope fromTag(CompoundTag t);
}

public record SocketRule(
        String id,              // <=32, [a-z0-9_.-], уникален в наборе; пустой -> авто "r1".."rN"
        SocketTagSelector source, SocketTagSelector target,
        boolean deny,           // false=ALLOW (по умолчанию), true=DENY
        boolean directed,       // false = симметрично (по умолчанию)
        SocketScope scope       // MAP по умолчанию
) {
    public static final int MAX_ID_LEN = 32;
    public CompoundTag toTag();  // Id, Source, Target, Action ("deny" только для deny), Directed (только true), Scope (+From/To только для LOCAL/GATE)
    @Nullable public static SocketRule fromTag(CompoundTag t); // absent-safe: без Action = ALLOW, без Directed = false, без Scope = MAP; битый селектор/scope -> null
}
```
- NBT ключи omit-when-default (`Action` пишется только как `"deny"`; `Directed` только `true`; `Scope` только не-`MAP`); порядок правил — порядок добавления.
- Ролей, `priority`, `crossZone`, `allowVerticalPair` и селекторов по типу/зоне/роли в правиле нет.

### 1.4 `SocketRuleSet` (новый)
Файл: `src/main/java/com/physmod/mapgen/model/SocketRuleSet.java`.

```java
public final class SocketRuleSet {
    public static final int MAX_RULES = 128;
    /** Неизменяемый пустой синглтон (ранний legacy-путь); изменяемый набор карты — new SocketRuleSet(). */
    public static final SocketRuleSet EMPTY = new SocketRuleSet(List.of());
    public boolean isEmpty();
    public List<SocketRule> rules();                          // неизменяемый вид в порядке добавления
    public List<String> validate(MapProject project);         // id/селекторы/scope: зоны существуют в этой карте; GATE from!=to; cap
    public boolean add(SocketRule rule);                      // false: cap / дубль id / невалидный; на EMPTY — false
    public boolean remove(String id);
    public int clear();
    /** Первое совпавшее правило: сначала LOCAL/GATE (порядок добавления), затем MAP; null — нет совпадения (legacy-матрица). */
    @Nullable public SocketRule firstMatch(String tagA, String tagB, String za, String zb, boolean orderFlipped);
    public ListTag toTag();                                   // ListTag из SocketRule.toTag (порядок сохраняется)
    public static SocketRuleSet fromTag(CompoundTag mapTag, String key, MapProject project); // absent-safe; cap 128; битые/чужие зоны пропускаются с логом
    /** Удаление зоны карты: убрать LOCAL(z) и GATE с участием z; вернуть число удалённых. */
    public int onZoneRemoved(String zone);
}
```
- `add`: id пустой → авто-генерация `r<N>` (первый свободный); дубль id → `false` (команда/пакет сообщают `rule_exists`); cap → `false`; `scope` проверяется против `project.zones()` в `MapProject.addSocketRule` (правила не создают зон).
- `firstMatch`: порядок вычисления — локальный уровень (`LOCAL`/`GATE`) в порядке добавления, затем `MAP` в порядке добавления; симметрия/`directed`/канонический порядок концов — по `SOCKETS_TZ §6.1/§6.3`; при `EMPTY` — ранний legacy-путь (ноль аллокаций).

---

## 2. Якорь/BE/захват

### 2.1 `StructureAnchorBlockEntity.Connector`
Файл: `src/main/java/com/physmod/structure/StructureAnchorBlockEntity.java` (L89–188; `MAX_CONNECTORS=32`, `MAX_NAME_LEN=64`).
- Поле: `public String tag = "";` (рядом с `targetRef`, L102).
- Константа: `public static final int MAX_SOCKET_TAG_LEN = 32;` (или ссылка на `TemplateConnector.MAX_SOCKET_TAG_LEN`).
- `copy()` L104–115: `c.tag = this.tag;`.
- `sanitized()` L118–132: `c.tag = TemplateConnector.cleanTag(this.tag);`.
- `toTag()` L134–147: `if (this.tag != null && !this.tag.isEmpty()) t.putString("Tag", this.tag);` (omit-when-empty — старые сохранения байт-в-байт).
- `fromTag()` L149–160: `c.tag = t.contains("Tag", Tag.TAG_STRING) ? t.getString("Tag") : "";` → `sanitized()`.
- `toBuf()` L162–174: **в конец** `buf.writeUtf(this.tag == null ? "" : this.tag, MAX_SOCKET_TAG_LEN);`.
- `fromBuf()` L176–187: **в конец** `c.tag = TemplateConnector.cleanTag(buf.readUtf(MAX_SOCKET_TAG_LEN));`.
- Копирование без правок: `transformMetadata` L531–562 (тег не зависит от поворота/зеркала), `writeVisualData` L1296–1320 + `connectorsToTag` L1333–1338, `saveAdditional/load` L1346–1483 (`Connector.toTag/fromTag`), `applyEditorSnapshot` L1209–1240 (`sanitized()`), `setConnectors/updateConnector/addConnector` L1165–1206.

### 2.2 Захват/трансформации/копии
- `MapgenCapture` L146–149 и L217/L261–264 уже вызывают `TemplateConnector.fromAnchor(...)` — тег едет автоматически; ручных копий полей не добавлять.
- `MapTemplate.toTag/fromTag` (L408–495) хранит тег внутри `Connectors` через `TemplateConnector`; отдельных ключей шаблона нет.
- Повороты/зеркала (`MapgenTransform`, `StructureTransform.transformOffset` в `transformMetadata`) тег не трогают — он не геометрический.

### 2.3 Пакеты якоря
`C2SAnchorEditPacket` (L47–50, L70–79) / `S2COpenAnchorEditorPacket` (L49–52, L76–89) используют `Connector.toBuf/fromBuf` — правок кода не требуют; **обязателен** bump `StructureNetwork.PROTOCOL_VERSION = "3"` (`.../structure/network/StructureNetwork.java:29`).

---

## 3. Движок правил (`com.physmod.mapgen.gen`)

### 3.1 `SocketRuleEngine` (новый, чистый статический, headless)
Файл: `src/main/java/com/physmod/mapgen/gen/SocketRuleEngine.java`.

```java
public final class SocketRuleEngine {
    /** Полный тест стыка с правилами; rules EMPTY и !banSameTemplate ⇒ legacy ConnectorMatcher.compatible/canDock. */
    public static boolean compatible(@Nullable SocketRuleSet rules, boolean banSameTemplate,
                                     String templateIdA, String templateIdB,
                                     TemplateConnector a, TemplateConnector b,
                                     String zoneA, String zoneB, @Nullable PlacedNode nodeA, @Nullable PlacedNode nodeB);
    public static boolean canDock(@Nullable SocketRuleSet rules, boolean banSameTemplate,
                                  String templateIdA, String templateIdB,
                                  Direction worldDirA, Direction worldDirB,
                                  TemplateConnector a, TemplateConnector b,
                                  String zoneA, String zoneB, @Nullable PlacedNode nodeA, @Nullable PlacedNode nodeB);
    /** Диагностика/`rule test`: вердикт правила (ALLOW/DENY/NONE) + причина (RULE:<id>/DUPLICATE/MATRIX/GEOMETRY). */
    public static Verdict verdict(...); // вложенный record Verdict(boolean compatible, Reason reason, @Nullable String ruleId)
}
```
Алгоритм (канон `SOCKETS_TZ §6.1`; фактические зоны `zoneA/zoneB` переданы вызывающим):
1. `banSameTemplate && templateIdA.equals(templateIdB)` → `false` (до правил; `ALLOW` не отменяет).
2. Геометрия: `worldDirA == worldDirB.getOpposite()`; если `isVerticalType(a.type()) || isVerticalType(b.type())` → ось `worldDirA == Y`; (в `compatible`-проверке без направлений — только матрица/правила; vertical lock/aligned/offset/коллизии/бюджеты остаются в `MapPlanner`).
3. `rules == null || rules.isEmpty()` → `ConnectorMatcher.canDock(...)` / `ConnectorMatcher.compatible(...)` (старый код, ноль аллокаций).
4. Нормализовать фактические зоны (`norm(zoneA)`, `norm(zoneB)`).
5. `SocketRule r = rules.firstMatch(source/target, tags, zoneA, zoneB, directedOrderKey)`:
   - **локальный уровень** (`LOCAL`/`GATE`) в порядке добавления:
     - `LOCAL(z)`: применимо при `za == zb == z`; `source`↔`target` по селекторам с учётом симметрии/`directed` (канон. порядок концов).
     - `GATE(from,to)`: применимо при `(za=from, zb=to)`; при `directed=false` также `(za=to, zb=from)`; при `directed=true` только `from→to` (источник — конец в `from`, цель — в `to`).
   - затем **`MAP`** в порядке добавления: применимо только при `za == zb`; селекторы с учётом симметрии/`directed`.
   - Селектор по концу: `ANY` → да; `TAG(a)` → `tag.equals(a)`; `EXCEPT(S)` → `!S.contains(tag)`.
   - Симметрия (`directed=false`): проверяются обе ориентации `(source→target)` и `(target→source)`; для канонически упорядоченной пары (мировой центр сокета `x,y,z` → `template id` → индекс коннектора в шаблоне; меньший = `source`) достаточно сравнить одну, но движок обязан давать одинаковый результат независимо от порядка аргументов вызова (`directed` и симметрия инвариантны к порядку `a/b`).
   - `GATE` + `directed=false` — симметричный (оба направления зон); `GATE` + `directed=true` — только `from→to` (концы не переупорядочиваются каноническим ключом).
6. Если правило найдено: `DENY` → `false`; `ALLOW` → `true` (поверх матрицы в области правила).
7. Если правила не найдено → legacy `ConnectorMatcher.compatible/canDock`.

> Живые точки, где позиция/зона пробного узла ещё не финальны (предфильтр `candidateWeight`), проверяют **обе ориентации консервативно**; окончательный вердикт — в `findPlacement`/`addNode` по фактическим зонам (см. §3.3).

### 3.2 `ConnectorMatcher` (перегрузки-делегаты)
Файл: `ConnectorMatcher.java` — **старые `compatible(a,b)` / `canDock(dirA,dirB,a,b)` не трогаем** (бит-в-бит), добавляем только делегаты:
```java
public static boolean compatible(@Nullable SocketRuleSet rules, boolean banSameTemplate,
                                 String templateIdA, String templateIdB,
                                 TemplateConnector a, TemplateConnector b, String zoneA, String zoneB) { …SocketRuleEngine… }
public static boolean canDock(@Nullable SocketRuleSet rules, boolean banSameTemplate,
                              String templateIdA, String templateIdB, Direction dA, Direction dB,
                              TemplateConnector a, TemplateConnector b, String zoneA, String zoneB) { … }
```
(цикла нет: движок в fallback зовёт старые методы).

### 3.3 Проводка в `MapPlanner` (все точки)
Файл: `src/main/java/com/physmod/mapgen/gen/MapPlanner.java`.

**Ctx (L523–589):** добавить
```java
@Nullable final SocketRuleSet socketRules;  // project == null ? null : project.socketRules()
final boolean banSameTemplate;              // project != null && project.banSameTemplate()
```
инициализировать в `Ctx(...)` (L574–589) из `project`; per-run override для правил/дублей не нужен (они per-map, как `layoutMode`). При `project == null`/`socketRules.isEmpty() && !banSameTemplate` — ветки legacy не меняются.

**Точки (строки v0.1.57 → замена):**

| Строка | Метод | Замена / требование |
|---|---|---|
| 844 | `grow()` | `pickTemplate(a, dockZone)` → знать источник: `node`, `tplA`, `a`, `danchorZone`; фактическая зона источника = `node.zone` (уже размещён), зона цели = `resolveZone(b.zone()/zoneGroup, hull)` — до выбора кандидата неизвестна, поэтому предфильтр консервативный (`socketRules` учитывает `LOCAL(none)`/`GATE` как потенциально применимые, `MAP` — как для `za == zb`). После `findPlacement` — окончательный вердикт. |
| 883–914 | `pickTemplate` | добавить параметры `PlacedNode nodeA, String srcZone`; в цикле `candidateWeight(tpl, a, dockZone, allowed, nodeA, srcZone)` — `candidateWeight` получает `tpl.id()` (для `banSameTemplate`), роль/теги и зону источника; при непустых правилах/бане предфильтр пропускает кандидата, если существует **хотя бы одна** пара коннекторов, допустимая по консервативной проверке (обе ориентации для `directed`, все возможные зоны `zoneB` — `resolveZone` по фактическому hull/объявленной зоне); окончательный отсев — в `findPlacement`/`addNode`. При `socketRules` пустых и `!banSameTemplate` — ровно старый `ConnectorMatcher.compatible(a,b)` (RNG-порядок и вес не меняются). |
| 922–976 | `candidateWeight` | сигнатура `(tpl, a, dockZone, allowed, nodeA, srcZone)`; `if (this.banSameTemplate && tpl.id().equals(srcId(nodeA))) return null;` (источник — уже размещённый узел; при `nodeA == null` — legacy); проверка совместимости — см. выше (консервативно при правилах). `variantRng` не трогать. |
| 1006–1040 | `pickVariant` | пробросить те же новые параметры в `candidateWeight` (те же фильтры). |
| 1053–1107 | `findPlacement` | (а) L1059 `ConnectorMatcher.compatible(a, chosen.connectors().get(i))` → предфильтр по консервативной проверке (окончательный вердикт ниже); (б) L1077 `ConnectorMatcher.canDock(worldDirA, worldDirB, a, b)` → после расчёта `worldDirB` и **фактической зоны `zoneB`** (`resolveZone(b.zone().isEmpty() ? chosen.zoneGroup() : b.zone(), hull)` уже на L1092 — поднять расчёт `hull`/`zoneB` до вердикта, но коллизии/бюджеты оставить на своих местах): `SocketRuleEngine.canDock(this.socketRules, this.banSameTemplate, nodeA.templateId, chosen.id(), worldDirA, worldDirB, a, b, nodeA.zone, zoneB)`. Проверка до `return` (после `collides`/бюджетов), чтобы геометрия/коллизии не маскировались; при отказе — `stats.canDock++`/новый счётчик и `continue`. |
| 1126–1225 | `connectLandmarks` | L1179 `ConnectorMatcher.compatible(a, b)` → предфильтр по фактическим зонам `nodeA.zone`/`nodeB.zone` и id `tplA.id()/tplB.id()`; L1164 `isCorridor(a.type())` остаётся; при `banSameTemplate` — пропуск пар с равными id (см. мосты). |
| 1291–1319 | `findLoopPair` | L1307 `ConnectorMatcher.canDock(dirA, dirB, a, b)` → движок с `nodeA.zone, nodeB.zone`, `nodeA.templateId, nodeB.templateId`. |
| 1325–1367 | `corridorBridges` | L1351 `ConnectorMatcher.compatible(a, b)` → движок с фактическими зонами/id; `!isCorridor(a.type())` остаётся; `banSameTemplate` — в pre-check и звеньях. |
| 1387–1568 | `placeStraightCorridor` | L1441 far-dock `canDock(farDir, dirB, conns.get(endB), b)` → движок (id `corridor.id()` vs `nodeB.templateId`, фактические зоны: у конечного сегмента — `resolveZone(corridor.zoneGroup(), hull сегмента)`, у `nodeB` — `nodeB.zone`; hull сегмента до места — по предпроверке `dockOrigin`/bounds). В цикле L1496–1515: перед `addNode` проверить `banSameTemplate` для пары `(prevTpl.id(), corridor.id())` (цепочка из одного и того же коридора при `banSameTemplate=true` запрещена: `segments > 1` ⇒ цепочка невозможна, pre-check до `addNode`; `prevTpl` первого звена — `nodeA.tpl`), а также правила для стыка `prevConn→endA` (фактические зоны `prevPlaced.zone`, `resolveZone(corridor.zoneGroup(), hull сегмента)`); при отказе — `chainOk=false` → существующий полный rollback L1525–1561 (ничего не остаётся: ни узлов/рёбер, ни frontier, ни счётчиков квот, ни `connectorUsed`). |
| 1572–1587 | `capDeadEnds` | Семантика §0 ТЗ/FR-13: при `banDeadEnds=false` — без изменений (авторский `DEAD_END` без заглушек; прочие — `Cap`-заглушки). При `banDeadEnds=true` generic `Cap` не используется: остаток открытых сокетов закрывается 1-сокетными завершителями (новый проход §3.4) до/вместо `capDeadEnds`; если закрыть нельзя — план невалиден (`validate`/ворота regen §3.5). |
| 1591–1648 | `validate` | при `banDeadEnds=true` добавить проверку «нет незакрытых/недопустимых листьев»: для каждого узла-листа (не landmark/терминал) либо все сокеты `connectorUsed`, либо ребро к 1-сокетному завершителю; иначе `connected=false` / `validationMessage` с причиной (не `"ok"`). |
| 389–432 | `buildLibraryReport` / `diagnoseLibrary` | без изменений по умолчанию (legacy); опционально перегрузка `diagnoseLibrary(lib, project, mapId)` для `rule test`/диагностики проекта — в 13.9c. |
| 1783–1790 | `connectorSignature` | `triples.add(c.type() + "@" + c.zone() + ":" + c.direction().getName() + (c.tag().isEmpty() ? "" : "#" + c.tag()));` — при пустых тегах строка бит-в-бит прежняя. |

**Важно (RNG/legacy):** при `socketRules` пустом и `!banSameTemplate` `pickTemplate`/`candidateWeight`/`pickVariant`/`findPlacement`/`connectLandmarks`/`findLoopPair`/`corridorBridges`/`placeStraightCorridor` обязаны давать тот же состав кандидатов, порядок и расход `rng`/`variantRng`, что v0.1.57 (G1/L1 pinned-хеши). Новые ветки `banSameTemplate`/правил в горячий путь входят только при их включении. `pickTemplate(a, dockZone)` сохраняет 2-арг сигнатуру-обёртку для существующих тестов (`MapgenGenerationTest` L350–353), чтобы не менять ожидания 10 наборов; новая логика — в перегрузке с контекстом источника.

### 3.4 1-сокетные завершители при `banDeadEnds=true` (новый проход `closeDeadEnds`)
- Точка: `planCore` шаг 6 (L334–335). При `banDeadEnds=false` — строго старый `capDeadEnds()` без изменений (L1572–1587). При `banDeadEnds=true` — `closeDeadEnds()` вместо него: generic `Cap`-заглушки не ставятся (FR-13), каждый оставшийся открытый сокет закрывается 1-сокетным завершителем.
- Алгоритм:
  1. Собрать открытые сокеты `openConnectors()` (L1652–1663); если пусто — готово.
  2. Для каждого открытого сокета (детерминированный порядок: узлы/коннекторы как в `openConnectors`, попытки — фиксированный порядок библиотеки, без RNG; циклы/мосты уже отработали в шагах 4–5) подобрать завершитель.
  3. Кандидат-завершитель: шаблон ровно с **одним** коннектором (`connectors().size() == 1`), существующая роль, не `LANDMARK`, не `DEAD_END` (терминал при `banDeadEnds=true` запрещён в росте; пример — `GATE`/`ROOM`/`CORRIDOR` с одним сокетом), проходящий `banSameTemplate` (если включён), правила, матрицу и геометрию (`canDock`, `dockOrigin`, коллизии, бюджеты, `resolveZone`/квоты — тем же путём, что `findPlacement`/`addNode`).
  4. При успехе: `addNode(...)`, пометить оба сокета `connectorUsed`, добавить ребро (вид `"dock"` или новый `"terminator"` — если сохранить канон `MapPlan.Edge`, допустимые `kind` фиксируются в тесте; предпочтительно новый `kind="terminator"` для диагностики, но не ломая BFS-валидатор).
  5. Если хотя бы один открытый сокет не удалось закрыть — **полный rollback** всех завершителей этого прохода (снимок как в `placeStraightCorridor` L1474–1490: nodes/edges/frontier/orderedFrontier/growable/totalBlocks/placedCount/zoneRooms/zoneBlocks/roleCount/zoneTemplateCount/zoneRoleCount/`connectorUsed`/`grid.release` — тот же набор, что L1530–1559) и `plan.connected=false` + `validationMessage` с причиной (например `deadend_unclosable:<n>`); `plan.caps` не заполняется.
- `planCore` при `banDeadEnds=true` и незакрытом сокете/`!plan.connected` — невалидный план; `runRegen`/`runRegenForGui` обязаны отказать **до** `enqueueClear` (L1562–1575) — см. §3.5.

### 3.5 Ворота валидности плана в `plan`/`regen` (команды и GUI)
- Файл: `MapgenCommands.java`:
  - `runPlan`/`runPlanForGui` (L1498–1518, L1669–1671): план не мутирует мир и так; но `data.setLastPlan(mapId, plan)` для невалидного плана не сохранять (или сохранять только как диагностику — по `plan.connected`), с понятным сообщением.
  - `runRegen` (L1548–1612): **сначала** построить план (`MapPlanner.plan(...)`), проверить `plan.connected` и (при `banDeadEnds`) отсутствие незакрытых сокетов; только потом выполнять очистку/вставку/`enqueueCaps`/`enqueuePlace`. Сейчас очистка идёт на L1562–1575 **до** планирования (L1584) — переставить порядок: план → валидация → очистка/вставка; при отказе вернуть 0/failure с причиной, ничего не меняя в мире/реестрах (`setLastPlan` только для валидного или как диагностика; `toClear`/`seals` не трогать).
  - `runRegenForGui` (L1680–1703): уже строит `preview` до `runRegen`; добавить ту же проверку валидности до `planHullInteractable`/`runRegen`, чтобы GUI-путь не начинал очистку.
- Ворота 13.9a: headless-тест на «невалидный план ⇒ ни одного вызова `TemplatePlacer.enqueue*`, реестры/счётчики не изменились».

---

## 4. Персистентность

### 4.1 `MapProject`
Файл: `src/main/java/com/physmod/mapgen/data/MapProject.java` (поля L60–110, `zones()` L362–370, `removeZone` L328–348, `toTag` L760–916, `fromTag` L918–1112).
- Поле: `private final SocketRuleSet socketRules = new SocketRuleSet();` и `private boolean banSameTemplate;`.
- API:
  - `public SocketRuleSet socketRules();`
  - `public boolean addSocketRule(SocketRule r)` — валидирует scope-зоны против `zones()` этой карты (`local`/`gate` только существующие зоны; `gate` `from != to`; правила не создают зон), cap 128, дубль id → false.
  - `public boolean removeSocketRule(String id)`; `public int clearSocketRules()`; `public boolean setBanSameTemplate(boolean ban)`; `public boolean banSameTemplate()`.
- `zones()` (L362–370): `LOCAL`/`GATE`-правила **не** добавляют зон в `zones()` (иначе ломается общий cap `MAX_ZONES` и снимок GUI); зоны берутся только из существующих источников (volumes/whitelist/weights/quotas/classes).
- `removeZone` (L333–341): в `rules`-выражение добавить `| this.socketRules.onZoneRemoved(id) > 0` (удаление зоны карты удаляет её `LOCAL`/`GATE`-правила; частичное удаление бокса с `index >= 0` правила не трогает).
- `toTag()` после `ZoneClasses` (L905–914):
  ```java
  if (!this.socketRules.isEmpty()) { tag.put("SocketRules", this.socketRules.toTag()); }
  if (this.banSameTemplate) { tag.putBoolean("BanSameTemplate", true); }
  ```
- `fromTag()` после L1110:
  ```java
  project.socketRules = SocketRuleSet.fromTag(tag, "SocketRules", project);
  project.banSameTemplate = tag.getBoolean("BanSameTemplate");
  ```
  absent-safe: без ключей — пустой набор/`false`, старый NBT байт-в-байт; битые правила/селекторы/чужие зоны пропускаются с логом; `LOCAL`/`GATE` на несуществующие зоны этой карты отбрасываются.
- `MapgenSavedData` (L509–608 — образец делегатов `addZoneBox`/`setZoneRoleQuota`): добавить `addSocketRule(mapId, rule)`, `removeSocketRule(mapId, id)`, `clearSocketRules(mapId)`, `setBanSameTemplate(mapId, ban)` с `setDirty()` при изменении (команды/пакет работают через `data`, а не напрямую).

### 4.2 `TemplateLibrary.IndexEntry`
Файл: `src/main/java/com/physmod/mapgen/data/TemplateLibrary.java` (L49–136; `MAX_TEMPLATES=512`).
- Поле `public List<String> socketTags = List.of();` — в `IndexEntry.of(tpl)` (L76–93): уникальные непустые `c.tag()` в порядке появления (`LinkedHashSet`), ≤ `MapTemplate.MAX_CONNECTORS`.
- `toTag()`/`fromTag()`: `SocketTags` (ListTag строк) omit-when-empty; absent-safe → пусто (legacy = пусто ⇒ GUI «теги не заданы»); при загрузке капнуть ≤ `MAX_CONNECTORS`, строки ≤32, normalize.

### 4.3 `S2COpenMapgenLibraryPacket`
Файл: `.../mapgen/network/S2COpenMapgenLibraryPacket.java` (L22–108).
- `LibraryEntry` (L25–31): `+ List<String> socketTags` (последним).
- `fromLibrary` (L34–44): `List.copyOf(e.socketTags)`.
- `encode/decode` (L46–108): в конец записи `writeVarInt(size)` + `writeUtf(tag, MAX_SOCKET_TAG_LEN)`; decode — `DecoderException` при `size < 0 || size > MapTemplate.MAX_CONNECTORS`; строки нормализуются/капятся. После `entries` — существующие `activeMapId/mapIds` без изменений.

---

## 5. Сеть

### 5.1 `S2COpenMapgenGenerationPacket` (+правила карты и `banSameTemplate`)
Файл: `.../mapgen/network/S2COpenMapgenGenerationPacket.java` (record L46–65, `fromServer` L123–243, `encode` L254–364, `decode` L366–523).
- Record: два последних компонента **в конец** (после `zoneWeights`): `List<SocketRuleInfo> socketRules`, `boolean banSameTemplate`.
- Вложенный record: `SocketRuleInfo(String id, String source, String target, boolean deny, boolean directed, String scope, String fromZone, String toZone)` — `source/target` в канонической строке `SocketTagSelector.format()`, `scope` = `"map"|"local"|"gate"` (для `map` зоны пустые).
- `fromServer` (L227–242): `project == null ? List.of() : project.socketRules().rules().stream().map(...)`; `banSameTemplate = project != null && project.banSameTemplate()`; обернуть в `wireBound(..., SocketRuleSet.MAX_RULES)`; `MAX_SOCKET_RULES` рядом с `MAX_WARNINGS` (L114–120).
- `encode` (в конец L363): `varInt(size)` + на правило `writeUtf(id, 32)`, `writeUtf(source, MAX_TEXT_LEN)`, `writeUtf(target, 256)`, `writeBoolean(deny)`, `writeBoolean(directed)`, `writeUtf(scope, 8)`, для `local`/`gate` — `writeUtf(zone/from, MAX_ID_LEN)` (+ `to` для `gate`); затем `writeBoolean(banSameTemplate)`.
- `decode` (после `zoneWeights` L510–519): `DecoderException` при `count < 0 || count > SocketRuleSet.MAX_RULES`; для каждого — строгий разбор `SocketTagSelector.parse(...)` (null → `DecoderException`), допустимый `scope` (`"map"/"local"/"gate"`, иначе `DecoderException`), для `local`/`gate` — непустые зоны (`MAX_ID_LEN`), `gate.from != gate.to`; `banSameTemplate` — `readBoolean`.
- Клиентский `MapgenGenerationScreen.applySnapshot` (L168+): сохранить `socketRules` и `banSameTemplate` (копия) и сбрасывать armed-confirm, если правило/цель исчезли при refresh (по образцу N-4 L256–275).

### 5.2 Новый `C2SMapgenSocketRulePacket`
Файл: `.../mapgen/network/C2SMapgenSocketRulePacket.java` (зарегистрировать в `MapgenNetwork.register()` L59–92, `PLAY_TO_SERVER`).

```java
public record C2SMapgenSocketRulePacket(int action, String mapId, String ruleId,
                                        String source, String target,
                                        boolean deny, boolean directed, String scope,
                                        String fromZone, String toZone, boolean banSameTemplate) {
    public static final int ACTION_ADD = 0;              // добавить правило; пустой ruleId -> авто-id; дубль id -> failure
    public static final int ACTION_REMOVE = 1;           // удалить правило по ruleId
    public static final int ACTION_CLEAR = 2;            // очистить все правила карты
    public static final int ACTION_SET_DUPLICATE_BAN = 3; // banSameTemplate = msg.banSameTemplate
}
```
- `encode/decode`: `writeByte(action)` (валидировать `0..3` в decode → `DecoderException`), `mapId`/`ruleId`/`fromZone`/`toZone` — `writeUtf(..., MapTemplate.MAX_ID_LEN)`, `source`/`target` — `writeUtf(..., SocketTagSelector.MAX_TEXT_LEN)`, `scope` — `writeUtf(..., 8)`, `deny/directed/banSameTemplate` — `writeBoolean`. Никаких координат.
- `handle` (образец — `C2SMapgenGenerationPacket.handle` L136–218): `context.enqueueWork` → `ServerPlayer` → `EditorPermissions.canUseEditor` → `MapgenNetwork.tryUse(player, "genSocketRule" + action, 10)` → `PhysModServerConfig.isMapgenEnabled()` → `MapgenSavedData.get(level)` → `resolveMapId` (пустой `mapId` = активная; несуществующая → `map.not_found`) → `MapgenCommands.runSocketRuleForGui(player, ...)` (общий путь с командой: парсинг/валидация/мутация/сообщения; внутри — `data.addSocketRule/removeSocketRule/clearSocketRules/setBanSameTemplate`) → `MapgenNetwork.sendGeneration(player)` (обновить снимок). Ошибки — `displayClientMessage(translatable(...))` с ключом; частичных изменений нет.

### 5.3 Версии протоколов
- `MapgenNetwork.PROTOCOL_VERSION` `"6"` → `"7"` (L36, комментарий L35 обновить: 13.9 sockets).
- `StructureNetwork.PROTOCOL_VERSION` `"2"` → `"3"` (L29).
- Остальные каналы не трогать.

---

## 6. Команды

### 6.1 `/fm anchor <pos> connector tag <idx> <tag>` (StructureCommands)
Файл: `src/main/java/com/physmod/structure/StructureCommands.java` (ветка `connector` L64–81; `executeConnectorAdd` L141–172; `executeConnectorRemove` L174–186; info L255–267).
- Добавить ветку:
  ```
  .then(Commands.literal("tag")
      .then(Commands.argument("idx", IntegerArgumentType.integer(0))
          .then(Commands.argument("tag", StringArgumentType.word())
              .executes(ctx -> executeConnectorTag(ctx, idx, tag)))))
  ```
  `tag` = `"-"` → очистить (`""`); иначе `TemplateConnector.cleanTag(arg)`; если результат пуст/невалиден (символы/длина вне `[a-z0-9_.-]`/32 — command `word()` допускает `!` и т.п., нужно проверить, что `cleanTag` не «съел» ввод) → failure `command.frontmine.anchor.bad_tag`; непустой валидный тег — `c.tag = ...`.
- Мутация: `Connector c = be.getConnectors().get(idx)` (копия!), `c.tag = cleaned; be.updateConnector(idx, c);` (L1183–1190: `sanitized()` + `markChangedAndSync`). Индекс вне диапазона → `connector_bad_index` (как L181).
- `executeConnectorAdd` (L156–161): новый коннектор получает `tag = ""` (поле по умолчанию; аргумент `tag` в `add` не добавляем — существующий синтаксис `add <dir> <type> <zone> [joint] [target]` не ломается).
- `anchor info` (L263–266): в строку `command.frontmine.anchor.info.connector` добавить `tag='%s'` (пусто → `-`) и обновить ключ в обоих lang (арность +1); аналогично в `MapgenCommands.executeTemplateInfo` L1001–1004 (`template.info_connector` + `tag='%s'`; ключ один).

### 6.2 `/fm mapgen rule ...` (MapgenCommands)
Файл: `src/main/java/com/physmod/mapgen/command/MapgenCommands.java` (дерево `build()` L206–465, `mapOverride` L468–473, `parseMapFlag` L188–203, `FLAG_SUGGEST` L491–504; образец именованных флагов — `PlanOpts`/`parseOpts` L482–563; `runPlan`/`runRegen` L1487–1612; `run*ForGui` L1669–1734).
```
/fm mapgen rule list [map=<id>]
/fm mapgen rule add <source> <target> [allow|deny] [directed] [local=<zone> | from=<zoneA> to=<zoneB>] [map=<id>]
/fm mapgen rule remove <id> [map=<id>]
/fm mapgen rule clear [map=<id>]
/fm mapgen rule test <source> <target> [tagA=<t>] [tagB=<t>] [typeA=room_door] [typeB=room_door] [zoneA=core] [zoneB=core] [map=<id>]
/fm mapgen rule duplicate on|off [map=<id>]
```
- `<source>/<target>` — один токен `SocketTagSelector.parse` (`any`, `tag:a`, `except:a,b`). Внимание: `except:a,b` содержит `,` — `StringArgumentType.word()` не принимает `,` (brigadier word = `[a-zA-Z0-9_.+-]`); **использовать `StringArgumentType.string()` для селекторов** (или принимать селекторы через greedy-опции), иначе команда не примет `except:` — проверить на этапе 13.9b. Аналогично `tag:` содержит `:` — тоже вне `word()`; значит селекторы брать как `string()` (в кавычках) либо парсить из greedy-строки в фиксированном порядке `source target ...`. Рекомендуемый простой для командных блоков вариант: `<source> <target>` как `StringArgumentType.string()` (кавычки для `tag:a`/`except:a,b`), либо `greedyString` с первыми двумя токенами; зафиксировать в тестах 13.9b.
- `add`: разобрать опции по образцу `parseOpts` (неизвестный ключ → failure `bad_rule_opt`; `allow`/`deny` — позиционные токены-слова после `<target>` до `map=`; `directed` — флаг; `local=`/`from=`+`to=` — взаимоисключающие, `from` без `to` → failure); scope-зоны проверяются против `project.zones()` (этой карты); `SocketRule` с пустым id → `data.addSocketRule(mapId, rule)` (авто-id); дубль id/кап → failure `rule_exists`/`cap`; успех — `rule_added` c id.
- `list`: заголовок `rule.list_header` (mapId, count); строки «id: source → target [ALLOW|DENY] [directed] [map|local=z|gate=from→to]»; при пустом наборе — `rule.list_empty`.
- `remove`/`clear`/`duplicate`: `data.removeSocketRule/clearSocketRules/setBanSameTemplate`; `clear` возвращает число; `duplicate on|off` → `banSameTemplate` (true/false), сообщение `rule.duplicate_set`.
- `test`: строит `SocketRule`-независимый вердикт через `SocketRuleEngine` (или `rules.firstMatch` + legacy) с фиктивными `TemplateConnector` (`tag/type/zone`, direction N/S без разницы для `compatible`; для `canDock` — опции `dirA/dirB` опционально); печатает `rule: <ALLOW id|DENY id|NONE> | engine: true/false | legacy: true/false | zoneA/zoneB`; без мутации.
- GUI-обёртки: `public static int runSocketRuleForGui(ServerPlayer sender, int action, String mapId, String ruleId, String source, String target, boolean deny, boolean directed, String scope, String fromZone, String toZone, boolean banSameTemplate)` → внутри те же parse/validate/mutate/сообщения через `sender.createCommandSourceStack()`, возврат 0/1 (внешний пакет уже проверил Creative/cooldown/enabled).
- `FLAG_SUGGEST`/новый `RULE_FLAG_SUGGEST`: `allow`, `deny`, `directed`, `local=`, `from=`, `to=`, `map=`, `tagA=`, `tagB=`, `typeA=`, `typeB=`, `zoneA=`, `zoneB=`, `on`, `off` — по последнему токену.

---

## 7. GUI и lang

### 7.1 `AnchorEditorScreen` (+`AnchorConnectorGizmoScreen`) — тег на якоре
Файл: `src/main/java/com/physmod/structure/client/AnchorEditorScreen.java` (детальная панель L270–333; `rebuildConnectorList` L890–898; `refreshDetail` L900–931; `connectorSummary` L959–969; `addConnector` L462–473; `saveAndApply` L592–597).
- Поле тега выбранного коннектора: новая строка после type/zone/target (после L330, перед `y += 20` L331):
  ```java
  this.tagBox = makeEditBox(left + 8, y + 20, 120, "", StructureAnchorBlockEntity.MAX_SOCKET_TAG_LEN,
          "gui.frontmine.anchor.connector.tag_hint", s -> { final Connector c = selected(); if (c != null) { c.tag = s; rebuildConnectorList(); } });
  this.tagBox.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.connector.tag_tooltip")));
  this.addRenderableWidget(this.tagBox);
  ```
  (или в той же строке, ужав `targetBox`, если хватает ширины; предпочтительна отдельная строка + `detailSectionBottom = y + 32` и проверка коротких панелей L213–217/343 — при нехватке места уменьшить `connList`/`boundsH` или скрыть строку, как capture-строки).
- `refreshDetail` (L926): `setBox(this.tagBox, c == null ? "" : c.tag);` + `tagBox.setEditable(this.canEdit && ...)` (через `setBox`).
- `connectorSummary` (L959–969): `type + " [" + zone + "]" + (c.tag.isEmpty() ? "" : " #" + c.tag) + " " + joint + " → " + target` (пустой тег не выводится — список не ломается).
- `addConnector()` (L462): новый `Connector` с `tag = ""`.
- `saveAndApply`/`captureTemplate`/`registerLandmark` (L593/L617/L693) уже передают `draftConnectors` через `C2SAnchorEditPacket` — тег едет внутри `Connector.toBuf`.
- `AnchorConnectorGizmoScreen` (телеметрия L211–222, подпись L265–268): добавить `tag=`/`#<tag>` только для чтения; мутаций нет.
- `MapgenLibraryScreen`: только показ тегов (см. §7.3).

### 7.2 `MapgenGenerationScreen` — 9-я вкладка «Сокеты»
Файл: `src/main/java/com/physmod/structure/client/MapgenGenerationScreen.java` (константы вкладок L72–80, `tabButtons` L161, `applySnapshot` L168–275, геометрия L283–390, `tabLabel` L427–441, `rebuildList` L1032–1126, `RowKind` L1129–1133, рендер/действия L1035–1801, `pendingConfirm` L117/L256–275, `CONFIRM_W=34` L62–63, `send` L538–543).
- Константы: `private static final int TAB_SOCKETS = 8; private static final int TAB_COUNT = 9;` (`TAB_MAPS = 7` остаётся; 9-я вкладка — отдельная, **не** под-вью «Зон», по Q10).
- `tabLabel` (L427–437): `case TAB_SOCKETS -> "gui.frontmine.mapgengen.tab.sockets";`; ширина `(panelW-16)/9` ≈ 67px при `panelW=620`; подпись «Сокеты»/«Sockets», обрезка `plainSubstrByWidth` уже есть (L439–440); проверить, что все 9 подписей читаемы (короткие ключи: «Бюдж/Темп/Шабл/Квоты/Зоны/Лендм/План/Карты/Сокеты» — при необходимости короткие `tab.*_short` ключи для en/ru; проверить рендер-геометрию тестом/скриншотом).
- `updateContentVisibility` (L401–419): `listTab` включает `TAB_SOCKETS` (список правил как `ObjectSelectionList`, как `TAB_MAPS`/`TAB_LANDMARKS`); editor overlay (L547–595) не конфликтует.
- `applySnapshot` (L168+): `this.socketRules.clear(); this.socketRules.addAll(s.socketRules()); this.banSameTemplate = s.banSameTemplate();` + в armed-confirm сброс (L256–275): `if ("sr:".equals... )` — если правила с id нет, снять `pendingConfirm`.
- `rebuildList` (L1032–1126): `case TAB_SOCKETS ->` строки:
  - `RowKind.SOCKET_ADD_ROW` («+ правило»);
  - `RowKind.SOCKET_RULE` на каждое правило (иконка/текст: `id: source → target [A]/[D] [dir] [map|local=z|gate=from→to]`), кнопка `×` (armed 2-клик `pendingConfirm="sr:"+id`, `CONFIRM_W`);
  - `RowKind.SOCKET_DUP_ROW` — переключатель `banSameTemplate on/off` (как `TAB_BUDGETS` dead-end ban L615–623/L846–859, `send(C2SMapgenGenerationPacket...)` не подходит по числу полей — новый `C2SMapgenSocketRulePacket.ACTION_SET_DUPLICATE_BAN`);
  - `RowKind.SOCKET_CLEAR_ROW` — «Очистить все» с armed 2-клик (`pendingConfirm="sr:*"`), виден при непустом наборе.
- Форма добавления (по «+ правило»): открыть строку/оверлей (можно `EditTarget`-подобный с двумя EditBox `source`/`target` и кнопками-циклами):
  - `sourceBox`/`targetBox` (подсказки `...rule.source.hint`/`target.hint`, ≤ `SocketTagSelector.MAX_TEXT_LEN`), по умолчанию `any`;
  - toggle `DENY` (ALLOW/DENY), toggle `DIRECTED`, цикл области `MAP → LOCAL(z) → GATE(from,to)` с выбором зоны из `this.zones` (локальные зоны только этой карты; если зон нет — `LOCAL`/`GATE` недоступны);
  - `Save` → `MapgenNetwork.sendToServer(new C2SMapgenSocketRulePacket(ACTION_ADD, this.mapId, "", source, target, deny, directed, scope, from, to, false))`; `Cancel` — закрыть.
  - Клиентская валидация только для UX; сервер авторитетен и отвечает обновлённым `S2COpenMapgenGenerationPacket`.
- Кнопка `×`: `ACTION_REMOVE` с `ruleId` (armed 2-клик); сервер возвращает снимок; при исчезновении — `pendingConfirm` сбрасывается.
- `MapgenGenerationScreen.applySnapshot` не ломает остальные вкладки: новые поля только в конце record, старые индексы не сдвигаются (см. §5.1).

### 7.3 `MapgenLibraryScreen` — read-only теги
Файл: `src/main/java/com/physmod/structure/client/MapgenLibraryScreen.java` (строки L688–695, info-overlay L553–590; импорт `LibraryEntry` L8).
- В `line1`/info-overlay показывать `tags=[a,b]` при непустом `LibraryEntry.socketTags` (новый ключ `gui.frontmine.mapgenlib.tags` / строка `%s`), без EditBox/кнопок — редактирование тегов только на якоре (Q10).

### 7.4 Lang (`en_us.json` / `ru_ru.json` — CRLF, без BOM, одинаковый набор, 1500+N/1500+N)
Новые ключи (ориентир; имена согласовать с существующими семействами, без дублей):
- Anchor GUI: `gui.frontmine.anchor.connector.tag_hint`, `gui.frontmine.anchor.connector.tag_tooltip`.
- Mapgen GUI: `gui.frontmine.mapgengen.tab.sockets` (и при необходимости короткие `*_short` для 9 вкладок), `gui.frontmine.mapgengen.sockets.add`, `...empty`, `...save`, `...cancel`, `...clear`, `...clear.confirm`, `...remove.tooltip`, `...deny.tooltip`, `...directed.tooltip`, `...scope.tooltip`, `...source.hint`, `...target.hint`, `...duplicate.on`, `...duplicate.off`, `...duplicate.tooltip`, `...tags_anchor_hint`, `...bad_rule`, `...too_many`.
- Library: `gui.frontmine.mapgenlib.tags` (`[%s]`/`tags: %s`).
- Изменённые форматы: `command.frontmine.anchor.info.connector` (+`tag='%s'`), `command.frontmine.mapgen.template.info_connector` (+`tag='%s'`) — обновить **оба** файла и проверить арность.
- Команды: `command.frontmine.anchor.connector_tag_set`, `command.frontmine.anchor.bad_tag`; `command.frontmine.mapgen.rule.{list_header,list_empty,list_line,added,removed,cleared,exists,not_found,bad_selector,bad_scope,bad_opt,bad_zone,cap,test_result,duplicate_set,map_not_found}`.

---

## 8. Тесты (headless main-раннеры, стиль существующих)

### 8.1 Новый набор `src/test/java/com/physmod/mapgen/gen/MapgenSocketTest.java`
- `build.gradle`: JavaExec-задача `mapgenSocketTest` (mainClass `com.physmod.mapgen.gen.MapgenSocketTest`, `classpath = sourceSets.test.runtimeClasspath`, `group='verification'`, см. образец `mapgenLayoutTest` L349–354) + в `check.dependsOn` (L355, 11-й набор; `resumeTest` — отдельная задача, не в `check`).
- Кейсы (ориентир ≥ 180 проверок; стиль `check(name, ok)` и `System.out.println("S…")` как в `MapgenLayoutTest`):
  - **S1 `tag` round-trip:** `Connector` (`toTag/fromTag`, пустой не пишется, `toBuf/fromBuf` через `FriendlyByteBuf`, `sanitized`, `copy`, `cleanTag`/`[a-z0-9_.-]`/32/мусор), `TemplateConnector` (`toTag/fromTag`, 8-арг ctor = `""`, `fromAnchor` с rebase), `MapTemplate.toTag/fromTag`, `TemplateLibrary.IndexEntry.socketTags` omit-when-empty/absent-safe, трансформации/копии не меняют тег.
  - **S2 селекторы:** `any`, `tag:a`, `except:a,b`; ошибки (пустой `tag:`, несколько тегов, пустой/дублирующийся/>16 `except`, длинные строки, мусор, пробелы); `format→parse` round-trip; сортировка исключений стабильна; `matches` (пустой тег, чужие теги).
  - **S3 правила/набор:** add/remove/clear, авто-id, дубль id, cap 128, порядок добавления, локальные раньше `MAP`, NBT omit-when-default/round-trip, битое правило/чужая зона в `fromTag` пропускаются, `onZoneRemoved` удаляет `LOCAL`/`GATE` и не трогает `MAP`; `validate` сообщения.
  - **S4 движок — таблица истинности (порядок концов не важен):** `EMPTY` + `banSameTemplate=false` == legacy `ConnectorMatcher.compatible/canDock` на переборе (типы 7 × зоны × направления × joint × теги); далее правила × (ALLOW/DENY × симметрия/`directed` × `MAP`/`LOCAL`/`GATE` × `ANY`/`TAG`/`EXCEPT`) — ожидаемые значения по `SOCKETS_TZ §6.1`; `ALLOW` не обходит геометрию (неверные направления, вертикаль не по Y, mixed vertical, отсутствие противоположных направлений); `directed`-порядок канонический (мировой центр → template id → индекс коннектора; не зависит от порядка аргументов); `GATE` симметричный и направленный; несматченное → legacy-матрица; `banSameTemplate` блокирует одинаковый id при любых поворотах/зеркалах/тегах и `ALLOW`; `false` — legacy.
  - **S5 пользовательские примеры (FR-4):** (a) A↔A и B↔B с финальным `DENY any→any` реально исключают A↔B, A/без тега, B/без тега, чужие теги; (b) без правил — прежняя матрица, включая `airlock_transition`; (c) вентшахты/комнаты по `tag:b` без новых ролей, с проверкой Y-геометрии (`canDock` Y-направления; горизонтальный стык запрещён); (d) `except`-запрет (`DENY tag:a → except:a` запрещает A с не-A, B↔B не затронут); (e) шлюз `ALLOW tag:air ↔ tag:air from=zone_a to=zone_b` симметрично/направленно; `LOCAL(zone_a)` только внутри фактической зоны `zone_a` этой карты; (f) изоляция двух карт с одинаковыми именами зон (правила/локальные зоны одной не действуют в другой).
  - **S6 planner integration (фактические зоны, все точки):** маленькая `TemplateLibrary` (фикстуры как `g1Library`/`deadEndLibrary` L523–620) + `MapProject`: правила доходят до `candidateWeight`, `findPlacement`, `connectLandmarks`, `findLoopPair`, `corridorBridges`, `placeStraightCorridor` (хотя бы по одному тесту на путь, через исход/счётчики); локальная зона = фактическая `PlacedNode.zone` (координатная зона `zoneForHull`/`zoneAt` vs объявленная), а не только объявленное поле; `banSameTemplate` проверен на всех путях, включая каждое звено моста и far-dock; провал цепочки откатывается без остатка (узлы/рёбра/frontier/квоты/счётчики/`connectorUsed`/`grid`).
  - **S7 legacy byte-identity:** `G1`/`L1`-сценарии с пустыми тегами/правилами/`banSameTemplate=false` — SHA-256 = `afad8177…`/`3dd2ae18…`/`e56f96a7…` (константы `MapgenGenerationTest` L94–96/`MapgenLayoutTest` L64–66); `connectorSignature` без тегов не изменился; `MapTemplate.toTag`/`MapProject.toTag` без тегов/правил байт-в-байт.
  - **S8 персистентность:** `MapProject.toTag/fromTag` без правил не содержит `SocketRules`/`BanSameTemplate`; с правилами/баном — round-trip, omit-when-empty; cap/битые/чужие зоны; `Tag` отсутствует у пустых коннекторов; `removeZone` каскадит `LOCAL`/`GATE`.
  - **S9 wire (13.9b):** `S2COpenMapgenGenerationPacket` round-trip с `socketRules`/`banSameTemplate` (0/1/128; >128 → `wireBound` до 128), decode reject >128/битый селектор/битый scope/`gate from==to`/битая зона; `S2COpenMapgenLibraryPacket` `socketTags` round-trip/cap; `C2SMapgenSocketRulePacket` round-trip + reject action/flags (как `rejectsGenAction` L1005–1016); `Connector.toBuf/fromBuf` с тегом и через оба anchor-пакета; `MAX_SOCKET_RULES` рядом с `MAX_WARNINGS`.
  - **S10 границы/константы (расширение G10, L936–1002):** новые константы действий; существующие G1/G8/G10-ассерты не ломать (в G8 `max`-снимок L832–834 и G10 — обновить вызовы конструктора новыми полями при необходимости, ожидаемые числа/хеши — нет).
  - **S11 регрессии §9.2 ТЗ (R1–R4)** — обязательные headless-эксперименты/ассерты ворот 13.9 (описание — в §9.2 ТЗ; фикстуры R1: библиотека без 1-сокетного завершителя / с ним; R2: повороты/зеркала и UP/DOWN — зазор/перекрытие/смещение; R3: multi-box привязки в дальних боксах; R4: очистка/идемпотентность/отсутствие следов у неудачного R1). Не менять ожидания существующих 10 наборов, кроме явных текстовых проверок info-команд (арность ключей).

### 8.2 Регрессии/ворота
- Все 10 существующих наборов — PASS без правки ожидаемых чисел (при правках `template info`/`anchor info` — обновить только тесты точного текста/арности, если есть).
- Lang parity (1500+N / 1500+N, CRLF, без BOM, без дублей) — скрипт-сканер + `forge-reviewer`.
- `forge-reviewer` — отдельный аудит диффа (Creative-гейты, cooldown, decode-границы, отсутствие клиентских импортов в общих классах, отсутствие регрессии RNG/legacy, dedicated-server safe).
- `gradlew build resumeTest` — зелёный; jar — после 13.9b (номер версии — по факту релиза, не фиксируется в этом документационном этапе).

---

## 9. Порядок реализации (шаги/PR; всё в рамках 13.9)

**13.9a (backend, без wire-изменений, тестируется headless):**
1. `TemplateConnector.tag` + `cleanTag` + 8-арг ctor; `Connector.tag` (copy/sanitized/toTag/fromTag); `fromAnchor`; `TemplateLibrary.IndexEntry.socketTags` (`toTag/fromTag`).
2. `SocketTagSelector`, `SocketScope`, `SocketRule`, `SocketRuleSet` (+parse/format/toTag/fromTag/validate/caps).
3. `SocketRuleEngine` (+ `Verdict`) + `ConnectorMatcher` перегрузки-делегаты (старые методы не трогать).
4. `MapPlanner`: `Ctx.socketRules`/`banSameTemplate`; проводка во все точки §3.3 (включая консервативный предфильтр `candidateWeight`/`pickTemplate`/`pickVariant` и окончательный вердикт `findPlacement`/`addNode`); `closeDeadEnds` при `banDeadEnds=true` + `capDeadEnds`-семантика терминалов; `validate`; `connectorSignature`.
5. `MapProject`: `socketRules`/`banSameTemplate` (+ `zones()` без правил, `removeZone` каскад, `toTag/fromTag` omit-when-empty/absent-safe/cap); `MapgenSavedData` делегаты с `setDirty()`.
6. `MapgenCommands`: `runRegen`/`runRegenForGui` — валидация плана до очистки/вставки (FR-13), отказ без побочных изменений.
7. `MapgenSocketTest` (S1–S8, S11-R1..R4) + `build.gradle`; прогон 11 наборов; G1/L1 без изменений.
8. `forge-reviewer` по диффу 13.9a.

**13.9b (wire + команды + GUI + lang):**
9. `Connector.toBuf/fromBuf` (+`StructureNetwork` 3) — проверить оба anchor-пакета round-trip.
10. `S2COpenMapgenGenerationPacket` (+`SocketRuleInfo`/`socketRules`/`banSameTemplate`, wireBound/decode), `S2COpenMapgenLibraryPacket` (+`socketTags`), `MapgenNetwork` `"7"`, новый `C2SMapgenSocketRulePacket` (+регистрация, handler, cooldown, Creative/Map-гейты).
11. `MapgenCommands` `/fm mapgen rule ...` (+`runSocketRuleForGui`, селекторы `string()`/greedy), `StructureCommands` `connector tag`; `template info`/`anchor info` с тегами (lang арность).
12. GUI: `AnchorEditorScreen.tagBox` + summary; `MapgenGenerationScreen` 9-я вкладка «Сокеты» (+ armed confirm, форма правила, переключатель `banSameTemplate`); `MapgenLibraryScreen` read-only теги; `AnchorConnectorGizmoScreen` тег в телеметрии.
13. Lang ключи в en_us/ru_ru (CRLF/no-BOM/parity, 1500+N).
14. Тесты S9–S10 (+обновить `build.gradle` при необходимости), полный `gradlew build resumeTest`, jar, `forge-reviewer` CLEAN.
15. Только после закрытия аудита и реальной реализации — запись о завершении в `VERSIONING.md`, строка 13.9 в `PHASE_STATE.md` (COMPLETED), `TZ.md §9` (13.9), `ROADMAP.md`; коммит. В документационном этапе 13.9 эти строки не меняются на COMPLETED.

**13.9c (опционально, только после a/b):** расширенная диагностика причины отказа пары (правило/дубль/матрица), подсказки селекторов в GUI/командах, шаблоны правил (presets), перегрузка `diagnoseLibrary(lib, project, mapId)`. Отдельная подфаза не вводится.

---

## 10. Чек-лист файлов (что будет затронуто)

| Файл | 13.9a | 13.9b |
|---|---|---|
| `mapgen/model/TemplateConnector.java` | +tag, cleanTag, 8-арг ctor, toTag/fromTag/fromAnchor, consts | — |
| `mapgen/model/SocketTagSelector.java` (new) | весь | — |
| `mapgen/model/SocketScope.java` / `SocketRule.java` (new) | весь | — |
| `mapgen/model/SocketRuleSet.java` (new) | весь | — |
| `mapgen/gen/SocketRuleEngine.java` (new) | весь (+Verdict) | — |
| `mapgen/gen/ConnectorMatcher.java` | +перегрузки-делегаты (старые методы без изменений) | — |
| `mapgen/gen/MapPlanner.java` | проводка всех точек, фактические зоны, closeDeadEnds, signature | — |
| `mapgen/data/MapProject.java` | socketRules/banSameTemplate, zones()/removeZone/cascade, NBT | — |
| `mapgen/data/MapgenSavedData.java` | делегаты + setDirty | — |
| `mapgen/data/TemplateLibrary.java` | IndexEntry.socketTags | — |
| `structure/StructureAnchorBlockEntity.java` | Connector.tag (+ toBuf/fromBuf в a или b — wire только в b) | toBuf/fromBuf |
| `structure/network/StructureNetwork.java` | — | `"3"` |
| `mapgen/network/MapgenNetwork.java` | — | `"7"`, регистрация `C2SMapgenSocketRulePacket` |
| `mapgen/network/S2COpenMapgenGenerationPacket.java` | — | +`socketRules`/`SocketRuleInfo`/`banSameTemplate` |
| `mapgen/network/S2COpenMapgenLibraryPacket.java` | — | +`socketTags` |
| `mapgen/network/C2SMapgenSocketRulePacket.java` (new) | — | весь |
| `mapgen/command/MapgenCommands.java` | валидация плана до regen/clear (FR-13) | `rule ...` + `runSocketRuleForGui`, info-теги |
| `structure/StructureCommands.java` | — | `connector tag`, info-теги |
| `structure/client/AnchorEditorScreen.java` | — | tagBox/summary |
| `structure/client/AnchorConnectorGizmoScreen.java` | — | тег в телеметрии |
| `structure/client/MapgenGenerationScreen.java` | — | 9-я вкладка «Сокеты», `banSameTemplate`, armed confirm |
| `structure/client/MapgenLibraryScreen.java` | — | read-only теги |
| `assets/frontmine/lang/en_us.json`, `ru_ru.json` | — | ключи (1500+N) |
| `src/test/.../MapgenSocketTest.java` (new) | S1–S8, S11(R1–R4) | S9–S10 |
| `build.gradle` | +`mapgenSocketTest`, `check.dependsOn` | — |
| `docs/mapgen/SOCKETS_TZ.md`, `SOCKETS_SKELETON.md` | синхронизация по факту | синхронизация по факту |
| `gradle.properties`, `docs/VERSIONING.md`, `docs/PHASE_STATE.md` | — | **не в документационном этапе**: только после реальной реализации/аудита |

---

## 11. Контрольные точки ворот (gate)

- **13.9a:** 11 наборов PASS (10 существующих + `MapgenSocketTest`), G1/L1 pinned hashes неизменны; S1–S8 и S11 (R1–R4) PASS; тест «EMPTY == legacy»; тест «невалидный план ⇒ мир/реестры не меняются»; `forge-reviewer` CLEAN; `docs/mapgen/SOCKETS_TZ.md` актуализирован при отклонениях.
- **13.9b:** 11 наборов PASS (S9–S10), lang parity (1500+N), wire round-trip с тегами/правилами/`banSameTemplate`, оба протокола `structure` 3 / `mapgen` 7, `forge-reviewer` CLEAN, `gradlew build resumeTest` зелёный, jar собран.
- **Smoke-чек-лист пользователю после 13.9b:** (1) редактор якоря — задать тег `a`/`b` на коннекторах, сохранить, переоткрыть; (2) захват шаблона — теги в библиотеке (read-only) и `template info`; (3) `/fm mapgen rule add tag:a tag:a`, `add tag:b tag:b`, `add any any deny`, `rule test`, `rule list`, `rule duplicate off|on`; (4) генератор — вкладка «Сокеты»: добавить/удалить правило, переключить запрет дублей, regen и убедиться, что A↔A/B↔B стыкуются, чужие теги исключены, при пустом наборе — как раньше; (5) `banDeadEnds` + 1-сокетный завершитель: план без заглушек/тупиков; при отсутствии решения — отказ без изменения мира.

> **Следующий шаг:** 13.9a по §9 (backend + `MapgenSocketTest`), затем 13.9b. Открытых вопросов Q1–Q10 нет.
