# Degrade Camera (Android)

Камера: снимок -> тот же алгоритм деградации, что в `../degrade.py` -> сохранение
в `Pictures/Degrade`. Оригинал нигде не сохраняется.

Сборка APK:
- GitHub: Actions -> "Build APK" -> Run workflow -> артефакт `degrade-camera-debug`.
- Локально: `./gradlew assembleDebug` (нужны JDK 17 и Android SDK 36),
  APK: `app/build/outputs/apk/debug/app-debug.apk`.

Параметры эффекта — константы вверху `Degrader.kt` (совпадают с PROFILE в degrade.py).
