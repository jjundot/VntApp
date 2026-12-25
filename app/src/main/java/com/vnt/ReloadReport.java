package com.vnt;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 一次本地配置热重载的执行报告，对应 Rust 侧 {@code ReloadReport}。 */
public final class ReloadReport {
    public enum Mode {
        NO_CHANGE,
        HOT_RELOADED,
        DEVICE_RESTARTED,
        INSTANCE_REBUILT;

        static Mode parse(String raw) {
            if (raw == null) return NO_CHANGE;
            return switch (raw) {
                case "hot_reloaded" -> HOT_RELOADED;
                case "device_restarted" -> DEVICE_RESTARTED;
                case "instance_rebuilt" -> INSTANCE_REBUILT;
                default -> NO_CHANGE;
            };
        }
    }

    private final Mode mode;
    private final List<String> reconnectFields;
    private final List<String> changedCategories;
    private final int routeCount;
    private final String message;

    private ReloadReport(Mode mode, List<String> reconnectFields, List<String> changedCategories,
                         int routeCount, String message) {
        this.mode = mode;
        this.reconnectFields = Collections.unmodifiableList(reconnectFields);
        this.changedCategories = Collections.unmodifiableList(changedCategories);
        this.routeCount = routeCount;
        this.message = message;
    }

    public static ReloadReport of(Mode mode, List<String> reconnectFields, List<String> changedCategories,
                                  int routeCount, String message) {
        return new ReloadReport(
                mode == null ? Mode.NO_CHANGE : mode,
                reconnectFields == null ? Collections.emptyList() : new ArrayList<>(reconnectFields),
                changedCategories == null ? Collections.emptyList() : new ArrayList<>(changedCategories),
                routeCount,
                message == null ? "" : message);
    }

    public static ReloadReport fromJson(String json) throws VntException {
        try {
            JSONObject obj = new JSONObject(json);
            return new ReloadReport(
                    Mode.parse(obj.optString("mode", "no_change")),
                    readStrings(obj.optJSONArray("reconnect_fields")),
                    readStrings(obj.optJSONArray("changed_categories")),
                    obj.optInt("route_count", 0),
                    obj.optString("message", ""));
        } catch (Exception error) {
            throw new VntException("无效的重载报告", error);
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

    public Mode getMode() { return mode; }

    public List<String> getReconnectFields() { return reconnectFields; }

    public List<String> getChangedCategories() { return changedCategories; }

    public int getRouteCount() { return routeCount; }

    public String getMessage() { return message; }

    @Override
    public String toString() {
        return "ReloadReport{mode=" + mode + ", routeCount=" + routeCount
                + ", message='" + message + "'}";
    }
}
