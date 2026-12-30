# Text to SQL v2 for Mac

**[Windows PowerShell](docs/SETUP.md#windows) · [Linux](docs/SETUP.md#linux) · [macOS](docs/SETUP.md#macos) · [Build the JAR](docs/SETUP.md#build-from-source) · [Configure Gemini](docs/SETUP.md#enable-gemini-on-any-platform)**

Use the source ZIP for Docker on any platform. The Mac bundle also includes native launchers. For live Gemini, enter your own key in the private `.env`. The [Gemini template](config/gemini.env.example) contains no credentials. Keep existing database credentials intact.

**Start with Run Demo.command.** This release contains the version 2.11.4 application JAR built with Spring Boot, a local PostgreSQL 17.5 runtime, sample data and the complete Java source. It uses Java 17 and the Mac's Python 3. Both were present on the Mac used to test this release. You can run the demo without Docker, Maven, a model key or an internet connection.

The [private query MCP](docs/QUERY-MCP.md) checks plan estimates, report rates and concurrency in both modes. Its defaults need no configuration.

## Run the demo

1. Extract the whole ZIP to a writable folder. Double-click **Run Demo.command**. Alternatively open Terminal in that folder and run `./"Run Demo.command"`.
2. Keep Terminal open. The launcher displays a local URL and opens the [sign-in page](http://127.0.0.1:8080/login.html). If port 8080 is busy, use the address printed by the launcher.
3. Enter **employee** on the sign-in page. In Terminal at `Login or stop >`, type **employee** and press **Return** to copy its private password. Paste with **⌘V** and choose **Sign in**. The branch overview shows totals across all dates. Scroll down to ask a question.
4. Under **Try an example**, choose **How many loans did we issue in January 2026?** The initial result is **4**. Expand the SQL and interpretation. Choose **Ask a follow-up**, select **What about February?** and submit. The result is **1**. Choose **Ask a follow-up** again and select **Break that down by loan type.** The result is **AUTO, 1**.
5. Ask **How many loans did we issue in Jan 2026?** The calendar month is equivalent. Look for **Semantic match** and a fresh count of **4**.
6. Try **What was the total principal issued in January 2026?** followed by **What was the total disbursed value in January 2026?** They use the same metric. The second question should show **Semantic match** with **920000**. Repeat it to see **Plan reused**.
7. Use **Sign out**. Enter **customer**, then type **customer** in Terminal and press Return. Paste the matching password and sign in. You will see three accounts and four loans. Switch to **customer2** for two accounts and two loans. The ₹45,000 joint savings account belongs to both customers.
8. Type **stop** in the launcher and press Return to stop the app and PostgreSQL. Catalog and login changes persist. The in-memory cache clears on restart.

Offline mode uses local recordings for the interpretation. Java compiles SQL locally. The same plan cache also works with a live model. Existing v2.2 database snapshots load automatically and any old lists of questions are ignored.

## Compare the logins

| Username | What opens |
|---|---|
| `employee` | [Branch reports](docs/employee.png) for branch 10. Banking v1 shows 6 issued loans. |
| `employee2` | Branch 20 reports. Banking v1 shows 1 issued loan. |
| `customer` | [Personal accounts and loans](docs/customer.png) with dated balances and loan principal. |
| `customer2` | A second customer's products, including the shared account. |
| `admin` | Catalog onboarding and login management. This login cannot read the customer or employee reports. |

Sign out before switching users. The browser session expires after 15 minutes of inactivity. The app determines access from each login. No API key or company password is needed. These are local demo identities and synthetic records. The dashboard uses PostgreSQL in either model mode. The employee figures follow the published reporting rules. The loan list shows original principal. This can differ from the remaining amount due.

## Add a login without restarting

1. Sign in as **admin**. Open **Manage logins** and choose **Create login**.
2. Enter an unused username such as `customer3`. Select **banking · CUSTOMER**, tenant ID **1** and subject ID **103**. This customer already exists in the sample database.
3. Set a unique password of at least 12 characters and at most 72 UTF-8 bytes. Choose **Create login**. Use a private browser window to sign in immediately as the new user. The customer has one open account in the sample bank.
4. In the admin window, choose **Disable login** and enter the new username. The customer's next request requires a fresh sign-in. Use **Enable login** to restore access or **Reset password** to change the credential.

The Terminal prompt copies only the original sample passwords. A reset replaces the database credential and survives a restart. The launcher cannot retrieve the new password. Creating a customer record alone grants no access. An administrator must link a login to an existing subject or unit.

## Demonstrate metadata onboarding

Sign out, then use **admin** on the same sign-in page. Type **admin** at the Terminal prompt to copy the admin password. Select **Library circulation v1** and publish it. Sign out, then sign in as **librarian**. Ask **Break down open checkouts in January 2026 by channel**. The two counts are DESK 2 and KIOSK 1.

To test independent intent caching, ask **How many open checkouts in January 2026?** followed by **How many books checked out in January 2026 are still on loan?** The second response should show **Intent match** and the same count of **3**. Both queries read PostgreSQL.

An admin can also publish **Retail banking v2**. Repeat the first employee question. The count changes to **3** because the updated definition excludes card loans. No restart is needed.

## Connect a model

Stop demo mode before opening **Run Live.command**. Create a private settings file with `touch .env && chmod 600 .env`. Follow the [provider table](README.md#2-choose-how-to-run-questions) for OpenAI, Gemini, Ollama or a compatible server. Edit the file locally, then reopen **Run Live.command**. For example, use your own Gemini model ID and key here.

```dotenv
MODEL_MODE=live
LLM_PROVIDER=gemini
MODEL_NAME=gemini-flash-latest
GEMINI_FALLBACK_MODEL=gemini-flash-lite-latest
MODEL_KEY=
MODEL_URL=
MODEL_TIMEOUT_MS=60000
MODEL_MAX_RETRIES=1
MODEL_RETRY_DELAY_MS=1000
MODEL_OPEN_SECONDS=30
```

The live launcher reads the model settings from the file or environment. Both launchers accept the optional cache settings below. The two launchers share the local database. Neither launcher switches modes automatically. A model and provider account are not included.

**Gemini availability fallback** — Set `GEMINI_FALLBACK_MODEL=gemini-flash-lite-latest` with `LLM_PROVIDER=gemini` and a different primary such as `MODEL_NAME=gemini-flash-latest`. Leave the fallback blank to disable it. Restart after changing settings.

Each discovery or final intent call starts on the primary. After HTTP 408, 500, 502, 503, 504 or an HTTP timeout, the next permitted retry uses the configured backup. With one retry and a 60-second timeout, one provider round can take about 121 seconds including the one-second delay. Setting `MODEL_MAX_RETRIES=0` disables retry and fallback. A temporary HTTP 429 retains the current model. A confirmed daily Gemini limit stops retries and reports MODEL_QUOTA_EXHAUSTED. When Gemini supplies a retry delay the app pauses that endpoint in memory for the indicated period, up to a day. Invalid credentials, unsafe outputs, invalid JSON and failed validation do not initiate fallback. Both models use the same API key, scoped request body, validation and circuit breaker. Both may be unavailable during a shared outage. Each attempt may be billable.

By default each live chat attempt has 10 seconds. A temporary failure gets one more attempt after 1 second. If both attempts fail, Spring pauses live chat for 30 seconds. To adjust this, set `MODEL_TIMEOUT_MS`, `MODEL_MAX_RETRIES`, `MODEL_RETRY_DELAY_MS` or `MODEL_OPEN_SECONDS` in `.env` and restart Run Live.command. See [the settings table](README.md#2-choose-how-to-run-questions). Run Demo.command uses local recordings and makes no chat requests.

Live mode requires tool calling and JSON output. The embedded MCP server retrieves approved metadata on demand. See [MCP](docs/MCP.md). Only send synthetic, nonprivate questions. Live mode sends the question and authorized metadata. Java builds the SQL locally. Read [the guardrails](docs/QUESTION-FLOW.md) before using live mode.

## Follow-up questions

Select **Ask a follow-up** after a supported answer. The browser shows the report and period you are refining. A new question starts independently. Offline mode lists recorded refinements, while live mode can interpret new wording. The interpretation prompt can include the previous validated intent. No earlier messages or answer rows are shared.

To see a join added during a conversation, ask **What was the total deposit amount in January 2026?** as **employee**. Choose **Ask a follow-up** and select **Only savings accounts.** The total changes from ₹20,000 to ₹15,000. Expand the SQL to see the account join. Follow up with **What about February?** to get ₹750.

The latest intent expires after 15 minutes by default. Either launcher accepts `CONVERSATION_TTL_SECONDS=900` and `CONVERSATION_MAX_ENTRIES=256` in the private `.env` file. Set either to zero to disable memory. A changed catalog, different sign-in or restart requires a fresh question.

## Adjust the cache

Each login reuses only plans for its access scope, active catalog and current UTC date. The app keeps at most 256 entries in memory for up to 15 minutes. Results always come from PostgreSQL. Restarting clears the cache.

The default local matcher works without an embedding endpoint or a key. In `.env`, set `SEMANTIC_CACHE_ENABLED=false` to skip similarity search and keep intent caching. Set `INTENT_CACHE_ENABLED=false` as well to keep only exact repeats. Change `PLAN_CACHE_MAX_ENTRIES=256` and `PLAN_CACHE_TTL_SECONDS=900` to adjust the bounds. Setting either limit to zero disables all plan reuse. Restart to apply changes. The [question flow](docs/QUESTION-FLOW.md) explains how to opt into an external embedding model in live mode and what it receives.

## Keep local data private

To upgrade a previous Mac demo, stop it first and retain a private backup. Extract the new release separately. To keep your data, copy the entire hidden `.local-demo` directory into the new folder before its first launch. Keep the matching credentials and database together. The launcher installs missing login tables and preserves existing data. Custom logins from older configuration files must be provisioned through **Manage logins**.

After the first run, the hidden `.local-demo` directory contains a private login file, logs and the database. Keep this directory and any `.env` private. Share the original ZIP only. The launcher binds services to loopback and requires a writable local directory. Use the [source and Docker instructions](README.md) for a separate Compose deployment. Docker has its own credentials and volume. The [verification notes](docs/VERIFICATION.md) describe exactly what was tested.

## Project documentation

[Setup](README.md) | [High-level design](docs/HLD.md) | [Low-level design](docs/LLD.md) | [Code walkthrough](docs/CLASS-WALKTHROUGH.md)
