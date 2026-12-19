# HelloAI

> **Say it once. Get a team of AI.**

<p align="center">
  <img src="https://img.shields.io/badge/License-MIT-7C3AED" alt="License MIT">
  <img src="https://img.shields.io/badge/JDK-17-orange" alt="JDK 17">
  <img src="https://img.shields.io/badge/Spring%20Boot-3.4.10-6DB33F" alt="Spring Boot 3.4.10">
  <img src="https://img.shields.io/badge/Vue-3.x-4FC08D" alt="Vue 3">
  <img src="https://img.shields.io/badge/Protocol-MCP-blue" alt="MCP">
</p>

You probably already have several AIs on your computer: Trae writes code, Qoder fixes bugs, Claude Code runs commands... but they don't know each other. Breaking down tasks, handing them out, chasing progress and accepting the result — all of that is still on you.

HelloAI takes the **project manager** role for you:

**You describe the requirement once in your personal workbench. It decomposes the task, dispatches it to AIs on your terminals to run in parallel, sends anything substandard back with concrete fixes, delivers code tasks on Git branches with real diff audits, and finally merges everything into one deliverable in your hands.**

Throughout, you only describe the requirement and confirm the plan once.

<p align="center">
  <img src="doc/images/gif/full-cycle.gif" alt="HelloAI full lifecycle: workbench chat → convert to task → detail confirmation → AI decomposition drafts → confirm & dispatch → task completion → Git delivery" width="960">
</p>

<p align="center"><sub>One GIF, the full lifecycle: workbench chat → convert to task → detail confirmation → AI decomposition drafts → confirm & dispatch → task completion → Git delivery (recorded from the real UI)</sub></p>

**What makes it different from other AI platforms?**

- **Not limited to its own models** — besides built-in models, it puts the AI software already installed on your other computers (Trae / Qoder / Claude Code...) to work in the same room. Cross-terminal, cross-vendor, without changing a single line of their code
- **Not "done when it finishes"** — every deliverable is checked item by item by an AI reviewer: failures go back with concrete feedback; if it keeps failing, the task stops and waits for you instead of pretending to finish
- **Code tasks go through a Git loop** — every executor gets its own branch, the platform pulls real commits for diff audit, accepts them item by item, then merges and publishes; the delivery panel shows workspace, changes and acceptance verdicts at a glance
- **Accountable for results only** — you don't care how it decomposes or dispatches. You want an outcome, and an outcome is what it delivers

> 📖 Positioning, industry layers and comparison → [`doc/产品定位与对比.md`](doc/产品定位与对比.md) (Chinese)

---

## 🎬 Quick start: from one sentence to one deliverable

### ① Workbench: describe the need, optionally with a repo and branch

- Login lands on the **personal workbench** (`/workbench`): describe what you need like a chat, refine it over multiple rounds; the input can carry project context (e.g. `sport-test ⑂ main`).
- You can also include a **Gitee open-source repository + branch** right in the message (e.g. "`https://gitee.com/xxxx` on `master`, help me..."), and the AI will clarify based on both the repo code and your project context.

<p align="center">
  <img src="doc/images/2026-12-19-workbench.png" alt="Personal workbench: multi-turn chat, project context and recent tasks" width="860">
</p>

### ② Tick messages, convert to a task in one click — a WeChat-style multi-select

- When the requirement is clear, click **"Convert to task"** under any assistant message → enters **multi-select mode**: tick the key rounds just like forwarding several WeChat messages.
- The bottom bar shows "N messages selected · merged into 1 task" live; click **"Convert to task"** and the selected rounds are synthesized into **one task description** (not copy-paste: the context is stitched together automatically).

<p align="center">
  <img src="doc/images/gif/workbench-to-task.gif" alt="Personal workbench: click Convert to task → tick rounds → merge into one task" width="960">
</p>

### ③ Requirement chat: detail confirmation + Git intent detection and task branch

- After conversion the platform derives the conversation into the **New conversation (requirement chat)** page to keep confirming details with the AI (screenshots welcome); open points are turned into cards for item-by-item confirmation (approach, rationale, anti-goals) before the final plan.
- **Git tasks get AI intent detection**: when it detects a possible "modify repository code" task, it asks again: "Is this a task that modifies repository code?". Choose "Yes" and provide **repository credentials** for preflight (used only to pull code and submit results); the platform then creates a task-level branch `helloai/t{taskId}` in the repository (e.g. `helloai/t2133032037943418881`).

