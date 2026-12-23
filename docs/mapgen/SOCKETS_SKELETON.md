# FrontMine — Mapgen 13.9: заготовки на разработку (скелет кода)
## Подфаза 13.9 / ROADMAP §2. Парный документ к `docs/mapgen/SOCKETS_TZ.md`

> **Статус:** ПРОЕКТ-скиз (ожидает ревью/утверждения ТЗ и ответов на Q1–Q10 в `SOCKETS_TZ.md §10`); **код не изменён**.
> **Назначение:** пошаговый план файлов/классов/методов/NBT/wire/GUI/команд/тестов, чтобы реализация 13.9a и 13.9b была механической. Номера строк — по v0.1.57 (`6a0a594`).
> **Ворота:** каждый шаг — отдельный патч: `gradlew build resumeTest` (11 наборов) + verify + `forge-reviewer` CLEAN.

---

## 0. Сводка решений (по умолчанию, до ревью)

| Вопрос | Решение по умолчанию (изменяемо после ответа пользователя) |
|---|---|
| Метка сокета | одна строка `label` (`""` = не задана), lowercase-нормализация, ≤ `MAX_SOCKET_LABEL_LEN=32`, charset `[a-z0-9_\-.]` |
| Где хранится | `StructureAnchorBlockEntity.Connector.label`, `TemplateConnector.label` (копия при захвате), NBT `Label` только при непустой |
| Правила | `SocketRuleSet` в `MapProject` (per-map), cap 128, omit-when-empty в NBT |
| Селектор | `ANY` / `SPECIFIC{labels,types,zones}` / `ANY_EXCEPT{labels,types,zones}`; `tag:x` = `label:x` |
| Действие | `ALLOW` / `DENY` (первое совпавшее по `priority desc`, затем порядок) |
| Флаги правила | `crossZone=false`, `allowVerticalPair=false`, `directed=false`; `sourceRole`/`targetRole` опциональны (`""`=любая) |
| Legacy | `SocketRuleSet.EMPTY` ⇒ ветвление = старый код; пустые метки/NBT/сеть не меняются; G1/L1 pinned hashes неизменны |
| Протоколы | `structure` 2→3 (`Connector.toBuf/fromBuf`), `mapgen` 6→7 (новый `S2C`-компонент + новый C2S-пакет правил) |
| Стадия/версия | 13.9a (backend+тесты) → 13.9b (wire+команды+GUI+lang) → 0.1.58 |

---

## 1. Модель (`com.physmod.mapgen.model`)

### 1.1 `TemplateConnector` (новый компонент `label`)
Файл: `src/main/java/com/physmod/mapgen/model/TemplateConnector.java`.

```java
public record TemplateConnector(
        double relX, double relY, double relZ,
        Direction direction, String type, String zone,
        int joint, @Nullable String targetRef,
        String label                 // NEW: "" = не задана
) {
    public static final int MAX_NAME_LEN = 64;
    public static final int MAX_SOCKET_LABEL_LEN = 32;   // NEW
    public static final int JOINT_ROLLABLE = 0, JOINT_ALIGNED = 1;

    // 8-арг совместимый конструктор (старые вызовы в тестах/коде не правим):
    public TemplateConnector(double relX, double relY, double relZ, Direction direction,
                             String type, String zone, int joint, @Nullable String targetRef) {
        this(relX, relY, relZ, direction, type, zone, joint, targetRef, "");
    }
    public TemplateConnector { /* + label = cleanLabel(label); */ }
    public static String cleanLabel(@Nullable String s) { /* trim, lowercase, [a-z0-9_.-], ≤32 */ }
}
```
- `toTag()`: `if (!this.label.isEmpty()) t.putString("Label", this.label);` (иначе NBT не меняется).
- `fromTag()`: `t.contains("Label", Tag.TAG_STRING) ? t.getString("Label") : ""` (absent-safe; legacy → `""`).
- `fromAnchor(c, sx, sy, sz)`: передаёт `c.label` девятым аргументом.

### 1.2 `SocketSelector` (новый)
Файл: `src/main/java/com/physmod/mapgen/model/SocketSelector.java`.

```java
public record SocketSelector(Kind kind, Set<String> labels, Set<String> types, Set<String> zones) {
    public enum Kind { ANY, SPECIFIC, ANY_EXCEPT }
    public static final int MAX_ITEMS = 16;      // на измерение
    public static final int MAX_TEXT_LEN = 256;  // канонический строковый вид (wire/команды)
    public static SocketSelector any();
    public static SocketSelector specific(Set<String> labels, Set<String> types, Set<String> zones);
    // parse("any" | "tag:a" | "label:a" | "type:room_door" | "zone:zone_a" | "any_except[tag:a,type:x]")
    //   -> null на ошибке; "tag:" == "label:"; внутри скобок OR по элементам, AND по измерениям.
    // format(): каноническая строка (lowercase, сортировка внутри измерений) — wire/команды/диагностика.
    // toTag()/fromTag(): "Kind" + опциональные "Labels"/"Types"/"Zones" (omit-when-empty).
    public boolean matches(@Nullable String label, @Nullable String type, @Nullable String zone);
    public boolean isEmptySpecific(); // SPECIFIC без элементов -> невалиден (parse -> null)
}
```
- `matches`: `ANY` → true; `SPECIFIC` → по каждому непустому измерению `contains(lower(value))`, пустое = не фильтр; `ANY_EXCEPT` → `!anyOf(exclusions)` (метка в labels ИЛИ тип в types ИЛИ зона в zones ⇒ исключён).
- Валидация: `labels/types/zones` sanitation (`MapTemplate.sanitizeId` для label/zone, lowercase-clean для type, ≤32), размер ≤16; `SPECIFIC` пустой → `null` (parse) / отбрасывание правила (load).

