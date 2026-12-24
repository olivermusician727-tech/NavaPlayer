# Localization notes (nothing is translated yet)

1. UI text is hard-coded in the .kt files. Move it to `app/src/main/res/values/strings.xml`, read it with `stringResource()` / `getString()`, and add `values-fa/strings.xml`.
2. Use format strings and plurals (`%1$s added`, `<plurals>` for minutes) instead of joining pieces.
3. Keep saved values (pref keys, mode numbers, screen keys) untranslated. Translate only what is shown or spoken.
4. For Persian, add `android:supportsRtl="true"` to the manifest and check the order of the transport buttons.
5. Help: add `app/src/main/assets/help_fa.html` with `lang="fa" dir="rtl"`. It is used automatically when the phone language is Persian.
