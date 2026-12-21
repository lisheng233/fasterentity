package com.lisheng.fasterentity.ai;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** Replaces Collections.sort(list, distanceSorter) when only the nearest (first) element is used. */
public final class TargetSortHelper {

    private TargetSortHelper() {
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static void selectFirst(List list, Comparator comparator) {
        int n = list.size();
        if (n <= 1) {
            return;
        }
        Object best = list.get(0);
        for (int i = 1; i < n; i++) {
            Object candidate = list.get(i);
            if (comparator.compare(candidate, best) < 0) {
                best = candidate;
            }
        }
        list.set(0, best);
    }
}
