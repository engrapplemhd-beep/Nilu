# Nilu Bill Pad for Android

This is the standalone native Android project for the Nilu bill/memo application. It matches the current Android app in the repository's `app/` module and works offline; documents, customers, and the owner account are stored in the app's private SQLite database.

The app supports bills, delivery challans, quotations, automatic numbering, item brand/origin, optional remarks, bill-only discounts, Yds units, customer address suggestions, document search/editing, image/PDF item OCR with editable review, PDF export, printing, and SQLite backup/restore. Printed documents use the Nilu identity, signature, amount-in-words box, and address/contact footer.

Open `android-app/` in Android Studio and build the `app` configuration. OCR uses Google ML Kit and may need an internet connection to download its recognition model the first time.

Push this repository to GitHub to build a debug APK with GitHub Actions, or run the workflow manually from the Actions tab. Download the `nilu-android-debug-apk` artifact from the completed workflow run.
