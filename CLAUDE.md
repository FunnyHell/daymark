# CLAUDE.md — рабочие заметки по Daymark

Файл для ИИ-ассистента (и людей), работающего с репозиторием. **Пополнять по мере развития проекта**: новые решения, грабли, изменения структуры — в нужный раздел и в журнал `docs/DEVELOPMENT_STATUS.md`.

Связанные документы: [docs/SPEC.md](docs/SPEC.md) (требования), [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), [docs/DECISIONS.md](docs/DECISIONS.md) (ADR), [docs/DEVELOPMENT_STATUS.md](docs/DEVELOPMENT_STATUS.md) (что проверено, журнал), [docs/DEPLOY.md](docs/DEPLOY.md) (сервер, CI, релизы), [docs/MODULES.md](docs/MODULES.md), [README.md](README.md).

## ⚠️ Обязательные правила (от владельца)

1. **Одна задача — одна ветка** `feature/<кратко>` или `fix/<кратко>` (с номером issue, если он есть: `feature/12-cloud-sync`). В основную ветку (`main`; пока репозиторий называется иначе — `master`) напрямую не коммитим: работа идёт через Pull Request, **мёрж делает владелец**. Не мёржить и не пушить в основную ветку самому.
2. **Всё, что попало в основную ветку, автоматически уезжает на сервер и в Release** (`.github/workflows/release.yml`): образ `ghcr.io/<owner>/daymark-server`, который сервер подтягивает сам, и APK. Поэтому в основную ветку — только проверенное. Подробности — [docs/DEPLOY.md](docs/DEPLOY.md).
3. **Каждый пуш в ветку проверяется CI**: `android.yml` (тесты, Lint, APK, эмулятор) и `server.yml` (go test + сборка и проверка контейнера). Красный CI — не готово. Результаты в отчётах — только те, что реально получены.
4. **Версии.** Номер релиза = `VERSION` (корень) + номер запуска CI; сменить серию (`0.3`) — правкой `VERSION`. `versionCode` APK = номер запуска, `versionName` = версия релиза (задаются в CI, локально `0.1.0`). Менять версии в `build.gradle.kts` руками не нужно.
5. **Облако шифруется на телефоне.** Сервер хранит только непрозрачный зашифрованный снимок (ADR-044). Ключ шифрования и токен не логировать, не показывать на экране и не отправлять на сервер; `CloudLink.toString()` их скрывает — не ломать. Сервер никогда не должен получить возможность прочитать данные.
6. **Данные о лекарствах — чувствительные** (раздел 6 ниже): историю не стирать, действия идемпотентны, тесты вместе с кодом.
7. **Язык.** Общение, комментарии, коммиты и документация — **русский**. Коммиты в стиле Conventional Commits с русским описанием: `feat(server): ...`, `fix(app): ...`, `docs: ...`, `ci: ...`. Строки интерфейса — в `values/strings.xml` (en) **и** `values-ru/strings.xml`.
8. **Секреты не коммитить**: `.env`, ключи подписи, токены, `local.properties` (см. `.gitignore`). `app/signing-cert.sha256` — публичный отпечаток, его коммитить нужно.
9. После задачи: обновить `docs/DEVELOPMENT_STATUS.md` (что реализовано, что проверено и чем, что **не** проверено, следующий шаг) и, при архитектурном решении, добавить ADR.

## Структура

| Часть | Стек | Назначение |
|---|---|---|
| `app/` | Kotlin, Compose, Room, Glance, WorkManager | Android-приложение (локальное, работает без сети и без аккаунта) |
| `app/.../data/sync`, `platform/sync` | сокеты, AES-GCM | Синхронизация по Wi-Fi (ADR-030, ADR-033) и слияние данных `SyncMerger` |
| `app/.../data/cloud`, `platform/cloud`, `ui/sync/CloudSyncScreen.kt` | HttpURLConnection, AES-GCM | Облачная синхронизация (ADR-044): ссылка, шифрование, транспорт, движок, координатор, экран |
| `server/` | Go 1.22, только стандартная библиотека | Сервер синхронизации: аккаунты, зашифрованный снимок, CAS по ревизии. Тесты: `cd server && go test -race ./...` |
| `deploy/kit/`, `tools/make_server_kit.py` | Docker Compose, bash | Комплект сервера (ADR-045): `setup.sh`, `docker-compose.yml`, `README.txt`; скрипт собирает `daymark-server-<версия>.tar.gz`, он же уходит в GitHub Release |
| `.github/workflows/` | GitHub Actions | `android.yml`, `server.yml`, `release.yml` |

