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
