# JarHound

JarHound is a Java agent that finds and fixes vulnerable Maven dependencies. It was built to learn the Model Context Protocol (MCP, version 2026-07-28) from both sides: the host with its client, and two of the three servers it talks to.

You ask in plain English. The LLM decides which tools it needs, the host runs them through MCP, and anything that changes a file or opens an issue waits for your yes. For big questions the LLM writes a short Python program, which calls the tools from inside a locked Docker container.

![A session with JarHound: it finds two services affected by Log4Shell with a generated program, upgrades one of them after approval, checks the build and writes an upgrade plan](docs/demo.gif)

A real session with a free Gemini model, 47 seconds; waiting times are shortened.

## Try it

You need Java 21, Maven and a free Gemini key from [Google AI Studio](https://aistudio.google.com/apikey).

```sh
git clone https://github.com/isinghayush007/jarhound.git && cd jarhound
export GEMINI_API_KEY=your-key
./jarhound "What does orders-service depend on?"
```

Use it only with public or sample projects: Google uses the content of its free tier to improve its products. The [playbook](docs/playbook.md) has the rest, from the demo above to GitHub and your own projects.

## Read more

| Page | What is in it |
| --- | --- |
| [MCP notes](docs/mcp.md) | MCP in plain language, with diagrams. Start here if MCP is new to you. |
| [Architecture](docs/architecture.md) | The parts, the modules, and a sequence diagram for every flow. |
| [Playbook](docs/playbook.md) | How to run it: first question, demo, every switch, configuration, safety, and fixes for common problems. |
| [Results](docs/results.md) | What caching, change notices, tool search and programmatic tool calling save, measured. |

For details, there are reference pages about the [servers](docs/servers.md), the [sandbox](docs/sandbox.md), the [evaluation](docs/evaluation.md) and [development](docs/development.md).

## License

[MIT](LICENSE)
