# Механика PUNCH (толчок кулаком по физ. объекту) — спецификация и маппинг на VS2

> Статус: реализовано (Фаза 1) + багфиксы P4/P5 (раунд 2) + P6 sneak-gate (раунд 3) + ретро-фикс осей на 2.3 (2026-12-02, torque на повёрнутом корабле). Исследование по Sable punch-flow + issues.
> Движок оригинала: Sable / Rapier3D. Импульсы — **N·s** (javadoc Sable ошибочно пишет «[N]»; JNI вызывает `apply_impulse`).
> Лицензия Sable: Polyform Shield 1.0.0 (non-compete) — переизобретаем концепции, не копируем код.

## Поток удара в оригинале (проверено в Sable `main`)
1. **Клиент:** `MultiPlayerGameModeMixin.startDestroyBlock` → `ClientSubLevelPunchHelper.clientTryPunch(BlockHitResult, level, ...)`. `getBlockPos()` — **plot-local BlockPos** (блоки физически живут в plot-чанках), `Direction` — из ванильного hit result.
2. **Пакет:** `ServerboundPunchSubLevelPacket(BlockPos punchedBlock, Vector3dc localPosition /*hit относительно COM цели, глобальные оси*/, Vector3dc direction)`.
3. **Сервер (`handle`):**
   - Гейты: игрок `onGround || inWater || flying || onClimbable`; **запрет бить по sub-level, на котором сам стоишь**; кулдаун `physicsSystem.tryPunch(uuid, ticks)` + item cooldown.
   - `localHit = target.logicalPose().transformPositionInverse(localPosition + target.logicalPose().position())`.
   - `globalDir = standing != null ? standing.logicalPose().transformNormal(direction) : direction`; `localDir = target.logicalPose().transformNormalInverse(globalDir)`.
   - Если `globalDir.y < 0` → `globalDir.y *= SUB_LEVEL_PUNCH_DOWNWARD_STRENGTH_MULTIPLIER`.
   - **Эффективная масса в точке вдоль направления:** `effectiveMass = 1 / massData.getInverseNormalMass(localHit, localDir)`.
   - `strength = punchCurve(effectiveMass) * PUNCH_STRENGTH_attribute * config_multiplier`.
   - `pipeline.applyImpulse(target, localHit, localDir * strength)`.
   - **3-й закон Ньютона:** если стоишь на другом sub-level — противоположный импульс туда, `strength = min(curve(target), curve(standing))`.

### Ключевые формулы
- `getInverseNormalMass(pos, dir)`: `r = pos − COM; c = r × normalize(dir); return c·(I⁻¹·c) + 1/m`. → эффективная масса учитывает и линейную, и угловую инерцию (удар по краю «тяжелее» из-за torque).
- `punchCurve` (Eriksonn): кусочный полином ниже массы 1 (impulse→1.75 скорости при нулевой массе), степенной спад выше. Лёгкая конструкция (1–5 блоков) отлетает и закручивается; тяжёлый корабль (тысячи единиц) — микросмещение (`Δv = J/m`).
- Torque: `τ = (pos − COM) × F` (считается в Java в local space); Rapier internally `Δω = I⁻¹·τ`.

## Wake / sleep семантика (критично)
- Тело создаётся dynamic, **CCD enabled**, activation thresholds 0.15, gyroscopic forces on.
- `apply_impulse(force, wake_up)`: **если `wake_up==0 && rb.is_sleeping()` → импульс ПОЛНОСТЬЮ отбрасывается.** Удар по спящему телу обязан `wakeUp=true`.
- `ForceTotal.applyForces`: `wakeUp = |F−lastF|²>1e-5 || |τ−lastτ|²>1e-5` (не будить спящие для неизменившихся сил).
- `pipeline.wakeUp`: если `IN_PHYSICS_STEP` → в `queuedWakeUps` (flush после `Rapier3D.step`); иначе немедленно.
- Постановка/разрушение блока рядом будит спящий ship (`handleBlockChange → wakeUpObjectsAt`, AABB+0.1).

