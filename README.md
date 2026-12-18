# CineMAX

Android TV / Leanback-приложение: каталог Filmix + Rezka-зеркала, ExoPlayer.
Полностью программный UI (папки `res/` нет — все view строятся в `Ui.kt`).

**Сборка:** JDK 17 + `gradlew :app:assembleDebug` (wrapper внутри, Gradle 8.7).
`local.properties` не включал — укажи свой SDK через `ANDROID_HOME`.

**Учётки:** в `FilmixApi.kt` и `Models.kt` — плейсхолдеры `YOUR_FILMIX_LOGIN` /
`YOUR_REZKA_PASSWORD` — подставь свои перед запуском.

Подробности — в `README_BUILD.md`.
