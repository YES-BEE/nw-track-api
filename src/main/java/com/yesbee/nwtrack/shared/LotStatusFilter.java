package com.yesbee.nwtrack.shared;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Exact, case-sensitive lot statuses shared by collection endpoints. */
public final class LotStatusFilter {
    private static final Set<String> SUPPORTED = Set.of(
            "READY", "DISPATCHED", "AT_STATION", "WAITING", "IN_PROCESS", "IN_STORAGE",
            "AT_QC", "READY_FOR_DISPATCH", "COMPLETED", "CANCELLED");

    private final List<String> values;

    private LotStatusFilter(List<String> values) {
        this.values = List.copyOf(values);
    }

    public static LotStatusFilter parse(List<String> parameters) {
        Set<String> statuses = new LinkedHashSet<>();
        if (parameters != null) {
            for (String parameter : parameters) {
                if (parameter == null) {
                    throw new IllegalArgumentException("status must not be null");
                }
                for (String value : parameter.split(",", -1)) {
                    String status = value.trim();
                    if (!SUPPORTED.contains(status)) {
                        throw new IllegalArgumentException("Invalid lot status: " + value);
                    }
                    statuses.add(status);
                }
            }
        }
        return new LotStatusFilter(new ArrayList<>(statuses));
    }

    public List<String> values() {
        return values;
    }

    /** The column is an application-owned SQL expression, never request input. */
    public String predicate(String column) {
        return values.isEmpty() ? "true"
                : column + " in (" + String.join(",", Collections.nCopies(values.size(), "?")) + ")";
    }
}