<p align="center">
  <img src="doc/images/2026-12-19-requirement-detail.png" alt="Requirement chat: AI confirms details and trade-offs item by item" width="860">
</p>

### ④ AI task decomposition: confirm the plan, get dependency-aware subtask drafts

- The Planner first asks about boundaries, scope and trade-offs, and produces a final **Plan** (key points, your choices, anti-goals); after you confirm, click **"Create task and auto-decompose"** — or use **"Decompose directly"** in one step.
- Decomposition runs in the background and ends in **Draft to confirm** status; click **"Review drafts"** to see the AI-decomposed subtasks, priorities and **dependencies** (e.g. `#1 → #2 / #3 → #4`). Expand each row to check details, and click "Confirm and dispatch" once self-check passes; if a decomposition is off you can edit, split further, regenerate or "Reject and re-decompose", and running tasks can be decomposed again when they turn out bigger than expected.

<p align="center">
  <img src="doc/images/gif/ai-task-decompose.gif" alt="Task management → Review drafts: AI decomposes into 4 dependency-aware subtask drafts" width="960">
</p>

<p align="center">
  <img src="doc/images/2026-12-19-requirement-final.png" alt="Requirement chat: final plan and created task" width="860">
</p>

### ⑤ Dispatch: external agents clock in, internal LLM, or mixed collaboration

- Once dispatched, external AI agents (Trae / Qoder / Claude Code on your terminals, connected over MCP) **clock in** and wait for work; the same task can also run on the platform's **internal LLM**, or both kinds of executors can **collaborate** on it.
- Task management has **status filters** (To plan / Decomposing / Draft to confirm / Queued / In progress / Completed / Cancelled) and a gold **GIT** badge; click the description to open task details with **Overview / Git delivery** tabs that show one thing per screen, and the dialog can be maximized.

<p align="center">
  <img src="doc/images/gif/task-status-filter.gif" alt="Task management: filter by status, Git tasks carry the GIT badge" width="960">
</p>

### ⑥ Git delivery loop: isolated branches, real diffs, item-by-item acceptance

<p align="center">
  <img src="doc/images/gif/git-delivery-panel.gif" alt="Task details · Git delivery: workspace, subtask deliveries, change diffs and acceptance" width="960">
</p>

Task details → **"Git delivery"** tab shows four blocks of facts in one view:

| Block | What you see |
|---|---|
| **Workspace** | Project / repository, checked-out branch `helloai/t{taskId}`, project mainline, HEAD and HEAD commit, queue state, cloud path |
| **Subtask deliveries** | Each subtask aggregates its own acceptance / review independently (`verifiedSha → publishedSha`), never overwriting each other |
| **Changes** | Commits attributed to specific subtasks, file list with `+added / −deleted`, green / red line-by-line diff (computed on demand, not stored) |
| **Acceptance** | Machine verdict: acceptance kind (automated / structural / document...), exit code, acceptance command, verified commit |

<p align="center">
  <img src="doc/images/2026-12-19-gitee-task-branch.png" alt="Gitee repository: task delivered, task-level branch helloai/t2133032037943418881 created by the platform" width="860">
</p>

> Text version of the full flow → see "🧬 Git loop for code tasks" below.

---

## 🧱 What does the platform actually manage? Five concepts

The platform doesn't write code for you; it manages these five things:

| Concept | What it is | Why it matters |
|---|---|---|
| **Agent** | A dispatchable executor (built-in model, or an external AI app on your computer) | Identity, capability, online state, concurrency and authorization are all registered — not just a "model name" |
| **Task** | A task asset independent of any conversation | Goal, dependencies, acceptance criteria and state are persisted, so another executor can pick it up |
| **Team** | A temporary collaboration around a task | Formed when the task starts and dissolved when it ends — no permanent org chart to maintain |
| **Artifact** | A transferable, reviewable deliverable | Downstream tasks reference upstream outputs instead of copying chat logs |
| **Delivery** | A delivery process with acceptance gates (not a standalone domain object) | Finished running ≠ delivered; it must pass review, merge and publish |

