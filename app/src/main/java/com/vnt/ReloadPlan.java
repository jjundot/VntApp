package com.vnt;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 一次本地配置重载的影响级别预判，对应 Rust 侧 {@code ReloadPlan}。 */
public final class ReloadPlan {
    public enum Impact {
        NONE,
        HOT,
        DEVICE_RESTART,
        RECONNECT;

        static Impact parse(String raw) {
            if (raw == null) return NONE;
            return switch (raw) {
                case "hot" -> HOT;
                case "device_restart" -> DEVICE_RESTART;
                case "reconnect" -> RECONNECT;
                default -> NONE;
            };
        }
    }

    private final Impact impact;
    private final List<String> reconnectFields;
    private final List<String> changedCategories;

    private ReloadPlan(Impact impact, List<String> reconnectFields, List<String> changedCategories) {
        this.impact = impact;
        this.reconnectFields = Collections.unmodifiableList(reconnectFields);
        this.changedCategories = Collections.unmodifiableList(changedCategories);
    }

    public static ReloadPlan of(Impact impact, List<String> reconnectFields, List<String> changedCategories) {
        return new ReloadPlan(
                impact == null ? Impact.NONE : impact,
                reconnectFields == null ? Collections.emptyList() : new ArrayList<>(reconnectFields),
                changedCategories == null ? Collections.emptyList() : new ArrayList<>(changedCategories));
    }

    public static ReloadPlan fromJson(String json) throws VntException {
        try {
            JSONObject obj = new JSONObject(json);
            return new ReloadPlan(
                    Impact.parse(obj.optString("impact", "none")),
                    readStrings(obj.optJSONArray("reconnect_fields")),
                    readStrings(obj.optJSONArray("changed_categories")));
        } catch (Exception error) {
            throw new VntException("无效的重载预判结果", error);
        }
    }

    private static List<String> readStrings(JSONArray array) {
        if (array == null) return Collections.emptyList();
        List<String> list = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            String value = array.optString(i, "").trim();
            if (!value.isEmpty()) list.add(value);
        }
        return list;
    }

    public Impact getImpact() { return impact; }

    public List<String> getReconnectFields() { return reconnectFields; }

    public List<String> getChangedCategories() { return changedCategories; }

    public boolean hasChanges() { return impact != Impact.NONE; }

    public boolean isHot() { return impact == Impact.HOT; }

    public boolean isDeviceRestart() { return impact == Impact.DEVICE_RESTART; }

    public boolean isReconnect() { return impact == Impact.RECONNECT; }

    @Override
    public String toString() {
        return "ReloadPlan{impact=" + impact + ", reconnectFields=" + reconnectFields
                + ", changedCategories=" + changedCategories + '}';
    }
}