### 1.3 `SocketRule` (новый)
Файл: `src/main/java/com/physmod/mapgen/model/SocketRule.java`.

```java
public record SocketRule(
        String id,                       // ≤32, [a-z0-9_.-], уникален в наборе; пустой -> авто "r1".."rN"
        SocketSelector source, SocketSelector target,
        boolean deny,                    // false=ALLOW, true=DENY
        boolean crossZone, boolean allowVerticalPair, boolean directed,
        int priority,                    // больше = раньше; default 0
        String sourceRole, String targetRole // ""=любая; serialName TemplateRole
) {
    public static final int MAX_ID_LEN = 32;
    public CompoundTag toTag();                 // omit defaults: Deny/Action only if deny, CrossZone/Vertical/Directed only if true, Priority only if !=0, roles only if non-empty
    public static SocketRule fromTag(CompoundTag t); // absent-safe: Action="deny"|"allow"
    public boolean appliesTo(String labelA, String typeA, String zoneA, @Nullable TemplateRole roleA,
                             String labelB, String typeB, String zoneB, @Nullable TemplateRole roleB);
}
```
- NBT ключи (все omit-when-default): `Id`, `Source` (selector Tag), `Target`, `Action` (`"allow"`/`"deny"`, опускается при allow), `CrossZone`, `AllowVerticalPair`, `Directed`, `Priority`, `SourceRole`, `TargetRole`.
- Роли: если `sourceRole` непустой и `roleA == null` → правило не применяется (консервативно); иначе сравнение `role.serialName().equals(sourceRole)`.

### 1.4 `SocketRuleSet` (новый)
Файл: `src/main/java/com/physmod/mapgen/model/SocketRuleSet.java`.

```java
public final class SocketRuleSet {
    public static final int MAX_RULES = 128;
    public static final SocketRuleSet EMPTY = new SocketRuleSet(List.of());
    public boolean isEmpty();
    public List<SocketRule> rules();                 // неизменяемый вид в порядке добавления
    /** Первое применимое правило к паре в двух ориентациях (directed=false) или в одной (true). */
    @Nullable public SocketRule firstMatch(String la, String ta, String za, @Nullable TemplateRole ra,
                                           String lb, String tb, String zb, @Nullable TemplateRole rb);
    public ListTag toTag();                          // ListTag из SocketRule.toTag (порядок сохраняется)
    public static SocketRuleSet fromTag(CompoundTag mapTag, String listKey); // absent-safe; cap 128; невалидные пропускаются с логом
    public List<String> validate();                  // сообщения об ошибках для команд/GUI
    // add/remove/clear/upsert(id) + дубликат id
}
```
- Порядок: при `add` правила складываются в `LinkedHashMap<String, SocketRule>` (id → rule); `firstMatch` сортирует «вид» по `priority desc`, затем по индексу вставки (кэшировать отсортированный массив при мутации; при `EMPTY` — ранний `null`).

---

## 2. Якорь/BE/захват

### 2.1 `StructureAnchorBlockEntity.Connector`
Файл: `src/main/java/com/physmod/structure/StructureAnchorBlockEntity.java` (L89–188).
- Поле: `public String label = "";` (рядом с `targetRef`, L102).
- `MAX_SOCKET_LABEL_LEN = 32` (константа класса/или `TemplateConnector.MAX_SOCKET_LABEL_LEN`).
- `copy()` L104–115: `c.label = this.label;`.
- `sanitized()` L118–132: `c.label = TemplateConnector.cleanLabel(this.label);`.
- `toTag()` L134–147: `if (this.label != null && !this.label.isEmpty()) t.putString("Label", this.label);`.
- `fromTag()` L149–160: `c.label = t.contains("Label", Tag.TAG_STRING) ? t.getString("Label") : "";`.
- `toBuf()` L162–174: **в конец** `buf.writeUtf(this.label == null ? "" : this.label, MAX_SOCKET_LABEL_LEN);`.
- `fromBuf()` L176–187: **в конец** `c.label = TemplateConnector.cleanLabel(buf.readUtf(MAX_SOCKET_LABEL_LEN));`.
- `applyEditorSnapshot` L1209–1240 / `transformMetadata` L531–562 / `writeVisualData` L1296–1316 / `saveAdditional/load` L1346–1483: проверить, что везде используются `sanitized()/toTag/fromTag` (иначе дописать копирование label).

### 2.2 Захват
`src/main/java/com/physmod/mapgen/MapgenCapture.java`: L146–149 и L217/L262–264 уже вызывают `TemplateConnector.fromAnchor(...)` — метка едет автоматически. Тест: захват (или прямой `fromAnchor`) сохраняет `Label`.

### 2.3 Пакеты якоря
`C2SAnchorEditPacket` / `S2COpenAnchorEditorPacket` используют `Connector.toBuf/fromBuf` (L48–50 и L72–75 / L49–52 и L78–81) — правок кода не требуют; **обязателен** bump `StructureNetwork.PROTOCOL_VERSION = "3"` (`.../structure/network/StructureNetwork.java:29`).

---

## 3. Движок правил (`com.physmod.mapgen.gen`)

### 3.1 `SocketRuleEngine` (новый)
Файл: `src/main/java/com/physmod/mapgen/gen/SocketRuleEngine.java` (чистый статический, headless).

