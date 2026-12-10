# Autonomous Runner — specification

**Status:** proposed, not built
**Goal:** a test case in English goes in; a reviewed `RecordedFlow` and generated Java come out, with nobody tapping the mirror.

---

## 1. The one idea

The dashboard is not the studio. **The dashboard is a client of the recording API.**

When QA taps the mirror, the browser posts coordinates to `/api/flow/step/tap`. The server
resolves the element from the page source, ranks its locators, checks the target repo for an
existing declaration, takes a screenshot, appends a `RecordedStep` and returns the updated
code preview.

The autonomous runner is a **second client of that same API**. It reads the screen, decides
where to tap, and posts the same request. Nothing downstream knows or cares that no human was
involved.

```
          ┌────────────────────┐
          │  dashboard (human) │──┐
          └────────────────────┘  │   POST /step/tap
                                  ├──────────────────▶  recording API  ──▶  RecordedFlow  ──▶  codegen
          ┌────────────────────┐  │                     (unchanged)          (unchanged)        (unchanged)
          │ autonomous runner  │──┘
          └────────────────────┘
```

Everything the studio already does to a recorded flow — replay, locator re-pointing, loops,
per-step assertions, fragments, diff-before-write, the style gate — applies unchanged to a
flow the runner produced. **That is the entire architectural argument for not building this as
a separate tool.**

### Why that matters more than it sounds

The runner will be wrong. Routinely, at first. It will tap the wrong coin, miss a bottom
sheet, mistake a disabled button for an enabled one.

When it is wrong, the flow opens in the step editor and a human fixes it: drag the step,
re-point the locator, insert one in between, wrap it in try/catch. A tool that generates code
directly from a prompt has no such repair path — a wrong step means re-prompting and hoping.
Producing a `RecordedFlow` rather than a `.java` file is what buys that, and it is the thing a
general-purpose competitor structurally cannot copy.

---

## 2. What already exists

Verified against the codebase, not assumed.

| Need | Exists today | Where |
|---|---|---|
| Real-device session | yes | `AppiumSessionService` |
| Screenshot (base64) | yes | `AppiumSessionService.captureScreenshotBase64()` |
| UI hierarchy as a tree | yes | `PageSourceTreeService.build(xml, x, y)` → `Tree` of `SourceNode` |
| Per-element locator candidates, ranked | yes | `SourceNode.candidates()`, `ClickResolverService` |
| Element bounds in pixels | yes | `SourceNode.rect()` |
| Record a tap / input / scroll / gesture | yes | `POST /step/tap`, `/step/input`, `/step/scroll`, `/step/gesture` |
| Ambiguous-locator warning | yes | `StepResponse.locatorWarning` |
| "this locator already exists in the repo" | yes | `StepResponse.existingLocator` |
| Reuse an existing repo method | yes | `MethodCatalogService.suggestFor(step)` |
| Start / persist / resume a flow | yes | `POST /start`, `FlowSessionService` |
| Replay a flow against the device | yes | `FlowReplayService` |
| Generate Locators / Page / Test | yes | `codegen` package |
| LLM gateway | **partly** | `BifrostClient.ask(system, user)` — text only, 1024 tokens, single turn, **called from nowhere** |

**The only genuinely missing piece is the decision step.** Capture and execute and emit are
built, tested and in production use.

---

## 3. What has to be built

### 3.1 `BifrostClient` needs three things it does not have

The gateway speaks the Anthropic Messages shape (`/v1/messages`, `x-api-key`,
`anthropic-version`), so all three are additive, not a rewrite.

1. **Vision.** The runner must send the screenshot alongside the hierarchy. The hierarchy says
   what exists; the screenshot says what it looks like and which thing is in front. Add an
   image content block to the user message.
2. **A bigger budget.** `max_tokens: 1024` is fine for naming a method. A decision turn that
   returns a plan plus reasoning needs more; make it a parameter.
3. **Multi-turn.** `ask()` is one-shot. The runner needs a conversation so the model remembers
   what it already tried and why that failed. Add `ask(List<Message>)`.

Keep `ask(String, String)` as-is — codegen will want it.

### 3.2 The runner loop

New package: `com.jar.flowcapture.autonomous`.

```
startFlow(testCase.name)
repeat until done, failed, or step budget exhausted:
    screenshot  = appium.captureScreenshotBase64()
    hierarchy   = pageSourceTree.build(appium.capturePageSource(), null, null)
    decision    = model.decide(testCase, stepsSoFar, hierarchy, screenshot)
    case decision:
        TAP(nodeId, label)       -> POST /step/tap   with the node's rect centre
        INPUT(nodeId, label, v)  -> POST /step/input
        SCROLL(direction)        -> POST /step/scroll
        BACK                     -> POST /step/utility (navigateBack)
        ASSERT(nodeId, kind, v)  -> POST /step/{id}/assertion on the last step
        DONE(reason)             -> stop, success
        STUCK(reason)            -> stop, hand to a human
    record the StepResponse; feed locatorWarning and existingLocator back into the next turn
```

