# forge-local

Multi-agent AI orchestrator in plain Java: a strong model plans, local Ollama models code, reviewers check
the work. Runs on your Mac, network GPUs, rented GPUs, or Claude, ChatGPT and Gemini.

forge-local turns a one-line brief into working code, reviews and documents by coordinating several AI
agents. A planner breaks the work into tasks, coders write the files using tools (reading, searching,
running checks), and reviewers send work back until it passes. Every step falls back to the next model if
one fails, is rate limited or goes over budget.

- Runs on your Mac with Ollama, on GPUs elsewhere on your network, on rented GPUs (Vast.ai, GHive) over SSH,
  and on Claude, ChatGPT, Gemini or any OpenAI-compatible API
- API keys encrypted twice (AES-256-GCM, master key in the macOS Keychain)
- Monthly budgets, live cost and resource monitor, plan approval before any code is written
- Plain Java 21 with no dependencies, started with one script

## How it works

    prompt -> optimizer -> planner <-> reviewer -> (you approve)
    per task: coder -> check -> reviewer -> feedback to coder

Every loop stops after `max.rounds`. A model that errors or gives unusable output is replaced by the
next one in its `agent.*` list. A task that never passes its check is parked. One that passes the check
but not the review is kept, with the comments shown.

## Setup (once)
    brew install openjdk@21 ollama     # follow brew's note to put java on your PATH
    brew services start ollama
    ollama list                        # models must match agent.* in config.properties

## Run
    read -s ANTHROPIC_API_KEY && export ANTHROPIC_API_KEY    # paste key, press Enter
    ./run.sh
Open http://localhost:8080. Without a key, skip the first line: everything runs locally.

## Your data and upgrades
Jobs, lessons, spend, keys and your settings are in `~/AI-Orchestrator`, not in this folder (it kept its name from before the rename to forge-local, so nothing moves). To upgrade: stop
the app, unzip the new version anywhere, run `./run.sh`. Unfinished jobs are listed on the page; open one
and press **Resume**. Finished steps are not repeated, only the step in progress when it stopped.
Your settings live in `~/AI-Orchestrator/settings.properties` (the Models button writes there; you can also edit it by hand). `config.properties` holds the defaults and is replaced on upgrade.

Jobs from older versions are copied in on the first start if that version is in a folder next to this
one. Otherwise name it once: `./run.sh /path/to/old/forge-local`

## Use
- **Generate code:** Start. When the plan is ready, a purple card appears at the top with the summary, the
  number of tasks, files and commands, and three buttons: **Open plan (HTML)**, **Download plan.md** and
  **Approve and run**. `plan.html` and `plan.md` are also saved in the job folder
  (`~/AI-Orchestrator/workspace/<brief>/`), with every task, the files it writes and the exact commands that will
  run on your Mac. Nothing runs until you approve. To change something first, open **Ask for changes first**,
  describe it, and the planner revises the plan (the reviewer checks it again). Editing `.plan/plan.json` by hand
  also works: it is read when you approve, and the plan files are rewritten.
  The folder is named after your brief (for example `orders-service-rest-api-java`); a repeat gets `-2`, `-3` and so on. If the brief is empty, the folder is named after the document or folder you gave.
- **Several jobs at once:** press Start again while another job runs. Click a job in the list on the left to
  watch it; each has its own flow, Stop and Resume. `max.parallel.jobs` (default 3) limits how many run.
  Local models share one GPU, so their calls take turns (`local.parallel=1`, and the page and timeline say
  "waiting for a turn"); a call for the model already in memory goes first to avoid reloading it. Claude calls,
  check commands and waiting for you do overlap. Checks that use a fixed port can clash between jobs, and
  the monthly cap can be exceeded slightly when Claude calls overlap.
- **Models button:** pick the main model and up to three fallbacks for each agent (prompt optimization,
  planning, coding, review, code folder review and docs, document writing, document review), or press
  **Use default**. Pinned choices are saved in `~/AI-Orchestrator/settings.properties`, so upgrades keep them,
  and they apply from the next model call, also in running jobs. The same dialog has the limits (review rounds,
  parallel jobs, cooldown, monthly cap). The list comes from `ollama list`; a chain entry that is not installed is flagged.
