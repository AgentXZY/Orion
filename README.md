<div align="center">

<img src="docs/assets/orion-banner.png" alt="Orion" width="820">

### Tell it the goal. Watch it use the browser.

Orion is an AI browser agent built with Java and Spring Boot. It turns a plain-English goal into a plan, then carries it out in a real Chrome window, checking its work as it goes.

![Java 21](https://img.shields.io/badge/Java-21-4F8DF7?style=flat-square&logo=openjdk&logoColor=white&labelColor=050B18)
![Spring Boot 4.0.7](https://img.shields.io/badge/Spring_Boot-4.0.7-4F8DF7?style=flat-square&logo=springboot&logoColor=white&labelColor=050B18)
![Playwright 1.60](https://img.shields.io/badge/Playwright-1.60-4F8DF7?style=flat-square&labelColor=050B18)
![Maven](https://img.shields.io/badge/Build-Maven-4F8DF7?style=flat-square&logo=apachemaven&logoColor=white&labelColor=050B18)

[How it works](#how-it-works) · [Features](#features) · [Quick start](#quick-start) · [Configuration](#configuration) · [Safety](#safety)

</div>

---

## What it does

Give Orion a goal such as:

> *"Go to practicesoftwaretesting.com, filter products by Power Tools, sort by price high to low, open the first product, set the quantity to 2 and add it to the cart."*

There are no selectors to write and no scripts to record. Orion chooses where to start, reads each page, picks the next action, and replans when something doesn't work.

<!-- Screenshots / demo GIF: add the files to docs/assets/ and embed them here. -->

## How it works

```mermaid
flowchart TD
    G([Your goal]) --> P[Planner LLM<br/>start URL + steps]
    P --> S[Snapshot<br/>read the live page]
    S --> D{Few DOM elements?}
    D -- yes --> V[Mirage vision<br/>detect from screenshot]
    D -- no --> R[Rank elements<br/>for the current step]
    V --> R
    R --> E[Executor LLM<br/>choose one action]
    E --> C[Guards<br/>pre-flight + safety gate]
    C --> A[Act in Chrome<br/>via Playwright]
    A --> S
    E -- blocked --> P
    C -- requirements missing --> P
    A -- repeated failures --> P
    E -- complete --> Z([Done])
```

Orion uses two models. A stronger **planner** runs at the start and again on each replan. A faster **executor** runs at every step and chooses a single action: click, fill, select, press, scroll or navigate.

## Features

| | |
|---|---|
| **Plans with evidence** | Every step has an expected outcome, so the plan moves forward on what the page shows. |
| **Recovers by itself** | Blocked steps, repeated failures and ineffective clicks trigger a replan, up to a set limit. |
| **Reliable targeting** | The model sees short IDs like `E3`, which Orion maps back to real elements. If an element isn't listed, Orion can find it by its visible text. |
| **Vision fallback** | When the DOM reveals little, such as on canvas apps, the optional Mirage server detects elements from a screenshot. |
| **Pre-flight checks** | Before a final click such as *Generate*, *Submit* or *Download*, Orion compares the live page with your goal. |
| **Double-toggle guard** | Prevents a second click from undoing an item that is already selected. |
| **Live HUD** | An on-screen overlay and animated cursor show what the agent is doing. |
| **Tabs and downloads** | Follows new tabs and saves downloads to your `Downloads` folder. |
| **Step timings** | Logs time spent on DOM, vision, embeddings, LLM calls and actions. |

## Quick start

### You need

- JDK 21 or newer
- Google Chrome
- An OpenAI-compatible API that offers chat completions and embeddings, such as OpenRouter

Maven is included through the wrapper.

### 1. Clone

```bash
git clone -b mirage-v2 https://github.com/AgentXZY/aether-web-automation.git orion
cd orion
```

### 2. Add your settings

Create `src/main/resources/application.properties`. Git ignores this file, so your key stays out of the repository.

```properties
spring.application.name=orion

API_URL=https://your-provider.example/v1/chat/completions
API_KEY=your-api-key
PLANNER_MODEL=your-planner-model
LLM_MODEL=your-executor-model
EMBEDDING_MODEL=your-embedding-model
```

`API_URL` must be the full chat completions URL. Orion replaces `/chat/completions` with `/embeddings` to find the embeddings endpoint.

### 3. Run a goal

**macOS / Linux**

```bash
./mvnw spring-boot:run -Dspring-boot.run.arguments="search Wikipedia for Chandigarh and open its article"
```

**Windows (PowerShell)**

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=search Wikipedia for Chandigarh and open its article"
```

> [!IMPORTANT]
> Always pass a goal. Without one, Orion immediately runs the sample goal in `OrionApplication.java`.

To watch without acting, add `--aether.agent.dry-run=true` to the arguments. Orion still opens pages, but only highlights and logs its click and fill targets.

## Configuration

All of these are optional. Set them in `application.properties`, or pass them as `--name=value` arguments.

| Setting | Default | Purpose |
|---|---|---|
| `aether.agent.max-steps` | `25` | Maximum steps per run |
| `aether.agent.max-replans` | `3` | Maximum replans per run |
| `aether.agent.headless` | `false` | Run Chrome without a window |
| `aether.agent.hud` | `true` | Show the overlay and cursor |
| `aether.agent.dry-run` | `false` | Highlight clicks and fills without performing them |
| `aether.agent.confirm-sensitive` | `true` | Ask before sensitive actions |
| `aether.agent.human-wait-seconds` | `180` | Time allowed for a manual sign-in or CAPTCHA |
| `aether.agent.preflight-max-retries` | `2` | Pre-flight blocks allowed before proceeding anyway |
| `aether.llm.max-elements` | `40` | Page elements shown to the executor |
| `aether.llm.timeout-seconds` | `60` | LLM request timeout |
| `aether.vision.enabled` | `true` | Use the vision fallback |
| `aether.vision.url` | `http://localhost:8001/vision/parse` | Mirage server address |
| `aether.vision.dom-threshold` | `15` | Use vision when fewer DOM elements are found |

*Settings keep the `aether` prefix from the project's earlier name.*

### Mirage vision (optional)

The Mirage server is separate and is not included in this repository. If it isn't running, Orion continues with the DOM alone.

## Safety

- **You confirm sensitive clicks.** Orion asks in the console before actions that look like payments, orders, bookings, account deletion or fund transfers. In headless mode it stops instead.
- **You handle sign-ins.** At a login or CAPTCHA page, Orion pauses while you complete it.
- **Sensitive fields are redacted.** Values in detected password and card-number fields are hidden from logs and action history.

> [!WARNING]
> The confirmation check matches button text against known English phrases, so it can miss some. Supervise runs that involve money or important accounts, and avoid `aether.agent.auto-approve=true` unless you accept that risk.

Page content is sent to your configured AI provider. Orion keeps its own Chrome profile in `~/.aether-chrome-profile`, which can hold signed-in sessions, so treat that folder as private. Use Orion only where automation is permitted.

## Project structure

```text
src/main/java/com/web_auto/orion/
├── OrionApplication.java           Entry point
├── model/                          Actions, elements, plan steps, metrics
└── service/
    ├── ExecutionLoopService.java   Agent loop, guards, HUD
    ├── LlmClient.java              Planner, executor, pre-flight prompts
    ├── SnapshotEngine.java         Reads and ranks page elements
    ├── LocatorResolver.java        Finds elements by ID or visible text
    ├── EmbeddingClient.java        Semantic ranking
    └── VisionClient.java           Mirage vision client
```

## Tests

```bash
./mvnw clean verify
```

The live browser run is disabled during tests. The application context test still needs the five required settings above to be present.

---

<div align="center">
<sub><b>ORION</b> · AI-powered browser automation</sub>
</div>
