package com.physmod.lights.client;

import java.util.ArrayList;
import java.util.List;

/**
 * Pooled per-frame collection of {@link RenderLight} instances (zero GC allocation in steady state).
 * Derived from {@code cotiipriv/customlights} (CC0-1.0).
 */
public final class LightFrame {

    private final List<RenderLight> pool = new ArrayList<>(64);
    private int size;

    public RenderLight add() {
        if (size == pool.size()) {
            pool.add(new RenderLight());
        }
        final RenderLight light = pool.get(size++);
        light.reset();
        return light;
    }

    public void clear() {
        size = 0;
    }

    public int size() {
        return size;
    }

    public RenderLight get(final int index) {
        return pool.get(index);
    }

    void removeAt(final int index) {
        final int last = size - 1;
        if (index != last) {
            final RenderLight removed = pool.get(index);
            pool.set(index, pool.get(last));
            pool.set(last, removed);
        }
        size--;
    }

    void swap(final int a, final int b) {
        if (a == b) {
            return;
        }
        final RenderLight tmp = pool.get(a);
        pool.set(a, pool.get(b));
        pool.set(b, tmp);
    }

    void truncate(final int newSize) {
        if (newSize >= 0 && newSize < size) {
            size = newSize;
        }
    }

    void sortByDistance() {
        for (int i = 1; i < size; i++) {
            final RenderLight current = pool.get(i);
            int j = i - 1;
            while (j >= 0 && pool.get(j).sortDistance > current.sortDistance) {
                pool.set(j + 1, pool.get(j));
                j--;
            }
            pool.set(j + 1, current);
        }
    }
}
