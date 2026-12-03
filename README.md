<p align="center">
  <img src="app/src/main/res/drawable-nodpi/pocket_logo.png" width="132" alt="Логотип PocketUSB">
</p>

<h1 align="center">PocketUSB</h1>

<p align="center">Виртуальная USB-флешка, Windows, Linux и Ventoy на Android.</p>

PocketUSB создаёт образы флешек в памяти телефона. Совместимое Android-устройство с root представляет IMG компьютеру как USB-накопитель. Приложение умеет готовить установочную флешку Windows из ISO или создавать флешку Ventoy для запуска Windows и Linux.

USB-движок использует код [MSD 2.7](https://github.com/chenxiaolong/MSD/tree/v2.7) Эндрю Ганнерсона. Он входит в APK. Достаточно уже настроенного root-доступа, отдельный модуль MSD устанавливать не нужно.

[Релизы](https://github.com/Blatidinaxyi/PocketUSB/releases) · [История изменений](CHANGELOG.md) · [Совместимость](#совместимость) · [Сборка](#сборка) · [Дисклеймер](#дисклеймер) · [Лицензия](#лицензия)

## Скриншоты

<table>
  <tr>
    <th>Первый запуск</th>
    <th>Главная</th>
    <th>Диагностика</th>
  </tr>
  <tr>
    <td><img src="docs/screenshots/welcome.png" width="230" alt="Приветствие PocketUSB и начало настройки"></td>
    <td><img src="docs/screenshots/home.png" width="230" alt="Создание обычной флешки и загрузочной Ventoy"></td>
    <td><img src="docs/screenshots/diagnostics.png" width="230" alt="Проверка root, USB и доступа к файлам"></td>
  </tr>
</table>

## Возможности

- **Обычная флешка.** Создание образа IMG с FAT32 и подключение его как USB-накопителя.
- **Загрузочная Ventoy.** PocketUSB скачивает загрузчик, проверяет SHA-256 архива и готовит флешку с разделом exFAT. Выбранные ISO можно добавлять при создании или позже.
- **Загрузочная Windows.** Экспериментальный режим для Windows 10 и 11 x64 на UEFI. PocketUSB извлекает файлы ISO9660 или UDF в IMG с GPT и FAT32, при необходимости разбивает `install.wim` и перечитывает записанные файлы для проверки SHA-256.
- **Прямая запись образа.** Побайтовая запись гибридных ISO и загрузочных IMG с дисковой разметкой. Сохраняет загрузчик и таблицу разделов, затем сравнивает SHA-256 результата.
- **Файлы внутри IMG.** Просмотр имён и размеров, проверка занятого и свободного места, добавление, замена, открытие и сохранение файлов.
- **Готовые образы.** ISO и IMG можно добавить вручную. Для USB доступны режимы чтения и записи, только чтения и CD-ROM там, где формат образа подходит.
- **Проверка устройства.** Диагностика root, доступа к файлам, USB ConfigFS и поддержки USB Mass Storage. Отчёт можно скопировать.

## Совместимость

| Устройство | Требования и статус |
| --- | --- |
| Android 11 и новее | ARM64 или 32-битный ARMv7. Основное тестирование выполнено на POCO X7 Pro с Android 16 и KernelSU. |
| Android 8–10 | ARM64 или 32-битный ARMv7. APK и нативный движок собираются для API 26. Совместимость с конкретными старыми телефонами пока экспериментальная. |
| Android 7 и старее, x86/x86_64 | Эти версии и архитектуры в текущую сборку не входят. |

Для USB нужен **root**, USB ConfigFS с конфигурацией `/config/usb_gadget/g1/configs/b.1`, доступный USB-контроллер и поддержка `CONFIG_USB_CONFIGFS_MASS_STORAGE` в ядре. Проверка запускается в мастере и доступна после него в **Настройки → Устройство → Состояние устройства**. Совместимость зависит от прошивки и ядра. SELinux может оставаться в режиме Enforcing.

Прямая подготовка установщика Windows требует совместимого ISO и ПК с UEFI x64. Режим использует GPT и FAT32. Для Windows 7 и других Windows с Legacy BIOS можно попробовать Ventoy. Старые установочные ISO Windows XP можно подключить как CD-ROM, если ПК поддерживает загрузку с USB CD-ROM в режиме Legacy BIOS. Возможность загрузки и установки зависит от образа, прошивки ПК и доступных драйверов.

Если Android сбрасывает конфигурацию USB, PocketUSB может один раз восстановить подключение в открытом приложении при обнаружении USB-питания. Если прошивка по-прежнему оставляет USB в режиме зарядки, выбери **Передача файлов** в системном USB-уведомлении и повтори подключение образа.

## Как пользоваться

### Первый запуск

Открой [GitHub Releases](https://github.com/Blatidinaxyi/PocketUSB/releases) и выбери один APK:

| Файл | Устройство |
| --- | --- |
| `PocketUSB-*-universal.apk` | ARM64 и ARMv7. Подходит, если архитектура неизвестна. |
| `PocketUSB-*-arm64-v8a.apk` | Android с поддержкой 64-битного ARM. |
| `PocketUSB-*-armeabi-v7a.apk` | Android с поддержкой 32-битного ARMv7. |

Все варианты требуют Android 8.0 или новее. Возможность подключения телефона как USB-накопителя зависит от root и поддержки USB Mass Storage в ядре. Сверить загруженный APK можно по `SHA256SUMS.txt` из релиза.


1. Установи APK на телефон, где уже настроен root.
2. Разреши доступ к файлам и предоставь PocketUSB root в своём менеджере.
3. Дождись результата проверки устройства и перейди на главную.

### Обычная флешка

1. Нажми **Обычная флешка**, задай имя и размер.
2. Открой созданный накопитель и нажми **Добавить файл**, если хочешь скопировать файлы с телефона.
3. Подключи телефон кабелем для передачи данных. Открой флешку в PocketUSB и нажми **Подключить по USB**.
4. Выбери **Чтение и запись**, чтобы менять файлы с компьютера, или **Только чтение**, чтобы защитить содержимое.
5. Перед редактированием файлов с телефона безопасно извлеки накопитель на компьютере и отключи его в PocketUSB.

Для FAT32 один файл должен быть меньше 4 ГиБ. Виртуальные флешки хранятся в **Файлы → Внутренняя память → PocketUSB** как отдельные `.img`. Действие **Убрать из списка** сохраняет исходный файл на телефоне.

### Загрузочная флешка Windows

1. Скопируй установочный ISO Windows 10 или 11 x64 в память телефона. Предпочтителен неизменённый образ Microsoft.
2. Открой **Загрузочная флешка** и выбери ISO. PocketUSB проверит структуру образа и предложит способ подготовки. Чтобы сменить его, открой **Способ подготовки**. Для прямой подготовки Windows оставь размер **Авто** или введи размер от 1 до 200 ГиБ.
3. Нажми **Создать установочную флешку**. После анализа PocketUSB покажет размер IMG и временное место для WIM. Если `install.wim` занимает 4 ГиБ или больше, приложение разобьёт его на `sources/install.swm`, `install2.swm` и последующие части. Для этого этапа нужно дополнительное место примерно на две копии WIM. Провайдер без произвольного чтения также потребует временную копию ISO.
4. Дождись проверки. Приложение покажет этап, обработанный объём, скорость и оценку оставшегося времени. При разрешённых уведомлениях доступна отмена и из уведомления.
5. Подключи телефон кабелем передачи данных, открой созданный IMG и выбери **Подключить по USB → Только чтение**. В загрузочном меню компьютера выбери UEFI-запись USB-накопителя. Оставь телефон подключённым, пока Windows Setup читает файлы.

WinPE читает распакованные файлы напрямую из FAT32. Поддерживаются `install.wim`, `install.esd` меньше 4 ГиБ и полные наборы `install*.swm`. Слишком большой ESD, неполный набор SWM и WIM с отдельным неделимым ресурсом, превышающим лимит FAT32, выдают ошибку. Отмена удаляет незавершённый IMG и временные файлы. Если Android принудительно завершил приложение, очистка выполняется при следующем запуске создания Windows USB.

Если стандартные файлы UEFI отсутствуют, PocketUSB ищет загрузчик и BCD в альтернативных путях ISO, во встроенном EFI-образе El Torito и в `sources/boot.wim`. Для стандартного установочного `boot/BCD` с путём к `sources/boot.wim` PocketUSB может адаптировать путь к `winload` в копии BCD для UEFI. Журнал указывает источник файлов загрузки. [Параметры Oscdimg](https://learn.microsoft.com/windows-hardware/manufacture/desktop/oscdimg-command-line-options) · [Файлы загрузки WinPE](https://ipxe.org/appnote/wimboot_architecture).

Формат подготовки основан на инструкции Microsoft по переносу файлов установщика на FAT32 и использованию разделённого WIM. [Документация Microsoft](https://learn.microsoft.com/en-us/windows-hardware/manufacture/desktop/install-windows-from-a-usb-flash-drive?view=windows-11).

### Загрузочная флешка Linux / RAW

1. Открой **Загрузочная флешка** и выбери оригинальный гибридный ISO дистрибутива или готовый загрузочный IMG с дисковой разметкой MBR/GPT. Для такого образа приложение выберет **Прямая запись образа**.
2. Задай имя и нажми **Записать образ**. Готовый IMG займёт столько же места, сколько исходный файл. При необходимости PocketUSB временно скопирует исходник для чтения.
3. Подключи готовый IMG **как USB-диск только для чтения** и выбери его в меню загрузки компьютера.

Режим сохраняет возможности загрузки исходного образа. Для ISO, предназначенного только для оптического диска, можно попробовать Ventoy. Для обычного установочного ISO Windows используй **Загрузочная Windows**. [Гибридные образы Debian](https://www.debian.org/CD/faq/).

### Загрузочная флешка Ventoy

1. Нажми **Загрузочная флешка**. После выбора ISO можно назначить Ventoy в **Способ подготовки**. Для пустого накопителя нажми **Подготовить Ventoy без образа**. Выбери размер с запасом под ISO.
2. Выбери ISO Windows или Linux с телефона. При первом создании нужен интернет для скачивания Ventoy.
3. Подключи готовую флешку по USB. Для запуска Ventoy выбери режим **Только чтение** или **Чтение и запись**.
4. Перезагрузи компьютер, выбери USB-накопитель в его загрузочном меню, затем выбери ISO в меню Ventoy.

## Сборка

### Windows x64

Установи Python 3.12 или новее с Windows Launcher (`py.exe`). Скачай и распакуй исходники, затем запусти `Build-APK.cmd`. Скрипт скачает локальные инструменты сборки и проверенные по SHA-256 исходники нативных библиотек, запустит тесты и положит `PocketUSB-debug.apk` рядом со скриптом. Вывод сохраняется в `build-local.log`. При первом скачивании Android SDK менеджер может запросить согласие с лицензиями. [Python для Windows](https://www.python.org/downloads/windows/).

### Linux x86-64

Нужны JDK 17, Gradle 8.9, Python 3.12+, Rust через rustup и Android SDK с платформой 35, Build Tools 35.0.0 и NDK 27.2.12479018. Задай `ANDROID_HOME` и выполни из корня проекта.

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi
ndk="$ANDROID_HOME/ndk/27.2.12479018"
ndk_bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
python3 native/media/build.py --ndk "$ndk"
cargo test --lib --locked --manifest-path native/Cargo.toml
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ndk_bin/aarch64-linux-android26-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$ndk_bin/armv7a-linux-androideabi26-clang"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

cargo build --locked --manifest-path native/Cargo.toml --release --features media-native \
  --target aarch64-linux-android --target armv7-linux-androideabi
mkdir -p app/src/main/jniLibs/arm64-v8a app/src/main/jniLibs/armeabi-v7a
cp native/target/aarch64-linux-android/release/pocketusb-engine \
  app/src/main/jniLibs/arm64-v8a/libpocketusb.so
cp native/target/armv7-linux-androideabi/release/pocketusb-engine \
  app/src/main/jniLibs/armeabi-v7a/libpocketusb.so
cp native/target/aarch64-linux-android/release/pocketusb-windows \
  app/src/main/jniLibs/arm64-v8a/libpocketusb_windows.so
cp native/target/armv7-linux-androideabi/release/pocketusb-windows \
  app/src/main/jniLibs/armeabi-v7a/libpocketusb_windows.so
gradle :app:testDebugUnitTest :app:assembleDebug
```

Универсальная сборка и APK для каждой ARM-архитектуры появятся в `app/build/outputs/apk/debug/`. Android CI проверяет наличие USB-движка и обработчика Windows в APK. [Конфигурация Android CI](.github/workflows/android.yml).

## Проверки Windows USB

Модульные тесты Rust проверяют разметку и повторное открытие GPT/FAT32, перенос WIM и ESD, отказы для повреждённого ISO, чужой архитектуры и нехватки места, а также работу Ventoy и обычных IMG. Linux-проверка дополнительно запускает собранный обработчик на ISO9660 и UDF. Для неё нужны `genisoimage` и `wimlib-imagex`.

~~~sh
python3 native/media/build.py --host
cargo build --release --locked --manifest-path native/Cargo.toml --features media-native --bin pocketusb-windows
python3 tests/windows-media-smoke.py native/target/release/pocketusb-windows
~~~

Для проверки разбиения добавь `--large-wim` при наличии 25 ГиБ свободного места в каталоге временных файлов. На реальном телефоне и ПК отдельно проверь отмену во время записи, повторное подключение IMG и полную установку Windows 10 и 11 x64. После перехода из UEFI в WinPE установочный том должен по-прежнему читаться.

## Как сообщить о проблеме

Укажи модель телефона, версию Android и прошивки, архитектуру и root-менеджер. Приложи отчёт из **Настройки → Устройство → Состояние устройства** и опиши, что видел компьютер после подключения. Журнал операций находится в **Настройки → Поддержка**. Перед публикацией убери из журнала личные имена файлов и пути.

Если установщик Windows запустился, но потерял доступ к флешке, укажи, появился ли USB-накопитель в UEFI и на каком шаге он пропал. Через **Shift + F10** в Windows Setup можно запустить `diskpart`, затем выполнить `list disk` и `list volume` для диагностики. После выхода из DiskPart проверь наличие `sources\boot.wim` и `sources\install.wim`, `install.esd` или `install.swm` на букве установочного тома. Запиши код ошибки и состояние USB на телефоне. Такой сбой может происходить при смене USB-драйвера между прошивкой ПК и WinPE.

## Дисклеймер

PocketUSB предоставляется «как есть» без гарантий в пределах, допускаемых применимым правом. Поддержка USB Mass Storage и поведение загрузки зависят от телефона, ядра, кабеля и прошивки ПК. Перед установкой Windows сделай резервную копию важных данных и проверь, какой диск выбран в установщике. Удаление или форматирование разделов в Windows Setup может уничтожить данные на компьютере. Подключение образа с правом записи позволяет ПК менять его содержимое. Windows и установочные ISO распространяются Microsoft на её условиях. PocketUSB не связан с Microsoft, Rufus или Ventoy.

## Лицензия

PocketUSB распространяется по GPL-3.0-only. Изменения в USB-движке и сведения о зависимостях приведены в отдельных уведомлениях. [Лицензия](LICENSE) · [Уведомления о сторонних компонентах](THIRD_PARTY_NOTICES.md).

