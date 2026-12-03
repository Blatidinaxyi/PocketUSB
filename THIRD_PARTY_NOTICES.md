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
  запись GPT и разбор метаданных ISO9660. [MIT](app/src/main/assets/licenses/fstool.txt).
- [XZ for Java 1.12](https://tukaani.org/xz/java.html) — декодирование XZ,
  [0BSD](app/src/main/assets/licenses/xz-java.txt). Gradle получает
  `org.tukaani:xz:1.12` из Maven Central.
- [Ventoy 1.1.18](https://github.com/ventoy/Ventoy/releases/tag/v1.1.18) — данные
  загрузчика скачиваются из официального релиза при создании загрузочной
  флешки. Исполняемые файлы установщика из архива на Android не запускаются.

## Подготовка установочного носителя Windows

- **libudfread 1.2.0** — чтение UDF. Правообладатели VLC authors и VideoLAN, автор Petri Hintukainen. Исходники доступны по LGPL-2.1-or-later. При распространении статически связанного обработчика применяется GPLv3 в соответствии с §3 LGPL-2.1. [Исходники VideoLAN](https://download.videolan.org/pub/videolan/libudfread/libudfread-1.2.0.tar.xz) · [LGPL](app/src/main/assets/licenses/libudfread.txt).
- **wimlib 1.14.5** — разбиение WIM. Автор Eric Biggers и участники wimlib. Для встроенной копии используется GPL-3.0 из предложенных автором вариантов. Сборка без FUSE и NTFS-3G. [Исходники wimlib](https://wimlib.net/downloads/wimlib-1.14.5.tar.gz) · [Уведомление](app/src/main/assets/licenses/wimlib.txt) · [GPLv3](app/src/main/assets/licenses/gpl-3.0.txt).
- **RustCrypto sha2 0.10.9** — SHA-256 при проверке файлов. Доступен по MIT или Apache-2.0. [Исходники](https://github.com/RustCrypto/hashes) · [MIT](app/src/main/assets/licenses/sha2.txt).

Версии, SHA-256 архивов и флаги сборки зафиксированы в [native/media/build.py](native/media/build.py). Для libudfread скрипт убирает предположение о нулевом номере физического раздела UDF, сохраняя проверку соответствия карте тома. Для wimlib он применяет совместимую с Clang проверку смещения полей и заменяет недоступную на Android API 26–27 функцию glob для неиспользуемого API ссылок по шаблону. Исходники этих изменений входят в PocketUSB.

Rufid, Rufus и WoeUSB использовались как источники сведений о разметке и обработке WIM. EtchDroid и balenaEtcher рассматривались для сравнения методов проверки записи. [Rufid](https://github.com/GPLaider/rufid) · [Rufus](https://github.com/pbatard/rufus) · [WoeUSB](https://github.com/WoeUSB/WoeUSB) · [EtchDroid](https://github.com/EtchDroid/EtchDroid) · [balenaEtcher](https://github.com/balena-io/etcher).
