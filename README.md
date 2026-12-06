# AI Assistant

Для запуска нужен Docker с Compose. Команды выполняются в PowerShell из корня репозитория.

1. Создать файл `.env` из шаблона, если его ещё нет.

   ```powershell
   Copy-Item .env.example .env
   ```

2. Указать пароль PostgreSQL в `.env`. Значение ниже приведено для примера.

   ```dotenv
   DB_PASSWORD=your-local-password
   ```

3. Запустить сервер. Docker Compose соберёт приложение и запустит PostgreSQL.

   ```powershell
   docker compose --profile backend up -d --build
   ```

4. Проверить работу сервера одним запросом после запуска. Ожидаемый ответ — статус `UP`.

   ```powershell
   Invoke-RestMethod -Uri 'http://127.0.0.1:8080/actuator/health'
   ```
