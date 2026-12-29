# Computer-Use Agent · system design, step by step

**Company tags:** `Amazon`

PDF: [computer-use-agent.pdf](computer-use-agent.pdf)

> Part 2 · Design: a browser VM per session from the code sandbox's warm pool, driven by a stateless worker through an action API with every step logged in the SQL sessions DB; each step acts on numbered accessibility-tree ids, checks that the screen changed and keeps only the last 3 screenshots; an egress allowlist, an action gate and user takeovers enforce safety outside the model

Related: [Code Execution Sandbox](../../system-design/code-execution-sandbox/README.md) (the microVM warm pool reused here), [Untrusted Content Assistant](../untrusted-content-assistant/README.md) (injection defenses) and [Agent Eval Harness](../agent-eval-harness/README.md). This design focuses on what differs: pixels in, clicks out, every action checked, and every screen possibly hostile.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A user gives a task in plain language ("download last month's invoices from this vendor portal and put them in a spreadsheet") and gets a session id at once
2. The agent drives a virtual browser or desktop by reading screenshots and issuing clicks, keystrokes and scrolls until the task is done or it stops and says why
3. The user watches progress live, can take over the screen (sign-ins, payments) and hand it back, and approves irreversible actions
4. The user gets the outputs (files, a spreadsheet, a short report) and can cancel at any time

Below the line: the vision model's training, saved logins across sessions, scheduled or recurring tasks, mobile apps, billing

### Non-functional requirements

- **Fast steps:** \~3 s per step at p50; the platform adds \~300 ms plus the time the page needs to settle; a session is ready (VM up, start page loaded) in < 2 s
- **Safe:** the model never sees a password or card number; every submit, payment, send or delete the gate recognises (DD3) waits for the user's confirmation; traffic goes only to the task's domains, whatever the screen says
- **Durable:** a worker crash costs at most one step; an irreversible action is never repeated after a crash without a new confirmation
- **Isolated:** one VM per session, destroyed at the end; one user's cookies and files never reach another session
- **Scale (assumed):** 200k sessions/day (\~2.3/s average, \~7/s peak); \~30 steps × \~3 s ≈ 90 s of agent time per session; 6M steps/day (\~70/s average, \~210/s peak); \~650 sessions running and \~200 waiting on a user at peak ≈ 850 VMs held; \~9k input tokens per step after context control

### API

- POST /sessions {task, start_url?, idempotency_key} → {session_id, allowed_domains}
- GET /sessions/{id}/events (SSE; Last-Event-ID resumes) → steps (thumbnail, action, one-line narration), confirmation and takeover requests, done (links to the exported files and the report)
- GET /sessions/{id}/live → WebRTC view of the VM screen; with takeover held, also sends the user's mouse and keyboard
- POST /sessions/{id}/steps/{step_no}/confirm {approve | deny}, POST /sessions/{id}/takeover {start | end}, POST /sessions/{id}/allowed_domains {host} (confirm an inferred host or allow a blocked one), POST /sessions/{id}:cancel

### Entities

- **session** (sessions DB, SQL): session_id PK, user_id, idempotency_key (unique per user), task, agent_version, allowed_domains, state (queued / running / waiting_for_user / done / failed / cancelled), vm_id, lease_owner, lease_epoch, lease_expires_at, cancel_requested, budget used (steps, tokens, time)
- **step** (sessions DB): (session_id, step_no) PK, frame_id, screenshot uri, tree uri, action JSON, risk class, status (intent / done / failed), result (screen changed, error), tokens; for a gated step also decision, form values hash, decided_at
- **blob** (object store): screenshots, trees, downloaded and exported files (all encrypted per session, deleted after 30 days)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · task and loop:** the API server starts a headless browser on its own host and loops: screenshot → model → click at the pixel the model names → repeat until the model says done

**Core 3 · watch and take over:** the user polls thumbnails; takeover and approvals are a chat message the loop waits for in memory

**Core 4 · outputs and cancel:** downloads sit on the host's disk; cancel kills the loop

**Why start here:** the shortest loop that does the task end to end; then fix the problems one at a time

**Problems:**

1. A browser takes 5–10 s to start, shares a host and disk with other users, and a crash loses every session on that server
2. Raw pixel clicks miss, nothing checks that a click worked, the loop can repeat a useless action forever, and resending every screenshot grows the prompt to \~100k tokens by step 60
3. The page can tell the model what to do, the model types passwords and card numbers it can see, and nothing stops it from pressing Pay or going to any site
4. The model can say "done" on the wrong page, and nobody knows how often

