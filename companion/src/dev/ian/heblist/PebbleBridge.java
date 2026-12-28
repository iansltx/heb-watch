package dev.ian.heblist;

import android.content.Context;
import android.content.Intent;
import android.util.Base64;
import android.util.Log;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Vendored subset of the Core Devices app's PebbleKit broadcast protocol
 * (same wire format as open-for-pebble's PebbleBridge): AppMessages are
 * broadcast to `coredevices.coreapp` with `msg_data` as a JSON array of
 * {"key","type","length","value"} (type "bytes" Base64 NO_WRAP, "string",
 * "uint" or "int") and the watch-app UUID in a `uuid` Serializable extra.
 */
public final class PebbleBridge {
    private static final String TAG = "HebListCompanion";

    public static final String PEBBLE_PACKAGE_CORE = "coredevices.coreapp";
    public static final String ACTION_START = "com.getpebble.action.app.START";
    public static final String ACTION_ACK = "com.getpebble.action.app.ACK";
    public static final String ACTION_SEND = "com.getpebble.action.app.SEND";
    public static final String ACTION_RECEIVE = "com.getpebble.action.app.RECEIVE";

    public static final String EXTRA_UUID = "uuid";
    public static final String EXTRA_MSG_DATA = "msg_data";
    public static final String EXTRA_TRANSACTION_ID = "transaction_id";

    /** Watch app UUID — must match package.json pebble.uuid. */
    public static final UUID APP_UUID = UUID.fromString("7f4d2c88-9b1e-4d6a-a3f2-58c07d4e91ab");

    // AppMessage keys: 10000 + index in package.json "pebble.messageKeys".
    // Keep in sync if messageKeys order ever changes.
    public static final int KEY_APP_LIST_BEGIN = 10003;
    public static final int KEY_APP_ITEM_INDEX = 10004;
    public static final int KEY_APP_ITEM_NAME = 10005;
    public static final int KEY_APP_ITEM_LOCATION = 10006;
    public static final int KEY_APP_ITEM_CHECKED = 10007;
    public static final int KEY_APP_ITEM_QTY = 10008;
    public static final int KEY_APP_ITEM_GROUP = 10009;
    public static final int KEY_APP_END_OF_LIST = 10010;
    public static final int KEY_APP_LIST_FLAGS = 10011;
    public static final int KEY_APP_STATUS = 10012;
    public static final int KEY_APP_LIST_NAME = 10014;
    public static final int KEY_APP_ITEM_COUNT = 10015;
    public static final int KEY_APP_TOGGLE_ITEM = 10016;
    public static final int KEY_APP_REFRESH = 10017;

    /** AppStatus codes — match src/c/main.c. */
    public static final int ST_READY = 1;

    private PebbleBridge() {}

    // ------------------------------------------------------------- tuples

    public static final class Tuple {
        public int type;
        public String str;
        public long number;
    }

    public static final class Dict {
        private static final class Field {
            final int key;
            final boolean isString;
            final String s;
            final long num;
            Field(int key, String s) { this.key = key; this.isString = true; this.s = s; this.num = 0; }
            Field(int key, long num) { this.key = key; this.isString = false; this.s = null; this.num = num; }
        }

        private final List<Field> fields = new ArrayList<>();

        public Dict string(int key, String value) {
            fields.add(new Field(key, value == null ? "" : value));
            return this;
        }

        public Dict uint(int key, int value) {
            fields.add(new Field(key, (long) value));
            return this;
        }

        /** JSON array of {key,type,length,value}. */
        public String json() {
            JSONArray arr = new JSONArray();
            try {
                for (Field f : fields) {
                    JSONObject o = new JSONObject();
                    o.put("key", f.key);
                    if (f.isString) {
                        o.put("type", "string");
                        o.put("length", f.s.getBytes("UTF-8").length);
                        o.put("value", f.s);
                    } else {
                        o.put("type", "uint");
                        o.put("length", 4);
                        o.put("value", f.num);
                    }
                    arr.put(o);
                }
            } catch (Exception e) {
                Log.w(TAG, "json dict build", e);
            }
            return arr.toString();
        }
    }

    // ------------------------------------------------------------- parsing

    public static Map<Integer, Tuple> parseJsonDict(String json) {
        Map<Integer, Tuple> out = new HashMap<>();
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                int key = o.optInt("key", -1);
                if (key < 0) continue;
                String type = o.optString("type", "");
                Tuple t = new Tuple();
                if ("string".equals(type)) {
                    t.str = o.optString("value", "");
                } else if ("uint".equals(type) || "int".equals(type)) {
                    t.number = o.optLong("value", 0L);
                } else {
                    continue;
                }
                out.put(key, t);
            }
        } catch (Exception e) {
            Log.w(TAG, "json dict parse", e);
        }
        return out;
    }

    // ----------------------------------------------------------- resolving

    /** The Core Devices phone app, if installed. */
    public static String phoneAppPackage(Context context) {
        try {
            context.getPackageManager().getPackageInfo(PEBBLE_PACKAGE_CORE, 0);
            return PEBBLE_PACKAGE_CORE;
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean isPebbleAppInstalled(Context context) {
        return phoneAppPackage(context) != null;
    }

    // --------------------------------------------------------- transports

    public static boolean send(Context context, Dict dict) {
        String target = phoneAppPackage(context);
        if (target == null) return false;
        Intent i = new Intent(ACTION_SEND).setPackage(target)
                .putExtra(EXTRA_UUID, APP_UUID)
                .putExtra(EXTRA_MSG_DATA, dict.json());
        try {
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            context.sendBroadcast(i);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "send failed", e);
            return false;
        }
    }

    public static void startWatchApp(Context context) {
        String target = phoneAppPackage(context);
        if (target == null) return;
        Intent i = new Intent(ACTION_START).setPackage(target).putExtra(EXTRA_UUID, APP_UUID);
        try {
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            context.sendBroadcast(i);
        } catch (Exception e) {
            Log.w(TAG, "start failed", e);
        }
    }

    public static void ack(Context context, int transactionId) {
        if (transactionId < 0) return;
        String target = phoneAppPackage(context);
        if (target == null) return;
        Intent i = new Intent(ACTION_ACK).setPackage(target).putExtra(EXTRA_TRANSACTION_ID, transactionId);
        try {
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            context.sendBroadcast(i);
        } catch (Exception e) {
            Log.w(TAG, "ack failed", e);
        }
    }
}
