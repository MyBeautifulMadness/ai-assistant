# AI Assistant <<бурмалда эдишн>>

## Сборка

Нужны JDK 21 и Maven 3.9+. Команды запускаются из корня репозитория.

```powershell
mvn -B verify
```

Тесты `LiteLlmClientTest` поднимают локальный HTTP-сервер и выполняются без Docker и ключей провайдера.

## LiteLLM Proxy (A01)

1. При первом запуске скопируйте `.env.example` в `.env` и задайте `DB_PASSWORD`, `LITELLM_MASTER_KEY` (случайный ключ с префиксом `sk-`) и `OPENAI_API_KEY`. Compose требует `DB_PASSWORD` при загрузке общего файла конфигурации. Храните значения локально в `.env`.
2. Запустите Docker и прокси. Алиасы `assistant-chat` и `assistant-embedding` заданы в `infra/litellm/config.yaml`.

   ```powershell
   docker compose --profile llm config --quiet
   docker compose --profile llm up -d litellm
   ```

3. В PowerShell 7 проверьте доступ к алиасам. Введите тот же ключ прокси, что и в `.env`. Запрос к списку моделей не выполняет инференс.

   ```powershell
   $proxyToken = Read-Host 'LiteLLM master key' -AsSecureString
   $proxyAuth = @{ Authentication = 'Bearer'; Token = $proxyToken }
   (Invoke-RestMethod @proxyAuth -Uri 'http://127.0.0.1:4000/v1/models').data.id
   ```

4. Для приёмки A01 выполните запрос через прокси. Этот шаг расходует токены провайдера.

   ```powershell
   $smokeBody = @{
       model = 'assistant-chat'
       messages = @(@{ role = 'user'; content = 'Say hello in one sentence.' })
       max_completion_tokens = 32
   } | ConvertTo-Json -Depth 4
   (Invoke-RestMethod @proxyAuth -Uri 'http://127.0.0.1:4000/v1/chat/completions' `
       -Method Post -ContentType 'application/json' -Body $smokeBody).choices[0].message.content
   ```

При запуске Java из IDE передайте `LLM_BASE_URL=http://127.0.0.1:4000` и `LITELLM_MASTER_KEY` через окружение запуска. Spring Boot сам `.env` не загружает. Ключ провайдера используется в контейнере прокси.

## Песочница Linux/Bash (B01)

Песочница выполняет команду в отдельном контейнере с Linux и Bash. Для проверки нужен работающий локальный Docker Engine. На Windows запустите Docker Desktop в режиме Linux-контейнеров.

```powershell
docker pull docker.io/library/bash:5.2@sha256:2cf7ddaf5f6369c16a0359e3bd48e54ada211a2e4e90d87532ad2958d642bdd5
$env:RUN_DOCKER_SANDBOX_TESTS = 'true'
mvn -B -Dtest=DockerSandboxSmokeTest test
Remove-Item Env:RUN_DOCKER_SANDBOX_TESTS
```

Тест создаёт временную папку, запускает команду и проверяет, что результат записан в эту папку. Доступ к базе данных и ключи LiteLLM для теста не нужны.

Для запуска приложения с песочницей передайте `SANDBOX_ENABLED=true` и `WORKSPACE_ROOT` в окружение Java. Сервер ожидает заранее созданную папку `WORKSPACE_ROOT/<ownerId>/<workspaceId>`. На Linux задайте `SANDBOX_UID` и `SANDBOX_GID` пользователя с доступом к этой папке.

## Инструкции и навыки (B03)

- `AGENTS.md` читаются от корня рабочей папки до текущего каталога. При противоречии между файлами действуют правила более близкого каталога. Системные ограничения имеют приоритет над любым файлом.
- Перед записью в другой подкаталог с дополнительными правилами вызовите `load_instructions` для каталога файла. Если эти правила изменились или вы загрузили цепочку для другого каталога, загрузите нужную цепочку заново.
- Навыки лежат в `.agents/skills/<имя>/SKILL.md` внутри рабочей папки. `SKILL.md` начинается с YAML-блока между строками `---` с полями `name` и `description`. Имя совпадает с именем папки. Каталог показывает имя и описание, а `load_skill` открывает полное содержимое выбранного файла.
- Чтобы выбрать другие каталоги, задайте `SKILL_DIRECTORIES` через запятую. Они задаются относительно рабочей папки. Два навыка с одним именем дают ошибку. Текст инструкций и навыков передаётся как данные и сам по себе не даёт разрешений на запуск команд.