- **Review / Document:** give a folder path. The report is saved in `~/AI-Orchestrator/workspace/<brief>/`.
- **Generate a document:** choose Requirements, Design or Technical specification, describe the system,
  and optionally give context files or folders (existing code, a brief) separated by `;`. The agents
  outline it, write and review each section, then check the whole document. You get a `.md` and a
  `.docx` with your name as author.
- **Review a document:** give the path of a `.docx`, `.md` or `.txt` and a requirements file (or paste
  the requirements). A commented copy and a coverage list go to `~/AI-Orchestrator/workspace/<brief>/`. The original is
  not changed. Text inside images and diagrams is not read. A requirement spread over several
  sections may show as partial.
- **Stop:** cancels the current model call or check command. Any stopped job continues
  with **Resume**. A Claude request already sent may still be billed.
- **Lessons:** saved to `~/AI-Orchestrator/data/lessons.md` and added to later prompts. Edit the file to remove one.
- Models, prices and the monthly cap: see `config.properties` for the options, change them in `settings.properties`.

## Agents with tools (code jobs)

With **Let agents use tools** ticked (the default for code jobs), the coder and the reviewer work step by step
instead of answering in one go. On each step they pick one tool:

| Tool | Who | What it does |
|---|---|---|
| list | coder, reviewer | lists the files in a folder of the job |
| read | coder, reviewer | reads up to 300 lines of a file |
| search | coder, reviewer | searches file contents with a regular expression |
| write | coder | writes complete files (the usual `=== FILE:` blocks) |
| check | coder, reviewer | runs the task's check command, the one you approved in the plan |
| replan | coder | splits a task that is too big into 2 to 4 smaller ones, which keep the same check |
| done / verdict | coder / reviewer | finishes the task, or passes or rejects the work |

Each step shows in the Timeline, for example `task 3 round 1 step 4: read src/OrderService.java lines 1–120`.

Limits, under Models, Limits: tool steps per coding task (20), check runs per task (4), task splits per job (2).
The agents can only read and write inside the job folder (not `.plan`, not through links) and can only run
the approved check commands: they cannot run any other command. After the coder says done, the app still
runs the check and the review itself, exactly as without tools.

If a model stops working mid-task, the next model in the chain carries on from the same steps. Models that
ignore the tool format still work: files with no action count as done, and a plain `VERDICT:` answer is accepted.
Tools work best with a strong model (Claude); small local models tend to take more steps.

## Document review in parallel lanes

Document review splits the document into sections and reviews several at once, one lane per machine that can
run the document reviewer (this Mac, machines on your network, rented GPUs, Claude). Each lane takes the next
waiting section, so faster machines do more. For each section:

1. **Finder** (a sub-agent, role `finder`, a small model such as `llama3.1:8b`) picks the requirements the
   section could touch, so the reviewer gets a short list instead of all of them. Used from 30 requirements.
2. **Review section** writes the comments and which requirements the section covers.
3. **Check comments** uses a different model from the reviewer, never the same one, and can send the review
   back for a revision (up to `max.rounds`).

Comments end up in document order whichever lane finishes first, and Stop and Resume keep finished sections.
In the Flow panel the lanes open by themselves while sections run and close when they are done; click the
line under the section box to open or close them, and the choice is remembered for that job.

Limits, under Models, Limits: sections reviewed at the same time (3), and from how many requirements the finder
is used (30; 0 = always). This Mac counts as more than one lane only if "Local model calls at the same time" is
above 1. A requirement no section's finder picked is reported as "MISSING (no section seemed related)".

## How much this Mac runs at once (automatic)

With "Local model calls at the same time" at 0 (the default), a planner decides from measured numbers, not a
guess and not a model: the memory macOS lets the GPU use (about 75% of it, minus 1.5 GB for the system), memory
pressure, each model's size, and the limits Ollama really runs with, read from `~/.ollama/logs/server.log`.

- A call starts next to the running ones only if its model fits in the memory left. Different models that fit
  run together with Ollama's defaults; the same model twice needs Ollama to allow more calls per model.
- Document review gives this Mac as many lanes as fit: one per model that fits beside the others, plus extra
  lanes on the same model when Ollama allows it.