## Маппинг Sable → VS2 (1.20.1 Forge)
| Sable | VS2 2.4.x | VS2 2.3.x |
|---|---|---|
| `applyImpulseAtPoint(localPos, localImpulse)` | `GTPA.applyWorldForceToModelPos(shipId, J*60, posInShipyard)` или `PhysShip.applyWorldForceToModelPos` в physTick; импульс N·s → сила на 1 тик ×60 Hz | шесть legacy `PhysShip`-методов (`applyInvariantForceToPos`/`applyRotDependentForceToPos`) внутри `ShipForcesInducer.applyForces` (GTPA в 2.3 отсутствует) |
| `getInverseNormalMass` + `punchCurve` | наша математика: `ship.getInertiaData().getMass()`, тензор инерции; effective mass по формуле; clamp через `PhysModServerConfig` | то же (масса/инерция из `ServerShip.getInertiaData()`) |
| `wakeUp=true` | VS2 сам будит при приложении силы; проверить sleeping-поведение 2.3/2.4 | то же |
| plot-local hit → world | `VsBridge.toWorldPosition(ship, shipPos)` / `toShipPosition`; raycast в shipyard | `VSGameUtilsKt.toWorldCoordinates` |
| 3-й закон (отдача на стоящий ship) | противоположный импульс через GTPA на ship под игроком | то же |

### Перехват ЛКМ на Forge 1.20.1 (без Sable-миксинов)
- Ванильный `PlayerInteractEvent.LeftClickBlock` / `AttackEntityEvent` + серверный `ServerboundPlayerActionPacket(START_DESTROY_BLOCK)`. VS2 сам проецирует луч в shipyard (миксины VS2 на `Level.clip`/`GameRenderer.pick`), поэтому `BlockHitResult.getBlockPos()` может быть **shipyard-координатой**.
- Проверка: `VSGameUtilsKt.isBlockInShipyard(level, pos)` → если да, это физ. объект; общий compat-lookup `getShipObjectManagingPos` (работает в 2.3 и 2.4) → ship.
- **Кулдаун:** `player.getAttackStrengthScale(0.5F)` или мин. интервал 4–5 тиков (не спамить при зажатом ЛКМ).
- **Пустая рука / инструмент (решено: только пустая рука):** толчок только пустой рукой (`getMainHandItem().isEmpty()`); инструменты ломают блок как обычно.
- **ТОЛЬКО В ПРИСЯДЕ (P6, раунд 3):** импульс применяется только при `player.isShiftKeyDown()` (shift+ЛКМ). Обычный ЛКМ без shift — чистое ванильное ломание, сущность/корабль НЕ двигаются.
- **Не отменять разрушение полностью:** одиночный shift-клик = толчок; длинное зажатие = ванильное ломание (иначе нельзя разобрать конструкцию).
- Направление: нормализованный `player.getLookAngle()` либо `−worldFaceNormal`, либо смесь (80% look + 20% нормаль). Модификаторы: спринт ×1.5–2.0, `MobEffects.DAMAGE_BOOST`, attackStrengthScale.
- Фидбек: `SoundEvents.PLAYER_ATTACK_STRONG` / звук материала; опц. микро-отдача игроку если масса конструкции ≫ массы игрока.

### Архитектура пакетов (предложение)
`com.physmod.physics.punch`: `PunchHandler` (серверный, кулдаун per-player), `PunchMath` (effectiveMass, punchCurve, torque), `PunchConfig`;
`com.physmod.event`: подписка на `LeftClickBlock`/`PlayerInteractEvent` + валидация shipyard;
`com.physmod.network`: при необходимости `C2SPunchPacket` (если ванильного события недостаточно для передачи world hit point).

## Потокобезопасность / синхронизация
- Все импульсы — строго серверный физ. тик; не вызывать модификацию физ. состояния из клиентского render/async потоков.
- VS2 сам синхронизирует позы/кватернионы отслеживающим клиентам после шага.
- Уроки из Sable deadlock-fix: **не вызывать движок изнутри его собственных step-callback** (очередь на block-change/rebuild); guard каждого обращения к телу (`isValid`); zero-solid-mass структуры — first-class случай.

