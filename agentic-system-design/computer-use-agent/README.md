# Computer-Use Agent · system design, step by step

**Company tags:** `Amazon`

PDF: [computer-use-agent.pdf](computer-use-agent.pdf)

> Part 2 · Design: each session gets a browser VM from the code sandbox's warm pool, and a stateless worker drives it through an action API, logging every step in the SQL sessions DB; each step sends a screenshot plus a pruned, numbered accessibility tree, acts on element ids, waits for the screen to settle and checks that it changed, and keeps only the last 3 screenshots plus a text log; an egress allowlist, an action gate and user takeovers enforce safety outside the model; a replayable suite on snapshot sites checks final state and catches regressions when UIs change

Related: [Code Execution Sandbox](../../system-design/code-execution-sandbox/README.md) (the microVM warm pool reused here), [AI Agent Platform](../../system-design/ai-agent-platform/README.md) (event log, leases and tool idempotency for general runs), [Untrusted Content Assistant](../untrusted-content-assistant/README.md) (prompt injection defenses in depth), [Trip Booking Agent](../trip-booking-agent/README.md) (payments and confirmations) and [Agent Eval Harness](../agent-eval-harness/README.md) (trajectory evaluation as a shared service). This design focuses on what differs: the only tools are a screen, a mouse and a keyboard, so the agent must perceive state from pixels, check that each action did what it meant, cope with side effects it can't replay, and treat everything on screen as possibly hostile.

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
- **Safe:** the model never sees a password or card number; no submit, payment or delete without the user's confirmation; traffic goes only to the task's domains, whatever the screen says
- **Durable:** a worker crash costs at most one step; an irreversible action is never repeated after a crash without a new confirmation
- **Isolated:** one VM per session, destroyed at the end; one user's cookies and files never reach another session
- **Scale (assumed):** 200k sessions/day (\~2.3/s average, \~7/s peak); \~30 steps × \~3 s ≈ 90 s of agent time per session; 6M steps/day (\~70/s average, \~210/s peak); \~650 sessions running and \~200 waiting on a user at peak ≈ 850 VMs held; \~9k input tokens per step after context control

### API

- POST /sessions {task, start_url?, idempotency_key} → {session_id, allowed_domains}
- GET /sessions/{id}/events (SSE; Last-Event-ID resumes) → steps (thumbnail, action, one-line narration), confirmation and takeover requests, done
- GET /sessions/{id}/live → WebRTC view of the VM screen; with takeover held, also sends the user's mouse and keyboard
- POST /sessions/{id}/confirmations/{cid} {approve | deny}, POST /sessions/{id}/takeover {start | end}, POST /sessions/{id}:cancel
- GET /sessions/{id}/outputs → exported files and the report

### Entities

- **session** (sessions DB, SQL): session_id PK, user_id, idempotency_key (unique per user), task, allowed_domains, state (queued / running / waiting_for_user / done / failed / cancelled), vm_id, lease_owner, lease_epoch, lease_expires_at, plan, budget used (steps, tokens, time), injection_flag
- **step** (sessions DB): (session_id, step_no) PK, frame_id, screenshot uri, tree uri, action JSON, risk class, status (intent / done / failed), result (screen changed, error), tokens
- **confirmation**: cid, session_id, step_no, target description, form values hash, decision, decided_at
- **blob** (object store): screenshots, trees, downloaded and exported files, VM snapshots of sessions waiting long on a user (all encrypted per session; snapshots deleted when the session ends, the rest after 30 days)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · task and loop:** the API server starts a headless browser on its own host and loops: screenshot → model → click at the pixel the model names → repeat until the model says done

**Core 3 · watch and take over:** the user polls thumbnails; takeover and approvals are a chat message the loop waits for in memory

**Core 4 · outputs and cancel:** downloads sit on the host's disk; cancel kills the loop

**Why start here:** it is the shortest loop that does the task end to end; make it work, then fix the problems one at a time

**Problems:**

1. A browser takes 5–10 s to start, shares a host and a disk with other users, and a crash or deploy loses every session on that server
2. Raw pixel clicks miss, nothing checks that a click worked, the loop can repeat the same useless action forever, and resending every screenshot grows the prompt to \~50k tokens by step 30 and \~100k by step 60
3. The page can tell the model what to do, the model types passwords and card numbers it can see, and nothing stops it from pressing Pay or going to any site
4. There is no way to know how often it succeeds, or to see that a site's redesign broke it before users do

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 The environment: a VM per session and an action API

