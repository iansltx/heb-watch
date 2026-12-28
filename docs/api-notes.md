# HEB shared shopping list — reverse engineering notes

Findings from reverse engineering `https://www.heb.com/shopping-list/shared/<uuid>`
(captured 2026-09-06 via a real Chrome session).

## Surface

`www.heb.com` is a Next.js (pages router) app behind Imperva (Incapsula) bot protection.

* Plain HTTP clients (curl, python) **can** reach `https://www.heb.com/graphql` — the
  endpoint is not hard-gated on page-load WAF rules — but repeated non-browser traffic
  from one IP gets flagged with `502 Bad Gateway` + an injected `/_Incapsula_Resource`
  sensor script. Page routes (`/shopping-list/...`) are more aggressively protected
  (hard block pages for curl; `401 errorCode 15` for headless Chrome).
* Static assets (`cx.static.heb.com/_next/...`) are not protected and can be fetched freely.
* On-device behavior (iOS WebView / PebbleKit JS XHR) still needs to be verified — the
  app is designed to fail gracefully and surface the error.

## Data API

GraphQL gateway: `POST https://www.heb.com/graphql`

* Supports **arbitrary full query text** — APQ (`persistedQuery` sha256 hashes) is used
  by the site, but the gateway also executes ad-hoc queries, so we ship a minimal query
  instead of replaying the site's 4KB document.
* Introspection is disabled (`INTROSPECTION_DISABLED`), but validation errors leak full
  input type definitions (useful for probing).
* The browser sends `Content-Type: application/json`; no cookies needed for public
  shared lists.

### Query (used by this app)

```graphql
query getSharedList($input: GetShoppingListInputV2!) {
  getShoppingListV2(input: $input) {
    ... on ShoppingListV2 {
      id
      name
      totalItemCount
      itemPage {
        thisPage { totalCount page size sort sortDirection }
        items {
          id
          checked
          quantity
          groupHeader
          ... on ProductShoppingListItemV2 {
            product {
              fullDisplayName
              productLocation { location }
            }
          }
          ... on GenericShoppingListItemV2 { genericName }
        }
      }
    }
    ... on ShoppingListErrorV2 { code title message }
  }
}
```

Variables (schema: `GetShoppingListInputV2 { id: ID!, page: ShoppingListItemPageInputV2 }`,
`ShoppingListItemPageInputV2 { page=0, size=5000, sort=CATEGORY, sortDirection=ASC }`):

```json
{"input": {"id": "<list-uuid>", "page": {"page": 0, "size": 5000, "sort": "CATEGORY", "sortDirection": "ASC"}}}
```

