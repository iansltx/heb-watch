package dev.ian.heblist;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * Share target + main screen. Receives a shared H-E-B list link
 * (https://www.heb.com/shopping-list/shared/&lt;uuid&gt;), loads the shared list page
 * in a WebView (a real browser context, which passes Imperva's sensor
 * challenge), extracts props.pageProps.listData from __NEXT_DATA__, merges
 * local check-offs, and pushes the items to the watch via the phone app's
 * PebbleKit broadcast protocol.
 */
public class ShareActivity extends Activity {
    private static final String TAG = "HebListCompanion";

    private static final String[] SORT_VALUES = {"category", "aisle", "aisle-desc", "az", "za"};
    private static final String[] SORT_LABELS = {"Category", "Most efficient route",
            "Most efficient route (reverse)", "A - Z", "Z - A"};
    private static final String[] SORT_QUERY = {"?sort=CATEGORY",
            "?sort=STORE_LOCATION&sortDirection=ASC", "?sort=STORE_LOCATION&sortDirection=DESC",
            "?sort=ALPHABETICAL&sortDirection=ASC", "?sort=ALPHABETICAL&sortDirection=DESC"};

    private static final String BASE_URL = "https://www.heb.com";
    private static final int MS_PER_MESSAGE = 120;
    private static final int POLL_MS = 800;
    private static final int MAX_POLLS = 60; // ~48 s
    private static final int NAME_MAX = 63, LOC_MAX = 31, GROUP_MAX = 27, LISTNAME_MAX = 47;

    private static final Pattern UUID_RE =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private static final String POLL_JS =
            "(function(){try{" +
            "var el=document.getElementById('__NEXT_DATA__');" +
            "if(!el)return '';" +
            "var d=JSON.parse(el.textContent);" +
            "var ld=d&&d.props&&d.props.pageProps&&d.props.pageProps.listData;" +
            "return ld?JSON.stringify(ld):'';" +
            "}catch(e){return '';}})()";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private EditText urlInput;
    private Spinner sortSpinner;
    private WebView webView;
    private int pollCount;
    private boolean busy;

    private static final class Item {
        String id, name, location, group;
        int qty;
        boolean checked;
    }

    private final Runnable pollRunnable = this::pollOnce;

    private void pollOnce() {
        if (!busy) return;
        pollCount++;
        if (pollCount > MAX_POLLS) {
            busy = false;
            setStatus("Timed out loading the list (H-E-B may be blocking this network). Try again.");
            return;
        }
        webView.evaluateJavascript(POLL_JS, this::onPollValue);
    }

    private void onPollValue(String value) {
        Log.d(TAG, "poll " + pollCount + ": " + (value == null ? "null" : value.length() + " chars"));
        String json = decodeJsString(value);
        if (json != null && !json.isEmpty()) {
            onListData(json);
        } else if (busy) {
            handler.postDelayed(pollRunnable, POLL_MS);
        }
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        requestNotificationsIfNeeded();
        handleIntent(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (webView != null) webView.destroy();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ UI

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView heading = new TextView(this);
        heading.setText("HEB List Bridge");
        heading.setTextSize(20);
        heading.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(heading);

        statusView = new TextView(this);
        statusView.setTextSize(15);
        statusView.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(statusView);

        urlInput = new EditText(this);
        urlInput.setHint("https://www.heb.com/shopping-list/shared/…");
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setSingleLine(true);
        root.addView(urlInput);

        Button fetchButton = new Button(this);
        fetchButton.setText("Fetch & send to watch");
        fetchButton.setOnClickListener(v -> {
            String id = extractUuid(urlInput.getText() != null ? urlInput.getText().toString() : "");
            if (id == null) {
                setStatus("Paste a shared list URL above first.");
                return;
            }
            startFetch(id, "", true);
        });
        root.addView(fetchButton);

        TextView sortLabel = new TextView(this);
        sortLabel.setText("Sort list by");
        sortLabel.setPadding(0, pad / 2, 0, 0);
        root.addView(sortLabel);

        sortSpinner = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, SORT_LABELS);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sortSpinner.setAdapter(adapter);
        String savedSort = ListStore.getSort(this);
        for (int i = 0; i < SORT_VALUES.length; i++) {
            if (SORT_VALUES[i].equals(savedSort)) sortSpinner.setSelection(i);
        }
        sortSpinner.setOnItemSelectedListener(new SortListener(this));
        root.addView(sortSpinner);

        // Hidden 1x1 WebView (must be attached and "visible" to run reliably).
        webView = new WebView(this);
        webView.setLayoutParams(new LinearLayout.LayoutParams(1, 1));
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setUserAgentString(buildBrowserUserAgent(ws.getUserAgentString()));
        webView.setWebViewClient(new PageLogger());
        root.addView(webView);

        setContentView(root);
    }

    private void requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    private void setStatus(String text) {
        statusView.setText(text);
    }

    // -------------------------------------------------------------- intent

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            String text = intent.getStringExtra(Intent.EXTRA_TEXT);
            String title = intent.getStringExtra(Intent.EXTRA_TITLE);
            if (title == null) title = intent.getStringExtra(Intent.EXTRA_SUBJECT);
            String id = extractUuid(text != null ? text : "");
            String cleanUrl = text != null ? text.trim() : "";
            if (id == null) id = extractUuid(title != null ? title : "");
            if (id != null) {
                urlInput.setText(cleanUrl.contains(id) ? cleanUrl : id);
                startFetch(id, title != null ? title : "", true);
            } else {
                setStatus("No shared list link found in the shared text.");
            }
        } else if (intent.getBooleanExtra("refresh", false)) {
            String id = ListStore.getLastId(this);
            if (id != null) {
                startFetch(id, ListStore.getLastName(this), true);
            } else {
                setStatus("No list to refresh yet — share one from the H-E-B app first.");
            }
        } else {
            String lastId = ListStore.getLastId(this);
            if (lastId != null) {
                urlInput.setText(BASE_URL + "/shopping-list/shared/" + lastId);
                setStatus("Last list: " + ListStore.getLastName(this) + "\nTap Fetch to refresh from H-E-B.");
            } else {
                setStatus("Share a shopping list from the H-E-B app (Share → HEB List Bridge), or paste a list URL above.");
            }
        }
    }

    /**
     * Imperva flags WebView UAs (the "; wv" token and the Version/4.0 prefix). Swap
     * the WebView's own UA for regular mobile Chrome using the SAME engine version
     * it reports (a version mismatch would itself look like a spoofed browser).
     */
    private static String buildBrowserUserAgent(String defaultUa) {
        if (defaultUa == null || defaultUa.isEmpty()) {
            return "Mozilla/5.0 (Linux; Android 16; Pixel 8) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36";
        }
        // Strip the WebView markers, keeping the device and engine version intact.
        return defaultUa.replace("; wv", "").replace("Version/4.0 ", "");
    }

    private static String extractUuid(String s) {
        if (s == null) return null;
        Matcher m = UUID_RE.matcher(s);
        return m.find() ? m.group().toLowerCase() : null;
    }

    // --------------------------------------------------------------- fetch

    private void startFetch(String listId, String nameHint, boolean autoPush) {
        if (busy) {
            setStatus("Still busy…");
            return;
        }
        busy = true;
        pollCount = 0;
        String sort = ListStore.getSort(this);
        int sortIdx = 0;
        for (int i = 0; i < SORT_VALUES.length; i++) {
            if (SORT_VALUES[i].equals(sort)) sortIdx = i;
        }
        setStatus("Loading list from H-E-B…");
        webView.loadUrl(BASE_URL + "/shopping-list/shared/" + listId + SORT_QUERY[sortIdx]);
        handler.postDelayed(pollRunnable, 1500);
    }

    private static String decodeJsString(String result) {
        if (result == null || "null".equals(result)) return null;
        try {
            Object v = new JSONTokener(result).nextValue();
            return v instanceof String ? (String) v : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void onListData(String json) {
        busy = false;
        handler.removeCallbacks(pollRunnable);
        try {
            JSONObject ld = new JSONObject(json);
            String id = ld.optString("id", "");
            String name = ld.optString("name", "HEB List");
            JSONObject itemPage = ld.optJSONObject("itemPage");
            JSONArray arr = itemPage != null ? itemPage.optJSONArray("items") : new JSONArray();
            if (arr == null) arr = new JSONArray();
            boolean categorySort = "category".equals(ListStore.getSort(this));
            Map<String, Boolean> checks = ListStore.getChecks(this, id);
            List<Item> items = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject raw = arr.optJSONObject(i);
                if (raw == null) continue;
                Item it = new Item();
                it.id = raw.optString("id", "");
                JSONObject product = raw.optJSONObject("product");
                String nm = product != null ? product.optString("fullDisplayName", "") : "";
                if (nm.isEmpty()) nm = raw.optString("genericName", "");
                if (nm.isEmpty()) nm = "Item";
                it.name = nm;
                String loc = "";
                if (product != null) {
                    JSONObject pl = product.optJSONObject("productLocation");
                    if (pl != null) loc = pl.optString("location", "");
                }
                it.location = loc;
                it.group = categorySort ? raw.optString("groupHeader", "") : "";
                it.qty = raw.optInt("quantity", 1);
                it.checked = raw.optBoolean("checked", false);
                Boolean local = checks.get(it.id);
                if (local != null) it.checked = local;
                items.add(it);
            }
            List<String> ids = new ArrayList<>();
            for (Item it : items) ids.add(it.id);
            ListStore.setLastList(this, id, name, ids);
            urlInput.setText(BASE_URL + "/shopping-list/shared/" + id);
            pushList(name, items);
        } catch (Exception e) {
            Log.e(TAG, "parse list", e);
            setStatus("Failed to parse the list: " + e);
        }
    }

    // ---------------------------------------------------------------- push

    private void pushList(String name, List<Item> items) {
        String target = PebbleBridge.phoneAppPackage(this);
        Log.i(TAG, "pushList: " + items.size() + " items -> " + target);
        if (target == null) {
            setStatus("Loaded " + items.size() + " items, but no Pebble phone app is installed.");
            return;
        }
        PebbleBridge.startWatchApp(this);
        String listName = trunc(name, LISTNAME_MAX);
        int n = items.size();
        PebbleBridge.send(this, new PebbleBridge.Dict()
                .uint(PebbleBridge.KEY_APP_LIST_BEGIN, 1)
                .uint(PebbleBridge.KEY_APP_ITEM_COUNT, n)
                .string(PebbleBridge.KEY_APP_LIST_NAME, listName));
        setStatus("Sending " + n + " items to the watch…");
        for (int i = 0; i < n; i++) {
            final int fi = i;
            final Item it = items.get(i);
            handler.postDelayed(() -> PebbleBridge.send(ShareActivity.this, new PebbleBridge.Dict()
                    .uint(PebbleBridge.KEY_APP_ITEM_INDEX, fi)
                    .string(PebbleBridge.KEY_APP_ITEM_NAME, trunc(it.name, NAME_MAX))
                    .string(PebbleBridge.KEY_APP_ITEM_LOCATION, trunc(it.location, LOC_MAX))
                    .uint(PebbleBridge.KEY_APP_ITEM_CHECKED, it.checked ? 1 : 0)
                    .uint(PebbleBridge.KEY_APP_ITEM_QTY, it.qty)
                    .string(PebbleBridge.KEY_APP_ITEM_GROUP, trunc(it.group, GROUP_MAX))),
                    (long) MS_PER_MESSAGE * (i + 1));
        }
        handler.postDelayed(() -> {
            PebbleBridge.send(ShareActivity.this, new PebbleBridge.Dict()
                    .uint(PebbleBridge.KEY_APP_END_OF_LIST, 1)
                    .uint(PebbleBridge.KEY_APP_LIST_FLAGS, 0)
                    .uint(PebbleBridge.KEY_APP_STATUS, PebbleBridge.ST_READY));
            setStatus("Sent " + n + " items to the watch (" + listName + ").");
        }, (long) MS_PER_MESSAGE * (n + 1));
    }

    private static final class PageLogger extends WebViewClient {
        @Override public void onPageFinished(WebView view, String url) {
            Log.i(TAG, "page finished: " + url);
            view.evaluateJavascript(
                    "(function(){try{return JSON.stringify({title:document.title," +
                    "next:!!document.getElementById('__NEXT_DATA__')});}catch(e){return '';}})()",
                    r -> Log.i(TAG, "page info: " + r));
        }

        @Override public void onReceivedError(WebView view, android.webkit.WebResourceRequest req,
                                              android.webkit.WebResourceError err) {
            Log.i(TAG, "page error " + err.getErrorCode() + ": " + err.getDescription() + " @ " + req.getUrl());
        }

        @Override public void onReceivedHttpError(WebView view, android.webkit.WebResourceRequest req,
                                                  android.webkit.WebResourceResponse resp) {
            Log.i(TAG, "http error " + resp.getStatusCode() + " @ " + req.getUrl());
        }

        @SuppressWarnings("deprecation")
        @Override public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler,
                                                  android.net.http.SslError error) {
            Log.i(TAG, "ssl error: " + error.getPrimaryError() + " @ " + error.getUrl());
            handler.cancel();
        }
    }

    private static final class SortListener implements AdapterView.OnItemSelectedListener {
        private final android.content.Context ctx;
        SortListener(android.content.Context ctx) { this.ctx = ctx; }
        @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
            ListStore.setSort(ctx, SORT_VALUES[pos]);
        }
        @Override public void onNothingSelected(AdapterView<?> parent) {}
    }

    private static String trunc(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) : s;
    }
}