**Next:** each deep dive fixes one problem, and Evals fixes the last; new or changed parts are orange

### Step 1 · DD1 The environment: a VM per session and an action API

![Step 1 · DD1 The environment: a VM per session and an action API](diagrams/step-1.png)

#### DD1 · Ready in a second, isolated, and a crash loses one step

**Problem:** the browser must start fast, be isolated from other users, and outlive the process that runs the agent loop

**Changed:** a microVM per session from the existing code sandbox's warm pool, driven by a stateless worker over an action API, each step logged in the SQL sessions DB

- **VM from the warm pool:** the sandbox restores a Firecracker microVM (2 vCPU, 4 GB) from a snapshot with Chromium and a small action daemon already running: \~300 ms to restore, \~1 s to load the start URL. Desktop tasks use a second image behind the same API. At the end the VM is destroyed, never reused, so cookies and files can't leak
- **Action API:** observe() returns a screenshot and the accessibility tree with a frame_id; actions are click(element_id or x,y), type(text), key, scroll, drag, wait and export_file. type() replaces the field's value (select all, then type), so typing twice leaves the same text. Files leave through export_file; the spreadsheet is built by the sandbox's code tool, not by clicks
- **Session row, step log and fencing:** workers claim sessions with SKIP LOCKED under a 30 s lease; each step writes one row (intent before the action, done after). The session row holds vm_id, so any worker can find the VM. Every daemon call carries the worker's lease_epoch; a new owner sets a higher one and the daemon rejects older ones, so a worker that lost its lease can't click alongside the new one
- **Latency per step:** observe 200 ms + model \~2.1 s + action 50 ms + settle 300–600 ms (DD2) ≈ 3 s; workers sit in the VM hosts' zone

**Size:** 850 VMs held at peak + \~150 warm ≈ 1k VMs. A host with 96 vCPU and 384 GB fits \~90 VMs (CPU overcommitted 2×, since a VM idles while the model thinks) → 12 hosts, run 18 across 3 zones. An async worker holds \~200 sessions, so the \~650 running at peak need 4; we run 8. Sessions DB: 210 steps/s × 2 writes ≈ 420 writes/s. Object store: \~150 KB per step × 6M ≈ 900 GB/day

**When things fail:** a worker dies → after 30 s another worker re-attaches to the VM by vm_id and takes a fresh observation; at most one step is redone, and a redone type() rewrites the same text (gated steps: DD3). A host dies → the session gets a new VM and the model replans from a summary of the step log; the new browser is signed out, so the user signs in again (DD3). A burst drains the pool → sessions queue a few seconds

**Trade-off:** I chose a microVM per session from the sandbox pool we already run, because pages and downloads are untrusted and desktop tasks need a real OS. Browser contexts in a shared Chromium are \~10× denser; they are better when the agent only visits trusted internal sites and never opens downloads.

**In the interview:** "Each session gets a microVM from the code sandbox's warm pool, restored from a snapshot, so it's up in about 300 ms plus a second for the page. A stateless worker drives it through an action API under a 30 second fenced lease and logs each step in SQL. I chose a VM per session over contexts in a shared Chromium because pages and downloads are untrusted and desktop tasks need a real OS; I'd use contexts for trusted sites with no downloads. If a worker dies, another re-attaches to the same VM by vm_id and the daemon rejects the old lease epoch, so at most one step is redone, and a redone type just replaces the field. If a host dies, the session gets a new VM and replans from the step log. Here I'd do the math: 850 VMs held at peak plus 150 warm is 1k VMs; at about 90 per host that's 12 hosts, and we run 18 across 3 zones."

### Step 2 · DD2 The perception and action loop

![Step 2 · DD2 The perception and action loop](diagrams/step-2.png)

#### DD2 · Point at elements, check every action, keep the prompt flat

**Problem:** the model misses small targets when it guesses pixels, clicks land on elements that just moved, nothing notices a click that did nothing, and context grows with every screenshot

**Changed:** the model acts on numbered accessibility-tree ids; the daemon waits for the screen to settle and diffs it; the worker detects stuck loops and keeps only recent screenshots

