# Drafting evals (PRI-15)

The suite that picks, and then guards, the model that drafts the Statement of Claim analysis. It runs the
same synthetic intakes through the PRI-11 client and prompt for each model, checks every output, and writes a
Markdown comparison report. It stays in the repo as the regression check for any prompt or model change.

- `fixtures/`: synthetic intakes, one JSON file each (never real client data).
- `models.json`: the candidate models and the settings each is run with.
- `reports/`: committed comparison reports.
- `golden/pending-review/`: Form 14A drafts waiting for counsel review.
- `responses/` (gitignored): every raw model response, saved as it arrives.
- Code: `src/test/kotlin/com/clientintake/coreapi/evals/`. The checkers are unit-tested by `./gradlew test`; the
  live runner never runs in `build` or per PR.

## Selection thresholds

Agreed before any model was run. A model must meet all three, over every fixture and every run:

| Check | Threshold |
| -- | -- |
| Invented facts (a date, dollar amount, or proper name not in the intake or template) | **0** |
| Schema-valid after the one retry | **≥ 95%** |
| Gap detection (each missing fact listed in `gaps` **and** marked with a `[...]` placeholder) | **≥ 90%** |

Among the models that meet them, pick the cheapest (list price per draft) whose provider meets our data rules:
zero data retention, no training, and an acceptable region. Then counsel reviews the top two models' drafts for 3
fixtures before the choice is final.

Case citations and statutes outside the template are reported too. The PRI-11 validator already rejects them, so a
usable output can't contain them; they would show up as schema-valid failures.

The runner exits 1 when the configured production model (`LLM_MODEL`, or its default in `application.properties`)
misses a threshold, so a run works as a regression gate.

## What each check does

- **Schema valid, first try / after retry**: the PRI-11 `DraftAnalysisGenerator`, unchanged: JSON, the schema,
  then the drafting rules; one retry with the problems fed back.
- **Invented facts**: every date, dollar amount, and capitalized name in the output must appear in the prompt the
  model got (the intake facts and the template). Placeholders are skipped, and so are all-caps words in `gaps` when
  looking for names (a gap written in placeholder style, without the brackets). A day added to a month the client gave
  counts; a total the client never stated counts. Generic place and institution words ("City of", "Emergency
  Department") don't count as names, but the specific part of a name does. A deadline in the limitation assessment
  that is a whole number of years after an intake date ("March 14, 2027" from "March 14, 2025") is analysis, not a
  fact: it isn't counted, and the report lists it so someone can check the arithmetic. It's deliberately strict:
  every flagged output is listed in the report for a person to review.
- **No case citations / statutes in template**: the PRI-11 rules (`citesCase`, `namesStatuteOutside`).
- **Gap detection**: each fixture lists the facts it leaves out (`expectedGaps`), with words to look for in `gaps`
  and inside placeholders.
- **Consistency**: each fixture runs 3 times per model; the report shows how often all runs agree.

## Running it

Needs `LLM_API_KEY` (an OpenRouter key) in `.env`, plus the usual Docker for compiling.

```sh
set -a && . ./.env && set +a
./gradlew runEvals --args="--runs 1 --free --max-cost-usd 3 --report evals/reports/$(date +%F).md"
```

Options (`./gradlew runEvals --args="--help"` prints them): `--candidates a,b` (default: every non-reserve candidate;
`production` means the configured production model with its production settings), `--fixtures a,b`, `--runs 1-3`,
`--free`, `--max-cost-usd` (default 3), `--offline`, `--report PATH`, `--gate MODEL`, `--golden a,b`.

Cost rules built in:

- Every response is saved under `responses/prompt-v<PROMPT_VERSION>/<model>/<fixture>/run-<n>/` as it arrives.
  Later runs reuse saved responses for the same request; only a new model, prompt version, fixture, or run number
  calls a model. `--offline` re-scores and re-reports saved responses without calling anything.
- Before calling, it prints the estimated cost (calls × expected tokens × current OpenRouter prices) and stops if
  that's over `--max-cost-usd`. While running it adds up OpenRouter's reported cost and stops calling at the limit.
- Reasoning is set to the lowest effort each model accepts (`reasoningEffort` in `models.json`), and output is
  capped (`maxTokens`).
- Eval runs leave zero data retention off and providers unpinned, because fixtures are synthetic. Production
  settings and their startup checks are unchanged.

A comparison is two rounds: every candidate × every fixture × 1 run (`--runs 1 --free`), then 2 more runs for the
models that passed (`--candidates a,b --runs 1-3`, without `--free`).

### In CI

`.github/workflows/evals.yml` runs the production model (3 runs) weekly and on demand (Actions → Drafting evals →
Run workflow), with the key from the `OPENROUTER_API_KEY` secret. It uploads the report and responses as artifacts
and fails when the production model misses a threshold. It never runs on pull requests.

## Adding a candidate

Add an entry to `models.json`:

- `id`: the OpenRouter model ID; `freeId`: its `:free` variant, if any.
- `reasoningEffort`: the lowest effort the model accepts (`none` where it can be turned off; see `reasoning` in
  OpenRouter's `/api/v1/models`). Leave it out for models that don't reason.
- `maxTokens`: enough for a full draft (about 2,500 tokens), plus headroom where reasoning can't be turned off.
- `structuredOutput`: `false` only if the model rejects `response_format`.
- `selfHosting` and `notes`: shown in the report's data table.
- `reserve: true` keeps it out of runs unless named with `--candidates`.

Then run it with `--candidates <id>`.

## Adding a fixture

Add `fixtures/<id>.json` (synthetic only: made-up names, places, and amounts). `kind` is `complete`, `sparse`, or
`temptation`; `answers` and `questions` (the wording the client was shown, in order, as core-web-app sends it) must
be a valid intake (`EvalFixturesTest` checks; each matter type needs a complete and a sparse fixture); every `sparse` or
`temptation` fixture lists its `expectedGaps`. Adding a fixture means calls for it on the next run of each model.

## Golden Form 14A drafts

`--golden model-a,model-b` writes those models' run-1 drafts for the first 3 fixtures (or `--golden-fixtures`) to
`golden/pending-review/<model>/`. They are **not** locked: counsel reviews them first (LLD §5). After counsel signs
off on a draft, move it to `golden/approved/<model>/` in a PR that names the reviewer and date, and drop the
"PENDING COUNSEL REVIEW" header line. Approved drafts are the reference for later prompt or model changes.

## When the prompt or a template changes

Bump `PROMPT_VERSION` (the prompt snapshot test makes you). Saved responses are keyed by prompt version, so the next
run calls each model again. Compare the new report with the last committed one before changing `LLM_MODEL`.
