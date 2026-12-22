package com.physmod.lights.client.gui;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.physmod.PhysMod;
import com.physmod.lights.client.ClientLightManager;
import com.physmod.lights.model.LightData;
import com.physmod.lights.model.LightPasteParser;
import com.physmod.lights.network.C2SLightEditPacket;
import com.physmod.lights.network.LightNetwork;
import net.minecraftforge.fml.loading.FMLPaths;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;

/**
 * Client-side History, Undo/Redo stack ({@code Ctrl+Z} / {@code Ctrl+Y}), and persistent snapshot
 * journal ({@code config/frontmine/light_history.json}, last 16 entries) for the Custom Lights
 * editor — matching CustomLights 1.0.5+'s top-right History &amp; Restore panel.
 */
public final class LightHistoryManager {

    public enum ActionType {
        CREATE,
        MODIFY,
        GIZMO,
        DELETE,
        RENAME,
        TOGGLE,
        PASTE
    }

    public static final class HistoryEntry {
        public final ActionType action;
        public final String lightId;
        public final String secondaryId;
        @Nullable
        public final LightData before;
        @Nullable
        public final LightData after;
        public final long timestampMs;

        public HistoryEntry(
                final ActionType action,
                final String lightId,
                final String secondaryId,
                @Nullable final LightData before,
                @Nullable final LightData after,
                final long timestampMs
        ) {
            this.action = action;
            this.lightId = lightId;
            this.secondaryId = secondaryId == null ? "" : secondaryId;
            this.before = before;
            this.after = after;
            this.timestampMs = timestampMs;
        }

        public String summary() {
            final String time = TIME_FMT.format(Instant.ofEpochMilli(this.timestampMs));
            return switch (this.action) {
                case CREATE -> time + " + " + this.lightId;
                case DELETE -> time + " - " + this.lightId;
                case RENAME -> time + " " + this.lightId + " -> " + this.secondaryId;
                case GIZMO -> time + " Gizmo " + this.lightId;
                case TOGGLE -> time + " Toggle " + this.lightId;
                case PASTE -> time + " Paste " + this.lightId;
                case MODIFY -> time + " Edit " + this.lightId;
            };
        }

        /** Snapshot to restore when clicking Restore in the History panel. */
        @Nullable
        public LightData restorableSnapshot() {
            if (this.action == ActionType.DELETE) {
                return this.before;
            }
            return this.before != null ? this.before : this.after;
        }
    }

    private static final class PersistedEntry {
        String action;
        String lightId;
        String secondaryId;
        String dimension;
        String beforePaste;
        String afterPaste;
        long timestampMs;
    }