**Coordinates come from the hierarchy, not from the model.** The model picks a `nodeId`; the
runner reads `SourceNode.rect()` and posts the centre point. A model that invents pixel
coordinates is a model that taps the wrong thing — this removes a whole category of failure,
and it means the existing coordinate-based endpoints need no change at all.

### 3.3 What the model sees each turn

- The test case: title, steps, expected results.
- Which test-case step is currently being satisfied.
- The actions taken so far, as labels, not as code.
- A **flattened, filtered** hierarchy — interactive and text-bearing nodes only, each as
  `id | class | resource-id | text | content-desc | bounds`. The full tree is thousands of
  nodes and most are layout containers.
- The screenshot.
- Any `locatorWarning` from the previous step.

### 3.4 What the model returns

Strict JSON, one action per turn, validated before execution. One action per turn — not a
batch — because the screen after the tap is the only honest input to the next decision.

```json
{
  "reasoning": "The rewards tab is at the bottom. Tapping it satisfies step 1.",
  "action": "TAP",
  "nodeId": 142,
  "label": "rewards tab",
  "testCaseStep": 1,
  "confidence": "high"
}
```

`label` goes straight through to `actionLabel`, which becomes the locator field name
(`getRewardsTab()`). Naming is therefore a decision the model makes with the screen in front
of it, which is better than naming it afterwards from the code.

---

## 4. Guardrails

These are the difference between a demo and a tool.

**Step budget.** Hard cap, default 40. A runner that cannot finish in 40 steps is lost, and
every further step costs money and makes the flow harder to repair.

**No-progress detector.** If the page source hash is unchanged after an action, the action did
nothing. Twice in a row on the same node and the runner stops and says so. This is the single
most common autonomous failure and it is cheap to detect.

**Loop detector.** The same `(nodeId, action)` three times is a loop, not persistence.

**Ambiguous-locator stop.** When `StepResponse.locatorWarning` says the chosen locator matches
104 elements, the step is recorded but flagged. Above a threshold of flagged steps, stop: the
flow would generate a test that passes without doing anything.

**App-boundary check.** `AppiumSessionService.foregroundPackageWarning()` already exists. If
the runner leaves the app under test, stop. Nobody wants it wandering into Settings.

**Human-visible from the first step.** The runner writes into the *current flow*, so the
dashboard's step tree fills in live and the mirror shows the device. Watching it work is how
trust gets built, and how a QA catches a wrong turn at step 3 instead of step 30.

**Stop, never guess.** When the model is not confident, `STUCK` is a correct answer. A runner
that invents a plausible tap produces a flow that looks right and tests nothing — strictly
worse than stopping, because it consumes a reviewer's trust.

---

## 5. Where it fits in the UI

A third mode alongside Record and Replay, in the same dashboard:

1. QA writes or pastes a test case.
2. **Run** — the step tree fills in live, each step annotated with the model's reasoning.
3. The runner stops: done, or stuck with a reason.
4. QA reviews the **flow**, not the code — the thing they already know how to edit.
5. **Replay** to prove it, then **Finish & Generate** as today.

Step 4 is the product. Everything upstream is plumbing.

---

## 6. Build order

| # | Piece | Depends on | Rough size |
|---|---|---|---|
| 0 | `allowInvisibleElements` decision | — | half a day |
| 1 | `BifrostClient`: vision, token budget, multi-turn | — | 1 day |
| 2 | Hierarchy flattener + filter for model input | — | 1 day |
| 3 | Decision schema, parser, validator | 1, 2 | 1 day |
| 4 | Runner loop + guardrails, `TAP` and `SCROLL` only | 3 | 2–3 days |
| 5 | `INPUT`, `BACK`, `ASSERT` | 4 | 1–2 days |
| 6 | Dashboard mode: test case in, live tree, stop reason | 4 | 2 days |
| 7 | Test-case generation from a PRD or Jira ticket | 1 | 1–2 days |

Step 0 is not optional and not padding. Every turn of the loop asks the model what is on
screen. While the studio sees six elements on Rewards that `mvn test` sees none of, the runner
will confidently record flows that cannot run.

A walking skeleton — a two-step flow driven end to end with no human input — is reachable at
the end of item 4.

---

## 7. What will actually be hard

**Compounding error.** Ninety-five percent per step sounds fine until the arithmetic: a
twenty-step flow succeeds thirty-six percent of the time. This, not model quality, is the wall.
Two things help more than anything else: a *written test case* turns open-ended exploration
into following a script, and the replay engine can verify the runner's own work.

**Cost and latency.** One vision call per step. A twenty-step flow is twenty-plus round trips
— minutes, not seconds, and real money per run.

**One phone.** Autonomous runs want parallelism and there is one device on the desk. The
BrowserStack App Automate workflow already in `Jar_Frontend_Automation` is the eventual path,
but it is not a first-iteration concern.

**Scrolling to find things.** The model can only pick from what the hierarchy currently holds.
Something below the fold does not exist to it. `SCROLL` plus the no-progress detector is the
first answer; `scrollUntilAnyFound` already exists in `AppiumSessionService` and is a better
one once the runner knows what it is looking for.

---

## 8. Explicitly out of scope

Multi-device flows, accessibility scanning, geo-located sessions. Those sell device-cloud
minutes; they are not what makes a companion useful here.
