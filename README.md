<p align="center">
  <img src="app/src/main/res/drawable-nodpi/pocket_logo.png" width="132" alt="Логотип PocketUSB">
</p>

<h1 align="center">PocketUSB</h1>

<p align="center">Виртуальная USB-флешка и загрузочный Ventoy прямо на Android.</p>

PocketUSB создаёт образы флешек в памяти телефона. Подключи телефон к компьютеру по USB, и совместимая прошивка представит образ как внешний накопитель. Файлы можно добавлять с телефона. Для установки Windows или Linux можно подготовить загрузочную флешку Ventoy и положить в неё ISO.

USB-движок использует код [MSD 2.7](https://github.com/chenxiaolong/MSD/tree/v2.7) Эндрю Ганнерсона. Он входит в APK. Достаточно уже настроенного root-доступа, отдельный модуль MSD устанавливать не нужно.

[Совместимость](#совместимость) · [Как пользоваться](#как-пользоваться) · [Сборка](#сборка) · [Лицензия](#лицензия)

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

## Как пользоваться

### Первый запуск

APK можно собрать по инструкции ниже. Если сборка GitHub Actions уже прошла, скачай архив **PocketUSB-debug** в **Actions → Android CI → Artifacts**.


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

### Загрузочная флешка Ventoy

1. Нажми **Загрузочная Ventoy** и выбери размер с запасом под ISO.
2. Выбери ISO Windows или Linux с телефона. При первом создании нужен интернет для скачивания Ventoy.
3. Подключи готовую флешку по USB. Для запуска Ventoy выбери режим **Только чтение** или **Чтение и запись**.
4. Перезагрузи компьютер, выбери USB-накопитель в его загрузочном меню, затем выбери ISO в меню Ventoy.

## Сборка

### Windows x64

Скачай и распакуй исходники. Из корня проекта запусти `Build-APK.cmd`. Скрипт установит локальные инструменты сборки при первом запуске, соберёт движок для двух ARM-архитектур, запустит модульные тесты и положит `PocketUSB-debug.apk` рядом со скриптом. Вывод сохраняется в `build-local.log`. При первом скачивании Android SDK менеджер может запросить согласие с лицензиями.

### Linux x86-64

Нужны JDK 17, Gradle 8.9, Rust через rustup и Android SDK с платформой 35, Build Tools 35.0.0 и NDK 27.2.12479018. Задай `ANDROID_HOME` и выполни из корня проекта.

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi
ndk_bin="$ANDROID_HOME/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ndk_bin/aarch64-linux-android26-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$ndk_bin/armv7a-linux-androideabi26-clang"

cargo build --locked --manifest-path native/Cargo.toml --release \
  --target aarch64-linux-android --target armv7-linux-androideabi
mkdir -p app/src/main/jniLibs/arm64-v8a app/src/main/jniLibs/armeabi-v7a
cp native/target/aarch64-linux-android/release/pocketusb-engine \
  app/src/main/jniLibs/arm64-v8a/libpocketusb.so
cp native/target/armv7-linux-androideabi/release/pocketusb-engine \
  app/src/main/jniLibs/armeabi-v7a/libpocketusb.so
gradle :app:testDebugUnitTest :app:assembleDebug
```

APK появится в `app/build/outputs/apk/debug/app-debug.apk`. [Конфигурация Android CI](.github/workflows/android.yml) использует те же целевые архитектуры и проверяет, что оба движка попали в APK.

## Как сообщить о проблеме

Укажи модель телефона, версию Android и прошивки, архитектуру и root-менеджер. Приложи отчёт из **Настройки → Устройство → Состояние устройства** и опиши, что видел компьютер после подключения. Журнал операций находится в **Настройки → Поддержка**. Перед публикацией убери из журнала личные имена файлов и пути.

## Лицензия

PocketUSB распространяется по [GPL-3.0-only](LICENSE). Исходный проект доступен на GitHub как [chenxiaolong/MSD](https://github.com/chenxiaolong/MSD). Изменения в USB-движке, лицензии зависимостей и сведения о Ventoy перечислены в [уведомлениях о сторонних компонентах](THIRD_PARTY_NOTICES.md).