## Команды

```bash
# Сервер
cd server && go vet ./... && go test -race -count=1 ./...
DATA_DIR=/tmp/daymark-data go run ./cmd/daymark-server

# Приложение (JDK 17+, Android SDK 36; sdk.dir в local.properties)
./gradlew testDebugUnitTest              # юнит- и Robolectric-тесты
./gradlew lintDebug assembleDebug
./gradlew testDebugUnitTest --tests '*cloud*'   # только облачная синхронизация
```

Docker на ноутбуке владельца не установлен: образ собирает и проверяет CI (`server.yml` запускает контейнер и дёргает его по HTTP).

## Известные грабли

- Compose подставляет переменные во всех сервисах, даже в выключенных профилях: `${VAR:?}` в необязательном сервисе ломает запуск.
- На одном сервере живут несколько проектов: порты не пересекать (Finance 8084, Daymark 8083), без TLS-шлюза и порта 80. `setup.sh` и комплект устроены одинаково с finance-controller (и yearbook): менять согласованно.
- Установка — «распаковать и `bash setup.sh`» без аргументов и вопросов; скрипт обязан переживать повторный запуск и старый `.env` (PUBLIC_HOST, BIND_ADDRESS=127.0.0.1, TRUST_PROXY, REGISTRATION_KEY) и удалять `~/edge-gateway`. Пакет GHCR должен быть публичным: токен скрипт не спрашивает.
- Ключа регистрации и `TRUST_PROXY` нет намеренно (ADR-045): `X-Forwarded-For` сервер игнорирует, иначе лимиты обходятся одним заголовком.

- Облачный движок опирается на то, что `SyncMerger.merge` не зависит от порядка и повторяем. Менять слияние — только с тестами на сходимость двух устройств (`SyncMergerTest`, `CloudSyncEngineTest`).
- Android блокирует `http://` по умолчанию; `network_security_config.xml` разрешает его глобально, `CloudLink.normalizeServer` принимает http для любого адреса, адрес без схемы = http (ADR-045, решение владельца: токен идёт открытым текстом). Предупреждение об этом на экране синхронизации не убирать.
- Изменения данных, которые делает сама синхронизация, тоже вызывают `onDataChanged`: `CloudSyncCoordinator.onLocalChange` их игнорирует (`syncing`), иначе синхронизации зациклятся.
- Ключ подписи APK один (ADR-043). Без секрета `DEBUG_KEYSTORE_BASE64` или кэша Actions `release.yml` намеренно падает, а не подписывает случайным ключом.
- Обновление приложения (ADR-046) опирается на формат тега `v<серия>.<номер запуска>` (= versionCode) и на файл `*.apk.sha256` в Release: не менять в `release.yml` без правки `platform/update`. Обновления ищут только сборки из `release.yml` (`BuildConfig.UPDATES_ENABLED`), локальная сборка показывает «не из GitHub Release».
- Облако в фоне каждые 30 минут; пустой раунд — `If-None-Match` → `304` и сравнение отпечатка данных (`SyncRepository.fingerprint`, без времени экспорта). Если в `BackupCodec.encode` появится что-то меняющееся само по себе, пустые раунды снова начнут загружать снимок целиком (`SyncRepositoryTest.fingerprintIgnoresTheTimeAndFollowsTheData`).
- GHCR создаёт пакет приватным; один раз сделать его публичным (docs/DEPLOY.md), иначе `setup.sh` не скачает образ.

## Инженерные правила проекта (исходные)

### 1. Project overview



Daymark is a local-first Android application for habit tracking and medication management.



The application should provide reliable scheduling, reminders, interaction history, statistics, inventory tracking, and home-screen widgets. It must be usable without an account, a subscription, advertising, or a mandatory cloud service.



The project may later include a companion application for Wear OS. Phones and tablets sync directly over Wi-Fi, or optionally through the user's own server (ADR-044).



### 2. Source of truth



Before making changes, read the following files in this order:



1. `CLAUDE.md` — development rules.

2. `docs/SPEC.md` — functional and non-functional requirements.

3. `docs/ARCHITECTURE.md` — approved architecture and technical constraints.

4. `docs/DEVELOPMENT_STATUS.md` — current milestone and verified project state.

5. `docs/DECISIONS.md` — accepted technical decisions.



