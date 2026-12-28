package dev.ian.heblist;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Persistent state: last pushed list (order matters for toggle mapping), local checks, sort. */
public final class ListStore {
    private static final String TAG = "HebListCompanion";
    private static final String PREFS = "heblist";

    private ListStore() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String getSort(Context c) {
        return prefs(c).getString("sort", "category");
    }

    public static void setSort(Context c, String sort) {
        prefs(c).edit().putString("sort", sort).apply();
    }

    public static String getLastId(Context c) {
        return prefs(c).getString("lastId", null);
    }

    public static String getLastName(Context c) {
        return prefs(c).getString("lastName", "");
    }

    public static void setLastList(Context c, String id, String name, List<String> itemIds) {
        prefs(c).edit()
                .putString("lastId", id)
                .putString("lastName", name)
                .putString("lastItemIds", new JSONArray(itemIds).toString())
                .apply();
    }

    public static List<String> getLastItemIds(Context c) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs(c).getString("lastItemIds", "[]"));
            for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i, ""));
        } catch (Exception e) {
            Log.w(TAG, "lastItemIds", e);
        }
        return out;
    }

    // Local checks: {listId: {itemId: bool}} — same idea as pkjs's heb-checks, applied
    // over the server's checked flags when a list is pushed to the watch.
    public static Map<String, Boolean> getChecks(Context c, String listId) {
        Map<String, Boolean> out = new HashMap<>();
        try {
            JSONObject all = new JSONObject(prefs(c).getString("checks", "{}"));
            JSONObject one = all.optJSONObject(listId);
            if (one != null) {
                java.util.Iterator<String> it = one.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    out.put(k, one.optBoolean(k, false));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "getChecks", e);
        }
        return out;
    }

    public static void setCheck(Context c, String listId, String itemId, boolean checked) {
        try {
            JSONObject all = new JSONObject(prefs(c).getString("checks", "{}"));
            JSONObject one = all.optJSONObject(listId);
            if (one == null) one = new JSONObject();
            one.put(itemId, checked);
            all.put(listId, one);
            prefs(c).edit().putString("checks", all.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "setCheck", e);
        }
    }
}
