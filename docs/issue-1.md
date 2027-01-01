# Проверка [задачи #1](https://github.com/ramtamtiger/jetta/issues/1)

## На стоянке с HyperOS и магнитолой Jetta

1. Подключить car-UI с Shizuku, запустить навигацию. В разделе A включить «Не гасить экран», нажать «Чёрный экран телефона». Проверить через минуту, что время и карта на магнитоле обновляются. Коснуться телефона, проверить восстановление яркости. Повторить с отключением QingLink. Это затемнение окна, телефон остаётся разблокированным. Нажатие кнопки питания с настоящим SCREEN_OFF проверять отдельно.
2. Во втором разделе T нажать «Передавать звук через PCM», дать разрешения и воспроизвести доступное для захвата аудио. Проверить звук при отключённом медиапрофиле A2DP. В журнале сопоставить CAR_AUDIO_REQUEST, AUDIO_INIT_ACK, AUDIO_CAPTURE_START и AUDIO_FRAME. Проверить остановку PCM и отзыв захвата средствами Android. Видео должно продолжаться. При отсутствии звука отметить, был ли звук на телефоне. Успешная отправка пакетов сама по себе не подтверждает воспроизведение магнитолой.
3. Открыть Яндекс.Музыку. Если am stack list не показывает задачу, проверить CAR_ACTIVITY_HISTORY и CAR_TASK. При сбое сохранить локально вывод команд ниже. Сопоставить идентификаторы дисплеев, имена Activity и причины отказа. Удалить личные данные перед передачей журналов.
4. Для проблем с камерой отметить время события и состояние линий. Сопоставить CAMERA_CONTEXT, MEMORY_TRIM и системный журнал. Разница cpuMs между событиями показывает время CPU процесса за интервал elapsedMs. Счётчики Java и native не включают всю память системы. После перезапуска проверить PROCESS_PREVIOUS_EXIT и время предыдущего завершения. Нулевые PSS/RSS могут означать отсутствие замера. Приложение не управляет камерой и CAN.

```powershell
adb shell dumpsys activity activities > activities.txt
adb shell dumpsys package ru.yandex.music > music-package.txt
adb shell dumpsys meminfo dev.carbridge.jetabridge.debug > memory.txt
adb logcat -b all -d -v threadtime -t 3000 > system.txt
```

## Автотесты

В классе `CarSessionRegressionTest` проверяются повтор INIT после пропуска ACK, обычная инициализация, пробелы в am stack list и поиск задачи по истории Activity. Примеры вывода синтетические. Проверки не воспроизводят работу самой магнитолы.

```text
kotlinc PcmHandshake.kt StackParser.kt CarSessionRegressionTest.kt -cp <android.jar+junit+hamcrest> -d regression.jar
java -cp <regression.jar+kotlin-stdlib+android.jar+junit+hamcrest> org.junit.runner.JUnitCore dev.carbridge.jetabridge.CarSessionRegressionTest
```

На исходном алгоритме после выделения функций в отдельные файлы прошёл 1 из 4 тестов. До исправления missingInitAckRetriesBeforePlay получил одну попытку вместо двух, musicTaskWithExtraWhitespaceBelongsToVirtualDisplay и musicMissingFromStackListIsFoundInActivityHistory не нашли задачу на дисплее 7. После исправления прошли все 4. Для запуска в составе проекта используется `gradle :app:testDebugUnitTest --tests dev.carbridge.jetabridge.CarSessionRegressionTest`.
