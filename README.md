# Route Air Bridge

**Звук Android-планшета в Bluetooth-наушники через GuliKit Route Air, когда сам Android с адаптером не справляется.**

Приложение для Android, которое заставляет USB-C Bluetooth-передатчик **GuliKit Route Air / Route Air Plus** работать на планшетах и телефонах на Snapdragon, где он определяется как «проводные наушники», но звука нет. Есть свой драйвер USB-звука, перенос всего системного звука, поддержка двух пар наушников одновременно и обычные кнопки громкости.

[English summary below](#english)

<p align="center"><img src="docs/main-screen.png" width="640" alt="Главный экран Route Air Bridge"></p>

---

## Для каких устройств

| | |
|---|---|
| **Адаптер** | GuliKit Route Air, Route Air Plus. USB ID `0d8c:0014` (чип C-Media), имя устройства «GuliKit ROUTE AIR» |
| **Проверено на** | Honor Pad 9 (HEY2-W09), MagicOS 8, Android 14, Snapdragon 6 Gen 1 |
| **Скорее всего поможет** | другим Android-устройствам на Snapdragon с аудиодрайвером Qualcomm PAL/AudioReach и USB offload (Android 13–14), на которых Route Air видно в системе, но звука нет |
| **Требования** | Android 10+, процессор arm64 (aarch64), USB-C с режимом OTG/host |
| **Root** | не нужен |

Если ваш Route Air на телефоне или планшете и так играет звук, это приложение вам не нужно.

## Симптомы, которые оно лечит

- Адаптер вставлен, наушники подключились (A/B горят постоянно), в шторке выход звука «Проводные наушники», а в наушниках тишина.
- На ПК, Switch или PS тот же адаптер работает.
- HiBy Music, USB Audio Player и другие плееры со своим USB-драйвером тоже молчат или выдают ошибки.

## Что на самом деле происходит

Две независимые проблемы. Каждая найдена по журналу ядра и журналам аудиосистемы планшета.

### 1. Адаптер не переживает энергосбережение USB

Через ~4 секунды простоя USB-контроллер планшета (DWC3) уходит в low-power, а вместе с ним засыпает и адаптер. Когда Android хочет играть звук, контроллер просыпается и будит адаптер. Route Air после этого не отвечает и отваливается:

```
msm-dwc3 a600000.ssusb: DWC3 in low power mode
msm-dwc3 a600000.ssusb: dwc3_msm_resume
usb 2-1: reset full-speed USB device number 4 using xhci-hcd
usb 2-1: device descriptor read/64, error -71
usb 2-1: device not accepting address 4, error -71
usb 2-1: USB disconnect, device number 4
usb 2-1: new full-speed USB device number 5 using xhci-hcd
```

Отсюда ошибки у системного аудио (`pcm open not ready`, `Rx session start is failed with status -22`) и у сторонних плееров (`libusb_set_interface_alt_setting failed`): к моменту воспроизведения устройство уже переподключается.

**Решение:** приложение открывает адаптер сразу при подключении и держит его открытым. Пока открыт дескриптор usbfs, ядро Linux не даёт устройству уснуть.

### 2. Аудиопроцессор Qualcomm не умеет работать с этим адаптером

Даже с бодрствующим адаптером системный путь звука (Android → Qualcomm PAL → DSP → USB offload) не работает: DSP забирает звук примерно на 65% скорости (≈31 100 кадров/с вместо 48 000), до наушников ничего не доходит, а видео дёргается, потому что плееры синхронизируют картинку по звуку.

Скорее всего, причина в нестандартных дескрипторах адаптера: изохронный канал объявлен асинхронным, но без канала обратной связи, и дескриптор канала укорочен до 7 байт вместо 9 по UAC1. Windows и обычный Linux-драйвер snd-usb-audio такое прощают, закрытая прошивка DSP — нет. Без root это не исправить.

**Решение:** собственный драйвер USB-звука в пространстве пользователя (usbfs), который обходит аудиопроцессор Qualcomm.

## Как работает приложение

```
приложения (браузер, YouTube, игры)
        │  обычный звук Android
        ▼
  микшер Android ──► динамики (заглушены)
        │
        │  AudioPlaybackCapture (системный захват звука)
        ▼
  Route Air Bridge: 48 кГц → 44,1 кГц, буфер, громкость
        │
        │  свой драйвер UAC1 через usbfs: изохронные пакеты по 1 мс
        ▼
  GuliKit Route Air ──Bluetooth──► одни или двое наушников
```

- **Удержание адаптера.** Приложение открывается само при подключении Route Air и сразу держит устройство, чтобы оно не уснуло.
- **Свой USB-драйвер** (C, `jni/bridge.c`). Переключает потоковый интерфейс и шлёт ровно тот формат, который принимает адаптер: 44 100 Гц / 16 бит / стерео, 44–45 кадров на пакет каждую миллисекунду.
- **Перенос всего звука** через стандартный механизм Android для записи звука с экрана. Android спросит разрешение при каждом запуске, это системное окно, его нельзя убрать.
- **Динамики молчат.** Захват берёт звук до регулировки громкости динамиков, поэтому громкость медиа держится на нуле, а наушники получают полный сигнал.
- **Кнопки громкости** через службу специальных возможностей «Route Air: кнопки громкости»: шаг 5%, удержание кнопки, свой индикатор на экране. Служба реагирует только на кнопки громкости и только пока звук идёт в наушники, содержимое экрана не читает.
- **Настраиваемый запас буфера** (Настройки → Задержка). Основную часть задержки всё равно даёт Bluetooth: SBC в режиме двух наушников.
- **При отключении адаптера** перенос останавливается сам, громкость динамиков возвращается.

## Установка

1. Скачайте `RouteAirBridge.apk` со страницы [Releases](../../releases) и установите. Android попросит разрешить установку из этого источника.
2. **Обязательно:** включите режим разработчика (Настройки → О планшете → 7 раз нажать «Номер сборки»). Затем в **Система → Для разработчиков** включите **«Отключить USB-маршрутизацию аудио»** (Disable USB audio routing). Иначе Android сам пытается играть в адаптер через несовместимый аудиопроцессор, это мешает мосту и со временем «заклинивает» аудиодрайвер до перезагрузки.
3. Вставьте Route Air. Когда Android спросит, каким приложением открыть «GuliKit ROUTE AIR», выберите **Route Air** и отметьте «Всегда». Это нужно, чтобы приложение успевало перехватить адаптер в первые секунды.
4. Разрешите перенос звука: приложение предложит это само, системный запрос → «Начать».
5. По желанию для кнопок громкости: **Настройки → Специальные возможности → Установленные службы → «Route Air: кнопки громкости»** → включить.

Дальше достаточно просто вставлять адаптер. Большая кнопка на главном экране включает и выключает перенос звука.

### Обновления

Раз в сутки при запуске приложение проверяет последний [релиз на GitHub](../../releases/latest). Если версия новее установленной, оно предложит обновиться: скачает APK и откроет установщик Android. При первом обновлении Android попросит разрешить Route Air устанавливать приложения. Проверить вручную можно в **Настройки → Обновления**.

Для разработчиков: тег релиза имеет вид `vX.Y.Z`, должен быть больше `versionName` в `AndroidManifest.xml`, а к релизу должен быть приложен `.apk`, подписанный тем же ключом, что и установленная версия.

## Ограничения

- **Звук некоторых игр не переносится.** Игры, которые выводят звук через AAudio в режиме MMAP (минимальная задержка), идут мимо микшера Android, и системный захват их не видит. Например, неофициальный порт FTL. Без root это не обойти.
- **Приложения, запретившие захват звука** (`allowAudioPlaybackCapture=false`) и звонки не переносятся.
- **Ползунок громкости в шторке** управляет динамиками, а не наушниками: Android не даёт заглушить динамики иначе как громкостью. Для наушников есть кнопки на корпусе (со службой специальных возможностей), ползунок в приложении и кнопки в уведомлении.
- **Задержка** определяется в основном Bluetooth-кодеком адаптера. В режиме двух наушников это SBC, примерно 150–250 мс.
- **Если звук или видео начали дёргаться** после экспериментов с системным выводом в USB, значит, аудиодрайвер Qualcomm «заклинило». Помогает только перезагрузка планшета.
- APK в релизе подписан отладочным ключом.

## Сборка из исходников

Gradle не нужен. Скрипт `build.sh` собирает APK напрямую через aapt2, javac, d8, NDK clang и apksigner.

Нужны JDK 17 и Android SDK с пакетами `platforms;android-34`, `build-tools;34.0.0` и NDK (проверено на r26):

```bash
export ANDROID_HOME=/path/to/android-sdk
export JAVA_HOME=/path/to/jdk-17          # если java/javac не в PATH
bash build.sh                              # → out/RouteAirBridge.apk
adb install -r -g out/RouteAirBridge.apk
```

На Windows запускайте в Git Bash. Если ключ подписи не найден, скрипт создаст отладочный `debug.keystore`; свой ключ можно указать через `KEYSTORE=...`.

## Структура проекта

```
AndroidManifest.xml
build.sh                     сборка без Gradle
jni/bridge.c                 драйвер UAC1 через usbfs: изохронный вывод, буфер, громкость
src/dev/routeair/bridge/
  MainActivity.java          главный экран
  BridgeButton.java          большая анимированная кнопка
  SettingsActivity.java      настройки и диагностика
  BridgeService.java         удержание адаптера, захват звука, ресемплинг, уведомление
  VolumeKeyService.java      кнопки громкости → громкость наушников
  Native.java                JNI-обёртка
res/                         иконки, фильтр USB-устройства, конфиг службы кнопок
```

## Отказ от ответственности

Неофициальный проект, не связан с GuliKit, Honor или Qualcomm. Названия устройств и брендов принадлежат их владельцам. Приложение работает только со стандартными API Android и usbfs, ничего не прошивает и не меняет на устройстве, кроме громкости медиа во время работы. Используйте на свой риск.

## Лицензия

[MIT](LICENSE)

---

<a name="english"></a>
## English

**Route Air Bridge** makes the **GuliKit Route Air / Route Air Plus** USB-C Bluetooth audio transmitter (USB ID `0d8c:0014`) work on Snapdragon Android tablets and phones where it shows up as "wired headphones" but plays no sound. Tested on Honor Pad 9 (Android 14, Snapdragon 6 Gen 1). No root needed.

Root causes found on the device:
1. **The adapter can't survive USB runtime suspend.** The DWC3 controller suspends after ~4 s idle. On resume the adapter fails with `device descriptor read/64, error -71` and re-enumerates. The app opens the device right after it is plugged in and keeps the usbfs handle open, so the kernel never suspends it.
2. **Qualcomm's PAL/DSP USB offload can't drive this adapter.** Its isochronous OUT endpoint is asynchronous without a feedback endpoint and uses a 7-byte endpoint descriptor. The DSP consumes audio at ~65% speed and nothing is heard. The app bypasses it with its own userspace UAC1 driver over usbfs (44.1 kHz / 16-bit stereo, 1 ms isochronous packets) and feeds it with system-wide audio from `AudioPlaybackCapture`, resampled 48→44.1 kHz.

Setup: install the APK from Releases, enable *Developer options → Disable USB audio routing*, plug in the adapter, choose Route Air as the default app for it, and accept the capture prompt. Optionally enable the accessibility service "Route Air: кнопки громкости" so the hardware volume keys control the headphone volume.

Limitations: games that use AAudio MMAP and apps that disallow playback capture can't be bridged. Latency is dominated by the adapter's Bluetooth codec. Build with `build.sh` (JDK 17 plus Android SDK 34, build-tools 34.0.0 and an NDK; no Gradle).