```java
public final class SocketRuleEngine {
    /** Полный тест стыка с правилами; ruleSet==null/EMPTY ⇒ legacy ConnectorMatcher.compatible/canDock. */
    public static boolean compatible(@Nullable SocketRuleSet rules, TemplateConnector a, TemplateConnector b,
                                     @Nullable TemplateRole roleA, @Nullable TemplateRole roleB);
    public static boolean canDock(@Nullable SocketRuleSet rules, Direction dirA, Direction dirB,
                                  TemplateConnector a, TemplateConnector b,
                                  @Nullable TemplateRole roleA, @Nullable TemplateRole roleB);
}
```
Алгоритм (совпадает с `SOCKETS_TZ §6.1`):
1. `rules == null || rules.isEmpty()` → `ConnectorMatcher.canDock(dirA,dirB,a,b)` / `compatible(a,b)` (старый код, ноль аллокаций).
2. `dirA != dirB.getOpposite()` → false. Если `isVerticalType(a.type()) || isVerticalType(b.type())` → `dirA.getAxis() == Y` (флаг `allowVerticalPair` этого не отменяет).
3. `SocketRule r = rules.firstMatch(a.label,a.type,a.zone,roleA, b.label,b.type,b.zone,roleB)`; если null → legacy `ConnectorMatcher.compatible(a,b)`.
4. Если `r.deny()` → false.
5. `sameZone = norm(a.zone).equals(norm(b.zone))`; если `!sameZone && !r.crossZone()` → false (airlock-исключение не действует: правило явно решает).
6. Если пара «вертикальный тип ↔ не-вертикальный/горизонтальный» (смешанная вертикальность) и `!r.allowVerticalPair()` → false.
7. → true.

> Замечание по роли в горячих точках, где роль цели неизвестна (`findLoopPair`/`corridorBridges` — роль шаблона узла доступна через `this.nodeTpls.get(idx).role()` — передавать!). В `buildLibraryReport` без проекта роли известны (`tpl.role()`), правила карты не применяются (диагностика библиотеки — legacy).

### 3.2 `ConnectorMatcher` (перегрузки-делегаты)
Файл: `ConnectorMatcher.java` — **старые методы не трогаем** (бит-в-бит), добавляем:
```java
public static boolean compatible(@Nullable SocketRuleSet rules, TemplateConnector a, TemplateConnector b,
                                 @Nullable TemplateRole roleA, @Nullable TemplateRole roleB) { …делегат в SocketRuleEngine… }
public static boolean canDock(@Nullable SocketRuleSet rules, Direction dA, Direction dB,
                              TemplateConnector a, TemplateConnector b,
                              @Nullable TemplateRole roleA, @Nullable TemplateRole roleB) { … }
```
(структурно без цикла: движок вызывает старые методы `ConnectorMatcher` в fallback-ветке).

### 3.3 Проводка в `MapPlanner` (все точки)
Файл: `src/main/java/com/physmod/mapgen/gen/MapPlanner.java`.
- `Ctx` (L507+): новое поле `@Nullable final SocketRuleSet socketRules;` (в конструкторах `Ctx(...)` — из `project == null ? null : project.socketRules()`; per-run override не нужен).
- Заменить вызовы в `Ctx`-методах (с передачей ролей там, где известны):
  | Строка (v0.1.57) | Метод | Замена |
  |---|---|---|
  | 947 | `candidateWeight` | `SocketRuleEngine.compatible(this.socketRules, a, b, null /*роль источника неизвестна? → узел известен: см. ниже*/, tpl.role())` |
  | 1059 | `findPlacement` | `SocketRuleEngine.compatible(this.socketRules, a, b, tplA.role(), chosen.role())` |
  | 1077 | `findPlacement` | `SocketRuleEngine.canDock(this.socketRules, worldDirA, worldDirB, a, b, tplA.role(), chosen.role())` |
  | 1179 | `connectLandmarks` | `SocketRuleEngine.compatible(this.socketRules, a, b, tplA.role(), tplB.role())` |
  | 1307 | `findLoopPair` | `SocketRuleEngine.canDock(this.socketRules, dirA, dirB, a, b, this.nodeTpls.get(x[0]).role(), this.nodeTpls.get(y[0]).role())` |
  | 1351 | `corridorBridges` | `SocketRuleEngine.compatible(this.socketRules, a, b, nodeA.role, nodeB.role)` + `isCorridor(a.type())` остаётся |
  | 1441 | `placeStraightCorridor` | `SocketRuleEngine.canDock(this.socketRules, farDir, dirB, conns.get(endB), b, corridor.role(), nodeB.role())` |
  | 398/404/426 | `buildLibraryReport` | **без изменений** (legacy; при желании — перегрузка с `SocketRuleSet`+`Map<String,TemplateRole>`) |
  | 1055/1728 | `isVerticalType` | без изменений |
- `candidateWeight` (L922) вызывается из `pickTemplate` (L894) и `pickVariant` (L1020). Роль источника `a` там неизвестна (только `TemplateConnector`), **решение:** добавить параметр `@Nullable TemplateRole sourceRole` в `pickTemplate`/`candidateWeight`/`pickVariant`; в `grow()` (L844) передавать `tplA.role()`; в `pickVariant` — пробрасывать тот же `sourceRole`. Если `sourceRole==null`, правило с `sourceRole` не срабатывает (консервативно) — либо, если ревью потребует, брать роль по `a` из узла; `grow()` всегда её знает, других вызовов `pickTemplate` нет (проверить `grep pickTemplate(`).
- `variantEligible` (L1723) остаётся статическим без правил (вертикальные роли/типы не участвуют в variant-подстановке).
- `connectorSignature` (L1783–1790): `triples.add(c.type()+"@"+c.zone()+":"+c.direction().getName() + (c.label().isEmpty() ? "" : "#"+c.label()));` — при пустых метках строка бит-в-бит прежняя.
- Риск RNG: при `socketRules==null` (== empty) состав кандидатов `candidateWeight` идентичен старому → `rng.nextDouble()`/shuffle те же → G1/L1 хеши неизменны. Тест L1/новый «EMPTY == legacy» это фиксирует.