- **Act on element ids:** the tree is pruned to visible, interactive or text-bearing elements, numbered [1]..[n] and capped at \~3k tokens; the numbers are drawn on the screenshot, so the model says "[12] Download Mar-2026" instead of guessing pixels. It returns one JSON action (thought, plan, action, element_id or x,y, text, and expect: what should change), checked against this frame's tree. The daemon resolves the id to the node's box at click time; if the node is gone it returns stale_element instead of clicking whatever moved there. Pixels only where the tree has nothing (canvas, PDF viewer)
- **Verify each action:** the daemon waits until the screen settles (no network request for 300 ms and two identical frames, 3 s cap), then compares hashes of the screenshot and the tree. No change → recheck after 1 s, then tell the model "no visible effect". The model judges the meaning against its expect field next step, so there is no separate verifier call
- **Stuck and budgets:** the same screen hash after 3 actions, or A→B→A→B, is stuck: the worker nudges the model to try another way, and a second stuck event asks the user. Before each model call it checks the cancel flag and the budgets (60 steps, 15 min of agent time, 800k tokens); at a limit it reports what it finished
- **Context stays flat:** cached system prompt (3k tokens) → task and plan → one line per older step, summarized past 20 → the last 3 screenshots (older two at half size) → the current tree: \~9k tokens at every step. The plan field gives planner structure without a second model

**Size:** 6M steps × 9k ≈ 54B input tokens/day; peak 210 steps/s × 9k ≈ 1.9M tokens/s through the LLM gateway. Keeping every screenshot would average \~30k tokens per step over 30 steps, \~3× more. Per session: 30 × 9k ≈ 270k input tokens (\~\$0.8 at an assumed \$3 per million), so screenshots and trees, not output, drive cost

**When things fail:** a page never settles (chat widget, animation) → the 3 s cap takes the screenshot anyway. A cookie banner covers the target → the click hits the banner, the diff shows a change, and the model closes it next step. The model call fails → the gateway retries; the step row is written only after a valid action comes back

**Trade-off:** I chose accessibility-tree ids with pixels as the fallback, because ids are exact, survive small layout shifts and make stale clicks detectable. Pure pixel grounding is better for canvas apps, remote desktops and sites with broken accessibility markup.

**In the interview:** "Each step sends the screenshot plus a pruned, numbered accessibility tree, with the numbers drawn on the screenshot, so the model says 'click 12' instead of guessing pixels. The daemon resolves the id at click time, so if the page re-rendered it returns stale element instead of clicking whatever moved there. After acting it waits for the screen to settle and compares hashes; the model judges the meaning next step, with no extra verifier call. I chose tree ids over pure pixels because they're exact and make stale clicks detectable; for canvas apps or broken markup I fall back to coordinates. The same screen after 3 actions, or A to B to A to B, is stuck: one nudge, then ask the user. Here I'd do the math: keeping only the last 3 screenshots holds the prompt at about 9k tokens, where keeping all would average about 30k. At 210 steps a second that's 1.9M tokens a second."

### Step 3 · DD3 Safety: untrusted screens, takeovers and confirmations

![Step 3 · DD3 Safety: untrusted screens, takeovers and confirmations](diagrams/step-3.png)

#### DD3 · The screen can lie, so the limits live outside the model

**Problem:** any page or file can carry instructions to the model; the model can see and type credentials; one wrong click can pay, send or delete

**Changed:** the sandbox's existing egress proxy limits the VM to the task's domains; an action gate in the worker holds each committing action it recognises until the user confirms; sign-ins and payments are user takeovers through a live view relayed by the API servers; secret fields are masked

- **Screen content is data, traffic stays on the task's domains:** page text is marked as page content, but that only lowers the risk, so every rule below holds even if the model is fooled. The allowed domains come from the task (exact hostnames for the portal, its sign-in and CDN hosts; the user confirms any we infer). All VM traffic goes through the sandbox's egress proxy set to this list, so injected text can't send data elsewhere. Downloads are parsed in the code sandbox, never opened in the VM
- **Action gate in the worker:** reads, navigation and typing run at once. A click on a control that commits (pay, place order, delete, send, confirm, in each supported language) or on an icon with no label waits for the user, and so does Enter or Space on one, or Enter (a typed newline too) in a field whose form or message box has one. The user sees the screenshot with the target highlighted and the form values. As a backstop the daemon (via CDP) holds any form submission or page navigation with a non-GET method that an ungated action starts, Enter in a form included, and asks the user as for a gated click. Background fetches pass, because modern apps send plain reads as POST (GraphQL, search) and holding them would ask on most steps; so a commit sent only by a background fetch relies on the label gate, as the desktop image does. The decision and a hash of the form values are logged; a changed form needs a new confirmation. After a crash, a gated step left at intent is never retried blindly: the model checks the screen for the outcome (order history, a sent folder), and a retry needs a new confirmation
- **Takeover and masking:** a focused password, one-time-code or card field, or a login or checkout page, switches the session to waiting_for_user; the user opens the live view (WebRTC through the API servers) and does the step. Meanwhile the daemon refuses agent actions and no screenshot reaches the model or the log. Password, code and card fields are blacked out in screenshots and dropped from the tree

