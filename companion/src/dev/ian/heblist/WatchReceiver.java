package dev.ian.heblist;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Receives AppMessages from the watch app routed by the Pebble phone app
 * (com.getpebble.action.app.RECEIVE), both dialects. Handles:
 *  - AppToggleItem + AppItemChecked: record the user's local check-off for
 *    the item at that index in the last pushed list.
 *  - AppRefresh: post a notification that opens ShareActivity to re-fetch and
 *    push the last list (background activity starts are restricted, so the
 *    tap is the reliable path).
 */
public class WatchReceiver extends BroadcastReceiver {
    private static final String TAG = "HebListCompanion";
    private static final String CHANNEL = "refresh";

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || !PebbleBridge.ACTION_RECEIVE.equals(intent.getAction())) return;

        Map<Integer, PebbleBridge.Tuple> dict;
        String jsonMsg = intent.getStringExtra(PebbleBridge.EXTRA_MSG_DATA);
        if (jsonMsg != null) {
            UUID uuid = null;
            if (Build.VERSION.SDK_INT >= 33) {
                uuid = intent.getSerializableExtra(PebbleBridge.EXTRA_UUID, UUID.class);
            } else {
                Object o = intent.getSerializableExtra(PebbleBridge.EXTRA_UUID);
                if (o instanceof UUID) uuid = (UUID) o;
            }
            if (uuid == null || !PebbleBridge.APP_UUID.equals(uuid)) return;
            PebbleBridge.ack(context, intent.getIntExtra(PebbleBridge.EXTRA_TRANSACTION_ID, -1));
            dict = PebbleBridge.parseJsonDict(jsonMsg);
        } else {
            byte[] data = intent.getByteArrayExtra(PebbleBridge.EXTRA_MSG_DATA);
            if (data == null || data.length < 16) return;
            UUID uuid = PebbleBridge.uuidFromBytes(new byte[]{
                    data[0], data[1], data[2], data[3], data[4], data[5], data[6], data[7],
                    data[8], data[9], data[10], data[11], data[12], data[13], data[14], data[15]});
            if (!PebbleBridge.APP_UUID.equals(uuid)) return;
            PebbleBridge.ack(context, intent.getIntExtra(PebbleBridge.EXTRA_TRANSACTION_ID, -1));
            dict = PebbleBridge.parseLegacy(data, 16);
        }

        handleDict(context, dict);
    }

    private void handleDict(Context context, Map<Integer, PebbleBridge.Tuple> dict) {
        PebbleBridge.Tuple toggle = dict.get(PebbleBridge.KEY_APP_TOGGLE_ITEM);
        if (toggle != null) {
            String listId = ListStore.getLastId(context);
            List<String> ids = ListStore.getLastItemIds(context);
            int idx = (int) toggle.number;
            if (listId != null && idx >= 0 && idx < ids.size()) {
                PebbleBridge.Tuple chk = dict.get(PebbleBridge.KEY_APP_ITEM_CHECKED);
                boolean checked = chk != null && chk.number != 0;
                ListStore.setCheck(context, listId, ids.get(idx), checked);
                Log.i(TAG, "saved check " + idx + " (" + ids.get(idx) + ") = " + checked);
            }
        }
        PebbleBridge.Tuple refresh = dict.get(PebbleBridge.KEY_APP_REFRESH);
        if (refresh != null) {
            String listId = ListStore.getLastId(context);
            if (listId != null) {
                Log.i(TAG, "refresh requested for " + listId);
                notifyRefresh(context);
            }
        }
    }

    private void notifyRefresh(Context context) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "List refresh",
                    NotificationManager.IMPORTANCE_DEFAULT));
        }
        Intent open = new Intent(context, ShareActivity.class)
                .putExtra("refresh", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(context, 0, open, flags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, CHANNEL)
                : new Notification.Builder(context);
        b.setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("HEB List")
                .setContentText("Tap to refresh the list from H-E-B")
                .setContentIntent(pi)
                .setAutoCancel(true);
        nm.notify(1, b.build());
    }
}