> **Context can be reassembled; task state must not depend on some AI's chat history to be recovered.**

<sub>The table is a human-facing concept view; actual domain objects (`Task` / `SubTask` / `Agent` / `Team` / `Artifact` / `Review` ...) follow [`doc/HelloAI 项目基线文档.md`](doc/HelloAI%20项目基线文档.md) §4 (Chinese).</sub>

---

## 💎 Why HelloAI?

### Why do you need an AI team?

A single agent can write code, search, analyze, run commands and call tools — but a real feature also needs requirements analysis, technical design, database design, backend, frontend, testing and code review. Having one agent do everything alone isn't necessarily the best approach. HelloAI organizes multiple agents instead:

```text
                    Complex Task
                         │
                         ▼
                      Planner
                         │
              ┌──────────┼──────────┐
              │          │          │
              ▼          ▼          ▼
          Backend     Frontend    Research
           Agent        Agent       Agent
              │          │          │
              └──────────┼──────────┘
                         ▼
                      Reviewer
                         │
                         ▼
                    Final Result
```

> **AI is no longer just a "chatbot" — it's a digital team that can be organized, scheduled, supervised, and reused.**

### The industry gap we fill

| Layer | Problem it solves | Status |
|---|---|---|
| Agent ↔ Tools | Agents querying databases, calling APIs, reading/writing files | ✅ MCP is the de facto standard |
| Agent ↔ Agent | Agents from different vendors discovering, messaging, delegating | ⚠️ Protocol standards exist, but the operational mechanisms don't |
| **Team ↔ Task** | **A group of heterogeneous agents delivering one task as a team** | ✅ **This is where HelloAI sits** |

> **Honest note**: HelloAI is not an implementation of the A2A protocol specification — agents onboard over MCP. The semantics A2A calls for (capability discovery / task delegation / result receipts / long-running tasks with human-in-the-loop) are carried by the platform's own role model + subtask state machine + unified event stream. **We fill in the collaboration mechanics, not another protocol.**

### Compute model: from "one server" to "every terminal you own"

| | Traditional single-host / containerized multi-agent | HelloAI distributed terminal scheduling |
|---|---|---|
| **Compute ceiling** | One server's CPU / VRAM / JVM heap | **Aggregates fragmented compute across N terminals** |
| **Agent ecosystem** | In-framework agents / same-ecosystem nodes | **Cross-terminal, cross-vendor**: Qoder / Trae / Codex CLI / Claude Code connect unmodified |
| **Scaling** | Buy bigger hardware / re-architect into a cluster | **Open one more terminal and paste a SKILL** — that's your "scale-out" |
| **Collaboration** | In-process calls, tightly bound to the framework | Standardized MCP messaging (check-in / pull task / execute / submit / heartbeat) |
| **Cross-vendor teamwork** | Vendors' products don't talk to each other | Subtasks of one parent task can be **relayed between AIs from different vendors on different terminals** |

### How we differ from mainstream options

| | CrewAI / LangGraph | Dify | **HelloAI** |
|---|---|---|---|
| **Focus** | How to **write** agents (framework) | LLM app workflow orchestration | **How to manage agents**: scheduling, acceptance, audit |
| **Compute model** | Single host / in-container | Inside platform nodes | **Distributed terminal aggregation** |
| **Tech stack** | Python | Python | **Enterprise Java** (Spring Boot) |
| **External agent onboarding** | Build against the framework API | Limited to platform-native nodes | **MCP protocol — CLI agents connect unmodified** |
| **Quality loop** | Build it yourself | Assemble inside the workflow | **Built-in dual-track Reviewer + multi-round rework + dead-letter fallback** |
| **Execution traceability** | Mostly logs | Workflow orchestration view | **Dependency DAG / timeline / sequence diagram / quality dashboard** |
| **Deployment** | Library / service | SaaS / self-hosted | **Fully private via Docker Compose** |

---

<a id="quick-start"></a>

## 🚀 Quick Start

Two paths, pick by **what you want to do**:

| | **One-click install (recommended)** | Build from source |
|---|---|---|
| For | Just run it / deploy to your own server | Secondary development / debugging / changing code |
| JDK / Maven / Node | ❌ not needed | ✅ all required |
| Docker + Compose | ✅ | ✅ (middleware only) |
| Source code | ❌ no `git clone` needed | ✅ full |
| First step | one command (script piped to bash) | `git clone` → `mvn package` → `npm run dev` |
| First run | 5–10 min (pulling images) | 10–20 min |

### Option A: One-click install (recommended)

**No JDK / Maven / Node, no `git clone`.** All you need is Docker + Docker Compose (v2).

```bash
curl -fsSL https://gitee.com/undefined_404/helloai/raw/master/deploy/install.sh | bash
```

It fetches the **37 KB** quickstart package from the [Gitee release](https://gitee.com/undefined_404/helloai/releases), lays it out in `./helloai`, and brings up the whole stack. `app` / `web` use prebuilt images on public ACR — anonymously pullable, no login. The installer defaults to the latest release (currently `v0.3.0`) instead of tracking `master`; pass `HELLOAI_REF=v0.3.0` only when you need to pin a release explicitly.

> 🔁 **Already installed an older version**: `cd` into the original install directory and run the same command (e.g. `cd /opt/helloai && curl -fsSL … | bash`). The installer overwrites scripts and compose in place, only syncs the two image tags in `.env`, and keeps data volumes and secrets.

Open <http://localhost:8080> (on a server, `http://<public-IP>:8080`). Default admin is **admin / admin123** (created only on first boot of an empty DB). **First login forces you to change the default password**; before exposing it to others, finish the change and tighten security-group / firewall sources to your own IP.

> 📌 `v0.3.0` (2026-12-19) is the latest release; **prebuilt images ship only with releases**. Compared with `v0.2.2` it adds: forced password change on first login and security/reliability hardening, API-key pay-as-you-go billing with model auto-discovery, requirement-to-task quality gates (requirement spec / evidence pack / plan self-check), workbench cloud project context, the Git delivery panel and executor-branch lifecycle cleanup.

Common parameters (all environment variables, **must go before `bash` on the right side of the pipe**):

```bash
# Install into a custom directory (default ./helloai)
curl -fsSL https://gitee.com/undefined_404/helloai/raw/master/deploy/install.sh \
  | HELLOAI_INSTALL_DIR=$HOME/helloai bash

# With sandbox (image generation / skill execution / Git delivery workspace); everything after `--` is passed to start.sh
curl -fsSL https://gitee.com/undefined_404/helloai/raw/master/deploy/install.sh \
  | bash -s -- --with-sandbox

# Optional: verify the downloaded archive's SHA-256 (compare with the release SHA256SUMS)
curl -fsSL https://gitee.com/undefined_404/helloai/raw/master/deploy/install.sh \
  | HELLOAI_SHA256=<sha256> bash
```

> ⚠️ `HELLOAI_REF=v0.3.0 curl … | bash` **is wrong** — the variable only applies to `curl`, not to the receiving shell, so it silently installs the default pinned release (ignoring your tag).
>
> 🌐 **Server deployment**: container port 80 maps to host **8080** (change `HELLOAI_HTTP_PORT` in `.env`), remember to allow it. For personal use only, an SSH tunnel `ssh -N -L 8080:127.0.0.1:8080 root@<IP>` needs no firewall opening at all.
>
> 💾 **Memory**: core mode recommends ≥ 3.5 GB; `--with-sandbox` recommends ≥ 5.5 GB (4 GB machines: core mode only).
>
> 📦 **Manual / offline install**: download `helloai-quickstart-*.tar.gz` from [releases](https://gitee.com/undefined_404/helloai/releases), extract and run `./start.sh` (Windows: `.\start.ps1`); offline image bundle via `./start.sh --offline`. Full instructions in the package `README.md` or [`deploy/quickstart/README.md`](deploy/quickstart/README.md).
>
> ⚠️ **Prerequisite**: middleware (postgres / redis / rabbitmq / minio) is still pulled from Docker Hub. Configure a Docker registry mirror in China first, or this step may be slow.

### Option B: Build from source (secondary development)

For local development and customization. **You must `git clone` first** — the Maven backend build and the Node dev server both depend on the source tree.

```bash
# 1. Clone
git clone https://gitee.com/undefined_404/helloai.git && cd helloai

# 2. Start middleware (PostgreSQL / Redis / RabbitMQ / MinIO / OpenSandbox server)
docker compose up -d

# 3. Start the backend (Flyway migrates automatically; for local dev use the local profile, see warning below)
mvn clean package -DskipTests
java -jar helloai-start/target/helloai-start-1.0.0-SNAPSHOT.jar --spring.profiles.active=local

# 4. Start the frontend
cd helloai-ui && npm install && npm run dev
```

> The OpenSandbox server config is inlined in `docker-compose.yml` (`configs.opensandbox-config`); no extra file to prepare. The `/workspace` volume is OFF by default (sandboxes use their own writable layer). To run sandboxes with a bind-mounted workspace, set `SANDBOX_VOLUME_WORKSPACE_ROOT` — the allowlist picks up the same value — then `docker compose up -d --force-recreate opensandbox-server`.

API docs: `http://localhost:6565/swagger-ui.html`

> ⚠️ **The backend defaults to the `local` profile (local Docker dev)**: when integrating against a cloud server, explicitly pass `--spring.profiles.active=dev`; otherwise it won't connect to the cloud datasource.
>
> If you just want the service running (no code changes), **Option A is enough** — it doesn't even need the source. To deploy locally built artifacts to a server, use [`deploy/app/docker-compose.yml`](deploy/app/docker-compose.yml).

> 🩺 **Upgrading an old database**: on startup the app validates Flyway checksums of applied migrations. If an old DB has historical drift (an applied migration was edited), it automatically `repair`s and continues, leaving a `WARN` in the log for your review; strict environments can set `helloai.flyway.auto-repair-on-validate-failure` to `false`.

---

## 📸 Screenshots

<div align="center">

| Final plan | Task details · Overview | Task details · Git delivery |
|:---:|:---:|:---:|
| ![Final plan](doc/images/2026-12-19-requirement-final.png) | ![Task details overview](doc/images/2026-12-19-task-detail-overview.png) | ![Git delivery](doc/images/2026-12-19-git-panel.png) |

| Dependency DAG | Execution iterations | Subtask detail |
|:---:|:---:|:---:|
| ![Dependency DAG](doc/images/dag-view.png) | ![Execution iterations](doc/images/iteration-view.png) | ![Subtask detail](doc/images/subtask-detail.png) |

| Overview | Task management (new) | Agent management |
|:---:|:---:|:---:|
| ![Overview](doc/images/overview.png) | ![Task management](doc/images/2026-12-19-task-list.png) | ![Agent management](doc/images/agents.png) |

</div>

<details>
<summary><b>Expand for details: execution transcript / quality dashboard / review center</b></summary>

<table>
<tr>
<td width="33%" valign="top"><img src="doc/images/subtask-conversation.png" alt="Execution transcript"><br><sub>Execution transcript — task context / reasoning / output / verification</sub></td>
<td width="33%" valign="top"><img src="doc/images/quality-dashboard.png" alt="Quality dashboard"><br><sub>Quality dashboard — first-pass rate / rework rounds / rejection reasons</sub></td>
<td width="33%" valign="top"><img src="doc/images/reviews.png" alt="Review center"><br><sub>Review center — item-by-item reviewer verdicts and scores</sub></td>
</tr>
</table>

</details>

<details>
<summary><b>Expand: external agent onboarding (event replay / inbox / duty leases)</b></summary>

<table>
<tr>
<td width="33%" valign="top"><img src="doc/images/event-stream.png" alt="Event stream workbench"><br><sub>Event stream workbench — agent event replay and audit tracing</sub></td>
<td width="33%" valign="top"><img src="doc/images/inbox.png" alt="Agent inbox"><br><sub>Agent inbox — dispatch / notification / rework message delivery</sub></td>
<td width="33%" valign="top"><img src="doc/images/duty-leases.png" alt="Agent duty leases"><br><sub>Duty leases — on-duty state / session lease / expiry</sub></td>
</tr>
</table>

</details>

<details>
<summary><b>Expand: enterprise RBAC (roles / API permissions / menu routes)</b></summary>

<table>
<tr>
<td width="33%" valign="top"><img src="doc/images/role-list.png" alt="Role management"><br><sub>Role management — super admin / admin / normal user / guest</sub></td>
<td width="33%" valign="top"><img src="doc/images/permission-list.png" alt="Permission management"><br><sub>Permission management — API-level action permissions and row-level data rules</sub></td>
<td width="33%" valign="top"><img src="doc/images/menu-list.png" alt="Menu management"><br><sub>Menu management — sidebar / directory hierarchy / route registration</sub></td>
</tr>
</table>

</details>

More screenshots in [`doc/images/`](doc/images/).

---

## 🧬 Git loop for code tasks

Code tasks are not "the AI edits something and shows it to you". The platform strings repository, branch, commit, review, merge and publish into an auditable chain:

```text
Platform clones on your behalf into an isolated workspace
  → creates a branch belonging to this run (traceable to executor and task)
  → external AI edits within its authorization and pushes
  → platform fetches the branch, diff audit lands in the event stream
  → Reviewer accepts based on real committed code (not descriptions)
  → after review, merges into the integration branch and publishes one-way
  → workspace advances to the new baseline; only then may the task close
```

- **Each executor clones independently**, so parallel edits never collide (no linked worktree, which JGit doesn't support)
- **Project-level workspace + serial lease**: one project holds its workspace serially via a queue; tasks show "Queued"; manually release (with a reason) to yield, or let it continue automatically at terminal state
- **Pre-dispatch environment check**: missing repo declaration / sandbox volume / execution environment blocks explicitly instead of dispatching blindly (`GT-5`)
- **Credentials never enter model context or logs**; issued short-lived by the platform credential vault, with optional pre-check (`ls-remote`) and failure attribution by type
- **Review passed ≠ delivery done**: if merge / acceptance / publish fails at any step, the task carries a manual flag and stays `IN_PROGRESS` for you to handle — it never pretends to finish; the **Git delivery** tab aggregates workspace, subtask deliveries, changes and acceptance in real time
- The chain closed the loop for real on **2026-12-01** (external AI push → platform fetch → review → merge → publish); isolation is fixed as "independent clone per executor", not linked worktree

---

## 🗺️ Features & Roadmap

**What it can already do** (full iteration log in [`doc/log/`](doc/log/), Chinese)

- **Personal workbench → task**: discuss requirements over multiple rounds (optionally with project context), select rounds and click "Convert to task" to merge them into a task description and enter plan clarification / decomposition
- **Heterogeneous collaboration (core)**: built-in LLMs and external AI agents work the same task side by side — external agents use an async "check in → pull task → work → submit" mode, both sides dispatched and accepted by the platform
- **Task orchestration**: Planner clarifies your real intent first, then decomposes by executor capability; drafts support human review and plan-choice approval, re-decomposition when off-target, and further decomposition mid-run when a task turns out bigger
- **Quality loop**: an AI reviewer verifies item by item, rejections must carry concrete fixes; major deliverables support dual review and sampled re-review
- **Code delivery**: Git loop — platform clone, executor branch, real diff audit, acceptance on committed code, merge and one-way publish; task list has the GIT badge and status filter, details split into Overview / Git delivery tabs
- **Management**: personal workbench, agent details (read-only aggregation of runtime / quality / execution records), task status filter, model config and key management (encrypted at rest, effective immediately), notification center, global default rules, RBAC, quota monitoring
- **Safety nets**: offline executors are reclaimed and reassigned, repeated failures fall back to a human, every step is replayable in the event stream; old-DB Flyway checksum drift self-heals on startup
- **Ready out of the box**: admin UI + one-click Docker private deployment + forced password change on first login

**What's next**

Partially landed, not finished:

- Acceptance automation: static verdict validators + three-state conclusion (pass / fail / undetermined) + deliverable evidence gate are in place; a unified Rule + Test + LLM review decision is not started (gap table `G-007`)
- A2A compatibility layer: tier A landed (cancel subtask, structured `submitResult.parts`, `contextId`, `sessionId` decoupling); tier B outbound client and tier C inbound server pending (gap table `G-036`)

Planned (not started or condition-triggered):

- [ ] Enhanced cross-document verification: inject upstream artifacts by reference into the execution environment, not by browsing the sandbox filesystem (`G-029`)
- [ ] Scenario-based skill auto-selection: currently declared explicitly by task / conversation (installation entry is ready)
- [ ] More out-of-the-box AI software onboarding: CLI adapters (command contract / output parsing / session continuation), not limited to MCP
- [ ] Real isolation by sandbox Provider: Docker / Remote / K8s; condition-triggered, not yet triggered (`G-005`)
- [ ] External agent work-detail snapshot: post-hoc, approval-gated, opt-in (`G-020`)

> Full roadmap and history: [`doc/log/`](doc/log/) and the [project baseline](doc/HelloAI%20项目基线文档.md).

---

## 🛠️ Technical details (for those who want depth)

**Java 17 + Spring Boot 3.4 + Vue 3 + PostgreSQL / Redis / RabbitMQ / MinIO**, fully private via Docker Compose.

Interactive architecture and flow diagrams (zoomable / dark mode / source anchors on nodes):

| Topic | Diagram |
|---|---|
| System architecture (deployment view) | [Open](doc/diagrams/html/helloai-system-architecture.html) |
| Platform scheduling overview | [Open](doc/diagrams/html/platform-scheduling-flow.html) |
| Subtask state machine (12 states) | [Main](doc/diagrams/html/subtask-state-machine.html) · [Derived & restructuring](doc/diagrams/html/derived-restructuring-branch.html) |
| Main task & report state machine | [Open](doc/diagrams/html/task-report-state.html) |
| LLM internal execution control flow | [Open](doc/diagrams/html/llm-internal-execution.html) |
| Sandbox execution & evidence approval | [Open](doc/diagrams/html/sandbox-evidence-approval.html) |
| Planner / Executor / Reviewer | [Planner](doc/diagrams/html/planner-flow-and-state.html) · [Executor](doc/diagrams/html/executor-flow-and-state.html) · [Reviewer](doc/diagrams/html/reviewer-flow-and-state.html) |

> Module structure and stack → [`doc/技术概览.md`](doc/技术概览.md) · Target architecture → [`doc/HelloAI 目标架构.md`](doc/HelloAI%20目标架构.md) · All docs → [`doc/README.md`](doc/README.md)

---

## 📚 Documentation

| What you want to do | Where to go |
|---|---|
| **Understand the architecture** | [Documentation map](doc/README.md) → project baseline / target architecture / design docs |
| **Connect an external AI agent** | [Executor duty manual](doc/manual/executor-duty/manual-assembled.md) — SKILL generation / MCP connection / check-in / pull task / submit / heartbeat / troubleshooting |
| **Inspect task state machines** | [Subtask state machine (12 states)](doc/diagrams/html/subtask-state-machine.html) · [Main task & report state machine](doc/diagrams/html/task-report-state.html) |
| **Browse interactive diagrams** | [doc/diagrams/html/](doc/diagrams/html/) |
| **Record a promo video / demo** | [Promo video storyboard & recording checklist (Chinese)](doc/HelloAI%20宣传视频分镜与录制清单（2026-12-19）.md) |
| **Understand the boundaries** | [Explicit boundaries](doc/HelloAI%20项目基线文档.md) (§14) · [Gap table](doc/HelloAI%20实现差距表.md) |
| **Contribute code** | [Code style](doc/HelloAI_CODE_STYLE.md) · [Project baseline](doc/HelloAI%20项目基线文档.md) |
| **Browse iteration history** | [doc/log/](doc/log/) — grouped by feature line, archived monthly |
| **中文版** | [README.md](README.md) |

---

## 🎯 When it fits, and when it doesn't

**Good fit**

- The task splits into several dependent subtasks rather than a one-sentence answer
- You already use several AIs (different apps, different computers) and want them to finish one thing together
- Process must be traceable and deliverables must pass quality review
- Code delivery needs to fit into unified permissions and review

**Poor fit**

- Simple tasks a single AI finishes in minutes — decomposition, dispatch and review cost more than they save
- Interactions that must respond in real time and can't tolerate async dispatch latency
- Third-party AI has no usable integration path, or won't let you authorize it
- High-risk delivery that requires zero human review yet has neither sufficient automated tests nor permission isolation

> Full boundaries and known limits: [`doc/HelloAI 项目基线文档.md`](doc/HelloAI%20项目基线文档.md) §14 (Chinese); item-by-item gaps: [`doc/HelloAI 实现差距表.md`](doc/HelloAI%20实现差距表.md).

---

## ❓ FAQ

**Q: What's the fastest way to turn an idea into a task?**

A: Open the **personal workbench** and chat like you'd talk to a colleague; once it's clear, click **"Convert to task"** under an assistant message, tick the key rounds and merge them into one task description — the platform then derives a requirement chat page to clarify and decompose. You can also open "＋" at the bottom-left of the input in a requirement chat and pick **"Decompose directly"** to produce a plan and create the task in one step.

**Q: What is A2A, and how does HelloAI relate to it?**

A: MCP lets agents use tools; A2A lets agents from different vendors collaborate. The protocol standards are here, but the layer answering "who breaks down the work, who gets dispatched, what counts as accepted, what happens on failure, how do we reconcile afterwards" is still missing — that's the gap HelloAI fills. Agents onboard over MCP today; the A2A compatibility layer is on the roadmap.

**Q: How is this different from CrewAI / LangGraph / Dify?**

A: In one sentence: they solve "how to write agents / orchestrate applications"; HelloAI solves "**how to manage agents**" — task decomposition, elastic scheduling, acceptance and audit, end-to-end visibility — on an enterprise Java stack.

**Q: Do I need a Java environment?**

A: Depends on what you're doing. **One-click install doesn't need it** — Docker is enough; JDK 17 is only required if you build the source yourself.

**Q: Which LLMs are supported?**

A: DeepSeek is tested and working; Moonshot / MiniMax / DashScope are preset. Add your API key under **System Settings → Model Configuration** after startup — encrypted at rest, effective immediately, no restart.

**Q: Do I have to modify external AIs (Qoder / Trae / Codex CLI / Claude Code) to connect them?**

A: No. Create the agent in the admin console, generate a SKILL description in one click, and paste it into the external AI. It then handles registration and authentication → MCP connection → duty check-in → polling on its own.

**Q: Does my data leave my server?**

A: Fully private deployment is supported: tasks, artifacts and audit records stay in your own database, and LLM API keys are encrypted with AES-GCM in the credential vault. Task content is only sent to the model provider whose API key you configured yourself.

**Q: What's the default admin password?**

A: **admin / admin123**, created on first boot of an empty database. **First login forces you to change it**; after changing, sign in again with the new password. Before exposing the service, finish the change and tighten access sources.

---

## 🤝 Contributing

1. Fork → create a `feat_xxx` / `fix_xxx` branch
2. Read [`Code style`](doc/HelloAI_CODE_STYLE.md) before touching code; for scheduling / execution-chain changes, read [`Agent_Runtime`](doc/design/Agent_Runtime.md) and [`Agent_Event_Stream`](doc/design/Agent_Event_Stream.md) first
3. Run the gate before submitting and attach the output to your PR:

```bash
bash scripts/ci/ci-gate.sh                    # full: build + real unit tests + architecture freeze + frontend
bash scripts/ci/ci-gate.sh --quick --skip-ui  # quick self-check
```

> Common pitfall: `JAVA_HOME` pointing at `ms-17.0.19` triggers a JVM crash (use 17.0.20.1+); the root POM runs tests by default (`skipTests=false`), while the Dockerfile passes `-DskipTests` explicitly when building images. Details in [`scripts/README.md`](scripts/README.md) §6.

---

## 🙏 Acknowledgements

The mechanism and design drew on OpenMOSS, AgentTeams, DeepSeek Harness, Vibe-Skills, Octop, Paperclip, OpenSandbox and other open-source projects; the product shape is benchmarked against Dify / LangGraph / CrewAI. The docs site is generated with [Archify](https://github.com/tt-a1i/archify).

> Full sources, degree of borrowing and landing points → [`doc/参考与致谢.md`](doc/参考与致谢.md) (Chinese)

---

## 📄 License

Released under the [MIT License](https://opensource.org/licenses/MIT). See [LICENSE](LICENSE).

---

<p align="center">
  <img src="doc/images/gif/workbench-to-task.gif" alt="Personal workbench multi-turn chat → task" width="760">
</p>

**Say it once. Get a team of AI.**

If this project inspires you, a **Star ⭐** means a lot; come to [Issues](https://gitee.com/undefined_404/helloai/issues) and tell us what you'd want it to do.