---

## 4. Персистентность

### 4.1 `MapProject`
Файл: `src/main/java/com/physmod/mapgen/data/MapProject.java`.
- Поле: `private final SocketRuleSet socketRules = new SocketRuleSet();` (или `LinkedHashMap` внутри).
- API: `public SocketRuleSet socketRules();` / `public boolean addOrUpdateRule(SocketRule r)` (false: cap/дубль id? upsert по id — заменяет) / `removeRule(String id)` / `clearRules()` (возврат int для команд).
- `toTag()` (L760–916): **после** `ZoneClasses`:
  ```java
  if (!this.socketRules.isEmpty()) { tag.put("SocketRules", this.socketRules.toTag()); }
  ```
- `fromTag()` (L918–1112): `this.socketRules.loadFrom(tag.contains("SocketRules", Tag.TAG_LIST) ? tag.getList("SocketRules", Tag.TAG_COMPOUND) : null);` — absent-safe, cap 128, невалидные пропуск.
- `MapgenSavedData` делегаты не нужны (доступ через `project`), кроме флагов dirty (`setDirty()` в `MapProject`-мутаторах — проверить, как это делают `setLayoutMode`/`setZoneClass`; вызвать аналогично).

### 4.2 `TemplateLibrary.IndexEntry`
Файл: `src/main/java/com/physmod/mapgen/data/TemplateLibrary.java` (L49–136).
- Поле `public final List<String> socketLabels = new ArrayList<>();` — заполняется в `IndexEntry.of(tpl)` (L76–93): уникальные метки коннекторов в порядке появления (`LinkedHashSet`), ≤ `MapTemplate.MAX_CONNECTORS`.
- `toTag`/`fromTag`: `SocketLabels` (ListTag строк) omit-when-empty; absent-safe → пусто (legacy = пусто, значит в GUI «метки не заданы»).

### 4.3 `S2COpenMapgenLibraryPacket`
Файл: `.../mapgen/network/S2COpenMapgenLibraryPacket.java` (L22–108).
- `LibraryEntry` (25–30): `+ List<String> socketLabels` (последним).
- `fromLibrary` (34–44): `List.copyOf(e.socketLabels)`.
- `encode/decode` (46–108): в конец записи `writeVarInt(size)` + `writeUtf(label, MAX_SOCKET_LABEL_LEN)`; decode — cap `≤ MapTemplate.MAX_CONNECTORS`.

---

## 5. Сеть

### 5.1 `S2COpenMapgenGenerationPacket` (+правила карты)
Файл: `.../mapgen/network/S2COpenMapgenGenerationPacket.java`.
- Record (L46–65): 20-й компонент `List<SocketRuleInfo> socketRules` **в конец** (после `zoneWeights`).
- Вложенный record: `SocketRuleInfo(String id, String source, String target, boolean deny, boolean crossZone, boolean allowVerticalPair, boolean directed, int priority, String sourceRole, String targetRole)` — `source/target` в канонической строке `SocketSelector.format()`.
- `fromServer` (L123–243): `project.socketRules().rules().stream().map(r -> new SocketRuleInfo(r.id(), r.source().format(), r.target().format(), ...)).toList()` + `wireBound(..., MapProject.MAX_SOCKET_RULES)`.
- `encode` (L254–364): в конец: `varInt(size)` + на правило: `writeUtf(id, 32)`, `writeUtf(source, SocketSelector.MAX_TEXT_LEN)`, `writeUtf(target, 256)`, `writeBoolean x4`, `writeVarInt(priority)`, `writeUtf(sourceRole,16)`, `writeUtf(targetRole,16)`.
- `decode` (L366+): `DecoderException` если `count<0 || count>SocketRuleSet.MAX_RULES`; для каждого — `SocketSelector.parse(...)` (null → `DecoderException`), роль — `TemplateRole.byName` (неизвестная → `UNKNOWN` → ошибка? принять `""`/известные; строгая проверка по `TemplateRole.values()`), приоритет — `readVarInt` с границей `[-1_000_000, 1_000_000]`.
- Константа `MAX_SOCKET_RULES = SocketRuleSet.MAX_RULES` рядом с `MAX_WARNINGS` (L114–120).
- Клиентский `MapgenGenerationScreen.applySnapshot` (L168+): сохранить в `List<SocketRuleInfo> socketRules` (копия).

### 5.2 Новый `C2SMapgenSocketRulePacket`
Файл: `.../mapgen/network/C2SMapgenSocketRulePacket.java` (зарегистрировать в `MapgenNetwork.register()` L59–92, `PLAY_TO_SERVER`).