Use `README.md` for project setup and user-facing documentation.



If requirements conflict:

- Explicit user instructions in the current task take priority.

- `docs/SPEC.md` defines product requirements.

- `docs/ARCHITECTURE.md` defines the accepted technical design.

- `docs/DECISIONS.md` records decisions that clarify or constrain implementation.



If a conflict cannot be resolved confidently, explain it and ask before making a consequential change.



Do not silently remove, weaken, or reinterpret a requirement because it is inconvenient.



### 3. Working principles



- Inspect the existing repository before changing it.

- Determine what is already implemented before creating new files or replacing code.

- Prefer small, coherent, testable changes over large rewrites.

- Work on one clearly defined milestone or task at a time.

- Do not implement unrelated features unless explicitly requested.

- Do not introduce unnecessary abstractions, dependencies, services, or frameworks.

- Do not rewrite working code merely to match personal stylistic preferences.

- Keep business logic independent of Android UI components wherever practical.

- Prefer explicit, readable, maintainable code.

- Do not leave placeholder implementations that appear functional but are not.

- Do not claim that something works unless it has been verified.

- Never fabricate test results, build results, device behavior, or completed features.

- If a requirement cannot be completed in the current environment, explain the limitation and leave a clear next step.



### 4. Before implementation



For every non-trivial task:



1. Read the relevant requirements and current status.

2. Inspect the relevant source code and existing tests.

3. Identify affected modules, data models, migrations, UI, and background behavior.

4. Identify failure cases and possible regressions.

5. State a concise implementation plan when the task spans multiple files or subsystems.

6. Implement the smallest complete solution.

7. Run relevant tests and build checks.

8. Review the resulting diff for accidental changes.

9. Update documentation and development status.



For a small, isolated change, do not waste tokens producing an unnecessarily long plan.



### 5. Technical baseline



The intended initial stack is:



- Kotlin.

- Jetpack Compose.

- Material 3.

- AndroidX and Android platform APIs where appropriate.

- Room for persistent structured data.

- Kotlin Coroutines and Flow for asynchronous work and reactive data.

- WorkManager for deferrable background work.

- AlarmManager only where exact or user-visible scheduling justifies it.

- DataStore for lightweight application settings.

- Android home-screen widgets using an appropriate supported implementation.

- MVVM-style presentation with separate domain and data responsibilities.



Inspect the actual project and current Android tooling before selecting specific dependency versions or changing Gradle configuration.



Do not blindly upgrade dependencies or target SDK versions. Explain compatibility implications before making consequential changes.



The primary initial target is a Samsung Galaxy A52 running Android 12–14 / One UI 5–6. Other Android phones and tablets should be supported where practical.



### 6. Data integrity and medication safety



Medication records, schedules, intake history, and inventory must be treated as sensitive user data.



- Never silently delete historical intake events when editing or pausing a schedule.

- Never silently rewrite past events to match a changed schedule.

- Record corrections explicitly rather than concealing the original event.

- Prevent duplicate processing of the same user action or notification action.

- Use stable identifiers for schedules, medication records, and intake events.

- Make medication intake and inventory updates transactional where applicable.

- Ensure that retries do not decrement inventory twice.

- Do not infer that a medication was taken merely because a reminder appeared.

- Distinguish taken, skipped, snoozed, missed, and corrected states.

- Do not present the app as a substitute for medical advice.

- Do not recommend medication doses or make clinical decisions.



A reminder is not proof of intake. Only an explicit user action or another clearly defined, user-authorized workflow may record intake.



### 7. Scheduling, notifications, and widgets



- Treat notifications and widgets as interfaces to the same underlying application state.

- Route their actions through shared domain logic instead of duplicating business rules.

- Make notification actions idempotent.

- Handle repeated taps, stale notifications, retries, process restarts, and outdated widget state.

- Validate notification actions against the current record and schedule.

- Do not assume that background execution or exact alarms are unrestricted on every Android device.

- Handle Android notification permission requirements.

- Account for reboot, time-zone changes, daylight-saving transitions, and edits to schedules.

- Use the least intrusive background mechanism that meets the requirement.

- Clearly document behavior that depends on Android or manufacturer restrictions.

- Never claim Samsung-specific behavior has been verified without testing on an actual Samsung device.



For widgets, use the simplest supported implementation that satisfies the required interactivity and device compatibility. Do not assume that every widget technology supports identical interactions on every OS version.



### 8. Architecture and synchronization