Sort enum (from heb.com's own shared-list bundle): `CATEGORY` (default),
`STORE_LOCATION`, `ALPHABETICAL`; `sortDirection` is `ASC`/`DESC` (the site's
"Aisle reversed" = STORE_LOCATION/DESC, "Z - A" = ALPHABETICAL/DESC). This app
exposes those five combinations through the `SortOrder` setting.

`page` is optional; defaults request the full dataset.

### Response shape

```json
{"data": {"getShoppingListV2": {
  "id": "...", "name": "Weekly Shopping List", "totalItemCount": 121,
  "itemPage": {"thisPage": {...}, "items": [
    {"id": "<item-uuid>", "checked": true, "quantity": 1, "groupHeader": "Bakery & bread",
     "product": {"fullDisplayName": "H-E-B Bakery ...", "productLocation": {"location": "In Bakery"}}}
  ]}}}}
```

Notes:

* `itemPage.thisPage.totalCount` was 108 while `totalItemCount` was 121 for the test list
  (server-side quirk — some items are not returned in the page; treat `items` as truth).
* `location` strings look like `Aisle 4`, `In Dairy on the Back Wall`, `In Produce`, etc.
* Items are an interface: `ProductShoppingListItemV2` (has `product`) or
  `GenericShoppingListItemV2` (has `genericName`).

## Check-off (marking items purchased)

* Items carry a persistent `checked` boolean, but **no mutation on the web gateway sets
  it**: `UpdateShoppingListItemInputV2 = {listId, itemId, genericName, note,
  quantityOrWeight, page}` — no `checked`. Brute-forced candidate mutation names
  (`checkOffItem`, `markItemPurchased`, ...) all 404. The web bundle contains no
  check-off mutation. The state is presumably managed by the H-E-B mobile app via a
  separate (undiscovered) API.
* The shared list page is **view-only** for guests ("To edit, copy to your lists");
  the site redirects guests to login when they try to interact.

**Conclusion:** server-side check-off is not reachable with the public API. This app
implements check-off locally on the phone (persisted per item id in PebbleKit JS
`localStorage`), merged over live server state on each refresh.

## Mock gateway for emulator testing

Any settings URL containing a UUID that is not `heb.com` is used verbatim as the
GraphQL endpoint (`endpointFor()` in `src/pkjs/index.js`).
`tools/mock-heb-graphql.py` serves the same response shape for emulator testing
(and honors the requested sort).

## WAF status update (Dec 2026)

Imperva's enforcement tightened since the original capture:

* Bare HTTP clients (incl. PebbleKit JS XHR, python/curl): `POST /graphql` returns
  `401` JSON `{"errorCode":"15", "description":"...ad blocker, antivirus software,
  VPN, or firewall...use the My H-E-B app", ...}` `x-iinfo` headers confirm Imperva.
* Requests with browser-like headers (`Referer`, Chrome UA, `Origin`, apollo client
  headers) get a `502` HTML sensor-challenge page (`/_Incapsula_Resource` script)
  — passing requires executing that JS, which pkjs cannot do.
* `GET /shopping-list/shared/<uuid>` (SSR page): `403` block page for bare clients
  and mobile UAs alike.
* A real Chrome session still works: the SSR page ships the whole list in
  `__NEXT_DATA__` at `props.pageProps.listData` (`id`, `name`, `totalItemCount`,
  `itemPage.items[]` with the same item shape as GraphQL), and the page honours
  the share-link query params `?sort=CATEGORY|STORE_LOCATION|ALPHABETICAL` and
  `&sortDirection=ASC|DESC` server-side.
* **Conclusion:** a bare phone-side XHR cannot pass; the browser-context route is
  the Android companion app (below), which loads the SSR page in a WebView and
  pushes the parsed items to the watch.

## My H-E-B Android app findings (v2.91.0.108 APK)

* The app is an Apollo GraphQL client. Its environment enum (obfuscated class
  `ima`) points production at **`https://api-edge.heb-ecom-api.hebdigital-prd.com/graphql`**
  (staging: `...hebdigital-stg.com`, cert: `...hebdigital-crt.com`), with OAuth
  client ids embedded (`l7xx...`, uuids).
* `api-edge` production is also behind Imperva: a bare POST from the Mac got the
  502 sensor page (the `crt` host is open — answers 200 with staging data, list
  not found for real ids). No luck there.
* The app has a shopping-list share flow
  (`com.heb.myheb.shoppinglist.sharelist.ui.ShareShoppingListBottomSheet`) that
  produces `https://www.heb.com/shopping-list/shared/<id>` links, and the
  shopping-list DTOs (`ShoppingListContext(shoppingListId=...)`,
  `AddShoppingListItemsInputV2(listId=...)`).
* Patching the app was evaluated and rejected: the share UI is Jetpack Compose
  (hard to patch in smali), a re-signed APK requires uninstall/reinstall and
  breaks store updates, the app bundles Firebase App Check + an integrity-check
  remote config (server-side enforcement unknown but plausible), and there is no
  App Check header on the HEB GraphQL client itself — the patch would need to
  reimplement the Core Devices PebbleKit broadcast protocol in smali to deliver
  anything to the watch. The companion app achieves the same outcome without
  touching the app.

## Android companion (share-target app)

`companion/` implements the share-target route. Findings that shaped it:

* The My H-E-B share sheet (`defpackage.gpr` in the decompiled APK) emits
  `ACTION_SEND`, `text/plain`, `EXTRA_TITLE` = list name, `EXTRA_TEXT` =
  `https://www.heb.com/shopping-list/shared/<uuid>` — no items or aisles.
* Loading that URL in a WebView gives a real browser context; the SSR page's
  `__NEXT_DATA__.props.pageProps.listData` carries every item with
  `product.fullDisplayName`, `product.productLocation.location` (aisle),
  `groupHeader`, `quantity`, `checked` — the same shape as GraphQL.
* The companion pushes those as AppMessages over the Core Devices app's
  PebbleKit broadcast protocol (JSON dialect), reusing
  the existing watch-app message keys (Begin/Item*/End). Toggles from the
  watch come back over `ACTION_RECEIVE` and are stored locally.
* Android WebView's UA carries a `; wv` token that Imperva treats as suspicious;
  the companion swaps in a UA derived from the WebView's own default UA with
  the WebView markers stripped (same device + engine version, no version
  mismatch).
* Emulator testing (Dec 2026): API 30 / 33 images (Chromium 83 / 105
  WebViews) and the current Android 16 image (WebView 133, engine-matched and
  stripped UAs both tried) all get H-E-B's HTTP 403 "Pardon Our Interruption"
  challenge loop from inside the emulator — Imperva detects the emulator
  environment. The pipeline itself was verified on the Android 16 emulator
  using the captured SSR page (108 items -> 110 AppMessage broadcasts; toggle
  receive + ACK + local-check merge).
* **Verified live on a Pixel 11 Pro (Android 17, WebView 159, Dec 2026):**
  the stripped-UA WebView passes the Imperva challenge, the shared list loads
  (126 items, sorts applied server-side) and the push reaches the watch.
  On first use the Core Devices app pops a permission prompt (PebbleKit
  messages from the companion); once approved it logs "Got outbound message"
  per AppMessage (~130 events for the 126-item push at the 120 ms pacing).
  Before approval it drops them with "PebbleKit not allowed for HEB List".

## Settings

* App settings page is generated locally by Clay (`@rebble/clay`) as a `data:` URI —
  no hosting required. Users paste the shared-list URL; the list id (`uuid`) is
  extracted with a regex and everything else is ignored.