```java
public record C2SMapgenSocketRulePacket(int action, String mapId, String ruleId,
                                        String source, String target,
                                        String sourceRole, String targetRole,
                                        int flags, int priority) {
    public static final int ACTION_UPSERT = 0;   // add/replace by ruleId (пустой → авто)
    public static final int ACTION_REMOVE = 1;
    public static final int ACTION_CLEAR  = 2;
    // flags bits: 0=deny, 1=crossZone, 2=allowVerticalPair, 3=directed
}
```
- Encode/decode: `writeByte(action)` (валидировать `0..2`), `mapId/id/source/target` — `writeUtf` с `MAX_ID_LEN`/`MAX_TEXT_LEN` (source/target: `SocketSelector.MAX_TEXT_LEN=256`), `role` — `16`, `flags` — `writeByte` (mask 0..15), `priority` — `writeInt` (граница `[-1_000_000, 1_000_000]` → `DecoderException`).
- `handle`: `context.enqueueWork` → `ServerPlayer` → `EditorPermissions.canUseEditor` → `MapgenNetwork.tryUse(player, "socketrule:"+action, 10)` → `MapgenSavedData.get(level)` → карта (`mapId` пустой = активная; несуществующая → failure) → `SocketSelector.parse(source/target)` (ошибка → failure с ключом) → `TemplateRole` только из известных (`""` или `byName` с проверкой `!=UNKNOWN`) → upsert/remove/clear с cap (`MAX_RULES` → failure) → `sendSuccess` → `MapgenNetwork.sendGeneration(player)` (reflect refreshed snapshot).
- Действия клиента: только `C2SMapgenGenerationPacket.ACTION_REFRESH`/новый пакет; координаты не передаются.

### 5.3 Версии протоколов
- `MapgenNetwork.PROTOCOL_VERSION` `"6"` → `"7"` (L36, комментарий обновить).
- `StructureNetwork.PROTOCOL_VERSION` `"2"` → `"3"` (L29).
- Остальные каналы не трогать.

---

## 6. Команды

### 6.1 `/fm anchor <pos> connector label <idx> <label>` (StructureCommands)
Файл: `src/main/java/com/physmod/structure/StructureCommands.java` (ветка `connector` L64–82).
- Добавить `.then(Commands.literal("label").then(Commands.argument("idx", IntegerArgumentType.integer(0)).then(Commands.argument("label", StringArgumentType.word()).executes(...))))`.
- `label` = `"-"` или пусто → очистить (`""`); иначе `TemplateConnector.cleanLabel` + валидация charset (непустой результат; иначе failure `bad_label`).
- Мутация: `connector idx` → `c.label = ...; be.setConnector(idx, c.sanitized())` (использовать существующий мутатор `updateConnector`, L1165+), `markChangedAndSync`.
- `executeConnectorAdd` (L141–172): опционально принять `-label=`? Достаточно отдельной команды; `connector add` оставить с пустой меткой (или добавить необязательный 6-й аргумент `label` **после** target — только если Q6 подтвердит; по умолчанию — нет, чтобы не ломать существующий синтаксис).
- `anchor info` (L258–266): добавить метку в строку `info.connector` (обновить значение ключа в обоих lang на `%s`-аргумент) или печатать отдельной строкой (рекомендуется добавить аргумент — ключ один).

### 6.2 `/fm mapgen rule ...` (MapgenCommands)
Файл: `src/main/java/com/physmod/mapgen/command/MapgenCommands.java` (дерево `build()` L206–465, `mapOverride` L468–473, `FLAG_SUGGEST` L491–504).
```
/fm mapgen rule list [map=<id>]
/fm mapgen rule add <id> <source> <target> [deny] [crosszone] [vertical] [directed] [priority=<n>] [srcrole=<role>] [dstrole=<role>] [map=<id>]
/fm mapgen rule remove <id> [map=<id>]
/fm mapgen rule clear [map=<id>]
/fm mapgen rule test <srcLabel> <dstLabel> [srcType=room_door] [dstType=room_door] [srcZone=] [dstZone=] [map=<id>]
```
- `<source>/<target>` — один токен `SocketSelector.parse` (`any`, `tag:a`, `label:a`, `type:room_door`, `zone:zone_a`, `any_except[tag:a,type:x]`).
- `add`: `MapgenCommands` парсит именованные флаги (по образцу `parseOpts` L517–563; неизвестный флаг → failure `bad_rule_opt`), строит `SocketRule` (id обязателен для add; дубль → `rule_exists`), `project.addOrUpdateRule`, `setDirty`. `TemplateRole` — только известные `serialName` (иначе failure).
- `list`: строки «id: source → target [ALLOW|DENY] crosszone=.. vertical=.. directed=.. prio=.. srcrole=.. dstrole=..».
- `test`: строит фиктивные `TemplateConnector` (`label/type/zone`, role из `byName`, direction = N/S без разницы для `compatible`) и печатает вердикт правил + legacy-вердикт (`rule engine: true/false; legacy: true/false`); полезно пользователю для проверки правил из командного блока.
- GUI-обёртки в стиле `run*ForGui` (см. 13.8): `runRuleUpsertForGui`, `runRuleRemoveForGui`, `runRuleClearForGui` для вызова из `C2SMapgenSocketRulePacket` (общий путь с командами: `EditorPermissions` + `MapgenNetwork.tryUse` уже во внешнем обработчике; внутри — только парсинг/мутация/сообщения).
- `FLAG_SUGGEST` (L491–504): добавить `priority=`, `srcrole=`, `dstrole=`, `deny`, `crosszone`, `vertical`, `directed`.

---

## 7. GUI и lang

