# Статус проверки сборки

Исходники клонированы из https://github.com/SPalu4/CineMAX. Изменения проверены `git diff --check`.

Сборка APK в текущем окружении не завершилась: Gradle 8.7 загрузился, но Maven Central отклонил TLS handshake при скачивании `org.jetbrains.kotlin:kotlin-gradle-plugin:1.9.22` (`Received fatal alert: handshake_failure`). В среде также отсутствует настроенный Android SDK. Поэтому готовый APK здесь не получен, и сборка не может считаться проверенной.

На машине с JDK 17, Android SDK 34 и сетевым доступом к Google Maven/Maven Central выполните `./gradlew :app:assembleDebug`.

После добавления настроек и Keystore-хранилища повторная сборка в этом окружении по-прежнему заблокирована сетевой TLS-ошибкой Maven Central и отсутствием Android SDK.