## Уроки issues
- **#902** (wind charge): в Sable `ExplosionMixin` — константный импульс `5.0` на блок **без distance falloff** → net force/torque зависит от асимметрии числа блоков вокруг взрыва. Урок: distance falloff на блок, либо агрегировать в один импульс в центроид взрыва.
- **#1495** (continuous force vs impulse, OPEN): интегрированный `J=F·dt` одним импульсом за substep даёт паразитный дрейф при контакте; распределение `J/15` по 15 solves или native `add_force` чинит. Урок для VS2: различать мгновенный Δmomentum (удары/взрывы) и step-integrated силу (подвеска/тяга); timing импульса относительно contact solving важен.
- **#1674** (pose-stack NPE на async chunk-mesh worker): не давать async-воркерам читать mutable render-pose; stable snapshot (logical pose) / thread-local; push/pop с try/finally; `projectOutOfSubLevel` терпит null/empty supplier.
- **#1176** (Carpet noclip): наследование скорости sub-level аддитивно — явно очищать при смене состояния (полёт/noclip).

## Решения (зафиксированы)
- Толчок **только пустой рукой И только в присяде (shift+ЛКМ, P6 раунд 3)**; инструменты и обычный ЛКМ ломают блок как обычно, без импульса.
- ~~**С отдачей и 3-м законом**~~ → **ОТДАЧА НА ИГРОКА УБРАНА ПОЛНОСТЬЮ (P4, 2026-11-30)**: путь микро-отдачи и конфиг-ключ `recoilEnabled` удалены из кода (старый config-файл со значением true больше не может включить кик игрока). Обратный импульс на корабль под игроком масштабируется `thirdLawFactor` (default **0.0** = полностью убран; range 0..1, 1.0 = оригинальное поведение). См. раздел «Багфиксы» ниже.
- Кривая — **Eriksonn punchCurve** (точная формула ниже); дефолт множителя силы — **FrontMine 20** (P5: 2.1 → 6.3 → 20, «×3 всё ещё слабо»), остальные дефолты Sable.

## Багфиксы по запросу пользователя (2026-11-30)
> Источник: баг-репорт пользователя FrontMine. Правки точечные, только PUNCH (Handle/Rope/compat-ядро не тронуты).

### Баг 1 (P5) — удар кулаком слишком слабый → сила ×3, затем ×~9.5
- Раунд 1: `punch.strengthMultiplier` default **2.1 → 6.3** (ровно ×3).
- Раунд 2 (P5, пользователь: «×3=6.3 всё ещё слабо»): default **6.3 → 20** (configurable, range 0..100).
- Масштабирование проверено по коду: `PunchMath.computeStrength = punchCurve(effectiveMass) * strengthMultiplier * attributeStrength`, импульс `J = worldDir * strength` → линейный рост.
- Эффект при множителе 20 (attribute 1.0): блок 1 kg (удар близко к ЦМ, curve(1)=1) → J=20 N·s → **Δv ≈ 20 блоков/с**; конструкция 5 kg → curve(5)≈3.22 → J≈64 N·s → Δv точки ≈ 13 блоков/с; сверхлёгкие цели ограничены кривой сверху (`curve(x)→1.75·x` при x→0) → **Δv ≤ 1.75·20 = 35 блоков/с**. Лёгкие блоки заметно отлетают.
- Clamp НЕ обрезает: `VsBridge.applyWorldImpulseToModelPos` конвертирует J (N·s) → сила ×60 и клампит `physics.maxForceNewtons` (default 1e8 N). Обрезка только при J > ~1.67e6 N·s (нереалистично; даже attribute 100 даёт J ≤ 3500 N·s → 210 kN ≪ 1e8).

