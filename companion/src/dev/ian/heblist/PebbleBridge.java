package dev.ian.heblist;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.util.Base64;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Vendored subset of PebbleKit Android, in the two dialects the phone apps use
 * (same wire formats as open-for-pebble's PebbleBridge):
 *
 *  - Legacy (com.getpebble.android): msg_data is bytes — 16-byte watch-app UUID
 *    (big-endian) followed by binary tuples ([u16 key BE][u8 type][u16 len BE][data],
 *    types 0=bytes, 1=cstring with NUL, 2=uint, 3=int, integers big-endian).
 *  - Core (coredevices.coreapp): msg_data is a JSON array of
 *    {"key","type","length","value"} with type "bytes" (Base64 NO_WRAP),
 *    "string", "uint" or "int", and the app UUID rides in a separate `uuid`
 *    Serializable extra.
 */
public final class PebbleBridge {
    private static final String TAG = "HebListCompanion";

    public static final String PEBBLE_PACKAGE_LEGACY = "com.getpebble.android";
    public static final String PEBBLE_PACKAGE_CORE = "coredevices.coreapp";
    public static final String ACTION_START = "com.getpebble.action.app.START";
    public static final String ACTION_ACK = "com.getpebble.action.app.ACK";
    public static final String ACTION_SEND = "com.getpebble.action.app.SEND";
    public static final String ACTION_RECEIVE = "com.getpebble.action.app.RECEIVE";

    public static final String EXTRA_APP_UUID = "app_uuid";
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

    // Legacy tuple types
    private static final int TYPE_BYTES = 0;
    private static final int TYPE_CSTRING = 1;
    private static final int TYPE_UINT = 2;
    private static final int TYPE_INT = 3;

    private PebbleBridge() {}

    // ------------------------------------------------------------- tuples

    public static final class Tuple {
        public int type;
        public String str;
        public long number;
        public byte[] bytes;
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

        /** Core dialect: JSON array of {key,type,length,value}. */
        public String json() {
            JSONArray arr = new JSONArray();
            try {
                for (Field f : fields) {
                    JSONObject o = new JSONObject();
                    o.put("key", f.key);
                    if (f.isString) {
                        o.put("type", "string");
                        o.put("length", f.s.getBytes(StandardCharsets.UTF_8).length);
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

        /** Legacy dialect tuples (without the UUID prefix). */
        public byte[] legacy() {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (Field f : fields) {
                byte[] data;
                int type;
                if (f.isString) {
                    byte[] b = f.s.getBytes(StandardCharsets.UTF_8);
                    data = new byte[b.length + 1];
                    System.arraycopy(b, 0, data, 0, b.length);
                    type = TYPE_CSTRING;
                } else {
                    data = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt((int) f.num).array();
                    type = TYPE_UINT;
                }
                out.write((f.key >> 8) & 0xFF);
                out.write(f.key & 0xFF);
                out.write(type);
                out.write((data.length >> 8) & 0xFF);
                out.write(data.length & 0xFF);
                out.write(data, 0, data.length);
            }
            return out.toByteArray();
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
                    t.type = TYPE_CSTRING;
                    t.str = o.optString("value", "");
                } else if ("bytes".equals(type)) {
                    t.type = TYPE_BYTES;
                    t.bytes = Base64.decode(o.optString("value", ""), Base64.NO_WRAP);
                } else if ("uint".equals(type)) {
                    t.type = TYPE_UINT;
                    t.number = o.optLong("value", 0L);
                } else if ("int".equals(type)) {
                    t.type = TYPE_INT;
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

    public static Map<Integer, Tuple> parseLegacy(byte[] data, int start) {
        Map<Integer, Tuple> out = new HashMap<>();
        int i = start;
        while (i + 5 <= data.length) {
            int key = ((data[i] & 0xFF) << 8) | (data[i + 1] & 0xFF);
            int type = data[i + 2] & 0xFF;
            int len = ((data[i + 3] & 0xFF) << 8) | (data[i + 4] & 0xFF);
            if (i + 5 + len > data.length) break;
            Tuple t = new Tuple();
            t.type = type;
            if (type == TYPE_CSTRING) {
                String s = new String(data, i + 5, len, StandardCharsets.UTF_8);
                int end = s.length();
                while (end > 0 && s.charAt(end - 1) == '\u0000') end--;
                t.str = s.substring(0, end);
            } else if (type == TYPE_UINT || type == TYPE_INT) {
                long v = 0;
                for (int j = 0; j < len; j++) v = (v << 8) | (data[i + 5 + j] & 0xFF);
                t.number = v;
            } else {
                t.bytes = new byte[len];
                System.arraycopy(data, i + 5, t.bytes, 0, len);
            }
            out.put(key, t);
            i += 5 + len;
        }
        return out;
    }

    public static UUID uuidFromBytes(byte[] bytes) {
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        return new UUID(bb.getLong(), bb.getLong());
    }

    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    // ----------------------------------------------------------- resolving

    /** The phone app that relays AppMessages: legacy app first, then Core Devices. */
    public static String phoneAppPackage(Context context) {
        PackageManager pm = context.getPackageManager();
        if (isPackageInstalled(pm, PEBBLE_PACKAGE_LEGACY)) return PEBBLE_PACKAGE_LEGACY;
        if (isPackageInstalled(pm, PEBBLE_PACKAGE_CORE)) return PEBBLE_PACKAGE_CORE;

        try {
            List<ResolveInfo> receivers;
            if (Build.VERSION.SDK_INT >= 33) {
                receivers = pm.queryBroadcastReceivers(new Intent(ACTION_SEND),
                        PackageManager.ResolveInfoFlags.of(0));
            } else {
                receivers = pm.queryBroadcastReceivers(new Intent(ACTION_SEND), 0);
            }
            List<String> candidates = new ArrayList<>();
            for (ResolveInfo ri : receivers) {
                String pkg = ri.activityInfo.packageName;
                if (!context.getPackageName().equals(pkg) && !candidates.contains(pkg)) candidates.add(pkg);
            }
            for (String pkg : candidates) {
                if (pkg.toLowerCase().contains("pebble")) return pkg;
            }
            if (!candidates.isEmpty()) return candidates.get(0);
        } catch (Exception e) {
            Log.w(TAG, "queryBroadcastReceivers", e);
        }
        return null;
    }

    private static boolean isPackageInstalled(PackageManager pm, String pkg) {
        try {
            pm.getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isPebbleAppInstalled(Context context) {
        return phoneAppPackage(context) != null;
    }

    // --------------------------------------------------------- transports

    public static boolean send(Context context, Dict dict) {
        String target = phoneAppPackage(context);
        if (target == null) return false;
        Intent i = new Intent(ACTION_SEND).setPackage(target);
        if (PEBBLE_PACKAGE_CORE.equals(target)) {
            i.putExtra(EXTRA_UUID, APP_UUID);
            i.putExtra(EXTRA_MSG_DATA, dict.json());
        } else {
            byte[] u = uuidBytes(APP_UUID);
            byte[] t = dict.legacy();
            byte[] msg = new byte[u.length + t.length];
            System.arraycopy(u, 0, msg, 0, u.length);
            System.arraycopy(t, 0, msg, u.length, t.length);
            i.putExtra(EXTRA_MSG_DATA, msg);
        }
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
        Intent i = new Intent(ACTION_START).setPackage(target);
        if (PEBBLE_PACKAGE_CORE.equals(target)) {
            i.putExtra(EXTRA_UUID, APP_UUID);
        } else {
            i.putExtra(EXTRA_APP_UUID, uuidBytes(APP_UUID));
        }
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