- A model a running job still needs stays loaded until the job ends. It is unloaded earlier only if the next
  model cannot fit otherwise, and then the smallest one that makes room goes, so the main model stays. Ollama is
  told to keep models for 30 minutes between calls (`local.keep.alive`), so it does not drop them either.
- Models, Limits, "This Mac" shows the numbers and, when it helps, a recommended number of calls per model with
  a button that sets `OLLAMA_NUM_PARALLEL` and restarts the Ollama app. It only runs on your click and only while
  no job is using the local models; the value is set again each time the app starts.

Set the limit to a number (1 to 4) to turn the planner off. `local.memory.budget.gb` in config.properties
overrides the measured memory.

## Providers: your Mac, other machines, rented GPUs, Claude, ChatGPT, Gemini

**Models** → **Providers** lists everything that runs models. This Mac, Claude, ChatGPT and Gemini are always there;
you add the rest. Changes apply at once, no restart.

| Kind | For | What you enter |
|---|---|---|
| Ollama on my network | another laptop or a PC with an NVIDIA GPU | address (`192.168.1.20` is enough) |
| Rented GPU running Ollama, over SSH | Vast.ai, GHive, any cloud GPU | SSH host and port (or a Vast.ai instance ID), user, key file, price per hour |
| OpenAI-compatible server | vLLM, llama.cpp, other hosts | address (`https://…/v1`), optional API key |
| Paid API with a key | OpenRouter, Groq, DeepSeek, Mistral, Together, xAI, Fireworks, any OpenAI-compatible API | pick the service (fills the address) or type an `https://…/v1` address, plus the key. Billed per token: set prices with **Prices** on its row |
| Claude / ChatGPT / Gemini | paid APIs | API key (**Add key**) |

In each agent's dropdown, models are grouped by provider: "Any Ollama machine" (the first in your list that has it,
preferring one that already holds it in memory), "Only on <machine>", and each paid API. **Other model…** lets you type
one, as `model@provider` (for example `gpt-5.2@openai`). Chains can mix providers, for example planner = Claude →
ChatGPT → Gemini → gpt-oss on the Mac. A provider that fails, is rate limited (it rests a minute), is over budget, offline
or has no key is skipped and the timeline says why. A ChatGPT, Gemini or Claude *subscription* does not include API use:
each API needs its own key from the company's developer console and is billed per use.

**Local only**, under the Start button, keeps a job on this Mac and your own network: no paid APIs, no rented GPUs.

### API keys are encrypted twice
1. Each key is encrypted with AES-256-GCM under a random 256-bit master key and bound to its provider, in
   `~/AI-Orchestrator/keys.enc`.
2. The master key is kept in the macOS Keychain, which macOS encrypts with your login password. A copy of `keys.enc`
   (backup, sync) is useless without it.
3. Optional passphrase (Models → Providers): the master key is then also encrypted with a key derived from your
   passphrase (PBKDF2-HMAC-SHA256, 600,000 rounds). After each restart, unlock once on the page; until then paid
   providers are skipped and local models keep working.

Keys are never sent to the page, logged, written to job folders or passed on a command line; error messages are scrubbed
in case a provider echoes part of a key. Without a passphrase, a program running as you could ask the Keychain for the
master key; the passphrase closes that. `ANTHROPIC_API_KEY`, `OPENAI_API_KEY`, `GEMINI_API_KEY` and `VAST_API_KEY`
still work as a fallback but are plain text, so saving keys in the app is better.

### Costs and budgets
- Limits → **Monthly budget for everything paid** covers paid APIs and rented GPUs together. Each provider can have its
  own budget too (**Budget**). Over budget, a provider is skipped and a Vast.ai GPU is stopped.
- Paid APIs: cost = tokens × the price you set under **Prices** (USD per million tokens, from the provider's pricing
  page). Claude's default model is priced from `config.properties`. Without a price, the timeline says the cost is not
  counted.
- Rented GPUs: cost = hours × price. Vast.ai's real price is read from Vast; others use the price you enter. Time counts
  while a Vast instance runs, or while another rented GPU answers. Everything goes into `data/spend.csv`.

