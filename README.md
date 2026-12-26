# AndroidCE 1.3 — Cheat Engine для Android (root)

MR.BARIN • сделано на заказ для канала t.me/skull21x03x32

## Почему раньше не работало
Нативный код грузился прямо в процесс APK (uid u0_aXXX, SELinux `untrusted_app`).
Magisk "выдаёт root" только процессам, запущенным через `su`, а в коде `su` не вызывался.
Поэтому `/proc` скрывал чужие PID (hidepid=2), `/proc/<pid>/maps` не открывался,
`process_vm_readv` и `ptrace` блокировались SELinux.

## Как устроено сейчас
```
UI (APK, обычное приложение)
   │  stdin/stdout pipe (наследуется от su, сокетов нет - чужие приложения не подключатся)
   ▼
su → app_process → com.smith.ce.RootServer (uid 0) → libce_core.so (JNI)
                                                      ├─ MemoryIO  (pread/pwrite /proc/<pid>/mem)
                                                      ├─ Scanner   (все режимы CE)
                                                      └─ Commands  (текстовый протокол)
```
- `RootShell.kt` — запускает демон, мультиплексирует запросы по id (PROGRESS/CANCEL работают во время скана).
- `RootServer.kt` — main root-процесса. `NativeBridge.exec(String): String` — единственный JNI-метод.
- `libce_core.so` обязана лежать на диске: в `build.gradle` стоит `useLegacyPackaging true`.

## Интерфейс (как в CE 6.x)
Меню File/Edit/Table/Help, панель с иконками, имя процесса + прогресс, список Found
(Address/Value/Previous), First/Next/Undo Scan, Value + Hex, Scan Type, Value Type,
Memory Scan Options (Start/Stop, Writable/Executable/CopyOnWrite, Fast Scan, Pause the game),
Memory View, Add Address Manually, адресный список (Active = freeze, Description, Address, Type, Value).
Тап по найденному адресу — добавить в список; тап по строке списка — меню (Change value/type/description…).
Save/Load Table — файлы `.CT` (CheatTable/CheatEntries, типы Byte…Double, `"lib.so"+offset`).

Типы: Byte, 2/4/8 Bytes, Float, Double, Text, Unicode text, Array of byte (с `??`).
Режимы: Exact, Bigger, Smaller, Between, Unknown initial, Increased (by), Decreased (by), Changed, Unchanged.

## Pointer Scan
Запуск: долгий тап по найденному адресу или тап по строке адресного списка → "Pointer scan for this address".
Ищет цепочки `модуль+смещение → [+o1] → [+o2] … → цель`, которые переживают перезапуск игры.
- Обратный поуровневый поиск: уровень N+1 = все ячейки, значение которых лежит в [адрес−maxOffset, адрес] у узлов уровня N.
- "Статический" корень = ячейка в записываемом сегменте `.so` или в его `.bss` (границы берутся из ELF PT_LOAD, а не по эвристике).
- Параметры: Max level (1..6), Max offset (hex, ≤ FFFF), Max results. Для 32-бит процессов указатели читаются по 4 байта.
- Результат добавляется в адресный список как pointer-запись; значение и адрес пересчитываются каждые 500 мс на стороне root-демона.
  Freeze и запись тоже работают через цепочку. Протокол: `PSCAN`, `PRES`, `RESOLVE`, токены `@module,off,o1,o2`.
- В `.CT` pointer-записи сохраняются как `"lib.so"+off` + `<Offsets>` (порядок как в CE: от последнего смещения к первому;
  совместимость с настоящим CE на практике не проверялась).

## Дизассемблер (Capstone 5.0.3)
Memory View → кнопка **Disassembler**, либо «Disassemble this address» в меню найденного адреса / записи списка.
- ARM64 (64-бит процессы), ARM и Thumb/Thumb-2 (32-бит процессы, переключатель Mode: ARM/Thumb).
- Бесконечная прокрутка вверх и вниз; для Thumb обратная прокрутка подбирает синхронизацию (инструкции переменной длины).
- Нераспознанные слова показываются как `.word`/`.short`. Подсветка: переходы синие, `ret`/`bx` красные, `nop` зелёные.
- Тап по инструкции: переход на цель `b/bl/cbz/tbz/adr…`, **Patch: NOP** (размер = размеру инструкции), Patch bytes…, просмотр в hex.
- Capstone собирается статически только для ARM64+ARM (X86 не включён — экономит ~13 МБ исходников); исходники лежат в `cpp/capstone`.
- Протокол: `INFO`, `DISASM addr count mode`, `DISASMUP addr count mode` (mode 0 = ARM/ARM64, 1 = Thumb).

## Ограничения
- Pointer Scan не ищет цепочки с отрицательными смещениями и не сравнивает результаты двух запусков (Pointer Scan Compare) — пока.
- Нет ассемблера (патчи только NOP или готовые байты) и нет «Find out what accesses/writes» (нужны аппаратные брейкпоинты/ptrace).
- Unknown initial ограничен 8 млн результатов (16 байт на результат).
- Игры с анти-читом могут скрывать/подменять память — это уже вне возможностей root.
- Kotlin/XML здесь не компилировались (нет Android SDK) — первая сборка может потребовать мелких правок.
  Нативное ядро проверено на Linux на живом процессе (first/next/freeze/float/qword/AOB/unknown).

## Лицензия и авторство
Apache License 2.0, см. [LICENSE](LICENSE) и [NOTICE](NOTICE).

Если используете этот код или его части (форк, свой проект, сборка), сохраните файл NOTICE и укажите автора:
**MR.BARIN, https://github.com/hexvoid-lab/AndroidCE**

Capstone распространяется по своей лицензии (BSD), авторство принадлежит его разработчикам.