### 7.1 `AnchorEditorScreen` (+`AnchorConnectorGizmoScreen`)
Файл: `src/main/java/com/physmod/structure/client/AnchorEditorScreen.java` (L270–333 — детальная панель; L959–969 — summary).
- Строка вторая детальной панели (после `y += 20` L291 — либо в той же строке, зажав `targetBox`):
  - `labelBox = makeEditBox(left + 212, y, 64, "", MAX_SOCKET_LABEL_LEN=32 /*или 16*/, "gui.frontmine.anchor.connector.label_hint", s -> { Connector c=selected(); if (c!=null){ c.label = s; rebuildConnectorList(); } })` — в **новой** строке под type/zone/target (проще и без перекрытий), `y += 20` перед `this.infoY = y;` (L332); проверить короткие панели (overflow L215–217 и hide-правило L343) — при нехватке места спрятать строку или уменьшить `connList` на 20px.
  - В `connectorSummary` (L959–969): вставить `label` между типом и зоной: `type [zone] label J → target`, при пустой — `-` (или не выводить).
  - `addConnector()` (L462): `label` по умолчанию `""`.
  - `rebuildConnectorList`/`selectConnector` — синхронизировать `labelBox.setValue(c.label)`.
- `AnchorConnectorGizmoScreen` (L211–216, L265): показать `label` в телеметрии (`?label=`); мутаций не добавлять.
- Пакеты: метка уже в `C2SAnchorEditPacket` через `toBuf/fromBuf` — правок нет.

### 7.2 `MapgenGenerationScreen` — вкладка/под-вью «Сокеты»
Файл: `src/main/java/com/physmod/structure/client/MapgenGenerationScreen.java` (вкладки L72–80, геометрия L283–323, рендер строк L1035–1117, действия L1485–1801).
- **Вариант A (рекомендуемый, если 9 вкладок читаются):** `TAB_SOCKETS = 8`, `TAB_COUNT = 9`; `tabW = (panelW-16)/9 ≈ 67px` при `panelW=620`; ярлык — короткий ключ `gui.frontmine.mapgengen.tab.sockets` («Сокеты»/«Sockets»), `plainSubstrByWidth(..., tabW-8)`.
- **Вариант B (fallback):** под-вью внутри `TAB_ZONES` по образцу `zoneAllowView/zoneWeightView` (`openSocketRules()/closeSocketRules()`, взаимоисключение в `openZoneAllow/openZoneWeight`).
- Содержимое вкладки:
  - Строки правил: `id: src → dst [A]` / `[D]` + бейджи `xz` `vt` `dir` `p<n>` `r:src>dst`; кнопка `×` (`CONFIRM_W=34`, armed 2-клик `pendingConfirm="sr:"+id`, сброс при refresh если правила нет — по образцу N-4).
  - Кнопка «+ правило» у строки списка: открывает `EditTarget`-подобную строку: два EditBox (`source`, `target`, по ~ `(panelW-100)/2`, подсказки-ключи), 4 toggle-кнопки (`D`, `XZ`, `VT`, `DIR`), кнопка `P+`/`P-` (шаг 1, диапазон ±999), `Save` → `C2SMapgenSocketRulePacket.ACTION_UPSERT`; `Cancel` закрывает.
  - `Clear all` — armed confirm (`pendingConfirm="sr:*"`).
- Отправка: `sendRule(action, mapId, ruleId, source, target, flags, priority, srcRole, dstRole)` → `MapgenNetwork.sendToServer(new C2SMapgenSocketRulePacket(...))`; после ответа сервера экран обновляется `S2COpenMapgenGenerationPacket` (как остальные действия).
- `applySnapshot`: `this.socketRules.clear(); this.socketRules.addAll(s.socketRules());`.

### 7.3 `MapgenLibraryScreen` — показ меток
Файл: `MapgenLibraryScreen.java` (строки списка) — в подписи/тултипе шаблона добавить `labels=[a,b]` при непустом `LibraryEntry.socketLabels` (без новых Editable-полей; метки ставятся на якоре до захвата в 13.9b; перенос-редактирование меток шаблона — вопрос Q10, отдельно в 13.9c).

### 7.4 Lang (en_us.json / ru_ru.json — CRLF, без BOM, одинаковый набор)
Новые ключи (ориентир; имена согласовать с существующими семействами):
- Anchor GUI: `gui.frontmine.anchor.connector.label_hint`, `...label_tooltip`, `...label_cycle.tooltip` (если нужна кнопка-цикл по меткам других коннекторов/шаблона — необязательно).
- Mapgen GUI: `gui.frontmine.mapgengen.tab.sockets`, `gui.frontmine.mapgengen.sockets.add`, `...empty`, `...save`, `...cancel`, `...clear`, `...clear.confirm`, `...remove.tooltip`, `...flags.deny/_crosszone/_vertical/_directed.tooltips`, `...priority.tooltip`, `...source.hint`, `...target.hint`, `...bad_rule`, `...too_many`.
- Library: `gui.frontmine.mapgenlib.labels.prefix` (или готовая строка `labels: %s`).
- Commands/anchor: `command.frontmine.anchor.connector_label_set`, `...bad_label`; `command.frontmine.mapgen.rule.*` (`list_header`, `list_line`, `added`, `removed`, `cleared`, `exists`, `not_found`, `bad_selector`, `bad_role`, `bad_opt`, `bad_priority`, `cap`, `test_result`, `map_not_found`).
- При изменении формата значений (`template.info_connector`, `anchor.info.connector`) — обновить **оба** файла и проверить арность.

---

## 8. Тесты (headless main-раннеры, стиль существующих)