### Баг 2 (P4) — обратное воздействие (отдача) от удара по физ. объекту → УБРАНО ПОЛНОСТЬЮ
- Раунд 1: `punch.recoilEnabled` default true → false; новый конфиг `punch.thirdLawFactor` default 0.0 (range 0..1) — множитель обратного импульса на корабль под игроком; при 0 весь расчёт стоящего корабля пропускается (early-out).
- **Корневая причина раунда 2 (P4, «отдача всё ещё чувствуется несмотря на thirdLawFactor=0/recoilEnabled=false»):** код гейтил корректно, но **Forge НЕ обновляет уже записанные ключи в существующем config-файле при смене дефолта спеки**. Файл пользователя, созданный когда дефолт был `recoilEnabled=true`, хранил старое значение → микро-отдача (кик скорости ≤0.05 бл/тик при effMass ≥ 10 kg + `hurtMarked`) продолжала работать на его сервере. `thirdLawFactor` — новый ключ, поэтому в существующий файл он дописывается с дефолтом 0.0 (реакция на корабль под игроком была выключена).
- **Фикс раунда 2:** путь микро-отдачи на игрока **УДАЛЁН из кода целиком** (вместе с константами `RECOIL_MASS_THRESHOLD`/`MAX_PLAYER_RECOIL_SPEED` и конфиг-ключом `punch.recoilEnabled`). Удар кулаком **НИКОГДА не меняет скорость игрока**; устаревший ключ `recoilEnabled=true` в старом файле теперь игнорируется Forge и ничего не включает. Проверено: единственные пути воздействия на игрока в моде — этот удалённый кик и mode-1 steering ручек (к удару не относится); ванильного knockback от LeftClickBlock нет; миксинов у мода нет; `EntityPushHandler` (PUSHING) импульсует только корабли, игрока не замедляет и не толкает.
- **3-й закон Ньютона** (обратный импульс на корабль под игроком) остаётся опциональным: `punch.thirdLawFactor` default **0.0** = полностью выключен (early-out до resolveStandingShip), 1.0 = оригинальная полная реакция `min(curve(target), curve(standing)) * multiplier * attribute * factor`.
- Итог по умолчанию: удар по физ. объекту **никак не воздействует на игрока**; корабль под ним — только если явно включить thirdLawFactor > 0.

### Аудит раунда 2 — W1/W2: punch.* перенесён в SERVER-конфиг (2026-11-30)
- **W1 (конфиг):** все gameplay-ключи, включая `[punch]` (cooldownTicks, strengthMultiplier, downwardMultiplier, baseStrength, thirdLawFactor), перенесены из `PhysModCommonConfig` (COMMON — грузится на обеих сторонах, но НЕ синкается) в `PhysModServerConfig` (`ModConfig.Type.SERVER`, `<world>/serverconfig/frontmine-server.toml`). PUNCH сервер-авторитетен (импульс считает только сервер), но SERVER-конфиг даёт per-world тюнинг и runtime-применение без рестарта. Логика удара НЕ менялась.
- **Runtime-editable:** правка файла на сервере → Forge FileWatcher → `ModConfigEvent.Reloading` → bake volatile → применяется СРАЗУ; подключённым клиентам файл дополнительно рассылается (`S2CServerConfigSyncPacket`; Forge сам синкает SERVER-конфиги только при login). Механика синка/re-sync подробно описана в docs/mechanics/HANDLE.md «Аудит раунда 2 — W1/W2 (конфиг)».
- **W2 деплой-инструкция:** Forge НЕ обновляет уже записанные ключи в существующем `frontmine-common.toml` — старый файл пользователя хранит `strengthMultiplier=6.3` (или 2.1). После переноса ключей это больше не влияет на gameplay: значения читаются ТОЛЬКО из `frontmine-server.toml`, который создаётся заново с дефолтом **20**. Действия при деплое:
  1. Обновить мод на сервере И клиентах (протокол/конфиг должны совпадать).
  2. При первом входе в мир сервер создаст `<world>/serverconfig/frontmine-server.toml` с новыми дефолтами (punch.strengthMultiplier=**20**; handle.maxForce=**7000** [раунд 3: было 20000], stiffness=**1000**, damping=**50**). ⚠️ Forge НЕ перезаписывает уже записанные ключи: в СУЩЕСТВУЮЩЕМ файле мира `handle.maxForce=20000` останется — для нового дефолта удалить ключ/файл или выставить 7000 вручную (runtime-правка применяется сразу).
  3. Старые секции `[punch]`/`[handle]` (а также `[physics]/[rope]/[push]/[ambientPlay]`) в `frontmine-common.toml` на ОБЕИХ сторонах (сервер + клиент) больше не читаются — удалить их для чистоты (необязательно: они инертны, Forge их игнорирует).
  4. Дальнейший тюнинг — правкой `frontmine-server.toml` в рантайме (применяется сразу + синкается клиентам).
  - Ключ `recoilEnabled` удалён из кода (P4) и инертен в любом файле.

