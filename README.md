# TextileWhiteness

Android-приложение (Kotlin, Camera2): белизна текстиля по формуле CIE, режимы JPG и RAW, калибровка по эталону, экспорт в .xlsx.

## Сборка APK через GitHub
1. Создайте репозиторий и загрузите ВСЕ файлы проекта, включая папку `.github/workflows/`.
2. Вкладка **Actions** → «Android CI Build» запускается при push в `main`/`master` (или вручную: Run workflow).
3. После зелёной сборки откройте запуск → раздел **Artifacts** → `TextileWhiteness-debug-apk` (внутри `app-debug.apk`).
