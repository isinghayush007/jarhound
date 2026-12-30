# Results

What each feature of JarHound saves, measured on 29 and 30 December 2026 with free models on one Mac. How to repeat it is in [Evaluation](evaluation.md), and how each feature works is in [Architecture](architecture.md#the-flows).

## In short

| Feature | What was measured | Without | With |
| --- | --- | ---: | ---: |
| [Programmatic tool calling](#programmatic-tool-calling) | Hard questions solved | 6 of 12 | 12 of 12 |
| | Tokens per question | 22,822 | 5,137 |
| [Tool search](#tool-search) | Tokens per question, 56 to 59 tools | 53,865 | 9,472 |
| | Questions solved | 41 of 45 | 41 of 45 |
| [Caching](#caching) | Server calls for 20 questions | 140 | 7 |
| [Change notices](#change-notices) | How long an old file is still used after a save | 598 s | 2 s |

```mermaid
xychart-beta horizontal
    title "What is left with each feature (without it = 100%)"
    x-axis ["Tokens, programmatic calls: 22.5%", "Tokens, tool search: 17.6%", "Server calls, caching: 5%", "Old file in use, notices: 0.3%"]
    y-axis "Percent of the value without the feature" 0 --> 100
    bar [22.5, 17.6, 5, 0.3]
```

Shorter bars are better. Where a table shows tokens, LLM requests or time for a model, they are medians per question.

## Programmatic tool calling

**The question:** is it better when the LLM writes one program than when it calls the tools one by one?

Four audit questions, such as "how many package versions across all services have a known vulnerability?". Each needs the known vulnerabilities of 32 to 48 package versions. Three runs per question with `gemini-3.5-flash-lite`:

| | Solved | Tokens | LLM requests | Time |
| --- | ---: | ---: | ---: | ---: |
| Direct tool calls | 6 of 12 | 22,822 | 4 | 32.2 s |
| `run_code` | 12 of 12 | 5,137 | 2 | 17.9 s |

With direct calls, every result goes into the conversation and the LLM has to count by itself. With a program, Python counts, and only the printed answer goes back.

It also works with other models. `openai/gpt-oss-120b` on Groq solved 4 of 4 with 5,152 tokens. The older `gemini-3.1-flash-lite` solved 11 of 12, but needed four requests instead of two and used 12,589 tokens.

## Tool search

**The question:** does the LLM still find the right tool when it doesn't get all of them?

Fifteen questions with GitHub's server connected: the ten easier ones, and five about pull requests and commits. Three runs per question with `gemini-3.1-flash-lite`. The ten had 59 tools to choose from. The five ran without the advisory server, so they had 56, in both rows:

| | Solved | Tokens | LLM requests | Time |
| --- | ---: | ---: | ---: | ---: |
| Every tool in every request | 41 of 45 | 53,865 | 3 | 5.6 s |
| Tool search | 41 of 45 | 9,472 | 3 | 4.8 s |

It saves 82% of the tokens and costs no right answers.

## Caching

**The question:** how many calls does the host save when it keeps what a server allows it to keep?

Twenty questions that attach the same three resources, medians of five runs:

| | Server calls | Total time |
| --- | ---: | ---: |
| Cache off | 140 | 29.0 s |
| Cache on | 7 | 1.6 s |

A scripted LLM answers at once here, so the time is only the time spent waiting for the servers. With a real LLM, the share you save is smaller.

## Change notices

**The question:** a cache can serve old content. How long, after you save a file?

| | Old `pom.xml` used for |
| --- | ---: |
| Only the time limit (`ttlMs`, 10 minutes) | 598 s |
| With change notices | 2.0 s |

The 598 s were measured once, the 2.0 s is the median of five runs. Almost all of the 2 s is macOS, where Java looks at the watched folders every 2 seconds.

## Models

The ten easier questions, without generated programs or GitHub:

| Model | Solved | Tokens | Time |
| --- | ---: | ---: | ---: |
| `gemini-3.5-flash-lite` | 28 of 30 | 4,693 | 13.7 s |
| `openai/gpt-oss-120b` on Groq | 10 of 10 | 3,670 | 16.8 s |

Groq's free limit is lower, so there is only one run per question.

## Every evaluation run

`python3 evals/report.py <names> --update-readme` writes this table. In the names, `gh-all` and `gh-search` are the fifteen questions with GitHub connected, without and with tool search, `audit-direct` and `audit-code` are the audit questions without and with `run_code`, and `baseline` is the ten easier questions.

<!-- evals-results:start -->
| Result | Model | Date (UTC) | Runs | Solved | Median tokens | Median LLM requests | Median tool calls | Median time (ms) | Missing ANSWER | Rate-limited |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| gh-all-31 | gemini-3.1-flash-lite | 2026-12-29 | 45 | 91.1% | 53865 | 3 | 2 | 5583 | 0 | 3 |
| gh-search-31 | gemini-3.1-flash-lite | 2026-12-29 | 45 | 91.1% | 9472 | 3 | 2 | 4783 | 1 | 1 |
| audit-direct-gemini | gemini-3.5-flash-lite | 2026-12-29 | 12 | 50.0% | 22822.5 | 4 | 34 | 32216.5 | 0 | 0 |
| audit-code-gemini | gemini-3.5-flash-lite | 2026-12-29 | 12 | 100.0% | 5137 | 2 | 1 | 17862.5 | 0 | 0 |
| audit-code-31 | gemini-3.1-flash-lite | 2026-12-29 | 12 | 91.7% | 12589 | 4 | 3 | 18803.5 | 1 | 0 |
| audit-code-groq | openai/gpt-oss-120b | 2026-12-29 | 4 | 100.0% | 5151.5 | 2 | 1 | 8736 | 0 | 1 |
| baseline-gemini | gemini-3.5-flash-lite | 2026-12-29 | 30 | 93.3% | 4693 | 3 | 2 | 13713.5 | 0 | 0 |
| baseline-groq | openai/gpt-oss-120b | 2026-12-29 | 10 | 100.0% | 3670 | 2.5 | 1.5 | 16757 | 0 | 0 |
<!-- evals-results:end -->

## What the numbers do not say

- The samples are six tiny services with fourteen questions (nineteen with GitHub), not a benchmark of real projects. The results show the effect of each feature on this project, not how it would do on yours.
- A row is one model on one date. It says nothing about another model, a later date, or a new advisory published after the answers were recorded.
- Tokens are what the provider reported as input plus output. There is no cost estimate, and no measure of answer quality beyond the accepted answers.
- Time is the question's `total-latency-ms` from the diagnostics line on one machine, without the start of the JVM and Spring. Medians hide the spread, and crashed or timed-out runs without a diagnostics line are not in them.
- Only the last `ANSWER` line is judged. A right answer written only in prose, or with an extra value on the line, counts as not solved.
- Two of the fourteen questions accept `unknown`, so an agent that always answers `unknown` solves 2 of 14.
