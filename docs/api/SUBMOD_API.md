# FrontMine Submod Java API & Automation Guide (Forge 1.20.1)

FrontMine exposes two dedicated-server-safe public API classes in `com.physmod.api` so companion mods, datapacks, and server scripts can trigger per-player PostFX shaders/presets and dynamic player flashlights with zero client-only imports.

## Safety Rules

- **Server thread only:** Call all `FrontMinePostFxApi` and `FrontMineLightsApi` methods on the logical server (`!level.isClientSide` with a `ServerPlayer`).
- **Dedicated-server safe:** Neither API class references any client classes. Safe to call directly from common `Item`, `MobEffect`, `Block`, or Forge event handlers.
- **Per-player isolation:** PostFX layers pushed through `FrontMinePostFxApi` are sent exclusively to the target `ServerPlayer`.

---

## 1. `FrontMinePostFxApi` (`com.physmod.api.FrontMinePostFxApi`)

| Method | Description |
| --- | --- |
| `applyPreset(player, layerId, presetId, durationTicks, fadeInTicks, fadeOutTicks, strength)` | Applies a built-in or custom preset (`durationTicks < 0` = indefinite). Returns `boolean`. |
| `applyPreset(player, layerId, presetId, durationTicks, fadeInTicks, fadeOutTicks, strength, blendOverride, layerOverride, priority)` | Same as above with optional `PostFxBlendMode`, `PostFxRenderLayer`, and stacking `priority`. |
| `applyCustomPreset(player, layerId, preset, durationTicks, fadeInTicks, fadeOutTicks, strength, priority)` | Applies a programmatically built `PostFxPreset.builder(...)` inline without saving to the global library. |
| `applyTint(player, layerId, rgb, opacity, blendMode, renderLayer, durationTicks, fadeInTicks, fadeOutTicks)` | Applies a quick fullscreen color tint flash/overlay (`rgb` is `0xRRGGBB`). |
| `clearLayer(player, layerId, fadeOutTicks)` | Clears one named layer (with smooth fade-out if `fadeOutTicks > 0`). Returns affected count. |
| `clearAll(player, fadeOutTicks)` | Clears all targeted PostFX layers on the player. Returns affected count. |
| `hasPreset(server, presetId)` | Checks whether a built-in or server-saved custom preset ID exists. |
| `getPresetIds(server)` | Returns an unmodifiable `List<String>` of all available preset IDs. |

---

## 2. `FrontMineLightsApi` (`com.physmod.api.FrontMineLightsApi`)

| Method | Description |
| --- | --- |
| `giveFlashlight(player)` | Grants/updates a deterministic `playerToggleable` flashlight (`fl_<uuid8>`) with warm beam defaults (`3.5`, `18.0`, `1.35`, `#fff4d6`, `38°`). |
| `giveFlashlight(player, radius, distance, intensity, colorHex, angle)` | Grants/updates a customized `playerToggleable` flashlight on `player`. |
| `hasFlashlight(player)` | Returns `true` if `player` has at least one `FLASHLIGHT` light in their current dimension. |
| `setFlashlightEnabled(player, enabled)` | Forces all `FLASHLIGHT` lights bound to `player` ON or OFF. Returns updated count. |
| `toggleFlashlight(player)` | Toggles all `FLASHLIGHT` lights bound to `player`. Returns the resulting enabled state. |
| `removeFlashlight(player)` | Removes `fl_<uuid8>` and any `playerToggleable` flashlights bound to `player`. Returns removed count. |

> Players granted a `playerToggleable` flashlight can toggle it anytime in Survival/Adventure/Creative using the **Toggle Flashlight** keybind (default **`K`**, rebindable in Controls).

---

## 3. Copy-Pasteable Forge 1.20.1 Submod Examples

### Example A — Consumable Item Applying Timed PostFX + Flash Tint (`Item.use`)

