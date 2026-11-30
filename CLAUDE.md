# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project

Synergic POS (offline) — a single-module Android point-of-sale app (`:app`, package `com.example.synergic_pos_offline`) for Indian retail/grocery and restaurant shops. All data lives in a local SQLite database on the till; there is no backend dependency for day-to-day billing. Kotlin, minSdk 24, compile/target SDK 37, Java 11, AGP 9 with a version catalog in [gradle/libs.versions.toml](gradle/libs.versions.toml).

## Commands

Run from the repo root (Windows: `.\gradlew.bat`, Git Bash: `./gradlew`).

```
./gradlew assembleDebug                 # debug APK
./gradlew assembleRelease               # release APK (signed only if keystore.properties + .jks exist; unsigned otherwise)
./gradlew installDebug                  # install on connected device/emulator
./gradlew testDebugUnitTest             # JVM unit tests (app/src/test)
./gradlew connectedDebugAndroidTest     # instrumented tests (app/src/androidTest) – needs a device/emulator
./gradlew lint
```

Single test:

```
./gradlew testDebugUnitTest --tests "com.example.synergic_pos_offline.utils.CartMathTest"
./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.example.synergic_pos_offline.utils.BillReceiptRendererTest
```

Unit tests in `app/src/test` cover pure logic (cart math, GST, rounding, amount-in-words, etc.). Anything touching the database, layouts, or receipt rendering is an instrumented test in `app/src/androidTest` (DAO tests, migration tests, renderer tests via `launchFragmentInContainer`).

## Architecture

**Single activity + fragments.** [MainActivity.kt](app/src/main/java/com/example/synergic_pos_offline/MainActivity.kt) owns the global header bar, the navigation drawer (sidebar leaves are opened by title string in `handleLeaf`), double-back-to-exit, the auto-backup watch, and starts the Mobile Reports service. Every screen is a Fragment in `fragments/` with XML layouts in `res/layout` (Compose is on the classpath but the UI is View-based). The UI is light-only — night mode is forced off.

**Database: hand-written SQLite, no Room.** [DatabaseHelper.kt](app/src/main/java/com/example/synergic_pos_offline/database/DatabaseHelper.kt) is a singleton `SQLiteOpenHelper` (`DatabaseHelper.getInstance(context)`) holding the whole schema as SQL strings. Table names are constants in `Tables`; `md_*` = master tables, `td_*` = transaction tables (masters are created first so FKs resolve). Each feature/report has its own `*Dao` class in `database/` that runs raw SQL against it.

Schema change rules (important — this app runs on shop devices holding real data):
- Two migration paths exist: versioned steps in `onUpgrade` (bump `DATABASE_VERSION`), and idempotent `addColumnIfMissing` / `CREATE ... IF NOT EXISTS` heals in `onOpen` that run on every open.
- Migrations must only **add** (columns, tables, widened CHECKs) and must be safe to re-run. `onDowngrade` deliberately accepts a newer database as-is, which is only safe because nothing is ever dropped or narrowed. Never wipe/recreate.
- Foreign keys are off during `onUpgrade` (set in `onConfigure`) so parent tables can be rebuilt, then re-enabled in `onOpen`.
- Migration behaviour is covered by androidTest `*MigrationTest` classes.

**Session / roles.** `utils/SessionManager` holds the signed-in `models/User` (ADMIN vs. other roles, `hasPermission(feature)`), persisted to SharedPreferences.

**Billing modes.** The same code serves grocery/retail (`PosBillingFragment`, `CartFragment`, `CheckoutFragment`), restaurant (tables, sections, waiters, KOTs, running orders — `RestaurantOrdersFragment`, `RestaurantCheckoutFragment`), and a Calculator mode. Shared money logic lives in `utils/` (`CartMath`, `GstCalculator`, `BillRounding`, `SplitPayment`, etc.).

**Receipts and printing.** Receipts are drawn as Android Views/Bitmaps by `utils/*Renderer` classes (`BillReceiptRenderer` draws both grocery and restaurant bills), then sent either to the system print service (`ReceiptPrinter`) or rasterised to an ESC/POS thermal printer. Printer stack:
- `ThermalPrinter` — ESC/POS over WiFi/LAN (TCP 9100), Bluetooth or USB via the vendor `ESC_SDK_V1.24.04.jar` (+ `.so` files in `src/main/jniLibs`). All calls block — keep them off the main thread; connections open per job.
- `PosSdkPrinter` — alternative engine using `posprinterconnectandsendsdk.jar` (RPT-260IV etc.). `PrinterEngine` picks STANDARD vs POS_SDK per printer (AUTO routes by USB vendor id; Hoin HOP-E801 always STANDARD).
- `TscPrinter` / `TsplLabel` — TSC label printer (barcode labels) via `tscsdk.jar`; TSPL, not ESC/POS.
- Printers per purpose (BILL / KOT / BARCODE) are configured in `md_printer` and `md_operating_printer` (`PrinterDao`, `OperatingPrinterDao`).
- Vendor SDKs are local jars in `app/libs/` (no Maven artifacts).

**Mobile Reports (`lanreport/`).** A NanoHTTPD server (`ReportServer`, run by `LanReportService`) lets phones on the shop LAN read report JSON, PIN-paired via `LanPairing`. Read-only GET except `POST /api/tables/settle` (restaurant table settlement). `EventSocketServer`/`TableEvents` push table updates.

**Other notable utils:** auto/manual DB backup & restore, CSV/XLSX product & stock bulk import/export (`ProductBulkImporter`, `StockBulkImporter`, `Xlsx`), USB weighing scales (`UsbScaleManager`, `usb-serial-for-android`), UPI QR on bills (`UpiQr`, zxing), regional-language product names and print-language transliteration (`ProductName`, `Transliterator`, `md_product_names`).

## Conventions

- Code comments explain *why* in prose, often at length, with the shop/operator consequence of getting it wrong. Follow that style when changing non-obvious behaviour, and read the existing comment before changing such code.
- `keystore.properties`, `*.jks`, and `local.properties` are gitignored and must not be committed.