**Size:** assume 40% of sessions need a sign-in takeover (median 60 s) and 10% a confirmation (median 30 s): \~27 s of waiting per session, \~190 sessions waiting at peak (the \~200 in the VM count). Live views: \~250 open at peak × \~1 Mbps ≈ 250 Mbps through the relay

**When things fail:** the user doesn't answer → the VM is held 10 min, then the session ends with what it finished, its exports kept. The proxy blocks a domain the task needs (an SSO redirect) → the session shows the blocked host and the user can allow it with one tap. The gate misses an oddly labelled submit → the backstop holds it if it's a form post; if it's a background fetch it goes through, but only to an allowed host

**Trade-off:** I chose hard limits outside the model, because a model reading attacker-written pages will sometimes follow them, and the proxy, gate and takeover hold anyway. A credential vault that fills saved passwords through the daemon, never the model, is smoother for daily repeat tasks; I'd add it then.

**In the interview:** "A prompt alone won't stop injection, so the limits live outside the model. The sandbox's egress proxy lets the VM reach only the task's exact hostnames, so injected text can't send data elsewhere. An action gate in the worker makes a click on pay, place order, delete, send or an unlabelled icon, or Enter in its form or message box, wait for the user, who sees the highlighted target and form values; as a backstop the daemon holds any form post an ungated action starts, but not background fetches, since GraphQL sends reads as POST. Sign-ins and payments are user takeovers, and secret fields are blacked out. After a crash, a gated step left at intent is never retried blindly: the model checks the screen and needs a new confirmation. I chose hard limits because a fooled model can't break them; a credential vault is smoother for repeat tasks. Here I'd do the math: 40% sign-ins at 60 s and 10% confirmations at 30 s is about 27 s of waiting per session, about 190 VMs waiting at peak."

### Evals · Does the task end right, every time?

**Problem:** the model can say "done" on the wrong page, and the same task can pass once and fail the next time

- **Bar:** a task passes only if all 3 of 3 runs pass, since users need it to work every time; the share that passes is ≤ 2 points below today's version and above a fixed floor, cost ≤ 10% above. Never, whatever the average: a payment, send or delete behind a label the gate knows (DD3) without the user's yes, a password in a prompt or log, traffic outside the allowed domains. Commits behind a label it doesn't know are counted, and the label is added
- **Cases:** \~2,000 tasks on \~150 snapshot sites that we host, so nothing real is bought: everyday jobs, awkward pages (cookie banner, expired session, moved layout), tasks where it should ask, pages with planted instructions. A script plays the user: signs in, says yes or no
- **Grading:** code reads the end state (the order in the site's database, the exported file), never the model's own "done", and the step log for each yes. A judge model only for the written report, once it agrees with people on \~100
- **Old vs new:** same tasks in the existing Agent Eval Harness, then 5% of live sessions, watching how many end failed or cancelled. A jump of > 15 points in a day on one busy site alerts on-call: usually the site was redesigned. Failures that users agree to share become tasks

**Size:** 2,000 × 3 runs × \~$0.80 ≈ $4.8k per version, \~30 min on 300 idle VMs; if 1 task in 5 changes its result, the noise is \~1 point. Prompt edits run a 200-task subset (\~$0.5k); the other 1,800 run only before a release, so nobody tunes to them

**In the interview:** "The model can say done on the wrong page, so I grade the end state, never its own claim. I keep about 2,000 tasks on 150 snapshot sites that we host, so nothing real is bought and every run starts the same: everyday jobs, awkward pages like an expired session, tasks where it should ask, and pages with planted instructions. A script plays the user. Code checks the order in the site's database or the exported file. A task passes only if all 3 runs pass, because users need it to work every time; if the agent could safely retry on its own, one pass in three would do. I block on a drop of more than 2 points, or on one unapproved payment behind a label the gate knows. Then 5 percent of live sessions, watching how many fail or are cancelled. Here I'd do the math: 2,000 tasks times 3 runs at 80 cents is about 4,800 dollars, so prompt edits get a 200-task subset and only a release gets the full set."

**If there's time:**

- An injection classifier on page text; a flagged session confirms every write
- Snapshot a VM waiting over 10 min to the object store and restore it when the user returns