### 8.1 Новый набор `src/test/java/com/physmod/mapgen/gen/MapgenSocketTest.java`
- `build.gradle`: JavaExec-задача `mapgenSocketTest` (mainClass `com.physmod.mapgen.gen.MapgenSocketTest`) + `check.dependsOn` (11-й набор; ориентир — L282–355).
- Кейсы (ориентир ≥ 150 проверок):
  - **S1 label round-trip:** `Connector` (`toTag/fromTag`, `toBuf/fromBuf` через `FriendlyByteBuf`, `sanitized`, `copy`, пустая метка не пишется в NBT), `TemplateConnector` (`toTag/fromTag`, 8-арг ctor = `""`, `fromAnchor` с rebase), `TemplateLibrary.IndexEntry` (omit-when-empty, absent-safe), `MapTemplate.toTag/fromTag`.
  - **S2 selector parse/format:** `any`, `tag:a`≡`label:a`, `type:room_door`, `zone:zone_a`, `any_except[tag:a,type:x,zone:z]`, ошибки (пустой `any_except[]`, `specific` пустой, >16, длинные строки, мусор), round-trip `format→parse`.
  - **S3 rule set:** add/upsert/remove/clear, дубли id, cap 128, `priority desc` + order tie, `directed` симметрия/одно направление, `validate()` сообщения, NBT omit-when-default, fromTag с битым правилом (пропуск).
  - **S4 engine truth table:** `EMPTY` == legacy `ConnectorMatcher.compatible/canDock` на переборе (типы 7 × зоны × направления × joint) — равенство по всем парам; далее набор правил × (ALLOW/DENY, crossZone, allowVerticalPair, роли, priority) — ожидаемые значения по `SOCKETS_TZ §6.1`.
  - **S5 пользовательские сценарии:** (a) «коридоры по A»: шаблоны corridor с label a на торцах; `pickTemplate/findPlacement` — коридор докится к коридору по A, но не по B/без метки (если не разрешено матрицей); (b) «вентшахты по B»: `SHAFT`-шаблон с label b (вертикальный тип) ↔ `ROOM` (label b и без); правило `source=tag:b, target=any, allowVerticalPair=true` → комнатный горизонтальный сокет и вертикальный b-сокет: `canDock` требует Y-ось направления → тест на `compatible`-уровне и на `canDock` с Y-направлениями; `room_door↔b-вертикаль` без `allowVerticalPair` — false; `vent↔vent` по b — true; (c) `ANY_EXCEPT` запрет: `source=any, target=any_except[tag:a,tag:b], deny` → пары вне a/b запрещены, a/b по legacy.
  - **S6 planner integration:** маленькая библиотека на `TemplateLibrary` (как в `MapgenLayoutTest` fixtures) + `MapProject` с правилами vs без: план связен, правило расширило стыковку (число узлов/рёбер больше), `EMPTY` — план == без project (хеш/структура). Проверить, что правила доходят до `candidateWeight`, `findPlacement`, `connectLandmarks`, `findLoopPair`, `corridorBridges`, `placeStraightCorridor` (логи через счётчики/диагностику).
  - **S7 legacy byte-identity:** `G1`/`L1`-подобные сценарии с пустыми метками и без правил — SHA-256 совпадают с `afad8177…/3dd2ae18…/e56f96a7…`; `connectorSignature` без меток не изменился; `MapTemplate.toTag` без меток байт-в-байт.
  - **S8 persistence:** `MapProject.toTag/fromTag` без правил не содержит `SocketRules` (сравнение тега), с правилами — round-trip; cap/битые; `Label` отсутствует у пустых коннекторов.
  - **S9 wire (13.9b):** round-trip `S2COpenMapgenGenerationPacket` с `socketRules` (0/1/128, >128 → `wireBound` до 128), `decode` reject >128/битый selector/битая роль/приоритет вне границ; `C2SMapgenSocketRulePacket` round-trip + reject action/flags/priority; `LibraryEntry.socketLabels` round-trip/cap; `Connector.toBuf/fromBuf` с меткой (проверить оба пакета якоря).
  - **S10 (`MapgenGenerationTest` G10-расширение или S9):** ассертить новые константы действий/границы; сохранить G1 хеши (не трогать строки L94–96/их сценарии).
- Регистрация: `build.gradle` — 11-й JavaExec; `check.dependsOn` обновить; (не забыть, что `resumeTest` — отдельная задача, не в `check`).

### 8.2 Регрессии
- Все 10 существующих наборов — PASS без правки ожидаемых чисел (при правках `template info`/`anchor info` — обновить только тесты, если они проверяют точный текст/арности).
- Lang parity (1500+N / 1500+N, CRLF, без BOM) — скрипт-сканер + `forge-reviewer`.
- `forge-reviewer` — отдельный аудит диффа (Creative-гейты, cooldown, decode-границы, отсутствие клиентских импортов в общих классах, отсутствие регрессии RNG/legacy).

---

## 9. Порядок реализации (шаги/PR)

**13.9a (backend, без wire-изменений, тестируется headless):**
1. `TemplateConnector.label` + `cleanLabel` + 8-арг ctor; `Connector.label` (copy/sanitized/toTag/fromTag); `fromAnchor`.
2. `SocketSelector`, `SocketRule`, `SocketRuleSet` (+parse/format/toTag/fromTag/validate).
3. `SocketRuleEngine` + `ConnectorMatcher` перегрузки-делегаты.
4. `MapPlanner` проводка (все точки из §3.3, включая проброс `sourceRole` в `pickTemplate/candidateWeight/pickVariant`).
5. `MapProject.socketRules` (+toTag/fromTag/caps/dirty).
6. `MapgenSocketTest` (S1–S8) + `build.gradle`; прогон 11 наборов; G1/L1 без изменений.
7. `forge-reviewer` по диффу 13.9a.

