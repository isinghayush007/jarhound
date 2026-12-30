# Evaluation

The evaluation checks whether the agent gives right answers on the sample services, and measures
what tool search, generated programs and caching save. This page says how to run it; what came out
is in [Results](results.md). Questions and their accepted
answers are in `evals/tasks.json`: each has an `id`, a `question`, `needs` (the servers it uses,
`workspace` and/or `advisory`) and `answer`, a list of accepted answer sets. The runner adds the
same instruction to every question: end with one line `ANSWER: ...` (or `ANSWER: unknown`).
A question counts as solved when the last `ANSWER` line matches one of its accepted answer sets
after trimming, lower case and removing quotes, markdown marks and a final full stop. The text
around the answer line is not judged, and a missing `ANSWER` line counts as not solved.

The four `audit-...` questions are the hard ones: they need the known vulnerabilities of 32 to 48
package versions. Their answers were worked out from the tools' own results by a script, without
an LLM, and hold for the recorded OSV.dev and deps.dev answers in `evals/recorded/`.

A run stopped by a rate limit or an overloaded model is not counted as a wrong answer: it is
kept apart, retried, and counted in its own column. A crash, timeout or other host error is
recorded as an error and counts as not solved. A run whose answer has no diagnostics line is
recorded as an error and left out of the medians. A run that is not solved also keeps the last
4,000 characters of the host's stderr in its saved record, so failures can be read afterwards.

## Run the evaluation

Build the jars first ([Build](development.md#build)), get an API key and export it (the key stays in the environment and is
never written to a result file):

```sh
export GEMINI_API_KEY=your-key
python3 evals/run_evals.py --runs 3 --name baseline
```

Each run gets a fresh temporary folder, runs `java -jar host/target/host.jar "<question>"`, and
reads the `diagnostics` line from `jarhound.log`. Every finished run is appended at once to
`evals/results/<name>.jsonl`; run the same command again to continue where it stopped. Useful
options: `--tasks a,b`, `--model`, `--set KEY=VALUE` (environment for the host), `--pause`
(seconds between runs), `--timeout` (seconds per run, default 180) and `--record`. The runner
starts the replay server and the advisory server on free ports when a selected question needs
them, and stops them at the end and on Ctrl-C. It sets `JARHOUND_WORKSPACE` to the repository's
`samples` folder and, when the advisory server is running, `JARHOUND_ADVISORY_URL` to its MCP
endpoint for the host; these names must match the host configuration, and `--set` overrides
them. The advisory server gets `JARHOUND_ADVISORY_OSV_URL` and
`JARHOUND_ADVISORY_DEPS_DEV_URL`.

`--github` connects GitHub's MCP server for every question (it needs Docker and
`GITHUB_PERSONAL_ACCESS_TOKEN`) and adds five questions about merged pull requests of this
repository, whose answers can't change. With it, the host has more than 50 tools, so tool search can be
compared with sending every definition: add `--set JARHOUND_TOOLSEARCH=off` to a second run.
Without `--github` these five questions are left out.

## Recorded answers

OSV.dev answers change when a new advisory is published, so the evaluation replays recorded
answers instead of calling the real services. `evals/recorded/recorded.json` holds answers
recorded on 2026-12-29 for every package in the samples, `log4j-core` 2.99.9, and the
version lists and batch queries for `log4j-core`, `commons-lang3` and `commons-collections`.
Run with `--record` during the first real runs: it answers from the recording where it can,
calls OSV.dev and deps.dev only for requests that are missing, and saves those. In normal
replay mode a request that was not recorded gets HTTP 501, is printed, and stops the evaluation
with an error, so a stale recording shows up at once. `evals/replay.py --record` and `--replay`
can also be run by hand; the advisory server is pointed at it with
`JARHOUND_ADVISORY_OSV_URL` and `JARHOUND_ADVISORY_DEPS_DEV_URL`.

## Report

```sh
python3 evals/report.py baseline
python3 evals/report.py baseline tools --update-readme
```

The report prints one Markdown table with one row per results file: model, UTC date, runs,
solved percent, median tokens (input plus output), median LLM requests, median tool calls,
median time in milliseconds, the number of runs without an `ANSWER` line and the number of
rate-limited attempts kept apart. Medians cover runs that wrote a diagnostics line.
`--update-readme` replaces the table between the `evals-results:start` and
`evals-results:end` comments in [Results](results.md#every-evaluation-run).

## Measure the cache

`evals/cache_bench.py` measures what the host's cache and the servers' change notices save. It needs
no API key: a small scripted LLM answers, so the numbers don't depend on a model.

```sh
python3 evals/cache_bench.py
```

It asks 20 questions that attach the same three resources, once with the cache off and once with it
on. Then it saves a changed `pom.xml` and measures how long the LLM still gets the old text. With
`--time-limit-alone` it repeats the second part without change notices, which takes 10 minutes,
because that is the `ttlMs` of a `pom.xml`.

The numbers are in [Results](results.md#caching), together with what they do not say.