### A machine on your network
1. Install Ollama there and pull models (`ollama pull qwen2.5-coder:32b`).
2. Let it accept network connections: Windows, user environment variable `OLLAMA_HOST` = `0.0.0.0`, then restart Ollama
   from the tray; Linux, `sudo systemctl edit ollama`, add `[Service]` and `Environment="OLLAMA_HOST=0.0.0.0"`, then
   `sudo systemctl restart ollama`; Mac, `launchctl setenv OLLAMA_HOST 0.0.0.0` and restart Ollama.
3. Allow port 11434 in its firewall for the home network only, and give it a fixed address in your router.

### A rented GPU (Vast.ai, GHive)
Ollama is the recommended server there: same model names as your Mac, `ollama pull` to add models, and load/unload and
memory shown as for your Mac. The app reaches it through an **SSH tunnel it opens and keeps open** (it closes by itself
when the app stops), so Ollama on the GPU stays on 127.0.0.1 and is never open to the internet.
1. Add your SSH public key to the provider (Vast.ai: Account → Keys). Use a key without a passphrase, or load it into
   the macOS agent: `ssh-add --apple-use-keychain ~/.ssh/id_ed25519`.
2. Rent a GPU with enough memory (a 32B model needs about 24 GB) with an Ollama image, or plain Ubuntu and then
   `curl -fsSL https://ollama.com/install.sh | sh` and `ollama serve &`. Pull the models.
3. Add it: **Rented GPU running Ollama, over SSH**.
   - Vast.ai: give the instance ID and save a Vast.ai API key (Account → API keys). The app reads the SSH address and the
     real price from Vast, **starts the instance when a job needs one of its models** (and nothing else can run it), and
     **stops it after N idle minutes** (default 15, never while a call runs). While it boots (a few minutes), jobs use their
     fallback models, or wait up to the minutes you set. A stopped instance still pays a little for disk, and its GPU can
     be rented by someone else meanwhile; if a start fails, jobs use their fallback models.
   - GHive and others: SSH host, port and the hourly price. The app counts the cost while it answers and warns you when it
     has been idle for 20 minutes, but you stop it in their console.
4. A new instance has a new SSH host key: if it changes for the same address, press **Forget host key**. Known hosts are
   kept in `~/AI-Orchestrator/known_hosts`, separate from yours.

OpenAI-compatible servers on the internet should use https and an API key; the app warns you otherwise.

## The page
The bar at the top of the page jumps straight to each panel (and to the plan approval card when one is waiting).
Every panel has four sizes, set with the buttons at its top right: **Full**, **Summary** (two or three
lines), **Line** (one line) and **Hide** (title only, with an Expand button). The same buttons at the
right of the top bar set all panels at once. Your choice is remembered.
Drag the thin bar between the sidebar and the page to resize it, the bars between side-by-side panels, and the
dotted grip under the task list, timeline, memory lists and output to change their height. Double-click a
handle to reset it. The arrow beside a panel title folds it. Sizes are remembered in the browser.

The diagram shows each agent as a station: blue is working, green done, amber sent back for changes,
violet waiting for you, red failed or stopped. Arcs show work sent back to an earlier agent, with a
count. Below it: progress per task or section, model usage and cost, the result, and a timeline.
Mermaid diagrams in documents are drawn on the page when the Mac is online (the drawing library comes
from cdn.jsdelivr.net). Offline, and in the Word file, the diagram source is shown instead.

## Heat and memory
**This Mac** on the page shows memory, CPU and GPU use, split into models, this app and everything else,
the models in memory, and every load and unload with the memory freed. The same numbers are printed in the Terminal every 30 seconds during a job.
Only one model from this app is in memory at a time. To run cooler: turn on Low Power Mode, set
`cooldown.seconds=20`, or use one model for several agents so it is not reloaded at every handover.
Temperature is not shown, because macOS only gives it to administrators.

## Know the limits
- Check commands come from a model and run as you, with no sandbox. Read them before pressing Run.
- The cap is checked before each Claude call, so the last call can go slightly over.
  Also set a spend limit in the Anthropic console. `~/AI-Orchestrator/data/spend.csv` holds the estimate.
- Review and document send the folder's source and text files to Claude when it is available.
  Files that look like secrets by name are skipped, but secrets inside config files are not detected.
- Code generation writes new projects only. It does not edit an existing repository yet.
- Java/Node builds need Maven or npm installed. Builds may download dependencies.