The initial application must work offline and without an account.



- Room is the authoritative local store for persisted application data.

- UI state must not become the only copy of important data.

- Keep business rules independent of a specific synchronization provider.

- Use stable IDs, timestamps, and explicit event semantics for records that may eventually synchronize.

- Design for idempotent processing and conflict detection.

- Do not implement phone-to-tablet or phone-to-watch synchronization until the core local application is stable, unless explicitly requested.

- A cloud backend exists only as the optional end-to-end encrypted sync server approved in ADR-044 (`server/`). Do not add anything else of that kind (other backends, e-mail/password accounts, analytics) without approval.

- Do not assume a phone and tablet share a database automatically.

- Treat Wear OS as a separate application/module with its own lifecycle and offline behavior if watch support is implemented.



### 9. Testing requirements



Add tests with the implementation, not as an afterthought.



Prioritize tests for:



- Habit recurrence and completion rules.

- Daily, weekly, custom-interval, and quantitative habits.

- Abstinence habits and their event history.

- Medication schedules and multiple daily doses.

- Schedule changes, pauses, and resumes.

- Duplicate notification actions.

- Intake event corrections.

- Inventory changes, package additions, and insufficient stock.

- Date boundaries, time zones, and daylight-saving transitions.

- Database migrations and data persistence.

- Widget and notification actions where automated testing is feasible.



Use unit tests for domain logic and database tests for persistence behavior. Use UI or instrumentation tests where appropriate.



After changes, run the narrowest relevant tests first, followed by broader checks when practical.



At minimum, attempt the available project build and relevant test tasks. Report exactly what was run and whether it passed.



If a build cannot run because the environment lacks the Android SDK, emulator, network access, or another prerequisite, state that explicitly. Do not substitute an assumed success.



### 10. Documentation and status tracking



At the start of a task, read `docs/DEVELOPMENT_STATUS.md`.



At the end of every meaningful implementation task, update it with:



- Current milestone.

- Features implemented.

- Features verified by tests or builds.

- Features implemented but not yet verified on a device.

- Known issues and blockers.

- The next concrete task.



Keep statuses precise. Use terms such as:

- Not started

- In progress

- Implemented, not verified

- Verified by automated tests

- Verified on physical device

- Blocked



Do not mark a feature complete merely because code was written.



Update `docs/ARCHITECTURE.md` when the architecture changes. Record consequential decisions in `docs/DECISIONS.md`.



Update `README.md` when setup, supported platforms, build instructions, or user-facing functionality changes.



### 11. Dependencies, security, and repository hygiene



- Prefer established AndroidX and Kotlin ecosystem libraries.

- Avoid adding a dependency for functionality that can be implemented safely with existing tools.

- Explain why a new dependency is needed.

- Never commit passwords, API keys, signing keys, private credentials, or personal medication data.

- Do not disable tests or lint checks merely to make a build pass.

- Do not suppress warnings without understanding their cause.

- Keep generated files, local configuration, build output, and IDE-specific personal state out of version control as appropriate.

- Preserve user changes already present in the repository.

- Do not run destructive Git operations or overwrite unrelated files without explicit authorization.



### 12. Scope control



The product vision includes:

- Habit tracking.

- Medication scheduling and intake history.

- Medication inventory tracking.

- Notifications with actionable controls.

- Interactive home-screen widgets.

- Statistics and history.

- Data export and import.

- Possible future phone/tablet synchronization.

- Possible future Wear OS support.



Implement the core Android application first. Do not attempt to deliver every future feature in a single task.



Do not add accounts, advertisements, subscriptions, analytics tracking or a mandatory network connection. The only backend is the optional sync server of ADR-044; the app must keep working fully without it.



### 13. Completion report



At the end of a task, provide a concise report:



1. What changed.

2. Which important files changed.

3. Which tests and build commands were run, with actual results.

4. What remains unverified.

5. Any known issues or decisions requiring user input.

6. The next recommended task.



Never claim that an APK was installed, a widget works on a device, or a notification survives process termination unless that behavior was actually tested.



### 14. Initial task



When starting in a new or empty repository:



1. Inspect the repository and available development tools.

2. Read all project documents.

3. Check whether the Android project already exists.

4. Identify missing prerequisites and build-environment limitations.

5. Propose a short, ordered implementation plan.

6. Begin with the smallest useful foundation only when authorized by the task.



Do not generate the entire application in one unreviewed code dump.