**13.9b (wire + команды + GUI + lang):**
8. `Connector.toBuf/fromBuf` (+`StructureNetwork` 3) — проверить оба anchor-пакета round-trip.
9. `S2COpenMapgenGenerationPacket` + `socketRules`/`SocketRuleInfo` (+`wireBound`/decode), `S2COpenMapgenLibraryPacket` + `socketLabels`, `MapgenNetwork` `"7"`, новый `C2SMapgenSocketRulePacket` (+регистрация, handler, cooldown).
10. `MapgenCommands` `/fm mapgen rule ...` (+`runRule*ForGui`), `StructureCommands` `connector label`; `template info`/`anchor info` с метками (lang арность).
11. GUI: `AnchorEditorScreen.labelBox` + summary; `MapgenGenerationScreen` вкладка/под-вью «Сокеты» (+armed confirm, форма правила); `MapgenLibraryScreen` метки.
12. Lang ключи в en_us/ru_ru (CRLF/no-BOM/parity).
13. Тесты S9–S10 (+обновить `build.gradle` при необходимости), полный `gradlew build resumeTest`, jar, `forge-reviewer` CLEAN.
14. После закрытия аудита: `gradle.properties` `0.1.58`, `VERSIONING.md` (строка 0.1.58), `PHASE_STATE.md` (строка 13.9 → COMPLETED, 13 → COMPLETED 13.1–13.9), `TZ.md §9` (13.9 строка), `ROADMAP.md` статус; коммит+пуш в `origin/main`.

**13.9c (опционально):** `encodeDiagnostics` причина `rules`, автодополнение selector-полей в GUI/командах, шаблоны правил (presets), редактирование меток уже захваченных шаблонов в библиотеке (потребует C2S-library action + изменение захвата/шаблона).

---

## 10. Чек-лист файлов (что будет затронуто)

| Файл | 13.9a | 13.9b |
|---|---|---|
| `mapgen/model/TemplateConnector.java` | +label, cleanLabel, 8-арг ctor, toTag/fromTag/fromAnchor | — |
| `mapgen/model/SocketSelector.java` (new) | весь | — |
| `mapgen/model/SocketRule.java` (new) | весь | — |
| `mapgen/model/SocketRuleSet.java` (new) | весь | — |
| `mapgen/gen/SocketRuleEngine.java` (new) | весь | — |
| `mapgen/gen/ConnectorMatcher.java` | +перегрузки | — |
| `mapgen/gen/MapPlanner.java` | проводка + signature | — |
| `mapgen/data/MapProject.java` | правила + NBT | — |
| `mapgen/data/TemplateLibrary.java` | — | `IndexEntry.socketLabels` |
| `structure/StructureAnchorBlockEntity.java` | Connector.label | toBuf/fromBuf (или сразу в a при готовности wire; см. шаг 8) |
| `structure/network/StructureNetwork.java` | — | `"3"` |
| `mapgen/network/MapgenNetwork.java` | — | `"7"`, регистрация `C2SMapgenSocketRulePacket` |
| `mapgen/network/S2COpenMapgenGenerationPacket.java` | — | +`socketRules`/`SocketRuleInfo` |
| `mapgen/network/S2COpenMapgenLibraryPacket.java` | — | +`socketLabels` |
| `mapgen/network/C2SMapgenSocketRulePacket.java` (new) | — | весь |
| `mapgen/command/MapgenCommands.java` | — | `rule ...` + `runRule*ForGui` |
| `structure/StructureCommands.java` | — | `connector label`, info |
| `structure/client/AnchorEditorScreen.java` | — | labelBox/summary |
| `structure/client/AnchorConnectorGizmoScreen.java` | — | метка в телеметрии |
| `structure/client/MapgenGenerationScreen.java` | — | вкладка/под-вью «Сокеты» |
| `structure/client/MapgenLibraryScreen.java` | — | показ меток |
| `assets/frontmine/lang/en_us.json`, `ru_ru.json` | — | ключи |
| `src/test/.../MapgenSocketTest.java` (new) | S1–S8 | S9–S10 |
| `build.gradle` | +`mapgenSocketTest`, `check.dependsOn` | — |
| `gradle.properties`, `docs/VERSIONING.md`, `docs/PHASE_STATE.md` | — | после аудита: 0.1.58, 13.9 |
| `docs/mapgen/SOCKETS_TZ.md`, `SOCKETS_SKELETON.md` | синхронизация по факту | синхронизация по факту |

---

## 11. Контрольные точки ворот (gate)

- **13.9a:** 11 наборов PASS (10 существующих + `MapgenSocketTest`), G1/L1 pinned hashes неизменны, `docs/mapgen/SOCKETS_TZ.md` актуализирован при отклонениях, `forge-reviewer` CLEAN по диффу, jar не обязателен (но `build` зелёный).
- **13.9b:** 11 наборов PASS (S9–S10), lang parity, wire round-trip с метками/правилами, оба протокола 7/3, `forge-reviewer` CLEAN, `build resumeTest` зелёный, jar `frontmine-forge-1.20.1-0.1.58.jar`.
- **После 13.9b:** запись 0.1.58 в `VERSIONING.md`, 13.9 в `PHASE_STATE.md`, коммит и push в `https://github.com/ILyANikt/PhysMod` (`origin/main`), живой smoke-чек-лист пользователю: (1) редактор якоря — задать метку A/B, сохранить, переоткрыть; (2) захват шаблона — метка в библиотеке/`template info`; (3) `/fm mapgen rule add ...` + `rule test`; (4) генератор — вкладка «Сокеты»: добавить/удалить правило, regen и убедиться, что коридоры по A / вентшахты по B стыкуются по правилам, а без правил — как раньше.

> **Следующий шаг:** получить ревью `SOCKETS_TZ.md` + ответы на Q1–Q10 → зафиксировать принятые решения в §0 этого скелета → реализовать 13.9a.
