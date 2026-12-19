# Блоки B и D

Запуск backend описан в [README.md](README.md).

При запуске Java из IDE передать `LLM_BASE_URL=http://127.0.0.1:4000` и `LITELLM_API_KEY` через окружение запуска. Spring Boot сам `.env` не загружает.

## Песочница Docker (B01, B04–B07)

Песочница запускает Bash или PowerShell 7.4 в отдельном Linux-контейнере. Для проверки нужны Java 21, Maven и локальный Docker Engine. На Windows используйте Docker Desktop в режиме Linux-контейнеров. Образ PowerShell рассчитан на Linux x86-64.

```text
docker pull docker.io/library/bash:5.2@sha256:2cf7ddaf5f6369c16a0359e3bd48e54ada211a2e4e90d87532ad2958d642bdd5
docker pull mcr.microsoft.com/powershell:7.4-ubuntu-22.04@sha256:62300a213a9293916333df2b014cd3a8f22fb0b0b65f2bb446aaf436bcf8c868
```

На Windows запустите тесты из PowerShell.

```powershell
$env:RUN_DOCKER_SANDBOX_TESTS = 'true'
try { mvn -B verify } finally { Remove-Item Env:RUN_DOCKER_SANDBOX_TESTS }
```

На Linux запустите ту же проверку из Bash.

```bash
RUN_DOCKER_SANDBOX_TESTS=true mvn -B verify
```

Тесты используют временный workspace и заданную последовательность ответов модели. Для них достаточно локального Docker и загруженных образов песочницы.

Для запуска приложения с песочницей передайте `SANDBOX_ENABLED=true` и `WORKSPACE_ROOT` в окружение Java. Сервер ожидает заранее созданную папку `WORKSPACE_ROOT/<ownerId>/<workspaceId>`. На Linux задайте `SANDBOX_UID` и `SANDBOX_GID` пользователя с доступом к этой папке.

Контейнер получает один bind mount с каталогом workspace и отключённым рекурсивным подключением подмонтированных файловых систем. Корневая файловая система доступна только для чтения. PowerShell использует временный `/tmp` размером до 16 МиБ. Docker запускает процесс с непривилегированным UID, отключает внешнюю сеть, убирает `/dev/shm`, снимает capabilities и запрещает повышение привилегий. Лимиты на контейнер составляют квоту одного CPU, 128 МиБ RAM без дополнительного swap и 64 PID. Сохраняется до 32 КиБ отдельно для stdout и stderr.

## Инструменты агента (B04)

Модель получает из реестра JSON Schema для файловых инструментов и `execute_shell`. У `execute_shell` обязателен `command`. Параметр `shell` принимает `bash` (по умолчанию) или `powershell`. Параметр `cwd` задаёт путь относительно корня рабочей папки и по умолчанию совпадает с текущим каталогом задачи. `timeoutSeconds` принимает значения от 1 до 120, по умолчанию 30. Остаток времени задачи может сократить этот лимит. При истечении времени Docker-контейнер удаляется, инструмент возвращает `TIMEOUT`. Ненулевой код выхода возвращается вместе с выводом и ошибкой `TOOL_FAILED`.

## Демонстрация и протокол проверки (B06–B07)

- **T03.** Агент загружает вложенный `AGENTS.md` и `SKILL.md`, создаёт, редактирует и читает файл, строит дерево каталога. Попытка прочитать `../.env` возвращает `ACCESS_DENIED`.
- **T04.** Bash проверяет ограничения CPU, RAM и процессов, отсутствие внешних сетевых интерфейсов, доступа к Docker socket, тестовому файлу с секретом и переменной окружения хоста. Вывод обрезается по лимиту. Отдельная команда запускается, превышает таймаут, а тест подтверждает удаление её контейнера. PowerShell 7 читает файл, изменённый агентом, из ожидаемого рабочего каталога.

Прогоны от 3 декабря 2026 года использовали Docker Engine 29.9.3, Bash 5.2.37 и PowerShell 7.4.6 внутри Linux-контейнеров.

