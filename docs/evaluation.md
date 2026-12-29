# Evaluation

The evaluation checks whether the agent gives right answers on the sample services, and later
measures what tool search, generated code and caching save. Questions and their accepted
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
`evals-results:end` comments in this file.

<!-- evals-results:start -->
_No results recorded yet._
<!-- evals-results:end -->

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

Measured on 2026-12-30 on a Mac, medians of five runs (the 598 s were measured once):

| 20 questions about the same three resources | Server calls | Total time |
| --- | ---: | ---: |
| Cache off | 140 | 29.0 s |
| Cache on | 7 | 1.6 s |

| After saving a `pom.xml` | Old text used for |
| --- | ---: |
| Time limit alone | 598 s |
| With change notices | 2.0 s |

The scripted LLM answers at once, so the time saved is only the time spent waiting for the servers.
Almost all of the 2 seconds is macOS: Java looks at the watched folders every 2 seconds there.

## What the numbers do not say

- The samples are six tiny services with fourteen questions (nineteen with
  `--github`), not a benchmark of real projects.
- A row is one model on one date. It says nothing about another model, a later date, or a new
  advisory published after the answers were recorded.
- Tokens are what the provider reported as input plus output tokens; there is no cost estimate
  and no measure of answer quality beyond the accepted answers.
- Time is the question's `total-latency-ms` from the diagnostics line on one machine; JVM and
  Spring startup are not included. Medians hide the spread, and crashed or timed-out runs
  without a diagnostics line are not in the token and time medians.
- Only the last `ANSWER` line is judged. A right answer written only in prose, or with an extra
  value on the line, counts as not solved.
- Two of the fourteen questions accept `unknown`, so an agent that always answers `ANSWER: unknown`
  solves 2 of 14; read the table with that baseline in mind.
- Questions whose `needs` includes `advisory` use the advisory server, which the evaluation starts
  against the recorded answers in `evals/recorded/`.
