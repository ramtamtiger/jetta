# Статус переноса QingLink SDK в JettaBridge (путь A)

Дата: 16.12.2026

## Сделано

1. **Исходники 0.7.3 декомпилированы** (JADX 1.5.7) → `_jetta073_src/`
   (1701 java-файл). Найдено:
   - QR: `WIFI:T:P2P;S:<имя>;M:<MAC>;H:<плата>;;` и JSON `P2P_Name`
     (уже поддержаны в JettaBridge 1.7.0);
   - SDK QingLink — `com.qinggan.qinglink.*` (466 файлов) + 4 нативные
     библиотеки;
   - подключение: `QingBackend` → `QingLinkServiceBase`, `Platform`,
     менеджеры (`LinkControlManager`, `CastManager`, `TouchStreamManager`,
     `QingLinkRequestManager`, …);
   - Wi-Fi Direct — `JettaWifiConnection` (`WifiP2pManager`);
   - лицензионная проверка автора (`LicenseNative`, `libjetta_license.so`) —
     **не переносится**.

2. **В JettaBridge перенесено:**
   - нативные библиотеки в `app/src/main/jniLibs/arm64-v8a/`:
     `libtransportcore_md.so`, `libqinglink_md.so`,
     `libfaw_proto_compat.so`, `libjetta_qing_wifi.so`;
   - Java-исходники SDK в `app/src/main/java/com/qinggan/qinglink/`;
   - зависимость `com.alibaba:fastjson:1.2.83` в `app/build.gradle.kts`;
   - классы-совместимости в `app/src/main/java/dev/carbridge/jetabridge/compat/`:
     `WifiVideoProfile`, `UsbPermission`, `UsbIoJournal`, `LinkService`,
     `NativeWifiTransport` (локальный relay 127.0.0.1 → HU:31313,
     интерфейс `IWifiSenderInterface`);
   - в 6 файлах SDK ссылки `dev.carbridge.jettalink.licensetest.*` заменены на
     `dev.carbridge.jetabridge.compat.*`.

3. **Исправлены артефакты JADX** (некомпилируемые места):
   - `c.java` — переписан отладочный метод сохранения лога;
   - `EGLRender.java` — тип локальной переменной;
   - `e/a/e/a.java` — тип счётчика;
   - `SystemProperties` справка — ещё нужен стаб (см. ниже).

## Текущее состояние сборки

`gradle :app:compileDebugJavaWithJavac` **пока падает**: ~100 ошибок в 12 файлах.
Основное:

| Файл | Ошибок | Причина |
|---|---|---|
| `com/qinggan/qinglink/api/c.java` | 26 | AIDL-интерфейс после декомпиляции |
| `com/qinggan/qinglink/api/a.java` | 19 | то же |
| `com/qinggan/qinglink/api/d.java` | 16 | то же |
| `com/qinggan/qinglink/api/e.java` | 13 | то же |
| `com/qinggan/qinglink/api/ConnectManager.java` | 8 | не видит вложенный класс |
| `com/qinggan/qinglink/e/b/d/b/f.java` | 7 | скрытый `android.view.IRotationWatcher` |
| `com/qinggan/qinglink/api/AbstractManager.java` | 4 | `android.os.SystemProperties` |
| `api/b.java`, `Tools.java`, `LinkControlStub.java`, `api/hu/l.java`, `api/f.java` | по 1–3 | скрытые API/вложенные классы |

Причина ошибок в `api/a..e.java`: JADX дал одинаковые имена внутреннему
классу-заглушке (`b`), полю `b` и полю `a`, из-за чего ссылки `b.a` и
`b.getDefaultImpl()` внутри Proxy перестали компилироваться. Лечится
переименованием полей Proxy или полной квалификацией `com.qinggan.qinglink.api.X.b.a`.

## Что осталось (следующий шаг)

1. **Добавить стабы скрытых Android-API** (для компиляции):
   - `android.os.SystemProperties` (get/getInt/getBoolean/…);
   - `android.view.IRotationWatcher` (интерфейс + `asBinder()`).
2. **Починить AIDL-классы** `api/a..e.java` (переименовать поля Proxy /
   квалифицированные ссылки) и `AbstractManager`/`ConnectManager`.
3. **Написать свой «QingBackend»** (Kotlin) в JettaBridge:
   - `System.loadLibrary("transportcore_md")`, `("qinglink_md")`;
   - `QingLinkConfig.MD_PKG_NAME = packageName`;
   - `new QingLinkServiceBase()` + `onCreate(context, context)`;
   - `Platform.getInstance().init(context, Tools.getConnectorStatusProvider())`;
   - `QingLinkRequestManager`, `LinkControlManager`, `CastManager`,
     `TouchStreamManager` + подписки;
   - `QingWifiConfig.enable(context)` (asset `qing_wifi_routes.json` +
     native `configureNative`, JNI-имя привязано к
     `dev.carbridge.jettalink.licensetest.QingWifiConfig` — **нужно сохранить
     это имя пакета для нативного метода**);
   - Wi-Fi Direct: `WifiP2pManager` → подключение к цели из QR;
   - relay `NativeWifiTransport` → `Platform.getPlatformBridge()
     .registerWifiSenderImpl(...)`;
   - `service` в манифесте с action-фильтрами `com.qinggan.qinglink.*`
     и делегированием `onBind`/`onStartCommand` в `QingLinkServiceBase`
     (как в рабочем приложении).
4. Собрать APK, проверить на телефоне (сначала — подключение к настоящей
   магнитоле, потом проверка зеркала/тача).

## Важные технические замечания

- `libqinglink_md.so` регистрирует JNI на классы `com/qinggan/qinglink/...` —
  имена классов SDK менять нельзя.
- `libjetta_qing_wifi.so` экспортирует
  `Java_dev_carbridge_jettalink_licensetest_QingWifiConfig_configureNative` —
  класс-обёртку нужно держать в этом пакете (можно тонкую, только native-метод).
- `libfaw_proto_compat.so` экспортирует JNI для `dev.carbridge.qinglink.FawProtoCompat`,
  но этот класс в приложении не используется — библиотеку можно не грузить
  (лежит на всякий случай).
- Предыдущий рабочий APK — `JettaBridge-1.7.0-debug.apk` (65 тестов).
