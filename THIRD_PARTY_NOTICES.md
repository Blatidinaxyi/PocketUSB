# Уведомления о сторонних компонентах

## MSD 2.7

Файлы USB-движка в `native/src` включают код [MSD 2.7](https://github.com/chenxiaolong/MSD/tree/v2.7).
Автор исходного кода — Andrew Gunnerson. Уведомления об авторских правах
сохранены в файлах. Код распространяется по [GPL-3.0-only](LICENSE).

В версии PocketUSB, подготовленной 29 ноября 2026 года, USB-логика MSD
адаптирована для вызова встроенной программы из Android-приложения с root.
Модуль MSD и его сервис для этой сборки не используются. Файлы
`native/src/main.rs` и `native/src/usb.rs` содержат изменения PocketUSB.
В `native/src/util.rs` сохранён исходный код MSD.

## Другие компоненты

- [fstool 0.5.0](https://github.com/KarpelesLab/fstool) — работа с FAT32 и exFAT,
  [MIT](app/src/main/assets/licenses/fstool.txt).
- [XZ for Java 1.12](https://tukaani.org/xz/java.html) — декодирование XZ,
  [0BSD](app/src/main/assets/licenses/xz-java.txt). Gradle получает
  `org.tukaani:xz:1.12` из Maven Central.
- [Ventoy 1.1.18](https://github.com/ventoy/Ventoy/releases/tag/v1.1.18) — данные
  загрузчика скачиваются из официального релиза при создании загрузочной
  флешки. Исполняемые файлы установщика из архива на Android не запускаются.