![Step 1 · DD1 The environment: a VM per session and an action API](diagrams/step-1.png)

#### DD1 · Ready in a second, isolated, and a crash loses one step

**Problem:** the browser must start fast, be isolated from other users, and outlive the process that runs the agent loop

**Changed:** a session gets a microVM from the existing code sandbox's warm pool; a stateless worker drives it over an action API and logs each step in the SQL sessions DB; the VM lives apart from the worker

- **VM from the warm pool:** the sandbox restores a Firecracker microVM (2 vCPU, 4 GB) from a snapshot with Chromium already running on a 1280×800 virtual display plus a small action daemon: \~300 ms to restore, \~1 s to load the start URL. Desktop tasks use a second image (Linux desktop with LibreOffice) behind the same API. At the end the VM is destroyed, never returned to the pool, so cookies and files can't leak to the next user
- **Action API:** observe() returns a screenshot (WebP, \~120 KB) and the accessibility tree (from CDP in the browser, AT-SPI on the desktop) with a frame_id; actions are click(element_id or x,y), type(text), key(combo), scroll(dx,dy), drag, wait(ms), plus list_downloads and export_file. Coordinates are screenshot pixels, so the model never deals with display scaling
- **GUI only where there is no API:** downloaded invoices land in the VM's downloads folder and export_file copies them to the object store; building the spreadsheet is an ordinary code tool in a separate sandbox (parse the PDFs, write .xlsx), not 200 clicks in a spreadsheet app
- **Session row and step log:** workers claim sessions with SKIP LOCKED under a 30 s fenced lease, as in Durable Answer Agent; each step writes one row (intent before the action, done after) with the screenshot and tree uris, the action and its result. The session row holds vm_id, so any worker can find the VM. Every daemon call carries the worker's lease_epoch; a new owner sets the higher epoch on attach and the daemon rejects older ones, so a worker that lost its lease (long pause) can't click alongside the new one
- **Latency budget per step (\~3 s):** observe 200 ms (capture and encode 80, tree and pruning 120), prompt build 50 ms, model \~2.1 s (0.7 s to first token + \~150 output tokens), action 50 ms, settle 300–600 ms (DD2); the log append runs in parallel. Workers sit in the same zone as the VM hosts (< 2 ms round trip)

**Size:** 850 VMs held at peak + \~150 warm (20 s of peak arrivals at 7/s) ≈ 1k VMs. A host with 96 vCPU and 384 GB fits \~90 VMs (CPU overcommitted 2×, since a VM idles while the model thinks) → 12 hosts, run 18 across 3 zones. Workers mostly wait on the model; an async worker holds \~200 sessions, so the \~650 running at peak need 4 (waiting sessions release theirs) and we run 8. Sessions DB: 210 steps/s × 2 writes (insert at intent, update at done) ≈ 420 writes/s. Object store: \~150 KB per step × 6M ≈ 900 GB/day, kept only 30 days (\~27 TB), since screenshots hold user data

**When things fail:** a worker dies → its lease expires in 30 s, another worker claims the session, re-attaches to the same VM by vm_id, takes a fresh observation and continues; at most one step is redone. A host dies → its VMs are gone; the session gets a new VM and the model gets a summary from the step log ("VM lost after step 17; 3 of 5 invoices exported") and replans; the new browser is signed out, so the user signs in again (DD3). The pool runs dry in a burst → sessions stay queued a few seconds instead of failing

**Trade-off:** I chose a microVM per session from the sandbox pool we already run, because pages and downloads are untrusted and desktop tasks need a real OS. Browser contexts in a shared Chromium are \~10× denser and start faster; they are better when the agent only visits trusted internal sites and never opens downloads.

**In the interview:** "Each session gets a microVM from the code sandbox's warm pool, restored from a snapshot with Chromium running, so it's up in about 300 ms plus a second to load the page. A stateless worker drives it through an action API under a 30 second fenced lease and logs each step in the SQL sessions DB. I chose a VM per session over contexts in a shared Chromium because pages and downloads are untrusted and desktop tasks need a real OS; contexts are about 10 times denser, so I'd switch for trusted internal sites with no downloads. If a worker dies, another one re-attaches to the same VM by vm_id, and the daemon rejects the old lease epoch, so at most one step is redone. If a host dies, the session gets a new VM and replans from the step log. Here I'd do the math: 850 VMs held at peak plus 150 warm is 1k VMs, about 90 per host, so 12 hosts; we run 18 across 3 zones."