### Багфикс раунда 3 — P6: удар толкал блок при ОБЫЧном ЛКМ (ломание) → импульс ТОЛЬКО в присяде (2026-12-01)
- **Симптом:** любое ломание блока пустой рукой (обычный ЛКМ без shift) применяло импульс толчка к физ. объекту/кораблю — конструкции «убегали» при разборке.
- **Фикс:** в `PunchHandler.tryPunch` добавлен ранний гейт `if (!player.isShiftKeyDown()) return;` (сразу после spectator-гейта, до остальных проверок). Импульс теперь применяется ТОЛЬКО при shift+ЛКМ. Событие `LeftClickBlock` по-прежнему НЕ cancel'ится: без shift обработчик — no-op, клик остаётся чистым ванильным ломанием; с shift — толчок + ванильный прогресс ломания (как раньше).
- **Сила НЕ менялась:** `punch.strengthMultiplier` остаётся **20** (P5), кривая Eriksonn, downwardMultiplier 0.175, кулдаун 3 тика, thirdLawFactor 0 — всё без изменений. Гейт только на применение импульса; клиентских изменений не требуется (PUNCH сервер-авторитетен).
- Гейты теперь: **sneak** → пустая рука → нет active HANDLE hold / release-grace → stance (onGround ∥ inWater ∥ flying ∥ onClimbable) → кулдаун → shipyard-цель → не свой корабль.

### Ретро-фикс осей на VS 2.3 (2026-12-02, axis-фиксер)
> Источник: жалоба раунда 6 «PUNCH игнорирует оси повёрнутого/перевёрнутого корабля». Диагноз ДОКАЗАН (байткод 2.3/2.4 core impl + дизasm натива KrunchJni64 + official sources). Правки только `PhysObjectCore.applyCommand` (WORLD_FORCE) + `VsCompat23.applyWorldForceAtGrab` + javadoc/docs; RopeManager/config/Ambient/VsCompat24/SPI-сигнатуры НЕ тронуты; статусы фаз не менялись.

- **Ложная посылка раунда 4 опровергнута:** `PhysShip.applyInvariantForceToPos(f, pos)` — **pos = BODY-оси на ОБЕИХ версиях** (не «2.3 world / 2.4 body»). Натив САМ вращает body-offset кватернионом тела и считает `torque = rot(pos) × force` (force = WORLD). KDoc «in world coordinates» принадлежал `applyRotDependentForceToPos` (у `applyInvariantForceToPos` KDoc в 2.3 api НЕТ — сверено по sources jar); раунд-4 explorer приписал его не тому методу.
- **Корень бага:** W1-конверсия `offset = shipToWorld·modelPos − positionInWorld` передавала WORLD-плечо → натив вращал его ещё раз → эффективная точка `COM + R·r_world` → неверный момент на повёрнутом/перевёрнутом корабле («игнорирует оси»). На неповёрнутом корабле (R≈I) ошибка незаметна — поэтому баг прятался.
- **Фикс:** `PhysObjectCore.applyCommand` WORLD_FORCE теперь считает `offset = modelPos − transform.getPositionInShip()` (BODY, та же конвенция, что у MODEL_FORCE); force остаётся WORLD. Очередь кормится только VsCompat23 (на 2.4 GTPA, очередь пуста) → 2.4 не затронут.
- **Ретро-починено на 2.3 (без правок в самих механиках):** torque PUNCH (`PunchHandler` → `applyWorldImpulseToModelPos`, включая thirdLaw-реакцию), PUSH (`EntityPushHandler` → тот же путь), любые rope-constraint-импульсы через `applyWorldForceToModelPosCapped` (W2-путь; после раунда 6 верёвка на 2.3 идёт через PD-пружины → `applyWorldForceAtGrab`, тоже починен). Эффективная масса удара (`getInverseNormalMass`) считалась в body-осях корректно и НЕ менялась — расходилась только ПРИКЛАДНАЯ точка/момент.
- **Scale≠1:** натив вращает pos, но не масштабирует — плечо в model-единицах; теперь идентично 2.4 (тот же нативный контракт). Смоук на масштабированном корабле — за пользователем.
- Детали: `docs/VS2_23_COMPAT.md` (дополнения Фазы 0, axis-фикс) + `docs/PHASE_STATE.md` журнал.