| Где запущен Java-оркестратор | Где запущены команды | Результат |
|---|---|---|
| Windows 11 Pro x86-64, сборка 26300 | Docker Desktop, Linux на WSL2 | 66 тестов прошли, включая T03 и T04. Два теста символических ссылок пропущены из-за прав хоста. |
| Ubuntu 24.04.5 x86-64 в контейнере с Linux-ядром WSL2 6.18.58.1 | Docker Desktop, отдельные Linux-контейнеры | Все 68 тестов прошли, включая T03 и T04. |

Отдельный прогон под ядром Windows выполнен 3 декабря 2026 года в Windows Sandbox с отключённой сетью. Гостевая ОС сообщила версию `Microsoft Windows 10.0.26100` (x64), PowerShell — `7.7.0`. Запись и чтение файла во временном каталоге гостя прошли. Тестовый процесс остановлен после таймаута 2 секунды. Входные файлы подключались только для чтения, JSON-отчёт записался в выделенную папку результатов. [Параметры Windows Sandbox](https://learn.microsoft.com/en-us/windows/security/application-security/application-isolation/windows-sandbox/windows-sandbox-configure-using-wsb-file)

Для отдельной проверки скопируйте `scripts/verify-windows-powershell.ps1` в изолированную Windows с установленной PowerShell 7. Запустите скрипт внутри гостевой системы и сохраните JSON из стандартного вывода в протоколе.

```powershell
pwsh -NoProfile -File .\verify-windows-powershell.ps1 -Environment 'Windows Sandbox'
```

Для отдельной VM передайте `-Environment 'Windows VM'`. Скрипт проверяет ОС, работает во временном каталоге гостя и останавливает запущенный им процесс по таймауту.

### Сквозной тест `execute_shell` под Windows

На Windows с включённой Windows Sandbox и доступной командой `wsb.exe` укажите каталог распакованного ZIP PowerShell 7 с `pwsh.exe`. Тест запустит собственный сеанс Windows Sandbox с отключённой сетью. [CLI Windows Sandbox](https://learn.microsoft.com/en-us/windows/security/application-security/application-isolation/windows-sandbox/windows-sandbox-cli)

```powershell
$env:WINDOWS_SANDBOX_PWSH_HOME = 'C:\Tools\PowerShell-7'
$env:RUN_WINDOWS_SANDBOX_TESTS = 'true'
try { mvn -B -Dtest=WindowsSandboxSmokeTest test } finally { Remove-Item Env:RUN_WINDOWS_SANDBOX_TESTS }
```

Этот сценарий использует реальный `DefaultAgent`, реестр, проверку аргументов и `execute_shell`. Заданный ответ модели инициирует два вызова. PowerShell сначала записывает и читает файл в workspace, а агент получает stdout и код выхода 0. Второй вызов возвращает `TIMEOUT` после лимита 5 секунд. Тест проверяет, что команда успела стартовать, сеанс песочницы остановлен и отложенный файл не создан.

Прогон с PowerShell 7.7.0 прошёл 3 декабря 2026 года. Адаптер Windows Sandbox находится в тестовом коде и принимает только две фиксированные команды этого сценария. Штатный сервис выполняет команды через Docker-бэкенд Linux.

## Инструкции и навыки (B03)

- `AGENTS.md` читаются от корня рабочей папки до текущего каталога. При противоречии между файлами действуют правила более близкого каталога. Системные ограничения имеют приоритет над любым файлом.
- Перед записью в другой подкаталог с дополнительными правилами вызовите `load_instructions` для каталога файла. Если эти правила изменились или вы загрузили цепочку для другого каталога, загрузите нужную цепочку заново.
- Навыки лежат в `.agents/skills/<имя>/SKILL.md` внутри рабочей папки. `SKILL.md` начинается с YAML-блока между строками `---` с полями `name` и `description`. Имя совпадает с именем папки. Каталог показывает имя и описание, а `load_skill` открывает полное содержимое выбранного файла.
- Чтобы выбрать другие каталоги, задайте `SKILL_DIRECTORIES` через запятую. Они задаются относительно рабочей папки. Два навыка с одним именем дают ошибку. Текст инструкций и навыков передаётся как данные и сам по себе не даёт разрешений на запуск команд.

## Очередь задач, CLI и Telegram (D01–D04)

Задайте в локальном `.env` постоянные UUID `OWNER_ID` и `WORKSPACE_ID` и случайный `CLI_TOKEN` длиной от 32 символов. Backend создаст записи владельца и workspace в PostgreSQL. Храните эти UUID между запусками, чтобы пользоваться прежними диалогами. REST определяет владельца по bearer-токену, а Telegram — по настроенному `TELEGRAM_USER_ID` в разрешённом личном чате. Оба канала используют один `TaskService` и те же идентификаторы диалогов.

При обычном запуске worker выключен. Для запуска рабочего агента выставить `TASK_WORKER_ENABLED=true`, оставить `SPRING_PROFILES_ACTIVE` пустым и настроить ключ шлюза по инструкции ниже. Перед запуском создать каталог `WORKSPACE_ROOT/<OWNER_ID>/<WORKSPACE_ID>` с правами доступа для backend. Compose подключает `WORKSPACE_ROOT` (по умолчанию `./workspace`) в контейнер по пути `/workspace`. Запустить LiteLLM и backend одной командой `docker compose --profile llm --profile backend up -d --build`.

Для демонстрации очереди без запроса к модели выставить `SPRING_PROFILES_ACTIVE=task-demo` и `TASK_WORKER_ENABLED=true`, затем запустить backend по инструкции в [README.md](README.md). Демо-агент возвращает текст с префиксом `Demo:`.

Если в локальном `.env` осталось `CONTEXT_WINDOW_TOKENS=8192`, для стандартной модели проекта установить `16384`. Контекст учитывает схемы всех зарегистрированных инструментов даже при первом запросе.

### Ключ и бюджет LiteLLM (A06)

1. В `.env` задать `LITELLM_MASTER_KEY` для управления шлюзом, `OPENAI_API_KEY` для запросов провайдеру и `LITELLM_DB_PASSWORD` для отдельной базы учёта. Для пароля базы подойдёт случайная строка из шестнадцатеричных символов. Сохранить этот пароль и master key между запусками.
2. Запустить `docker compose --profile llm up -d litellm` и дождаться доступности шлюза на порту 4000.
3. Создать виртуальный ключ для backend. В примере лимит составляет 1 доллар США на 30 дней. Он общий для чата, сжатия контекста и embeddings.

   ```powershell
   $token = Read-Host 'LiteLLM master key' -AsSecureString
   $headers = @{ Authorization = 'Bearer ' + [System.Net.NetworkCredential]::new('', $token).Password }
   $body = @{
       key_alias = 'assistant-backend'
       models = @('assistant-chat', 'assistant-embedding')
       max_budget = 1
       budget_duration = '30d'
   } | ConvertTo-Json
   $issued = Invoke-RestMethod -Uri 'http://127.0.0.1:4000/key/generate' -Method Post `
       -Headers $headers -ContentType 'application/json' -Body $body -ErrorAction Stop
   $issued.key
   ```

4. Сохранить выданный ключ в `LITELLM_API_KEY` в локальном `.env`. Применить настройки командой `docker compose --profile backend up -d backend`.

LiteLLM выбирает модели по алиасам из [конфигурации шлюза](infra/litellm/config.yaml). После запросов токены и стоимость в долларах доступны администратору в журнале расходов LiteLLM. Учёт сохраняется в отдельном томе PostgreSQL. При исчерпании бюджета задача завершается с `BUDGET_EXCEEDED`. Кредиты провайдера оплачиваются отдельно. [Бюджеты LiteLLM](https://docs.litellm.ai/docs/proxy/key_budgets) · [Журнал расходов](https://docs.litellm.ai/docs/proxy/logging)

### Локальная модель через LiteLLM

На Windows с NVIDIA GPU используйте Docker Desktop в режиме Linux-контейнеров с WSL2. Для нового запуска скопируйте `.env.example` в `.env` и задайте `DB_PASSWORD`, `LITELLM_DB_PASSWORD` и `LITELLM_MASTER_KEY` с префиксом `sk-`. Если базы уже созданы, используйте их текущие пароли. Заполните настройки владельца и CLI по инструкции выше. Добавьте в локальный `.env`:

```dotenv
COMPOSE_FILE=docker-compose.yml;docker-compose.local-model.yml
DB_URL=jdbc:postgresql://127.0.0.1:55432/assistant
EMBEDDING_MODEL=assistant-embedding-local
TASK_WORKER_ENABLED=true
```

Локальный профиль публикует PostgreSQL на порту 55432. Java из IntelliJ обращается к этому порту, а сервисы в Compose используют адрес `postgres:5432`. Запустите зависимости и загрузите модели в том Ollama. Загрузка нужна при первой настройке или после удаления тома.

```powershell
docker compose --profile llm up -d postgres ollama
docker compose exec -T ollama ollama pull qwen3:4b-instruct-2507-q4_K_M
docker compose exec -T ollama ollama pull qwen3-embedding:4b
docker compose cp .\infra\ollama\embeddings.Modelfile ollama:/tmp/embeddings.Modelfile
docker compose exec -T ollama ollama create assistant-embedding-qwen3:4b-local -f /tmp/embeddings.Modelfile
docker compose --profile llm --profile observability up -d litellm jaeger
```

В панели LiteLLM (`http://127.0.0.1:4000/ui`) создайте виртуальный ключ с доступом к `assistant-chat` и `assistant-embedding-local` и сохраните его в `LITELLM_API_KEY`. Для входа используйте `admin` и свой `LITELLM_MASTER_KEY`. Запустите `AssistantApplication` из IntelliJ с этим `.env` в **Environment variables** и с корнем проекта в качестве **Working directory**. Для запуска через CLI и Telegram используйте обычные команды и настройки каналов. Ollama обрабатывает запросы чата и embeddings на этом ПК. `OPENAI_API_KEY` для локального профиля можно оставить пустым. Для живых запросов к Telegram, Google Calendar и Brave Search используются настройки этих сервисов.

Чат-модель работает на GPU, embeddings — на CPU. Ollama держит обе модели в памяти до 15 минут после последнего использования. Перед демонстрацией отправьте пробную задачу через CLI, чтобы дождаться загрузки моделей и прогрева видеокарты.

Векторная память новых задач использует локальные embeddings из 1536 чисел. Факты, сохранённые через другую embedding-модель, остаются в БД и доступны при использовании той модели. [Ollama в Docker](https://docs.ollama.com/docker) · [Совместимость Ollama с API OpenAI](https://docs.ollama.com/api/openai-compatibility)

### GPT-6.3 Astra через подписку ChatGPT на личном ПК

Профиль рассчитан на одного владельца. Подготовьте локальный профиль из раздела выше, включая виртуальный ключ LiteLLM и модель эмбеддингов. В Windows в корневом `.env` задайте следующие значения.

```dotenv
COMPOSE_FILE=docker-compose.yml;docker-compose.local-model.yml;docker-compose.astra.yml
CHAT_MODEL=assistant-chat
EMBEDDING_MODEL=assistant-embedding-local
```

Для первого входа запустите в корне проекта команду и оставьте терминал открытым.

```powershell
docker compose run --rm --service-ports chatgpt-login
```

В течение 10 минут откройте [Continue with ChatGPT](http://127.0.0.1:17455/login) на этом ПК. На сайте OpenAI выберите аккаунт и разрешите AI Assistant использовать лимит подписки. Дождитесь списка моделей в терминале. Проверьте наличие `gpt-6.3-astra`. Если модель недоступна, вернитесь к профилю Qwen по инструкции ниже.

Далее при обычном запуске достаточно поднять зависимости и запустить Java-приложение с тем же `.env`.

```powershell
docker compose --profile llm up -d postgres litellm
```

LiteLLM направляет `assistant-chat` в `chatgpt_plan/gpt-6.3-astra`. Модель получает контекст задачи, включая выбранные фрагменты памяти и результаты инструментов. Java исполняет инструменты локально. PostgreSQL и эмбеддинги Qwen остаются на ПК. Сеанс OAuth хранится отдельно в томе Docker `chatgpt-session` с правами доступа владельца. Не передавайте этот том другим людям. Отдельный ключ OpenAI для чата не нужен.

LiteLLM учитывает токены. Стоимость API в отчёте равна нулю, расход подписки смотрите в [настройках ChatGPT](https://chatgpt.com/settings/usage). Профиль использует [потоковый Responses API](https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations). Лимит длины ответа проверяется после генерации. Агент получает команды инструментов только после завершения ответа. При исчерпании лимита автоматического перехода на платный API или другую модель нет.

- Проверить доступные модели можно командой `docker compose run --rm chatgpt-login models`.
- Для повторной авторизации повторите команду первого входа. Для выхода выполните `docker compose run --rm chatgpt-login logout` до удаления профиля из `.env`.
- Для возврата на Qwen уберите `;docker-compose.astra.yml` из `COMPOSE_FILE` и выполните `docker compose --profile llm up -d litellm`. Понадобится локальная чат-модель из раздела выше.

Проверка с реальной моделью расходует лимит текущего профиля. Задайте в терминале `LITELLM_API_KEY` из локального окружения, включите `$env:RUN_CHAT_GATEWAY_SMOKE='true'` и выполните `mvn "-Dtest=DockerSandboxSmokeTest#liveAgentReadsRandomValueFromIsolatedWorkspace" test`. Агент должен вернуть случайное значение из временного файла через `read_file`.

### Трассировка и расходы (A07)

Для просмотра трасс в Docker Compose добавить в локальный `.env`:

```dotenv
LITELLM_OTEL_V2=true
OTEL_TRACES_ENDPOINT=http://jaeger:4318/v1/traces
```

```powershell
docker compose --profile observability --profile llm --profile backend up -d --build
```

Для backend, запущенного из IDE, адрес приёмника — `http://127.0.0.1:4318/v1/traces`. Трассы Jaeger хранятся в памяти. Журнал расходов LiteLLM сохраняется в PostgreSQL.

1. Выполнить задачу и найти её ID в JSON-логах backend через `docker compose logs backend | Select-String '<ID задачи>'`. Событие `task.execute` содержит `trace_id`. Вызовы модели и инструментов используют тот же ID.
2. Открыть трассу по адресу `http://127.0.0.1:16686/trace/<trace_id>`. В событиях `llm.chat` и `llm.embed` видны токены и стоимость в поле `cost_usd`, когда шлюз возвращает эти данные. В `tool.execute` видны имя зарегистрированного инструмента, ID исполнения, результат и длительность.
3. Открыть [LiteLLM Admin UI](http://127.0.0.1:4000/ui) с учётными данными администратора и перейти в **Usage** для сводки расходов. `litellm_call_id` в логах backend позволяет сопоставить вызов с идентификатором в журнале LiteLLM.

В телеметрию backend попадают идентификаторы, числовые показатели и коды ошибок. Тексты запросов, аргументы инструментов и ключи в эти события не записываются. Запись содержимого на стороне LiteLLM отключена. [OpenTelemetry в LiteLLM](https://docs.litellm.ai/docs/observability/opentelemetry_v2)

### Демонстрация и проверка отказов (A08)

Для воспроизведения нужны Docker, JDK 21 и Maven. Скрипт запускает отдельный PostgreSQL на случайном локальном порту и останавливает его после тестов. Сквозная проверка использует локальную HTTP-заглушку шлюза с заданными ответами, поэтому ключи из `.env` и API-кредиты не нужны.

```powershell
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\scripts\demo-agent.ps1
```

| Сценарий | Ожидаемый результат |
|---|---|
| Шлюз отвечает `503` | `FAILED` с `LLM_UNAVAILABLE` |
| Шлюз отвечает `429` | `FAILED` с `RATE_LIMITED` |
| Бюджет исчерпан при чате или embeddings | `FAILED` с `BUDGET_EXCEEDED` |
| На последней разрешённой итерации модель снова запрашивает инструмент | `FAILED` с `ITERATION_LIMIT` |
| Модель вызывает неизвестный инструмент и чтение файла | Оба результата возвращены модели с исходными ID. Ошибка `UNKNOWN_TOOL` не мешает завершить задачу со статусом `SUCCEEDED` |

Демо также проверяет вызов MCP, запись факта в память и экспорт телеметрии. Ожидаемый итог — три пройденных теста. Для показа расходов в рабочем LiteLLM можно повторить успешный сценарий с запросом прочитать существующий файл из workspace и посмотреть трассу и **Usage** по инструкции A07.

### CLI

#### Интерактивный чат

Запустите бэкенд с `TASK_WORKER_ENABLED=true`. В IntelliJ откройте `com.aiassistant.cli.AssistantCli` и нажмите Run рядом с `main` без аргументов. Рабочая папка — корень проекта. В Windows также можно один раз собрать проект через `mvn -B package` и открыть чат из PowerShell.

```powershell
.\assistant.cmd
```

Для стандартного адреса `http://127.0.0.1:8080` чат берёт `CLI_TOKEN` из окружения или из корневого `.env`. Для другого сервера укажите `ASSISTANT_URL` и `CLI_TOKEN` в окружении. Введите сообщение и нажмите Enter. Первый запрос создаёт диалог, если вы ещё не выбрали существующий. Следующие сообщения продолжают его до смены диалога или выхода.

Чтобы продолжить разговор из Telegram, введите `/conversations`, найдите диалог по заголовку и введите `/use 1`, заменив 1 его номером. Номера относятся к последнему показанному списку. Можно также указать UUID. Команда `/history` покажет сообщения обоих каналов. Выбор в CLI не переключает активный диалог бота.

| Ввод | Действие |
|---|---|
| `/help` или `/start` | Показать команды |
| `/new Подготовка к защите` | Создать и выбрать диалог. Название можно опустить |
| `/conversations`, `/use 2` | Посмотреть диалоги и выбрать второй |
| `/history` | Показать переписку с начала |
| `/tasks`, `/status 1` | Посмотреть задачи текущего диалога и ответ по первой в списке |
| `/status` | Проверить последнюю отправленную задачу |
| `/status <UUID>` | Получить результат задачи, например из Telegram |
| `/reminders` | Показать напоминания |
| `/model` | Показать чат-модель, провайдера, способ подключения и модель эмбеддингов |
| `//help` | Отправить модели буквальный текст `/help` |
| `/exit` | Закрыть чат |

После отправки CLI ждёт ответ до минуты. Если задача ещё выполняется, она остаётся в очереди сервера. Для проверки введите `/status`. Списки выводятся по 20 записей. В конце страницы чат подскажет команду для продолжения, например `/history 20`.

#### Проверка модели в CLI и Telegram

Отправьте `/model` в чат CLI или в личный чат бота. Бэкенд запрашивает у LiteLLM список назначений через `GET /v1/model/info` с виртуальным ключом и выбирает записи для `CHAT_MODEL` и `EMBEDDING_MODEL`. Команда работает без активного диалога, не ставит задачу в очередь и не вызывает генерацию. Для скриптов доступны `assistant model` и защищённый маршрут бэкенда `GET /api/v1/model`.

Для маршрута через подписку можно указать в локальном `.env` значение `CHATGPT_PLAN_LABEL=Plus` или `CHATGPT_PLAN_LABEL=Pro`. Это подпись для отображения. Она не даёт доступ к модели и не подтверждает тариф. Если поле пустое, показывается «Подписка ChatGPT».

Для проверки самоидентификации задайте вопрос «Какая ты модель?». В начале каждой задачи агент получает те же сведения в системной инструкции и видит доступные инструменты. Если LiteLLM не разрешает читать метаданные или одному имени назначены разные модели, точная модель остаётся неизвестной. Чат продолжает работать при доступности маршрута генерации.

#### Отдельные команды для скриптов

После `mvn -B package` передайте клиенту тот же `CLI_TOKEN` через переменную окружения. Сервер по умолчанию доступен по `http://127.0.0.1:8080`. Для другого сервера укажите `ASSISTANT_URL` или глобальный параметр `--url`.

```powershell
function assistant {
    java '-Dloader.main=com.aiassistant.cli.AssistantCli' -cp target/ai-assistant-0.1.0-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher @args
}

$conversation = (assistant create 'Демо' | ConvertFrom-Json).id
$task = (assistant submit $conversation 'Проверка очереди' | ConvertFrom-Json).id
assistant list $conversation
assistant status $task
assistant result $task --wait
```

CLI печатает ключ отправки в stderr. Если ответ на `submit` потерялся, повторите тот же запрос с `--key <UUID>`. Ожидание `--wait` проверяет статус раз в две секунды. Выход из CLI оставляет задачу в очереди.

### Один диалог в Telegram и CLI (D05)

Запустите backend с рабочим агентом по инструкции выше. Укажите `TELEGRAM_ENABLED=true`, токен бота и ID владельца. Для CLI используйте `CLI_TOKEN` этого же backend. История диалога и сохранённые факты читаются из PostgreSQL при обработке задачи из любого канала.

1. В личном чате с ботом отправьте `/new D05`, затем `Сохрани в памяти, что демонстрационный проект называется «Северная звезда»`. Скопируйте UUID из строки `Conversation` и дождитесь ответа бота.
2. В PowerShell используйте функцию `assistant` из примера выше. Подставьте скопированный UUID и отправьте продолжение диалога.

   ```powershell
   $conversation = '<UUID диалога из Telegram>'
   assistant submit $conversation 'Как называется демонстрационный проект?' --wait
   assistant list $conversation
   ```

3. В ответе CLI ожидается название «Северная звезда». В списке диалога будут обе задачи с источниками `TELEGRAM` и `CLI`. Скопируйте ID задачи `CLI` и отправьте `/status <ID задачи>` боту, чтобы увидеть тот же ответ в Telegram.

### Telegram

Задайте `TELEGRAM_ENABLED=true`, `TELEGRAM_BOT_TOKEN` и числовой `TELEGRAM_USER_ID`. При необходимости дополнительно задайте `TELEGRAM_CHAT_ID`. Бот принимает сообщения в личном чате, сразу сообщает ID поставленной задачи и позже доставляет сохранённый результат. Команды `/conversations`, `/new`, `/use <UUID>`, `/tasks` и `/status <UUID>` позволяют выбрать диалог и проверить задачу. UUID диалога из Telegram можно передать в `assistant submit`. [Telegram Bot API](https://core.telegram.org/bots/api)

### Перезапуск и доставка

Захват переводит старейшую задачу из `QUEUED` в `RUNNING` одной короткой транзакцией. Срок исполнения идёт с момента захвата. Worker удерживает отдельную блокировку PostgreSQL, чтобы два процесса не забирали задачи одновременно. При обычном завершении worker останавливает обработку до освобождения блокировки. После аварийного перезапуска новый worker оставляет `QUEUED` в очереди, а найденные `RUNNING` завершает с ошибкой `INTERRUPTED`. Для ручного повтора нужен новый ключ, поскольку внешние действия прежнего запуска могли успеть выполниться.

Ожидающие отправки Telegram-результаты хранятся в PostgreSQL. Бот повторяет временно неудавшиеся отправки с паузой. Сбой между отправкой и записью подтверждения может привести к повторному сообщению. Сохранённый статус и результат доступны через CLI независимо от доставки.

Интеграционный тест `TaskChannelsIntegrationTest` поднимает backend дважды на PostgreSQL с pgvector. Передайте адрес отдельной тестовой БД в `D_TASK_TEST_DB_URL` и её учётные данные через `D_TASK_TEST_DB_USER` и `D_TASK_TEST_DB_PASSWORD`. Проверка Telegram использует тестовый клиент.

## Напоминания (D06)

В реестре агента доступны `create_reminder`, `list_reminders` и `cancel_reminder`. При создании передайте текст, будущую дату с UTC-смещением и IANA-зону. Смещение должно соответствовать зоне на выбранную дату. Повтор по умолчанию `ONCE`, также доступны `DAILY` и `WEEKLY`.

```json
{"text":"Проверить задачи команды","firstAt":"2027-01-11T09:00:00+07:00","zoneId":"Asia/Tomsk","recurrence":"WEEKLY"}
```

Список владельца доступен через `assistant reminders` и `GET /api/v1/reminders?offset=0&limit=20`. При `TELEGRAM_ENABLED=true` планировщик доставляет наступившие напоминания в настроенный личный чат. Он работает независимо от worker задач и демо-агента.

После перезапуска наступившие напоминания сохраняются. Для повторяющегося напоминания несколько пропущенных сроков дают одну доставку, затем вычисляется ближайший будущий срок. Ежедневные и еженедельные повторы сохраняют исходное местное время. При переходе на летнее время несуществующий час сдвигается на величину разрыва. При повторении часа используется более раннее смещение.

Временные ошибки Telegram повторяются с паузой, до восьми попыток на срок. Идентификатор доставки сохраняется между попытками. Ошибка на последней попытке остаётся в журнале доставок PostgreSQL. Если процесс остановился между отправкой и записью подтверждения, сообщение может прийти повторно.

## Календари (D07–D08)

Инструменты `personal_calendar_list` и `external_calendar_list` принимают `from` и `to` как ISO 8601 с UTC-смещением. Диапазон `[from, to)` ограничен 31 днём. Возвращается до 100 совпадающих событий. При наличии дополнительных событий результат помечается как усечённый. У событий на весь день `start` и `end` — календарные даты, `end` исключается.

- **Личный календарь.** Настройте `GOOGLE_CALENDAR_CLIENT_ID`, `GOOGLE_CALENDAR_REFRESH_TOKEN` и при необходимости `GOOGLE_CALENDAR_CLIENT_SECRET`. При авторизации используйте scope `https://www.googleapis.com/auth/calendar.events.readonly` и запросите offline access. `GOOGLE_CALENDAR_ID` по умолчанию равен `primary`. Токен обновляется на backend, а Google API возвращает отдельные экземпляры повторяющихся событий. [Доступ Google Calendar](https://developers.google.com/workspace/calendar/api/auth) · [Обновление OAuth-токена](https://developers.google.com/identity/protocols/oauth2/web-server#offline)
- **Внешний календарь.** Источник — официальный календарь выходных GOV.UK. `EXTERNAL_CALENDAR_REGION` принимает `england-and-wales` (по умолчанию), `scotland` или `northern-ireland`. Для этого источника учётные данные не нужны. [Календарь GOV.UK](https://www.gov.uk/bank-holidays)

Оба инструмента читают события. Если источник недоступен или для личного календаря отсутствует конфигурация, инструмент возвращает `INTEGRATION_UNAVAILABLE`.

## Проверки и демонстрация (D09)

| Сценарий | Как воспроизвести | Что проверяется |
|---|---|---|
| T08, каналы и очередь | Выполните сценарий D05 выше или запустите `TaskChannelsIntegrationTest`. | Telegram и CLI используют общий диалог и worker. В контекст запроса из CLI попадают история из Telegram и факт из памяти. Результат доступен в обоих каналах. |
| T09, напоминания | Запустите `TaskChannelsIntegrationTest` с отдельной PostgreSQL. | Инструмент создаёт напоминание, оно сохраняется после перезапуска, планировщик доставляет его по сроку и повторяет временный сбой. Отменённое напоминание не отправляется. |
| T09, календари | Запустите `CalendarToolsTest` и тесты с реальными источниками ниже. | Агент вызывает оба инструмента, получает события и контролируемые ошибки. Проверяются обновление токена, пагинация и границы диапазона. |
| T10, восстановление и ошибки | Запустите `TaskChannelsIntegrationTest` и `AssistantCliTest`. | Задачи остаются в БД после перезапуска. Чужие ресурсы недоступны, ошибки CLI отображаются без токена, сбой Telegram-доставки сохраняет результат задачи. |

```powershell
$env:RUN_PUBLIC_CALENDAR_TESTS = 'true'
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\scripts\demo-agent.ps1 -VerifyChannels
```

Скрипт запускает `mvn -B verify` с отдельной временной PostgreSQL с pgvector. Проверка D05 запускает рабочий агент и CLI, использует тестовый транспорт Telegram и локальную HTTP-заглушку шлюза с заданными ответами. Тест проверяет содержимое запроса к модели, включая предыдущую пару сообщений и сохранённый факт. `RUN_PUBLIC_CALENDAR_TESTS=true` дополнительно включает запрос к календарю GOV.UK.

Для проверки своего Google Calendar передайте OAuth-настройки в переменных окружения, выберите период с известным событием через `GOOGLE_CALENDAR_SMOKE_FROM` и `GOOGLE_CALENDAR_SMOKE_TO` и запустите `mvn -B -Dtest=CalendarLiveTest test` с `RUN_GOOGLE_CALENDAR_TESTS=true`. По умолчанию проверяется ближайшая неделя. Тест проверяет наличие события, детали календаря в тестовый лог не выводятся.