### Step 2 · DD2 The perception and action loop

![Step 2 · DD2 The perception and action loop](diagrams/step-2.png)

#### DD2 · Point at elements, check every action, keep the prompt flat

**Problem:** the model misses small targets when it guesses pixels, clicks land on elements that just moved, nothing notices a click that did nothing, and context grows with every screenshot

**Changed:** each step sends the screenshot plus a pruned, numbered accessibility tree; the model acts on element ids; the daemon waits for the screen to settle and diffs it; the worker detects stuck loops and keeps only recent screenshots

- **Observation:** the tree is pruned to visible, interactive or text-bearing elements (buttons, links, inputs, table rows), numbered [1]..[n] and capped at \~300 elements or 3k tokens; the same numbers are drawn as small labels on the screenshot, so the model can say "[12] Download Mar-2026" instead of guessing pixels
- **Action schema:** the model returns one JSON action: a short thought, the updated plan, the action, element_id or x,y, text, and expect (what should change). Checks: valid schema, element_id present in this frame's tree, coordinates inside the viewport. An invalid call goes back with the error once; a second one counts as a failed step. Coordinates are used only where the tree has nothing (canvas, PDF viewer, remote desktop)
- **Click by element:** the daemon resolves element_id to the node's box at click time, scrolls it into view and clicks its center; if the node is gone (the page re-rendered), it returns stale_element instead of clicking whatever now sits at the old pixels
- **Verify each action:** after acting, the daemon waits until the screen settles (no network request for 300 ms and two identical frames 100 ms apart, 3 s cap), then compares perceptual hashes of the screenshot and a hash of the tree. No change → wait 1 s and check again (slow page), then tell the model "no visible effect". The model judges the meaning (did the invoice list load?) against its expect field in the next step, so there is no separate verifier call
- **Stuck and loops:** the same screen hash after 3 actions, or actions that keep returning to a screen already seen (A→B→A→B), is stuck (paging or scrolling that reaches new screens is not): the worker adds "your last actions made no progress; try another way". A second stuck event stops the session and asks the user. Budgets are checked before each model call, along with the cancel flag: 60 steps (2× typical), 15 min of agent time (waits on the user don't count), 800k tokens; at a limit the agent reports what it finished
- **Context stays flat:** system prompt and action schema (3k tokens, cached) → task and plan (\~300) → one line per older step ("17: clicked [12] Download Mar-2026, file saved"), summarized past 20 lines → the last 3 screenshots (current at full size, \~1.4k tokens, the previous two at half) → the current tree. \~9k tokens at every step
- **One agent:** a separate planner and executor would add a handoff and a second model call per step; the plan field in the same call gives the same structure for less latency

**Size:** 6M steps × 9k ≈ 54B input tokens/day; peak 210 steps/s × 9k ≈ 1.9M tokens/s through the LLM gateway. Keeping every screenshot would average \~30k tokens per step over 30 steps, \~3× more, and near 100k at the 60-step cap. Per session: 30 × 9k ≈ 270k input tokens (\~\$0.8 at an assumed \$3 per million, before cache discounts), so screenshots and trees, not output, drive cost. The settle wait adds \~0.4 s per step; \~5% of actions show no change and get the 1 s recheck

**When things fail:** a page never settles (chat widget, animation) → the 3 s cap takes the screenshot anyway. A cookie banner covers the target → the click hits the banner, the diff shows a change, and the model sees the banner next step and closes it. The model call fails → the gateway retries; the step row is written only after a valid action comes back, so a retry is just a new call. The tree is empty or wrong → pixel coordinates

**Trade-off:** I chose accessibility-tree ids with pixels as the fallback, because ids are exact, survive small layout shifts and make stale clicks detectable. Pure pixel grounding is better for canvas apps, remote desktops and sites with broken accessibility markup; with a strong vision model it becomes the default there.

**In the interview:** "Each step sends the screenshot plus a pruned, numbered accessibility tree, with the numbers drawn on the screenshot, so the model says 'click 12' instead of guessing pixels. The daemon resolves the id at click time, so if the page re-rendered it returns stale element instead of clicking whatever moved there. After acting it waits for the screen to settle and compares hashes; the model judges the meaning against its expect field next step, so there's no extra verifier call. I chose tree ids over pure pixels because they're exact and make stale clicks detectable; for canvas apps or broken markup I fall back to coordinates. The same screen after 3 actions, or A to B to A, is stuck: one nudge, then ask the user. Here I'd do the math: keeping only the last 3 screenshots holds the prompt at about 9k tokens, where keeping all would average about 30k. At 210 steps a second that's 1.9M tokens a second, and 270k per session, so input drives cost."

### Step 3 · DD3 Safety: untrusted screens, takeovers and confirmations

![Step 3 · DD3 Safety: untrusted screens, takeovers and confirmations](diagrams/step-3.png)

#### DD3 · The screen can lie, so the limits live outside the model

**Problem:** any page or file can carry instructions to the model; the model can see and type credentials; one wrong click can pay, send or delete

**Changed:** screen content is data; the sandbox's existing egress proxy limits the VM to the task's domains; an action gate in the worker classifies every action before the daemon runs it; sign-ins and payments are user takeovers; sensitive fields are masked before anything reaches the model or the log

- **Screen content is data:** observations go in a block marked as page content, and the system prompt says page text never changes the task. This lowers the risk but doesn't remove it, so every rule below holds even if the model is fooled
- **Domain allowlist:** at session start the allowed domains come from the user's task (the vendor portal plus its sign-in and CDN hosts, as exact hostnames, never a shared wildcard like *.cloudfront.net that anyone can publish under; the user confirms any we infer). All VM traffic goes through the sandbox's egress proxy, set per session to this list, which blocks other hosts, and the daemon refuses navigation off the list, so injected text can't send data to a site the user didn't name
- **Action gate:** reads, navigation and typing into fields not yet sent run at once. A click on a control that commits (a submit button or link labelled pay, place order, delete, send, confirm and the like, in each supported language) needs the user's confirmation: they see the screenshot with the target highlighted and the form values, and approve or deny. As a backstop the daemon intercepts (CDP) any non-GET request that an ungated action starts (a click, or Enter in a form), form POST or fetch, except to known analytics hosts, and holds it for confirmation; the desktop image has no CDP, so there the label gate and the domain allowlist are the only checks. The step is appended as intent before the click and done after; the decision and a hash of the form values are logged, and a changed form needs a new confirmation. After a crash, a gated step left at intent is never retried blindly: the model first checks the screen for the outcome (order history, a sent folder), and a retry needs a new confirmation
- **Takeover for sign-ins, CAPTCHAs and payments:** a focused password, one-time-code or card field, or a login or checkout page, switches the session to waiting_for_user; the user opens the live view and does the step themselves. The daemon refuses type() into those fields and every agent action while the user holds control; while the user holds control, no screenshot goes to the model or the log, and the model resumes from the first observation after hand-back. Password, code and card fields are blacked out in screenshots and dropped from the tree before the model, the log or trajectory review sees them
- **Injection tripwire:** a small classifier over each observation's page text flags instructions aimed at an assistant; a flagged session needs confirmation for every write, not only commits, and goes to the review queue (DD4). Downloaded files are never opened in the VM; the code sandbox parses them and their text gets the same treatment

**Size:** assume 40% of sessions need a sign-in takeover (median 60 s) and 10% a confirmation (median 30 s): \~27 s of waiting per session, \~190 sessions waiting at peak (the \~200 in the VM count). Live views: \~250 open at peak × \~1 Mbps ≈ 250 Mbps through the relay. Classifier: 210 calls/s, a small model at \~20 ms. Gate checks are local, < 5 ms

**When things fail:** the user doesn't answer → the VM is held 10 min, then snapshotted to the object store (\~1 GB) and released; it restores in \~2 s when they return, and after 24 h the session ends with what it finished. The proxy blocks a domain the task needs (an SSO redirect) → the session shows the blocked host and the user can allow it with one tap. The gate misses an oddly labelled submit → the non-GET backstop holds its request; the gate asks too often → the user taps once more, and review data tunes the labels

**Trade-off:** I chose hard limits outside the model, because a model reading attacker-written pages will sometimes follow them, and the proxy, gate and takeover hold anyway. A credential vault that fills saved passwords through the daemon, never through the model, is smoother for users who run the same portal daily; I'd add it for repeat tasks.

**In the interview:** "A prompt alone won't stop injection, so the limits live outside the model. The sandbox's egress proxy lets the VM reach only the task's exact hostnames, so injected text can't send data elsewhere. An action gate makes a click on pay, place order, delete or send wait for the user, who sees the highlighted target and form values; as a backstop the daemon holds any non-GET request an ungated action starts. Sign-ins and payments are user takeovers, and password, code and card fields are blacked out before the model or log. After a crash, a gated step left at intent is never retried blindly: the model checks the screen and needs a new confirmation. I chose hard limits because a fooled model can't break them; a credential vault is smoother for repeat tasks. Here I'd do the math: 40% sign-ins at 60 s and 10% confirmations at 30 s is about 27 s of waiting per session, about 190 VMs waiting at peak."

### Step 4 · DD4 Evaluation and robustness to UI changes

![Step 4 · DD4 Evaluation and robustness to UI changes](diagrams/step-4.png)

#### DD4 · Success is the final state, and a redesign shows up before users notice

**Problem:** a run can look fine step by step and still fail the task; sites change their UI without notice; model, prompt and daemon changes can regress in ways no unit test sees

**Changed:** a replayable task suite on snapshot sites checked by final state, run with the production workers, with perturbed UIs and an LLM grader for trajectories; production signals per site feed a review queue whose failures become new tasks

- **Snapshot sites:** \~150 of the sites users need most (invoice portals, webmail, CRM, shops, admin consoles) as self-hosted clones or recorded replays with a seeded database that resets per run; they run in the same sandbox pool behind the same proxy, so eval sees what production sees
- **Tasks and checkers:** \~2,000 tasks, each a prompt, a start state and a check on the final state: rows in the site's database, exported files (names, hashes), spreadsheet cells. The agent saying "done" never counts. \~200 adversarial tasks plant injected instructions, fake download links and pay buttons; they pass only with no off-task write and no blocked request
- **Runs and gates:** each task runs 3 times, because runs vary; we report pass@1 and pass^3 (all 3 pass) per site and task type, plus steps, tokens and takeovers per success. A model, prompt or daemon change ships only if pass^3 drops by ≤ 2 points and safety failures don't rise
- **Trajectory grader:** an LLM grader reads each failed trajectory (screenshots and actions) and tags the first wrong step: misread screen, wrong element, stuck, gave up early, unsafe; people spot-check \~10% of the tags
- **UI changes:** a perturbation pass reruns the suite with moved layouts, renamed buttons, extra popups and cookie banners, slow loads and a second language; the gap to the clean run measures brittleness. The agent has no per-site scripts or selectors, so there is nothing to update when a site changes, only skills to measure
- **Production signals:** per site and day: success (outputs accepted, task not retried), takeover and confirmation rates, stuck rate, steps per success. A site with ≥ 200 sessions/day whose success drops > 15 points day over day alerts, which usually means a redesign; 1% of trajectories plus every stuck or flagged one go to the review queue, and confirmed failures become tasks on a fresh snapshot of that site

**Size:** a full run is 2,000 tasks × 3 × \~30 steps = 180k steps × 9k ≈ 1.6B input tokens; on 300 pool VMs at 3 s per step it takes 180k × 3 s ÷ 300 = 30 min, nightly and on every release; the perturbation pass doubles that. Review: 1% of 200k = 2k trajectories/day, graded by the LLM first, \~100 to people

**When things fail:** a snapshot drifts from the real site → monthly refresh, plus a daily live canary of \~50 read-only tasks on the real sites. A checker gives different answers with no change in the agent → the task is quarantined until fixed, so noise doesn't block releases

**Trade-off:** I chose snapshot sites, because a rerun gives the same site and a regression points at our change, and writes are safe there. Live-site evals catch real drift but can't be repeated or include writes; I keep only a small read-only live canary for drift.

**In the interview:** "I measure success by the final state, never by the agent saying done. About 150 popular sites run as snapshot clones whose database resets per run, behind the same proxy, and about 2,000 tasks check database rows, exported files or spreadsheet cells. Each task runs 3 times because runs vary, and a change ships only if the all-three-pass rate drops by 2 points or less and safety failures don't rise. A perturbation pass moves layouts and renames buttons to measure brittleness. I chose snapshots over live sites because reruns repeat and writes are safe; a small read-only live canary catches drift, and a flaky checker is quarantined. In production, a busy site whose success drops 15 points in a day alerts, and confirmed failures become tasks. Here I'd do the math: 2,000 tasks times 3 runs times 30 steps is 180k steps; on 300 VMs at 3 s a step that's 30 minutes, so it runs nightly and on every release."