    private static final int MAX_ENTRIES = 16;
    private static final int MAX_UNDO = 40;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type LIST_TYPE = new TypeToken<List<PersistedEntry>>() {}.getType();
    /** S4: single-threaded async writer so gizmo releases / Ctrl+S never block the client thread on disk. */
    private static final java.util.concurrent.ExecutorService IO =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                final Thread t = new Thread(r, "FrontMine-LightHistory-IO");
                t.setDaemon(true);
                return t;
            });

    private static final List<HistoryEntry> JOURNAL = new ArrayList<>();
    private static final Deque<HistoryEntry> UNDO_STACK = new ArrayDeque<>();
    private static final Deque<HistoryEntry> REDO_STACK = new ArrayDeque<>();
    private static boolean loadedFromDisk = false;

    private LightHistoryManager() {
    }

    private static Path historyFile() {
        return FMLPaths.CONFIGDIR.get().resolve("frontmine").resolve("light_history.json");
    }

    public static void ensureLoaded() {
        if (loadedFromDisk) {
            return;
        }
        loadedFromDisk = true;
        final Path file = historyFile();
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            final String json = Files.readString(file, StandardCharsets.UTF_8);
            final List<PersistedEntry> raw = GSON.fromJson(json, LIST_TYPE);
            if (raw == null) {
                return;
            }
            JOURNAL.clear();
            for (final PersistedEntry pe : raw) {
                if (pe == null || pe.lightId == null) {
                    continue;
                }
                final ActionType type;
                try {
                    type = ActionType.valueOf(pe.action);
                } catch (final Exception ignored) {
                    continue;
                }
                final String dim = pe.dimension != null && !pe.dimension.isBlank() ? pe.dimension : "minecraft:overworld";
                final LightData before = parseOne(pe.beforePaste, dim);
                final LightData after = parseOne(pe.afterPaste, dim);
                JOURNAL.add(new HistoryEntry(type, pe.lightId, pe.secondaryId, before, after, pe.timestampMs));
                if (JOURNAL.size() >= MAX_ENTRIES) {
                    break;
                }
            }
        } catch (final Exception e) {
            PhysMod.LOGGER.warn("FrontMine Lights: failed to read light_history.json", e);
        }
    }

    @Nullable
    private static LightData parseOne(@Nullable final String paste, final String dim) {
        if (paste == null || paste.isBlank()) {
            return null;
        }
        final List<LightData> list = LightPasteParser.parse(paste, dim);
        return list.isEmpty() ? null : list.get(0);
    }

    private static void saveToDisk() {
        final Path file = historyFile();
        try {
            Files.createDirectories(file.getParent());
            final List<PersistedEntry> out = new ArrayList<>(JOURNAL.size());
            for (final HistoryEntry e : JOURNAL) {
                final PersistedEntry pe = new PersistedEntry();
                pe.action = e.action.name();
                pe.lightId = e.lightId;
                pe.secondaryId = e.secondaryId;
                final LightData ref = e.after != null ? e.after : e.before;
                pe.dimension = ref != null ? ref.dimension() : "minecraft:overworld";
                pe.beforePaste = e.before != null ? "{" + LightPasteParser.toEntry(e.before) + "}" : "";
                pe.afterPaste = e.after != null ? "{" + LightPasteParser.toEntry(e.after) + "}" : "";
                pe.timestampMs = e.timestampMs;
                out.add(pe);
            }
            Files.writeString(file, GSON.toJson(out), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            PhysMod.LOGGER.warn("FrontMine Lights: failed to save light_history.json", e);
        }
    }

    public static void record(
            final ActionType action,
            final String lightId,
            @Nullable final LightData before,
            @Nullable final LightData after
    ) {
        record(action, lightId, "", before, after);
    }

    public static void record(
            final ActionType action,
            final String lightId,
            final String secondaryId,
            @Nullable final LightData before,
            @Nullable final LightData after
    ) {
        ensureLoaded();
        final HistoryEntry entry = new HistoryEntry(action, lightId, secondaryId, before, after, System.currentTimeMillis());
        JOURNAL.add(0, entry);
        while (JOURNAL.size() > MAX_ENTRIES) {
            JOURNAL.remove(JOURNAL.size() - 1);
        }
        UNDO_STACK.push(entry);
        while (UNDO_STACK.size() > MAX_UNDO) {
            UNDO_STACK.removeLast();
        }
        REDO_STACK.clear();
        IO.submit(LightHistoryManager::saveToDisk);
    }

    public static List<HistoryEntry> entries() {
        ensureLoaded();
        return Collections.unmodifiableList(JOURNAL);
    }

    public static boolean canUndo() {
        return !UNDO_STACK.isEmpty();
    }

    public static boolean canRedo() {
        return !REDO_STACK.isEmpty();
    }

    /** Undoes the most recent edit by sending the authoritative inverse C2S packet. Returns focused light ID or null. */
    @Nullable
    public static String undo() {
        if (UNDO_STACK.isEmpty()) {
            return null;
        }
        final HistoryEntry entry = UNDO_STACK.pop();
        REDO_STACK.push(entry);
        return applyInverse(entry);
    }

    /** Redoes the most recently undone edit by re-sending its authoritative C2S packet. */
    @Nullable
    public static String redo() {
        if (REDO_STACK.isEmpty()) {
            return null;
        }
        final HistoryEntry entry = REDO_STACK.pop();
        UNDO_STACK.push(entry);
        return applyForward(entry);
    }

    /** Restores a specific entry from the persistent History journal (clicking Restore in the panel). */
    @Nullable
    public static String restoreEntry(final HistoryEntry entry) {
        final LightData snap = entry.restorableSnapshot();
        if (snap == null) {
            return null;
        }
        final LightData current = ClientLightManager.getLight(snap.id());
        LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_UPSERT, snap, snap.id()));
        ClientLightManager.onUpsert(snap);
        record(ActionType.MODIFY, snap.id(), current, snap);
        return snap.id();
    }

    @Nullable
    private static String applyInverse(final HistoryEntry entry) {
        switch (entry.action) {
            case CREATE, PASTE -> {
                LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_REMOVE, null, entry.lightId));
                ClientLightManager.onRemove(entry.lightId);
                return "";
            }
            case DELETE -> {
                if (entry.before != null) {
                    LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_UPSERT, entry.before, entry.before.id()));
                    ClientLightManager.onUpsert(entry.before);
                    return entry.before.id();
                }
            }
            case RENAME -> {
                if (!entry.secondaryId.isEmpty()) {
                    LightNetwork.sendToServer(new C2SLightEditPacket(
                            C2SLightEditPacket.ACTION_RENAME, null, entry.secondaryId, entry.lightId));
                    if (entry.before != null) {
                        ClientLightManager.onRemove(entry.secondaryId);
                        ClientLightManager.onUpsert(entry.before);
                    }
                    return entry.lightId;
                }
            }
            case MODIFY, GIZMO, TOGGLE -> {
                if (entry.before != null) {
                    LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_UPSERT, entry.before, entry.before.id()));
                    ClientLightManager.onUpsert(entry.before);
                    return entry.before.id();
                }
            }
        }
        return null;
    }

    @Nullable
    private static String applyForward(final HistoryEntry entry) {
        switch (entry.action) {
            case DELETE -> {
                LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_REMOVE, null, entry.lightId));
                ClientLightManager.onRemove(entry.lightId);
                return "";
            }
            case RENAME -> {
                if (!entry.secondaryId.isEmpty()) {
                    LightNetwork.sendToServer(new C2SLightEditPacket(
                            C2SLightEditPacket.ACTION_RENAME, null, entry.lightId, entry.secondaryId));
                    if (entry.after != null) {
                        ClientLightManager.onRemove(entry.lightId);
                        ClientLightManager.onUpsert(entry.after);
                    }
                    return entry.secondaryId;
                }
            }
            case CREATE, PASTE, MODIFY, GIZMO, TOGGLE -> {
                if (entry.after != null) {
                    LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_UPSERT, entry.after, entry.after.id()));
                    ClientLightManager.onUpsert(entry.after);
                    return entry.after.id();
                }
            }
        }
        return null;
    }

    public static void clearSessionStacks() {
        UNDO_STACK.clear();
        REDO_STACK.clear();
    }
}