```java
package com.example.addon.item;

import com.physmod.api.FrontMinePostFxApi;
import com.physmod.postfx.model.PostFxBlendMode;
import com.physmod.postfx.model.PostFxRenderLayer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

public class AdrenalineSyringeItem extends Item {

    public AdrenalineSyringeItem(final Properties props) {
        super(props);
    }

    @Override
    public InteractionResultHolder<ItemStack> use(final Level level, final Player player, final InteractionHand hand) {
        final ItemStack stack = player.getItemInHand(hand);
        if (!level.isClientSide && player instanceof ServerPlayer serverPlayer) {
            // 1. Brief white-gold flash above HUD (6 ticks hold, 1 tick fade-in, 12 ticks fade-out)
            FrontMinePostFxApi.applyTint(
                    serverPlayer,
                    "addon_adrenaline_flash",
                    0xFFF0C8,
                    0.45f,
                    PostFxBlendMode.ADDITIVE,
                    PostFxRenderLayer.ABOVE_HUD,
                    6, 1, 12
            );

            // 2. 10-second radial speed / adrenaline preset (200 ticks, 10t in, 30t out)
            if (FrontMinePostFxApi.hasPreset(serverPlayer.server, "radial_speed")) {
                FrontMinePostFxApi.applyPreset(
                        serverPlayer,
                        "addon_adrenaline_fx",
                        "radial_speed",
                        200, 10, 30,
                        0.85f
                );
            }

            player.getCooldowns().addCooldown(this, 40);
            if (!player.getAbilities().instabuild) {
                stack.shrink(1);
            }
        }
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide);
    }
}
```

### Example B — Toggleable Tactical Flashlight Item (`Item.use`)

```java
package com.example.addon.item;

import com.physmod.api.FrontMineLightsApi;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

public class TacticalFlashlightItem extends Item {

    public TacticalFlashlightItem(final Properties props) {
        super(props);
    }

    @Override
    public InteractionResultHolder<ItemStack> use(final Level level, final Player player, final InteractionHand hand) {
        final ItemStack stack = player.getItemInHand(hand);
        if (!level.isClientSide && player instanceof ServerPlayer serverPlayer) {
            // Grant a player-toggleable flashlight on first use, then toggle on subsequent uses (or via keybind K)
            if (!FrontMineLightsApi.hasFlashlight(serverPlayer)) {
                FrontMineLightsApi.giveFlashlight(serverPlayer, 3.5f, 20.0f, 1.45f, "#fff4d6", 36.0f);
            } else {
                FrontMineLightsApi.toggleFlashlight(serverPlayer);
            }
            player.getCooldowns().addCooldown(this, 6);
        }
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide);
    }
}
```

---

## 4. Command-Block & Datapack Equivalents (OP Level 2)

```mcfunction
# Apply a built-in PostFX preset for 10 seconds (200 ticks) with 10t fade-in / 20t fade-out
/fm fx apply @p radiation_layer night_vision 200 10 20 0.9

# Apply a temporary red damage tint above HUD
/fm fx tint @a[distance=..8] hit_flash #FF2020 0.5 normal 4 1 12 above_hud

# Clear a specific layer with a 20-tick fade-out
/fm fx clear @p radiation_layer 20

# Apply a built-in World Atmosphere / Custom Skybox preset (Fog + Skybox + 3D Particles)
/fm env apply @a[tag=underground] underground_complex -1 30 30
/fm env skybox @p procedural:city_night 1.0 0.0 -1 20
/fm env fog @a #223038 8 64 0.85 sphere 400 20
/fm env particles @a minecraft:snowflake 18 24 0.08 -0.06 0.02 600
/fm env clear @p 30

# Java API for World Atmosphere & Skyboxes (FrontMinePostFxApi):
# FrontMinePostFxApi.applyAtmospherePreset(serverPlayer, "blood_eclipse", 600, 20, 30);
# FrontMinePostFxApi.applySkybox(serverPlayer, "procedural:city_night", 1.0f, 0.0f, -1, 20, 20);
# FrontMinePostFxApi.clearAtmosphere(serverPlayer, 20);

# Give a Survival-toggleable flashlight (press K to toggle) to nearest player
/fm light flashlight give @p 3.5 18 1.35 #fff4d6 38

# Force all flashlights on tagged squad members OFF / ON / TOGGLE
/fm light flashlight off @a[tag=recon]
/fm light flashlight on @a[tag=recon]
/fm light flashlight toggle @p

# Remove player flashlights
/fm light flashlight remove @a[tag=recon]

# Allow players to toggle an existing FOLLOW or FLASHLIGHT light via keybind K
/fm light prop my_lantern playertoggleable true
```