### Scope-cuts Фазы 1 (осознанные, задокументированы по аудиту)
- Удар по **земле** стоя на корабле (реакция своему ship, `dir.negate()`) — НЕ реализован (вне скоупа Фазы 1); ship→ship реакция реализована.
- Кулдаун — фиксированный config (3 тика), без двухуровневого атрибут+item cooldown оригинала (атрибут PUNCH_COOLDOWN не вводился).
- Порог детерминанта тензора `1e-12` абсолютный (scale-зависимый) — graceful fallback на `1/m` для сверхлёгких конструкций.
- W1 аудита (frame offset WORLD_FORCE на 2.3) — ИСПРАВЛЕН (конверсия model→world до вычитания ЦМ); S2 (reach от глаз) — ИСПРАВЛЕН. ⚠️ **W1-конверсия впоследствии опровергнута axis-фиксом 2026-12-02** (посылка «2.3 pos=WORLD» была ложной; drain теперь считает BODY-offset `modelPos − positionInShip`, см. «Ретро-фикс осей» ниже).

## Точные параметры (verified по source Sable main)
### punchCurve (Eriksonn, `ServerboundPunchSubLevelPacket.punchCurve`, Desmos ziovwc5a2v)
Константы: `S=2, E=0.5, k=0.8, p=1.75`; `u = x - 1`; `g = k/(S*E) = 0.8`. C¹-непрерывна в x=1 (значение 1, наклон 0.8).
```java
double punchCurve(double x) {
    double u = x - 1;
    if (x < 1) {
        return (((0.55 * u - 0.2) * u + 1) * x);   // ((p+k-2)u + k-1)u + 1) · x
    } else {
        return 2 * (Math.sqrt(u + 1.5625) - 1.25) + 1; // S·(pow(u+pow(g,1/(E-1)),E) - pow(g,E/(E-1))) + 1
    }
}
```
### Расчёт силы удара
- `mass = 1.0 / getInverseNormalMass(localPos, localDir)`; `getInverseNormalMass`: `c=(pos−COM)×normalize(dir); return c·(I⁻¹·c) + 1/m`.
- `strengthScalar = punchCurve(mass) * SUB_LEVEL_PUNCH_STRENGTH_MULTIPLIER`.
- Итоговый импульс: `applyImpulse(target, localPos, localDir * (attributeStrength * strengthScalar))`.
- Если `globalDir.y < 0`: `dir.y *= downwardMultiplier` (только Y).
- 3-й закон: стоя на другом ship → `scalar = min(punchedScale, standingScale)` + обратный импульс своему ship в позиции игрока; удар по земле стоя на ship → толкает свой ship (`dir.negate()`).

### Константы (SableConfig / SableAttributes)
| Параметр | Значение |
|---|---|
| PUNCH_STRENGTH attribute (`player.sub_level_punch_strength`) | default **1.0**, range [−100,100], syncable |
| PUNCH_COOLDOWN attribute | default **0.0** сек, range [0,10]; ticks = ceil(value·20) |
| sub_level_punch_strength_multiplier | **2.1** (Sable); **FrontMine default 20** (P5: 2.1→6.3→20, 2026-11-30) |
| sub_level_punch_downward_strength_multiplier | **0.175** |
| sub_level_punch_cooldown_ticks | **3** |
| tryPunch | newCooldown = max(config ticks, cooldownAttempt); отказ если cooldown>0; декремент каждый тик |
| item cooldown | addCooldown(mainHandItem, ceil(attr·20)) — при attr=0 нет |
| server gates | onGround ∥ inWater ∥ flying ∥ onClimbable; standing==target → skip |

> Порт на Forge 1.20.1: атрибуты через `DefaultAttributes.getSupplier(PLAYER)` + мутация supplier.instances; кулдаун двухуровневый (server map + vanilla item cooldowns). Единицы массы Sable — «kpg»; импульс в локальных координатах ship → конвертировать через compat-слой.

## Источники
- Sable: `api/physics/handle/RigidBodyHandle.java`, `api/physics/force/ForceTotal.java`, `api/physics/mass/{MassTracker,MassData}.java` (`getInverseNormalMass`), `network/packets/tcp/ServerboundPunchSubLevelPacket.java`, `command/SablePhysicsCommands.java`, `sable_rapier/.../RapierPhysicsPipeline.java`, `rust/.../lib.rs` (`applyForce`/sleep), `mixin/clip_overwrite/GameRendererMixin.java`, `ActiveSableCompanion.java` (`projectOutOfSubLevel`; **`projectIntoSubLevel` не существует** — использовать `transformPositionInverse`).
- Issues: https://github.com/ryanhcode/sable/issues/902 , /1495 , /1674 , /1176 ; deadlock-fix: https://github.com/AleKsanDerXs/sable-rapier-deadlock-fix
